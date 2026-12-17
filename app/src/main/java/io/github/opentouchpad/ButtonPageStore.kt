package io.github.opentouchpad

import android.content.SharedPreferences

/** Public layout settings shared by the editor and service. Page indices are zero-based. */
interface ButtonPageSettings {
    var buttonCount: Int
    var buttonLayoutMode: ButtonLayoutMode
    var buttons: List<PadAction>
    fun buttonsFor(count: Int): List<PadAction>
    fun setButtonsFor(count: Int, list: List<PadAction>)

    var customLayoutEnabled: Boolean
    var customLayout: CustomLayoutConfig
    val activeCustomLayout: CustomLayoutConfig?
    val activeSlotCount: Int
    fun customLayoutForPage(page: Int): CustomLayoutConfig
    fun activeCustomLayoutForPage(page: Int): CustomLayoutConfig?
    fun activeCustomLayouts(): List<CustomLayoutConfig>
    fun setCustomLayoutForPage(
        page: Int,
        config: CustomLayoutConfig,
        changedPages: Map<Int, List<PadAction>> = emptyMap(),
    )

    var buttonPageCount: Int
    var buttonPageAutoReturn: Boolean
    var panelPositionLocked: Boolean
    fun buttonPages(): List<List<PadAction>>
    fun allStoredButtonPages(): List<List<PadAction>>
    fun setButtonPage(page: Int, list: List<PadAction>)
    fun setButtonPages(pages: List<List<PadAction>>)
    fun applyPanelPositionLock(locked: Boolean): Boolean
    fun applyButtonPageCount(newCount: Int)
}

/** Owns the legacy key fallback, per-page layout inheritance, repairs and decoded caches. */
internal class ButtonPageStore(private val sp: SharedPreferences) : ButtonPageSettings {
    fun clearCaches() {
        cachedButtonsCount = -1
        cachedButtonsRaw = null
        cachedButtonsList = null
        pagesSignature = null
        cachedPages = null
        cachedCustomLayoutRaws.fill(null)
        cachedCustomLayouts.fill(null)
    }

    /** 自选键位模式：4, 8, 12, 16, 18 键位。默认 16 键。 */
    override var buttonCount: Int
        get() = ButtonLayoutMode.fromCount(sp.safeGetInt("buttonCount", 16)).count
        set(v) = sp.edit().putInt("buttonCount", ButtonLayoutMode.fromCount(v).count).apply()

    override var buttonLayoutMode: ButtonLayoutMode
        get() = ButtonLayoutMode.fromCount(buttonCount)
        set(v) { buttonCount = v.count }

    private var cachedButtonsCount: Int = -1
    private var cachedButtonsRaw: String? = null
    private var cachedButtonsList: List<PadAction>? = null

    override fun buttonsFor(count: Int): List<PadAction> {
        val raw = rawPage(0, false, count)
        val cached = cachedButtonsList
        if (cached != null && cachedButtonsCount == count && cachedButtonsRaw == raw) {
            return cached
        }
        val decoded = decodeButtonSlots(raw, count)
        cachedButtonsCount = count
        cachedButtonsRaw = raw
        cachedButtonsList = decoded
        return decoded
    }

    override fun setButtonsFor(count: Int, list: List<PadAction>) {
        val encoded = list.take(count).joinToString(",") { it.id }
        cachedButtonsCount = count
        cachedButtonsRaw = encoded
        cachedButtonsList = decodeButtonSlots(encoded, count)
        sp.edit().putString("buttons_$count", encoded).apply()
    }

    /** 当前键位模式下第 1 页的按键列表（多页时请用 [buttonPages]）。 */
    override var buttons: List<PadAction>
        get() = buttonPages().firstOrNull() ?: buttonsFor(buttonCount)
        set(v) = setButtonPage(0, v)

    // ── 自定义弹性胶囊布局 / 多页翻页 / 位置锁定 ──

    /** 是否启用自定义弹性胶囊布局（与 4/8/12/16/18 并列的第 6 个选项）。默认关闭，老用户零影响。 */
    override var customLayoutEnabled: Boolean
        get() = sp.safeGetBoolean("customLayoutEnabled", false)
        set(v) = sp.edit().putBoolean("customLayoutEnabled", v).apply()

    private fun customLayoutKey(page: Int): String = if (page <= 0) "customLayout" else "customLayout_p$page"

    private val cachedCustomLayoutRaws = arrayOfNulls<String>(BUTTON_PAGE_MAX)
    private val cachedCustomLayouts = arrayOfNulls<CustomLayoutConfig>(BUTTON_PAGE_MAX)

    /** 获取第 [page] 页的自定义布局配置；未独立保存的副页默认继承第 1 页。 */
    override fun customLayoutForPage(page: Int): CustomLayoutConfig {
        val p = page.coerceIn(0, BUTTON_PAGE_MAX - 1)
        val raw = sp.safeGetString(customLayoutKey(p), null)
        if (p > 0) {
            if (raw == null) return customLayoutForPage(0)
            val cached = cachedCustomLayouts[p]
            if (cached != null && cachedCustomLayoutRaws[p] == raw) return cached
            val decoded = CustomLayoutConfig.decode(raw) ?: return customLayoutForPage(0)
            cachedCustomLayoutRaws[p] = raw
            cachedCustomLayouts[p] = decoded
            return decoded
        }
        val cached = cachedCustomLayouts[0]
        if (cached != null && cachedCustomLayoutRaws[0] == raw) return cached
        val decoded = CustomLayoutConfig.decode(raw) ?: CUSTOM_DEFAULT_CONFIG
        cachedCustomLayoutRaws[0] = raw
        cachedCustomLayouts[0] = decoded
        return decoded
    }

    /**
     * 写入第 [page] 页的自定义布局配置。
     * 防串改保护（Materialize-before-Mutate）：多页模式下修改任意一页之前，
     * 先把其他已启用但尚未独立落盘的页面当前解析出的配置显式落盘，确保修改第 1 页绝不连带改变副页。
     */
    override fun setCustomLayoutForPage(
        page: Int,
        config: CustomLayoutConfig,
        changedPages: Map<Int, List<PadAction>>,
    ) {
        if (page !in 0 until BUTTON_PAGE_MAX) return
        val normalized = config.normalized()
        val encoded = normalized.encode()
        val pageCount = buttonPageCount
        val editor = sp.edit()
        if (pageCount > 1) {
            for (q in 0 until pageCount) {
                if (q == page) continue
                val qKey = customLayoutKey(q)
                val qRaw = sp.safeGetString(qKey, null)
                if (qRaw == null || CustomLayoutConfig.decode(qRaw) == null) {
                    val inherited = customLayoutForPage(q)
                    val inhEncoded = inherited.encode()
                    cachedCustomLayoutRaws[q] = inhEncoded
                    cachedCustomLayouts[q] = inherited
                    editor.putString(qKey, inhEncoded)
                }
            }
        }
        cachedCustomLayoutRaws[page] = encoded
        cachedCustomLayouts[page] = normalized
        editor.putString(customLayoutKey(page), encoded)
        // Use the new slot count even though the editor has not yet published the layout.
        for ((index, actions) in changedPages) {
            require(index in 0 until pageCount)
            val count = if (index == page) normalized.totalSlots else customLayoutForPage(index).totalSlots
            editor.putString(pageKey(index, true, count), actions.take(count).joinToString(",") { it.id })
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
    }

    /** 第 1 页自定义布局配置（键数 / 四角归属 / 同边权重）；未保存或损坏时回落到「均衡弹性 10 键」。 */
    override var customLayout: CustomLayoutConfig
        get() = customLayoutForPage(0)
        set(v) = setCustomLayoutForPage(0, v)

    /** 指定页当前生效的自定义布局；预设模式下为 null。 */
    override fun activeCustomLayoutForPage(page: Int): CustomLayoutConfig? =
        if (customLayoutEnabled) customLayoutForPage(page) else null

    /** 当前已启用全部页的自定义布局列表；预设模式下为空列表。 */
    override fun activeCustomLayouts(): List<CustomLayoutConfig> =
        if (customLayoutEnabled) List(buttonPageCount) { customLayoutForPage(it) } else emptyList()

    /** 当前生效的第 1 页自定义布局；预设模式下为 null。 */
    override val activeCustomLayout: CustomLayoutConfig?
        get() = activeCustomLayoutForPage(0)

    /** 当前布局的槽位总数（自定义布局取第 1 页四边键数之和，否则取预设键数）。 */
    override val activeSlotCount: Int
        get() = activeCustomLayoutForPage(0)?.totalSlots ?: buttonCount

    /** 键位页数 1..4。默认 1 页，对老用户零侵入。 */
    override var buttonPageCount: Int
        get() = coerceButtonPageCount(sp.safeGetInt("buttonPageCount", 1))
        set(v) = sp.edit().putInt("buttonPageCount", coerceButtonPageCount(v)).apply()

    /** 副页点击功能键后是否自动回到第 1 页。默认开启。 */
    override var buttonPageAutoReturn: Boolean
        get() = sp.safeGetBoolean("buttonPageAutoReturn", true)
        set(v) = sp.edit().putBoolean("buttonPageAutoReturn", v).apply()

    /** 锁定面板位置：开启后允许不放移动键，并拒绝拖动面板（设置页「重置位置」仍可归位）。 */
    override var panelPositionLocked: Boolean
        get() = sp.safeGetBoolean("panelPositionLocked", false)
        set(v) = sp.edit().putBoolean("panelPositionLocked", v).apply()

    /**
     * 第 [page] 页的存储键。第 1 页沿用旧版 `buttons_<count>`（向后兼容）；
     * 副页与自定义布局使用独立键，且都以 `buttons` 开头以触发服务端订阅刷新。
     */
    private fun pageKey(page: Int, custom: Boolean, count: Int): String = when {
        custom -> "buttonsCustom_p$page"
        page == 0 -> "buttons_$count"
        else -> "buttons_p${page}_$count"
    }

    private fun rawPage(page: Int, custom: Boolean, count: Int): String? {
        val key = pageKey(page, custom, count)
        return when {
            sp.contains(key) -> sp.safeGetString(key, null)
            !custom && page == 0 && sp.contains("buttons") -> sp.safeGetString("buttons", null)
            else -> null
        }
    }

    private data class PagesSignature(
        val layouts: List<CustomLayoutConfig>,
        val presetCount: Int,
        val locked: Boolean,
        val rawPages: List<String?>,
    )
    private var pagesSignature: PagesSignature? = null
    private var cachedPages: List<List<PadAction>>? = null

    private fun readPages(pageCount: Int): PagesSignature {
        val custom = customLayoutEnabled
        val layouts = if (custom) List(pageCount) { customLayoutForPage(it) } else emptyList()
        val count = buttonCount
        val raw = List(pageCount) { page -> rawPage(page, custom, count) }
        return PagesSignature(layouts, count, panelPositionLocked, raw)
    }

    private fun PagesSignature.decode(): List<List<PadAction>> = rawPages.mapIndexed { page, raw ->
        val layout = layouts.getOrNull(page)
        when {
            layout != null -> decodePageSlots(
                raw, layout.totalSlots, customDefaultPageButtons(layout, page, rawPages.size),
            )
            page == 0 -> decodeButtonSlotsUnguarded(raw, presetCount)
            else -> decodePageSlots(raw, presetCount, secondaryPageDefaults(presetCount))
        }
    }

    override fun buttonPages(): List<List<PadAction>> {
        val signature = readPages(buttonPageCount)
        val cached = cachedPages
        if (cached != null && pagesSignature == signature) return cached

        val repaired = repairButtonPages(signature.decode(), signature.locked)
        pagesSignature = signature
        cachedPages = repaired
        return repaired
    }

    /** 写入第 [page] 页（0 起）。越界页被忽略。 */
    override fun setButtonPage(page: Int, list: List<PadAction>) {
        if (page !in 0 until BUTTON_PAGE_MAX) return
        val custom = activeCustomLayoutForPage(page)
        val count = custom?.totalSlots ?: buttonCount
        val encoded = list.take(count).joinToString(",") { it.id }
        sp.edit().putString(pageKey(page, custom != null, count), encoded).apply()
        pagesSignature = null
        cachedPages = null
        if (custom == null && page == 0) {
            cachedButtonsCount = -1
            cachedButtonsRaw = null
            cachedButtonsList = null
        }
    }

    /** 一次写入多页（用于模板 / 镜像 / 修复后的整体落盘）。 */
    override fun setButtonPages(pages: List<List<PadAction>>) = writeButtonPages(pages, sp.edit())

    /** Publish the lock change together with any move-key repairs. Returns whether pages changed. */
    override fun applyPanelPositionLock(locked: Boolean): Boolean {
        val editor = sp.edit().putBoolean("panelPositionLocked", locked)
        if (!locked && panelPositionLocked) {
            val current = buttonPages()
            val repaired = repairButtonPages(current, positionLocked = false)
            if (current != repaired) {
                writeButtonPages(repaired, editor)
                return true
            }
        }
        editor.apply()
        return false
    }

    private fun writeButtonPages(pages: List<List<PadAction>>, editor: SharedPreferences.Editor) {
        val isCustom = customLayoutEnabled
        val presetCount = buttonCount
        pages.take(BUTTON_PAGE_MAX).forEachIndexed { p, list ->
            val count = if (isCustom) customLayoutForPage(p).totalSlots else presetCount
            editor.putString(pageKey(p, isCustom, count), list.take(count).joinToString(",") { it.id })
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
        cachedButtonsCount = -1
        cachedButtonsRaw = null
        cachedButtonsList = null
    }

    /** 读出全部 [BUTTON_PAGE_MAX] 页（含未启用页）的按键，供模板 / 镜像 / 键数变更整体变换。 */
    override fun allStoredButtonPages(): List<List<PadAction>> {
        val isCustom = customLayoutEnabled
        val presetCount = buttonCount
        val pageCount = buttonPageCount
        val enabled = buttonPages()
        return List(BUTTON_PAGE_MAX) { p ->
            if (p < pageCount) {
                enabled[p]
            } else {
                val cfg = if (isCustom) customLayoutForPage(p) else null
                val count = cfg?.totalSlots ?: presetCount
                val raw = rawPage(p, isCustom, count)
                decodePageSlots(
                    raw,
                    count,
                    if (cfg != null) customDefaultPageButtons(cfg, p, pageCount) else secondaryPageDefaults(count),
                )
            }
        }
    }

    /**
     * 修改页数并立即把守卫修复后的结果落盘（例如 1→2 页时在第 1 页补一颗翻页键）。
     */
    override fun applyButtonPageCount(newCount: Int) {
        val oldCount = buttonPageCount
        val target = coerceButtonPageCount(newCount)
        if (target == oldCount) return
        val signature = readPages(target)
        val raw = signature.decode()
        val locked = signature.locked
        val withNext = if (oldCount <= 1 && target > 1) {
            ensureFirstPageHasNextKey(raw, locked)
        } else {
            raw
        }
        val repaired = repairButtonPages(withNext, locked)
        val editor = sp.edit().putInt("buttonPageCount", target)
        repaired.forEachIndexed { p, list ->
            if (list != raw[p]) {
                val key = pageKey(p, signature.layouts.isNotEmpty(), signature.presetCount)
                editor.putString(key, list.joinToString(",") { it.id })
            }
        }
        editor.apply()
        pagesSignature = null
        cachedPages = null
    }
}
