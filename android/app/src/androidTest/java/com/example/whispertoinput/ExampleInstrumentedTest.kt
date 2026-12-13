/* GPL-3.0-or-later. Device verification for the Andrew dictation fork. */
package com.example.whispertoinput

import android.Manifest
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.security.NetworkSecurityPolicy
import android.text.InputType
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.whispertoinput.keyboard.WhisperKeyboard
import com.example.whispertoinput.keyboard.WhisperKeyboard.EndpointStatus
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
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
                keyboard.tryStartTranscribing("")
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
                val enter = view.findViewById<View>(R.id.btn_enter)
                assertTrue(space.left > shift.right)
                assertEquals(enter.left - space.right, space.left - shift.right)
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
                keyboard.setEndpointStatus(EndpointStatus.Unavailable)
                assertEquals(activity.getString(R.string.endpoint_unavailable), status.text.toString())
                val readyHeight = run {
                    keyboard.setEndpointStatus(EndpointStatus.Ready)
                    measureKeyboardAtWidth(view, 1080)
                }
                if (activity.resources.displayMetrics.density == 3.0f) {
                    assertEquals(750, readyHeight)
                }

                keyboard.setEndpointStatus(EndpointStatus.Checking)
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

                keyboard.tryStartTranscribing("")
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

                retained = true
                keyboard.showError("Could not reach the server.")
                assertEquals("Tap retry or cancel · could not reach the server.", hint.text.toString())
                assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))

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

    private fun assertSensitiveMicState(activity: MainActivity, view: View) {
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
        assertEquals(activity.getString(R.string.keyboard_sensitive_hint), hintLabel.text.toString())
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
                    val contentWidth = content.width
                    val contentHeight = content.height
                    val padLeft = originalRoot.paddingLeft
                    val padTop = originalRoot.paddingTop
                    val padRight = originalRoot.paddingRight
                    val padBottom = originalRoot.paddingBottom
                    val scaledRoot = inflaterForFontScale(activity, 2.0f).inflate(R.layout.activity_main, null, false)
                    MainActivity.configureTopBar(scaledRoot.findViewById(R.id.settings_top_bar))
                    scaledRoot.setPadding(padLeft, padTop, padRight, padBottom)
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
                    if (activity.resources.displayMetrics.density == 3.0f) {
                        assertEquals(750, height10)
                    }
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
        val enter = view.findViewById<ImageButton>(R.id.btn_enter)
        assertEquals(View.VISIBLE, shiftEnter.visibility)
        assertNotNull(shiftEnter.drawable)
        assertEquals(enter.width, shiftEnter.width)
        assertEquals(enter.height, shiftEnter.height)
        assertEquals(enter.top, shiftEnter.top)
        assertEquals(enter.bottom, shiftEnter.bottom)
        val space = view.findViewById<View>(R.id.btn_space_bar)
        assertTrue(space.left > shiftEnter.right)
        assertEquals(enter.left - space.right, space.left - shiftEnter.right)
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

    @Test fun topBarIconsAlignWithSideKeysAndStatusGroup() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val keySizePx = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    56f,
                    activity.resources.displayMetrics,
                ).roundToInt()

                fun centerX(v: View): Float = (v.left + v.right) / 2f
                fun centerY(v: View): Float = (v.top + v.bottom) / 2f

                fun verifyAtFontScale(fontScale: Float, expectStatusExceedsKey: Boolean) {
                    val keyboard = WhisperKeyboard()
                    val view = keyboard.setup(
                        inflaterForFontScale(activity, fontScale),
                        {}, {}, {}, {}, {}, {}, {}, {}, {},
                        { true },
                    )
                    val previousIme = view.findViewById<View>(R.id.btn_previous_ime)
                    val settings = view.findViewById<View>(R.id.btn_settings)
                    val statusGroup = view.findViewById<View>(R.id.status_group)
                    val statusLabel = view.findViewById<TextView>(R.id.label_status)
                    val hintLabel = view.findViewById<TextView>(R.id.label_hint)
                    val cancel = view.findViewById<View>(R.id.btn_cancel)
                    val backspace = view.findViewById<View>(R.id.btn_backspace)
                    val shiftEnter = view.findViewById<ImageButton>(R.id.btn_shift_enter)
                    val enter = view.findViewById<ImageButton>(R.id.btn_enter)

                    fun assertAlignment(includeShiftEnter: Boolean) {
                        assertEquals(keySizePx, previousIme.width)
                        assertEquals(keySizePx, previousIme.height)
                        assertEquals(keySizePx, settings.width)
                        assertEquals(keySizePx, settings.height)
                        assertEquals(backspace.width, previousIme.width)
                        assertEquals(backspace.height, previousIme.height)
                        assertEquals(enter.width, settings.width)
                        assertEquals(enter.height, settings.height)
                        assertEquals(backspace.paddingLeft, previousIme.paddingLeft)
                        assertEquals(backspace.paddingRight, previousIme.paddingRight)
                        assertEquals(backspace.paddingTop, previousIme.paddingTop)
                        assertEquals(backspace.paddingBottom, previousIme.paddingBottom)
                        assertEquals(enter.paddingLeft, settings.paddingLeft)
                        assertEquals(enter.paddingRight, settings.paddingRight)
                        assertEquals(enter.paddingTop, settings.paddingTop)
                        assertEquals(enter.paddingBottom, settings.paddingBottom)

                        assertEquals(centerX(cancel), centerX(previousIme), 0f)
                        if (includeShiftEnter) {
                            assertEquals(View.VISIBLE, shiftEnter.visibility)
                            assertNotNull(shiftEnter.drawable)
                            assertEquals(keySizePx, shiftEnter.width)
                            assertEquals(keySizePx, shiftEnter.height)
                            assertEquals(enter.top, shiftEnter.top)
                            assertEquals(enter.bottom, shiftEnter.bottom)
                            assertEquals(centerX(shiftEnter), centerX(previousIme), 0f)
                        }
                        assertEquals(centerX(backspace), centerX(settings), 0f)
                        assertEquals(centerX(enter), centerX(settings), 0f)

                        val statusCenterY = centerY(statusGroup)
                        assertTrue(
                            "btn_previous_ime vertical center ${centerY(previousIme)} != status_group vertical center $statusCenterY",
                            abs(centerY(previousIme) - statusCenterY) <= 1f,
                        )
                        assertTrue(
                            "btn_settings vertical center ${centerY(settings)} != status_group vertical center $statusCenterY",
                            abs(centerY(settings) - statusCenterY) <= 1f,
                        )
                    }

                    keyboard.setEndpointStatus(EndpointStatus.Ready)
                    keyboard.setShowShiftEnter(true)
                    val readyHeight = measureKeyboardAtWidth(view, 1080)
                    if (expectStatusExceedsKey) {
                        assertTrue(
                            "Expected font_scale=$fontScale status_group (${statusGroup.height}px) to exceed button height (${previousIme.height}px)",
                            statusGroup.height > previousIme.height,
                        )
                    } else {
                        assertEquals(keySizePx, statusGroup.height)
                    }
                    assertAlignment(includeShiftEnter = true)

                    keyboard.setShowShiftEnter(false)
                    keyboard.showError("Could not reach the server.")
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    if (expectStatusExceedsKey) {
                        assertTrue(
                            "Expected font_scale=$fontScale status_group (${statusGroup.height}px) to exceed button height (${previousIme.height}px)",
                            statusGroup.height > previousIme.height,
                        )
                    } else {
                        assertEquals(keySizePx, statusGroup.height)
                    }
                    assertAlignment(includeShiftEnter = false)
                    assertEquals(
                        "Status title '${statusLabel.text}' clipped at font_scale=$fontScale",
                        0,
                        statusLabel.layout.getEllipsisCount(0),
                    )
                    assertTrue(hintLabel.lineCount <= 2)

                    keyboard.reset()
                    keyboard.setSensitiveInput(true)
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    assertEquals(
                        "Status title '${statusLabel.text}' clipped at font_scale=$fontScale",
                        0,
                        statusLabel.layout.getEllipsisCount(0),
                    )
                    keyboard.setSensitiveInput(false)

                    keyboard.setEndpointStatus(EndpointStatus.Checking)
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    keyboard.setEndpointStatus(
                        EndpointStatus.Unavailable,
                        "Primary: Cannot reach the server. Fallback: Connected, but model \"openai/whisper-1\" is not on the server.",
                    )
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    keyboard.setEndpointStatus(EndpointStatus.ReadyFallback)
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    keyboard.setEndpointStatus(EndpointStatus.Ready)
                    keyboard.tryStartRecording()
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                    keyboard.tryStartTranscribing("")
                    assertEquals(readyHeight, measureKeyboardAtWidth(view, 1080))
                }

                verifyAtFontScale(fontScale = 1.0f, expectStatusExceedsKey = false)
                verifyAtFontScale(fontScale = 1.5f, expectStatusExceedsKey = true)
            }
        }
    }

    @Test fun fontScaleBoundingPreservesSmallScalesAndClampsLargeScales() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density

                fun inflateAndMeasure(fontScale: Float): Triple<View, TextView, TextView> {
                    val keyboard = WhisperKeyboard()
                    val view = keyboard.setup(
                        inflaterForFontScale(activity, fontScale),
                        {}, {}, {}, {}, {}, {}, {}, {}, {},
                        { true },
                    )
                    keyboard.setEndpointStatus(EndpointStatus.Ready)
                    measureKeyboardAtWidth(view, 1080)
                    return Triple(
                        view,
                        view.findViewById(R.id.label_status),
                        view.findViewById(R.id.label_hint),
                    )
                }

                val (_, status085, hint085) = inflateAndMeasure(0.85f)
                assertEquals(16f * 0.85f * density, status085.textSize, 0.01f)
                assertEquals(12f * 0.85f * density, hint085.textSize, 0.01f)

                val (view10, status10, hint10) = inflateAndMeasure(1.0f)
                assertEquals(16f * density, status10.textSize, 0.01f)
                assertEquals(12f * density, hint10.textSize, 0.01f)

                val (view15, status15, hint15) = inflateAndMeasure(1.5f)
                assertTrue(status15.textSize > status10.textSize)
                assertTrue(hint15.textSize > hint10.textSize)
                assertTrue(status15.textSize < 16f * 1.5f * density)
                assertTrue(hint15.textSize < 12f * 1.5f * density)

                val (view20, status20, hint20) = inflateAndMeasure(2.0f)
                assertEquals(status15.textSize, status20.textSize, 0.01f)
                assertEquals(hint15.textSize, hint20.textSize, 0.01f)
                assertEquals(view15.measuredHeight, view20.measuredHeight)
                assertTrue(view15.measuredHeight > view10.measuredHeight)
            }
        }
    }

    @Test fun settingsLayoutConsistencyAndTopBarClearance() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                fun dp(value: Float): Int = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    value,
                    activity.resources.displayMetrics,
                ).roundToInt()

                val narrowWidthPx = dp(320f)
                val fullWidthPx = activity.resources.displayMetrics.widthPixels
                val fullHeightPx = activity.resources.displayMetrics.heightPixels

                for (fontScale in listOf(1.0f, 1.5f, 2.0f)) {
                    for (widthPx in listOf(fullWidthPx, narrowWidthPx)) {
                        val scaled = inflaterForFontScale(activity, fontScale).inflate(R.layout.activity_main, null, false)
                        MainActivity.configureTopBar(scaled.findViewById(R.id.settings_top_bar))
                        scaled.measure(
                            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(fullHeightPx, View.MeasureSpec.EXACTLY),
                        )
                        scaled.layout(0, 0, scaled.measuredWidth, scaled.measuredHeight)
                        assertSettingsTopBarClearance(scaled, fontScale, widthPx)
                    }
                }

                val root = activity.findViewById<View>(R.id.settings_root)
                val divider = root.findViewById<View>(R.id.settings_bottom_divider)
                val bottomBar = root.findViewById<View>(R.id.settings_bottom_bar)
                val scroll = root.findViewById<NestedScrollView>(R.id.settings_scroll)
                val btnApply = root.findViewById<MaterialButton>(R.id.btn_settings_apply)
                assertEquals(View.VISIBLE, divider.visibility)
                assertEquals(bottomBar.width, divider.width)
                assertTrue("Divider must be at least 1dp", divider.height >= dp(1f))
                assertEquals(divider.top, scroll.bottom)
                assertEquals(bottomBar.top, divider.bottom)

                val minTouchPx = dp(48f)
                assertTrue("Apply button height ${btnApply.height} < 48dp", btnApply.height >= minTouchPx)
                assertEquals(0, btnApply.insetTop)
                assertEquals(0, btnApply.insetBottom)
                val applyTopGap = btnApply.top
                val applyBottomGap = bottomBar.height - btnApply.bottom
                assertTrue("Bottom bar gaps must be positive ($applyTopGap, $applyBottomGap)", applyTopGap > 0 && applyBottomGap > 0)
                assertTrue(
                    "Bottom bar padding must be symmetric around btn_settings_apply ($applyTopGap vs $applyBottomGap)",
                    abs(applyTopGap - applyBottomGap) <= 1,
                )

                val endpoint = root.findViewById<EditText>(R.id.field_endpoint)
                val fallbackEndpoint = root.findViewById<EditText>(R.id.field_fallback_endpoint)
                assertEquals(endpoint.maxLines, fallbackEndpoint.maxLines)
                assertEquals(3, fallbackEndpoint.maxLines)
                assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI, endpoint.inputType)
                assertEquals(endpoint.inputType, fallbackEndpoint.inputType)
                assertEquals(EditorInfo.IME_ACTION_NEXT, endpoint.imeOptions)
                assertEquals(endpoint.imeOptions, fallbackEndpoint.imeOptions)

                val apiKey = root.findViewById<EditText>(R.id.field_api_key)
                val fallbackApiKey = root.findViewById<EditText>(R.id.field_fallback_api_key)
                assertEquals(1, apiKey.maxLines)
                assertEquals(1, fallbackApiKey.maxLines)
                assertEquals(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, apiKey.inputType)
                assertEquals(apiKey.inputType, fallbackApiKey.inputType)
                assertEquals(EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING, apiKey.imeOptions)
                assertEquals(apiKey.imeOptions, fallbackApiKey.imeOptions)

                val btnPermission = root.findViewById<MaterialButton>(R.id.btn_permission)
                val btnEnableKeyboard = root.findViewById<MaterialButton>(R.id.btn_enable_keyboard)
                val btnChooseKeyboard = root.findViewById<MaterialButton>(R.id.btn_choose_keyboard)
                val btnTestConnection = root.findViewById<MaterialButton>(R.id.btn_test_connection)
                val setupCardContents = btnPermission.parent as ViewGroup
                val setupHeading = root.findViewById<View>(R.id.setup_heading)
                val micStatus = root.findViewById<View>(R.id.microphone_status)
                val kbStatus = root.findViewById<View>(R.id.keyboard_status)

                assertEquals(dp(16f), setupCardContents.paddingTop)
                assertEquals(setupCardContents.paddingTop, setupCardContents.paddingBottom)
                assertEquals(setupCardContents.paddingTop, setupHeading.top)
                assertEquals(setupCardContents.paddingBottom, setupCardContents.height - btnChooseKeyboard.bottom)

                val allButtons = listOf(btnPermission, btnEnableKeyboard, btnChooseKeyboard, btnTestConnection, btnApply)
                for (button in allButtons) {
                    assertTrue("Button ${button.id} height ${button.height} < 48dp", button.height >= minTouchPx)
                    assertEquals(0, button.insetTop)
                    assertEquals(0, button.insetBottom)
                    assertEquals(btnApply.height, button.height)
                    assertEquals(btnApply.cornerRadius, button.cornerRadius)
                    assertEquals(btnApply.iconSize, button.iconSize)
                    assertEquals(btnApply.iconGravity, button.iconGravity)
                }

                val micGap = btnPermission.top - micStatus.bottom
                val kbGap = btnEnableKeyboard.top - kbStatus.bottom
                val buttonGap = btnChooseKeyboard.top - btnEnableKeyboard.bottom
                assertEquals(dp(8f), micGap)
                assertEquals(micGap, kbGap)
                assertEquals(micGap, buttonGap)

                val switchPairs = listOf(
                    R.id.switch_allow_insecure to R.id.http_warning,
                    R.id.switch_auto_record to R.id.auto_record_description,
                    R.id.switch_auto_switch to R.id.auto_switch_description,
                    R.id.switch_trailing_space to R.id.trailing_space_description,
                    R.id.switch_shift_enter to R.id.shift_enter_description,
                )
                val expectedSwitchDescGap = dp(4f)
                for ((switchId, descId) in switchPairs) {
                    val switchView = root.findViewById<MaterialSwitch>(switchId)
                    val descView = root.findViewById<TextView>(descId)
                    val gap = descView.top - switchView.bottom
                    assertEquals("Switch description gap mismatch for ${resourcesName(switchId)}", expectedSwitchDescGap, gap)
                }
                assertTrue("Expected density > 0", density > 0f)
            }
        }
    }

    private fun resourcesName(id: Int): String = context.resources.getResourceEntryName(id)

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
