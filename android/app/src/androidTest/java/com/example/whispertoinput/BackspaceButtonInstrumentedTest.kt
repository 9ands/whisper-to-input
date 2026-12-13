/* GPL-3.0-or-later. Backspace hold-to-repeat instrumentation tests. */
package com.example.whispertoinput

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.PopupWindow
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.whispertoinput.keyboard.BackspaceButton
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class BackspaceButtonInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun backspaceRepeatsInNonFocusableWindowAndStopsOnReleaseCancelDragAndDismiss() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitActivityFocus(scenario)
            val deletes = AtomicInteger(0)
            lateinit var button: BackspaceButton
            lateinit var popup: PopupWindow
            var touchSlop = 0f

            scenario.onActivity { activity ->
                touchSlop = ViewConfiguration.get(activity).scaledTouchSlop.toFloat()
                button = BackspaceButton(activity).apply {
                    setBackspaceCallback { deletes.incrementAndGet() }
                }
                popup = PopupWindow(button, 160, 160, false)
                popup.showAtLocation(activity.window.decorView, Gravity.CENTER, 0, 0)
            }

            try {
                assertTrue(awaitCondition {
                    var ready = false
                    instrumentation.runOnMainSync {
                        ready = button.isAttachedToWindow && button.isShown && button.width > 0
                    }
                    ready
                })

                instrumentation.runOnMainSync {
                    // Non-focusable PopupWindow matches SoftInputWindow's FLAG_NOT_FOCUSABLE behavior.
                    assertFalse("Popup window must not hold window focus", button.hasWindowFocus())
                    val downTime = SystemClock.uptimeMillis()
                    dispatchTouch(button, downTime, downTime, MotionEvent.ACTION_DOWN, 80f, 80f)
                    assertEquals(1, deletes.get())
                    // Small finger wobble within touch slop must not cancel repeat.
                    dispatchTouch(
                        button,
                        downTime,
                        downTime + 10,
                        MotionEvent.ACTION_MOVE,
                        button.width + touchSlop * 0.5f,
                        80f,
                    )
                }

                assertTrue("Hold should trigger repeated deletes", awaitCondition(1500L) { deletes.get() >= 4 })

                var countAfterUp = 0
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis()
                    dispatchTouch(button, now - 600, now, MotionEvent.ACTION_UP, 80f, 80f)
                    countAfterUp = deletes.get()
                }
                SystemClock.sleep(250)
                assertEquals("Release must stop repeating", countAfterUp, deletes.get())

                // Dragging beyond touch slop must stop repeating.
                deletes.set(0)
                var dragDownTime = 0L
                instrumentation.runOnMainSync {
                    dragDownTime = SystemClock.uptimeMillis()
                    dispatchTouch(button, dragDownTime, dragDownTime, MotionEvent.ACTION_DOWN, 80f, 80f)
                }
                assertTrue(awaitCondition(1500L) { deletes.get() >= 3 })
                var countAfterDragOut = 0
                instrumentation.runOnMainSync {
                    dispatchTouch(
                        button,
                        dragDownTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_MOVE,
                        button.width + touchSlop + 20f,
                        80f,
                    )
                    countAfterDragOut = deletes.get()
                }
                SystemClock.sleep(250)
                assertEquals("Dragging outside touch slop must stop repeating", countAfterDragOut, deletes.get())

                // ACTION_CANCEL must stop repeating.
                deletes.set(0)
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis()
                    dispatchTouch(button, now, now, MotionEvent.ACTION_DOWN, 80f, 80f)
                }
                assertTrue(awaitCondition(1500L) { deletes.get() >= 3 })
                var countAfterCancel = 0
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis()
                    dispatchTouch(button, now - 600, now, MotionEvent.ACTION_CANCEL, 80f, 80f)
                    countAfterCancel = deletes.get()
                }
                SystemClock.sleep(250)
                assertEquals("ACTION_CANCEL must stop repeating", countAfterCancel, deletes.get())

                // Dismissing/detaching the window while held must stop repeating.
                deletes.set(0)
                instrumentation.runOnMainSync {
                    val now = SystemClock.uptimeMillis()
                    dispatchTouch(button, now, now, MotionEvent.ACTION_DOWN, 80f, 80f)
                }
                assertTrue(awaitCondition(1500L) { deletes.get() >= 3 })
                var countAfterDismiss = 0
                instrumentation.runOnMainSync {
                    popup.dismiss()
                    countAfterDismiss = deletes.get()
                }
                SystemClock.sleep(250)
                assertEquals("Detaching window must stop repeating", countAfterDismiss, deletes.get())
            } finally {
                instrumentation.runOnMainSync {
                    if (popup.isShowing) popup.dismiss()
                }
            }
        }
    }

    @Test
    fun holdingBackspaceInActualInputMethodDeletesMultipleCharacters() {
        runBlocking {
            SettingsRepository.get(context).save(
                AppSettings(
                    model = "openai/whisper-1",
                    endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
                    apiKey = "instrumentation-only-openrouter-key",
                ),
            )
        }
        val automation = instrumentation.uiAutomation
        val serviceInfo = requireNotNull(automation.serviceInfo)
        serviceInfo.flags = serviceInfo.flags or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        val previous = Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${context.packageName}/com.example.whispertoinput.WhisperInputService"
        try {
            shell("ime enable $ime")
            shell("ime set $ime")
            assertEquals(
                "Test keyboard was not selected",
                ime,
                Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD),
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                awaitActivityFocus(scenario)
                val initialText = "abcdefghijklmno"
                scenario.onActivity { activity ->
                    val field = activity.findViewById<EditText>(R.id.field_endpoint)
                    field.setText(initialText)
                    field.setSelection(initialText.length)
                    field.requestFocus()
                    (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                        .showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
                }
                val bounds = awaitBackspaceBounds()
                assertNotNull("Backspace button did not appear in the IME window", bounds)
                val x = bounds!!.exactCenterX()
                val y = bounds.exactCenterY()

                val downTime = SystemClock.uptimeMillis()
                injectTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x, y)
                try {
                    assertTrue(
                        "Holding backspace in the real IME should delete multiple characters",
                        awaitCondition(2000L) { currentEndpointText(scenario).length <= initialText.length - 4 },
                    )
                } finally {
                    injectTouch(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
                }

                val textAfterRelease = currentEndpointText(scenario)
                assertTrue(
                    "Expected multiple characters deleted, got '$textAfterRelease'",
                    textAfterRelease.length <= initialText.length - 4,
                )
                assertTrue("Expected prefix to remain intact, got '$textAfterRelease'", initialText.startsWith(textAfterRelease))
                SystemClock.sleep(300)
                assertEquals("Deletion must stop after releasing backspace", textAfterRelease, currentEndpointText(scenario))
            }
        } finally {
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            shell("ime disable $ime")
        }
    }

    private fun awaitActivityFocus(scenario: ActivityScenario<MainActivity>) {
        assertTrue(
            "Settings window did not become ready",
            awaitCondition(10000L) {
                var ready = false
                scenario.onActivity { activity ->
                    ready = activity.hasWindowFocus() && activity.findViewById<EditText>(R.id.field_endpoint).isEnabled
                }
                ready
            },
        )
    }

    private fun currentEndpointText(scenario: ActivityScenario<MainActivity>): String {
        var text = ""
        scenario.onActivity { activity ->
            text = activity.findViewById<EditText>(R.id.field_endpoint).text.toString()
        }
        return text
    }

    private fun awaitBackspaceBounds(): Rect? {
        val deadline = SystemClock.elapsedRealtime() + 15000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val roots = instrumentation.uiAutomation.windows
                .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .mapNotNull { it.root }
            for (root in roots) {
                val rect = findNodeBounds(root, ":id/btn_backspace")
                if (rect != null && rect.width() > 0 && rect.height() > 0) return rect
            }
            SystemClock.sleep(100)
        }
        return null
    }

    private fun findNodeBounds(node: AccessibilityNodeInfo, idSuffix: String): Rect? {
        if (node.viewIdResourceName?.endsWith(idSuffix) == true) {
            return Rect().also { node.getBoundsInScreen(it) }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findNodeBounds(child, idSuffix)
            if (found != null) return found
        }
        return null
    }

    private fun dispatchTouch(view: BackspaceButton, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        try {
            view.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun injectTouch(downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        try {
            assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    private fun awaitCondition(timeoutMs: Long = 5000L, predicate: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return true
            SystemClock.sleep(25)
        }
        return predicate()
    }

    private fun shell(command: String): String = instrumentation.uiAutomation
        .executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        }
}
