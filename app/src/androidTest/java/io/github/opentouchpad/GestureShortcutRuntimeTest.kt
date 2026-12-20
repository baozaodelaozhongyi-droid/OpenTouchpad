package io.github.opentouchpad

import android.app.AlertDialog
import android.gesture.GestureOverlayView
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class GestureShortcutRuntimeTest {
    private fun currentDialog(activity: MainActivity): AlertDialog =
        MainActivity::class.java.getDeclaredField("activeDialog").apply { isAccessible = true }.get(activity) as AlertDialog

    private fun invokeDialog(activity: MainActivity, method: String) {
        MainActivity::class.java.getDeclaredMethod(method).apply { isAccessible = true }.invoke(activity)
    }

    private fun findInput(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findInput(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun findOverlay(view: View): GestureOverlayView? {
        if (view is GestureOverlayView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findOverlay(view.getChildAt(i))?.let { return it }
        }
        return null
    }

    @Test
    fun settingsKeyMappingAndGestureDialogsUseTrackedLifecycle() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefs = Prefs(instrumentation.targetContext)
        val saved = prefs.exportPortableSnapshot()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> invokeDialog(activity, "showSwitchConfiguration") }
                scenario.onActivity { activity ->
                    val list = currentDialog(activity).listView
                    list.performItemClick(list, 2, 2L)
                }
                scenario.onActivity { activity ->
                    val dialog = currentDialog(activity)
                    requireNotNull(findInput(dialog.window!!.decorView)).setText("201")
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                scenario.onActivity { activity ->
                    val list = currentDialog(activity).listView
                    list.performItemClick(list, 3, 3L)
                }
                assertEquals(201, prefs.switchKey(2))
                assertEquals("home", prefs.switchAction(2))
                scenario.onActivity { activity -> invokeDialog(activity, "showGestureRecorder") }
                scenario.onActivity { activity ->
                    val dialog = currentDialog(activity)
                    requireNotNull(findInput(dialog.window!!.decorView)).setText("draft-shape")
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                }
                scenario.onActivity { activity ->
                    val list = currentDialog(activity).listView
                    list.performItemClick(list, 0, 0L)
                }
                scenario.onActivity { activity -> assertNotNull(findOverlay(currentDialog(activity).window!!.decorView)) }
                scenario.recreate()
            }
        } finally {
            prefs.applyPortableSnapshot(saved, allowEmptySnapshot = true)
        }
    }

    @Test
    fun recordingCachesTemplatesDeletionClearsMappingAndRecreationDismissesDialog() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File(context.filesDir, "assist-gestures")
        val original = file.takeIf { it.exists() }?.readBytes()
        val prefs = Prefs(context)
        val snapshot = prefs.exportPortableSnapshot()
        var dialog: AlertDialog? = null
        var saved = false
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    fun track(value: AlertDialog) {
                        dialog = value
                        MainActivity::class.java.getDeclaredMethod("showTrackedDialog", AlertDialog::class.java)
                            .apply { isAccessible = true }.invoke(activity, value)
                    }
                    GestureShortcuts.record(activity, "runtime-shape", ::track) {
                        saved = true
                        prefs.setGestureAction("runtime-shape", "back")
                    }
                    requireNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    assertTrue(requireNotNull(dialog).isShowing)
                }
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    val overlay = requireNotNull(findOverlay(requireNotNull(dialog).window!!.decorView))
                    val start = SystemClock.uptimeMillis()
                    val points = (20..200 step 20).map { it.toFloat() to 20f } +
                        (40..200 step 20).map { 200f to it.toFloat() }
                    for ((index, point) in points.withIndex()) {
                        val action = if (index == 0) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_MOVE
                        MotionEvent.obtain(start, start + index * 30L, action, point.first, point.second, 0).also { event ->
                            overlay.dispatchTouchEvent(event)
                            event.recycle()
                        }
                    }
                    assertTrue("The recorded stroke should be recognized as a gesture", overlay.isGesturing)
                    MotionEvent.obtain(start, start + points.size * 30L, MotionEvent.ACTION_UP, 200f, 200f, 0).also { event ->
                        overlay.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                SystemClock.sleep(800)
                scenario.onActivity { requireNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
                assertTrue("A completed stroke should be saved", saved)
                assertTrue(GestureShortcuts.names(context).contains("runtime-shape"))
                val points = listOf(20f to 20f, 200f to 20f, 200f to 200f)
                assertEquals("runtime-shape", GestureShortcuts.match(points))
                assertNull(GestureShortcuts.match(emptyList()))
                GestureShortcuts.remove(context, "runtime-shape", prefs)
                assertFalse(GestureShortcuts.names(context).contains("runtime-shape"))
                assertEquals("home", prefs.gestureAction("runtime-shape"))
                scenario.onActivity { activity ->
                    GestureShortcuts.record(activity, "cancelled", { value ->
                        dialog = value
                        MainActivity::class.java.getDeclaredMethod("showTrackedDialog", AlertDialog::class.java)
                            .apply { isAccessible = true }.invoke(activity, value)
                    }, {})
                }
                scenario.recreate()
                assertFalse("Activity recreation should dismiss its recording dialog", requireNotNull(dialog).isShowing)
            }
        } finally {
            instrumentation.runOnMainSync { dialog?.dismiss() }
            if (original == null) file.delete() else file.writeBytes(original)
            GestureShortcuts::class.java.getDeclaredMethod("refresh", android.content.Context::class.java)
                .apply { isAccessible = true }.invoke(GestureShortcuts, context)
            prefs.applyPortableSnapshot(snapshot, allowEmptySnapshot = true)
        }
    }
}
