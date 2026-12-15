package io.github.opentouchpad.settings

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.R
import io.github.opentouchpad.SettingsTheme
import io.github.opentouchpad.ThemeMode
import io.github.opentouchpad.ThemeTransitionAction
import io.github.opentouchpad.computeRevealDuration
import io.github.opentouchpad.computeSettingsBgScrimColor
import io.github.opentouchpad.resolveRevealSystemBarDark
import io.github.opentouchpad.resolveThemeTransitionAction
import kotlin.math.hypot

/**
 * 主题圆形扩散切换控制器的窄宿主契约，与具体 Activity 类解耦。
 */
internal interface ThemeRevealHost {
    val context: Context
    val prefs: Prefs
    val rootContainer: FrameLayout
    val contentHost: FrameLayout
    val baseScroller: ScrollView
    val baseBindings: UiBindings
    val baseThemeDark: Boolean
    val lastInsetsTop: Int
    val lastInsetsBottom: Int
    val settingsBgBitmap: Bitmap?
    val hasCustomSettingsBg: Boolean

    fun dp(v: Int): Int
    fun systemIsDark(): Boolean
    fun getThemeFor(isDark: Boolean): SettingsTheme
    fun buildUi(isDark: Boolean): Pair<ScrollView, UiBindings>
    fun applyScrollInsets(scrollView: ScrollView)
    fun updateStatus(statusView: TextView, isDark: Boolean)
    fun updateSystemBars(statusDark: Boolean, navDark: Boolean, force: Boolean)
    fun onServiceThemeChanged()
    fun onThemeTransitionCommitted(winnerScroller: ScrollView, winnerBindings: UiBindings, newDark: Boolean)
    fun onThemeTransitionRevertedToBase(baseScroller: ScrollView, baseDark: Boolean)
    fun onFallbackImmediateThemeSwitch(targetDark: Boolean)
}

/**
 * 管理双视图树圆形扩散主题切换（可打断、可逆向）、双树滚动同步、状态栏/导航栏明暗图标跟随与内存回收。
 */
internal class ThemeRevealController(
    private val host: ThemeRevealHost,
) {
    /**
     * 以 (cx, cy) 为圆心进行圆形遮罩裁剪的容器，实现无缝可打断、可交互的扩散动效。
     * 在同一圆形裁剪区域内先绘制目标主题底色（及可选的自定义壁纸与目标主题遮罩），
     * 再绘制新主题滚动内容，确保卡片、页面背景与顶部状态栏区域沿圆波同步切换且无重影闪烁。
     */
    internal class RevealLayout(
        context: Context,
        val scroller: ScrollView,
        backdropColor: Int,
        bgBitmap: Bitmap?,
        scrimColor: Int,
    ) : FrameLayout(context) {
        private val backdropPaint = Paint().apply {
            style = Paint.Style.FILL
            color = backdropColor
        }
        private var bgImageView: ImageView? = null

        init {
            if (bgBitmap != null && !bgBitmap.isRecycled) {
                val iv = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(bgBitmap)
                }
                bgImageView = iv
                addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

                val scrim = View(context).apply {
                    setBackgroundColor(scrimColor)
                }
                addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
            addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun release() {
            bgImageView?.setImageDrawable(null)
            bgImageView = null
        }

        var cx = 0f
        var cy = 0f
        var radius = 0f
            set(value) {
                field = value
                invalidate()
            }
        var maxRadius = 0f

        private val path = Path()

        override fun dispatchDraw(canvas: Canvas) {
            if (radius <= 0f) return
            val fullReveal = radius >= maxRadius && maxRadius > 0f
            val save = canvas.save()
            if (!fullReveal) {
                path.reset()
                path.addCircle(cx, cy, radius, Path.Direction.CW)
                canvas.clipPath(path)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), backdropPaint)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(save)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            // 只在按下时决定手势归属。之后即使圆形边界移动，也要把 UP/CANCEL 传给原控件。
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                if (radius <= 0f) return false
                if (radius >= maxRadius) return super.dispatchTouchEvent(ev)
                val dx = ev.x - cx
                val dy = ev.y - cy
                if ((dx * dx + dy * dy) > (radius * radius)) {
                    return false
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    private var currentReveal: RevealLayout? = null
    private var currentRevealDark = false
    private var activeAnimator: ValueAnimator? = null
    private var isSyncingScroll = false

    var revealBindings: UiBindings? = null
        private set

    fun buildAppearanceSummary(mode: ThemeMode = host.prefs.themeMode): String = buildString {
        append(
            when (mode) {
                ThemeMode.SYSTEM -> host.context.getString(R.string.theme_system)
                ThemeMode.LIGHT -> host.context.getString(R.string.theme_light)
                ThemeMode.DARK -> host.context.getString(R.string.theme_dark)
            },
        )
        if (host.prefs.dynamicColor) {
            append(" · ")
            append(host.context.getString(R.string.label_dynamic_color))
        }
    }

    fun updateAppearanceSummaryChip(targetScroller: ScrollView?, mode: ThemeMode) {
        targetScroller?.findViewWithTag<TextView>(APPEARANCE_SUMMARY_CHIP_TAG)?.text =
            buildAppearanceSummary(mode)
    }

    /** 外观：三段式分段选择器。 */
    fun themeModeRow(scope: SettingsUiScope): View {
        val ctx = scope.context
        val theme = scope.theme
        val track = LinearLayout(ctx).apply {
            tag = THEME_SELECTOR_TRACK_TAG
            orientation = LinearLayout.HORIZONTAL
            setPadding(scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
            background = scope.roundedSurface(theme.trackColor, 12)
        }
        listOf(
            ThemeMode.SYSTEM to R.string.theme_system,
            ThemeMode.LIGHT to R.string.theme_light,
            ThemeMode.DARK to R.string.theme_dark,
        ).forEach { (mode, labelRes) ->
            val selected = scope.prefs.themeMode == mode
            track.addView(
                TextView(ctx).apply {
                    tag = "theme_mode_${mode.id}"
                    setTag(R.id.tag_theme_mode, mode)
                    text = scope.getString(labelRes)
                    textSize = 14f
                    gravity = Gravity.CENTER
                    typeface = if (selected) scope.sansMedium else Typeface.DEFAULT
                    setTextColor(if (selected) theme.textColor else theme.secondaryTextColor)
                    background = if (selected) {
                        scope.roundedSurface(theme.elevatedColor, 9).apply { setStroke(maxOf(1, scope.dp(1)), theme.borderColor) }
                    } else {
                        scope.ripple(null, theme.rippleColor, 9)
                    }
                    if (selected) elevation = scope.dp(1).toFloat()
                    isClickable = true
                    contentDescription = scope.getString(labelRes)
                    setOnClickListener {
                        scope.haptic(this)
                        switchThemeWithReveal(mode, this)
                    }
                },
                LinearLayout.LayoutParams(0, scope.dp(42), 1f),
            )
        }
        return FrameLayout(ctx).apply {
            setPadding(scope.dp(12), scope.dp(12), scope.dp(12), scope.dp(12))
            addView(track)
        }
    }

    fun updateThemeSelector(track: LinearLayout, selectedMode: ThemeMode, isDark: Boolean) {
        val ctx = host.context
        val theme = host.getThemeFor(isDark)
        val elevated = theme.elevatedColor
        val border = theme.borderColor
        val text = theme.textColor
        val secondaryText = theme.secondaryTextColor
        val ripple = theme.rippleColor

        for (i in 0 until track.childCount) {
            val tv = track.getChildAt(i) as? TextView ?: continue
            val mode = tv.getTag(R.id.tag_theme_mode) as? ThemeMode ?: continue
            val selected = mode == selectedMode
            tv.typeface = if (selected) SANS_MEDIUM else Typeface.DEFAULT
            tv.setTextColor(if (selected) text else secondaryText)
            tv.background = if (selected) {
                roundedSurface(ctx, elevated, 9).apply { setStroke(maxOf(1, host.dp(1)), border) }
            } else {
                rippleDrawable(ctx, null, ripple, 9)
            }
            tv.elevation = if (selected) host.dp(1).toFloat() else 0f
        }
    }

    fun attachScrollSync(scrollView: ScrollView) {
        scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            if (isSyncingScroll) return@setOnScrollChangeListener
            isSyncingScroll = true
            val other = if (scrollView === host.baseScroller) currentReveal?.scroller else host.baseScroller
            other?.scrollTo(0, scrollY)
            isSyncingScroll = false
        }
    }

    fun applyInsetsToHostChildren(hostView: FrameLayout, applyInsets: (ScrollView) -> Unit) {
        for (i in 0 until hostView.childCount) {
            val c = hostView.getChildAt(i)
            val s = when (c) {
                is ScrollView -> c
                is RevealLayout -> c.scroller
                else -> null
            }
            s?.let(applyInsets)
        }
    }

    fun releaseRevealBackground() {
        currentReveal?.release()
    }

    /** 退到后台不可见且系统触发内存回收时：先同步完结进行中的扩散动画，再安全释放 RevealLayout 壁纸引用。 */
    fun onTrimMemoryHidden() {
        if (activeAnimator != null) {
            // 先同步完结进行中的主题扩散动画，避免仅 cancel() 导致半屏 RevealLayout 卡死
            activeAnimator?.end()
        }
        currentReveal?.release()
    }

    fun onDestroy() {
        revealBindings?.cancelAllCardAnimations()
        revealBindings = null
        val oldAnim = activeAnimator
        activeAnimator = null
        oldAnim?.cancel()
        currentReveal?.release()
        currentReveal = null
    }

    /**
     * 外观主题改变时，以点击的选项为圆心向外执行无缝可打断、可逆向的全屏颜色扩散动效。
     * 当在两个或三个主题间快速连续点击时，通过单一 RevealLayout 的正向/反向半径平滑插值，
     * 杜绝多动画竞争与残留圆圈卡住问题，并保证在动效进行中始终保持屏幕全功能可交互。
     */
    fun switchThemeWithReveal(mode: ThemeMode, originView: View) {
        val targetDark = mode.resolvesToDark(host.systemIsDark())
        host.prefs.themeMode = mode
        host.onServiceThemeChanged()

        // 无论动效如何，立即更新两个层级上的分段选择器高亮状态
        host.baseScroller.findViewWithTag<LinearLayout>(THEME_SELECTOR_TRACK_TAG)?.let {
            updateThemeSelector(it, mode, host.baseThemeDark)
        }
        currentReveal?.scroller?.findViewWithTag<LinearLayout>(THEME_SELECTOR_TRACK_TAG)?.let {
            updateThemeSelector(it, mode, currentRevealDark)
        }

        val w = host.rootContainer.width
        val h = host.rootContainer.height
        if (w <= 0 || h <= 0) {
            host.onFallbackImmediateThemeSwitch(targetDark)
            return
        }

        val action = resolveThemeTransitionAction(
            baseDark = host.baseThemeDark,
            currentRevealDark = currentReveal?.let { currentRevealDark },
            targetDark = targetDark,
        )

        when (action) {
            ThemeTransitionAction.NO_OP -> {
                // 目标主题与底层主题外观一致（例如深色系统下在跟随系统与深色模式间切换），仅更新选中态与摘要标签
                updateAppearanceSummaryChip(host.baseScroller, mode)
                return
            }
            ThemeTransitionAction.EXPAND_REVEAL -> {
                // 目标主题与当前正在扩散的主题一致，确保向外平滑展开至全屏并同步摘要标签
                val reveal = currentReveal ?: return
                updateAppearanceSummaryChip(reveal.scroller, mode)
                startRevealAnimation(reveal, fromRadius = reveal.radius, toRadius = reveal.maxRadius, toBase = false)
            }
            ThemeTransitionAction.REVERSE_TO_BASE -> {
                // 目标主题回到了底层主题，当前扩散波平滑收缩回圆心并清理，杜绝残留卡死
                val reveal = currentReveal ?: return
                updateAppearanceSummaryChip(host.baseScroller, mode)
                startRevealAnimation(reveal, fromRadius = reveal.radius, toRadius = 0f, toBase = true)
            }
            ThemeTransitionAction.START_REVEAL -> {
                // 当前没有扩散波，启动新的圆形扩散动画
                val originLoc = IntArray(2)
                originView.getLocationInWindow(originLoc)
                val containerLoc = IntArray(2)
                host.rootContainer.getLocationInWindow(containerLoc)
                val cx = if (originView.width > 0) {
                    (originLoc[0] - containerLoc[0]) + originView.width / 2f
                } else {
                    w / 2f
                }
                val cy = if (originView.height > 0) {
                    (originLoc[1] - containerLoc[1]) + originView.height / 2f
                } else {
                    h / 2f
                }

                val dx = maxOf(cx, w - cx).toDouble()
                val dy = maxOf(cy, h - cy).toDouble()
                val maxRadius = hypot(dx, dy).toFloat() + host.dp(4).toFloat()

                // 在独立 UiBindings 上下文中构建目标主题视图与状态胶囊，不污染底层 baseThemeDark
                val targetTheme = host.getThemeFor(targetDark)
                revealBindings?.cancelAllCardAnimations()
                val (newScroller, newBindings) = host.buildUi(targetDark)
                host.applyScrollInsets(newScroller)
                host.updateStatus(newBindings.statusView, targetDark)
                revealBindings = newBindings

                attachScrollSync(newScroller)

                val revealBgBitmap = host.settingsBgBitmap?.takeIf { host.hasCustomSettingsBg && !it.isRecycled }
                val revealScrimColor = if (revealBgBitmap != null) {
                    computeSettingsBgScrimColor(targetTheme.pageColor, host.prefs.settingsBgScrimPercent)
                } else {
                    0
                }
                val newReveal = RevealLayout(
                    context = host.context,
                    scroller = newScroller,
                    backdropColor = targetTheme.pageColor,
                    bgBitmap = revealBgBitmap,
                    scrimColor = revealScrimColor,
                ).apply {
                    this.cx = cx
                    this.cy = cy
                    this.radius = 0f
                    this.maxRadius = maxRadius
                }
                currentReveal = newReveal
                currentRevealDark = targetDark

                host.contentHost.addView(
                    newReveal,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )

                newScroller.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        newScroller.viewTreeObserver.removeOnPreDrawListener(this)
                        isSyncingScroll = true
                        newScroller.scrollTo(0, host.baseScroller.scrollY)
                        isSyncingScroll = false
                        return true
                    }
                })

                startRevealAnimation(newReveal, fromRadius = 0f, toRadius = maxRadius, toBase = false)
            }
        }
    }

    private fun startRevealAnimation(
        reveal: RevealLayout,
        fromRadius: Float,
        toRadius: Float,
        toBase: Boolean,
    ) {
        val oldAnim = activeAnimator
        activeAnimator = null
        oldAnim?.cancel()

        val animDuration = computeRevealDuration(fromRadius, toRadius, reveal.maxRadius)

        val anim = ValueAnimator.ofFloat(fromRadius, toRadius).apply {
            duration = animDuration
            interpolator = REVEAL_INTERPOLATOR
            addUpdateListener { va ->
                val r = va.animatedValue as Float
                reveal.radius = r
                val hostW = host.rootContainer.width.toFloat()
                val hostH = host.rootContainer.height.toFloat()
                if (hostW > 0f && hostH > 0f) {
                    val statusY = (host.lastInsetsTop * 0.5f).coerceAtLeast(0f)
                    val navY = (hostH - host.lastInsetsBottom * 0.5f).coerceAtLeast(0f)
                    val statusDark = resolveRevealSystemBarDark(
                        baseDark = host.baseThemeDark,
                        revealDark = currentRevealDark,
                        radius = r,
                        cx = reveal.cx,
                        cy = reveal.cy,
                        targetX = hostW * 0.5f,
                        targetY = statusY,
                    )
                    val navDark = resolveRevealSystemBarDark(
                        baseDark = host.baseThemeDark,
                        revealDark = currentRevealDark,
                        radius = r,
                        cx = reveal.cx,
                        cy = reveal.cy,
                        targetX = hostW * 0.5f,
                        targetY = navY,
                    )
                    host.updateSystemBars(statusDark = statusDark, navDark = navDark, force = false)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var isCanceled = false

                override fun onAnimationCancel(animation: Animator) {
                    isCanceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (isCanceled) return
                    if (activeAnimator === animation) {
                        activeAnimator = null
                        if (toBase) {
                            reveal.release()
                            (reveal.parent as? ViewGroup)?.removeView(reveal)
                            currentReveal = null
                            revealBindings?.cancelAllCardAnimations()
                            revealBindings = null
                            host.onThemeTransitionRevertedToBase(host.baseScroller, host.baseThemeDark)
                        } else {
                            finishThemeTransition(reveal, currentRevealDark)
                        }
                    }
                }
            })
        }
        activeAnimator = anim
        anim.start()
    }

    private fun finishThemeTransition(winnerReveal: RevealLayout, newDark: Boolean) {
        activeAnimator = null
        val winnerScroller = winnerReveal.scroller
        val currentScroll = winnerScroller.scrollY

        winnerReveal.release()
        host.baseBindings.cancelAllCardAnimations()
        val contentHost = host.contentHost
        contentHost.removeAllViews()
        winnerReveal.removeView(winnerScroller)
        contentHost.addView(
            winnerScroller,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        isSyncingScroll = true
        winnerScroller.scrollTo(0, currentScroll)
        isSyncingScroll = false

        val winnerBindings = revealBindings ?: host.baseBindings
        currentReveal = null
        revealBindings = null
        host.onThemeTransitionCommitted(winnerScroller, winnerBindings, newDark)
    }

    private companion object {
        val REVEAL_INTERPOLATOR: AccelerateDecelerateInterpolator by lazy { AccelerateDecelerateInterpolator() }
    }
}
