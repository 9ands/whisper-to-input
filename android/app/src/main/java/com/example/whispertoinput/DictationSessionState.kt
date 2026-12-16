package com.example.whispertoinput

internal enum class AutoRecordDecision {
    StartRecording,
    ShowMicrophonePermissionRequired,
    None,
}

internal enum class PostCommitAction {
    SwitchIme,
    RecheckEndpoints,
    None,
}

internal enum class SwitchImeOutcome {
    Switched,
    PickerWithExistingSession,
    PickerWithFreshSession,
}

/**
 * Tracks per-editor dictation state, endpoint probe staleness, and IME lifecycle decisions
 * independently of Android framework classes so transitions are unit-testable on the JVM.
 */
internal class DictationSessionState(
    initialUserInteracted: Boolean = false,
) {
    var settings: AppSettings? = null
    var selectedSettings: AppSettings? = null
    var usingFallback: Boolean = false
    var userInteracted: Boolean = initialUserInteracted
    var dictationActive: Boolean = false
    var suffix: String = ""
    var transcribing: Boolean = false
    var committedChunksInDictation: Int = 0
    var endpointChangeRevision: Long = 0L
        private set
    var probedRevision: Long = -1L
        private set

    val hasPendingEndpointChange: Boolean
        get() = probedRevision != endpointChangeRevision

    val needsEndpointProbe: Boolean
        get() = selectedSettings == null || hasPendingEndpointChange

    fun markEndpointChange() {
        endpointChangeRevision++
    }

    fun captureProbeRevision(): Long = endpointChangeRevision

    fun applyEndpointSelection(
        settings: AppSettings?,
        result: EndpointSelection?,
        probeRevision: Long,
    ) {
        this.settings = settings
        this.selectedSettings = result?.selected
        this.usingFallback = result?.usingFallback == true
        this.probedRevision = probeRevision
    }

    fun alternativeEndpoint(): AppSettings? {
        val full = settings ?: return null
        return if (usingFallback) full else full.fallbackSettingsOrNull()
    }

    fun shouldProbeBeforeTranscription(isManualRetry: Boolean): Boolean =
        isManualRetry || needsEndpointProbe

    fun autoRecordDecision(
        hasAudio: Boolean,
        isRecording: Boolean,
        hasMicrophonePermission: Boolean,
    ): AutoRecordDecision {
        if (selectedSettings == null ||
            settings?.autoRecord != true ||
            userInteracted ||
            hasPendingEndpointChange ||
            hasAudio ||
            transcribing ||
            isRecording
        ) {
            return AutoRecordDecision.None
        }
        return if (hasMicrophonePermission) {
            AutoRecordDecision.StartRecording
        } else {
            AutoRecordDecision.ShowMicrophonePermissionRequired
        }
    }

    fun beginNewDictation() {
        dictationActive = true
        transcribing = false
        suffix = ""
        committedChunksInDictation = 0
    }

    fun onChunkCommitted(
        usedAlternative: Boolean,
        alternative: AppSettings?,
        tryingFallbackAsAlternative: Boolean,
    ) {
        committedChunksInDictation++
        if (usedAlternative && alternative != null) {
            selectedSettings = alternative
            usingFallback = tryingFallbackAsAlternative
        }
    }

    fun onDictationFinished(
        canSwitchIme: Boolean,
        suppressAutoSwitch: Boolean = false,
    ): PostCommitAction {
        transcribing = false
        suffix = ""
        dictationActive = false
        committedChunksInDictation = 0
        return when {
            settings?.autoSwitch == true && canSwitchIme && !suppressAutoSwitch -> PostCommitAction.SwitchIme
            needsEndpointProbe -> PostCommitAction.RecheckEndpoints
            else -> PostCommitAction.None
        }
    }

    fun onTranscriptionCommitted(
        usedAlternative: Boolean,
        alternative: AppSettings?,
        tryingFallbackAsAlternative: Boolean,
        canSwitchIme: Boolean,
    ): PostCommitAction {
        onChunkCommitted(
            usedAlternative = usedAlternative,
            alternative = alternative,
            tryingFallbackAsAlternative = tryingFallbackAsAlternative,
        )
        return onDictationFinished(canSwitchIme = canSwitchIme)
    }
}

internal object ImeSessionActions {
    fun switchIme(
        onPrepareSwitch: () -> Unit,
        switchToPreviousIme: () -> Boolean,
        hasActiveSession: () -> Boolean,
        isSessionStillCurrentTarget: () -> Boolean,
        shouldRecheckEndpoints: () -> Boolean,
        invalidateSession: () -> Unit,
        beginSessionWithoutAutoRecord: () -> Unit,
        recheckEndpoints: () -> Unit,
        showInputMethodPicker: () -> Unit,
    ): SwitchImeOutcome {
        onPrepareSwitch()
        if (switchToPreviousIme()) {
            invalidateSession()
            return SwitchImeOutcome.Switched
        }
        val outcome = if (isSessionStillCurrentTarget()) {
            if (shouldRecheckEndpoints()) {
                recheckEndpoints()
            }
            SwitchImeOutcome.PickerWithExistingSession
        } else {
            if (hasActiveSession()) {
                invalidateSession()
            }
            beginSessionWithoutAutoRecord()
            SwitchImeOutcome.PickerWithFreshSession
        }
        showInputMethodPicker()
        return outcome
    }

    fun launchSettings(
        onPrepareLaunch: () -> Unit,
        startSettingsActivity: () -> Boolean,
        onLaunchFailed: () -> Unit = {},
    ): Boolean {
        onPrepareLaunch()
        val launched = startSettingsActivity()
        if (!launched) {
            onLaunchFailed()
        }
        return launched
    }
}
