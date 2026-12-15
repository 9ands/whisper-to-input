package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Coordinates Settings screen endpoint diagnostics independently of local persistence.
 * Keeps at most one probe active and ignores results or cleanup from cancelled/superseded runs.
 */
internal class SettingsDiagnosticsController(
    private val scope: CoroutineScope,
    private val inspect: suspend (AppSettings) -> EndpointSelection,
    private val onCheckingChanged: (Boolean) -> Unit,
    private val onResult: (EndpointSelection) -> Unit,
    private val onError: () -> Unit,
) {
    internal var connectionCheckJob: Job? = null
        private set

    var isChecking: Boolean = false
        private set

    private var generation = 0L

    fun start(settings: AppSettings) {
        val token = ++generation
        connectionCheckJob?.cancel()
        connectionCheckJob = null
        isChecking = true
        onCheckingChanged(true)
        if (generation != token) return
        var completedSynchronously = false
        val job = scope.launch {
            try {
                val selection = inspect(settings)
                if (generation == token) {
                    onResult(selection)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (generation == token) {
                    onError()
                }
            } finally {
                if (generation == token) {
                    isChecking = false
                    connectionCheckJob = null
                    completedSynchronously = true
                    onCheckingChanged(false)
                }
            }
        }
        if (!completedSynchronously && generation == token) {
            connectionCheckJob = job
        }
    }

    fun cancel() {
        generation++
        connectionCheckJob?.cancel()
        connectionCheckJob = null
        if (isChecking) {
            isChecking = false
            onCheckingChanged(false)
        }
    }

    companion object {
        fun shouldAutoCheck(settings: AppSettings): Boolean = settings.endpoint.isNotBlank()
    }
}
