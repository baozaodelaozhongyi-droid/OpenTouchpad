package io.github.opentouchpad

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException

internal const val FALLBACK_BG_MAX_STREAM_BYTES: Long = 64L * 1024L * 1024L
internal const val FALLBACK_BG_COPY_CHUNK_BYTES: Int = 16 * 1024
// Allows high-megapixel phone photos (up to 200 MP, e.g. 16320x12240) while blocking decode bombs.
internal const val FALLBACK_BG_MAX_SOURCE_PIXELS: Long = 250_000_000L
internal const val FALLBACK_BG_MAX_SOURCE_DIM: Int = 32_768
internal const val FALLBACK_BG_MAX_DECODED_PIXELS: Long = 16_000_000L

internal enum class FallbackStreamCopyStatus { OK, EMPTY, EXCEEDED_BUDGET, CANCELLED }

internal data class FallbackDecodePlan(val inSampleSize: Int, val estimatedWidth: Int, val estimatedHeight: Int)

internal fun copyStreamWithBudget(
    input: InputStream,
    output: OutputStream,
    maxBytes: Long = FALLBACK_BG_MAX_STREAM_BYTES,
    chunkSize: Int = FALLBACK_BG_COPY_CHUNK_BYTES,
    isCancelled: () -> Boolean = { false },
): FallbackStreamCopyStatus {
    if (isCancelled()) return FallbackStreamCopyStatus.CANCELLED
    if (maxBytes <= 0L) return FallbackStreamCopyStatus.EXCEEDED_BUDGET
    val buf = ByteArray(chunkSize.coerceAtLeast(1))
    var total = 0L
    while (true) {
        if (isCancelled()) return FallbackStreamCopyStatus.CANCELLED
        val remaining = maxBytes - total
        val toRead = if (remaining >= buf.size.toLong()) buf.size else (remaining + 1L).toInt()
        val read = input.read(buf, 0, toRead)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) return FallbackStreamCopyStatus.EXCEEDED_BUDGET
        output.write(buf, 0, read)
    }
    return when {
        isCancelled() -> FallbackStreamCopyStatus.CANCELLED
        total > 0L -> FallbackStreamCopyStatus.OK
        else -> FallbackStreamCopyStatus.EMPTY
    }
}

internal fun planFallbackDecode(
    srcWidth: Int,
    srcHeight: Int,
    maxDim: Int,
    maxSourcePixels: Long = FALLBACK_BG_MAX_SOURCE_PIXELS,
    maxSourceDim: Int = FALLBACK_BG_MAX_SOURCE_DIM,
    maxDecodedPixels: Long = FALLBACK_BG_MAX_DECODED_PIXELS,
): FallbackDecodePlan? {
    if (srcWidth <= 0 || srcHeight <= 0 || maxDim <= 0 ||
        maxSourcePixels <= 0L || maxSourceDim <= 0 || maxDecodedPixels <= 0L ||
        srcWidth > maxSourceDim || srcHeight > maxSourceDim
    ) return null
    val sourcePixels = srcWidth.toLong() * srcHeight.toLong()
    if (sourcePixels <= 0L || sourcePixels > maxSourcePixels) return null

    var inSample = 1
    val maxSrc = maxOf(srcWidth, srcHeight)
    while (maxSrc / (inSample * 2) >= maxDim && inSample <= Int.MAX_VALUE / 2) inSample *= 2
    fun estDim(dim: Int, sample: Int): Long = ((dim.toLong() + sample - 1L) / sample).coerceAtLeast(1L)
    while (estDim(srcWidth, inSample) * estDim(srcHeight, inSample) > maxDecodedPixels && inSample <= Int.MAX_VALUE / 2) {
        val next = inSample * 2
        if (estDim(srcWidth, next) == estDim(srcWidth, inSample) &&
            estDim(srcHeight, next) == estDim(srcHeight, inSample)
        ) break
        inSample = next
    }
    val estW = estDim(srcWidth, inSample)
    val estH = estDim(srcHeight, inSample)
    return if (estW * estH <= maxDecodedPixels) FallbackDecodePlan(inSample, estW.toInt(), estH.toInt()) else null
}

internal fun <T> withBoundedTempStreamFile(
    cacheDir: File,
    openStream: () -> InputStream?,
    maxBytes: Long = FALLBACK_BG_MAX_STREAM_BYTES,
    chunkSize: Int = FALLBACK_BG_COPY_CHUNK_BYTES,
    isCancelled: () -> Boolean = { false },
    decode: (File) -> T?,
): T? {
    if (isCancelled()) return null
    val tempCacheFile = File.createTempFile("bg_decode_", ".tmp", cacheDir)
    return try {
        val status = openStream()?.use { input ->
            FileOutputStream(tempCacheFile).use { output ->
                copyStreamWithBudget(input, output, maxBytes, chunkSize, isCancelled)
            }
        } ?: return null
        if (status != FallbackStreamCopyStatus.OK || isCancelled() ||
            !tempCacheFile.exists() || tempCacheFile.length() == 0L
        ) return null
        decode(tempCacheFile)
    } catch (_: IOException) {
        null
    } finally {
        tempCacheFile.delete()
    }
}

/**
 * Replaces [targetFile] with [tmpFile] without truncating [targetFile] in place.
 * Tries an atomic [File.renameTo] first; if that fails and [targetFile] exists, moves the
 * previous file to a temporary backup inside [backupDir], retries the rename, and restores
 * the previous file if replacement still fails.
 */
internal fun commitStagedFileSafely(
    tmpFile: File,
    targetFile: File,
    backupDir: File? = tmpFile.parentFile ?: targetFile.parentFile,
    rename: (File, File) -> Boolean = { src, dst -> src.renameTo(dst) },
): Boolean {
    if (!tmpFile.exists()) return false
    if (rename(tmpFile, targetFile)) return true
    if (!targetFile.exists()) return false
    val dir = backupDir ?: return false
    if (!dir.exists() && !dir.mkdirs()) return false
    val backupFile = runCatching { File.createTempFile("prev_", ".bak", dir) }.getOrNull() ?: return false
    backupFile.delete()
    if (!rename(targetFile, backupFile)) return false
    return if (rename(tmpFile, targetFile)) {
        backupFile.delete()
        true
    } else {
        rename(backupFile, targetFile)
        false
    }
}

/**
 * Pure-JVM per-slot epoch guard ensuring an in-flight background save cannot write stale pixels
 * back to disk after a clear or a newer image selection has occurred.
 */
internal class BackgroundSlotEpoch(private val postChange: () -> Unit = {}) {
    // Readers keep using the last successful file while a newer selection is in flight.
    @Volatile
    var committed: Long = 0L
        private set

    private var currentEpoch: Long = 0L

    @Synchronized
    fun beginSave(): Long = ++currentEpoch

    @Synchronized
    fun current(): Long = currentEpoch

    @Synchronized
    fun isCurrent(expectedEpoch: Long): Boolean = currentEpoch == expectedEpoch

    @Synchronized
    fun commitIfCurrent(expectedEpoch: Long, action: () -> Boolean): Boolean? {
        if (currentEpoch != expectedEpoch) return null
        if (!action()) return false
        committed = currentEpoch
        postChange()
        return true
    }

    @Synchronized
    fun runClear(action: () -> Boolean): Boolean = commitIfCurrent(++currentEpoch, action) == true
}

/**
 * 自定义背景图片管理：支持触控板面板与主设置界面选取本地图片作为背景。
 * - 纯本地离线处理，零网络请求，零危险权限；
 * - 优先采用 Android 9+ (API 28+) ImageDecoder，原生支持 HEIC/HEIF/WebP/PNG/JPEG 及自动 EXIF 矫正；
 * - 兼容低版本与单次流读取降级方案（含系统原生 ExifInterface 旋转矫正），杜绝 ContentProvider 二次开流异常；
 * - 自动进行安全下采样（Downsampling），防止大图导致 OOM；
 * - 采用高效率 WebP（质量 90）持久化存储在应用私有文件目录，同时无缝兼容读取旧版 PNG 文件。
 */
object CustomBackgroundManager {
    private const val TAG = "CustomBgManager"
    internal const val BACKUP_EXCLUDED_TMP_DIR = "tmp"
    private const val TOUCHPAD_BG_WEBP = "touchpad_custom_bg.webp"
    private const val SETTINGS_BG_WEBP = "settings_custom_bg.webp"
    private const val TOUCHPAD_BG_LEGACY_PNG = "touchpad_custom_bg.png"
    private const val SETTINGS_BG_LEGACY_PNG = "settings_custom_bg.png"

    private val touchpadBgEpoch = BackgroundSlotEpoch()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val settingsListeners = mutableSetOf<() -> Unit>()
    @Volatile private var settingsDecodeFailedRevision: Long = -1L
    private val settingsBgEpoch = BackgroundSlotEpoch {
        // Resolve listeners at delivery time. Never capture the activity that started the save.
        mainHandler.post { settingsListeners.toList().forEach { it() } }
    }

    internal val settingsRevision: Long get() = settingsBgEpoch.committed

    internal fun markSettingsBgDecodeFailed(revision: Long) {
        if (revision == settingsBgEpoch.committed) {
            settingsDecodeFailedRevision = revision
        }
    }

    internal fun isSettingsBgDecodeFailed(revision: Long): Boolean =
        settingsDecodeFailedRevision == revision

    internal fun clearSettingsBgDecodeFailedForTest() {
        settingsDecodeFailedRevision = -1L
    }

    /** Main thread only. A returning screen also checks settingsRevision in onStart. */
    internal fun observeSettingsBackground(listener: () -> Unit): () -> Unit {
        settingsListeners.add(listener)
        return { settingsListeners.remove(listener) }
    }

    fun beginTouchpadBgSave(): Long = touchpadBgEpoch.beginSave()

    fun beginSettingsBgSave(): Long = settingsBgEpoch.beginSave()

    fun currentTouchpadBgEpoch(): Long = touchpadBgEpoch.current()

    fun currentSettingsBgEpoch(): Long = settingsBgEpoch.current()

    private fun slotEpochFor(targetFile: File): BackgroundSlotEpoch? = when (targetFile.name) {
        TOUCHPAD_BG_WEBP, TOUCHPAD_BG_LEGACY_PNG -> touchpadBgEpoch
        SETTINGS_BG_WEBP, SETTINGS_BG_LEGACY_PNG -> settingsBgEpoch
        else -> null
    }

    private fun resolveExistingOrDefault(dir: File, primary: String, legacy: String): File {
        val webp = File(dir, primary)
        if (webp.exists() && webp.length() > 0L) return webp
        val png = File(dir, legacy)
        if (png.exists() && png.length() > 0L) return png
        return webp
    }

    fun getTouchpadBgFile(context: Context): File =
        resolveExistingOrDefault(context.filesDir, TOUCHPAD_BG_WEBP, TOUCHPAD_BG_LEGACY_PNG)

    fun getSettingsBgFile(context: Context): File =
        resolveExistingOrDefault(context.filesDir, SETTINGS_BG_WEBP, SETTINGS_BG_LEGACY_PNG)

    fun getTouchpadBgSaveFile(context: Context): File =
        File(context.filesDir, TOUCHPAD_BG_WEBP)

    fun getSettingsBgSaveFile(context: Context): File =
        File(context.filesDir, SETTINGS_BG_WEBP)

    fun hasTouchpadBg(context: Context): Boolean =
        getTouchpadBgFile(context).let { it.exists() && it.length() > 0 }

    fun hasSettingsBg(context: Context): Boolean =
        getSettingsBgFile(context).let { it.exists() && it.length() > 0 }

    fun clearTouchpadBg(context: Context): Boolean = touchpadBgEpoch.runClear {
        val a = clearBackground(File(context.filesDir, TOUCHPAD_BG_WEBP))
        val b = clearBackground(File(context.filesDir, TOUCHPAD_BG_LEGACY_PNG))
        a && b
    }

    fun clearSettingsBg(context: Context): Boolean = settingsBgEpoch.runClear {
        val a = clearBackground(File(context.filesDir, SETTINGS_BG_WEBP))
        val b = clearBackground(File(context.filesDir, SETTINGS_BG_LEGACY_PNG))
        a && b
    }

    /**
     * 将从系统图片选择器获取的 Uri 解析、安全下采样后以高效 WebP 保存到目标私有文件。
     */
    fun saveBackgroundFromUri(
        context: Context,
        uri: Uri,
        targetFile: File,
        maxDim: Int = 1920,
        expectedEpoch: Long? = null,
    ): Boolean {
        val slotEpoch = slotEpochFor(targetFile)
        val effectiveEpoch = expectedEpoch ?: slotEpoch?.beginSave()
        val isCancelled: () -> Boolean = {
            slotEpoch != null && effectiveEpoch != null && !slotEpoch.isCurrent(effectiveEpoch)
        }
        if (isCancelled()) return false
        var decodedBitmap: Bitmap? = null
        try {
            val cr = context.contentResolver

            // 1. Android 9+ (API 28+) 优先使用系统原生 ImageDecoder：
            // - 原生支持 HEIC / HEIF、WebP、PNG、JPEG、AVIF 等全格式容器；
            // - 原生自动根据 EXIF 元数据矫正竖拍/横拍旋转角度；
            // - 单次流解析，直接在解码阶段按硬件比例安全缩放，杜绝 OOM；
            // - 规避某些机型 ContentProvider 临时 Uri 无法重复 openInputStream 的问题。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val source = ImageDecoder.createSource(cr, uri)
                    decodedBitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        if (isCancelled()) throw CancellationException("Background save superseded")
                        val srcW = info.size.width
                        val srcH = info.size.height
                        val maxSrc = maxOf(srcW, srcH)
                        if (maxSrc > maxDim && maxSrc > 0) {
                            val scale = maxDim.toFloat() / maxSrc
                            val targetW = (srcW * scale).toInt().coerceAtLeast(1)
                            val targetH = (srcH * scale).toInt().coerceAtLeast(1)
                            decoder.setTargetSize(targetW, targetH)
                        }
                        // 强制指定为软件位图，否则压缩时硬件位图不支持 compress
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                } catch (e: Throwable) {
                    if (!isCancelled()) {
                        // Provider exception messages and causes can contain the original URI.
                        Log.w(TAG, "ImageDecoder failed (${e.javaClass.simpleName}), trying cached stream")
                    }
                    decodedBitmap = null
                }
            }

            if (isCancelled()) {
                decodedBitmap?.recycle()
                decodedBitmap = null
                return false
            }

            // 2. 降级方案（API < 28 或 ImageDecoder 解码失败时）：
            // 先将输入流单次有界拷贝到应用内部沙箱临时缓存文件中，再通过本地文件路径安全探测尺寸、解码并应用 EXIF 旋转。
            if (decodedBitmap == null) {
                decodedBitmap = decodeFromTempStreamViaBitmapFactory(
                    cr = cr,
                    uri = uri,
                    cacheDir = context.cacheDir,
                    maxDim = maxDim,
                    isCancelled = isCancelled,
                ) ?: return false
            }

            if (isCancelled()) {
                decodedBitmap?.recycle()
                decodedBitmap = null
                return false
            }

            val bmp = decodedBitmap ?: return false
            val parentDir = targetFile.parentFile ?: context.filesDir
            val stagingDir = File(parentDir, BACKUP_EXCLUDED_TMP_DIR).apply { mkdirs() }
            val tmpFile = File.createTempFile("bg_save_", ".tmp", stagingDir)
            try {
                val compressed = try {
                    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                    val webpOk = FileOutputStream(tmpFile, false).use { fos ->
                        val ok = bmp.compress(format, 90, fos)
                        if (ok) runCatching { fos.fd.sync() }
                        ok
                    }
                    if (webpOk) {
                        true
                    } else {
                        // Truncate on fallback so partial WebP bytes are never concatenated with PNG output.
                        FileOutputStream(tmpFile, false).use { fos ->
                            val ok = bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
                            if (ok) runCatching { fos.fd.sync() }
                            ok
                        }
                    }
                } finally {
                    bmp.recycle()
                    decodedBitmap = null
                }
                if (!compressed || !tmpFile.exists() || tmpFile.length() == 0L) {
                    return false
                }

                val commitAction: () -> Boolean = {
                    if (!commitStagedFileSafely(tmpFile, targetFile, backupDir = stagingDir)) {
                        false
                    } else {
                        // Remove legacy PNG after committing the new WebP successfully.
                        if (targetFile.name == TOUCHPAD_BG_WEBP) {
                            clearBackground(File(parentDir, TOUCHPAD_BG_LEGACY_PNG))
                        } else if (targetFile.name == SETTINGS_BG_WEBP) {
                            clearBackground(File(parentDir, SETTINGS_BG_LEGACY_PNG))
                        }
                        true
                    }
                }
                return if (slotEpoch != null && effectiveEpoch != null) {
                    slotEpoch.commitIfCurrent(effectiveEpoch, commitAction) ?: false
                } else {
                    commitAction()
                }
            } finally {
                if (tmpFile.exists()) {
                    tmpFile.delete()
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Background import failed (${e.javaClass.simpleName})")
            decodedBitmap?.recycle()
            return false
        }
    }

    internal fun decodeFromTempStreamViaBitmapFactory(
        cr: ContentResolver,
        uri: Uri,
        cacheDir: File,
        maxDim: Int,
        maxBytes: Long = FALLBACK_BG_MAX_STREAM_BYTES,
        maxSourcePixels: Long = FALLBACK_BG_MAX_SOURCE_PIXELS,
        maxSourceDim: Int = FALLBACK_BG_MAX_SOURCE_DIM,
        maxDecodedPixels: Long = FALLBACK_BG_MAX_DECODED_PIXELS,
        isCancelled: () -> Boolean = { false },
    ): Bitmap? = withBoundedTempStreamFile(
        cacheDir = cacheDir,
        openStream = { cr.openInputStream(uri) },
        maxBytes = maxBytes,
        isCancelled = isCancelled,
    ) { tempCacheFile ->
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tempCacheFile.absolutePath, boundsOptions)
        val plan = planFallbackDecode(
            srcWidth = boundsOptions.outWidth,
            srcHeight = boundsOptions.outHeight,
            maxDim = maxDim,
            maxSourcePixels = maxSourcePixels,
            maxSourceDim = maxSourceDim,
            maxDecodedPixels = maxDecodedPixels,
        ) ?: return@withBoundedTempStreamFile null
        if (isCancelled()) return@withBoundedTempStreamFile null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = plan.inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBmp = BitmapFactory.decodeFile(tempCacheFile.absolutePath, decodeOptions)
            ?: return@withBoundedTempStreamFile null
        if (isCancelled()) {
            rawBmp.recycle()
            return@withBoundedTempStreamFile null
        }
        val oriented = applyExifOrientationIfNeeded(rawBmp, tempCacheFile.absolutePath)
        if (isCancelled()) {
            oriented.recycle()
            return@withBoundedTempStreamFile null
        }
        downscaleIfExceedsMaxDim(oriented, maxDim)
    }

    internal fun downscaleIfExceedsMaxDim(bitmap: Bitmap, maxDim: Int): Bitmap {
        val srcW = bitmap.width
        val srcH = bitmap.height
        val maxSrc = maxOf(srcW, srcH)
        if (maxSrc <= maxDim || maxDim <= 0) return bitmap
        val scale = maxDim.toFloat() / maxSrc
        val targetW = (srcW * scale).toInt().coerceAtLeast(1)
        val targetH = (srcH * scale).toInt().coerceAtLeast(1)
        val scaled = runCatching {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        }.getOrNull() ?: return bitmap
        if (scaled !== bitmap) {
            bitmap.recycle()
        }
        return scaled
    }

    @SuppressLint("ExifInterface")
    internal fun applyExifOrientationIfNeeded(bitmap: Bitmap, filePath: String): Bitmap {
        val degrees = runCatching {
            val exif = android.media.ExifInterface(filePath)
            val orientation = exif.getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL,
            )
            resolveExifRotationDegrees(orientation)
        }.getOrDefault(0)
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrNull() ?: return bitmap
        if (rotated !== bitmap) {
            bitmap.recycle()
        }
        return rotated
    }

    internal data class DecodedBackground(
        val bitmap: Bitmap,
        val reachedCeiling: Boolean,
    )

    /**
     * 从私有文件加载背景 Bitmap，自动进行精确下采样以控制内存与显存（无缝支持 WebP 与旧版 PNG）。
     * - API 28+ 优先采用 ImageDecoder.setTargetSize 精确按需缩放（保持 ALLOCATOR_SOFTWARE 与 MEMORY_POLICY_LOW_RAM：
     *   不透明图片自动以 RGB_565 2B/px 解码，内存与 GPU 纹理采样带宽减半；含 Alpha 透明通道图片自动保持 ARGB_8888）；
     * - 失败或低版本自动降级到 BitmapFactory（首选 RGB_565，含透明通道图片自动回升 ARGB_8888）。
     */
    fun loadBackgroundBitmap(targetFile: File, maxDim: Int = 1920): Bitmap? {
        if (!targetFile.exists() || targetFile.length() == 0L) return null
        val safeMaxDim = maxDim.coerceAtLeast(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val decoded = runCatching {
                val source = ImageDecoder.createSource(targetFile)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val maxSrc = maxOf(srcW, srcH)
                    if (maxSrc > safeMaxDim && srcW > 0 && srcH > 0) {
                        val scale = safeMaxDim.toFloat() / maxSrc
                        val targetW = (srcW * scale).toInt().coerceIn(1, srcW)
                        val targetH = (srcH * scale).toInt().coerceIn(1, srcH)
                        decoder.setTargetSize(targetW, targetH)
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
            }.getOrNull()
            if (decoded != null) return decoded
        }
        return loadBackgroundBitmapViaFactory(targetFile, safeMaxDim)
    }

    internal fun loadBackgroundBitmapViaFactory(targetFile: File, safeMaxDim: Int): Bitmap? {
        return runCatching {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(targetFile.absolutePath, boundsOptions)
            val maxSrc = maxOf(boundsOptions.outWidth, boundsOptions.outHeight)
            var inSample = 1
            while (maxSrc / (inSample * 2) >= safeMaxDim) {
                inSample *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(targetFile.absolutePath, decodeOptions)
        }.getOrNull()
    }

    /**
     * 按 Center-Crop 最小覆盖尺寸加载触控板背景，既大幅削减默认小尺寸触控板的位图内存，
     * 又确保竖屏长图/超宽图在任意焦点裁切下保持 >= 1:1 清晰度不发糊；
     * API 28+ 启用 MEMORY_POLICY_LOW_RAM（API 26–27 使用首选 RGB_565），使不透明壁纸显存与纹理带宽再减半，
     * 同时对含透明通道的图片自动保留 ARGB_8888。
     */
    internal fun loadBackgroundBitmapForCrop(
        targetFile: File,
        targetW: Int,
        targetH: Int,
        maxLongEdge: Int = 1200,
    ): DecodedBackground? {
        if (!targetFile.exists() || targetFile.length() == 0L) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            var reachedCeiling = true
            val decoded = runCatching {
                val source = ImageDecoder.createSource(targetFile)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val plan = computeCenterCropDecodeSize(srcW, srcH, targetW, targetH, maxLongEdge)
                    reachedCeiling = plan.reachedCeiling
                    if (plan.targetWidth in 1 until srcW || plan.targetHeight in 1 until srcH) {
                        decoder.setTargetSize(plan.targetWidth, plan.targetHeight)
                    }
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
            }.getOrNull()
            if (decoded != null) {
                return DecodedBackground(decoded, reachedCeiling)
            }
        }
        return loadBackgroundBitmapForCropViaFactory(targetFile, targetW, targetH, maxLongEdge)
    }

    internal fun loadBackgroundBitmapForCropViaFactory(
        targetFile: File,
        targetW: Int,
        targetH: Int,
        maxLongEdge: Int = 1200,
    ): DecodedBackground? {
        return runCatching {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(targetFile.absolutePath, boundsOptions)
            val srcW = boundsOptions.outWidth
            val srcH = boundsOptions.outHeight
            if (srcW <= 0 || srcH <= 0) return@runCatching null
            val plan = computeCenterCropDecodeSize(srcW, srcH, targetW, targetH, maxLongEdge)
            var inSample = 1
            while (srcW / (inSample * 2) >= plan.targetWidth && srcH / (inSample * 2) >= plan.targetHeight) {
                inSample *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = inSample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val raw = BitmapFactory.decodeFile(targetFile.absolutePath, decodeOptions) ?: return@runCatching null
            val bmp = if (raw.width > plan.targetWidth * 1.35f || raw.height > plan.targetHeight * 1.35f) {
                val scaled = runCatching {
                    Bitmap.createScaledBitmap(raw, plan.targetWidth, plan.targetHeight, true)
                }.getOrNull()
                if (scaled != null) {
                    if (scaled !== raw) raw.recycle()
                    scaled
                } else {
                    raw
                }
            } else {
                raw
            }
            DecodedBackground(bmp, plan.reachedCeiling)
        }.getOrNull()
    }

    /**
     * 清除自定义背景图片文件。
     */
    fun clearBackground(targetFile: File): Boolean {
        return runCatching {
            if (targetFile.exists()) targetFile.delete() else true
        }.getOrDefault(false)
    }
}
