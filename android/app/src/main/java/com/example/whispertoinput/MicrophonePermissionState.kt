package com.example.whispertoinput

internal enum class MicrophonePermissionAction {
    NONE,
    REQUEST_SYSTEM_PERMISSION,
    OPEN_APP_SETTINGS,
}

internal enum class MicrophonePermissionOutcome {
    GRANTED,
    CANCELLED,
    DENIED_CAN_ASK_AGAIN,
    DENIED_MAY_REQUIRE_SETTINGS,
    PERMANENTLY_DENIED,
}

internal enum class SystemPermissionResult {
    GRANTED,
    DENIED,
    CANCELLED,
}

internal data class MicrophonePermissionSnapshot(
    val persistedPermanentlyDenied: Boolean,
    val sessionPermanentlyDenied: Boolean,
    val unpromptedDenials: Int,
    val pendingRequest: Boolean,
    val rationaleBeforeRequest: Boolean,
    val awaitingAppSettingsReturn: Boolean,
)

/**
 * Tracks microphone runtime permission routing across API 24..35 without prematurely locking
 * requests into App Info after one-time grants, revocations, cancellations, or process death.
 */
internal class MicrophonePermissionState(
    persistedPermanentlyDenied: Boolean = false,
    sessionPermanentlyDenied: Boolean = false,
    unpromptedDenials: Int = 0,
    pendingRequest: Boolean = false,
    rationaleBeforeRequest: Boolean = false,
    awaitingAppSettingsReturn: Boolean = false,
) {
    var persistedPermanentlyDenied: Boolean = persistedPermanentlyDenied
        private set

    var sessionPermanentlyDenied: Boolean = sessionPermanentlyDenied
        private set

    var unpromptedDenials: Int = unpromptedDenials.coerceAtLeast(0)
        private set

    var pendingRequest: Boolean = pendingRequest
        private set

    var rationaleBeforeRequest: Boolean = rationaleBeforeRequest
        private set

    var awaitingAppSettingsReturn: Boolean = awaitingAppSettingsReturn
        private set

    val shouldOpenAppSettings: Boolean
        get() = persistedPermanentlyDenied || sessionPermanentlyDenied

    fun snapshot(): MicrophonePermissionSnapshot = MicrophonePermissionSnapshot(
        persistedPermanentlyDenied = persistedPermanentlyDenied,
        sessionPermanentlyDenied = sessionPermanentlyDenied,
        unpromptedDenials = unpromptedDenials,
        pendingRequest = pendingRequest,
        rationaleBeforeRequest = rationaleBeforeRequest,
        awaitingAppSettingsReturn = awaitingAppSettingsReturn,
    )

    fun syncStatus(
        isGranted: Boolean,
        shouldShowRationale: Boolean,
        returnedFromSystemScreen: Boolean = false,
    ) {
        if (isGranted) {
            clearAllState()
            return
        }
        if (shouldShowRationale) {
            clearDenialFlags()
            return
        }
        if (returnedFromSystemScreen && awaitingAppSettingsReturn) {
            awaitingAppSettingsReturn = false
            if (persistedPermanentlyDenied || sessionPermanentlyDenied) {
                // Returning from App Info without a grant may mean the user chose "Ask every time".
                // Allow one system request to verify; if still suppressed, fall back to App Info.
                persistedPermanentlyDenied = false
                sessionPermanentlyDenied = false
                unpromptedDenials = UNPROMPTED_DENIALS_FOR_SETTINGS_FALLBACK - 1
            }
        }
    }

    fun onRequestButtonClick(
        isGranted: Boolean,
        shouldShowRationale: Boolean,
    ): MicrophonePermissionAction {
        if (isGranted) {
            clearAllState()
            return MicrophonePermissionAction.NONE
        }
        if (shouldShowRationale) {
            clearDenialFlags()
            pendingRequest = true
            rationaleBeforeRequest = true
            return MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION
        }
        if (shouldOpenAppSettings) {
            pendingRequest = false
            rationaleBeforeRequest = false
            return MicrophonePermissionAction.OPEN_APP_SETTINGS
        }
        pendingRequest = true
        rationaleBeforeRequest = false
        return MicrophonePermissionAction.REQUEST_SYSTEM_PERMISSION
    }

    fun onRequestResult(
        result: SystemPermissionResult,
        isGranted: Boolean,
        shouldShowRationale: Boolean,
    ): MicrophonePermissionOutcome {
        val wasPendingWithRationale = pendingRequest && rationaleBeforeRequest
        pendingRequest = false
        rationaleBeforeRequest = false

        if (result == SystemPermissionResult.GRANTED || isGranted) {
            clearAllState()
            return MicrophonePermissionOutcome.GRANTED
        }
        if (result == SystemPermissionResult.CANCELLED) {
            if (shouldShowRationale) {
                clearDenialFlags()
            }
            return MicrophonePermissionOutcome.CANCELLED
        }
        if (shouldShowRationale) {
            clearDenialFlags()
            return MicrophonePermissionOutcome.DENIED_CAN_ASK_AGAIN
        }
        if (wasPendingWithRationale) {
            persistedPermanentlyDenied = true
            sessionPermanentlyDenied = false
            unpromptedDenials = 0
            return MicrophonePermissionOutcome.PERMANENTLY_DENIED
        }
        unpromptedDenials++
        if (unpromptedDenials >= UNPROMPTED_DENIALS_FOR_SETTINGS_FALLBACK) {
            sessionPermanentlyDenied = true
        }
        return MicrophonePermissionOutcome.DENIED_MAY_REQUIRE_SETTINGS
    }

    fun onAppSettingsOpened() {
        awaitingAppSettingsReturn = true
        pendingRequest = false
        rationaleBeforeRequest = false
    }

    private fun clearAllState() {
        clearDenialFlags()
        pendingRequest = false
        rationaleBeforeRequest = false
    }

    private fun clearDenialFlags() {
        persistedPermanentlyDenied = false
        sessionPermanentlyDenied = false
        unpromptedDenials = 0
        awaitingAppSettingsReturn = false
    }

    companion object {
        internal const val UNPROMPTED_DENIALS_FOR_SETTINGS_FALLBACK = 2

        fun parsePermissionResult(
            targetPermission: String,
            permissions: Array<out String>,
            grantResults: IntArray,
            grantedValue: Int = 0,
        ): SystemPermissionResult {
            val index = permissions.indexOf(targetPermission)
            if (index < 0 || index >= grantResults.size) return SystemPermissionResult.CANCELLED
            return if (grantResults[index] == grantedValue) {
                SystemPermissionResult.GRANTED
            } else {
                SystemPermissionResult.DENIED
            }
        }
    }
}
