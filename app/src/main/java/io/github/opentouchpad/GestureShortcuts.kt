package io.github.opentouchpad

import android.app.AlertDialog
import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GestureLibrary
import android.gesture.GestureOverlayView
import android.view.MotionEvent
import android.widget.Toast
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object GestureShortcuts {
    private const val STORE_FILE_NAME = "assist-gestures"
    private const val MIN_RECORD_LENGTH_DP = 40f
    private const val RECORD_FADE_OFFSET_MS = 300_000L

    private var cachedFile: File? = null
    private var cacheLoaded = false
    @Volatile private var cachedTemplates: Map<String, List<List<Pair<Float, Float>>>> = emptyMap()
    private val preloadInFlight = AtomicBoolean(false)
    private val preloadExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "OpenTouchpad-GesturePreload").apply { isDaemon = true }
        }
    }

    private fun storeFile(context: Context): File = File(context.filesDir, STORE_FILE_NAME)

    private fun library(file: File): GestureLibrary = GestureLibraries.fromFile(file)

    private fun extractNormalizedStroke(gesture: Gesture): List<Pair<Float, Float>> {
        val raw = gesture.strokes.firstOrNull()?.points ?: return emptyList()
        return GesturePaths.normalize((0 until raw.size - 1 step 2).map { raw[it] to raw[it + 1] })
    }

    private fun snapshotTemplates(store: GestureLibrary): Map<String, List<List<Pair<Float, Float>>>> =
        store.gestureEntries.associateWith { name ->
            store.getGestures(name).mapNotNull { gesture ->
                extractNormalizedStroke(gesture).takeIf { it.isNotEmpty() }
            }
        }

    @Synchronized
    private fun templates(context: Context): Map<String, List<List<Pair<Float, Float>>>> {
        val file = storeFile(context)
        if (cachedFile != file) {
            cachedFile = file
            cacheLoaded = false
            cachedTemplates = emptyMap()
        }
        if (cacheLoaded) return cachedTemplates
        if (!file.exists()) {
            cacheLoaded = true
            cachedTemplates = emptyMap()
            return cachedTemplates
        }
        val store = library(file)
        if (!store.load()) {
            // Do not cache a failed load as an empty library; preserve any last-known snapshot
            // so transient IO failures neither hide stored gestures nor poison future loads.
            return cachedTemplates
        }
        cachedTemplates = snapshotTemplates(store)
        cacheLoaded = true
        return cachedTemplates
    }

    @Synchronized
    private fun mutateStoreAtomically(
        context: Context,
        mutate: (GestureLibrary) -> Unit,
    ): Boolean {
        val target = storeFile(context)
        val stagingDir = File(context.filesDir, CustomBackgroundManager.BACKUP_EXCLUDED_TMP_DIR)
        if (!stagingDir.exists() && !stagingDir.mkdirs()) return false
        val tmpFile = runCatching { File.createTempFile("gestures_", ".tmp", stagingDir) }.getOrNull()
            ?: return false
        return try {
            val existed = target.exists()
            if (existed) {
                target.copyTo(tmpFile, overwrite = true)
            }
            val store = library(tmpFile)
            if (existed && !store.load()) {
                // Refuse to overwrite an existing library we could not read cleanly.
                return false
            }
            mutate(store)
            if (!store.save() || !tmpFile.exists() || tmpFile.length() == 0L) {
                return false
            }
            if (!commitStagedFileSafely(tmpFile, target, backupDir = stagingDir)) {
                return false
            }
            cachedFile = target
            cachedTemplates = snapshotTemplates(store)
            cacheLoaded = true
            true
        } catch (_: Exception) {
            false
        } finally {
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
        }
    }

    fun names(context: Context): List<String> = templates(context).keys.sorted()

    fun hasTemplates(context: Context): Boolean = templates(context).values.any { it.isNotEmpty() }

    fun preload(context: Context) {
        if (!preloadInFlight.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        preloadExecutor.execute {
            try {
                runCatching { templates(appContext) }
            } finally {
                preloadInFlight.set(false)
            }
        }
    }

    @Synchronized
    internal fun resetCacheForTest() {
        cachedFile = null
        cacheLoaded = false
        cachedTemplates = emptyMap()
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

    internal fun save(context: Context, name: String, gesture: Gesture): Boolean =
        mutateStoreAtomically(context) { store ->
            store.removeEntry(name)
            store.addGesture(name, gesture)
        }

    fun match(points: List<Pair<Float, Float>>): String? =
        GesturePaths.matchBest(points, cachedTemplates)

    fun match(context: Context, points: List<Pair<Float, Float>>): String? =
        GesturePaths.matchBest(points, templates(context))

    fun matchBound(context: Context, points: List<Pair<Float, Float>>, prefs: Prefs): String? {
        val boundTemplates = templates(context).filterKeys { prefs.gestureAction(it) != null }
        return GesturePaths.matchBest(points, boundTemplates)
    }

    @Synchronized
    fun remove(context: Context, name: String, prefs: Prefs): Boolean {
        val target = storeFile(context)
        if (!target.exists()) {
            cachedFile = target
            cachedTemplates = emptyMap()
            cacheLoaded = true
            prefs.clearGestureAction(name)
            return true
        }
        val removed = mutateStoreAtomically(context) { store ->
            store.removeEntry(name)
        }
        if (removed) {
            prefs.clearGestureAction(name)
        }
        return removed
    }
}
