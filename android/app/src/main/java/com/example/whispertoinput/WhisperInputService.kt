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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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

    private sealed class ActiveUploadHint {
        object Uploading : ActiveUploadHint()
        object CheckingEndpoint : ActiveUploadHint()
        data class Retrying(val attempt: Int, val maxAttempts: Int) : ActiveUploadHint()
        data class TryingAlternative(val tryingFallback: Boolean) : ActiveUploadHint()
    }

    // The connection is captured once. A callback must never look up a replacement editor to type.
    private class EditorSession(
        val generation: Long,
        val connection: InputConnection,
        val inputType: Int,
        val imeOptions: Int,
        val actionId: Int,
        val hasActionLabel: Boolean,
        initialUserInteracted: Boolean = false,
    ) {
        val state = DictationSessionState(initialUserInteracted)
        val chunks = DictationChunkQueue()
        var spacing: Deferred<TranscriptionSpacing>? = null
        var recordingFile: File? = null
        var continuationStopError: String? = null
        var activeUploadHint: ActiveUploadHint? = null
    }

    private fun dispatchNetworkEvent(update: () -> Boolean) {
        networkRefreshHandler.post {
            if (destroyed || !update()) return@post
            val current = activeSession
            if (current != null) {
                current.state.markEndpointChange()
                if (current.state.dictationActive) return@post
            }
            // Connectivity delivers availability, capabilities and routes in a burst.
            networkRefreshJob?.cancel()
            networkRefreshJob = serviceScope.launch refresh@{
                delay(150)
                val session = activeSession ?: return@refresh
                if (!isCurrentDictationTarget(session)) return@refresh
                if (session.state.dictationActive) {
                    session.state.markEndpointChange()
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
                val session = activeSession ?: return@collect
                if (isCurrentDictationTarget(session)) {
                    session.state.markEndpointChange()
                    if (!session.state.dictationActive) {
                        checkEndpointsOnce(session)
                    }
                } else if (isCurrentTarget(session)) {
                    syncKeyboardKeyPreferences(session)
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
                onRecordingLimitReached()
            }
            setOnRecordingError {
                onRecordingError()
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
            ::onStartTranscription,
            { onCancelTranscription() },
            { onDeleteText() },
            { onEnter() },
            { onCommitText(" ") },
            { onSwitchIme() },
            { onOpenSettings() },
            { shouldShowRetry() },
            { onShiftEnter() },
            { onRefreshEndpoints() },
            onPeriod = { onCommitText(".") },
            onQuestionMark = { onCommitText("?") },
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

    private fun beginSessionIfReady(allowAutoRecord: Boolean = true) {
        if (destroyed || !windowShown || !inputViewActive || !keyboardReady || activeSession != null) return
        val info = editorInfo ?: return
        val connection = currentInputConnection ?: return
        val session = EditorSession(
            generation, connection, info.inputType, info.imeOptions,
            info.actionId, info.actionLabel != null,
            initialUserInteracted = !allowAutoRecord,
        )
        activeSession = session
        val blockReason = EditorPolicy.blockReason(session.inputType, session.imeOptions)
        val allowed = blockReason == null
        whisperKeyboard.setSensitiveInput(!allowed, blockReason.hintRes())
        whisperKeyboard.reset()
        whisperKeyboard.setEndpointStatus(EndpointStatus.Checking)
        if (!allowed) {
            syncKeyboardKeyPreferences(session)
            return
        }
        if (!isCurrentDictationTarget(session)) return
        // Editor reads can block. Probe alongside endpoint discovery, once per session.
        session.spacing = serviceScope.async(Dispatchers.IO) {
            TranscriptionSpacing { EditorOperations.cursorEdges(connection) }
        }
        checkEndpointsOnce(session)
    }

    private fun syncKeyboardKeyPreferences(session: EditorSession) {
        settingsJob?.cancel()
        settingsJob = serviceScope.launch {
            val settings = try {
                repository.load()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (isCurrentTarget(session)) {
                whisperKeyboard.setShowShiftEnter(settings?.showShiftEnter == true)
                whisperKeyboard.setShowPunctuationKeys(settings?.showPunctuationKeys ?: true)
            }
        }
    }

    private fun onRefreshEndpoints() {
        val session = activeSession ?: return
        if (!isCurrentDictationTarget(session)) return
        session.state.userInteracted = true
        whisperKeyboard.setEndpointStatus(EndpointStatus.Checking)
        checkEndpointsOnce(session, checkBoth = true)
    }

    private fun checkEndpointsOnce(session: EditorSession, checkBoth: Boolean = false) {
        if (session.state.dictationActive || !isCurrentDictationTarget(session)) return
        settingsJob?.cancel()
        val probeRevision = session.state.captureProbeRevision()
        settingsJob = serviceScope.launch {
            val outcome = probeEndpoints(checkBoth)
            if (!isCurrentDictationTarget(session) || session.state.dictationActive) return@launch
            applyEndpointSelection(session, outcome, probeRevision)
            // A late check must never restart a microphone after a manual gesture, and missing
            // microphone permission must not yank the user into Settings on keyboard open.
            val recorder = recorderManager ?: return@launch
            when (
                session.state.autoRecordDecision(
                    hasAudio = session.chunks.hasRetainedAudio,
                    isRecording = recorder.isRecording,
                    hasMicrophonePermission = recorder.allPermissionsGranted(this@WhisperInputService),
                )
            ) {
                AutoRecordDecision.StartRecording -> whisperKeyboard.tryStartRecording()
                AutoRecordDecision.ShowMicrophonePermissionRequired -> showError(
                    getString(R.string.keyboard_mic_permission_hint),
                    R.string.microphone_needed,
                )
                AutoRecordDecision.None -> Unit
            }
        }
    }

    private data class EndpointProbeOutcome(
        val settings: AppSettings?,
        val result: EndpointSelection?,
        val loadError: String? = null,
    )

    private suspend fun probeEndpoints(checkBoth: Boolean): EndpointProbeOutcome {
        val settings = try {
            repository.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return EndpointProbeOutcome(
                settings = null,
                result = null,
                loadError = SettingsRepository.userFacingLoadError(e, getString(R.string.settings_load_failed)),
            )
        }
        val result = availability.inspect(settings, checkBoth)
        return EndpointProbeOutcome(settings = settings, result = result)
    }

    private fun applyEndpointSelection(
        session: EditorSession,
        outcome: EndpointProbeOutcome,
        probeRevision: Long,
    ) {
        val result = outcome.result
        val selected = result?.selected
        whisperKeyboard.setShowShiftEnter(outcome.settings?.showShiftEnter == true)
        whisperKeyboard.setShowPunctuationKeys(outcome.settings?.showPunctuationKeys ?: true)
        session.state.applyEndpointSelection(outcome.settings, result, probeRevision)
        whisperKeyboard.setEndpointStatus(when {
            result == null || selected == null -> EndpointStatus.Unavailable
            result.usingFallback && result.selectedProbe != ProbeResult.Ready -> EndpointStatus.UnverifiedFallback
            !result.usingFallback && result.selectedProbe != ProbeResult.Ready -> EndpointStatus.Unverified
            result.usingFallback -> EndpointStatus.ReadyFallback
            else -> EndpointStatus.Ready
        }, if (selected == null) {
            result?.unavailableDetail(this) ?: outcome.loadError ?: getString(R.string.settings_load_failed)
        } else null)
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
        previous?.spacing?.cancel()
        previous?.recordingFile?.delete()
        previous?.recordingFile = null
        previous?.chunks?.clear()
        previous?.continuationStopError = null
        previous?.activeUploadHint = null
        previous?.state?.apply {
            transcribing = false
            dictationActive = false
            committedChunksInDictation = 0
        }
        if (keyboardReady) {
            whisperKeyboard.setSensitiveInput(true)
            whisperKeyboard.reset()
        }
    }

    private fun onStartRecording() {
        val session = activeSession
        if (session == null || !isCurrentDictationTarget(session)) {
            showError("Dictation is unavailable in this field.", R.string.keyboard_sensitive)
            return
        }
        session.state.userInteracted = true
        val recorder = recorderManager ?: return
        if (!recorder.allPermissionsGranted(this)) {
            val launched = launchMainActivity()
            showError(
                getString(if (launched) R.string.keyboard_mic_permission_hint else R.string.settings_open_failed_hint),
                R.string.microphone_needed,
            )
            return
        }
        requestGeneration++
        transcriptionJob?.cancel()
        transcriptionJob = null
        whisperTranscriber.stop()
        recorder.cancel()
        session.state.beginNewDictation()
        settingsJob?.cancel()
        settingsJob = null
        if (networkRefreshJob?.isActive == true) {
            session.state.markEndpointChange()
        }
        networkRefreshJob?.cancel()
        networkRefreshJob = null
        session.chunks.clear()
        session.continuationStopError = null
        session.activeUploadHint = null
        session.recordingFile?.delete()
        session.recordingFile = recorder.start()
        if (session.recordingFile == null) {
            session.state.dictationActive = false
            showError("Unable to start the microphone. Please try again.", R.string.keyboard_recording_error)
            if (session.state.needsEndpointProbe) {
                checkEndpointsOnce(session)
            }
        }
    }

    private fun onRecordingLimitReached() {
        val session = activeSession
        val recorder = recorderManager
        if (session == null || recorder == null || !isCurrentDictationTarget(session) || !recorder.isRecording) {
            recorder?.cancel()
            return
        }
        val completedFile = recorder.stop()
        session.recordingFile = null
        val rollover = ContinuousDictationPolicy.handleLimitReached(
            completedFile = completedFile,
            queue = session.chunks,
            isTranscribing = session.state.transcribing,
            startNextRecording = { recorder.start() },
        )
        session.recordingFile = rollover.nextRecordingFile
        when (rollover.outcome) {
            LimitRolloverOutcome.Continued -> {
                val hint = session.activeUploadHint ?: ActiveUploadHint.Uploading
                updateUploadHint(session, hint)
                ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            }
            LimitRolloverOutcome.PausedQueueFull -> {
                session.continuationStopError = getString(R.string.keyboard_queue_full_hint)
                whisperKeyboard.showTranscribing()
                session.activeUploadHint?.let { updateUploadHint(session, it) }
                ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            }
            LimitRolloverOutcome.StoppedRestartFailed -> {
                session.continuationStopError = getString(R.string.keyboard_continuation_failed_hint)
                whisperKeyboard.showTranscribing()
                session.activeUploadHint?.let { updateUploadHint(session, it) }
                ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            }
            LimitRolloverOutcome.DrainRemainingAfterUnusableChunk -> {
                session.continuationStopError = getString(R.string.keyboard_continuation_failed_hint)
                whisperKeyboard.showTranscribing()
                session.activeUploadHint?.let { updateUploadHint(session, it) }
                ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            }
            LimitRolloverOutcome.UnusableChunkError -> {
                session.continuationStopError = null
                session.activeUploadHint = null
                session.state.onDictationFinished(canSwitchIme = false, suppressAutoSwitch = true)
                showError("No usable audio was recorded. Please record again.", R.string.keyboard_recording_error)
                if (session.state.needsEndpointProbe) {
                    checkEndpointsOnce(session)
                }
            }
        }
    }

    private fun onRecordingError() {
        val session = activeSession
        session?.recordingFile?.delete()
        session?.recordingFile = null
        if (session == null || !isCurrentTarget(session)) {
            session?.chunks?.clear()
            session?.continuationStopError = null
            session?.activeUploadHint = null
            session?.state?.apply {
                transcribing = false
                dictationActive = false
                committedChunksInDictation = 0
            }
            return
        }
        if (session.chunks.isNotEmpty() || session.state.transcribing) {
            session.continuationStopError = getString(R.string.keyboard_recording_error_after_upload_hint)
            whisperKeyboard.showTranscribing()
            session.activeUploadHint?.let { updateUploadHint(session, it) }
            ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            return
        }
        session.continuationStopError = null
        session.activeUploadHint = null
        session.state.onDictationFinished(canSwitchIme = false, suppressAutoSwitch = true)
        showError("Recording failed. Please try again.", R.string.keyboard_recording_error)
        if (session.state.needsEndpointProbe) {
            checkEndpointsOnce(session)
        }
    }

    private fun onCancelRecording() {
        activeSession?.state?.userInteracted = true
        discardAudio()
        resetKeyboard()
        activeSession?.let {
            if (it.state.needsEndpointProbe) checkEndpointsOnce(it)
        }
    }

    private fun onStartTranscription() {
        val session = activeSession
        if (session == null || !isCurrentDictationTarget(session)) {
            discardAudio()
            showError("Dictation is unavailable in this field.", R.string.keyboard_sensitive)
            return
        }
        session.state.userInteracted = true
        val recorder = recorderManager ?: return
        val stoppingRecording = recorder.isRecording
        if (!stoppingRecording && session.state.transcribing) return
        val isManualRetry = !stoppingRecording && session.chunks.hasRetainedAudio
        session.state.dictationActive = true
        settingsJob?.cancel()
        settingsJob = null
        if (networkRefreshJob?.isActive == true) {
            session.state.markEndpointChange()
        }
        networkRefreshJob?.cancel()
        networkRefreshJob = null

        if (stoppingRecording) {
            val finalFile = recorder.stop()
            session.recordingFile = null
            if (finalFile != null) {
                session.chunks.enqueue(
                    DictationChunk(
                        file = finalFile,
                        isContinuationChunk = false,
                    ),
                )
                session.activeUploadHint?.let { updateUploadHint(session, it) }
                ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
            } else {
                when (
                    ContinuousDictationPolicy.resolveStopWithUnusableFile(
                        hasQueuedOrInFlightChunks = session.chunks.isNotEmpty() || session.state.transcribing,
                        committedChunksInDictation = session.state.committedChunksInDictation,
                    )
                ) {
                    UnusableFinalStopOutcome.DrainQueue -> {
                        session.activeUploadHint?.let { updateUploadHint(session, it) }
                        ensureTranscriptionLoopRunning(session, forceInitialProbe = false)
                    }
                    UnusableFinalStopOutcome.FinishCleanly -> {
                        finishCompletedDictation(session)
                    }
                    UnusableFinalStopOutcome.ShowRecordingError -> {
                        session.continuationStopError = null
                        session.activeUploadHint = null
                        session.state.onDictationFinished(canSwitchIme = false, suppressAutoSwitch = true)
                        showError("No usable audio was recorded. Please record again.", R.string.keyboard_recording_error)
                        if (session.state.needsEndpointProbe) {
                            checkEndpointsOnce(session)
                        }
                    }
                }
            }
            return
        }

        if (session.chunks.isEmpty()) {
            session.continuationStopError = null
            session.activeUploadHint = null
            session.state.onDictationFinished(canSwitchIme = false, suppressAutoSwitch = true)
            showError("No usable audio was recorded. Please record again.", R.string.keyboard_recording_error)
            if (session.state.needsEndpointProbe) {
                checkEndpointsOnce(session)
            }
            return
        }
        ensureTranscriptionLoopRunning(session, forceInitialProbe = isManualRetry)
    }

    private fun ensureTranscriptionLoopRunning(session: EditorSession, forceInitialProbe: Boolean) {
        if (transcriptionJob?.isActive == true) return
        val runId = ++requestGeneration
        session.state.transcribing = true
        transcriptionJob = serviceScope.launch {
            try {
                drainChunkQueue(session, runId, initialManualRetry = forceInitialProbe)
            } finally {
                if (requestGeneration == runId) {
                    transcriptionJob = null
                }
            }
        }
    }

    private suspend fun drainChunkQueue(
        session: EditorSession,
        runId: Long,
        initialManualRetry: Boolean,
    ) {
        var manualRetry = initialManualRetry
        while (session.chunks.peek() != null) {
            if (!ownsRun(session, runId)) return
            val chunk = session.chunks.peek() ?: break
            if (chunk.audio == null) {
                val file = chunk.file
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
                } catch (_: Exception) {
                    null
                }
                if (!ownsChunk(session, runId, chunk)) return
                chunk.deleteFile()
                if (bytes != null && bytes.isNotEmpty()) {
                    chunk.setLoadedAudio(bytes)
                }
            }
            val audio = chunk.audio
            if (audio == null || audio.isEmpty()) {
                session.chunks.poll()?.clear()
                if (session.chunks.isNotEmpty()) continue
                if (recorderManager?.isRecording == true || session.state.committedChunksInDictation > 0) break
                session.continuationStopError = null
                session.activeUploadHint = null
                session.state.onDictationFinished(canSwitchIme = false, suppressAutoSwitch = true)
                showError("No usable audio was recorded. Please record again.", R.string.keyboard_recording_error)
                if (session.state.needsEndpointProbe) {
                    checkEndpointsOnce(session)
                }
                return
            }

            var loadError: String? = null
            if (session.state.shouldProbeBeforeTranscription(manualRetry)) {
                updateUploadHint(session, ActiveUploadHint.CheckingEndpoint)
                val probeRevision = session.state.captureProbeRevision()
                val outcome = probeEndpoints(checkBoth = false)
                if (!ownsChunk(session, runId, chunk)) return
                applyEndpointSelection(session, outcome, probeRevision)
                loadError = outcome.loadError
            }
            manualRetry = false

            val selected = session.state.selectedSettings
            if (selected == null) {
                handleChunkFailure(session, loadError ?: "No transcription endpoint is available.")
                return
            }
            val alternative = session.state.alternativeEndpoint()
            val tryingFallbackAsAlternative = !session.state.usingFallback
            updateUploadHint(session, ActiveUploadHint.Uploading)
            val outcome = try {
                whisperTranscriber.transcribe(
                    settings = selected,
                    audio = audio,
                    mediaType = AUDIO_MEDIA_TYPE_M4A,
                    alternative = alternative,
                    onAttempt = { attemptState ->
                        if (ownsChunk(session, runId, chunk)) {
                            updateUploadHint(
                                session,
                                when (attemptState) {
                                    is TranscriptionAttemptState.Retrying -> ActiveUploadHint.Retrying(
                                        attempt = attemptState.attempt,
                                        maxAttempts = attemptState.maxAttempts,
                                    )
                                    TranscriptionAttemptState.TryingAlternative -> ActiveUploadHint.TryingAlternative(
                                        tryingFallback = tryingFallbackAsAlternative,
                                    )
                                },
                            )
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: TranscriptionException) {
                if (!ownsChunk(session, runId, chunk)) return
                // TranscriptionClient/WhisperTranscriber only emit fixed, sanitized client-side messages.
                handleChunkFailure(session, e.message ?: "Transcription failed. Check your settings and try again.")
                return
            } catch (_: Exception) {
                if (!ownsChunk(session, runId, chunk)) return
                handleChunkFailure(session, "Transcription failed. Check settings or retry.")
                return
            }

            if (!ownsChunk(session, runId, chunk)) return
            val spacing = session.spacing?.await() ?: return
            if (!ownsChunk(session, runId, chunk)) return
            val insertion = withContext(Dispatchers.IO) {
                val text = if (selected.removeUms) removeFillers(outcome.text) else outcome.text
                spacing.format(text)
            }
            if (!ownsChunk(session, runId, chunk)) return
            // A filler-only chunk is complete. Committing empty text could delete a selection.
            if (insertion.isNotBlank() && !EditorOperations.commitTranscription(session.connection, insertion)) {
                handleChunkFailure(session, "No text was inserted. Please retry or record again.")
                return
            }

            session.chunks.poll()?.clear()
            session.state.onChunkCommitted(
                usedAlternative = outcome.usedAlternative,
                alternative = alternative,
                tryingFallbackAsAlternative = tryingFallbackAsAlternative,
            )
            if (outcome.usedAlternative && alternative != null) {
                whisperKeyboard.setEndpointStatus(
                    if (tryingFallbackAsAlternative) EndpointStatus.ReadyFallback
                    else EndpointStatus.Ready,
                )
            }
        }

        if (!ownsRun(session, runId)) return
        session.state.transcribing = false
        session.activeUploadHint = null
        if (recorderManager?.isRecording == true) {
            whisperKeyboard.setRecordingHint(null)
            return
        }
        finishCompletedDictation(session)
    }

    private fun finishCompletedDictation(session: EditorSession) {
        val stopError = session.continuationStopError
        session.continuationStopError = null
        session.activeUploadHint = null
        val postCommitAction = session.state.onDictationFinished(
            canSwitchIme = isCurrentDictationTarget(session),
            suppressAutoSwitch = stopError != null,
        )
        if (stopError != null) {
            showError(stopError, R.string.keyboard_recording_error)
            if (postCommitAction == PostCommitAction.RecheckEndpoints) {
                checkEndpointsOnce(session)
            }
            return
        }
        resetKeyboard()
        when (postCommitAction) {
            PostCommitAction.SwitchIme -> onSwitchIme()
            PostCommitAction.RecheckEndpoints -> checkEndpointsOnce(session)
            PostCommitAction.None -> Unit
        }
    }

    private fun handleChunkFailure(session: EditorSession, message: String) {
        session.state.transcribing = false
        session.activeUploadHint = null
        val recorder = recorderManager
        ContinuousDictationPolicy.preserveActiveRecordingOnFailure(
            isRecording = recorder?.isRecording == true,
            stopActiveRecording = {
                val file = recorder?.stop()
                session.recordingFile = null
                file
            },
            queue = session.chunks,
        )
        session.continuationStopError = null
        showError(message)
    }

    private fun updateUploadHint(session: EditorSession, hint: ActiveUploadHint) {
        session.activeUploadHint = hint
        if (recorderManager?.isRecording == true) {
            whisperKeyboard.setRecordingHint(
                when (hint) {
                    ActiveUploadHint.Uploading -> getString(R.string.keyboard_recording_uploading_hint)
                    ActiveUploadHint.CheckingEndpoint -> getString(R.string.keyboard_recording_checking_hint)
                    is ActiveUploadHint.Retrying -> getString(
                        R.string.keyboard_recording_retrying_hint,
                        hint.attempt,
                        hint.maxAttempts,
                    )
                    is ActiveUploadHint.TryingAlternative -> getString(
                        if (hint.tryingFallback) R.string.keyboard_recording_trying_fallback_hint
                        else R.string.keyboard_recording_trying_primary_hint,
                    )
                },
            )
        } else {
            whisperKeyboard.setTranscribingHint(
                when (hint) {
                    ActiveUploadHint.Uploading -> null
                    ActiveUploadHint.CheckingEndpoint -> getString(R.string.testing_connection)
                    is ActiveUploadHint.Retrying -> getString(
                        R.string.keyboard_retrying_hint,
                        hint.attempt,
                        hint.maxAttempts,
                    )
                    is ActiveUploadHint.TryingAlternative -> getString(
                        if (hint.tryingFallback) R.string.keyboard_trying_fallback_hint
                        else R.string.keyboard_trying_primary_hint,
                    )
                },
            )
        }
    }

    private fun ownsRun(session: EditorSession, runId: Long): Boolean =
        isCurrentDictationTarget(session) && requestGeneration == runId && session.state.transcribing

    private fun ownsChunk(session: EditorSession, runId: Long, chunk: DictationChunk): Boolean =
        ownsRun(session, runId) && session.chunks.peek() === chunk

    private fun onCancelTranscription() {
        activeSession?.state?.userInteracted = true
        discardAudio()
        resetKeyboard()
        activeSession?.let {
            if (it.state.needsEndpointProbe) checkEndpointsOnce(it)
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
            chunks.clear()
            continuationStopError = null
            activeUploadHint = null
            state.transcribing = false
            state.dictationActive = false
            state.committedChunksInDictation = 0
        }
    }

    private fun shouldShowRetry(): Boolean {
        val session = activeSession ?: return false
        return isCurrentDictationTarget(session) && !session.state.transcribing &&
            recorderManager?.isRecording == false && session.chunks.hasRetainedAudio
    }

    private fun onDeleteText() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session)) return
        session.state.userInteracted = true
        EditorOperations.deleteBackward(session.connection)
    }

    private fun onEnter() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.state.transcribing || recorderManager?.isRecording == true) return
        session.state.userInteracted = true
        val action = EditorPolicy.enterAction(session.imeOptions, session.actionId, session.hasActionLabel)
        if (action != null && session.connection.performEditorAction(action)) return
        session.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        session.connection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    private fun onShiftEnter() {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.state.transcribing || recorderManager?.isRecording == true) return
        session.state.userInteracted = true
        EditorOperations.shiftEnter(session.connection)
    }

    private fun onCommitText(text: String) {
        val session = activeSession ?: return
        if (!isCurrentTarget(session) || session.state.transcribing || recorderManager?.isRecording == true) return
        session.state.userInteracted = true
        session.connection.commitText(text, 1)
    }

    private fun onSwitchIme() {
        val manager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        ImeSessionActions.switchIme(
            onPrepareSwitch = {
                activeSession?.state?.userInteracted = true
                discardAudio()
                resetKeyboard()
            },
            switchToPreviousIme = {
                if (Build.VERSION.SDK_INT >= IME_SWITCH_OPTION_AVAILABILITY_API_LEVEL) {
                    switchToPreviousInputMethod()
                } else {
                    val token: IBinder? = window?.window?.attributes?.token
                    @Suppress("DEPRECATION")
                    manager.switchToLastInputMethod(token)
                }
            },
            hasActiveSession = { activeSession != null },
            isSessionStillCurrentTarget = { activeSession?.let { isCurrentTarget(it) } == true },
            shouldRecheckEndpoints = {
                val session = activeSession
                session != null && isCurrentDictationTarget(session) &&
                    session.state.needsEndpointProbe &&
                    settingsJob?.isActive != true && networkRefreshJob?.isActive != true
            },
            invalidateSession = { invalidateSession() },
            beginSessionWithoutAutoRecord = { beginSessionIfReady(allowAutoRecord = false) },
            recheckEndpoints = { activeSession?.let { checkEndpointsOnce(it) } },
            showInputMethodPicker = { manager.showInputMethodPicker() },
        )
    }

    private fun onOpenSettings() {
        launchMainActivity(
            onLaunchFailed = {
                showError(getString(R.string.settings_open_failed_hint), R.string.settings_open_failed)
            },
        )
    }

    private fun launchMainActivity(onLaunchFailed: () -> Unit = {}): Boolean =
        ImeSessionActions.launchSettings(
            onPrepareLaunch = {
                // Release the microphone and retained audio immediately without invalidating
                // the session: in split-screen, pop-up window, DeX, or on launch failure, the
                // IME remains visible and must stay usable.
                activeSession?.state?.userInteracted = true
                discardAudio()
                resetKeyboard()
            },
            startSettingsActivity = {
                try {
                    val intent = Intent(this, MainActivity::class.java)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    true
                } catch (_: Exception) {
                    false
                }
            },
            onLaunchFailed = {
                onLaunchFailed()
                val session = activeSession
                if (session != null && isCurrentDictationTarget(session) &&
                    session.state.needsEndpointProbe &&
                    settingsJob?.isActive != true && networkRefreshJob?.isActive != true
                ) {
                    checkEndpointsOnce(session)
                }
            },
        )

    private fun resetKeyboard() {
        if (keyboardReady) whisperKeyboard.reset()
    }

    private fun showError(message: String, statusRes: Int = R.string.keyboard_error) {
        if (!keyboardReady || destroyed) return
        whisperKeyboard.reset()
        whisperKeyboard.showError(message, statusRes)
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

private fun DictationBlockReason?.hintRes(): Int = when (this) {
    DictationBlockReason.Password -> R.string.keyboard_sensitive_password_hint
    DictationBlockReason.Private -> R.string.keyboard_sensitive_private_hint
    DictationBlockReason.Unsupported, null -> R.string.keyboard_sensitive_hint
}
