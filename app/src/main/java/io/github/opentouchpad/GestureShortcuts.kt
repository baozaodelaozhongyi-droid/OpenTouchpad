package io.github.opentouchpad

import android.app.AlertDialog
import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureOverlayView
import android.gesture.GestureLibraries
import java.io.File

internal object GestureShortcuts {
    private fun library(context: Context) = GestureLibraries.fromFile(File(context.filesDir, "assist-gestures"))

    fun names(context: Context): List<String> = library(context).let {
        if (it.load()) it.gestureEntries.sorted() else emptyList()
    }

    fun record(context: Context, name: String, onSaved: () -> Unit) {
        var recorded: Gesture? = null
        val overlay = GestureOverlayView(context).apply {
            minimumHeight = (240 * resources.displayMetrics.density).toInt()
            gestureStrokeType = GestureOverlayView.GESTURE_STROKE_TYPE_SINGLE
            addOnGesturePerformedListener { _, gesture -> recorded = gesture }
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.assist_draw_gesture)
            .setView(overlay)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.assist_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val gesture = recorded ?: return@setOnClickListener
                if (gesture.length < 60 * context.resources.displayMetrics.density) return@setOnClickListener
                val store = library(context)
                store.load()
                store.removeEntry(name)
                store.addGesture(name, gesture)
                if (store.save()) {
                    dialog.dismiss()
                    onSaved()
                }
            }
        }
        dialog.show()
    }

    fun match(context: Context, points: List<Pair<Float, Float>>): String? {
        val candidate = GesturePaths.normalize(points)
        val store = library(context)
        if (!store.load()) return null
        return store.gestureEntries.mapNotNull { name ->
            val score = store.getGestures(name).minOfOrNull { gesture ->
                val raw = gesture.strokes.firstOrNull()?.points ?: return@minOfOrNull Float.POSITIVE_INFINITY
                val template = (raw.indices step 2).map { raw[it] to raw[it + 1] }
                GesturePaths.distance(candidate, GesturePaths.normalize(template))
            } ?: Float.POSITIVE_INFINITY
            if (score < 0.16f) name to score else null
        }.minByOrNull { it.second }?.first
    }

    fun remove(context: Context, name: String) {
        val store = library(context)
        if (store.load()) {
            store.removeEntry(name)
            store.save()
        }
    }
}
