package io.github.opentouchpad

import android.app.AlertDialog
import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GestureOverlayView
import java.io.File

internal object GestureShortcuts {
    private var cachedFile: File? = null
    private var cacheLoaded = false
    @Volatile private var cachedTemplates: Map<String, List<List<Pair<Float, Float>>>> = emptyMap()

    private fun library(context: Context) = GestureLibraries.fromFile(File(context.filesDir, "assist-gestures"))

    @Synchronized
    private fun templates(context: Context): Map<String, List<List<Pair<Float, Float>>>> {
        val file = File(context.filesDir, "assist-gestures")
        if (cacheLoaded && cachedFile == file) return cachedTemplates
        cachedFile = file
        cacheLoaded = true
        val store = library(context)
        if (!store.load()) {
            cachedTemplates = emptyMap()
            return cachedTemplates
        }
        cachedTemplates = store.gestureEntries.associateWith { name ->
            store.getGestures(name).mapNotNull { gesture ->
                val raw = gesture.strokes.firstOrNull()?.points ?: return@mapNotNull null
                GesturePaths.normalize((0 until raw.size - 1 step 2).map { raw[it] to raw[it + 1] })
            }
        }
        return cachedTemplates
    }

    @Synchronized
    private fun refresh(context: Context) {
        cacheLoaded = false
        templates(context)
    }

    fun names(context: Context): List<String> = templates(context).keys.sorted()

    fun preload(context: Context) {
        val appContext = context.applicationContext
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        worker.execute { runCatching { templates(appContext) } }
        worker.shutdown()
    }

    fun record(context: Context, name: String, showTrackedDialog: (AlertDialog) -> Unit, onSaved: () -> Unit) {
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
                if (save(context, name, gesture)) {
                    dialog.dismiss()
                    onSaved()
                }
            }
        }
        showTrackedDialog(dialog)
    }

    internal fun save(context: Context, name: String, gesture: Gesture): Boolean {
        val store = library(context)
        store.load()
        store.removeEntry(name)
        store.addGesture(name, gesture)
        if (!store.save()) return false
        refresh(context)
        return true
    }

    fun match(points: List<Pair<Float, Float>>): String? {
        val candidate = GesturePaths.normalize(points)
        return cachedTemplates.mapNotNull { (name, gestures) ->
            val score = gestures.minOfOrNull { gesture ->
                GesturePaths.distance(candidate, gesture)
            } ?: Float.POSITIVE_INFINITY
            if (score < 0.16f) name to score else null
        }.minByOrNull { it.second }?.first
    }

    fun remove(context: Context, name: String, prefs: Prefs) {
        val store = library(context)
        if (store.load()) {
            store.removeEntry(name)
            if (!store.save()) return
            refresh(context)
        }
        prefs.clearGestureAction(name)
    }
}
