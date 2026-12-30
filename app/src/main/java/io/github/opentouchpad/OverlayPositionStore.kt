package io.github.opentouchpad

import android.content.SharedPreferences

/** Public overlay position settings for touchpad panel and floating ball across orientations. */
interface OverlayPositionSettings {
    var padX: Int
    var padY: Int
    fun setPadPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int = 0,
        screenH: Int = 0,
        panelW: Int = 0,
        panelH: Int = 0,
    )
    fun getPadX(landscape: Boolean): Int
    fun setPadX(landscape: Boolean, v: Int)
    fun getPadY(landscape: Boolean): Int
    fun setPadY(landscape: Boolean, v: Int)

    var ballX: Int
    var ballY: Int
    fun setBallPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int = 0,
        screenH: Int = 0,
        ballSize: Int = 0,
    )
    fun getBallX(landscape: Boolean): Int
    fun setBallX(landscape: Boolean, v: Int)
    fun getBallY(landscape: Boolean): Int
    fun setBallY(landscape: Boolean, v: Int)

    fun resetPositions()
}

/**
 * Grouped store for portrait/landscape pixel and normalized-fraction overlay positions.
 * Unifies the mirrored persistence & fallback logic for both the touchpad panel and floating ball.
 */
internal class OverlayPositionStore(private val sp: SharedPreferences) : OverlayPositionSettings {
    private data class PositionChannel(
        val legacyXKey: String,
        val legacyYKey: String,
        val portraitXKey: String,
        val portraitYKey: String,
        val pixelKey: (landscape: Boolean, isY: Boolean) -> String,
        val fracKey: (landscape: Boolean, isY: Boolean) -> String,
        val clamp: (x: Int, y: Int, w: Int, h: Int, screenW: Int, screenH: Int) -> PanelPosition,
    )

    private fun setPosition(
        ch: PositionChannel,
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int,
        width: Int,
        height: Int,
    ) {
        val editor = sp.edit()
            .putInt(ch.pixelKey(landscape, false), x).putInt(ch.legacyXKey, x)
            .putInt(ch.pixelKey(landscape, true), y).putInt(ch.legacyYKey, y)
        if (screenW > 0 && width > 0) {
            editor.putFloat(ch.fracKey(landscape, false), encodeNormalizedPosition(x, screenW - width))
        }
        if (screenH > 0 && height > 0) {
            editor.putFloat(ch.fracKey(landscape, true), encodeNormalizedPosition(y, screenH - height))
        }
        editor.apply()
    }

    private fun getFrac(ch: PositionChannel, landscape: Boolean, isY: Boolean): Float {
        val v = sp.safeGetFloat(ch.fracKey(landscape, isY), -1f)
        if (v.isFinite() && v >= 0f) return v
        val hasLandscapeSpecificPixel = landscape && sp.safeGetInt(ch.pixelKey(true, isY), -1) >= 0
        if (landscape && !hasLandscapeSpecificPixel) {
            val portraitFrac = sp.safeGetFloat(ch.fracKey(false, isY), -1f)
            if (portraitFrac.isFinite() && portraitFrac >= 0f) return portraitFrac
        }
        return -1f
    }

    private fun getCoord(ch: PositionChannel, landscape: Boolean, isY: Boolean): Int {
        val v = sp.safeGetInt(ch.pixelKey(landscape, isY), -1)
        if (v >= 0) return v
        val legacyKey = if (isY) ch.legacyYKey else ch.legacyXKey
        val portraitKey = if (isY) ch.portraitYKey else ch.portraitXKey
        return if (landscape) sp.safeGetInt(portraitKey, sp.safeGetInt(legacyKey, -1)) else sp.safeGetInt(legacyKey, -1)
    }

    private fun setCoord(ch: PositionChannel, landscape: Boolean, isY: Boolean, v: Int) {
        val legacyKey = if (isY) ch.legacyYKey else ch.legacyXKey
        sp.edit().putInt(ch.pixelKey(landscape, isY), v).putInt(legacyKey, v).apply()
    }

    private fun resolvePosition(
        ch: PositionChannel,
        landscape: Boolean,
        width: Int,
        height: Int,
        screenW: Int,
        screenH: Int,
    ): PanelPosition? {
        val fracX = getFrac(ch, landscape, isY = false)
        val fracY = getFrac(ch, landscape, isY = true)
        val maxX = (screenW - width.coerceAtLeast(0)).coerceAtLeast(0)
        val maxY = (screenH - height.coerceAtLeast(0)).coerceAtLeast(0)
        val x = if (fracX >= 0f) decodeNormalizedPosition(fracX, maxX) else getCoord(ch, landscape, isY = false)
        val y = if (fracY >= 0f) decodeNormalizedPosition(fracY, maxY) else getCoord(ch, landscape, isY = true)
        if (x < 0 || y < 0) return null
        return ch.clamp(x, y, width, height, screenW, screenH)
    }

    /** 面板左上角坐标；-1 表示"自动贴在底部居中"。 */
    override var padX: Int
        get() = sp.safeGetInt("padX", -1)
        set(v) = sp.edit().putInt("padX", v).apply()

    override var padY: Int
        get() = sp.safeGetInt("padY", -1)
        set(v) = sp.edit().putInt("padY", v).apply()

    override fun setPadPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int,
        panelW: Int,
        panelH: Int,
    ) = setPosition(PAD_CHANNEL, landscape, x, y, screenW, screenH, panelW, panelH)

    fun resolvePadPosition(landscape: Boolean, panelW: Int, panelH: Int, screenW: Int, screenH: Int): PanelPosition? =
        resolvePosition(PAD_CHANNEL, landscape, panelW, panelH, screenW, screenH)

    override fun getPadX(landscape: Boolean): Int = getCoord(PAD_CHANNEL, landscape, isY = false)
    override fun setPadX(landscape: Boolean, v: Int) = setCoord(PAD_CHANNEL, landscape, isY = false, v = v)
    override fun getPadY(landscape: Boolean): Int = getCoord(PAD_CHANNEL, landscape, isY = true)
    override fun setPadY(landscape: Boolean, v: Int) = setCoord(PAD_CHANNEL, landscape, isY = true, v = v)

    /** Floating ball top-left coordinates; -1 means the default right-center position. */
    override var ballX: Int
        get() = sp.safeGetInt("ballX", -1)
        set(v) = sp.edit().putInt("ballX", v).apply()

    override var ballY: Int
        get() = sp.safeGetInt("ballY", -1)
        set(v) = sp.edit().putInt("ballY", v).apply()

    override fun setBallPosition(
        landscape: Boolean,
        x: Int,
        y: Int,
        screenW: Int,
        screenH: Int,
        ballSize: Int,
    ) = setPosition(BALL_CHANNEL, landscape, x, y, screenW, screenH, ballSize, ballSize)

    fun resolveBallPosition(landscape: Boolean, ballSize: Int, screenW: Int, screenH: Int): PanelPosition? =
        resolvePosition(BALL_CHANNEL, landscape, ballSize, ballSize, screenW, screenH)

    override fun getBallX(landscape: Boolean): Int = getCoord(BALL_CHANNEL, landscape, isY = false)
    override fun setBallX(landscape: Boolean, v: Int) = setCoord(BALL_CHANNEL, landscape, isY = false, v = v)
    override fun getBallY(landscape: Boolean): Int = getCoord(BALL_CHANNEL, landscape, isY = true)
    override fun setBallY(landscape: Boolean, v: Int) = setCoord(BALL_CHANNEL, landscape, isY = true, v = v)

    override fun resetPositions() {
        val editor = sp.edit()
            .putInt("padX", -1)
            .putInt("padY", -1)
            .putInt("ballX", -1)
            .putInt("ballY", -1)
        for (key in RESET_POSITION_KEYS) {
            editor.remove(key)
        }
        editor.apply()
    }

    private companion object {
        val PAD_CHANNEL = PositionChannel(
            legacyXKey = "padX",
            legacyYKey = "padY",
            portraitXKey = "padX_portrait",
            portraitYKey = "padY_portrait",
            pixelKey = ::panelPrefKey,
            fracKey = ::panelFracPrefKey,
            clamp = ::clampPanelPosition,
        )

        val BALL_CHANNEL = PositionChannel(
            legacyXKey = "ballX",
            legacyYKey = "ballY",
            portraitXKey = "ballX_portrait",
            portraitYKey = "ballY_portrait",
            pixelKey = ::floatingBallPrefKey,
            fracKey = ::floatingBallFracPrefKey,
            clamp = { x, y, w, _, screenW, screenH -> clampFloatingBallPosition(x, y, w, screenW, screenH) },
        )

        val RESET_POSITION_KEYS = listOf(
            "ballX_portrait", "ballX_landscape", "ballY_portrait", "ballY_landscape",
            "ballXFrac_portrait", "ballXFrac_landscape", "ballYFrac_portrait", "ballYFrac_landscape",
            "padX_portrait", "padX_landscape", "padY_portrait", "padY_landscape",
            "padXFrac_portrait", "padXFrac_landscape", "padYFrac_portrait", "padYFrac_landscape",
        )
    }
}
