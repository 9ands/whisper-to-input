/*
 * This file is part of Whisper To Input, see <https://github.com/j3soon/whisper-to-input>.
 *
 * Copyright (c) 2023-2025 Yan-Bin Diau, Johnson Sun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.whispertoinput

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val MICROPHONE_PERMISSION_REQUEST_CODE = 200
private const val PREF_LEGACY_MICROPHONE_REQUESTED = "microphone_requested"
private const val PREF_MICROPHONE_PERMANENTLY_DENIED = "microphone_permanently_denied"
private const val STATE_MIC_SESSION_PERMANENTLY_DENIED = "mic_session_permanently_denied"
private const val STATE_MIC_UNPROMPTED_DENIALS = "mic_unprompted_denials"
private const val STATE_MIC_PENDING_REQUEST = "mic_pending_request"
private const val STATE_MIC_RATIONALE_BEFORE_REQUEST = "mic_rationale_before_request"
private const val STATE_MIC_AWAITING_APP_SETTINGS_RETURN = "mic_awaiting_app_settings_return"

internal interface MicrophonePermissionHost {
    fun isGranted(): Boolean
    fun shouldShowRationale(): Boolean
    fun requestPermission(requestCode: Int)
    fun openAppSettings(): Boolean
}

class MainActivity : AppCompatActivity() {
    private lateinit var repository: SettingsRepository
    private lateinit var availability: EndpointAvailability
    private lateinit var diagnostics: SettingsDiagnosticsController
    private lateinit var permissionHost: MicrophonePermissionHost
    private lateinit var permissionState: MicrophonePermissionState
    private lateinit var endpoint: TextInputEditText
    private lateinit var fallbackEndpoint: TextInputEditText
    private lateinit var fallbackModel: TextInputEditText
    private lateinit var fallbackLanguage: TextInputEditText
    private lateinit var fallbackApiKey: TextInputEditText
    private lateinit var model: TextInputEditText
    private lateinit var language: TextInputEditText
    private lateinit var apiKey: TextInputEditText
    private lateinit var autoRecord: MaterialSwitch
    private lateinit var autoSwitch: MaterialSwitch
    private lateinit var shiftEnter: MaterialSwitch
    private lateinit var punctuationKeys: MaterialSwitch
    private lateinit var trailingSpace: MaterialSwitch
    private lateinit var allowInsecure: MaterialSwitch
    private lateinit var saveButton: MaterialButton
    private lateinit var testButton: MaterialButton
    private lateinit var testResult: TextView
    private var loaded = false
    private var busy = false
    private var savedSettings: AppSettings? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Secrets are never included in screenshots, recents, autofill or view-state bundles.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        configureTopBar(findViewById(R.id.settings_top_bar))
        val root = findViewById<View>(R.id.settings_root)
        val bottomBar = findViewById<View>(R.id.settings_bottom_bar)
        val bottomBarPaddingBottom = bottomBar.paddingBottom
        root.fitsSystemWindows = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            bottomBar.setPadding(
                bottomBar.paddingLeft,
                bottomBar.paddingTop,
                bottomBar.paddingRight,
                bottomBarPaddingBottom + maxOf(bars.bottom, ime.bottom),
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars =
            resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK !=
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        listOf(R.id.setup_heading, R.id.server_heading, R.id.fallback_server_heading, R.id.behavior_heading).forEach {
            ViewCompat.setAccessibilityHeading(findViewById(it), true)
        }
        repository = repositoryFactory(applicationContext)
        availability = availabilityFactory()
        permissionHost = microphonePermissionHostFactory(this)
        permissionState = MicrophonePermissionState(
            persistedPermanentlyDenied = getPreferences(MODE_PRIVATE).getBoolean(PREF_MICROPHONE_PERMANENTLY_DENIED, false),
            sessionPermanentlyDenied = savedInstanceState?.getBoolean(STATE_MIC_SESSION_PERMANENTLY_DENIED, false) ?: false,
            unpromptedDenials = savedInstanceState?.getInt(STATE_MIC_UNPROMPTED_DENIALS, 0) ?: 0,
            pendingRequest = savedInstanceState?.getBoolean(STATE_MIC_PENDING_REQUEST, false) ?: false,
            rationaleBeforeRequest = savedInstanceState?.getBoolean(STATE_MIC_RATIONALE_BEFORE_REQUEST, false) ?: false,
            awaitingAppSettingsReturn = savedInstanceState?.getBoolean(STATE_MIC_AWAITING_APP_SETTINGS_RETURN, false) ?: false,
        )
        endpoint = findViewById(R.id.field_endpoint)
        fallbackEndpoint = findViewById(R.id.field_fallback_endpoint)
        fallbackApiKey = findViewById(R.id.field_fallback_api_key)
        fallbackModel = findViewById(R.id.field_fallback_model)
        fallbackLanguage = findViewById(R.id.field_fallback_language_code)
        model = findViewById(R.id.field_model)
        language = findViewById(R.id.field_language_code)
        apiKey = findViewById(R.id.field_api_key)
        listOf(endpoint, fallbackEndpoint).forEach { field ->
            field.setHorizontallyScrolling(false)
            field.maxLines = 3
        }
        listOf(model, fallbackModel).forEach { field ->
            field.setHorizontallyScrolling(false)
            field.maxLines = 2
        }
        listOf(apiKey, fallbackApiKey).forEach { field ->
            field.isSaveEnabled = false
            field.isSaveFromParentEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                field.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
        }
        autoRecord = findViewById(R.id.switch_auto_record)
        autoSwitch = findViewById(R.id.switch_auto_switch)
        shiftEnter = findViewById(R.id.switch_shift_enter)
        punctuationKeys = findViewById(R.id.switch_punctuation_keys)
        trailingSpace = findViewById(R.id.switch_trailing_space)
        allowInsecure = findViewById(R.id.switch_allow_insecure)
        saveButton = findViewById(R.id.btn_settings_apply)
        testButton = findViewById(R.id.btn_test_connection)
        testResult = findViewById(R.id.connection_result)
        diagnostics = SettingsDiagnosticsController(
            scope = lifecycleScope,
            inspect = { settings -> availability.inspect(settings, checkBoth = true) },
            onCheckingChanged = { checking ->
                if (checking) {
                    testResult.visibility = View.VISIBLE
                    testResult.setText(R.string.testing_connection)
                }
                refreshButtons()
            },
            onResult = { selection ->
                testResult.visibility = View.VISIBLE
                testResult.text = selection.settingsStatusText(this)
            },
            onError = {
                testResult.visibility = View.VISIBLE
                testResult.setText(R.string.endpoint_unreachable)
            },
        )
        listOf(endpoint, fallbackEndpoint, fallbackApiKey, fallbackModel, fallbackLanguage, model, language, apiKey).forEach { field ->
            field.doAfterTextChanged { invalidateDiagnostics(); refreshButtons() }
        }
        listOf(autoRecord, autoSwitch, trailingSpace, shiftEnter, punctuationKeys, allowInsecure).forEach { toggle ->
            toggle.setOnCheckedChangeListener { _, _ -> invalidateDiagnostics(); refreshButtons() }
        }
        findViewById<MaterialButton>(R.id.btn_permission).setOnClickListener {
            onRequestMicrophonePermission(it)
        }
        findViewById<MaterialButton>(R.id.btn_enable_keyboard).setOnClickListener {
            openSystemScreen(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.btn_choose_keyboard).setOnClickListener {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
        saveButton.setOnClickListener { saveSettings() }
        testButton.setOnClickListener { testConnection() }
        loadSettings()
    }

    override fun onResume() {
        super.onResume()
        refreshSetupStatus(returnedFromSystemScreen = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::permissionState.isInitialized) {
            val snapshot = permissionState.snapshot()
            outState.putBoolean(STATE_MIC_SESSION_PERMANENTLY_DENIED, snapshot.sessionPermanentlyDenied)
            outState.putInt(STATE_MIC_UNPROMPTED_DENIALS, snapshot.unpromptedDenials)
            outState.putBoolean(STATE_MIC_PENDING_REQUEST, snapshot.pendingRequest)
            outState.putBoolean(STATE_MIC_RATIONALE_BEFORE_REQUEST, snapshot.rationaleBeforeRequest)
            outState.putBoolean(STATE_MIC_AWAITING_APP_SETTINGS_RETURN, snapshot.awaitingAppSettingsReturn)
        }
    }

    private fun readForm() = AppSettings(
        endpoint = endpoint.text.toString().trim(),
        fallbackEndpoint = fallbackEndpoint.text.toString().trim(),
        fallbackApiKey = fallbackApiKey.text.toString().trim(),
        fallbackModel = fallbackModel.text.toString().trim(),
        fallbackLanguage = fallbackLanguage.text.toString().trim(),
        model = model.text.toString().trim(),
        language = language.text.toString().trim(),
        apiKey = apiKey.text.toString().trim(),
        autoRecord = autoRecord.isChecked,
        autoSwitch = autoSwitch.isChecked,
        trailingSpace = trailingSpace.isChecked,
        showShiftEnter = shiftEnter.isChecked,
        showPunctuationKeys = punctuationKeys.isChecked,
        allowInsecure = allowInsecure.isChecked,
    )

    private fun applySettingsToForm(settings: AppSettings) {
        endpoint.setText(settings.endpoint)
        fallbackEndpoint.setText(settings.fallbackEndpoint)
        fallbackApiKey.setText(settings.fallbackApiKey)
        fallbackModel.setText(settings.fallbackModel)
        fallbackLanguage.setText(settings.fallbackLanguage)
        model.setText(settings.model)
        language.setText(settings.language)
        apiKey.setText(settings.apiKey)
        autoRecord.isChecked = settings.autoRecord
        autoSwitch.isChecked = settings.autoSwitch
        trailingSpace.isChecked = settings.trailingSpace
        shiftEnter.isChecked = settings.showShiftEnter
        punctuationKeys.isChecked = settings.showPunctuationKeys
        allowInsecure.isChecked = settings.allowInsecure
    }

    private fun loadSettings() {
        loaded = false
        invalidateDiagnostics()
        setBusy(true)
        lifecycleScope.launch {
            var loadedSettings: AppSettings? = null
            try {
                val settings = repository.load()
                applySettingsToForm(settings)
                savedSettings = settings
                loaded = true
                loadedSettings = settings
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val message = SettingsRepository.userFacingLoadError(e, getString(R.string.settings_load_failed))
                Snackbar.make(findViewById(R.id.settings_root), message, Snackbar.LENGTH_INDEFINITE)
                    .setAction(R.string.reenter_settings) {
                        // Do not silently retry with empty credentials. Explicit recovery enables
                        // the form; the service still refuses unreadable settings until Save succeeds.
                        applySettingsToForm(AppSettings())
                        savedSettings = null
                        loaded = true
                        invalidateDiagnostics()
                        setBusy(false)
                    }.show()
            } finally {
                setBusy(false)
            }
            val settings = loadedSettings
            if (settings != null && SettingsDiagnosticsController.shouldAutoCheck(settings)) {
                diagnostics.start(settings)
            }
        }
    }

    private fun validatedForm(): AppSettings? {
        val settings = readForm()
        listOf(
            R.id.input_endpoint,
            R.id.input_model,
            R.id.input_language,
            R.id.input_api_key,
            R.id.input_fallback_endpoint,
            R.id.input_fallback_model,
            R.id.input_fallback_language,
            R.id.input_fallback_api_key,
        ).forEach {
            findViewById<TextInputLayout>(it).error = null
        }
        val error = SettingsValidator.validate(settings) ?: return settings
        val input = findViewById<TextInputLayout>(error.field.inputLayoutId())
        input.error = getString(error.reason.messageResId())
        input.editText?.requestFocus()
        return null
    }

    private fun saveSettings() {
        if (!loaded || busy) return
        val settings = validatedForm() ?: return
        invalidateDiagnostics()
        setBusy(true)
        lifecycleScope.launch {
            var saved = false
            try {
                // Repository persistence finishes before announcing success; keys are destination-bound.
                repository.save(settings)
                savedSettings = settings
                saved = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showMessage(R.string.settings_save_failed)
            } finally {
                setBusy(false)
            }
            if (saved) {
                Snackbar.make(findViewById(R.id.settings_root), R.string.successfully_set, Snackbar.LENGTH_SHORT).show()
                if (SettingsDiagnosticsController.shouldAutoCheck(settings)) {
                    diagnostics.start(settings)
                }
            }
        }
    }

    private fun testConnection() {
        if (!loaded || busy) return
        val settings = validatedForm() ?: return
        diagnostics.start(settings)
    }

    private fun invalidateDiagnostics() {
        diagnostics.cancel()
        if (testResult.visibility != View.GONE) testResult.visibility = View.GONE
        if (testResult.text.isNotEmpty()) testResult.text = ""
    }

    private fun setBusy(value: Boolean) {
        busy = value
        listOf(endpoint, fallbackEndpoint, fallbackApiKey, fallbackModel, fallbackLanguage, model, language, apiKey, autoRecord, autoSwitch, trailingSpace, shiftEnter, punctuationKeys, allowInsecure)
            .forEach { it.isEnabled = loaded && !busy }
        saveButton.setText(if (value) R.string.settings_working else R.string.settings_btn_apply)
        refreshButtons()
    }

    private fun refreshButtons() {
        saveButton.isEnabled = loaded && !busy && readForm() != savedSettings
        testButton.isEnabled = loaded && !busy && !diagnostics.isChecking
    }

    private fun refreshSetupStatus(returnedFromSystemScreen: Boolean = false) {
        val granted = permissionHost.isGranted()
        val shouldShowRationale = if (granted) false else permissionHost.shouldShowRationale()
        permissionState.syncStatus(
            isGranted = granted,
            shouldShowRationale = shouldShowRationale,
            returnedFromSystemScreen = returnedFromSystemScreen,
        )
        persistMicrophonePermissionState()
        findViewById<TextView>(R.id.microphone_status).setText(if (granted) R.string.microphone_allowed else R.string.microphone_needed)
        findViewById<MaterialButton>(R.id.btn_permission).apply {
            isEnabled = !granted
            setText(
                when {
                    granted -> R.string.microphone_ready
                    permissionState.shouldOpenAppSettings -> R.string.open_app_settings
                    else -> R.string.grant_microphone_permission
                },
            )
        }
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = manager.enabledInputMethodList.any {
            it.packageName == packageName && it.serviceName == WhisperInputService::class.java.name
        }
        findViewById<TextView>(R.id.keyboard_status).setText(if (enabled) R.string.keyboard_enabled else R.string.keyboard_not_enabled)
        findViewById<MaterialButton>(R.id.btn_choose_keyboard).isEnabled = enabled
    }

    @Suppress("UNUSED_PARAMETER")
    fun onRequestMicrophonePermission(view: View) {
        val granted = permissionHost.isGranted()
        val shouldShowRationale = if (granted) false else permissionHost.shouldShowRationale()
        val action = permissionState.onRequestButtonClick(
            isGranted = granted,
            shouldShowRationale = shouldShowRationale,
        )
        persistMicrophonePermissionState()
        when (action) {
            MicrophonePermissionAction.NONE -> refreshSetupStatus()
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION ->
                permissionHost.requestPermission(MICROPHONE_PERMISSION_REQUEST_CODE)
            MicrophonePermissionAction.OPEN_APP_SETTINGS -> openAppSettings()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MICROPHONE_PERMISSION_REQUEST_CODE) {
            val result = MicrophonePermissionState.parsePermissionResult(
                targetPermission = Manifest.permission.RECORD_AUDIO,
                permissions = permissions,
                grantResults = grantResults,
                grantedValue = PackageManager.PERMISSION_GRANTED,
            )
            val granted = permissionHost.isGranted()
            val shouldShowRationale = if (granted) false else permissionHost.shouldShowRationale()
            val outcome = permissionState.onRequestResult(
                result = result,
                isGranted = granted,
                shouldShowRationale = shouldShowRationale,
            )
            persistMicrophonePermissionState()
            refreshSetupStatus(returnedFromSystemScreen = false)
            when (outcome) {
                MicrophonePermissionOutcome.GRANTED,
                MicrophonePermissionOutcome.CANCELLED -> Unit
                MicrophonePermissionOutcome.DENIED_CAN_ASK_AGAIN ->
                    showMessage(R.string.mic_permission_required)
                MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS,
                MicrophonePermissionOutcome.PERMANENTLY_DENIED ->
                    showPermissionSettingsMessage()
            }
        }
    }

    private fun persistMicrophonePermissionState() {
        val prefs = getPreferences(MODE_PRIVATE)
        val permanentlyDenied = permissionState.persistedPermanentlyDenied
        val hasLegacy = prefs.contains(PREF_LEGACY_MICROPHONE_REQUESTED)
        if (!hasLegacy && prefs.getBoolean(PREF_MICROPHONE_PERMANENTLY_DENIED, false) == permanentlyDenied) {
            return
        }
        prefs.edit()
            .putBoolean(PREF_MICROPHONE_PERMANENTLY_DENIED, permanentlyDenied)
            .remove(PREF_LEGACY_MICROPHONE_REQUESTED)
            .apply()
    }

    private fun openAppSettings() {
        if (permissionHost.openAppSettings()) {
            permissionState.onAppSettingsOpened()
        }
    }

    private fun openSystemScreen(intent: Intent): Boolean = try {
        startActivity(intent)
        true
    } catch (_: Exception) {
        showMessage(R.string.system_screen_unavailable)
        false
    }

    private fun showPermissionSettingsMessage() {
        Snackbar.make(findViewById(R.id.settings_root), R.string.mic_permission_required, Snackbar.LENGTH_LONG)
            .setAction(R.string.open_app_settings) { openAppSettings() }
            .show()
    }

    private fun showMessage(message: Int) {
        Snackbar.make(findViewById(R.id.settings_root), message, Snackbar.LENGTH_LONG).show()
    }

    companion object {
        internal var repositoryFactory: (Context) -> SettingsRepository = { SettingsRepository.get(it) }
        internal var availabilityFactory: () -> EndpointAvailability = { EndpointAvailability() }
        internal var microphonePermissionHostFactory: (MainActivity) -> MicrophonePermissionHost = { activity ->
            object : MicrophonePermissionHost {
                override fun isGranted(): Boolean =
                    ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED

                override fun shouldShowRationale(): Boolean =
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)

                override fun requestPermission(requestCode: Int) {
                    ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), requestCode)
                }

                override fun openAppSettings(): Boolean = activity.openSystemScreen(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
                )
            }
        }

        internal fun configureTopBar(toolbar: MaterialToolbar) {
            for (index in 0 until toolbar.childCount) {
                val child = toolbar.getChildAt(index)
                if (child is TextView && child.text == toolbar.title) {
                    child.isSingleLine = false
                    child.maxLines = 2
                }
            }
        }
    }
}

private fun SettingsField.inputLayoutId(): Int = when (this) {
    SettingsField.ENDPOINT -> R.id.input_endpoint
    SettingsField.MODEL -> R.id.input_model
    SettingsField.LANGUAGE -> R.id.input_language
    SettingsField.API_KEY -> R.id.input_api_key
    SettingsField.FALLBACK_ENDPOINT -> R.id.input_fallback_endpoint
    SettingsField.FALLBACK_MODEL -> R.id.input_fallback_model
    SettingsField.FALLBACK_LANGUAGE -> R.id.input_fallback_language
    SettingsField.FALLBACK_API_KEY -> R.id.input_fallback_api_key
}

private fun SettingsValidationReason.messageResId(): Int = when (this) {
    SettingsValidationReason.INVALID_ENDPOINT,
    SettingsValidationReason.ENDPOINT_CREDENTIALS_OR_FRAGMENT -> R.string.invalid_endpoint
    SettingsValidationReason.ENDPOINT_CREDENTIAL_QUERY -> R.string.endpoint_credential_query
    SettingsValidationReason.HTTP_NOT_ALLOWED -> R.string.http_not_allowed
    SettingsValidationReason.HTTP_KEY_NOT_ALLOWED -> R.string.http_key_not_allowed
    SettingsValidationReason.INVALID_MODEL -> R.string.invalid_model
    SettingsValidationReason.INVALID_LANGUAGE -> R.string.invalid_language
    SettingsValidationReason.ENGLISH_MODEL_ONLY -> R.string.english_model_only
    SettingsValidationReason.INVALID_API_KEY -> R.string.invalid_api_key
    SettingsValidationReason.FALLBACK_API_KEY_WITHOUT_ENDPOINT -> R.string.fallback_api_key_without_endpoint
}
