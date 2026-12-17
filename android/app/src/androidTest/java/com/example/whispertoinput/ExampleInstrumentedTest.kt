/* GPL-3.0-or-later. Device verification for the Andrew dictation fork. */
package com.example.whispertoinput

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.security.NetworkSecurityPolicy
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.whispertoinput.keyboard.WhisperKeyboard
import com.example.whispertoinput.keyboard.WhisperKeyboard.EndpointStatus
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun packagePermissionsAndCleartextPolicy() {
        assertEquals("com.jackthelobster.whispertoinput", context.packageName)
        val permissions = context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue(Manifest.permission.RECORD_AUDIO in permissions)
        assertFalse(Manifest.permission.WRITE_EXTERNAL_STORAGE in permissions)
        assertFalse(Manifest.permission.POST_NOTIFICATIONS in permissions)
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("gx10"))
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("api.openai.com"))
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("attacker.gx10"))
    }

    @Test fun inputMethodRegistersAsTemporaryVoiceInput() {
        val manager = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        val info = manager.inputMethodList.single { it.packageName == context.packageName }
        assertEquals(1, info.subtypeCount)
        val subtype = info.getSubtypeAt(0)
        assertEquals("voice", subtype.mode)
        assertTrue(subtype.isAuxiliary)
        assertTrue("Voice subtype must be enabled without language selection", subtype.overridesImplicitlyEnabledSubtype())
    }

    @Test fun returnArrowWorksInEveryDictationState() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var switchRequests = 0
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(activity.layoutInflater, {}, {}, {}, {}, {}, {}, {},
                    { switchRequests++ }, {}, { false })
                val back = view.findViewById<View>(R.id.btn_previous_ime)
                fun pressBack() {
                    assertEquals(View.VISIBLE, back.visibility)
                    assertTrue(back.isEnabled)
                    assertEquals(activity.getString(R.string.btn_previous_ime_hint), back.contentDescription)
                    assertTrue(back.performClick())
                }
                pressBack() // Idle; independent of Android's next-IME availability hint.
                keyboard.setSensitiveInput(true)
                pressBack() // Password/private field.
                keyboard.setSensitiveInput(false)
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                keyboard.tryStartRecording()
                pressBack() // Listening.
                keyboard.tryStartTranscribing()
                pressBack() // Uploading; the service cancels the request before switching.
                keyboard.showError("Test transcription error.")
                pressBack()
                assertEquals(5, switchRequests)
                keyboard.reset()
            }
        }
    }

    @Test fun optionalShiftEnterShrinksSpaceAndOfflineMicRefreshes() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var recordings = 0
                var refreshes = 0
                var shiftedEnters = 0
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(activity.layoutInflater, { recordings++ }, {}, {}, {}, {}, {}, {}, {}, {},
                    { false }, { shiftedEnters++ }, { refreshes++ })
                val space = view.findViewById<View>(R.id.btn_space_bar)
                val shift = view.findViewById<ImageButton>(R.id.btn_shift_enter)
                assertNotNull(shift.drawable)
                fun measure() {
                    view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST))
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                }
                measure()
                val fullWidth = space.width
                assertEquals(View.GONE, shift.visibility)
                keyboard.setShowShiftEnter(true)
                measure()
                assertTrue(space.width < fullWidth)
                val period = view.findViewById<View>(R.id.btn_period)
                assertTrue(space.left > shift.right)
                assertEquals(period.left - space.right, space.left - shift.right)
                shift.performClick()
                assertEquals(1, shiftedEnters)
                keyboard.setShowShiftEnter(false)
                measure()
                assertEquals(fullWidth, space.width)
                val mic = view.findViewById<View>(R.id.btn_mic)
                keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                mic.performClick()
                assertEquals(1, refreshes)
                assertEquals(0, recordings)
                assertEquals(activity.getString(R.string.refresh_endpoints), mic.contentDescription)
                keyboard.setEndpointStatus(EndpointStatus.Checking)
                keyboard.tryStartRecording()
                assertEquals(0, recordings)
                assertFalse(mic.isEnabled)
                for (endpoint in listOf(EndpointStatus.Ready, EndpointStatus.ReadyFallback,
                    EndpointStatus.Unverified, EndpointStatus.UnverifiedFallback)) {
                    keyboard.setEndpointStatus(endpoint)
                    assertTrue(mic.isEnabled)
                    val before = recordings
                    mic.performClick()
                    assertEquals(before + 1, recordings)
                    keyboard.reset()
                }
            }
        }
    }

    @Test fun punctuationKeysSitBetweenSpacebarAndEnterAndFireOnlyWhileIdle() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var periods = 0
                var questionMarks = 0
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(
                    activity.layoutInflater,
                    {}, {}, {}, {}, {}, {}, {}, {}, {},
                    { false },
                    onPeriod = { periods++ },
                    onQuestionMark = { questionMarks++ },
                )
                val previousIme = view.findViewById<View>(R.id.btn_previous_ime)
                val shiftEnter = view.findViewById<View>(R.id.btn_shift_enter)
                val space = view.findViewById<View>(R.id.btn_space_bar)
                val period = view.findViewById<ImageButton>(R.id.btn_period)
                val questionMark = view.findViewById<ImageButton>(R.id.btn_question_mark)
                val enter = view.findViewById<View>(R.id.btn_enter)

                assertEquals(View.VISIBLE, period.visibility)
                assertEquals(View.VISIBLE, questionMark.visibility)
                assertNotNull(period.drawable)
                assertNotNull(questionMark.drawable)
                assertEquals(activity.getString(R.string.period_key), period.contentDescription)
                assertEquals(activity.getString(R.string.question_mark_key), questionMark.contentDescription)

                measureKeyboardAtWidth(view, 1080)
                assertEquals(enter.width, period.width)
                assertEquals(enter.height, period.height)
                assertEquals(enter.width, questionMark.width)
                assertEquals(enter.height, questionMark.height)
                assertEquals(space.top, period.top)
                assertEquals(space.bottom, period.bottom)
                assertEquals(space.top, questionMark.top)
                assertEquals(space.bottom, questionMark.bottom)
                assertEquals(previousIme.left, space.left)
                assertTrue(period.left > space.right)
                assertTrue(questionMark.left > period.right)
                assertTrue(enter.left > questionMark.right)
                val gap = period.left - space.right
                assertEquals(gap, questionMark.left - period.right)
                assertEquals(gap, enter.left - questionMark.right)

                keyboard.setShowShiftEnter(true)
                measureKeyboardAtWidth(view, 1080)
                assertTrue(space.left > shiftEnter.right)
                assertTrue(period.left > space.right)
                assertTrue(questionMark.left > period.right)
                assertTrue(enter.left > questionMark.right)
                assertEquals(gap, space.left - shiftEnter.right)
                assertEquals(gap, period.left - space.right)
                assertEquals(gap, questionMark.left - period.right)
                assertEquals(gap, enter.left - questionMark.right)
                assertTrue(space.width > 0)
                val spaceWidthWithPunctuationAndShift = space.width

                keyboard.setShowPunctuationKeys(false)
                measureKeyboardAtWidth(view, 1080)
                assertEquals(View.GONE, period.visibility)
                assertEquals(View.GONE, questionMark.visibility)
                assertTrue(space.width > spaceWidthWithPunctuationAndShift)
                assertEquals(gap, space.left - shiftEnter.right)
                assertEquals(gap, enter.left - space.right)

                keyboard.setShowShiftEnter(false)
                measureKeyboardAtWidth(view, 1080)
                assertEquals(previousIme.left, space.left)
                assertEquals(gap, enter.left - space.right)

                keyboard.setShowPunctuationKeys(true)
                keyboard.setShowShiftEnter(true)
                measureKeyboardAtWidth(view, 1080)
                assertEquals(View.VISIBLE, period.visibility)
                assertEquals(View.VISIBLE, questionMark.visibility)
                assertEquals(spaceWidthWithPunctuationAndShift, space.width)

                keyboard.setEndpointStatus(EndpointStatus.Ready)
                assertTrue(period.isEnabled)
                assertTrue(questionMark.isEnabled)
                assertEquals(1f, period.alpha, 0.001f)
                assertEquals(1f, questionMark.alpha, 0.001f)
                period.performClick()
                questionMark.performClick()
                assertEquals(1, periods)
                assertEquals(1, questionMarks)

                keyboard.setSensitiveInput(true)
                assertTrue(period.isEnabled)
                assertTrue(questionMark.isEnabled)
                assertEquals(1f, period.alpha, 0.001f)
                assertEquals(1f, questionMark.alpha, 0.001f)
                period.performClick()
                questionMark.performClick()
                assertEquals(2, periods)
                assertEquals(2, questionMarks)

                keyboard.setSensitiveInput(false)
                keyboard.tryStartRecording()
                assertFalse(period.isEnabled)
                assertFalse(questionMark.isEnabled)
                assertEquals(0.38f, period.alpha, 0.001f)
                assertEquals(0.38f, questionMark.alpha, 0.001f)
                period.performClick()
                questionMark.performClick()
                assertEquals(2, periods)
                assertEquals(2, questionMarks)

                keyboard.tryStartTranscribing()
                assertFalse(period.isEnabled)
                assertFalse(questionMark.isEnabled)
                assertEquals(0.38f, period.alpha, 0.001f)
                assertEquals(0.38f, questionMark.alpha, 0.001f)
                period.performClick()
                questionMark.performClick()
                assertEquals(2, periods)
                assertEquals(2, questionMarks)

                keyboard.reset()
                assertTrue(period.isEnabled)
                assertTrue(questionMark.isEnabled)
                assertEquals(1f, period.alpha, 0.001f)
                assertEquals(1f, questionMark.alpha, 0.001f)
                period.performClick()
                questionMark.performClick()
                assertEquals(3, periods)
                assertEquals(3, questionMarks)
            }
        }
    }

    @Test fun mainMicrophoneResendsRetainedAudioAndCancelDiscardsIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var recordings = 0
                var sends = 0
                var discards = 0
                var refreshes = 0
                var retained = false
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(activity.layoutInflater, { recordings++ }, {}, { sends++ },
                    { discards++; retained = false }, {}, {}, {}, {}, {}, { retained },
                    onRefreshEndpoints = { refreshes++ })
                val mic = view.findViewById<View>(R.id.btn_mic)
                val cancel = view.findViewById<View>(R.id.btn_cancel)
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                mic.performClick()
                assertEquals(1, recordings)
                mic.performClick()
                assertEquals(1, sends)
                retained = true
                // Retry must beat both unavailable and checking endpoint states.
                for (status in listOf(EndpointStatus.Unavailable, EndpointStatus.Checking)) {
                    keyboard.setEndpointStatus(status)
                    keyboard.showError("Could not reach the server.")
                    assertTrue(mic.isEnabled)
                    assertEquals(activity.getString(R.string.retry_dictation), mic.contentDescription)
                    assertEquals(View.VISIBLE, cancel.visibility)
                    keyboard.tryStartRecording() // Must never overwrite a pending recording.
                    assertEquals(1, recordings)
                    val before = sends
                    mic.performClick()
                    assertEquals(before + 1, sends)
                    assertEquals(0, refreshes)
                    assertFalse(mic.isEnabled) // Prevent duplicate sends while uploading.
                }
                keyboard.showError("Could not reach the server.")
                cancel.performClick()
                assertEquals(1, discards)
                assertFalse(retained)
                assertEquals(View.INVISIBLE, cancel.visibility)
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                mic.performClick()
                assertEquals(2, recordings)
            }
        }
    }

    @Test fun enterAndSpaceAreInactiveUntilStopCompletesOrRecordingIsCancelled() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var sends = 0
                var cancels = 0
                var idleEnters = 0
                var idleSpaces = 0
                var retained = false
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(
                    layoutInflater = activity.layoutInflater,
                    onStartRecording = {},
                    onCancelRecording = { cancels++ },
                    onStartTranscribing = { sends++ },
                    onCancelTranscribing = {},
                    onButtonBackspace = {},
                    onEnter = { idleEnters++ },
                    onSpaceBar = { idleSpaces++ },
                    onSwitchIme = {},
                    onOpenSettings = {},
                    shouldShowRetry = { retained },
                )
                val mic = view.findViewById<View>(R.id.btn_mic)
                val enter = view.findViewById<View>(R.id.btn_enter)
                val space = view.findViewById<View>(R.id.btn_space_bar)

                keyboard.setEndpointStatus(EndpointStatus.Ready)
                assertEquals(activity.getString(R.string.enter_key), enter.contentDescription)
                assertEquals(activity.getString(R.string.desc_space_bar), space.contentDescription)
                enter.performClick()
                space.performClick()
                assertEquals(1, idleEnters)
                assertEquals(1, idleSpaces)
                keyboard.tryStartRecording()
                assertFalse(enter.isEnabled)
                assertFalse(space.isEnabled)
                enter.performClick()
                space.performClick()
                assertEquals(1, idleEnters)
                assertEquals(1, idleSpaces)
                assertEquals(0, sends)
                assertEquals(0, cancels)

                mic.performClick()
                assertEquals(1, sends)
                assertFalse(enter.isEnabled)
                assertFalse(space.isEnabled)
                retained = true
                keyboard.showError("Could not reach the server.")
                mic.performClick()
                assertEquals(2, sends)

                retained = false
                keyboard.reset()
                keyboard.tryStartRecording()
                view.findViewById<View>(R.id.btn_cancel).performClick()
                assertEquals(1, cancels)
                assertEquals(2, sends)
                assertTrue(enter.isEnabled)
                assertTrue(space.isEnabled)
            }
        }
    }

    @Test fun endpointChecksUpdateIdleStatusWithoutInterruptingRecordingOrErrors() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var retained = false
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(
                    inflaterForFontScale(activity, 1.0f),
                    {}, {}, {}, {}, {}, {}, {}, {}, {},
                    { retained },
                )
                val status = view.findViewById<TextView>(R.id.label_status)
                val hint = view.findViewById<TextView>(R.id.label_hint)
                assertEquals(activity.getString(R.string.testing_connection), status.text.toString())
                assertEquals(activity.getString(R.string.keyboard_checking_hint), hint.text.toString())
                assertNotEquals(status.text.toString(), hint.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                assertEquals(activity.getString(R.string.endpoint_unavailable), status.text.toString())
                val readyHeight = run {
                    keyboard.setEndpointStatus(EndpointStatus.Ready)
                    measureKeyboardAtWidth(view, 1080)
                }

                keyboard.setEndpointStatus(EndpointStatus.Checking)
                assertEquals(activity.getString(R.string.testing_connection), status.text.toString())
                assertEquals(activity.getString(R.string.keyboard_checking_hint), hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                val timeout = activity.getString(R.string.endpoint_probe_timeout)
                keyboard.setEndpointStatus(EndpointStatus.Unavailable, timeout)
                assertEquals("Endpoint(s) unavailable.", status.text.toString())
                assertEquals("Endpoint probe timeout.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setEndpointStatus(
                    EndpointStatus.Unavailable,
                    "Primary: Cannot reach the server. Fallback: Connected, but model \"openai/whisper-1\" is not on the server.",
                )
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setEndpointStatus(EndpointStatus.ReadyFallback)
                assertEquals("Ready. Using the fallback endpoint.", status.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setEndpointStatus(EndpointStatus.Ready)
                keyboard.tryStartRecording()
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                assertEquals(activity.getString(R.string.recording), status.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                val uploadingRecordingHint = activity.getString(R.string.keyboard_recording_uploading_hint)
                keyboard.setRecordingHint(uploadingRecordingHint)
                assertEquals(activity.getString(R.string.recording), status.text.toString())
                assertEquals(uploadingRecordingHint, hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setRecordingHint(null)
                assertEquals(activity.getString(R.string.keyboard_recording_hint), hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.showTranscribing(activity.getString(R.string.testing_connection))
                assertEquals(activity.getString(R.string.transcribing), status.text.toString())
                assertEquals(activity.getString(R.string.testing_connection), hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.reset()
                keyboard.tryStartRecording()
                keyboard.tryStartTranscribing()
                assertEquals(activity.getString(R.string.keyboard_transcribing_hint), hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                val retryingHint = activity.getString(R.string.keyboard_retrying_hint, 2, 3)
                keyboard.setTranscribingHint(retryingHint)
                assertEquals(retryingHint, hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.setSensitiveInput(true)
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                keyboard.setSensitiveInput(false)
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.reset()
                assertEquals(activity.getString(R.string.keyboard_ready), status.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.showError("Retry your recording.")
                keyboard.setEndpointStatus(EndpointStatus.ReadyFallback)
                assertEquals(activity.getString(R.string.keyboard_error), status.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                keyboard.showError("Could not reach the server.")
                assertEquals("Could not reach the server.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Non-retry errors must not mask subsequent Unavailable or Checking states,
                // nor resurface once endpoints recover to Ready.
                keyboard.showError("Recording failed. Please try again.", R.string.keyboard_recording_error)
                assertEquals(activity.getString(R.string.keyboard_recording_error), status.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.Unavailable, "Cannot reach the server.")
                assertEquals(activity.getString(R.string.endpoint_unavailable), status.text.toString())
                assertEquals("Cannot reach the server.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Even when already Unavailable with the same detail, re-reporting Unavailable clears non-retry errors.
                keyboard.showError(
                    activity.getString(R.string.settings_open_failed_hint),
                    R.string.settings_open_failed,
                )
                assertEquals(activity.getString(R.string.settings_open_failed), status.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.Unavailable, "Cannot reach the server.")
                assertEquals(activity.getString(R.string.endpoint_unavailable), status.text.toString())
                assertEquals("Cannot reach the server.", hint.text.toString())

                keyboard.showError("Recording failed. Please try again.", R.string.keyboard_recording_error)
                keyboard.setEndpointStatus(EndpointStatus.Checking)
                assertEquals(activity.getString(R.string.testing_connection), status.text.toString())
                assertEquals(activity.getString(R.string.keyboard_checking_hint), hint.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.ReadyFallback)
                assertEquals(activity.getString(R.string.keyboard_ready_fallback), status.text.toString())
                assertEquals(activity.getString(R.string.keyboard_ready_hint), hint.text.toString())

                retained = true
                keyboard.showError("Could not reach the server.")
                assertEquals("Tap retry or cancel · could not reach the server.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Pending retries keep their error status/hint even when endpoints go Unavailable or Checking.
                keyboard.setEndpointStatus(EndpointStatus.Unavailable, "Cannot reach the server.")
                assertEquals(activity.getString(R.string.keyboard_error), status.text.toString())
                assertEquals("Tap retry or cancel · could not reach the server.", hint.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.Checking)
                assertEquals(activity.getString(R.string.keyboard_error), status.text.toString())
                assertEquals("Tap retry or cancel · could not reach the server.", hint.text.toString())
                keyboard.setEndpointStatus(EndpointStatus.ReadyFallback)

                keyboard.showError(
                    "The server rejected authentication. Check the API key and permissions, then save settings again.",
                )
                assertTrue(hint.text.toString().startsWith("Tap retry or cancel · the server rejected authentication."))
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                retained = false
                keyboard.reset()
                assertEquals("Ready. Using the fallback endpoint.", status.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
            }
        }
    }

    @Test fun customErrorStatusPreservesHeightKeepsMicEnabledAndResetsCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var recordings = 0
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(
                    inflaterForFontScale(activity, 1.0f),
                    { recordings++ }, {}, {}, {}, {}, {}, {}, {}, {},
                    { false },
                )
                val status = view.findViewById<TextView>(R.id.label_status)
                val hint = view.findViewById<TextView>(R.id.label_hint)
                val mic = view.findViewById<ImageButton>(R.id.btn_mic)
                val cancel = view.findViewById<View>(R.id.btn_cancel)

                keyboard.setEndpointStatus(EndpointStatus.Ready)
                val readyHeight = measureKeyboardAtWidth(view, 1080)

                keyboard.showError(
                    activity.getString(R.string.keyboard_mic_permission_hint),
                    R.string.microphone_needed,
                )
                assertEquals(activity.getString(R.string.microphone_needed), status.text.toString())
                assertEquals(activity.getString(R.string.keyboard_mic_permission_hint), hint.text.toString())
                assertTrue(mic.isEnabled)
                assertEquals(View.INVISIBLE, cancel.visibility)
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Non-retry recording errors use a recording-specific status without shifting height.
                keyboard.showError("Recording failed. Please try again.", R.string.keyboard_recording_error)
                assertEquals(activity.getString(R.string.keyboard_recording_error), status.text.toString())
                assertEquals("Recording failed. Please try again.", hint.text.toString())
                assertTrue(mic.isEnabled)
                assertEquals(View.INVISIBLE, cancel.visibility)
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Default showError must reset the custom status back to keyboard_error.
                keyboard.showError("Could not reach the server.")
                assertEquals(activity.getString(R.string.keyboard_error), status.text.toString())
                assertEquals("Could not reach the server.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

                // Sensitive fields must still suppress custom-status errors.
                keyboard.setSensitiveInput(true)
                keyboard.showError(
                    activity.getString(R.string.keyboard_mic_permission_hint),
                    R.string.microphone_needed,
                )
                assertSensitiveMicState(activity, view)

                keyboard.setSensitiveInput(false)
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                keyboard.showError(
                    activity.getString(R.string.keyboard_mic_permission_hint),
                    R.string.microphone_needed,
                )
                assertTrue(mic.performClick())
                assertEquals(1, recordings)
                assertEquals(activity.getString(R.string.recording), status.text.toString())
                keyboard.reset()
            }
        }
    }

    @Test fun sensitiveInputKeepsDisabledMicrophoneIconAcrossEndpointAndErrorStates() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                var recordings = 0
                var cancels = 0
                var sends = 0
                var discards = 0
                var refreshes = 0
                var retained = false
                val keyboard = WhisperKeyboard()
                val view = keyboard.setup(
                    activity.layoutInflater,
                    { recordings++ },
                    { cancels++ },
                    { sends++ },
                    { discards++; retained = false },
                    {},
                    {},
                    {},
                    {},
                    {},
                    { retained },
                    onRefreshEndpoints = { refreshes++ },
                )
                val mic = view.findViewById<ImageButton>(R.id.btn_mic)
                val statusLabel = view.findViewById<TextView>(R.id.label_status)
                val hintLabel = view.findViewById<TextView>(R.id.label_hint)
                val cancel = view.findViewById<View>(R.id.btn_cancel)
                val retryMask = drawableAlphaMask(ContextCompat.getDrawable(activity, R.drawable.ic_dictation_retry)!!)

                // Sanity check that non-sensitive unavailable state uses the refresh/retry drawable.
                keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                assertArrayEquals(retryMask, drawableAlphaMask(mic.drawable))
                assertEquals(ContextCompat.getColor(activity, R.color.endpoint_refresh_background), mic.backgroundTintList?.defaultColor)

                retained = true
                keyboard.setSensitiveInput(true)
                for (endpoint in EndpointStatus.entries) {
                    keyboard.setEndpointStatus(endpoint, "Endpoint unavailable")
                    assertSensitiveMicState(activity, view)
                    keyboard.tryStartRecording()
                    mic.performClick()
                    assertEquals(0, recordings)
                    assertEquals(0, sends)
                    assertEquals(0, discards)
                    assertEquals(0, refreshes)
                }

                for (endpoint in listOf(EndpointStatus.Checking, EndpointStatus.Unavailable, EndpointStatus.Ready)) {
                    keyboard.setEndpointStatus(endpoint, "Endpoint unavailable")
                    keyboard.showError("Could not reach the server.")
                    assertSensitiveMicState(activity, view)
                    mic.performClick()
                    assertEquals(0, recordings)
                    assertEquals(0, sends)
                    assertEquals(0, refreshes)
                }

                // Specific password and private sensitive hints keep the disabled mic state and reset cleanly.
                keyboard.setSensitiveInput(true, R.string.keyboard_sensitive_password_hint)
                assertSensitiveMicState(activity, view, R.string.keyboard_sensitive_password_hint)
                keyboard.setSensitiveInput(true, R.string.keyboard_sensitive_private_hint)
                assertSensitiveMicState(activity, view, R.string.keyboard_sensitive_private_hint)
                keyboard.setSensitiveInput(false)
                keyboard.setSensitiveInput(true)
                assertSensitiveMicState(activity, view)

                // Leaving sensitive mode later must not leak a suppressed error from sensitive state.
                keyboard.setSensitiveInput(false)
                keyboard.setEndpointStatus(EndpointStatus.Ready)
                assertTrue(mic.isEnabled)
                assertEquals(activity.getString(R.string.keyboard_ready), statusLabel.text.toString())
                assertEquals(activity.getString(R.string.keyboard_ready_hint), hintLabel.text.toString())
                assertEquals(View.INVISIBLE, cancel.visibility)

                // Reproduce WhisperInputService.beginSessionIfReady() transition into a password field.
                keyboard.tryStartRecording()
                assertEquals(1, recordings)
                assertEquals(View.VISIBLE, cancel.visibility)
                keyboard.setSensitiveInput(true)
                keyboard.reset()
                keyboard.setEndpointStatus(EndpointStatus.Checking)
                assertEquals(1, cancels)
                assertSensitiveMicState(activity, view)
            }
        }
    }

    private fun assertSensitiveMicState(
        activity: MainActivity,
        view: View,
        expectedHintRes: Int = R.string.keyboard_sensitive_hint,
    ) {
        val mic = view.findViewById<ImageButton>(R.id.btn_mic)
        val cancel = view.findViewById<View>(R.id.btn_cancel)
        val waiting = view.findViewById<View>(R.id.pb_waiting_icon)
        val amplitudeRing = view.findViewById<View>(R.id.mic_amplitude_ring)
        val statusLabel = view.findViewById<TextView>(R.id.label_status)
        val hintLabel = view.findViewById<TextView>(R.id.label_hint)
        val micMask = drawableAlphaMask(ContextCompat.getDrawable(activity, R.drawable.ic_dictation_mic)!!)
        val retryMask = drawableAlphaMask(ContextCompat.getDrawable(activity, R.drawable.ic_dictation_retry)!!)
        val actualMask = drawableAlphaMask(mic.drawable)

        assertFalse(mic.isEnabled)
        assertEquals(0.38f, mic.alpha, 0.001f)
        assertEquals(ContextCompat.getColor(activity, R.color.app_primary), mic.backgroundTintList?.defaultColor)
        assertEquals(activity.getString(R.string.keyboard_sensitive), mic.contentDescription)
        assertEquals(activity.getString(R.string.keyboard_sensitive), statusLabel.text.toString())
        assertEquals(activity.getString(expectedHintRes), hintLabel.text.toString())
        assertEquals(View.INVISIBLE, cancel.visibility)
        assertEquals(View.GONE, waiting.visibility)
        assertEquals(View.INVISIBLE, amplitudeRing.visibility)
        assertFalse(view.keepScreenOn)
        assertArrayEquals(micMask, actualMask)
        assertFalse("Sensitive mic icon must not render retry/refresh icon", retryMask.contentEquals(actualMask))
    }

    private fun drawableAlphaMask(drawable: Drawable): IntArray {
        val size = 24
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val previousBounds = Rect(drawable.bounds)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        drawable.bounds = previousBounds
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        bitmap.recycle()
        return IntArray(pixels.size) { index -> if ((pixels[index] ushr 24) > 128) 1 else 0 }
    }

    @Test fun credentialsAreEncryptedAndRoundTrip() = runBlocking {
        val repository = SettingsRepository.get(context)
        val secret = "instrumentation-only-placeholder-secret-7341"
        try {
            val fallbackSecret = "instrumentation-only-fallback-secret-9274"
            repository.save(AppSettings(model = "openai/whisper-1", endpoint = "https://openrouter.ai/api/v1/audio/transcriptions", apiKey = secret,
                fallbackEndpoint = "https://fallback.example.com/v1/audio/transcriptions",
                fallbackApiKey = fallbackSecret, allowInsecure = false))
            assertEquals(fallbackSecret, repository.load().fallbackApiKey)
            assertEquals(secret, repository.load().apiKey)
            val privateFiles = File(context.applicationInfo.dataDir).walkTopDown().filter { it.isFile && (it.path.contains("shared_prefs") || it.path.contains("datastore")) }.toList()
            assertTrue(privateFiles.isNotEmpty())
            privateFiles.forEach {
                val contents = it.readBytes().toString(Charsets.ISO_8859_1)
                assertFalse("Plaintext API key found in ${it.name}", contents.contains(secret))
                assertFalse("Plaintext fallback key found in ${it.name}", contents.contains(fallbackSecret))
            }
        } finally {
            repository.save(AppSettings(model = "openai/whisper-1", endpoint = "https://openrouter.ai/api/v1/audio/transcriptions", apiKey = "instrumentation-only-openrouter-key"))
        }
    }

    @Test fun brokenKeystoreAliasFailsClosedOnLoadAndRecoversOnSave() = runBlocking {
        val sharedRepository = SettingsRepository.get(context)
        val alias = "${context.packageName}.transcription.credentials.v1"
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val initial = AppSettings(
            model = "openai/whisper-1",
            endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
            apiKey = "instrumentation-only-initial-secret-1111",
        )
        try {
            sharedRepository.save(initial)
            assertEquals(initial.apiKey, SettingsRepository(context).load().apiKey)

            // Replace the credential key with an incompatible AES-CBC SecretKey.
            keyStore.deleteEntry(alias)
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_CBC)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_PKCS7)
                        .build(),
                )
            }.generateKey()

            try {
                SettingsRepository(context).load()
                fail("Expected load() to fail closed with an incompatible Keystore key")
            } catch (_: TranscriptionException) { }
            assertTrue("read() must not delete the broken alias", keyStore.containsAlias(alias))

            val recovered = initial.copy(apiKey = "instrumentation-only-recovered-secret-2222")
            sharedRepository.save(recovered)
            assertEquals(recovered.apiKey, SettingsRepository(context).load().apiKey)

            // Replace the alias with a non-SecretKey entry and verify clearing removes it.
            keyStore.deleteEntry(alias)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
            }.generateKeyPair()

            try {
                SettingsRepository(context).load()
                fail("Expected load() to fail closed with a non-SecretKey alias")
            } catch (_: TranscriptionException) { }
            assertTrue("read() must not delete the non-SecretKey alias", keyStore.containsAlias(alias))

            val cleared = AppSettings(
                model = "openai/whisper-1",
                endpoint = "http://gx10:8020/v1/audio/transcriptions",
                apiKey = "",
                allowInsecure = true,
            )
            sharedRepository.save(cleared)
            assertFalse("Clearing the API key must remove the broken alias", keyStore.containsAlias(alias))
            assertEquals("", SettingsRepository(context).load().apiKey)
        } finally {
            sharedRepository.save(
                AppSettings(
                    model = "openai/whisper-1",
                    endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
                    apiKey = "instrumentation-only-openrouter-key",
                ),
            )
        }
    }

    private class InMemoryPreferencesStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val state = MutableStateFlow(initial)
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
            transform(state.value).also { state.value = it }
        }
    }

    private class InMemoryCredentialStore(
        var value: String? = null,
        var failRead: Boolean = false,
        var failWrite: Boolean = false,
    ) : CredentialStore {
        private var endpoint: String? = null
        override fun boundEndpoint(): String? = if (value != null) endpoint else null
        override fun writeBound(value: String, endpoint: String) {
            write(value)
            this.endpoint = endpoint
        }
        override fun contains(): Boolean = value != null
        override fun read(): String {
            if (failRead) error("simulated credential read failure")
            return value ?: ""
        }
        override fun write(value: String) {
            if (failWrite) error("simulated credential write failure")
            this.value = value.takeIf { it.isNotEmpty() }
        }
    }

    private class GatedProbePhase {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<ProbeResult>()
        val cancelled = CompletableDeferred<Unit>()
    }

    private val dummyOpenRouterSettings = AppSettings(
        model = "openai/whisper-1",
        endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
        apiKey = "instrumentation-only-openrouter-key",
    )

    private fun allSettingsInputIds(): List<Int> = listOf(
        R.id.field_endpoint,
        R.id.field_fallback_endpoint,
        R.id.field_fallback_api_key,
        R.id.field_fallback_model,
        R.id.field_fallback_language_code,
        R.id.field_model,
        R.id.field_language_code,
        R.id.field_api_key,
        R.id.switch_auto_record,
        R.id.switch_auto_switch,
        R.id.switch_remove_ums,
        R.id.switch_shift_enter,
        R.id.switch_punctuation_keys,
        R.id.switch_allow_insecure,
    )

    @Test fun freshInstallBlankSettingsLoadsUsableWithHiddenConnectionResult() {
        val originalRepoFactory = MainActivity.repositoryFactory
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val probeCalls = AtomicInteger(0)
        val blankRepository = SettingsRepository(
            InMemoryPreferencesStore(),
            InMemoryCredentialStore(),
            InMemoryCredentialStore(),
        )
        MainActivity.repositoryFactory = { blankRepository }
        MainActivity.availabilityFactory = {
            EndpointAvailability {
                probeCalls.incrementAndGet()
                ProbeResult.InvalidEndpoint
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Settings form did not become enabled on fresh install",
                    awaitCondition(10_000L) {
                        var enabled = false
                        scenario.onActivity { activity ->
                            enabled = activity.findViewById<EditText>(R.id.field_endpoint).isEnabled
                        }
                        enabled
                    },
                )
                scenario.onActivity { activity ->
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Expected control $id to be enabled", activity.findViewById<View>(id).isEnabled)
                    }
                    assertEquals("", activity.findViewById<EditText>(R.id.field_endpoint).text.toString())
                    assertFalse(activity.findViewById<MaterialSwitch>(R.id.switch_remove_ums).isChecked)
                    assertTrue(activity.findViewById<MaterialSwitch>(R.id.switch_punctuation_keys).isChecked)
                    assertFalse(activity.findViewById<MaterialSwitch>(R.id.switch_shift_enter).isChecked)
                    assertNull(activity.findViewById<TextInputLayout>(R.id.input_endpoint).error)
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)
                    assertEquals(activity.getString(R.string.settings_btn_apply), saveButton.text.toString())
                    assertFalse(saveButton.isEnabled)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    val resultView = activity.findViewById<TextView>(R.id.connection_result)
                    assertEquals(View.GONE, resultView.visibility)
                    assertEquals("", resultView.text.toString())
                    assertEquals(0, probeCalls.get())
                }
            }
        } finally {
            MainActivity.repositoryFactory = originalRepoFactory
            MainActivity.availabilityFactory = originalAvailabilityFactory
        }
    }

    @Test fun settingsControlsStayUsableDuringSlowProbesAndInvalidateCancelsStaleResults() {
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val phases = List(3) { GatedProbePhase() }
        val probeCall = AtomicInteger(0)
        runBlocking { SettingsRepository.get(context).save(dummyOpenRouterSettings) }
        MainActivity.availabilityFactory = {
            EndpointAvailability {
                val index = probeCall.getAndIncrement()
                val phase = phases[index]
                phase.started.complete(Unit)
                try {
                    phase.gate.await()
                } catch (cancelled: CancellationException) {
                    phase.cancelled.complete(Unit)
                    throw cancelled
                }
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                // Phase 0: automatic probe after loadSettings() is stalled, yet all form controls are usable.
                runBlocking { withTimeout(5_000L) { phases[0].started.await() } }
                scenario.onActivity { activity ->
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Control $id must stay enabled during load probe", activity.findViewById<View>(id).isEnabled)
                    }
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)
                    assertEquals(activity.getString(R.string.settings_btn_apply), saveButton.text.toString())
                    assertFalse(saveButton.isEnabled)
                    assertFalse(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    val resultView = activity.findViewById<TextView>(R.id.connection_result)
                    assertEquals(View.VISIBLE, resultView.visibility)
                    assertEquals(activity.getString(R.string.testing_connection), resultView.text.toString())

                    // Editing a field invalidates diagnostics, hides connection_result, and cancels the in-flight probe.
                    activity.findViewById<EditText>(R.id.field_model).setText("openai/whisper-1-edited")
                    assertEquals(View.GONE, resultView.visibility)
                    assertEquals("", resultView.text.toString())
                    assertTrue(saveButton.isEnabled)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                }
                runBlocking { withTimeout(5_000L) { phases[0].cancelled.await() } }
                phases[0].gate.complete(ProbeResult.Ready)
                scenario.onActivity { activity ->
                    val resultView = activity.findViewById<TextView>(R.id.connection_result)
                    assertEquals(View.GONE, resultView.visibility)
                    assertEquals("", resultView.text.toString())

                    // Phase 1: manual Test connection must not freeze form controls or Save settings.
                    activity.findViewById<MaterialButton>(R.id.btn_test_connection).performClick()
                }
                runBlocking { withTimeout(5_000L) { phases[1].started.await() } }
                scenario.onActivity { activity ->
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Control $id must stay enabled during manual test", activity.findViewById<View>(id).isEnabled)
                    }
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)
                    assertEquals(activity.getString(R.string.settings_btn_apply), saveButton.text.toString())
                    assertTrue(saveButton.isEnabled)
                    assertFalse(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    val resultView = activity.findViewById<TextView>(R.id.connection_result)
                    assertEquals(View.VISIBLE, resultView.visibility)
                    assertEquals(activity.getString(R.string.testing_connection), resultView.text.toString())

                    // Toggling a switch cancels the manual probe and hides diagnostics.
                    activity.findViewById<MaterialSwitch>(R.id.switch_auto_record).isChecked = true
                    assertEquals(View.GONE, resultView.visibility)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    assertTrue(saveButton.isEnabled)
                }
                runBlocking { withTimeout(5_000L) { phases[1].cancelled.await() } }
                phases[1].gate.complete(ProbeResult.Unreachable)

                // Phase 2: Save settings persists, announces success, and releases controls before slow probe finishes.
                scenario.onActivity { activity ->
                    activity.findViewById<MaterialButton>(R.id.btn_settings_apply).performClick()
                }
                runBlocking { withTimeout(5_000L) { phases[2].started.await() } }
                assertTrue(
                    "Expected Settings saved snackbar before slow post-save probe finishes",
                    awaitCondition(5_000L) {
                        var shown = false
                        scenario.onActivity { activity ->
                            val expected = activity.getString(R.string.successfully_set)
                            shown = textViews(activity.window.decorView).any {
                                it.isShown && it.text.toString() == expected
                            }
                        }
                        shown
                    },
                )
                scenario.onActivity { activity ->
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Control $id must be enabled immediately after save", activity.findViewById<View>(id).isEnabled)
                    }
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)
                    assertEquals(activity.getString(R.string.settings_btn_apply), saveButton.text.toString())
                    assertFalse(saveButton.isEnabled)
                    assertFalse(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    val resultView = activity.findViewById<TextView>(R.id.connection_result)
                    assertEquals(View.VISIBLE, resultView.visibility)
                    assertEquals(activity.getString(R.string.testing_connection), resultView.text.toString())
                }
                val persisted = runBlocking { SettingsRepository.get(context).load() }
                assertEquals("openai/whisper-1-edited", persisted.model)
                assertTrue(persisted.autoRecord)

                phases[2].gate.complete(ProbeResult.Ready)
                assertTrue(
                    "Expected Ready result after post-save probe finishes",
                    awaitCondition(5_000L) {
                        var ready = false
                        scenario.onActivity { activity ->
                            val resultView = activity.findViewById<TextView>(R.id.connection_result)
                            ready = resultView.visibility == View.VISIBLE &&
                                resultView.text.toString() == activity.getString(R.string.keyboard_ready) &&
                                activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled
                        }
                        ready
                    },
                )
                assertEquals(3, probeCall.get())
            }
        } finally {
            phases.forEach { it.gate.complete(ProbeResult.Unreachable) }
            MainActivity.availabilityFactory = originalAvailabilityFactory
            runBlocking { SettingsRepository.get(context).save(dummyOpenRouterSettings) }
        }
    }

    @Test fun settingsSaveFailureAndLoadRecoveryHandleDiagnosticsCleanly() {
        val originalRepoFactory = MainActivity.repositoryFactory
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val probeCalls = AtomicInteger(0)
        try {
            // Part A: persistence failure reports settings_save_failed, does not hide controls, and runs no probe.
            val saveCreds = InMemoryCredentialStore()
            val saveRepo = SettingsRepository(
                InMemoryPreferencesStore(),
                saveCreds,
                InMemoryCredentialStore(),
            )
            runBlocking { saveRepo.save(dummyOpenRouterSettings) }
            saveCreds.failWrite = true
            MainActivity.repositoryFactory = { saveRepo }
            MainActivity.availabilityFactory = {
                EndpointAvailability {
                    probeCalls.incrementAndGet()
                    ProbeResult.Ready
                }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Initial load diagnostics did not finish",
                    awaitCondition(5_000L) {
                        var done = false
                        scenario.onActivity { activity ->
                            val resultView = activity.findViewById<TextView>(R.id.connection_result)
                            done = activity.findViewById<EditText>(R.id.field_endpoint).isEnabled &&
                                resultView.text.toString() == activity.getString(R.string.keyboard_ready)
                        }
                        done
                    },
                )
                val probesBeforeSave = probeCalls.get()
                scenario.onActivity { activity ->
                    activity.findViewById<EditText>(R.id.field_model).setText("openai/whisper-1-failed-save")
                    activity.findViewById<MaterialButton>(R.id.btn_settings_apply).performClick()
                }
                assertTrue(
                    "Expected save-failed snackbar",
                    awaitCondition(5_000L) {
                        var shown = false
                        scenario.onActivity { activity ->
                            val expected = activity.getString(R.string.settings_save_failed)
                            shown = textViews(activity.window.decorView).any {
                                it.isShown && it.text.toString() == expected
                            }
                        }
                        shown
                    },
                )
                scenario.onActivity { activity ->
                    val savedMessage = activity.getString(R.string.successfully_set)
                    assertFalse(textViews(activity.window.decorView).any { it.isShown && it.text.toString() == savedMessage })
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Control $id must be re-enabled after save failure", activity.findViewById<View>(id).isEnabled)
                    }
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)
                    assertEquals(activity.getString(R.string.settings_btn_apply), saveButton.text.toString())
                    assertTrue(saveButton.isEnabled)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    assertEquals(View.GONE, activity.findViewById<TextView>(R.id.connection_result).visibility)
                    assertEquals(probesBeforeSave, probeCalls.get())
                }
            }

            // Part B: load failure recovery enables blank form without running a probe or showing connection_result.
            probeCalls.set(0)
            val brokenRepo = SettingsRepository(
                InMemoryPreferencesStore(),
                InMemoryCredentialStore(value = "unreadable-key", failRead = true),
                InMemoryCredentialStore(),
            )
            MainActivity.repositoryFactory = { brokenRepo }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Expected load-failed recovery action",
                    awaitCondition(5_000L) {
                        var shown = false
                        scenario.onActivity { activity ->
                            val actionLabel = activity.getString(R.string.reenter_settings)
                            shown = textViews(activity.window.decorView).any {
                                it.isShown && it.text.toString().equals(actionLabel, ignoreCase = true)
                            }
                        }
                        shown
                    },
                )
                scenario.onActivity { activity ->
                    assertFalse(activity.findViewById<EditText>(R.id.field_endpoint).isEnabled)
                    assertEquals(View.GONE, activity.findViewById<TextView>(R.id.connection_result).visibility)
                    val actionLabel = activity.getString(R.string.reenter_settings)
                    val action = textViews(activity.window.decorView).first {
                        it.isShown && it.text.toString().equals(actionLabel, ignoreCase = true)
                    }
                    assertTrue(action.performClick())
                    allSettingsInputIds().forEach { id ->
                        assertTrue("Control $id must be enabled after Re-enter", activity.findViewById<View>(id).isEnabled)
                    }
                    assertEquals("", activity.findViewById<EditText>(R.id.field_endpoint).text.toString())
                    assertFalse(activity.findViewById<MaterialSwitch>(R.id.switch_remove_ums).isChecked)
                    assertTrue(activity.findViewById<MaterialSwitch>(R.id.switch_punctuation_keys).isChecked)
                    assertFalse(activity.findViewById<MaterialSwitch>(R.id.switch_shift_enter).isChecked)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_settings_apply).isEnabled)
                    assertTrue(activity.findViewById<MaterialButton>(R.id.btn_test_connection).isEnabled)
                    assertEquals(View.GONE, activity.findViewById<TextView>(R.id.connection_result).visibility)
                    assertEquals(0, probeCalls.get())
                }
            }
        } finally {
            MainActivity.repositoryFactory = originalRepoFactory
            MainActivity.availabilityFactory = originalAvailabilityFactory
        }
    }

    @Test fun settingsFormValidationTargetsExpectedFieldsWithLocalizedMessages() {
        val originalRepoFactory = MainActivity.repositoryFactory
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val store = InMemoryPreferencesStore()
        val mainCreds = InMemoryCredentialStore()
        val fallbackCreds = InMemoryCredentialStore()
        val repository = SettingsRepository(store, mainCreds, fallbackCreds)
        MainActivity.repositoryFactory = { repository }
        MainActivity.availabilityFactory = { EndpointAvailability { ProbeResult.Ready } }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Settings form did not become enabled",
                    awaitCondition(10_000L) {
                        var enabled = false
                        scenario.onActivity { activity ->
                            enabled = activity.findViewById<EditText>(R.id.field_endpoint).isEnabled
                        }
                        enabled
                    },
                )
                scenario.onActivity { activity ->
                    val endpoint = activity.findViewById<EditText>(R.id.field_endpoint)
                    val model = activity.findViewById<EditText>(R.id.field_model)
                    val language = activity.findViewById<EditText>(R.id.field_language_code)
                    val apiKey = activity.findViewById<EditText>(R.id.field_api_key)
                    val fallbackEndpoint = activity.findViewById<EditText>(R.id.field_fallback_endpoint)
                    val fallbackModel = activity.findViewById<EditText>(R.id.field_fallback_model)
                    val fallbackLanguage = activity.findViewById<EditText>(R.id.field_fallback_language_code)
                    val fallbackApiKey = activity.findViewById<EditText>(R.id.field_fallback_api_key)
                    val allowInsecure = activity.findViewById<MaterialSwitch>(R.id.switch_allow_insecure)
                    val saveButton = activity.findViewById<MaterialButton>(R.id.btn_settings_apply)

                    val inputEndpoint = activity.findViewById<TextInputLayout>(R.id.input_endpoint)
                    val inputFallbackEndpoint = activity.findViewById<TextInputLayout>(R.id.input_fallback_endpoint)
                    val inputFallbackApiKey = activity.findViewById<TextInputLayout>(R.id.input_fallback_api_key)

                    // 1. Main server errors are validated before fallback server errors.
                    endpoint.setText("")
                    fallbackEndpoint.setText("https://fallback.example/v1")
                    fallbackApiKey.setText("bad key")
                    fallbackApiKey.requestFocus()
                    assertTrue(saveButton.isEnabled)
                    saveButton.performClick()
                    assertEquals(activity.getString(R.string.invalid_endpoint), inputEndpoint.error?.toString())
                    assertNull(inputFallbackEndpoint.error)
                    assertNull(inputFallbackApiKey.error)
                    assertSame(endpoint, activity.currentFocus)

                    // Configure valid main server, then exercise fallback API key and query validation.
                    endpoint.setText("https://main.example/v1?api-version=2024-06-01")
                    model.setText("whisper-1")
                    language.setText("es-419")
                    apiKey.setText("main-token")
                    fallbackModel.setText(AppSettings.ENGLISH_ONLY_MODEL)
                    fallbackLanguage.setText("en-US")

                    // 2. Invalid fallback API key characters target input_fallback_api_key with localized message.
                    fallbackEndpoint.setText("https://fallback.example/v1?api-version=2024-06-01")
                    fallbackApiKey.setText("bad key")
                    endpoint.requestFocus()
                    saveButton.performClick()
                    assertNull(inputEndpoint.error)
                    assertNull(inputFallbackEndpoint.error)
                    assertEquals(activity.getString(R.string.invalid_api_key), inputFallbackApiKey.error?.toString())
                    assertSame(fallbackApiKey, activity.currentFocus)

                    // 3. Fallback API key over HTTP targets input_fallback_api_key with localized message.
                    allowInsecure.isChecked = true
                    fallbackEndpoint.setText("http://fallback.example:8020/v1")
                    fallbackApiKey.setText("fallback-token")
                    endpoint.requestFocus()
                    saveButton.performClick()
                    assertNull(inputFallbackEndpoint.error)
                    assertEquals(activity.getString(R.string.http_key_not_allowed), inputFallbackApiKey.error?.toString())
                    assertSame(fallbackApiKey, activity.currentFocus)

                    // 4. Clearing fallback URL while fallback API key remains targets input_fallback_api_key.
                    allowInsecure.isChecked = false
                    fallbackEndpoint.setText("")
                    fallbackApiKey.setText("fallback-token")
                    endpoint.requestFocus()
                    saveButton.performClick()
                    assertNull(inputFallbackEndpoint.error)
                    assertEquals(
                        activity.getString(R.string.fallback_api_key_without_endpoint),
                        inputFallbackApiKey.error?.toString(),
                    )
                    assertSame(fallbackApiKey, activity.currentFocus)

                    // 5. Credential query parameter targets input_fallback_endpoint with localized message.
                    fallbackEndpoint.setText("https://fallback.example/v1?api_key=secret")
                    fallbackApiKey.setText("fallback-token")
                    endpoint.requestFocus()
                    saveButton.performClick()
                    assertEquals(
                        activity.getString(R.string.endpoint_credential_query),
                        inputFallbackEndpoint.error?.toString(),
                    )
                    assertNull(inputFallbackApiKey.error)
                    assertSame(fallbackEndpoint, activity.currentFocus)

                    // 6. Non-credential query parameters, es-419, and Distil-Whisper en-US pass and persist.
                    fallbackEndpoint.setText("https://fallback.example/v1?api-version=2024-06-01")
                    saveButton.performClick()
                    assertNull(inputEndpoint.error)
                    assertNull(inputFallbackEndpoint.error)
                    assertNull(inputFallbackApiKey.error)
                }
                val expected = AppSettings(
                    endpoint = "https://main.example/v1?api-version=2024-06-01",
                    model = "whisper-1",
                    language = "es-419",
                    apiKey = "main-token",
                    fallbackEndpoint = "https://fallback.example/v1?api-version=2024-06-01",
                    fallbackModel = AppSettings.ENGLISH_ONLY_MODEL,
                    fallbackLanguage = "en-US",
                    fallbackApiKey = "fallback-token",
                )
                assertTrue(
                    "Expected valid settings with query params and BCP-47 tags to persist",
                    awaitCondition(5_000L) {
                        runBlocking { repository.load() } == expected
                    },
                )
            }
        } finally {
            MainActivity.repositoryFactory = originalRepoFactory
            MainActivity.availabilityFactory = originalAvailabilityFactory
        }
    }

    @Test fun microphonePermissionFlowHandlesLegacyFlagRevocationDismissalAndPermanentDenial() {
        val originalRepoFactory = MainActivity.repositoryFactory
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val originalPermissionHostFactory = MainActivity.microphonePermissionHostFactory
        val blankRepository = SettingsRepository(
            InMemoryPreferencesStore(),
            InMemoryCredentialStore(),
            InMemoryCredentialStore(),
        )
        var granted = false
        var rationale = false
        var permissionRequests = 0
        var lastRequestCode = -1
        var appSettingsOpens = 0
        var prefName: String? = null
        val fakeHost = object : MicrophonePermissionHost {
            override fun isGranted(): Boolean = granted
            override fun shouldShowRationale(): Boolean = rationale
            override fun requestPermission(requestCode: Int) {
                permissionRequests++
                lastRequestCode = requestCode
            }

            override fun openAppSettings(): Boolean {
                appSettingsOpens++
                return true
            }
        }
        MainActivity.repositoryFactory = { blankRepository }
        MainActivity.availabilityFactory = { EndpointAvailability { ProbeResult.InvalidEndpoint } }
        MainActivity.microphonePermissionHostFactory = { fakeHost }
        try {
            // Seed the legacy flag written by older builds to verify it does not lock out prompts.
            ActivityScenario.launch(MainActivity::class.java).use { seedScenario ->
                seedScenario.onActivity { activity ->
                    prefName = activity.localClassName
                    activity.getPreferences(Context.MODE_PRIVATE).edit()
                        .clear()
                        .putBoolean("microphone_requested", true)
                        .commit()
                }
            }

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    assertTrue(button.isEnabled)
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())
                    assertFalse(activity.getPreferences(Context.MODE_PRIVATE).contains("microphone_requested"))

                    button.performClick()
                    assertEquals(1, permissionRequests)
                    assertEquals(0, appSettingsOpens)

                    // Simulate "Only this time" grant.
                    granted = true
                    activity.onRequestPermissionsResult(
                        lastRequestCode,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_GRANTED),
                    )
                    assertFalse(button.isEnabled)
                    assertEquals(activity.getString(R.string.microphone_ready), button.text.toString())
                }

                // Simulate one-time permission auto-revocation followed by reopening the activity.
                granted = false
                rationale = false
                scenario.recreate()
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    assertTrue(button.isEnabled)
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    button.performClick()
                    assertEquals(2, permissionRequests)
                    assertEquals(0, appSettingsOpens)

                    // Interrupted/empty result must not lock out future system prompts.
                    activity.onRequestPermissionsResult(lastRequestCode, emptyArray<String>(), intArrayOf())
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    button.performClick()
                    assertEquals(3, permissionRequests)
                    assertEquals(0, appSettingsOpens)

                    // Android 11+ Back/outside dismissal (DENIED, rationale == false) still allows retry.
                    activity.onRequestPermissionsResult(
                        lastRequestCode,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_DENIED),
                    )
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    button.performClick()
                    assertEquals(4, permissionRequests)
                    assertEquals(0, appSettingsOpens)

                    // First explicit denial sets rationale == true.
                    rationale = true
                    activity.onRequestPermissionsResult(
                        lastRequestCode,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_DENIED),
                    )
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    // Second request starts with rationale == true.
                    button.performClick()
                    assertEquals(5, permissionRequests)
                    assertEquals(0, appSettingsOpens)
                }

                // Configuration change while the second dialog is open preserves permanent-denial detection.
                scenario.recreate()
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    rationale = false
                    activity.onRequestPermissionsResult(
                        lastRequestCode,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_DENIED),
                    )
                    assertEquals(activity.getString(R.string.open_app_settings), button.text.toString())
                    assertTrue(activity.getPreferences(Context.MODE_PRIVATE).getBoolean("microphone_permanently_denied", false))

                    button.performClick()
                    assertEquals(5, permissionRequests)
                    assertEquals(1, appSettingsOpens)
                }

                // Returning from App Info without a grant allows one system prompt (e.g. "Ask every time").
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    button.performClick()
                    assertEquals(6, permissionRequests)
                    assertEquals(1, appSettingsOpens)

                    // If Android still suppresses the dialog, button immediately falls back to App Info.
                    activity.onRequestPermissionsResult(
                        lastRequestCode,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_DENIED),
                    )
                    assertEquals(activity.getString(R.string.open_app_settings), button.text.toString())

                    button.performClick()
                    assertEquals(6, permissionRequests)
                    assertEquals(2, appSettingsOpens)
                }

                // Granting in App Info clears permanent denial; later manual revocation restores system prompt.
                granted = true
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    assertFalse(button.isEnabled)
                    assertEquals(activity.getString(R.string.microphone_ready), button.text.toString())
                    assertFalse(activity.getPreferences(Context.MODE_PRIVATE).getBoolean("microphone_permanently_denied", false))
                }

                granted = false
                rationale = false
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.moveToState(Lifecycle.State.RESUMED)
                scenario.onActivity { activity ->
                    val button = activity.findViewById<MaterialButton>(R.id.btn_permission)
                    assertTrue(button.isEnabled)
                    assertEquals(activity.getString(R.string.grant_microphone_permission), button.text.toString())

                    button.performClick()
                    assertEquals(7, permissionRequests)
                    assertEquals(2, appSettingsOpens)
                }
            }
        } finally {
            MainActivity.repositoryFactory = originalRepoFactory
            MainActivity.availabilityFactory = originalAvailabilityFactory
            MainActivity.microphonePermissionHostFactory = originalPermissionHostFactory
            prefName?.let { name ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            }
        }
    }

    @Test fun settingsAndKeyboardRenderLightAndDarkAtS10eWidth() {
        runBlocking { SettingsRepository.get(context).save(AppSettings(model = "openai/whisper-1", endpoint = "https://openrouter.ai/api/v1/audio/transcriptions", apiKey = "instrumentation-only-openrouter-key")) }
        for ((mode, label) in listOf(AppCompatDelegate.MODE_NIGHT_NO to "light", AppCompatDelegate.MODE_NIGHT_YES to "dark")) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { AppCompatDelegate.setDefaultNightMode(mode) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = android.os.SystemClock.elapsedRealtime() + 10000
                var loaded = false
                while (!loaded && android.os.SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { activity ->
                        loaded = editFields(activity.findViewById(android.R.id.content)).any { it.text.toString() == "https://openrouter.ai/api/v1/audio/transcriptions" }
                    }
                    if (!loaded) android.os.SystemClock.sleep(50)
                }
                assertTrue("Settings did not load", loaded)
                scenario.onActivity { activity ->
                    assertEquals("openai/whisper-1", activity.findViewById<EditText>(R.id.field_model).text.toString())
                    assertEquals("instrumentation-only-openrouter-key", activity.findViewById<EditText>(R.id.field_api_key).text.toString())
                    assertTrue("Settings screen must protect secrets from screenshots", activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    val content = activity.findViewById<View>(android.R.id.content)
                    val outputDir = activity.getExternalFilesDir(null)!!
                    capture(content, outputDir, "settings-$label")

                    val scroll = activity.findViewById<NestedScrollView>(R.id.settings_scroll)
                    val scrollContents = scroll.getChildAt(0) as ViewGroup
                    val httpCard = activity.findViewById<View>(R.id.switch_allow_insecure).parent.parent as View
                    val targetRect = Rect()
                    httpCard.getDrawingRect(targetRect)
                    scrollContents.offsetDescendantRectToMyCoords(httpCard, targetRect)
                    val scrollPeekPx = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        24f,
                        activity.resources.displayMetrics,
                    ).roundToInt()
                    scroll.scrollTo(0, (targetRect.top - scrollPeekPx).coerceAtLeast(0))
                    capture(content, outputDir, "settings-scrolled-$label")

                    val originalRoot = activity.findViewById<View>(R.id.settings_root)
                    val originalBottomBar = activity.findViewById<View>(R.id.settings_bottom_bar)
                    val contentWidth = content.width
                    val contentHeight = content.height
                    val padLeft = originalRoot.paddingLeft
                    val padTop = originalRoot.paddingTop
                    val padRight = originalRoot.paddingRight
                    val padBottom = originalRoot.paddingBottom
                    val bottomBarPadBottom = originalBottomBar.paddingBottom
                    val scaledRoot = inflaterForFontScale(activity, 2.0f).inflate(R.layout.activity_main, null, false)
                    MainActivity.configureTopBar(scaledRoot.findViewById(R.id.settings_top_bar))
                    scaledRoot.setPadding(padLeft, padTop, padRight, padBottom)
                    scaledRoot.findViewById<View>(R.id.settings_bottom_bar).apply {
                        setPadding(paddingLeft, paddingTop, paddingRight, bottomBarPadBottom)
                    }
                    scaledRoot.findViewById<EditText>(R.id.field_endpoint).setText("https://openrouter.ai/api/v1/audio/transcriptions")
                    scaledRoot.findViewById<EditText>(R.id.field_model).setText("openai/whisper-1")
                    scaledRoot.findViewById<EditText>(R.id.field_api_key).setText("instrumentation-only-openrouter-key")
                    activity.setContentView(scaledRoot)
                    scaledRoot.measure(
                        View.MeasureSpec.makeMeasureSpec(contentWidth, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(contentHeight, View.MeasureSpec.EXACTLY),
                    )
                    scaledRoot.layout(0, 0, scaledRoot.measuredWidth, scaledRoot.measuredHeight)
                    assertSettingsTopBarClearance(scaledRoot, fontScale = 2.0f, widthPx = contentWidth)
                    capture(scaledRoot, outputDir, "settings-font20-$label")

                    val height10 = captureKeyboardStates(activity, label, suffix = "", fontScale = 1.0f)
                    val height15 = captureKeyboardStates(activity, label, suffix = "-font15", fontScale = 1.5f)
                    assertTrue(
                        "Expected bounded font_scale=1.5 keyboard height ($height15) to exceed 1.0 height ($height10)",
                        height15 > height10,
                    )
                }
            }
        }
    }

    private fun captureKeyboardStates(
        activity: MainActivity,
        themeLabel: String,
        suffix: String,
        fontScale: Float,
    ): Int {
        val outputDir = activity.getExternalFilesDir(null)!!
        val keyboard = WhisperKeyboard()
        val view = keyboard.setup(
            inflaterForFontScale(activity, fontScale),
            {}, {}, {}, {}, {}, {}, {}, {}, {},
            { true },
        )
        assertEquals(fontScale, view.resources.configuration.fontScale, 0.001f)
        activity.setContentView(view)

        fun measureAndLayout(): Int {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(activity.resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(activity.resources.displayMetrics.heightPixels, View.MeasureSpec.AT_MOST),
            )
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            return view.measuredHeight
        }

        keyboard.setEndpointStatus(EndpointStatus.Ready)
        val expectedHeight = measureAndLayout()
        capture(view, outputDir, "keyboard$suffix-$themeLabel")

        keyboard.setShowShiftEnter(true)
        assertEquals(expectedHeight, measureAndLayout())
        val shiftEnter = view.findViewById<ImageButton>(R.id.btn_shift_enter)
        val period = view.findViewById<ImageButton>(R.id.btn_period)
        val questionMark = view.findViewById<ImageButton>(R.id.btn_question_mark)
        val enter = view.findViewById<ImageButton>(R.id.btn_enter)
        assertEquals(View.VISIBLE, shiftEnter.visibility)
        assertEquals(View.VISIBLE, period.visibility)
        assertEquals(View.VISIBLE, questionMark.visibility)
        assertNotNull(shiftEnter.drawable)
        assertNotNull(period.drawable)
        assertNotNull(questionMark.drawable)
        assertEquals(enter.width, shiftEnter.width)
        assertEquals(enter.height, shiftEnter.height)
        assertEquals(enter.top, shiftEnter.top)
        assertEquals(enter.bottom, shiftEnter.bottom)
        assertEquals(enter.width, period.width)
        assertEquals(enter.height, period.height)
        assertEquals(enter.top, period.top)
        assertEquals(enter.bottom, period.bottom)
        assertEquals(enter.width, questionMark.width)
        assertEquals(enter.height, questionMark.height)
        assertEquals(enter.top, questionMark.top)
        assertEquals(enter.bottom, questionMark.bottom)
        val space = view.findViewById<View>(R.id.btn_space_bar)
        assertTrue(space.left > shiftEnter.right)
        assertTrue(period.left > space.right)
        assertTrue(questionMark.left > period.right)
        assertTrue(enter.left > questionMark.right)
        val gap = space.left - shiftEnter.right
        assertEquals(gap, period.left - space.right)
        assertEquals(gap, questionMark.left - period.right)
        assertEquals(gap, enter.left - questionMark.right)
        capture(view, outputDir, "keyboard-shift-enter$suffix-$themeLabel")

        keyboard.setShowShiftEnter(false)
        keyboard.setSensitiveInput(true)
        keyboard.setEndpointStatus(EndpointStatus.Checking)
        assertSensitiveMicState(activity, view)
        assertEquals(expectedHeight, measureAndLayout())
        capture(view, outputDir, "keyboard-sensitive$suffix-$themeLabel")

        keyboard.setSensitiveInput(false)
        keyboard.setEndpointStatus(EndpointStatus.Ready)
        keyboard.tryStartRecording()
        assertEquals(expectedHeight, measureAndLayout())
        capture(view, outputDir, "keyboard-listening$suffix-$themeLabel")

        keyboard.reset()
        keyboard.showError("Could not reach the server.")
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.btn_cancel).visibility)
        assertEquals(activity.getString(R.string.retry_dictation), view.findViewById<View>(R.id.btn_mic).contentDescription)
        assertEquals(expectedHeight, measureAndLayout())
        capture(view, outputDir, "keyboard-retry$suffix-$themeLabel")
        keyboard.reset()
        return expectedHeight
    }

    private fun assertSettingsTopBarClearance(root: View, fontScale: Float, widthPx: Int) {
        val topBar = root.findViewById<MaterialToolbar>(R.id.settings_top_bar)
        val titleView = (0 until topBar.childCount)
            .map { topBar.getChildAt(it) }
            .filterIsInstance<TextView>()
            .single { it.text == topBar.title }
        val minClearancePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            12f,
            root.resources.displayMetrics,
        ).roundToInt()
        val topClearance = titleView.top
        val bottomClearance = topBar.height - titleView.bottom
        assertTrue(
            "fontScale=$fontScale width=${widthPx}px topClearance=$topClearance must be >= $minClearancePx",
            topClearance >= minClearancePx,
        )
        assertTrue(
            "fontScale=$fontScale width=${widthPx}px bottomClearance=$bottomClearance must be >= $minClearancePx",
            bottomClearance >= minClearancePx,
        )
        assertTrue(
            "fontScale=$fontScale width=${widthPx}px asymmetric clearances top=$topClearance bottom=$bottomClearance",
            abs(topClearance - bottomClearance) <= 1,
        )
        assertTrue(
            "fontScale=$fontScale width=${widthPx}px titleView top=${titleView.top} bottom=${titleView.bottom} clipped inside topBar height=${topBar.height}",
            titleView.top >= 0 && titleView.bottom <= topBar.height,
        )
        assertNotNull("fontScale=$fontScale width=${widthPx}px title layout null", titleView.layout)
        val lastLine = titleView.lineCount - 1
        assertEquals(
            "fontScale=$fontScale width=${widthPx}px title '${titleView.text}' ellipsized on line $lastLine (lines=${titleView.lineCount})",
            0,
            titleView.layout.getEllipsisCount(lastLine),
        )
    }

    private fun inflaterForFontScale(activity: MainActivity, fontScale: Float): LayoutInflater {
        val config = Configuration(activity.resources.configuration).apply {
            this.fontScale = fontScale
        }
        val scaledContext = ContextThemeWrapper(activity.createConfigurationContext(config), R.style.Theme_WhisperToInput)
        return activity.layoutInflater.cloneInContext(scaledContext)
    }

    private fun measureKeyboardAtWidth(view: View, widthPx: Int): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.AT_MOST),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        return view.measuredHeight
    }

    private fun editFields(view: View): List<EditText> = when (view) {
        is EditText -> listOf(view)
        is android.view.ViewGroup -> (0 until view.childCount).flatMap { editFields(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun textViews(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun awaitCondition(timeoutMs: Long = 5000L, predicate: () -> Boolean): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return true
            android.os.SystemClock.sleep(25)
        }
        return predicate()
    }

    // Draw only dummy test data, inside the app's own instrumentation process.
    // Production FLAG_SECURE remains enabled; no screenshot permission is added.
    private fun capture(view: View, directory: File, name: String) {
        assertTrue(view.width > 0 && view.height > 0)
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        val target = File(directory, "screenshots/$name.png")
        target.parentFile!!.mkdirs()
        target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        // AGP uninstalls the tested APK at teardown, deleting its external-files directory.
        // Copy the dummy-data screenshots out using the test runner's shell identity first.
        // UiAutomation runs a process directly; it does not interpret shell operators or quotes.
        // These fixed test-only paths contain no whitespace and carry only dummy data.
        val exported = "/sdcard/whisper-verification/$name.png"
        shell("mkdir -p /sdcard/whisper-verification")
        shell("cp ${target.absolutePath} $exported")
        assertEquals("Screenshot copy failed", exported, shell("ls $exported").trim())
    }

    @Test fun endpointRefreshButtonMeetsContrastInLightAndDarkModes() {
        try {
            for ((mode, label) in listOf(
                AppCompatDelegate.MODE_NIGHT_NO to "light",
                AppCompatDelegate.MODE_NIGHT_YES to "dark",
            )) {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    AppCompatDelegate.setDefaultNightMode(mode)
                }
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        val onPrimary = ContextCompat.getColor(activity, R.color.app_on_primary)
                        val refreshBg = ContextCompat.getColor(activity, R.color.endpoint_refresh_background)
                        val background = ContextCompat.getColor(activity, R.color.app_background)
                        val iconContrast = ColorUtils.calculateContrast(onPrimary, refreshBg)
                        val surfaceContrast = ColorUtils.calculateContrast(refreshBg, background)
                        assertTrue(
                            "Expected >= 4.5:1 icon contrast on btn_mic in $label mode, got $iconContrast",
                            iconContrast >= 4.5,
                        )
                        assertTrue(
                            "Expected >= 3.0:1 button/background contrast in $label mode, got $surfaceContrast",
                            surfaceContrast >= 3.0,
                        )

                        val keyboard = WhisperKeyboard()
                        val view = keyboard.setup(
                            activity.layoutInflater,
                            {}, {}, {}, {}, {}, {}, {}, {}, {},
                            { false },
                        )
                        val mic = view.findViewById<ImageButton>(R.id.btn_mic)
                        keyboard.setEndpointStatus(EndpointStatus.Checking)
                        assertEquals(refreshBg, mic.backgroundTintList?.defaultColor)
                        keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                        assertEquals(refreshBg, mic.backgroundTintList?.defaultColor)
                    }
                }
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
            }
        }
    }

    @Test fun modelFieldsWrapToTwoLinesAndBottomBarHandlesEdgeToEdgeAndImeInsets() {
        val originalRepoFactory = MainActivity.repositoryFactory
        val originalAvailabilityFactory = MainActivity.availabilityFactory
        val blankRepository = SettingsRepository(
            InMemoryPreferencesStore(),
            InMemoryCredentialStore(),
            InMemoryCredentialStore(),
        )
        MainActivity.repositoryFactory = { blankRepository }
        MainActivity.availabilityFactory = { EndpointAvailability { ProbeResult.InvalidEndpoint } }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Settings form did not become enabled",
                    awaitCondition(10_000L) {
                        var enabled = false
                        scenario.onActivity { activity ->
                            enabled = activity.findViewById<EditText>(R.id.field_endpoint).isEnabled
                        }
                        enabled
                    },
                )
                scenario.onActivity { activity ->
                    val root = activity.findViewById<View>(R.id.settings_root)
                    val bottomBar = activity.findViewById<View>(R.id.settings_bottom_bar)
                    val modelField = activity.findViewById<EditText>(R.id.field_model)
                    val fallbackModelField = activity.findViewById<EditText>(R.id.field_fallback_model)
                    val longModelId = "organization-namespace/very-long-whisper-transcription-model-identifier-v3-turbo"
                    modelField.setText(longModelId)
                    fallbackModelField.setText(longModelId)

                    fun measureRoot() {
                        root.measure(
                            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(2280, View.MeasureSpec.EXACTLY),
                        )
                        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    }

                    // Establish baseline bottom-bar padding with zero bottom insets.
                    ViewCompat.dispatchApplyWindowInsets(
                        root,
                        WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 48, 0, 0))
                            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 0))
                            .build(),
                    )
                    val baseBottomPadding = bottomBar.paddingBottom
                    assertEquals(0, root.paddingBottom)

                    // Apply navigation bar insets: bottom bar extends flush to the bottom edge.
                    val navInsets = WindowInsetsCompat.Builder()
                        .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(12, 48, 16, 96))
                        .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 0))
                        .build()
                    ViewCompat.dispatchApplyWindowInsets(root, navInsets)
                    assertEquals(12, root.paddingLeft)
                    assertEquals(48, root.paddingTop)
                    assertEquals(16, root.paddingRight)
                    assertEquals(0, root.paddingBottom)
                    assertEquals(baseBottomPadding + 96, bottomBar.paddingBottom)

                    // Repeated inset dispatch must be idempotent (no padding accumulation).
                    ViewCompat.dispatchApplyWindowInsets(root, navInsets)
                    assertEquals(baseBottomPadding + 96, bottomBar.paddingBottom)
                    measureRoot()
                    assertEquals(root.height, bottomBar.bottom)

                    // IME insets larger than navigation bar pad bottom bar without leaving a root strip.
                    val imeInsets = WindowInsetsCompat.Builder()
                        .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, 48, 0, 96))
                        .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 640))
                        .build()
                    ViewCompat.dispatchApplyWindowInsets(root, imeInsets)
                    assertEquals(0, root.paddingBottom)
                    assertEquals(baseBottomPadding + 640, bottomBar.paddingBottom)
                    measureRoot()
                    assertEquals(root.height, bottomBar.bottom)

                    // Closing the IME restores nav-bar-only bottom padding.
                    ViewCompat.dispatchApplyWindowInsets(root, navInsets)
                    assertEquals(0, root.paddingBottom)
                    assertEquals(baseBottomPadding + 96, bottomBar.paddingBottom)

                    assertEquals(2, modelField.maxLines)
                    assertEquals(2, fallbackModelField.maxLines)
                    assertTrue(
                        "Expected field_model to wrap onto multiple lines, got ${modelField.lineCount}",
                        modelField.lineCount >= 2,
                    )
                    assertTrue(
                        "Expected field_fallback_model to wrap onto multiple lines, got ${fallbackModelField.lineCount}",
                        fallbackModelField.lineCount >= 2,
                    )
                }
            }
        } finally {
            MainActivity.repositoryFactory = originalRepoFactory
            MainActivity.availabilityFactory = originalAvailabilityFactory
        }
    }

    @Test fun actualInputMethodSyncsShiftEnterWhenOpeningDirectlyOnSensitiveField() {
        val repository = SettingsRepository.get(context)
        runBlocking {
            repository.save(
                AppSettings(
                    model = "openai/whisper-1",
                    endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
                    apiKey = "instrumentation-only-openrouter-key",
                    showShiftEnter = true,
                    showPunctuationKeys = false,
                ),
            )
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val serviceInfo = requireNotNull(automation.serviceInfo)
        serviceInfo.flags = serviceInfo.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        val previous = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${context.packageName}/com.example.whispertoinput.WhisperInputService"
        try {
            shell("ime enable $ime")
            shell("ime set $ime")
            assertEquals(
                "Test keyboard was not selected",
                ime,
                android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD),
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(
                    "Settings window did not become ready",
                    awaitCondition(10_000L) {
                        var ready = false
                        scenario.onActivity { activity ->
                            ready = activity.hasWindowFocus() && activity.findViewById<EditText>(R.id.field_api_key).isEnabled
                        }
                        ready
                    },
                )
                // Open the IME directly on the password field before focusing any ordinary editor.
                scenario.onActivity { activity ->
                    val field = activity.findViewById<EditText>(R.id.field_api_key)
                    field.requestFocus()
                    (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
                assertTrue("Actual IME microphone did not block password field", awaitMicEnabled(false))
                assertTrue(
                    "Expected Shift+Enter button to be synced visible on a directly opened sensitive field",
                    awaitCondition(10_000L) {
                        imeWindowRoots().any { root ->
                            val shift = findImeNode(root, ":id/btn_shift_enter")
                            val period = findImeNode(root, ":id/btn_period")
                            val questionMark = findImeNode(root, ":id/btn_question_mark")
                            val hint = findImeNode(root, ":id/label_hint")
                            shift?.isVisibleToUser == true &&
                                period?.isVisibleToUser != true &&
                                questionMark?.isVisibleToUser != true &&
                                hint?.text?.toString() == context.getString(R.string.keyboard_sensitive_password_hint)
                        }
                    },
                )
            }
        } finally {
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            shell("ime disable $ime")
            runBlocking { repository.save(dummyOpenRouterSettings) }
        }
    }

    private fun imeWindowRoots(): List<android.view.accessibility.AccessibilityNodeInfo> =
        InstrumentationRegistry.getInstrumentation().uiAutomation.windows
            .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            .mapNotNull { it.root }

    private fun findImeNode(
        node: android.view.accessibility.AccessibilityNodeInfo,
        idSuffix: String,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        if (node.viewIdResourceName?.endsWith(idSuffix) == true) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findImeNode(child, idSuffix)
            if (found != null) return found
        }
        return null
    }

    @Test fun actualInputMethodStartsAndBlocksPasswordField() {
        runBlocking { SettingsRepository.get(context).save(AppSettings(model = "openai/whisper-1", endpoint = "https://openrouter.ai/api/v1/audio/transcriptions", apiKey = "instrumentation-only-openrouter-key")) }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val serviceInfo = requireNotNull(automation.serviceInfo)
        serviceInfo.flags = serviceInfo.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo
        val previous = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        val ime = "${context.packageName}/com.example.whispertoinput.WhisperInputService"
        try {
            shell("ime enable $ime")
            shell("ime set $ime")
            assertEquals("Test keyboard was not selected", ime,
                android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = android.os.SystemClock.elapsedRealtime() + 10000
                var ready = false
                while (!ready && android.os.SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { activity ->
                        ready = activity.hasWindowFocus() && activity.findViewById<EditText>(R.id.field_endpoint).isEnabled
                    }
                    if (!ready) android.os.SystemClock.sleep(100)
                }
                assertTrue("Settings window did not become ready", ready)
                scenario.onActivity { activity ->
                    val field = activity.findViewById<EditText>(R.id.field_endpoint)
                    field.requestFocus()
                    (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
                assertTrue("Actual IME microphone did not become enabled for an ordinary text field", awaitMicEnabled(true))
                scenario.onActivity { activity ->
                    val field = activity.findViewById<EditText>(R.id.field_api_key)
                    field.requestFocus()
                    (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(field, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
                assertTrue("Actual IME microphone did not block a password/private field", awaitMicEnabled(false))
            }
        } finally {
            if (!previous.isNullOrBlank()) shell("ime set $previous")
            shell("ime disable $ime")
        }
    }

    private fun awaitMicEnabled(expected: Boolean): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val roots = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
                .filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                .mapNotNull { it.root }
            if (roots.any { micEnabled(it) == expected }) return true
            android.os.SystemClock.sleep(100)
        }
        return false
    }

    private fun micEnabled(node: android.view.accessibility.AccessibilityNodeInfo): Boolean? {
        if (node.viewIdResourceName?.endsWith(":id/btn_mic") == true) return node.isEnabled
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = micEnabled(child)
            if (found != null) return found
        }
        return null
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
        }
}
