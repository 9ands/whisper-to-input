package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationSessionStateTest {
    private val primarySettings = AppSettings(
        endpoint = "http://gx10:8020/v1/audio/transcriptions",
        model = "whisper-1",
        allowInsecure = true,
        fallbackEndpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
        fallbackModel = "openai/whisper-1",
        fallbackApiKey = "fallback-key",
    )

    private val fallbackSettings = requireNotNull(primarySettings.fallbackSettingsOrNull())

    @Test
    fun midRecordingNetworkChangeForcesPreUploadProbeAndUpdatesEndpoint() {
        val state = DictationSessionState()
        val initialRev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(primarySettings, ProbeResult.Ready),
            probeRevision = initialRev,
        )

        assertFalse(state.hasPendingEndpointChange)
        assertFalse(state.needsEndpointProbe)
        assertFalse(state.shouldProbeBeforeTranscription(isManualRetry = false))
        assertTrue(state.shouldProbeBeforeTranscription(isManualRetry = true))
        assertEquals(fallbackSettings, state.alternativeEndpoint())

        // Network changes while recording: stale selectedSettings must not skip probing.
        state.dictationActive = true
        state.markEndpointChange()
        assertTrue(state.hasPendingEndpointChange)
        assertTrue(state.needsEndpointProbe)
        assertTrue(state.shouldProbeBeforeTranscription(isManualRetry = false))

        // Stopping recording probes at the current revision and switches to reachable fallback.
        val uploadProbeRev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(fallbackSettings, ProbeResult.Unreachable, ProbeResult.Ready),
            probeRevision = uploadProbeRev,
        )

        assertEquals(fallbackSettings, state.selectedSettings)
        assertTrue(state.usingFallback)
        assertEquals(primarySettings, state.alternativeEndpoint())
        assertFalse(state.hasPendingEndpointChange)
        assertFalse(state.needsEndpointProbe)
        assertFalse(state.shouldProbeBeforeTranscription(isManualRetry = false))
    }

    @Test
    fun networkChangeDuringInFlightProbeIsNotClearedByOlderProbeResult() {
        val state = DictationSessionState()
        val probeRev = state.captureProbeRevision()
        // A newer network transition happens while the probe for probeRev is still running.
        state.markEndpointChange()

        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(primarySettings, ProbeResult.Ready),
            probeRevision = probeRev,
        )

        assertTrue(state.hasPendingEndpointChange)
        assertTrue(state.needsEndpointProbe)
        assertTrue(state.shouldProbeBeforeTranscription(isManualRetry = false))
        // Do not auto-record on a probe result already superseded by a newer network change.
        val autoRecordSettings = primarySettings.copy(autoRecord = true)
        state.applyEndpointSelection(
            settings = autoRecordSettings,
            result = EndpointSelection(autoRecordSettings, ProbeResult.Ready),
            probeRevision = probeRev,
        )
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = true),
        )
    }

    @Test
    fun missingSelectedEndpointAlwaysRequiresProbe() {
        val state = DictationSessionState()
        assertTrue(state.needsEndpointProbe)
        assertTrue(state.shouldProbeBeforeTranscription(isManualRetry = false))

        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(null, ProbeResult.Unreachable, ProbeResult.Unreachable),
            probeRevision = rev,
        )

        assertFalse(state.hasPendingEndpointChange)
        assertTrue(state.needsEndpointProbe)
        assertTrue(state.shouldProbeBeforeTranscription(isManualRetry = false))
        assertNull(state.selectedSettings)
    }

    @Test
    fun postCommitAutoSwitchSkipsRedundantEndpointRecheck() {
        val autoSwitchSettings = primarySettings.copy(autoSwitch = true)
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = autoSwitchSettings,
            result = EndpointSelection(autoSwitchSettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        state.dictationActive = true
        state.transcribing = true
        state.suffix = " "
        // Network changed while upload was in flight.
        state.markEndpointChange()

        val action = state.onTranscriptionCommitted(
            usedAlternative = false,
            alternative = autoSwitchSettings.fallbackSettingsOrNull(),
            tryingFallbackAsAlternative = true,
            canSwitchIme = true,
        )

        assertEquals(PostCommitAction.SwitchIme, action)
        assertFalse(state.transcribing)
        assertFalse(state.dictationActive)
        assertEquals("", state.suffix)
        assertTrue(state.needsEndpointProbe)
    }

    @Test
    fun postCommitRechecksEndpointsWhenNotSwitchingIme() {
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(primarySettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        state.dictationActive = true
        state.transcribing = true
        state.markEndpointChange()

        val action = state.onTranscriptionCommitted(
            usedAlternative = true,
            alternative = fallbackSettings,
            tryingFallbackAsAlternative = true,
            canSwitchIme = true,
        )

        assertEquals(PostCommitAction.RecheckEndpoints, action)
        assertEquals(fallbackSettings, state.selectedSettings)
        assertTrue(state.usingFallback)
    }

    @Test
    fun postCommitReturnsNoneWhenIdleAndNoPendingNetworkChange() {
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings,
            result = EndpointSelection(primarySettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        state.dictationActive = true
        state.transcribing = true

        val action = state.onTranscriptionCommitted(
            usedAlternative = false,
            alternative = fallbackSettings,
            tryingFallbackAsAlternative = true,
            canSwitchIme = true,
        )

        assertEquals(PostCommitAction.None, action)
    }

    @Test
    fun intermediateChunkCommitKeepsDictationActiveAndDefersAutoSwitchUntilFinish() {
        val autoSwitchSettings = primarySettings.copy(autoSwitch = true)
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = autoSwitchSettings,
            result = EndpointSelection(autoSwitchSettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        state.beginNewDictation()
        state.transcribing = true

        state.onChunkCommitted(
            usedAlternative = true,
            alternative = autoSwitchSettings.fallbackSettingsOrNull(),
            tryingFallbackAsAlternative = true,
        )

        assertTrue(state.dictationActive)
        assertTrue(state.transcribing)
        assertEquals(1, state.committedChunksInDictation)
        assertTrue(state.usingFallback)
        assertEquals(autoSwitchSettings.fallbackSettingsOrNull(), state.selectedSettings)

        // When continuation stopped with an error notice, suppress autoSwitch so the user sees it.
        state.markEndpointChange()
        val suppressedAction = state.onDictationFinished(canSwitchIme = true, suppressAutoSwitch = true)
        assertEquals(PostCommitAction.RecheckEndpoints, suppressedAction)
        assertFalse(state.dictationActive)
        assertFalse(state.transcribing)
        assertEquals(0, state.committedChunksInDictation)

        // Normal final finish still switches IME.
        state.beginNewDictation()
        state.onChunkCommitted(usedAlternative = false, alternative = null, tryingFallbackAsAlternative = false)
        assertEquals(PostCommitAction.SwitchIme, state.onDictationFinished(canSwitchIme = true))
        assertEquals(0, state.committedChunksInDictation)
    }

    @Test
    fun autoRecordRequiresPermissionWithoutLoopingIntoSettings() {
        val autoRecordSettings = primarySettings.copy(autoRecord = true)
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = autoRecordSettings,
            result = EndpointSelection(autoRecordSettings, ProbeResult.Ready),
            probeRevision = rev,
        )

        assertEquals(
            AutoRecordDecision.ShowMicrophonePermissionRequired,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = false),
        )
        assertEquals(
            AutoRecordDecision.StartRecording,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = true),
        )

        // Manual interaction, pending audio, active recording, or disabled autoRecord suppresses both.
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = true, isRecording = false, hasMicrophonePermission = false),
        )
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = true, hasMicrophonePermission = false),
        )
        state.userInteracted = true
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = false),
        )
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = true),
        )
    }

    @Test
    fun autoRecordDisabledDoesNotShowPermissionErrorOnOpen() {
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = primarySettings.copy(autoRecord = false),
            result = EndpointSelection(primarySettings, ProbeResult.Ready),
            probeRevision = rev,
        )

        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = false),
        )
    }

    @Test
    fun switchImeInvalidatesOnlyWhenPreviousImeSwitchSucceeds() {
        val events = mutableListOf<String>()

        val outcome = ImeSessionActions.switchIme(
            onPrepareSwitch = { events += "prepare" },
            switchToPreviousIme = {
                events += "switch"
                true
            },
            hasActiveSession = { true },
            isSessionStillCurrentTarget = { true },
            shouldRecheckEndpoints = { true },
            invalidateSession = { events += "invalidate" },
            beginSessionWithoutAutoRecord = { events += "beginNoAuto" },
            recheckEndpoints = { events += "recheck" },
            showInputMethodPicker = { events += "picker" },
        )

        assertEquals(SwitchImeOutcome.Switched, outcome)
        assertEquals(listOf("prepare", "switch", "invalidate"), events)
    }

    @Test
    fun switchImePickerFallbackKeepsSessionWithAutoRecordSuppressedAndRechecksStaleEndpoints() {
        val autoRecordSettings = primarySettings.copy(autoRecord = true, autoSwitch = true)
        val state = DictationSessionState()
        val rev = state.captureProbeRevision()
        state.applyEndpointSelection(
            settings = autoRecordSettings,
            result = EndpointSelection(autoRecordSettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        state.markEndpointChange()
        val events = mutableListOf<String>()

        val outcome = ImeSessionActions.switchIme(
            onPrepareSwitch = {
                state.userInteracted = true
                events += "prepare"
            },
            switchToPreviousIme = {
                events += "switch"
                false
            },
            hasActiveSession = { true },
            isSessionStillCurrentTarget = { true },
            shouldRecheckEndpoints = { state.needsEndpointProbe },
            invalidateSession = { events += "invalidate" },
            beginSessionWithoutAutoRecord = { events += "beginNoAuto" },
            recheckEndpoints = { events += "recheck" },
            showInputMethodPicker = { events += "picker" },
        )

        assertEquals(SwitchImeOutcome.PickerWithExistingSession, outcome)
        assertEquals(listOf("prepare", "switch", "recheck", "picker"), events)
        assertTrue(state.userInteracted)
        assertEquals(
            AutoRecordDecision.None,
            state.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = true),
        )
    }

    @Test
    fun switchImePickerFallbackRecoversMissingOrStaleSessionWithoutAutoRecord() {
        val events = mutableListOf<String>()
        var recreatedState: DictationSessionState? = null

        val outcome = ImeSessionActions.switchIme(
            onPrepareSwitch = { events += "prepare" },
            switchToPreviousIme = {
                events += "switch"
                false
            },
            hasActiveSession = { true },
            isSessionStillCurrentTarget = { false },
            shouldRecheckEndpoints = { false },
            invalidateSession = { events += "invalidate" },
            beginSessionWithoutAutoRecord = {
                events += "beginNoAuto"
                recreatedState = DictationSessionState(initialUserInteracted = true)
            },
            recheckEndpoints = { events += "recheck" },
            showInputMethodPicker = { events += "picker" },
        )

        assertEquals(SwitchImeOutcome.PickerWithFreshSession, outcome)
        assertEquals(listOf("prepare", "switch", "invalidate", "beginNoAuto", "picker"), events)
        val fresh = requireNotNull(recreatedState)
        val autoRecordSettings = primarySettings.copy(autoRecord = true)
        val rev = fresh.captureProbeRevision()
        fresh.applyEndpointSelection(
            settings = autoRecordSettings,
            result = EndpointSelection(autoRecordSettings, ProbeResult.Ready),
            probeRevision = rev,
        )
        assertEquals(
            AutoRecordDecision.None,
            fresh.autoRecordDecision(hasAudio = false, isRecording = false, hasMicrophonePermission = true),
        )
    }

    @Test
    fun launchSettingsPreparesWithoutInvalidatingAndReportsLaunchFailure() {
        val successEvents = mutableListOf<String>()
        val launched = ImeSessionActions.launchSettings(
            onPrepareLaunch = { successEvents += "prepare" },
            startSettingsActivity = {
                successEvents += "startActivity"
                true
            },
            onLaunchFailed = { successEvents += "failed" },
        )
        assertTrue(launched)
        assertEquals(listOf("prepare", "startActivity"), successEvents)

        val failureEvents = mutableListOf<String>()
        val failed = ImeSessionActions.launchSettings(
            onPrepareLaunch = { failureEvents += "prepare" },
            startSettingsActivity = {
                failureEvents += "startActivity"
                false
            },
            onLaunchFailed = { failureEvents += "failed" },
        )
        assertFalse(failed)
        assertEquals(listOf("prepare", "startActivity", "failed"), failureEvents)
    }
}
