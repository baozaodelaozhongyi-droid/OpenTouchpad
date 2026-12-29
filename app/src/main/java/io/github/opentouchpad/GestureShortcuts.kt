package io.github.opentouchpad

import android.app.AlertDialog
import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GestureOverlayView
import android.view.MotionEvent
import android.widget.Toast
import java.io.File

internal object GestureShortcuts {
    private const val MIN_RECORD_LENGTH_DP = 40f
    private const val RECORD_FADE_OFFSET_MS = 300_000L

    private var cachedFile: File? = null
    private var cacheLoaded = false
    @Volatile private var cachedTemplates: Map<String, List<List<Pair<Float, Float>>>> = emptyMap()

    private fun library(context: Context) = GestureLibraries.fromFile(File(context.filesDir, "assist-gestures"))

    private fun extractNormalizedStroke(gesture: Gesture): List<Pair<Float, Float>> {
        val raw = gesture.strokes.firstOrNull()?.points ?: return emptyList()
        return GesturePaths.normalize((0 until raw.size - 1 step 2).map { raw[it] to raw[it + 1] })
    }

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
                extractNormalizedStroke(gesture).takeIf { it.isNotEmpty() }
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

    fun hasTemplates(context: Context): Boolean = templates(context).values.any { it.isNotEmpty() }

    fun preload(context: Context) {
        val appContext = context.applicationContext
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        worker.execute { runCatching { templates(appContext) } }
        worker.shutdown()
    }

    fun record(
        context: Context,
        name: String,
        showTrackedDialog: (AlertDialog) -> Unit,
        strokeColor: Int? = null,
        onSaved: () -> Unit,
    ) {
        var recorded: Gesture? = null
        val minLenPx = MIN_RECORD_LENGTH_DP * context.resources.displayMetrics.density
        val overlay = GestureOverlayView(context).apply {
            minimumHeight = (240 * resources.displayMetrics.density).toInt()
            gestureStrokeType = GestureOverlayView.GESTURE_STROKE_TYPE_SINGLE
            gestureStrokeLengthThreshold = minLenPx * 0.5f
            setFadeEnabled(true)
            fadeOffset = RECORD_FADE_OFFSET_MS
            if (strokeColor != null) {
                gestureColor = strokeColor
                uncertainGestureColor = strokeColor
            }
            addOnGestureListener(object : GestureOverlayView.OnGestureListener {
                override fun onGestureStarted(overlay: GestureOverlayView, event: MotionEvent) {
                    recorded = null
                }

                override fun onGesture(overlay: GestureOverlayView, event: MotionEvent) = Unit

                override fun onGestureEnded(overlay: GestureOverlayView, event: MotionEvent) {
                    val strokes = overlay.gesture?.strokes?.takeIf { it.isNotEmpty() }
                    recorded = strokes?.let { list ->
                        Gesture().apply { list.forEach(::addStroke) }
                    }
                }

                override fun onGestureCancelled(overlay: GestureOverlayView, event: MotionEvent) {
                    recorded = null
                }
            })
            // Keep mHandleGestureActions enabled in AOSP GestureOverlayView so touchUp retains
            // the drawn stroke for RECORD_FADE_OFFSET_MS instead of clearing it immediately.
            addOnGesturePerformedListener { _, _ -> }
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.assist_draw_gesture)
            .setView(overlay)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.assist_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val gesture = recorded
                if (gesture == null || gesture.length < minLenPx || extractNormalizedStroke(gesture).isEmpty()) {
                    Toast.makeText(context, R.string.assist_gesture_too_short, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (save(context, name, gesture)) {
                    dialog.dismiss()
                    onSaved()
                } else {
                    Toast.makeText(context, R.string.assist_gesture_save_failed, Toast.LENGTH_SHORT).show()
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

    fun match(points: List<Pair<Float, Float>>): String? =
        GesturePaths.matchBest(points, cachedTemplates)

    fun match(context: Context, points: List<Pair<Float, Float>>): String? =
        GesturePaths.matchBest(points, templates(context))

    fun matchBound(context: Context, points: List<Pair<Float, Float>>, prefs: Prefs): String? {
        val boundTemplates = templates(context).filterKeys { prefs.gestureAction(it) != null }
        return GesturePaths.matchBest(points, boundTemplates)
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
