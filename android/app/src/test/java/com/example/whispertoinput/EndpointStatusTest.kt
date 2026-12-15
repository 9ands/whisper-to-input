package com.example.whispertoinput

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class EndpointStatusTest {
    private val strings = object : EndpointStatusStrings {
        override val ready = "Ready."
        override val bothReady = "Ready. Primary and fallback endpoints are available."
        override val timeout = "Endpoint probe timeout."
        override val unreachable = "Cannot reach the server."
        override val invalidResponse = "Connected, but the server returned an invalid model list."
        override val invalidEndpoint =
            "Enter a valid HTTP or HTTPS endpoint URL, without credentials or fragment."
        override val discoverySkipped = "Custom endpoint path; model discovery skipped."
        override fun httpError(code: Int) = "Server returned HTTP $code."
        override fun modelMissing(model: String) =
            "Connected, but model “$model” is not on the server."
        override fun unverifiedDetail(detail: String) = "$detail Dictation available."
        override fun primaryAndFallback(primary: String, fallback: String) =
            "Primary: $primary\nFallback: $fallback"
        override fun pairDictationAvailable(summary: String) = "$summary\nDictation available."
        override fun bothFailed(primary: String, fallback: String) =
            "Primary: $primary Fallback: $fallback"
    }

    private val primarySettings = AppSettings(
        endpoint = "https://main.example/v1/audio/transcriptions",
        model = "whisper-1",
    )

    private val dualSettings = primarySettings.copy(
        fallbackEndpoint = "https://fallback.example/v1/audio/transcriptions",
        fallbackModel = "whisper-fb",
    )

    @Test
    fun singleEndpointReportsReadyAndEveryDiagnosticOutcome() {
        assertEquals(
            "Ready.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.Ready),
                strings,
            ),
        )
        assertEquals(
            "Connected, but model “whisper-typo” is not on the server. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.ModelMissing("whisper-typo")),
                strings,
            ),
        )
        assertEquals(
            "Connected, but the server returned an invalid model list. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.InvalidResponse),
                strings,
            ),
        )
        assertEquals(
            "Server returned HTTP 404. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.HttpError(404)),
                strings,
            ),
        )
        assertEquals(
            "Server returned HTTP 405. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.HttpError(405)),
                strings,
            ),
        )
        assertEquals(
            "Custom endpoint path; model discovery skipped. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(primarySettings, ProbeResult.DiscoverySkipped),
                strings,
            ),
        )
        assertEquals(
            "Server returned HTTP 401.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.HttpError(401)),
                strings,
            ),
        )
        assertEquals(
            "Endpoint probe timeout.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.Timeout),
                strings,
            ),
        )
        assertEquals(
            "Cannot reach the server.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.Unreachable),
                strings,
            ),
        )
        assertEquals(
            strings.invalidEndpoint,
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.InvalidEndpoint),
                strings,
            ),
        )
    }

    @Test
    fun dualEndpointsReportBothReady() {
        assertEquals(
            "Ready. Primary and fallback endpoints are available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(dualSettings, ProbeResult.Ready, ProbeResult.Ready),
                strings,
            ),
        )
    }

    @Test
    fun readyPrimaryStillSurfacesFallbackFailure() {
        val cases = listOf(
            ProbeResult.HttpError(401) to "Server returned HTTP 401.",
            ProbeResult.Unreachable to "Cannot reach the server.",
            ProbeResult.Timeout to "Endpoint probe timeout.",
            ProbeResult.ModelMissing("whisper-fb") to
                "Connected, but model “whisper-fb” is not on the server.",
            ProbeResult.InvalidResponse to
                "Connected, but the server returned an invalid model list.",
            ProbeResult.HttpError(404) to "Server returned HTTP 404.",
            ProbeResult.DiscoverySkipped to "Custom endpoint path; model discovery skipped.",
            ProbeResult.InvalidEndpoint to strings.invalidEndpoint,
        )
        for ((fallbackResult, expectedFallback) in cases) {
            assertEquals(
                "Primary: Ready.\nFallback: $expectedFallback",
                EndpointStatusFormatter.formatSettingsStatus(
                    EndpointSelection(dualSettings, ProbeResult.Ready, fallbackResult),
                    strings,
                ),
            )
        }
    }

    @Test
    fun readyFallbackStillSurfacesPrimaryFailure() {
        val fallbackSelected = dualSettings.fallbackSettingsOrNull()!!
        val cases = listOf(
            ProbeResult.HttpError(401) to "Server returned HTTP 401.",
            ProbeResult.Unreachable to "Cannot reach the server.",
            ProbeResult.Timeout to "Endpoint probe timeout.",
            ProbeResult.ModelMissing("whisper-1") to
                "Connected, but model “whisper-1” is not on the server.",
            ProbeResult.InvalidResponse to
                "Connected, but the server returned an invalid model list.",
            ProbeResult.HttpError(404) to "Server returned HTTP 404.",
            ProbeResult.DiscoverySkipped to "Custom endpoint path; model discovery skipped.",
            ProbeResult.InvalidEndpoint to strings.invalidEndpoint,
        )
        for ((primaryResult, expectedPrimary) in cases) {
            assertEquals(
                "Primary: $expectedPrimary\nFallback: Ready.",
                EndpointStatusFormatter.formatSettingsStatus(
                    EndpointSelection(fallbackSelected, primaryResult, ProbeResult.Ready),
                    strings,
                ),
            )
        }
    }

    @Test
    fun bothNonReadyDistinguishesUnverifiedDictationAvailableFromTotalFailure() {
        assertEquals(
            "Primary: Connected, but model “whisper-1” is not on the server.\n" +
                "Fallback: Cannot reach the server.\nDictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(dualSettings, ProbeResult.ModelMissing("whisper-1"), ProbeResult.Unreachable),
                strings,
            ),
        )
        assertEquals(
            "Primary: Cannot reach the server.\n" +
                "Fallback: Server returned HTTP 404.\nDictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(
                    dualSettings.fallbackSettingsOrNull(),
                    ProbeResult.Unreachable,
                    ProbeResult.HttpError(404),
                ),
                strings,
            ),
        )
        assertEquals(
            "Primary: Custom endpoint path; model discovery skipped.\n" +
                "Fallback: Cannot reach the server.\nDictation available.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(dualSettings, ProbeResult.DiscoverySkipped, ProbeResult.Unreachable),
                strings,
            ),
        )
        assertEquals(
            "Primary: Cannot reach the server.\nFallback: Server returned HTTP 401.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.Unreachable, ProbeResult.HttpError(401)),
                strings,
            ),
        )
        assertEquals(
            "Primary: Endpoint probe timeout.\nFallback: Endpoint probe timeout.",
            EndpointStatusFormatter.formatSettingsStatus(
                EndpointSelection(null, ProbeResult.Timeout, ProbeResult.Timeout),
                strings,
            ),
        )
    }

    @Test
    fun inspectCheckBothFeedsSettingsDiagnosticsAccurately() = runBlocking {
        val readyPrimaryBrokenFallback = EndpointAvailability { target ->
            if (target.endpoint == dualSettings.endpoint) ProbeResult.Ready else ProbeResult.HttpError(401)
        }.inspect(dualSettings, checkBoth = true)
        assertEquals(
            "Primary: Ready.\nFallback: Server returned HTTP 401.",
            EndpointStatusFormatter.formatSettingsStatus(readyPrimaryBrokenFallback, strings),
        )

        val brokenPrimaryReadyFallback = EndpointAvailability { target ->
            if (target.endpoint == dualSettings.endpoint) ProbeResult.Unreachable else ProbeResult.Ready
        }.inspect(dualSettings, checkBoth = true)
        assertEquals(
            "Primary: Cannot reach the server.\nFallback: Ready.",
            EndpointStatusFormatter.formatSettingsStatus(brokenPrimaryReadyFallback, strings),
        )

        val singleModelMissing = EndpointAvailability {
            ProbeResult.ModelMissing("whisper-typo")
        }.inspect(primarySettings, checkBoth = true)
        assertEquals(
            "Connected, but model “whisper-typo” is not on the server. Dictation available.",
            EndpointStatusFormatter.formatSettingsStatus(singleModelMissing, strings),
        )
    }

    @Test
    fun unavailableDetailRemainsCompactForKeyboard() {
        assertEquals(
            "Endpoint probe timeout.",
            EndpointStatusFormatter.formatUnavailableDetail(
                EndpointSelection(null, ProbeResult.Timeout),
                strings,
            ),
        )
        assertEquals(
            "Cannot reach the server.",
            EndpointStatusFormatter.formatUnavailableDetail(
                EndpointSelection(null, ProbeResult.Unreachable, ProbeResult.Unreachable),
                strings,
            ),
        )
        assertEquals(
            "Primary: Cannot reach the server. Fallback: Server returned HTTP 401.",
            EndpointStatusFormatter.formatUnavailableDetail(
                EndpointSelection(null, ProbeResult.Unreachable, ProbeResult.HttpError(401)),
                strings,
            ),
        )
    }
}
