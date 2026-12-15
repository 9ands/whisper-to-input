package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsDiagnosticsControllerTest {
    private val configured = AppSettings(
        endpoint = "https://openrouter.ai/api/v1/audio/transcriptions",
        model = "openai/whisper-1",
    )

    @Test
    fun shouldAutoCheckSkipsBlankEndpointsAndAllowsConfiguredEndpoints() {
        assertFalse(SettingsDiagnosticsController.shouldAutoCheck(AppSettings()))
        assertFalse(SettingsDiagnosticsController.shouldAutoCheck(AppSettings(endpoint = "   \t\n  ")))
        assertFalse(
            SettingsDiagnosticsController.shouldAutoCheck(
                AppSettings(endpoint = "", fallbackEndpoint = "https://fallback.example/v1/audio/transcriptions"),
            ),
        )
        assertTrue(SettingsDiagnosticsController.shouldAutoCheck(configured))
    }

    @Test
    fun startTracksJobAndUpdatesCheckingAndResultState() = runTest {
        val gate = CompletableDeferred<EndpointSelection>()
        val checkingStates = mutableListOf<Boolean>()
        val results = mutableListOf<EndpointSelection>()
        var errors = 0
        val controller = SettingsDiagnosticsController(
            scope = this,
            inspect = { gate.await() },
            onCheckingChanged = { checkingStates += it },
            onResult = { results += it },
            onError = { errors++ },
        )

        controller.start(configured)
        assertTrue(controller.isChecking)
        assertNotNull(controller.connectionCheckJob)
        assertEquals(listOf(true), checkingStates)

        testScheduler.runCurrent()
        assertTrue(controller.isChecking)

        val expected = EndpointSelection(configured, ProbeResult.Ready)
        gate.complete(expected)
        testScheduler.runCurrent()

        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
        assertEquals(listOf(true, false), checkingStates)
        assertEquals(listOf(expected), results)
        assertEquals(0, errors)
    }

    @Test
    fun cancelCancelsInFlightProbeAndSuppressesLateResult() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<EndpointSelection>()
        var probeCancelled = false
        val checkingStates = mutableListOf<Boolean>()
        val results = mutableListOf<EndpointSelection>()
        val controller = SettingsDiagnosticsController(
            scope = this,
            inspect = {
                started.complete(Unit)
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    probeCancelled = true
                    throw cancelled
                }
            },
            onCheckingChanged = { checkingStates += it },
            onResult = { results += it },
            onError = { },
        )

        controller.start(configured)
        testScheduler.runCurrent()
        assertTrue(started.isCompleted)
        val job = controller.connectionCheckJob!!

        controller.cancel()
        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
        assertEquals(listOf(true, false), checkingStates)

        testScheduler.runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(probeCancelled)

        gate.complete(EndpointSelection(configured, ProbeResult.Ready))
        testScheduler.runCurrent()

        assertTrue(results.isEmpty())
        assertEquals(listOf(true, false), checkingStates)
    }

    @Test
    fun startingNewCheckCancelsPreviousAndIgnoresLatePreviousCleanup() = runTest {
        val firstGate = CompletableDeferred<EndpointSelection>()
        val secondGate = CompletableDeferred<EndpointSelection>()
        var callIndex = 0
        val checkingStates = mutableListOf<Boolean>()
        val results = mutableListOf<EndpointSelection>()
        val controller = SettingsDiagnosticsController(
            scope = this,
            inspect = {
                when (callIndex++) {
                    0 -> withContext(NonCancellable) { firstGate.await() }
                    else -> secondGate.await()
                }
            },
            onCheckingChanged = { checkingStates += it },
            onResult = { results += it },
            onError = { },
        )

        controller.start(configured)
        testScheduler.runCurrent()
        val firstJob = controller.connectionCheckJob!!

        val updated = configured.copy(model = "whisper-2")
        controller.start(updated)
        testScheduler.runCurrent()
        val secondJob = controller.connectionCheckJob!!

        assertTrue(firstJob.isCancelled)
        assertTrue(controller.isChecking)
        assertFalse(secondJob.isCancelled)

        // First probe finishes late after being superseded: must not deliver results or clear active state.
        firstGate.complete(EndpointSelection(configured, ProbeResult.Unreachable))
        testScheduler.runCurrent()

        assertTrue(results.isEmpty())
        assertTrue(controller.isChecking)
        assertEquals(secondJob, controller.connectionCheckJob)

        val secondResult = EndpointSelection(updated, ProbeResult.Ready)
        secondGate.complete(secondResult)
        testScheduler.runCurrent()

        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
        assertEquals(listOf(secondResult), results)
        assertEquals(listOf(true, true, false), checkingStates)
    }

    @Test
    fun synchronousCompletionOnImmediateDispatcherClearsJobAndCheckingState() = runTest(UnconfinedTestDispatcher()) {
        val checkingStates = mutableListOf<Boolean>()
        val results = mutableListOf<EndpointSelection>()
        val expected = EndpointSelection(configured, ProbeResult.Ready)
        val controller = SettingsDiagnosticsController(
            scope = this,
            inspect = { expected },
            onCheckingChanged = { checkingStates += it },
            onResult = { results += it },
            onError = { },
        )

        controller.start(configured)

        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
        assertEquals(listOf(true, false), checkingStates)
        assertEquals(listOf(expected), results)
    }

    @Test
    fun nonCancellationInspectFailureReportsErrorAndResetsChecking() = runTest {
        val checkingStates = mutableListOf<Boolean>()
        val results = mutableListOf<EndpointSelection>()
        var errors = 0
        val controller = SettingsDiagnosticsController(
            scope = this,
            inspect = { error("unexpected probe failure") },
            onCheckingChanged = { checkingStates += it },
            onResult = { results += it },
            onError = { errors++ },
        )

        controller.start(configured)
        testScheduler.runCurrent()

        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
        assertTrue(results.isEmpty())
        assertEquals(1, errors)
        assertEquals(listOf(true, false), checkingStates)
    }

    @Test
    fun reentrantCancelDuringStartCallbackPreventsProbeLaunch() = runTest(UnconfinedTestDispatcher()) {
        var inspectCalls = 0
        lateinit var controller: SettingsDiagnosticsController
        controller = SettingsDiagnosticsController(
            scope = this,
            inspect = {
                inspectCalls++
                EndpointSelection(it, ProbeResult.Ready)
            },
            onCheckingChanged = { checking ->
                if (checking) controller.cancel()
            },
            onResult = { },
            onError = { },
        )

        controller.start(configured)

        assertEquals(0, inspectCalls)
        assertFalse(controller.isChecking)
        assertNull(controller.connectionCheckJob)
    }
}
