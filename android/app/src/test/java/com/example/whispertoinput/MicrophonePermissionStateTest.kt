package com.example.whispertoinput

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrophonePermissionStateTest {
    private val recordAudio = "android.permission.RECORD_AUDIO"

    @Test
    fun oneTimePermissionGrantAndAutoRevokeStillRequestsSystemDialog() {
        val state = MicrophonePermissionState()

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.GRANTED,
            state.onRequestResult(
                result = SystemPermissionResult.GRANTED,
                isGranted = true,
                shouldShowRationale = false,
            ),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // Simulate app restart after Android auto-revokes an "Only this time" grant.
        val afterRevoke = MicrophonePermissionState(
            persistedPermanentlyDenied = state.persistedPermanentlyDenied,
        )
        afterRevoke.syncStatus(isGranted = false, shouldShowRationale = false, returnedFromSystemScreen = true)
        assertFalse(afterRevoke.shouldOpenAppSettings)
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            afterRevoke.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun grantedThenManuallyRevokedInSettingsStillRequestsSystemDialog() {
        // Even if the user had previously been permanently denied before granting in App Info.
        val state = MicrophonePermissionState(persistedPermanentlyDenied = true)

        state.syncStatus(isGranted = true, shouldShowRationale = false, returnedFromSystemScreen = true)
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // User later revokes permission in System Settings and returns to the app.
        state.syncStatus(isGranted = false, shouldShowRationale = false, returnedFromSystemScreen = true)
        assertFalse(state.shouldOpenAppSettings)
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun cancelledOrInterruptedDialogDoesNotLockOutSystemPrompt() {
        val state = MicrophonePermissionState()

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.CANCELLED,
            state.onRequestResult(
                result = SystemPermissionResult.CANCELLED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)
        assertEquals(0, state.unpromptedDenials)
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun dismissingFirstDialogWithBackOrOutsideStillAllowsNextSystemPrompt() {
        val state = MicrophonePermissionState()

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        // Android 11+ Back/outside dismissal returns DENIED with shouldShowRationale == false.
        assertEquals(
            MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // Tapping again must still invoke the system dialog rather than forcing App Info.
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.GRANTED,
            state.onRequestResult(
                result = SystemPermissionResult.GRANTED,
                isGranted = true,
                shouldShowRationale = false,
            ),
        )
        assertEquals(0, state.unpromptedDenials)
    }

    @Test
    fun processDeathBeforePermissionResultDoesNotPersistPermanentDenial() {
        val state = MicrophonePermissionState()

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertFalse(state.persistedPermanentlyDenied)

        // Simulate process death before onRequestPermissionsResult arrives.
        val recreated = MicrophonePermissionState(
            persistedPermanentlyDenied = state.persistedPermanentlyDenied,
        )
        assertFalse(recreated.shouldOpenAppSettings)
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            recreated.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun partialDenialsKeepRequestingUntilPermanentDenialTransitionOccurs() {
        val state = MicrophonePermissionState()

        // First denial: rationale flips false -> true.
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.DENIED_CAN_ASK_AGAIN,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = true,
            ),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // API 24-29 denial without "Don't ask again" (or Android 11+ Back on 2nd dialog): rationale stays true.
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = true),
        )
        assertEquals(
            MicrophonePermissionOutcome.DENIED_CAN_ASK_AGAIN,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = true,
            ),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // Final denial (API 24-29 "Don't ask again" or API 30+ 2nd "Don't allow"): rationale flips true -> false.
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = true),
        )
        assertEquals(
            MicrophonePermissionOutcome.PERMANENTLY_DENIED,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertTrue(state.persistedPermanentlyDenied)
        assertTrue(state.shouldOpenAppSettings)

        // Next tap (same session and after cold restart) routes directly to App Info.
        assertEquals(
            MicrophonePermissionAction.OPEN_APP_SETTINGS,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        val afterRestart = MicrophonePermissionState(
            persistedPermanentlyDenied = state.persistedPermanentlyDenied,
        )
        assertTrue(afterRestart.shouldOpenAppSettings)
        assertEquals(
            MicrophonePermissionAction.OPEN_APP_SETTINGS,
            afterRestart.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun configurationChangeDuringSecondDialogPreservesPermanentDenialDetection() {
        val beforeRotation = MicrophonePermissionState()
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            beforeRotation.onRequestButtonClick(isGranted = false, shouldShowRationale = true),
        )
        val snapshot = beforeRotation.snapshot()

        // Activity is recreated while the system permission dialog is still open.
        val afterRotation = MicrophonePermissionState(
            persistedPermanentlyDenied = snapshot.persistedPermanentlyDenied,
            sessionPermanentlyDenied = snapshot.sessionPermanentlyDenied,
            unpromptedDenials = snapshot.unpromptedDenials,
            pendingRequest = snapshot.pendingRequest,
            rationaleBeforeRequest = snapshot.rationaleBeforeRequest,
            awaitingAppSettingsReturn = snapshot.awaitingAppSettingsReturn,
        )
        // Multi-window resume while dialog is still up must not wipe pendingRequest.
        afterRotation.syncStatus(isGranted = false, shouldShowRationale = true, returnedFromSystemScreen = true)

        assertEquals(
            MicrophonePermissionOutcome.PERMANENTLY_DENIED,
            afterRotation.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertTrue(afterRotation.persistedPermanentlyDenied)
        assertTrue(afterRotation.shouldOpenAppSettings)
    }

    @Test
    fun repeatedSuppressedDenialsWithoutPersistedFlagFallbackToAppSettingsInSession() {
        // Covers pre-existing USER_FIXED (e.g., upgrade from older build, OEM 1st-dialog checkbox, or MDM).
        val state = MicrophonePermissionState()

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(state.shouldOpenAppSettings)

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        assertEquals(
            MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertTrue(state.sessionPermanentlyDenied)
        assertFalse(state.persistedPermanentlyDenied)
        assertTrue(state.shouldOpenAppSettings)

        assertEquals(
            MicrophonePermissionAction.OPEN_APP_SETTINGS,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )

        // Session-only fallback does not permanently persist across cold restarts.
        val coldRestart = MicrophonePermissionState(
            persistedPermanentlyDenied = state.persistedPermanentlyDenied,
        )
        assertFalse(coldRestart.shouldOpenAppSettings)
    }

    @Test
    fun returningFromAppSettingsAllowsSystemPromptForAskEveryTimeAndRevertsIfStillSuppressed() {
        val state = MicrophonePermissionState(persistedPermanentlyDenied = true)

        assertEquals(
            MicrophonePermissionAction.OPEN_APP_SETTINGS,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
        state.onAppSettingsOpened()

        // User returns from App Info without granting (e.g., chose "Ask every time" or left "Don't allow").
        state.syncStatus(isGranted = false, shouldShowRationale = false, returnedFromSystemScreen = true)
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)

        // Next tap attempts the system dialog (works immediately if user selected "Ask every time").
        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )

        // If the user left it "Don't allow" and Android suppressed the dialog, button immediately falls back to App Info.
        assertEquals(
            MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS,
            state.onRequestResult(
                result = SystemPermissionResult.DENIED,
                isGranted = false,
                shouldShowRationale = false,
            ),
        )
        assertTrue(state.shouldOpenAppSettings)
        assertEquals(
            MicrophonePermissionAction.OPEN_APP_SETTINGS,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = false),
        )
    }

    @Test
    fun rationaleBecomingTrueClearsStalePermanentlyDeniedFlag() {
        val state = MicrophonePermissionState(persistedPermanentlyDenied = true)

        assertEquals(
            MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION,
            state.onRequestButtonClick(isGranted = false, shouldShowRationale = true),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)
    }

    @Test
    fun clickingWhenAlreadyGrantedClearsStateAndReturnsNone() {
        val state = MicrophonePermissionState(persistedPermanentlyDenied = true)

        assertEquals(
            MicrophonePermissionAction.NONE,
            state.onRequestButtonClick(isGranted = true, shouldShowRationale = false),
        )
        assertFalse(state.persistedPermanentlyDenied)
        assertFalse(state.shouldOpenAppSettings)
    }

    @Test
    fun parsePermissionResultDistinguishesGrantedDeniedAndCancelled() {
        assertEquals(
            SystemPermissionResult.CANCELLED,
            MicrophonePermissionState.parsePermissionResult(recordAudio, emptyArray(), intArrayOf()),
        )
        assertEquals(
            SystemPermissionResult.CANCELLED,
            MicrophonePermissionState.parsePermissionResult(recordAudio, arrayOf(recordAudio), intArrayOf()),
        )
        assertEquals(
            SystemPermissionResult.CANCELLED,
            MicrophonePermissionState.parsePermissionResult(recordAudio, arrayOf("android.permission.CAMERA"), intArrayOf(0)),
        )
        assertEquals(
            SystemPermissionResult.GRANTED,
            MicrophonePermissionState.parsePermissionResult(recordAudio, arrayOf(recordAudio), intArrayOf(0), grantedValue = 0),
        )
        assertEquals(
            SystemPermissionResult.DENIED,
            MicrophonePermissionState.parsePermissionResult(recordAudio, arrayOf(recordAudio), intArrayOf(-1), grantedValue = 0),
        )
        assertEquals(
            SystemPermissionResult.GRANTED,
            MicrophonePermissionState.parsePermissionResult(
                recordAudio,
                arrayOf("android.permission.CAMERA", recordAudio),
                intArrayOf(-1, 0),
                grantedValue = 0,
            ),
        )
    }
}
