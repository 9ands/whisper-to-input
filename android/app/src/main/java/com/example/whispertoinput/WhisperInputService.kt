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

import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.example.whispertoinput.keyboard.WhisperKeyboard
import com.example.whispertoinput.keyboard.WhisperKeyboard.EndpointStatus
import com.example.whispertoinput.recorder.RecorderManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.LinkProperties
import kotlinx.coroutines.flow.drop
import java.io.File

private const val AUDIO_MEDIA_TYPE_M4A = "audio/mp4"
private const val IME_SWITCH_OPTION_AVAILABILITY_API_LEVEL = 28

class WhisperInputService : InputMethodService() {
    private val whisperKeyboard = WhisperKeyboard()
    private val whisperTranscriber = WhisperTranscriber()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var recorderManager: RecorderManager? = null
    private var settingsJob: Job? = null
    private var transcriptionJob: Job? = null
    private val availability = EndpointAvailability()
    private val repository by lazy { SettingsRepository.get(this) }
    private var networkCallbackRegistered = false
    private var networkRefreshJob: Job? = null
    private val networkRefreshHandler = Handler(Looper.getMainLooper())
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private lateinit var networkTracker: NetworkChangeTracker
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = network.networkHandle
            dispatchNetworkEvent { networkTracker.onAvailable(handle) }
        }
        override fun onLost(network: Network) {
            val handle = network.networkHandle
            dispatchNetworkEvent { networkTracker.onLost(handle) }
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val handle = network.networkHandle
            val snapshot = capabilities.toSnapshot()
            dispatchNetworkEvent { networkTracker.onCapabilitiesChanged(handle, snapshot) }
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            val handle = network.networkHandle
            val snapshot = properties.toSnapshot()
            dispatchNetworkEvent { networkTracker.onLinkPropertiesChanged(handle, snapshot) }
        }
    }

    private var generation = 0L
    private var requestGeneration = 0L
    private var windowShown = false
    private var inputViewActive = false
    private var keyboardReady = false
    private var destroyed = false
    private var editorInfo: EditorInfo? = null
    private var activeSession: EditorSession? = null

    // The connection is captured once. A callback must never look up a replacement editor to type.
    private class EditorSession(
        val generation: Long,
        val connection: InputConnection,
        val inputType: Int,
        val imeOptions: Int,
        val actionId: Int,
        val hasActionLabel: Boolean,
    ) {
        var settings: AppSettings? = null
        var selectedSettings: AppSettings? = null
        var usingFallback = false
        var userInteracted = false
        var networkChangedDuringDictation = false
        var recordingFile: File? = null
        var audio: ByteArray? = null
        var dictationActive = false
        var suffix = ""
        var transcribing = false
    }

    private fun dispatchNetworkEvent(update: () -> Boolean) {
        networkRefreshHandler.post {
            if (destroyed || !update()) return@post
            val current = activeSession
            if (current != null && current.dictationActive) {
                current.networkChangedDuringDictation = true
                return@post
            }
            // Connectivity delivers availability, capabilities and routes in a burst.
            networkRefreshJob?.cancel()
            networkRefreshJob = serviceScope.launch refresh@{
                delay(150)
                val session = activeSession ?: return@refresh
                if (!isCurrentDictationTarget(session)) return@refresh
                if (session.dictationActive) {
                    session.networkChangedDuringDictation = true
                    return@refresh
                }
                checkEndpointsOnce(session)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        networkTracker = NetworkChangeTracker(connectivity.activeNetwork?.networkHandle)
        connectivity.registerDefaultNetworkCallback(networkCallback)
        networkCallbackRegistered = true
        serviceScope.launch {
            repository.changes.drop(1).collect {
                val session = activeSession
                if (session != null && isCurrentDictationTarget(session)) {
                    if (session.dictationActive) session.networkChangedDuringDictation = true
                    else checkEndpointsOnce(session)
                }
            }
        }
        recorderManager = RecorderManager(this).apply {
            setOnUpdateMicrophoneAmplitude { amplitude ->
                val session = activeSession
                if (keyboardReady && session != null && isCurrentDictationTarget(session)) {
                    whisperKeyboard.updateMicrophoneAmplitude(amplitude)
                }
            }
            setOnLimitReached {
                val session = activeSession
                if (session != null && isCurrentDictationTarget(session) && isRecording) {
                    whisperKeyboard.tryStartTranscribing("")
                } else {
                    cancel()
                }
            }
            setOnRecordingError {
                val session = activeSession
                session?.recordingFile?.delete()
                session?.recordingFile = null
                session?.audio = null
                session?.suffix = ""
                session?.dictationActive = false
                if (session != null && isCurrentTarget(session)) {
                    showError("Recording failed. Please try again.")
                    if (session.networkChangedDuringDictation || session.selectedSettings == null) {
                        checkEndpointsOnce(session)
                    }
                }
            }
        }
    }

    override fun onCreateInputView(): View {
        invalidateSession()
        keyboardReady = false
        val view = whisperKeyboard.setup(
            layoutInflater,
            { onStartRecording() },
            { onCancelRecording() },
            { attachToEnd -> onStartTranscription(attachToEnd) },
            { onCancelTranscription() },
            { onDeleteText() },
            { onEnter() },
            { onSpaceBar() },
            { onSwitchIme() },
            { onOpenSettings() },
            { shouldShowRetry() },
            { onShiftEnter() },
            { onRefreshEndpoints() },
        )
        keyboardReady = true
        whisperKeyboard.setSensitiveInput(true)
        beginSessionIfReady()
        return view
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        invalidateSession()
        inputViewActive = false
        editorInfo = attribute
        super.onStartInput(attribute, restarting)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        invalidateSession()
        editorInfo = info
        inputViewActive = true
        super.onStartInputView(info, restarting)
        beginSessionIfReady()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        windowShown = true
        beginSessionIfReady()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        inputViewActive = false
        invalidateSession()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        inputViewActive = false
        editorInfo = null
        invalidateSession()
        super.onFinishInput()
    }

    override fun onWindowHidden() {
        windowShown = false
        invalidateSession()
        super.onWindowHidden()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    private fun beginSessionIfReady() {
        if (destroyed || !windowShown || !inputViewActive || !keyboardReady || activeSession != null) return
        val info = editorInfo ?: return
        val connection = currentInputConnection ?: return
        val session = EditorSession(
            generation, connection, info.inputType, info.imeOptions,
            info.actionId, info.actionLabel != null,
        )
        activeSession = session
        val allowed = EditorPolicy.allowsDictation(session.inputType, session.imeOptions)
        whisperKeyboard.setSensitiveInput(!allowed)
        whisperKeyboard.reset()
        whisperKeyboard.setEndpointStatus(EndpointStatus.Checking)
        if (!allowed) return
        checkEndpointsOnce(session)
    }

    private fun onRefreshEndpoints() {
        val session = activeSession ?: return
        if (!isCurrentDictationTarget(session)) return
        session.userInteracted = true
        whisperKeyboard.setEndpointStatus(EndpointStatus.Checking)
        checkEndpointsOnce(session, checkBoth = true)
    }

    private fun checkEndpointsOnce(session: EditorSession, checkBoth: Boolean = false) {
        if (session.dictationActive || !isCurrentDictationTarget(session)) return
        settingsJob?.cancel()
        session.networkChangedDuringDictation = false
        settingsJob = serviceScope.launch {
            val (settings, result) = probeEndpoints(checkBoth)
            if (!isCurrentDictationTarget(session) || session.dictationActive) return@launch
            applyEndpointSelection(session, settings, result)
            // A late check must never restart a microphone after a manual gesture.
            if (result?.selected != null && settings?.autoRecord == true && !session.userInteracted &&
                session.audio == null && !session.transcribing && recorderManager?.isRecording == false) {
                whisperKeyboard.tryStartRecording()
            }
        }
    }

    private suspend fun probeEndpoints(checkBoth: Boolean): Pair<AppSettings?, EndpointSelection?> {
        val settings = try {
            repository.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        val result = settings?.let { availability.inspect(it, checkBoth) }
        return settings to result
    }

    private fun applyEndpointSelection(
        session: EditorSession,
        settings: AppSettings?,
        result: EndpointSelection?,
    ) {
        val selected = result?.selected
        whisperKeyboard.setShowShiftEnter(settings?.showShiftEnter == true)
        session.settings = settings
        session.selectedSettings = selected
        session.usingFallback = result?.usingFallback == true
        whisperKeyboard.setEndpointStatus(when {
            selected == null -> EndpointStatus.Unavailable
            result.usingFallback && result.selectedProbe != ProbeResult.Ready -> EndpointStatus.UnverifiedFallback
            !result.usingFallback && result.selectedProbe != ProbeResult.Ready -> EndpointStatus.Unverified
            result.usingFallback -> EndpointStatus.ReadyFallback
            else -> EndpointStatus.Ready
        }, if (selected == null) {
            result?.unavailableDetail(this) ?: getString(R.string.settings_load_failed)
        } else null)
    }

    private fun alternativeEndpointFor(session: EditorSession): AppSettings? {
        val full = session.settings ?: return null
        return if (session.usingFallback) full else full.fallbackSettingsOrNull()
    }

    private fun isCurrentTarget(session: EditorSession): Boolean =
        !destroyed && windowShown && inputViewActive && keyboardReady &&
            activeSession === session && generation == session.generation &&
            currentInputConnection === session.connection

    private fun isCurrentDictationTarget(session: EditorSession): Boolean {
        if (!isCurrentTarget(session) || !EditorPolicy.allowsDictation(session.inputType, session.imeOptions)) return false
        // Recheck the live flags as well as the snapshot: restartInput may mark an editor private.
        val info = currentInputEditorInfo ?: return false
        return EditorPolicy.allowsDictation(info.inputType, info.imeOptions)
    }

    private fun invalidateSession() {
        generation++
        requestGeneration++
        val previous = activeSession
        activeSession = null
        settingsJob?.cancel()
        settingsJob = null
        transcriptionJob?.cancel()
        transcriptionJob = null
        networkRefreshJob?.cancel()
        networkRefreshJob = null
        whisperTranscriber.stop()
        recorderManager?.cancel()
        previous?.recordingFile?.delete()
        previous?.recordingFile = null
        previous?.audio = null
        previous?.suffix = ""
        previous?.transcribing = false
        if (keyboardReady) {
            whisperKeyboard.setSensitiveInput(true)
            whisperKeyboard.reset()
        }
    }

    private fun onStartRecording() {
        val session = activeSession
        if (session == null || !isCurrentDictationTarget(session)) {
            showError("Dictation is unavailable in this field.")
            return
        }
        session.userInteracted = true
        val recorder = recorderManager ?: return
        if (!recorder.allPermissionsGranted(this)) {
            launchMainActivity()
            return
        }
        requestGeneration++
        transcriptionJob?.cancel()
        transcriptionJob = null
        whisperTranscriber.stop()
        session.transcribing = false
        recorder.cancel()
        session.dictationActive = true
        settingsJob?.cancel()
        settingsJob = null
        session.audio = null
        session.suffix = ""
        session.recordingFile?.delete()
        session.recordingFile = recorder.start()
        if (session.recordingFile == null) {
            session.dictationActive = false
            showError("Unable to start the microphone. Please try again.")
            if (session.networkChangedDuringDictation || session.selectedSettings == null) {
                checkEndpointsOnce(session)
            }
        }
    }

    private fun onCancelRecording() {
        activeSession?.userInteracted = true
        discardAudio()
        resetKeyboard()
        activeSession?.let {
            if (it.networkChangedDuringDictation || it.selectedSettings == null) checkEndpointsOnce(it)
        }
    }

    private fun onStartTranscription(attachToEnd: String) {
        val session = activeSession
        if (session == null || !isCurrentDictationTarget(session)) {
            discardAudio()
            showError("Dictation is unavailable in this field.")
            return
        }
        session.userInteracted = true
        if (session.transcribing) return
        val recorder = recorderManager ?: return
        val isManualRetry = !recorder.isRecording && session.audio != null
        session.dictationActive = true
        settingsJob?.cancel()
        settingsJob = null
        transcriptionJob?.cancel()
        val stoppingRecording = recorder.isRecording
        if (stoppingRecording) {
            session.recordingFile = recorder.stop()
        }
        // Preserve the requested space or newline across retries; Enter never submits the editor.
        session.suffix = TranscriptionSuffix.resolveForTranscription(
            currentSuffix = session.suffix,
            isStoppingRecording = stoppingRecording,
            attachToEnd = attachToEnd,
        )
        val request = ++requestGeneration
        session.transcribing = true
        transcriptionJob = serviceScope.launch {
            val file = session.recordingFile
            if (session.audio == null) {
                val bytes = try {
                    withContext(Dispatchers.IO) {
                        try {
                            if (file == null || !file.isFile || file.length() !in 1..TranscriptionProtocol.MAX_AUDIO_BYTES) null
                            else file.readBytes()
                        } finally {
                            file?.delete()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { null }
                if (!isCurrentDictationTarget(session) || requestGeneration != request || !session.transcribing) return@launch
                session.recordingFile = null
                session.audio = bytes
            }
            val audio = session.audio
            if (audio == null || audio.isEmpty()) {
                session.transcribing = false
                session.dictationActive = false
                session.suffix = ""
                showError("No usable audio was recorded. Please record again.")
                if (session.networkChangedDuringDictation || session.selectedSettings == null) {
                    checkEndpointsOnce(session)
                }
                return@launch
            }
            if (isManualRetry || session.selectedSettings == null) {
                whisperKeyboard.setTranscribingHint(getString(R.string.testing_connection))
                val (settings, result) = probeEndpoints(checkBoth = false)
                if (!ownsRequest(session, request, audio)) return@launch
                applyEndpointSelection(session, settings, result)
                session.networkChangedDuringDictation = false
                whisperKeyboard.setTranscribingHint(null)
            }
            val selected = session.selectedSettings
            if (selected == null) {
                session.transcribing = false
                showError("No transcription endpoint is available.")
                return@launch
            }
            val alternative = alternativeEndpointFor(session)
            val tryingFallbackAsAlternative = !session.usingFallback
            try {
                whisperTranscriber.startAsync(
                    selected, audio, AUDIO_MEDIA_TYPE_M4A, session.suffix,
                    { text, usedAlternative ->
                        serviceScope.launch result@{
                            if (!ownsRequest(session, request, audio)) return@result
                            // The transcriber emits callback(null, false) before its error callback; let
                            // that error path finish the request instead of treating it as empty speech.
                            if (text == null) return@result
                            val committed = EditorOperations.commitTranscription(session.connection, text)
                            if (committed) {
                                session.transcribing = false
                                session.audio = null
                                session.suffix = ""
                                session.dictationActive = false
                                if (usedAlternative && alternative != null) {
                                    session.selectedSettings = alternative
                                    session.usingFallback = tryingFallbackAsAlternative
                                    whisperKeyboard.setEndpointStatus(
                                        if (tryingFallbackAsAlternative) EndpointStatus.ReadyFallback
                                        else EndpointStatus.Ready
                                    )
                                }
                                resetKeyboard()
                                if (session.networkChangedDuringDictation) {
                                    checkEndpointsOnce(session)
                                }
                                if (session.settings?.autoSwitch == true && isCurrentDictationTarget(session)) {
                                    onSwitchIme()
                                }
                            } else {
                                session.transcribing = false
                                showError("No text was inserted. Please retry or record again.")
                            }
                        }
                    },
                    { message ->
                        serviceScope.launch result@{
                            if (!ownsRequest(session, request, audio)) return@result
                            session.transcribing = false
                            // WhisperTranscriber only emits fixed, sanitized client-side messages.
                            showError(message)
                        }
                    },
                    alternative = alternative,
                    onAttempt = { state ->
                        if (ownsRequest(session, request, audio)) {
                            whisperKeyboard.setTranscribingHint(when (state) {
                                is TranscriptionAttemptState.Retrying -> getString(
                                    R.string.keyboard_retrying_hint, state.attempt, state.maxAttempts
                                )
                                TranscriptionAttemptState.TryingAlternative -> getString(
                                    if (tryingFallbackAsAlternative) R.string.keyboard_trying_fallback_hint
                                    else R.string.keyboard_trying_primary_hint
                                )
                            })
                        }
                    },
                )
            } catch (_: Exception) {
                if (ownsRequest(session, request, audio)) {
                    session.transcribing = false
                    showError("Transcription failed. Check settings or retry.")
                }
            }
        }
    }

    private fun ownsRequest(session: EditorSession, request: Long, audio: ByteArray): Boolean =
        isCurrentDictationTarget(session) && requestGeneration == request &&
            session.transcribing && session.audio === audio

    private fun onCancelTranscription() {
        activeSession?.userInteracted = true
        discardAudio()
        resetKeyboard()
        activeSession?.let {
            if (it.networkChangedDuringDictation || it.selectedSettings == null) checkEndpointsOnce(it)
        }
    }

    private fun discardAudio() {
        requestGeneration++
        transcriptionJob?.cancel()
        transcriptionJob = null
        whisperTranscriber.stop()
        recorderManager?.cancel()
        activeSession?.apply {
            recordingFile?.delete()
            recordingFile = null
            audio = null
            suffix = ""
            transcribing = false
            dictationActive = false
        }
    }

    private fun shouldShowRetry(): Boolean {
        val session = activeSession ?: return false
        val audio = session.audio ?: return false
        return isCurrentDictationTarget(session) && !session.transcribing &&
            recorderManager?.isRecording == false && audio.isNotEmpty()
    }

    private fun onDeleteText() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session)) return
        session.userInteracted = true
        EditorOperations.deleteBackward(session.connection)
    }

    private fun onEnter() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.transcribing || recorderManager?.isRecording == true) return
        session.userInteracted = true
        val action = EditorPolicy.enterAction(session.imeOptions, session.actionId, session.hasActionLabel)
        if (action != null && session.connection.performEditorAction(action)) return
        session.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        session.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    private fun onShiftEnter() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.transcribing || recorderManager?.isRecording == true) return
        session.userInteracted = true
        EditorOperations.shiftEnter(session.connection)
    }

    private fun onSpaceBar() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.transcribing) return
        session.userInteracted = true
        session.connection.commitText(" ", 1)
    }

    private fun onSwitchIme() {
        invalidateSession()
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val switched = if (Build.VERSION.SDK_INT >= IME_SWITCH_OPTION_AVAILABILITY_API_LEVEL) {
            switchToPreviousInputMethod()
        } else {
            val token: IBinder? = window?.window?.attributes?.token
            manager.switchToLastInputMethod(token)
        }
        if (!switched) {
            // No previous keyboard must not leave this visible keyboard permanently disabled.
            beginSessionIfReady()
            manager.showInputMethodPicker()
        }
    }

    private fun onOpenSettings() {
        launchMainActivity()
    }

    private fun launchMainActivity() {
        // Do not depend on a later onWindowHidden callback to release the microphone/audio.
        invalidateSession()
        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun resetKeyboard() {
        if (keyboardReady) whisperKeyboard.reset()
    }

    private fun showError(message: String) {
        if (!keyboardReady || destroyed) return
        whisperKeyboard.reset()
        whisperKeyboard.showError(message)
    }

    override fun onDestroy() {
        destroyed = true
        windowShown = false
        inputViewActive = false
        invalidateSession()
        recorderManager?.close()
        recorderManager = null
        whisperTranscriber.close()
        if (networkCallbackRegistered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            networkCallbackRegistered = false
        }
        networkRefreshHandler.removeCallbacksAndMessages(null)
        serviceScope.cancel()
        keyboardReady = false
        super.onDestroy()
    }
}

private fun NetworkCapabilities.toSnapshot(): NetworkCapabilitiesSnapshot {
    var transports = 0
    if (hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports = transports or 1
    if (hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports = transports or 2
    if (hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports = transports or 4
    if (hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports = transports or 8
    if (hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transports = transports or 16
    return NetworkCapabilitiesSnapshot(
        transports = transports,
        hasInternet = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        isValidated = hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        isNotVpn = hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
    )
}

private fun LinkProperties.toSnapshot(): NetworkLinkSnapshot = NetworkLinkSnapshot(
    interfaceName = interfaceName,
    addresses = linkAddresses.mapTo(mutableSetOf()) { it.toString() },
    dnsServers = dnsServers.mapNotNullTo(mutableSetOf()) { it.hostAddress },
    domains = domains,
)
