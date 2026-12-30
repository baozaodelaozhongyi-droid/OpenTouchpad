package io.github.opentouchpad

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.os.Build
import android.text.Spanned
import android.text.style.ClickableSpan
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.ArrayDeque

/**
 * Android accessibility IPC adapter for window-layer collection, node traversal, budget clamping,
 * recycling, real display sizing, and launcher package resolution.
 */
internal class AccessibilityTargetScanner(
    private val service: AccessibilityService,
    private val screenBounds: () -> Pair<Int, Int>,
    private val windowLayersOverrideForTest: (() -> List<SnapWindowLayer>)? = null,
) {
    @Volatile
    private var defaultLauncherPkg: String? = null

    @Volatile
    private var defaultLauncherResolved: Boolean = false

    private data class ScannedWindowRoot(
        val root: AccessibilityNodeInfo,
        val bounds: SnapRect,
        val regionRects: List<SnapRect>,
        val isIme: Boolean,
        val isSystem: Boolean,
        val isLauncher: Boolean,
        val isFocusedOrActive: Boolean,
    )

    private data class ScanQueueItem(
        val node: AccessibilityNodeInfo,
        val rect: Rect,
        val insideInteractiveImeKey: Boolean,
    )

    fun invalidateLauncherCache() {
        defaultLauncherResolved = false
    }

    fun resolveRealScreenSize(): Pair<Int, Int> {
        val (providedW, providedH) = screenBounds()
        if (providedW > 0 && providedH > 0) return providedW to providedH
        val wm = runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                runCatching { wm.defaultDisplay?.getRealMetrics(dm) }
                if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                    return dm.widthPixels to dm.heightPixels
                }
            }
        }
        val metrics = service.resources.displayMetrics
        return metrics.widthPixels to metrics.heightPixels
    }

    fun collectTargetsOffThread(
        ownPkg: String,
        allowOwnPackage: Boolean,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        windowLayersOverrideForTest?.invoke()?.let { layers ->
            return buildTargetScanResultFromLayers(
                windowLayers = layers,
                rawAllTargets = layers.flatMap { it.rawClickables },
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
                includeSnap = includeSnap,
                buildFocusNextEagerly = buildFocusNextEagerly,
            )
        }
        val windowRoots = collectInteractiveWindowRoots(
            ownPkg = ownPkg,
            allowOwnPackage = allowOwnPackage,
            defaultLauncherPackage = cachedDefaultLauncherPackage(),
            density = density,
            screenW = screenW,
            screenH = screenH,
        )
        return scanWindowNodes(
            windowRoots = windowRoots,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
            includeTalkback = false,
            retainTargets = null,
            retainTargetRects = null,
            includeSnap = includeSnap,
            buildFocusNextEagerly = buildFocusNextEagerly,
        )
    }

    fun collectTargetsSync(
        ownPkg: String,
        allowOwnPackage: Boolean,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeTalkback: Boolean,
        retainTargets: MutableList<AccessibilityNodeInfo>?,
        retainTargetRects: MutableMap<AccessibilityNodeInfo, Rect>?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        val overrideLayers = windowLayersOverrideForTest?.invoke()
        if (overrideLayers != null) {
            return buildTargetScanResultFromLayers(
                windowLayers = overrideLayers,
                rawAllTargets = overrideLayers.flatMap { it.rawClickables },
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
                includeSnap = includeSnap,
                buildFocusNextEagerly = buildFocusNextEagerly,
            )
        }
        val windowRoots = collectInteractiveWindowRoots(
            ownPkg = ownPkg,
            allowOwnPackage = allowOwnPackage,
            defaultLauncherPackage = cachedDefaultLauncherPackage(),
            density = density,
            screenW = screenW,
            screenH = screenH,
        )
        return scanWindowNodes(
            windowRoots = windowRoots,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
            includeTalkback = includeTalkback,
            retainTargets = retainTargets,
            retainTargetRects = retainTargetRects,
            includeSnap = includeSnap,
            buildFocusNextEagerly = buildFocusNextEagerly,
        )
    }

    private fun resolveDefaultLauncherPackage(): String? = runCatching {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.packageManager.resolveActivity(
                homeIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            service.packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
        }
        resolved?.activityInfo?.packageName?.takeIf { it.isNotBlank() && it != "android" }
    }.getOrNull()

    private fun cachedDefaultLauncherPackage(): String? {
        if (!defaultLauncherResolved) {
            defaultLauncherPkg = resolveDefaultLauncherPackage()
            defaultLauncherResolved = true
        }
        return defaultLauncherPkg
    }

    @Suppress("DEPRECATION")
    private fun collectInteractiveWindowRoots(
        ownPkg: String,
        allowOwnPackage: Boolean,
        defaultLauncherPackage: String?,
        density: Float,
        screenW: Int,
        screenH: Int,
    ): List<ScannedWindowRoot> {
        val out = ArrayList<ScannedWindowRoot>(4)
        val minImeHeightPx = (48f * density).toInt().coerceAtLeast(1)
        val rawWindows = runCatching { service.windows }.getOrNull().orEmpty()
        if (rawWindows.isNotEmpty()) {
            val ordered = rawWindows.sortedByDescending { runCatching { it.layer }.getOrDefault(0) }
            val winRect = Rect()
            for (w in ordered) {
                val type = runCatching { w.type }.getOrDefault(-1)
                val supported = type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                    type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                    type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                    type == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER
                if (supported) {
                    runCatching { w.getBoundsInScreen(winRect) }
                    val isIme = type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                    val boundsValid = !winRect.isEmpty && (
                        !isIme || isEffectiveImeBounds(
                            winRect.left,
                            winRect.top,
                            winRect.right,
                            winRect.bottom,
                            minImeHeightPx,
                        )
                    )
                    if (boundsValid) {
                        val root = runCatching { w.root }.getOrNull()
                        if (root != null) {
                            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
                            if (!allowOwnPackage && pkg == ownPkg) {
                                runCatching { root.recycle() }
                            } else {
                                val regionRects = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    val pieces = ArrayList<SnapRect>(4)
                                    runCatching {
                                        val region = Region()
                                        w.getRegionInScreen(region)
                                        if (!region.isEmpty) {
                                            val iter = RegionIterator(region)
                                            val piece = Rect()
                                            var overflow = false
                                            while (iter.next(piece)) {
                                                if (pieces.size >= MAX_WINDOW_REGION_RECTS) {
                                                    overflow = true
                                                    break
                                                }
                                                if (!piece.isEmpty) {
                                                    pieces.add(SnapRect(piece.left, piece.top, piece.right, piece.bottom))
                                                }
                                            }
                                            if (overflow) pieces.clear()
                                        }
                                    }
                                    pieces
                                } else {
                                    emptyList()
                                }
                                val isFocusedOrActive = runCatching { w.isFocused || w.isActive }.getOrDefault(false)
                                out.add(
                                    ScannedWindowRoot(
                                        root = root,
                                        bounds = SnapRect(winRect.left, winRect.top, winRect.right, winRect.bottom),
                                        regionRects = regionRects,
                                        isIme = isIme,
                                        isSystem = type == AccessibilityWindowInfo.TYPE_SYSTEM,
                                        isLauncher = isLauncherPackageName(pkg, defaultLauncherPackage),
                                        isFocusedOrActive = isFocusedOrActive,
                                    ),
                                )
                            }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    runCatching { w.recycle() }
                }
            }
        }
        if (out.isEmpty()) {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null) {
                val pkg = runCatching { activeRoot.packageName?.toString() }.getOrNull()
                if (!allowOwnPackage && pkg == ownPkg) {
                    runCatching { activeRoot.recycle() }
                } else {
                    val fallbackBounds = if (screenW > 0 && screenH > 0) {
                        SnapRect(0, 0, screenW, screenH)
                    } else {
                        val r = Rect().also { runCatching { activeRoot.getBoundsInScreen(it) } }
                        SnapRect(r.left, r.top, r.right, r.bottom)
                    }
                    out.add(
                        ScannedWindowRoot(
                            root = activeRoot,
                            bounds = fallbackBounds,
                            regionRects = emptyList(),
                            isIme = false,
                            isSystem = false,
                            isLauncher = isLauncherPackageName(pkg, defaultLauncherPackage),
                            isFocusedOrActive = true,
                        ),
                    )
                }
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun nodeMatchesSnapInteractive(
        node: AccessibilityNodeInfo,
        inImeWindow: Boolean,
        inLauncherWindow: Boolean,
        childCount: Int,
        insideInteractiveImeKey: Boolean,
    ): Boolean {
        val visibleEnabled = runCatching { node.isVisibleToUser && node.isEnabled }.getOrDefault(false)
        if (!visibleEnabled) return false
        if (runCatching { node.isClickable }.getOrDefault(false)) return true

        var hasClickAction = false
        var hasLongClickAction = false
        var hasSetProgressAction = false
        var hasExpandOrCollapseAction = false
        var hasSetTextAction = false
        var hasPressAndHoldAction = false
        val setProgressId = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
        val pressAndHoldId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_PRESS_AND_HOLD.id
        } else {
            -1
        }
        runCatching {
            for (act in node.actionList) {
                when (act.id) {
                    AccessibilityNodeInfo.ACTION_CLICK -> hasClickAction = true
                    AccessibilityNodeInfo.ACTION_LONG_CLICK -> hasLongClickAction = true
                    setProgressId -> hasSetProgressAction = true
                    AccessibilityNodeInfo.ACTION_EXPAND,
                    AccessibilityNodeInfo.ACTION_COLLAPSE -> hasExpandOrCollapseAction = true
                    AccessibilityNodeInfo.ACTION_SET_TEXT -> hasSetTextAction = true
                    pressAndHoldId -> if (pressAndHoldId != -1) hasPressAndHoldAction = true
                }
            }
        }

        val checkable = runCatching { node.isCheckable }.getOrDefault(false)
        val longClickable = hasLongClickAction || runCatching { node.isLongClickable }.getOrDefault(false)
        val editable = hasSetTextAction || runCatching { node.isEditable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val focusable = runCatching { node.isFocusable }.getOrDefault(false)
        val className = runCatching { node.className?.toString() }.getOrNull()

        val isSelectedTabOrNavItem = runCatching {
            val itemInfo = node.collectionItemInfo
            if (itemInfo != null && (node.isSelected || itemInfo.isSelected)) {
                val hasRoleDesc = !node.extras.getCharSequence(ROLE_DESCRIPTION_KEY).isNullOrBlank()
                focusable || hasRoleDesc
            } else {
                false
            }
        }.getOrDefault(false)

        val hasClickableSpan = if (isPlainTextClassName(className) || className?.endsWith("TextView") == true) {
            runCatching {
                val spanned = node.text as? Spanned
                spanned != null && spanned.getSpans(0, spanned.length, ClickableSpan::class.java).isNotEmpty()
            }.getOrDefault(false)
        } else {
            false
        }

        val hasImeContentDesc = if (inImeWindow) {
            runCatching {
                !node.contentDescription.isNullOrBlank() ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !node.tooltipText.isNullOrBlank())
            }.getOrDefault(false)
        } else {
            false
        }
        val hasLabel = if (inImeWindow || (inLauncherWindow && focusable)) {
            hasImeContentDesc || runCatching {
                !node.text.isNullOrBlank() ||
                    !node.contentDescription.isNullOrBlank() ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !node.tooltipText.isNullOrBlank())
            }.getOrDefault(false)
        } else {
            false
        }

        return isSnapInteractiveNode(
            isClickable = false,
            hasClickAction = hasClickAction,
            isCheckable = checkable,
            isLongClickable = longClickable,
            isEditable = editable,
            isScrollable = scrollable,
            hasLabel = hasLabel,
            isLeaf = childCount == 0,
            className = className,
            inImeWindow = inImeWindow,
            isFocusable = focusable,
            inLauncherWindow = inLauncherWindow,
            hasSetProgressAction = hasSetProgressAction,
            hasExpandOrCollapseAction = hasExpandOrCollapseAction,
            hasPressAndHoldAction = hasPressAndHoldAction,
            isSelectedTabOrNavItem = isSelectedTabOrNavItem,
            hasClickableSpan = hasClickableSpan,
            hasImeContentDesc = hasImeContentDesc,
            insideInteractiveImeKey = insideInteractiveImeKey,
        )
    }

    private fun isCompletelyOffScreen(rect: Rect, screenW: Int, screenH: Int): Boolean {
        if (screenW <= 0 || screenH <= 0 || rect.isEmpty) return false
        return rect.right <= 0 || rect.left >= screenW || rect.bottom <= 0 || rect.top >= screenH
    }

    private fun buildTargetScanResultFromLayers(
        windowLayers: List<SnapWindowLayer>,
        rawAllTargets: List<SnapRect>,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        val snapshot = if (includeSnap) {
            buildSnapTargetSnapshotFromWindows(
                windowsTopToBottom = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            SnapTargetSnapshot.EMPTY
        }
        val precomputedFocusNext = if (buildFocusNextEagerly) {
            FocusNextSelector.buildCandidatesFromWindows(
                windowsTopToBottom = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            null
        }
        val lazyFocusNextInput = if (!buildFocusNextEagerly && windowLayers.isNotEmpty()) {
            FocusNextBuildInput(
                windowLayers = windowLayers,
                density = density,
                screenW = screenW,
                screenH = screenH,
                panelRect = panelRect,
            )
        } else {
            null
        }
        return TargetScanResult(
            snapSnapshot = snapshot,
            targetRects = rawAllTargets,
            precomputedFocusNextRects = precomputedFocusNext,
            focusNextInput = lazyFocusNextInput,
        )
    }

    @Suppress("DEPRECATION")
    private fun scanWindowNodes(
        windowRoots: List<ScannedWindowRoot>,
        density: Float,
        screenW: Int,
        screenH: Int,
        panelRect: SnapRect?,
        includeTalkback: Boolean,
        retainTargets: MutableList<AccessibilityNodeInfo>?,
        retainTargetRects: MutableMap<AccessibilityNodeInfo, Rect>?,
        includeSnap: Boolean,
        buildFocusNextEagerly: Boolean,
    ): TargetScanResult {
        if (windowRoots.isEmpty()) return TargetScanResult.EMPTY
        val windowLayers = ArrayList<SnapWindowLayer>(windowRoots.size)
        val rawAllTargets = ArrayList<SnapRect>(64)
        val queue = ArrayDeque<ScanQueueItem>()
        var totalVisited = 0
        var totalRawInspected = 0

        for (win in windowRoots) {
            val winClickables = ArrayList<SnapRect>(32)
            queue.clear()
            val rootRect = Rect().also { runCatching { win.root.getBoundsInScreen(it) } }
            queue.add(ScanQueueItem(win.root, rootRect, insideInteractiveImeKey = false))
            var winVisited = 0
            var winRawInspected = 0
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                val node = item.node
                val rect = item.rect
                val withinBudget = winVisited < MAX_SCAN_NODES_PER_WINDOW && totalVisited < MAX_SCAN_NODES_TOTAL
                var keptForTalkback = false
                if (withinBudget) {
                    winVisited++
                    totalVisited++
                    val offScreen = isCompletelyOffScreen(rect, screenW, screenH)
                    val rawChildCount = if (offScreen) {
                        0
                    } else {
                        runCatching { node.childCount }.getOrDefault(0)
                    }
                    val interactive = if (!offScreen && !rect.isEmpty) {
                        nodeMatchesSnapInteractive(
                            node = node,
                            inImeWindow = win.isIme,
                            inLauncherWindow = win.isLauncher,
                            childCount = rawChildCount,
                            insideInteractiveImeKey = item.insideInteractiveImeKey,
                        )
                    } else {
                        false
                    }
                    val childInsideImeKey = item.insideInteractiveImeKey || (
                        win.isIme && interactive && !rect.isEmpty &&
                            isCompactImeKeyRect(SnapRect(rect.left, rect.top, rect.right, rect.bottom), density)
                        )
                    scanChildrenWithinBudget(
                        rawChildCount = rawChildCount,
                        winVisited = winVisited,
                        totalVisited = totalVisited,
                        winRawInspected = winRawInspected,
                        totalRawInspected = totalRawInspected,
                        maxChildrenPerNode = MAX_CHILDREN_PER_NODE,
                        maxScanNodesPerWindow = MAX_SCAN_NODES_PER_WINDOW,
                        maxScanNodesTotal = MAX_SCAN_NODES_TOTAL,
                        maxRawChildrenPerWindow = MAX_RAW_CHILDREN_PER_WINDOW,
                        maxRawChildrenTotal = MAX_RAW_CHILDREN_TOTAL,
                        currentQueueSize = { queue.size },
                        onRawAttempt = {
                            winRawInspected++
                            totalRawInspected++
                        },
                    ) { i ->
                        val child = runCatching { node.getChild(i) }.getOrNull() ?: return@scanChildrenWithinBudget
                        val childRect = Rect().also { runCatching { child.getBoundsInScreen(it) } }
                        val childOffScreen = isCompletelyOffScreen(childRect, screenW, screenH)
                        val skipChild = childOffScreen || runCatching {
                            val visible = child.isVisibleToUser
                            (!visible && (childRect.isEmpty || child.childCount == 0)) ||
                                (childRect.isEmpty && child.childCount == 0)
                        }.getOrDefault(false)
                        if (skipChild) {
                            runCatching { child.recycle() }
                            return@scanChildrenWithinBudget
                        }
                        queue.add(ScanQueueItem(child, childRect, childInsideImeKey))
                    }
                    if (!offScreen && !rect.isEmpty) {
                        val talkbackMatch = includeTalkback &&
                            runCatching {
                                node.isVisibleToUser && node.isEnabled &&
                                    (node.isFocusable || !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank())
                            }.getOrDefault(false)
                        if (interactive || talkbackMatch) {
                            val sr = SnapRect(rect.left, rect.top, rect.right, rect.bottom)
                            rawAllTargets.add(sr)
                            if (interactive) {
                                winClickables.add(sr)
                            }
                            if (retainTargets != null && retainTargetRects != null) {
                                retainTargets.add(node)
                                retainTargetRects[node] = rect
                                keptForTalkback = true
                            }
                        }
                    }
                }
                if (!keptForTalkback) {
                    runCatching { node.recycle() }
                }
            }
            val occlusionRects = resolveWindowOcclusionRects(
                windowBounds = win.bounds,
                regionRects = win.regionRects,
                rawClickables = winClickables,
                isIme = win.isIme,
                isSystem = win.isSystem,
                isFocusedOrActive = win.isFocusedOrActive,
                screenW = screenW,
                screenH = screenH,
            )
            windowLayers.add(
                SnapWindowLayer(
                    windowBounds = win.bounds,
                    rawClickables = winClickables,
                    occludesLowerWindows = occlusionRects.isNotEmpty(),
                    occlusionRects = occlusionRects,
                ),
            )
        }

        return buildTargetScanResultFromLayers(
            windowLayers = windowLayers,
            rawAllTargets = rawAllTargets,
            density = density,
            screenW = screenW,
            screenH = screenH,
            panelRect = panelRect,
            includeSnap = includeSnap,
            buildFocusNextEagerly = buildFocusNextEagerly,
        )
    }

    private companion object {
        private const val MAX_SCAN_NODES_PER_WINDOW = 1200
        private const val MAX_SCAN_NODES_TOTAL = 2000
        private const val MAX_CHILDREN_PER_NODE = 500
        private const val MAX_RAW_CHILDREN_PER_WINDOW = 3000
        private const val MAX_RAW_CHILDREN_TOTAL = 4500
        private const val MAX_WINDOW_REGION_RECTS = 24
        private const val ROLE_DESCRIPTION_KEY = "AccessibilityNodeInfo.roleDescription"
    }
}
