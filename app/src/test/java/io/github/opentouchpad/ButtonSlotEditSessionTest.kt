package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonSlotEditSessionTest {

    private fun presetLayout(count: Int) = ButtonPageLayoutSnapshot(
        customLayoutEnabled = false,
        presetButtonCount = count,
        customLayout = null,
    )

    private fun customLayout(cfg: CustomLayoutConfig) = ButtonPageLayoutSnapshot(
        customLayoutEnabled = true,
        presetButtonCount = 16,
        customLayout = cfg,
    )

    private fun twoPresetPages(): List<List<PadAction>> = listOf(
        listOf(PadAction.MOVE_PANEL, PadAction.BACK, PadAction.HOME, PadAction.NEXT_PAGE),
        listOf(PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.SCROLL_UP, PadAction.NEXT_PAGE),
    )

    @Test
    fun capturesTargetPageAndCommitsWithoutOverwritingCurrentActivePage() {
        val session = ButtonSlotEditSession()
        val pages = twoPresetPages()
        val target = ButtonSlotEditTarget(
            page = 1,
            layout = presetLayout(4),
            slot = 0,
            originalAction = PadAction.VOLUME_UP,
        )

        val sid = session.begin(target = target, hadPendingAutoReturn = true)
        assertTrue(session.isEditing)
        assertTrue(session.hasDeferredAutoReturn)

        // While dialog is open, auto-return requests are paused and recorded.
        assertTrue(session.interceptAutoReturn(PageReturnPolicy.IMMEDIATE))
        assertTrue(session.shouldDeferScheduledPageReturn())

        // Even if the user flipped activePage to 0 while the dialog stayed open,
        // committing writes ONLY to captured target.page (1) and leaves page 0 intact.
        val result = session.validateAndCommit(
            sessionId = sid,
            picked = PadAction.SCREENSHOT,
            currentPages = pages,
            currentLayoutForTargetPage = presetLayout(4),
            positionLocked = false,
        )
        assertEquals(ButtonSlotCommitStatus.APPLIED, result.status)
        assertEquals(1, result.targetPage)
        assertNotNull(result.updatedPages)
        assertEquals(pages[0], result.updatedPages!![0])
        assertEquals(PadAction.SCREENSHOT, result.updatedPages!![1][0])

        // Duplicate commit inside same session is ignored.
        val duplicate = session.validateAndCommit(
            sessionId = sid,
            picked = PadAction.BACK,
            currentPages = result.updatedPages!!,
            currentLayoutForTargetPage = presetLayout(4),
            positionLocked = false,
        )
        assertEquals(ButtonSlotCommitStatus.INACTIVE_SESSION, duplicate.status)

        // Dialog end clears editing state and signals resuming paused auto-return.
        assertTrue(session.end(sessionId = sid, allowResumeAutoReturn = true))
        assertFalse(session.isEditing)
        assertFalse(session.hasDeferredAutoReturn)
        // Repeat dismiss is a safe no-op.
        assertFalse(session.end(sessionId = sid, allowResumeAutoReturn = true))
    }

    @Test
    fun staleTargetValidationCancelsCommitOnPageLayoutSlotOrOriginalActionChange() {
        val pages = twoPresetPages()

        // 1. Page count shrank so captured target.page no longer exists
        run {
            val session = ButtonSlotEditSession()
            val sid = session.begin(
                ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 0, originalAction = PadAction.VOLUME_UP),
                hadPendingAutoReturn = false,
            )
            val res = session.validateAndCommit(
                sessionId = sid,
                picked = PadAction.HOME,
                currentPages = listOf(pages[0]),
                currentLayoutForTargetPage = null,
                positionLocked = false,
            )
            assertEquals(ButtonSlotCommitStatus.STALE_TARGET, res.status)
            assertNull(res.updatedPages)
        }

        // 2. Layout switched from preset 4 to preset 8
        run {
            val session = ButtonSlotEditSession()
            val sid = session.begin(
                ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 0, originalAction = PadAction.VOLUME_UP),
                hadPendingAutoReturn = false,
            )
            val res = session.validateAndCommit(
                sessionId = sid,
                picked = PadAction.HOME,
                currentPages = listOf(defaultButtonsFor(8), defaultButtonsFor(8)),
                currentLayoutForTargetPage = presetLayout(8),
                positionLocked = false,
            )
            assertEquals(ButtonSlotCommitStatus.STALE_TARGET, res.status)
            assertNull(res.updatedPages)
        }

        // 3. Layout switched from preset to custom (or custom config changed)
        run {
            val cfgA = CustomLayoutConfig(topCount = 3, bottomCount = 3, leftCount = 2, rightCount = 2)
            val cfgB = cfgA.copy(topCount = 4)
            val customPages = listOf(
                List(cfgA.totalSlots) { if (it == 0) PadAction.MOVE_PANEL else PadAction.BACK },
            )
            val session = ButtonSlotEditSession()
            val sid = session.begin(
                ButtonSlotEditTarget(page = 0, layout = customLayout(cfgA), slot = 1, originalAction = PadAction.BACK),
                hadPendingAutoReturn = false,
            )
            val res = session.validateAndCommit(
                sessionId = sid,
                picked = PadAction.HOME,
                currentPages = customPages,
                currentLayoutForTargetPage = customLayout(cfgB),
                positionLocked = false,
            )
            assertEquals(ButtonSlotCommitStatus.STALE_TARGET, res.status)
            assertNull(res.updatedPages)
        }

        // 4. Original action at (page, slot) was externally modified before commit
        run {
            val session = ButtonSlotEditSession()
            val sid = session.begin(
                ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 0, originalAction = PadAction.VOLUME_UP),
                hadPendingAutoReturn = false,
            )
            val modifiedPages = listOf(
                pages[0],
                listOf(PadAction.LOCK_SCREEN, PadAction.VOLUME_DOWN, PadAction.SCROLL_UP, PadAction.NEXT_PAGE),
            )
            val res = session.validateAndCommit(
                sessionId = sid,
                picked = PadAction.HOME,
                currentPages = modifiedPages,
                currentLayoutForTargetPage = presetLayout(4),
                positionLocked = false,
            )
            assertEquals(ButtonSlotCommitStatus.STALE_TARGET, res.status)
            assertNull(res.updatedPages)
        }

        // 5. Slot index out of range
        run {
            val session = ButtonSlotEditSession()
            val sid = session.begin(
                ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 9, originalAction = PadAction.VOLUME_UP),
                hadPendingAutoReturn = false,
            )
            val res = session.validateAndCommit(
                sessionId = sid,
                picked = PadAction.HOME,
                currentPages = pages,
                currentLayoutForTargetPage = presetLayout(4),
                positionLocked = false,
            )
            assertEquals(ButtonSlotCommitStatus.STALE_TARGET, res.status)
            assertNull(res.updatedPages)
        }
    }

    @Test
    fun moveKeyGuardViolationAndStaleDialogEndCallbacksAreHandledCleanly() {
        val session = ButtonSlotEditSession()
        val pages = twoPresetPages()

        // Not editing -> auto-return is not intercepted
        assertFalse(session.interceptAutoReturn(PageReturnPolicy.DEBOUNCED))
        assertFalse(session.shouldDeferScheduledPageReturn())

        // Attempting to replace the sole MOVE_PANEL on page 0 when unlocked -> MOVE_KEY_GUARD_VIOLATED
        val sid1 = session.begin(
            ButtonSlotEditTarget(page = 0, layout = presetLayout(4), slot = 0, originalAction = PadAction.MOVE_PANEL),
            hadPendingAutoReturn = false,
        )
        val guardRes = session.validateAndCommit(
            sessionId = sid1,
            picked = PadAction.HOME,
            currentPages = pages,
            currentLayoutForTargetPage = presetLayout(4),
            positionLocked = false,
        )
        assertEquals(ButtonSlotCommitStatus.MOVE_KEY_GUARD_VIOLATED, guardRes.status)
        assertNull(guardRes.updatedPages)

        // Replace dialog with a new session (sid2) while auto-return was deferred on sid1
        assertTrue(session.interceptAutoReturn(PageReturnPolicy.DEBOUNCED))
        val sid2 = session.begin(
            ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 1, originalAction = PadAction.VOLUME_DOWN),
            hadPendingAutoReturn = false,
        )
        assertTrue(sid2 > sid1)
        assertTrue(session.hasDeferredAutoReturn)

        // Late dismiss callback from sid1 MUST be ignored and keep sid2 active
        assertFalse(session.end(sessionId = sid1, allowResumeAutoReturn = true))
        assertTrue(session.isEditing)
        assertEquals(sid2, session.activeSessionId)

        // Late commit from sid1 MUST be rejected
        val staleCommit = session.validateAndCommit(
            sessionId = sid1,
            picked = PadAction.BACK,
            currentPages = pages,
            currentLayoutForTargetPage = presetLayout(4),
            positionLocked = false,
        )
        assertEquals(ButtonSlotCommitStatus.INACTIVE_SESSION, staleCommit.status)

        // Programmatic dismiss with allowResumeAutoReturn = false clears deferred auto-return
        assertFalse(session.end(sessionId = null, allowResumeAutoReturn = false))
        assertFalse(session.isEditing)
        assertFalse(session.hasDeferredAutoReturn)

        // Reset clears everything cleanly
        session.begin(
            ButtonSlotEditTarget(page = 1, layout = presetLayout(4), slot = 2, originalAction = PadAction.SCROLL_UP),
            hadPendingAutoReturn = true,
        )
        session.reset()
        assertFalse(session.isEditing)
        assertFalse(session.hasDeferredAutoReturn)
    }
}
