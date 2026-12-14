package io.github.opentouchpad.service

import android.view.View
import android.view.WindowManager

/** Callers retain ownership on failure and decide whether to abort or remove the overlay. */
internal fun WindowManager.trySetOverlayTouchable(
    view: View,
    params: WindowManager.LayoutParams,
    touchable: Boolean,
): Boolean {
    val previous = params.flags
    val mask = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    val next = if (touchable) previous and mask.inv() else previous or mask
    if (previous == next) return true
    params.flags = next
    return try {
        updateViewLayout(view, params)
        true
    } catch (_: RuntimeException) {
        params.flags = previous
        false
    }
}
