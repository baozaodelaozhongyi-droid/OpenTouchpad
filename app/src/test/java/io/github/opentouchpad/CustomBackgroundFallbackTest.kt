package io.github.opentouchpad

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomBackgroundFallbackTest {

    private class CountingSyntheticStream(
        private val totalBytes: Long,
        private val failAfterBytes: Long = Long.MAX_VALUE,
        private val onChunkRead: (bytesReadSoFar: Long) -> Unit = {},
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= failAfterBytes) throw IOException("Synthetic read failure")
            if (bytesRead >= totalBytes) return -1
            val remaining = (totalBytes - bytesRead).coerceAtMost(len.toLong()).toInt()
            for (i in 0 until remaining) {
                b[off + i] = ((bytesRead + i) and 0x7F).toByte()
            }
            bytesRead += remaining
            onChunkRead(bytesRead)
            return remaining
        }
    }

    @Test
    fun copyStreamWithBudgetHandlesExactBoundaryOverflowAndEmptyStreams() {
        val exactPayload = ByteArray(128) { (it * 3).toByte() }
        val exactOut = ByteArrayOutputStream()
        assertEquals(
            FallbackStreamCopyStatus.OK,
            copyStreamWithBudget(
                input = ByteArrayInputStream(exactPayload),
                output = exactOut,
                maxBytes = 128L,
                chunkSize = 32,
            ),
        )
        assertArrayEquals(exactPayload, exactOut.toByteArray())

        // Huge synthetic stream stops immediately once budget + 1 byte is observed.
        val oversized = CountingSyntheticStream(totalBytes = 10_000_000L)
        val overflowOut = ByteArrayOutputStream()
        assertEquals(
            FallbackStreamCopyStatus.EXCEEDED_BUDGET,
            copyStreamWithBudget(
                input = oversized,
                output = overflowOut,
                maxBytes = 128L,
                chunkSize = 32,
            ),
        )
        assertTrue("Oversized read must stop promptly at budget+1", oversized.bytesRead <= 129L)

        assertEquals(
            FallbackStreamCopyStatus.EMPTY,
            copyStreamWithBudget(
                input = ByteArrayInputStream(ByteArray(0)),
                output = ByteArrayOutputStream(),
                maxBytes = 128L,
                chunkSize = 32,
            ),
        )

        val zeroBudgetStream = CountingSyntheticStream(totalBytes = 64L)
        assertEquals(
            FallbackStreamCopyStatus.EXCEEDED_BUDGET,
            copyStreamWithBudget(
                input = zeroBudgetStream,
                output = ByteArrayOutputStream(),
                maxBytes = 0L,
                chunkSize = 16,
            ),
        )
        assertEquals(0L, zeroBudgetStream.bytesRead)
    }

    @Test
    fun copyStreamWithBudgetChecksSlotEpochCancellationPerChunk() {
        val epoch = BackgroundSlotEpoch()
        val stale = epoch.beginSave()
        val preCancelledStream = CountingSyntheticStream(totalBytes = 1024L)
        epoch.beginSave() // supersedes stale before copy begins

        assertEquals(
            FallbackStreamCopyStatus.CANCELLED,
            copyStreamWithBudget(
                input = preCancelledStream,
                output = ByteArrayOutputStream(),
                maxBytes = 1024L,
                chunkSize = 32,
                isCancelled = { !epoch.isCurrent(stale) },
            ),
        )
        assertEquals(0L, preCancelledStream.bytesRead)

        val active = epoch.beginSave()
        var superseded = false
        val midCancelledStream = CountingSyntheticStream(totalBytes = 4096L) { readSoFar ->
            if (!superseded && readSoFar >= 64L) {
                superseded = true
                epoch.runClear { true }
            }
        }
        assertEquals(
            FallbackStreamCopyStatus.CANCELLED,
            copyStreamWithBudget(
                input = midCancelledStream,
                output = ByteArrayOutputStream(),
                maxBytes = 4096L,
                chunkSize = 32,
                isCancelled = { !epoch.isCurrent(active) },
            ),
        )
        assertTrue(
            "Mid-stream epoch cancellation must halt before reading whole stream (read=${midCancelledStream.bytesRead})",
            midCancelledStream.bytesRead in 64L..128L,
        )
    }

    @Test
    fun withBoundedTempStreamFileCleansUpAndPreservesOldTargetOnErrorsAndCancellation() {
        val root = Files.createTempDirectory("bg_fallback_test").toFile()
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val targetFile = File(root, "touchpad_custom_bg.webp").apply { writeBytes("existing-bg".toByteArray()) }
        val originalBytes = targetFile.readBytes()
        try {
            fun assertNoTempFilesLeft() {
                assertTrue(
                    "Expected no leftover temp files in cacheDir: ${cacheDir.listFiles()?.map { it.name }}",
                    cacheDir.listFiles().orEmpty().isEmpty(),
                )
                assertArrayEquals("Existing background file must remain untouched", originalBytes, targetFile.readBytes())
            }

            // 1. Valid small stream decodes and cleans up temp file afterward.
            var seenLength = -1L
            val decoded = withBoundedTempStreamFile(
                cacheDir = cacheDir,
                openStream = { ByteArrayInputStream(ByteArray(48) { 7 }) },
                maxBytes = 64L,
                chunkSize = 16,
            ) { file ->
                assertTrue(file.exists())
                seenLength = file.length()
                "decoded-ok"
            }
            assertEquals("decoded-ok", decoded)
            assertEquals(48L, seenLength)
            assertNoTempFilesLeft()

            // 2. Over-budget synthetic stream skips decode and cleans up temp file.
            var decodeCalled = false
            assertNull(
                withBoundedTempStreamFile(
                    cacheDir = cacheDir,
                    openStream = { CountingSyntheticStream(totalBytes = 1_000_000L) },
                    maxBytes = 64L,
                    chunkSize = 16,
                ) {
                    decodeCalled = true
                    "should-not-run"
                },
            )
            assertFalse(decodeCalled)
            assertNoTempFilesLeft()

            // 3. Pre-cancelled epoch never even opens stream or creates temp file.
            val epoch = BackgroundSlotEpoch()
            val staleEpoch = epoch.beginSave()
            epoch.beginSave()
            var streamOpened = false
            assertNull(
                withBoundedTempStreamFile(
                    cacheDir = cacheDir,
                    openStream = {
                        streamOpened = true
                        ByteArrayInputStream(ByteArray(16))
                    },
                    maxBytes = 64L,
                    chunkSize = 16,
                    isCancelled = { !epoch.isCurrent(staleEpoch) },
                ) { "should-not-run" },
            )
            assertFalse(streamOpened)
            assertNoTempFilesLeft()

            // 4. Mid-stream cancellation cleans up temp file and skips decode.
            val midEpoch = epoch.beginSave()
            assertNull(
                withBoundedTempStreamFile(
                    cacheDir = cacheDir,
                    openStream = {
                        CountingSyntheticStream(totalBytes = 512L) { readSoFar ->
                            if (readSoFar >= 32L) epoch.beginSave()
                        }
                    },
                    maxBytes = 512L,
                    chunkSize = 16,
                    isCancelled = { !epoch.isCurrent(midEpoch) },
                ) {
                    decodeCalled = true
                    "should-not-run"
                },
            )
            assertFalse(decodeCalled)
            assertNoTempFilesLeft()

            // 5. IOException mid-stream returns null and deletes temp file.
            assertNull(
                withBoundedTempStreamFile(
                    cacheDir = cacheDir,
                    openStream = { CountingSyntheticStream(totalBytes = 256L, failAfterBytes = 32L) },
                    maxBytes = 256L,
                    chunkSize = 16,
                ) {
                    decodeCalled = true
                    "should-not-run"
                },
            )
            assertFalse(decodeCalled)
            assertNoTempFilesLeft()

            // 6. Null stream or decode failure cleans up temp file.
            assertNull(withBoundedTempStreamFile(cacheDir, openStream = { null }, maxBytes = 64L) { "x" })
            assertNoTempFilesLeft()
            assertNull(
                withBoundedTempStreamFile(cacheDir, openStream = { ByteArrayInputStream(ByteArray(12) { 1 }) }, maxBytes = 64L) {
                    null
                },
            )
            assertNoTempFilesLeft()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun planFallbackDecodeSupportsHighMegapixelPhotosAndRejectsBombs() {
        // 200 MP phone camera photo (16320x12240) succeeds and downsamples safely.
        val photo200Mp = planFallbackDecode(16_320, 12_240, maxDim = 1920)
        assertNotNull(photo200Mp)
        assertEquals(8, photo200Mp!!.inSampleSize)
        assertTrue(photo200Mp.estimatedWidth.toLong() * photo200Mp.estimatedHeight.toLong() <= FALLBACK_BG_MAX_DECODED_PIXELS)

        // 108 MP and 12 MP photos succeed.
        assertNotNull(planFallbackDecode(12_000, 9_000, maxDim = 1920))
        assertNotNull(planFallbackDecode(4_000, 3_000, maxDim = 1920))

        // Decompression bombs and invalid dimensions are rejected before pixel allocation.
        assertNull(planFallbackDecode(20_000, 20_000, maxDim = 1920)) // 400 MP > 250 MP
        assertNull(planFallbackDecode(50_000, 100, maxDim = 1920)) // exceeds max source dim
        assertNull(planFallbackDecode(Int.MAX_VALUE, 4, maxDim = 1920))
        assertNull(planFallbackDecode(0, 100, maxDim = 1920))
        assertNull(planFallbackDecode(100, -1, maxDim = 1920))
        assertNull(planFallbackDecode(100, 100, maxDim = 0))

        // Tight decoded pixel budget increases inSampleSize until within budget.
        val tight = planFallbackDecode(400, 400, maxDim = 400, maxDecodedPixels = 10_000L)
        assertNotNull(tight)
        assertEquals(4, tight!!.inSampleSize)
        assertEquals(100, tight.estimatedWidth)
        assertEquals(100, tight.estimatedHeight)

        // Unsatisfiable small pixel budget returns null.
        assertNull(planFallbackDecode(400, 400, maxDim = 400, maxSourcePixels = 10_000L))
        assertNull(planFallbackDecode(400, 400, maxDim = 400, maxDecodedPixels = 0L))
    }

    @Test
    fun commitStagedFileSafelyNeverMovesExistingTargetOnFailure() {
        val root = Files.createTempDirectory("bg_commit_test").toFile()
        val stagingDir = File(root, CustomBackgroundManager.BACKUP_EXCLUDED_TMP_DIR).apply { mkdirs() }
        val target = File(root, "settings_custom_bg.webp")
        val oldBytes = "old-wallpaper".toByteArray()
        val newBytes = "new-wallpaper".toByteArray()
        try {
            // 1. Direct atomic rename replaces existing target cleanly.
            target.writeBytes(oldBytes)
            val tmp1 = File.createTempFile("bg_save_", ".tmp", stagingDir).apply { writeBytes(newBytes) }
            assertTrue(commitStagedFileSafely(tmp1, target))
            assertArrayEquals(newBytes, target.readBytes())
            assertFalse(tmp1.exists())

            // 2. When atomic rename fails, target is NEVER moved away and keeps its exact original bytes.
            target.writeBytes(oldBytes)
            val tmp2 = File.createTempFile("bg_save_", ".tmp", stagingDir).apply { writeBytes(newBytes) }
            var renameCalls = 0
            val ok2 = commitStagedFileSafely(tmp2, target) { src, dst ->
                renameCalls++
                assertEquals(tmp2, src)
                assertEquals(target, dst)
                false
            }
            assertFalse(ok2)
            assertEquals(1, renameCalls)
            assertArrayEquals(oldBytes, target.readBytes())
            assertTrue(tmp2.exists())

            // 3. Missing staged file fails without touching target.
            assertFalse(commitStagedFileSafely(File(stagingDir, "missing.tmp"), target))
            assertArrayEquals(oldBytes, target.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cleanupLegacyRootTempFilesRemovesOnlyLegacyBgTempFiles() {
        val root = Files.createTempDirectory("bg_legacy_tmp_test").toFile()
        try {
            val legacyTmp = File(root, "bg_save_12345.tmp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val gestures = File(root, "assist-gestures").apply { writeBytes(byteArrayOf(4, 5)) }
            val otherTmp = File(root, "notes.tmp").apply { writeBytes(byteArrayOf(6)) }
            val wallpaper = File(root, "settings_custom_bg.webp").apply { writeBytes(byteArrayOf(7)) }

            cleanupLegacyRootTempFiles(root)

            assertFalse(legacyTmp.exists())
            assertTrue(gestures.exists())
            assertTrue(otherTmp.exists())
            assertTrue(wallpaper.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun validateGestureStoreFileAcceptsOnlyWellFormedV1BinaryStores() {
        val root = Files.createTempDirectory("gesture_store_val").toFile()
        try {
            fun writeBin(name: String, block: java.io.DataOutputStream.() -> Unit): File =
                File(root, name).also { f ->
                    java.io.DataOutputStream(f.outputStream()).use(block)
                }

            // Valid empty v1 store
            assertTrue(validateGestureStoreFile(writeBin("empty_v1") { writeShort(1); writeInt(0) }))

            // Valid 1-entry, 1-gesture, 1-stroke, 2-point v1 store
            assertTrue(
                validateGestureStoreFile(
                    writeBin("valid_v1") {
                        writeShort(1)
                        writeInt(1)
                        writeUTF("home")
                        writeInt(1)
                        writeLong(42L)
                        writeInt(1)
                        writeInt(2)
                        repeat(2) { writeFloat(10f); writeFloat(20f); writeLong(100L) }
                    },
                ),
            )

            // Reject garbage, empty file, unknown version (where AOSP load() silently returns true),
            // truncated payload, negative counts, and trailing bytes.
            assertFalse(validateGestureStoreFile(File(root, "garbage").apply { writeText("not-a-valid-gesture-store") }))
            assertFalse(validateGestureStoreFile(File(root, "zero").apply { writeBytes(ByteArray(0)) }))
            assertFalse(validateGestureStoreFile(writeBin("v2") { writeShort(2); writeInt(0) }))
            assertFalse(validateGestureStoreFile(writeBin("neg_entries") { writeShort(1); writeInt(-1) }))
            assertFalse(validateGestureStoreFile(writeBin("truncated") {
                writeShort(1); writeInt(1); writeUTF("a"); writeInt(1); writeLong(1L); writeInt(1); writeInt(5)
                writeFloat(0f) // missing remaining bytes
            }))
            assertFalse(validateGestureStoreFile(writeBin("trailing") { writeShort(1); writeInt(0); writeByte(0) }))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun settingsDecodeFailureFlagClearsAutomaticallyWhenRevisionAdvances() {
        val currentRev = CustomBackgroundManager.settingsRevision
        try {
            assertFalse(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev))
            CustomBackgroundManager.markSettingsBgDecodeFailed(currentRev)
            assertTrue(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev))
            assertFalse(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev + 1L))
            // Marking a stale revision is ignored.
            CustomBackgroundManager.markSettingsBgDecodeFailed(currentRev + 999L)
            assertTrue(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev))
            assertFalse(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev + 999L))
        } finally {
            CustomBackgroundManager.clearSettingsBgDecodeFailedForTest()
        }
        assertFalse(CustomBackgroundManager.isSettingsBgDecodeFailed(currentRev))
    }
}
