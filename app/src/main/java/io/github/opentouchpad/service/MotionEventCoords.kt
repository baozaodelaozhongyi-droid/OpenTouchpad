package io.github.opentouchpad.service

import android.os.Build
import android.view.MotionEvent

internal fun motionEventTimeNs(e: MotionEvent): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        e.eventTimeNanos
    } else {
        e.eventTime * 1_000_000L
    }

internal fun eventRawX(e: MotionEvent, pointerIndex: Int): Float =
    if (pointerIndex <= 0) {
        e.rawX
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        e.getRawX(pointerIndex)
    } else {
        e.getX(pointerIndex) + (e.rawX - e.x)
    }

internal fun isPointerUpCanceled(e: MotionEvent): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        (e.flags and MotionEvent.FLAG_CANCELED) != 0

internal fun eventRawY(e: MotionEvent, pointerIndex: Int): Float =
    if (pointerIndex <= 0) {
        e.rawY
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        e.getRawY(pointerIndex)
    } else {
        e.getY(pointerIndex) + (e.rawY - e.y)
    }
