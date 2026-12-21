package io.github.opentouchpad.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchpadBgMemoryControllerTest {

    private class FakeBitmap(
        val id: Int,
        val w: Int,
        val h: Int,
        var recycled: Boolean = false,
    )

    private class FakeScheduler(var nowMs: Long = 1_000L) : GestureDispatchScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val seq: Long,
            val runnable: Runnable,
        )

        private var nextSeq = 0L
        private val tasks = mutableListOf<ScheduledTask>()

        override fun post(r: Runnable) {
            tasks += ScheduledTask(nowMs, nextSeq++, r)
        }

        override fun postDelayed(r: Runnable, delayMs: Long) {
            tasks += ScheduledTask(nowMs + delayMs.coerceAtLeast(0L), nextSeq++, r)
        }

        override fun removeCallbacks(r: Runnable) {
            tasks.removeAll { it.runnable === r }
        }

        fun pendingCount(): Int = tasks.size

        fun advanceBy(deltaMs: Long) {
            val targetMs = nowMs + deltaMs.coerceAtLeast(0L)
            while (true) {
                val next = tasks
                    .filter { it.runAtMs <= targetMs }
                    .minWithOrNull(compareBy<ScheduledTask> { it.runAtMs }.thenBy { it.seq })
                    ?: break
                tasks.remove(next)
                if (next.runAtMs > nowMs) {
                    nowMs = next.runAtMs
                }
                next.runnable.run()
            }
            if (targetMs > nowMs) {
                nowMs = targetMs
            }
        }
    }

    private class Harness(
        var asyncBg: Boolean = false,
    ) {
        val scheduler = FakeScheduler()
        val pendingBgTasks = ArrayDeque<Runnable>()
        var canRelease = true
        var canApply = true
        var fileExists = true
        var nextDecodeCeiling = false
        var decodeReturnsNull = false
        var clearViewBitmapCount = 0
        var defaultUpsampleCount = 0
        val decodeRequests = mutableListOf<Triple<Int, Int, Int>>()
        val createdBitmaps = mutableListOf<FakeBitmap>()
        private var nextId = 1

        val state = TouchpadBgMemoryState<FakeBitmap>(
            scheduler = scheduler,
            dpToPx = { dp -> dp * 2 },
            canReleaseNow = { canRelease },
            onClearViewBitmap = { clearViewBitmapCount++ },
            hasBackgroundFile = { fileExists },
            decodeBackground = { targetW, targetH, maxLongEdge ->
                decodeRequests += Triple(targetW, targetH, maxLongEdge)
                if (decodeReturnsNull) {
                    null
                } else {
                    val bmp = FakeBitmap(nextId++, targetW, targetH)
                    createdBitmaps += bmp
                    DecodedBgHandle(bmp, reachedCeiling = nextDecodeCeiling)
                }
            },
            recycleBitmap = { it.recycled = true },
            onUpsample = { defaultUpsampleCount++ },
            bgExecutor = { r ->
                if (asyncBg) {
                    pendingBgTasks.addLast(r)
                } else {
                    r.run()
                    scheduler.advanceBy(0L)
                }
            },
            canApplyDecoded = { canApply },
        )

        fun drainNextBgTask() {
            val task = pendingBgTasks.removeFirstOrNull() ?: return
            task.run()
            scheduler.advanceBy(0L)
        }
    }

    @Test
    fun delayedReleaseFiresAfterReleaseDelayWhenSafeAndRecyclesBitmap() {
        val h = Harness()
        h.state.refreshPresence()
        assertTrue(h.state.hasTouchpadBg)

        val bmp = h.state.ensureLoadedForRect(400, 300)
        assertNotNull(bmp)
        assertEquals(400, h.state.decodedTargetW)
        assertEquals(300, h.state.decodedTargetH)

        h.canRelease = true
        h.state.scheduleRelease()
        assertEquals(1, h.scheduler.pendingCount())

        // 1ms before 4s deadline -> bitmap still alive
        h.scheduler.advanceBy(TouchpadBgMemoryController.RELEASE_DELAY_MS - 1L)
        assertSame(bmp, h.state.bitmap)
        assertFalse(bmp!!.recycled)
        assertEquals(0, h.clearViewBitmapCount)

        // At 4s -> view cleared and bitmap recycled
        h.scheduler.advanceBy(1L)
        assertNull(h.state.bitmap)
        assertTrue(bmp.recycled)
        assertEquals(1, h.clearViewBitmapCount)
        assertEquals(0, h.state.decodedTargetW)
        assertEquals(0, h.state.decodedTargetH)
        assertFalse(h.state.reachedCeiling)
    }

    @Test
    fun renderThreadSafetyGuardRefusesToRecycleWhenCanReleaseNowIsFalse() {
        val h = Harness()
        h.state.refreshPresence()
        val bmp = h.state.ensureLoadedForRect(400, 300)!!

        // Panel still visible or outgoing transition running -> canReleaseNow() is false
        h.canRelease = false
        h.state.scheduleRelease()
        h.scheduler.advanceBy(TouchpadBgMemoryController.RELEASE_DELAY_MS)

        assertSame(bmp, h.state.bitmap)
        assertFalse(bmp.recycled)
        assertEquals(0, h.clearViewBitmapCount)

        // Direct releaseIfSafe(false) also preserves bitmap
        h.state.releaseIfSafe(canRelease = false)
        assertSame(bmp, h.state.bitmap)
        assertFalse(bmp.recycled)
    }

    @Test
    fun cancelPendingReleasePreventsScheduledRecycleOnQuickReopen() {
        val h = Harness()
        h.state.refreshPresence()
        val bmp = h.state.ensureLoadedForRect(400, 300)!!

        h.canRelease = true
        h.state.scheduleRelease()
        h.scheduler.advanceBy(2_000L)
        h.state.cancelPendingRelease()
        assertEquals(0, h.scheduler.pendingCount())

        h.scheduler.advanceBy(10_000L)
        assertSame(bmp, h.state.bitmap)
        assertFalse(bmp.recycled)
        assertEquals(0, h.clearViewBitmapCount)
    }

    @Test
    fun upsampleDebounceCoalescesBurstsAndSkipsWhenNoBgOrAtCeiling() {
        val h = Harness()

        // Without touchpad bg -> skipped
        h.fileExists = false
        h.state.refreshPresence()
        h.state.scheduleUpsample()
        assertEquals(0, h.scheduler.pendingCount())

        // Enable bg and load (not at ceiling)
        h.fileExists = true
        h.nextDecodeCeiling = false
        h.state.refreshPresence()
        h.state.loadForRect(300, 200)

        // Burst of 3 scheduleUpsample calls coalesces into 1 firing after 200ms from last call
        var customCount = 0
        h.state.scheduleUpsample()
        h.scheduler.advanceBy(100L)
        h.state.scheduleUpsample { customCount++ }
        h.scheduler.advanceBy(100L)
        h.state.scheduleUpsample { customCount += 10 }
        assertEquals(1, h.scheduler.pendingCount())

        h.scheduler.advanceBy(TouchpadBgMemoryController.UPSAMPLE_DEBOUNCE_MS - 1L)
        assertEquals(0, customCount)
        assertEquals(0, h.defaultUpsampleCount)

        h.scheduler.advanceBy(1L)
        assertEquals(10, customCount)
        assertEquals(0, h.defaultUpsampleCount)

        // Default callback fires when scheduleUpsample() is used without override
        h.state.scheduleUpsample()
        h.scheduler.advanceBy(TouchpadBgMemoryController.UPSAMPLE_DEBOUNCE_MS)
        assertEquals(1, h.defaultUpsampleCount)

        // At ceiling -> scheduleUpsample is a no-op
        h.nextDecodeCeiling = true
        h.state.loadForRect(900, 600)
        assertTrue(h.state.reachedCeiling)
        h.state.scheduleUpsample()
        h.state.scheduleUpsample { customCount += 100 }
        assertEquals(0, h.scheduler.pendingCount())
    }

    @Test
    fun ensureLoadedForRectReloadsOnUpsampleNeedAndSkipsRedundantDecodes() {
        val h = Harness()
        h.state.refreshPresence()

        // First load at 300x200
        val first = h.state.ensureLoadedForRect(300, 200)!!
        assertEquals(1, h.decodeRequests.size)

        // Same or smaller size -> skips decode
        assertSame(first, h.state.ensureLoadedForRect(300, 200))
        assertSame(first, h.state.ensureLoadedForRect(260, 180))
        assertEquals(1, h.decodeRequests.size)

        // Significantly larger size (>1.25x threshold) -> reloads without synchronously recycling old bitmap
        val second = h.state.ensureLoadedForRect(600, 400)!!
        assertEquals(2, h.decodeRequests.size)
        assertFalse(first.recycled) // RenderThread safety: old bitmap left for GC/NativeAllocationRegistry
        assertEquals(600, second.w)

        // When reachedCeiling == true -> larger size does NOT trigger redundant decode
        h.nextDecodeCeiling = true
        val third = h.state.ensureLoadedForRect(1000, 700)!!
        assertEquals(3, h.decodeRequests.size)
        assertTrue(h.state.reachedCeiling)
        assertSame(third, h.state.ensureLoadedForRect(1400, 1000))
        assertEquals(3, h.decodeRequests.size)

        // Zero dimensions fall back to dpToPx(120) x dpToPx(90)
        h.state.releaseIfSafe(canRelease = true)
        h.nextDecodeCeiling = false
        h.state.loadForRect(0, 0)
        assertEquals(Triple(240, 180, TouchpadBgMemoryController.MAX_LONG_EDGE_PX), h.decodeRequests.last())
    }

    @Test
    fun maybeUpsampleReloadScreenOffTrimMemoryAndDestroyRespectLifecycleSafety() {
        val h = Harness()
        h.state.refreshPresence()
        h.state.loadForRect(300, 200)

        // maybeUpsample applies new bitmap only when full panel visible and upsample needed
        var applied: FakeBitmap? = null
        h.state.maybeUpsample(isFullPanelVisible = false, padW = 700, padH = 500) { applied = it }
        assertNull(applied)
        h.state.maybeUpsample(isFullPanelVisible = true, padW = 700, padH = 500) { applied = it }
        assertNotNull(applied)
        assertEquals(700, applied!!.w)

        // onScreenOff / onTrimMemory do NOT release while full panel is visible
        h.state.onScreenOff(isFullPanelVisible = true, hasRunningOutgoing = false)
        h.state.onTrimMemory(isFullPanelVisible = true, hasRunningOutgoing = false)
        assertNotNull(h.state.bitmap)
        assertFalse(h.state.bitmap!!.recycled)

        // onTrimMemory while hidden & running outgoing transition does NOT recycle
        h.state.onTrimMemory(isFullPanelVisible = false, hasRunningOutgoing = true)
        assertNotNull(h.state.bitmap)
        assertFalse(h.state.bitmap!!.recycled)

        // onScreenOff while hidden & no outgoing transition recycles safely
        val beforeScreenOff = h.state.bitmap!!
        h.state.onScreenOff(isFullPanelVisible = false, hasRunningOutgoing = false)
        assertNull(h.state.bitmap)
        assertTrue(beforeScreenOff.recycled)

        // reload while hidden with outgoing animation clears ref WITHOUT synchronously recycling
        h.state.loadForRect(400, 300)
        val outgoingBmp = h.state.bitmap!!
        h.state.reload(
            isFullPanelVisible = false,
            hasRunningOutgoing = true,
            padW = 400,
            padH = 300,
        ) { error("must not apply view when hidden") }
        assertNull(h.state.bitmap)
        assertFalse(outgoingBmp.recycled)

        // reload while visible applies decoded bitmap, then destroy recycles and cancels timers
        var reloadApplied: FakeBitmap? = null
        h.state.reload(
            isFullPanelVisible = true,
            hasRunningOutgoing = false,
            padW = 500,
            padH = 350,
        ) { reloadApplied = it }
        assertNotNull(reloadApplied)
        h.state.scheduleRelease()
        h.state.scheduleUpsample()
        assertEquals(2, h.scheduler.pendingCount())

        h.state.destroy()
        assertEquals(0, h.scheduler.pendingCount())
        assertNull(h.state.bitmap)
        assertTrue(reloadApplied!!.recycled)
    }

    @Test
    fun supersededQueuedRequestsSkipDecodeAndOnlyTheLatestCallbackRuns() {
        val h = Harness(asyncBg = true)
        h.state.refreshPresence()
        repeat(30) { i ->
            h.state.loadForRect(300 + i, 200 + i) { error("Superseded callback") }
        }
        var applied: FakeBitmap? = null
        h.state.loadForRect(310, 210) { applied = it } // reuse the larger request
        while (h.pendingBgTasks.isNotEmpty()) h.drainNextBgTask()
        assertEquals(listOf(Triple(329, 229, TouchpadBgMemoryController.MAX_LONG_EDGE_PX)), h.decodeRequests)
        assertSame(h.createdBitmaps.single(), applied)
        assertSame(applied, h.state.bitmap)
    }

    @Test
    fun clearReleaseAndDestroySkipQueuedDecodesBeforeOpeningTheFile() {
        for (action in 0..2) {
            val h = Harness(asyncBg = true)
            h.state.refreshPresence()
            h.state.loadForRect(500, 400) { error("Obsolete request applied") }
            when (action) {
                0 -> {
                    h.fileExists = false
                    h.state.refreshPresence()
                }
                1 -> h.state.releaseIfSafe(true)
                else -> h.state.destroy()
            }
            h.drainNextBgTask()
            assertTrue(h.decodeRequests.isEmpty())
            assertEquals(0, h.scheduler.pendingCount())
        }
    }

    @Test
    fun hiddenPanelRejectsCompletedBitmapAndCanLoadAgainOnReopen() {
        val h = Harness(asyncBg = true)
        h.state.refreshPresence()
        h.state.loadForRect(500, 400) { error("Hidden panel updated") }
        h.canApply = false
        h.drainNextBgTask()
        assertTrue(h.createdBitmaps.single().recycled)
        assertNull(h.state.bitmap)
        h.canApply = true
        h.state.ensureLoadedForRect(500, 400)
        h.drainNextBgTask()
        assertSame(h.createdBitmaps.last(), h.state.bitmap)
        assertFalse(h.state.bitmap!!.recycled)
    }

    @Test
    fun asyncBackgroundDecodeDiscardsAndRecyclesStaleResultsAfterClearSupersedeOrDestroy() {
        val h = Harness(asyncBg = true)
        h.state.refreshPresence()

        // 1. Decode runs on bgExecutor (not synchronously on caller thread)
        var appliedCount = 0
        var lastApplied: FakeBitmap? = null
        val immediate = h.state.ensureLoadedForRect(400, 300) { bmp ->
            appliedCount++
            lastApplied = bmp
        }
        assertNull("Decode must not block caller thread synchronously", immediate)
        assertEquals(1, h.pendingBgTasks.size)
        assertEquals(0, h.decodeRequests.size)

        // 2. Decode completes, then the file is cleared before the posted result is applied.
        h.pendingBgTasks.removeFirst().run()
        h.fileExists = false
        h.state.reload(
            isFullPanelVisible = true,
            hasRunningOutgoing = false,
            padW = 400,
            padH = 300,
        ) { bmp ->
            appliedCount++
            lastApplied = bmp
        }
        assertEquals(1, appliedCount)
        assertNull(lastApplied)

        h.scheduler.advanceBy(0L)
        assertNull("Stale decoded bitmap must not overwrite cleared state", h.state.bitmap)
        assertEquals(1, appliedCount)
        assertEquals(1, h.createdBitmaps.size)
        assertTrue("Stale decoded bitmap must be recycled to prevent memory leak", h.createdBitmaps[0].recycled)

        // 3. Newer larger decode supersedes older in-flight decode
        h.fileExists = true
        h.state.refreshPresence()
        h.state.loadForRect(300, 200) { bmp ->
            appliedCount++
            lastApplied = bmp
        }
        h.pendingBgTasks.removeFirst().run()
        h.state.loadForRect(700, 500) { bmp ->
            appliedCount++
            lastApplied = bmp
        }
        assertEquals(1, h.pendingBgTasks.size)

        // Older 300x200 finishes first -> stale -> recycled & ignored
        h.scheduler.advanceBy(0L)
        assertNull(h.state.bitmap)
        assertTrue(h.createdBitmaps[1].recycled)

        // Newer 700x500 finishes -> applied cleanly
        h.drainNextBgTask()
        assertSame(h.createdBitmaps[2], h.state.bitmap)
        assertSame(h.createdBitmaps[2], lastApplied)
        assertFalse(h.createdBitmaps[2].recycled)

        // 4. Destroy after decoding still lets the completion recycle the late result.
        h.state.loadForRect(900, 650) { appliedCount += 100 }
        h.pendingBgTasks.removeFirst().run()
        h.state.destroy()
        h.scheduler.advanceBy(0L)
        assertNull(h.state.bitmap)
        assertTrue(h.createdBitmaps[3].recycled)
        assertEquals(2, appliedCount)
    }

    @Test
    fun onlySuccessfulChangesAdvanceReadableRevision() {
        var events = 0
        val slot = io.github.opentouchpad.BackgroundSlotEpoch { events++ }
        val saved = slot.beginSave()
        assertEquals(true, slot.commitIfCurrent(saved) { true })
        val failed = slot.beginSave()
        assertEquals(saved, slot.committed)
        assertEquals(false, slot.commitIfCurrent(failed) { false })
        assertFalse(slot.runClear { false })
        assertNull(slot.commitIfCurrent(failed) { true })
        assertEquals(saved, slot.committed)
        assertEquals(1, events)
        assertTrue(slot.runClear { true })
        assertEquals(slot.current(), slot.committed)
        assertEquals(2, events)
    }

    @Test
    fun backgroundSlotEpochRejectsStaleCommitAfterClearOrNewerSave() {
        val epoch = io.github.opentouchpad.BackgroundSlotEpoch()
        val save1 = epoch.beginSave()
        var diskValue: String? = null

        // Clear happens while save1 is still decoding/compressing
        epoch.runClear { diskValue = null; true }

        val committed1 = epoch.commitIfCurrent(save1) {
            diskValue = "stale-image-1"
            true
        }
        assertNull("Save started before clear must be rejected", committed1)
        assertNull("Disk must remain cleared", diskValue)

        // Newer save2 starts, then save3 supersedes save2 before save2 commits
        val save2 = epoch.beginSave()
        val save3 = epoch.beginSave()
        assertNull(epoch.commitIfCurrent(save2) { diskValue = "image-2"; true })
        assertEquals(true, epoch.commitIfCurrent(save3) { diskValue = "image-3"; true })
        assertEquals("image-3", diskValue)
    }

    @Test
    fun asyncDecodeOnDedicatedSchedulerSurvivesUnrelatedInterruptClear() {
        val h = Harness(asyncBg = true)
        val unrelatedMainScheduler = FakeScheduler()
        h.state.refreshPresence()

        var applied: FakeBitmap? = null
        h.state.loadForRect(480, 320) { applied = it }
        assertEquals(1, h.pendingBgTasks.size)

        // Background decode finishes and posts completion onto the dedicated bg scheduler
        val bgTask = h.pendingBgTasks.removeFirst()
        bgTask.run()
        assertEquals(1, h.scheduler.pendingCount())

        // Simulate TouchpadService.onInterrupt() clearing its own main scheduler (must NOT drop bg completion)
        val unrelatedTask = Runnable {}
        unrelatedMainScheduler.postDelayed(unrelatedTask, 50L)
        unrelatedMainScheduler.removeCallbacks(unrelatedTask)
        assertEquals(0, unrelatedMainScheduler.pendingCount())

        // Dedicated bg scheduler still delivers the decoded bitmap without leaking or wedging inFlightGen
        assertEquals(1, h.scheduler.pendingCount())
        h.scheduler.advanceBy(0L)
        assertNotNull(applied)
        assertSame(applied, h.state.bitmap)
        assertFalse(applied!!.recycled)

        // Subsequent decode requests continue to work cleanly
        h.state.loadForRect(800, 600) { applied = it }
        h.drainNextBgTask()
        assertEquals(800, h.state.bitmap!!.w)
        assertSame(h.state.bitmap, applied)
    }
}
