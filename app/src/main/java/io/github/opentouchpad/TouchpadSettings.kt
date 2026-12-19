package io.github.opentouchpad

/** Settings views resolve this target for each command so reconnects never leave a stale service. */
internal interface TouchpadSettingsTarget {
    fun reload()
    fun previewDivider(page: Int, layout: CustomLayoutConfig)
    fun updatePanelGeometry()
    fun updatePanelAppearance()
    fun updateTouchRingAppearance()
    fun updateBallAppearance()
    fun updateBallColor()
    fun updateThemeAppearance() {
        updatePanelAppearance()
        updateBallColor()
        updateTouchRingAppearance()
        updateRadialMenuAppearance()
    }
    fun updateRadialMenuAppearance()
    fun updateCursorAppearance(previewHand: Boolean = false)
    fun toggleMinimize()
    fun syncKeyboardMinimize(animate: Boolean = true)
}

/** Main-thread events. The visible screen owns its subscription independently of service lifetime. */
internal class PanelSizeEvents {
    private var listener: ((Int, Int) -> Unit)? = null

    fun subscribe(onResize: (Int, Int) -> Unit): () -> Unit {
        listener = onResize
        return { if (listener === onResize) listener = null }
    }

    fun publish(widthDp: Int, extraHeightDp: Int) {
        listener?.invoke(widthDp, extraHeightDp)
    }
}

internal val panelSizeEvents = PanelSizeEvents()
