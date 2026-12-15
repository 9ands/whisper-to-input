package com.example.whispertoinput

import android.content.Context

internal interface EndpointStatusStrings {
    val ready: String
    val bothReady: String
    val timeout: String
    val unreachable: String
    val invalidResponse: String
    val invalidEndpoint: String
    val discoverySkipped: String
    fun httpError(code: Int): String
    fun modelMissing(model: String): String
    fun unverifiedDetail(detail: String): String
    fun primaryAndFallback(primary: String, fallback: String): String
    fun pairDictationAvailable(summary: String): String
    fun bothFailed(primary: String, fallback: String): String
}

internal object EndpointStatusFormatter {
    fun describe(result: ProbeResult, strings: EndpointStatusStrings): String = when (result) {
        ProbeResult.Ready -> strings.ready
        ProbeResult.Timeout -> strings.timeout
        ProbeResult.Unreachable -> strings.unreachable
        is ProbeResult.HttpError -> strings.httpError(result.code)
        is ProbeResult.ModelMissing -> strings.modelMissing(result.model)
        ProbeResult.InvalidResponse -> strings.invalidResponse
        ProbeResult.InvalidEndpoint -> strings.invalidEndpoint
        ProbeResult.DiscoverySkipped -> strings.discoverySkipped
    }

    fun formatSettingsStatus(selection: EndpointSelection, strings: EndpointStatusStrings): String {
        val primary = selection.primary
        val fallback = selection.fallback
        if (fallback == null) {
            if (primary == ProbeResult.Ready) return strings.ready
            val description = describe(primary, strings)
            return if (primary.permitsTranscription) {
                strings.unverifiedDetail(description)
            } else {
                description
            }
        }
        if (primary == ProbeResult.Ready && fallback == ProbeResult.Ready) {
            return strings.bothReady
        }
        val summary = strings.primaryAndFallback(
            describe(primary, strings),
            describe(fallback, strings),
        )
        return if (primary != ProbeResult.Ready && fallback != ProbeResult.Ready &&
            (primary.permitsTranscription || fallback.permitsTranscription)
        ) {
            strings.pairDictationAvailable(summary)
        } else {
            summary
        }
    }

    fun formatUnavailableDetail(selection: EndpointSelection, strings: EndpointStatusStrings): String {
        val fallback = selection.fallback
        return if (fallback == null || fallback == selection.primary) {
            describe(selection.primary, strings)
        } else {
            strings.bothFailed(
                describe(selection.primary, strings),
                describe(fallback, strings),
            )
        }
    }
}

private class ContextEndpointStatusStrings(private val context: Context) : EndpointStatusStrings {
    override val ready: String get() = context.getString(R.string.keyboard_ready)
    override val bothReady: String get() = context.getString(R.string.endpoint_both_ready)
    override val timeout: String get() = context.getString(R.string.endpoint_probe_timeout)
    override val unreachable: String get() = context.getString(R.string.endpoint_unreachable)
    override val invalidResponse: String get() = context.getString(R.string.endpoint_invalid_response)
    override val invalidEndpoint: String get() = context.getString(R.string.invalid_endpoint)
    override val discoverySkipped: String get() = context.getString(R.string.endpoint_discovery_skipped)
    override fun httpError(code: Int): String = context.getString(R.string.endpoint_http_error, code)
    override fun modelMissing(model: String): String = context.getString(R.string.endpoint_model_missing, model)
    override fun unverifiedDetail(detail: String): String =
        context.getString(R.string.endpoint_unverified_detail, detail)
    override fun primaryAndFallback(primary: String, fallback: String): String =
        context.getString(R.string.endpoint_pair_status, primary, fallback)
    override fun pairDictationAvailable(summary: String): String =
        context.getString(R.string.endpoint_pair_dictation_available, summary)
    override fun bothFailed(primary: String, fallback: String): String =
        context.getString(R.string.endpoint_both_failed, primary, fallback)
}

internal fun EndpointSelection.settingsStatusText(context: Context): String =
    EndpointStatusFormatter.formatSettingsStatus(this, ContextEndpointStatusStrings(context))

internal fun EndpointSelection.unavailableDetail(context: Context): String =
    EndpointStatusFormatter.formatUnavailableDetail(this, ContextEndpointStatusStrings(context))
