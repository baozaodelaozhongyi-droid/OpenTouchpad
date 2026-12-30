package io.github.opentouchpad

import android.app.AlertDialog
import android.content.Context
import android.gesture.Gesture
import android.gesture.GestureLibraries
import android.gesture.GestureLibrary
import android.gesture.GestureOverlayView
import android.view.MotionEvent
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private const val GESTURE_STORE_FORMAT_VERSION_V1 = 1
private const val GESTURE_STORE_MAX_ENTRIES = 10_000
private const val GESTURE_STORE_MAX_GESTURES_PER_ENTRY = 1_000
private const val GESTURE_STORE_MAX_STROKES_PER_GESTURE = 1_000
private const val GESTURE_STORE_MAX_POINTS_PER_STROKE = 100_000
private const val GESTURE_POINT_BYTES = 16L // float x (4) + float y (4) + long timestamp (8)

/**
 * Strictly validates an AOSP `GestureStore` v1 binary file before handing it to
 * `GestureLibrary.load()`, because AOSP silently returns without throwing (and
 * `FileGestureLibrary.load()` returns `true` with 0 entries) on unknown format versions.
 */
internal fun validateGestureStoreFile(file: File): Boolean {
    if (!file.isFile) return false
    val length = file.length()
    if (length < 6L) return false // short version (2) + int entryCount (4)
    return try {
        var remaining = length
        DataInputStream(BufferedInputStream(FileInputStream(file))).use { input ->
            val version = input.readShort().toInt()
            remaining -= 2L
            if (version != GESTURE_STORE_FORMAT_VERSION_V1) return false
            val entryCount = input.readInt()
            remaining -= 4L
            if (entryCount !in 0..GESTURE_STORE_MAX_ENTRIES) return false
            val scratch = ByteArray(1024)
            repeat(entryCount) {
                val utfByteLen = input.readUnsignedShort()
                remaining -= 2L
                if (utfByteLen.toLong() > remaining) return false
                // Skip name bytes after bounds check while ensuring exact framing; GestureLibrary.load() decodes UTF.
                if (!skipExactBytes(input, utfByteLen.toLong(), scratch)) return false
                remaining -= utfByteLen.toLong()
                if (remaining < 4L) return false
                val gestureCount = input.readInt()
                remaining -= 4L
                if (gestureCount !in 0..GESTURE_STORE_MAX_GESTURES_PER_ENTRY) return false
                repeat(gestureCount) {
                    if (remaining < 12L) return false // long id (8) + int strokeCount (4)
                    input.readLong()
                    val strokeCount = input.readInt()
                    remaining -= 12L
                    if (strokeCount !in 0..GESTURE_STORE_MAX_STROKES_PER_GESTURE) return false
                    repeat(strokeCount) {
                        if (remaining < 4L) return false
                        val pointCount = input.readInt()
                        remaining -= 4L
                        if (pointCount !in 0..GESTURE_STORE_MAX_POINTS_PER_STROKE) return false
                        val pointBytes = pointCount.toLong() * GESTURE_POINT_BYTES
                        if (pointBytes > remaining) return false
                        if (!skipExactBytes(input, pointBytes, scratch)) return false
                        remaining -= pointBytes
                    }
                }
            }
            remaining == 0L && input.read() == -1
        }
    } catch (_: EOFException) {
        false
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private fun skipExactBytes(input: DataInputStream, count: Long, scratch: ByteArray): Boolean {
    var left = count
    while (left > 0L) {
        val toRead = minOf(left, scratch.size.toLong()).toInt()
        val n = input.read(scratch, 0, toRead)
        if (n <= 0) return false
        left -= n.toLong()
    }
    return true
}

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
        if (!validateGestureStoreFile(file)) {
            // Do not cache invalid/unknown/unreadable stores as empty; preserve last-known snapshot.
            return cachedTemplates
        }
        val store = library(file)
        if (runCatching { store.load() }.getOrDefault(false) != true) {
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
                if (!validateGestureStoreFile(tmpFile)) {
                    // Refuse to overwrite an existing library with unknown version or corrupt/truncated data.
                    return false
                }
            }
            val store = library(tmpFile)
            if (existed && runCatching { store.load() }.getOrDefault(false) != true) {
                // Refuse to overwrite an existing library we could not read cleanly.
                return false
            }
            mutate(store)
            if (!store.save() || !validateGestureStoreFile(tmpFile)) {
                return false
            }
            if (!commitStagedFileSafely(tmpFile, target)) {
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
