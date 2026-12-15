package com.example.whispertoinput

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class EndpointAvailabilityTest {
    private val settings = AppSettings(model = "whisper-1",
        endpoint = "https://main.example/v1/audio/transcriptions", apiKey = "main-secret",
        fallbackEndpoint = "https://fallback.example/v1/audio/transcriptions", fallbackApiKey = "fallback-secret",
        fallbackModel = "whisper-1", fallbackLanguage = "fr"
    )
    private val servers = mutableListOf<MockWebServer>()
    private val clients = mutableListOf<OkHttpClient>()

    @After fun tearDown() {
        clients.forEach {
            it.dispatcher.cancelAll()
            it.connectionPool.evictAll()
            it.dispatcher.executorService.shutdownNow()
        }
        servers.forEach { it.shutdown() }
    }

    @Test fun manualRefreshChecksBothEvenWhenMainRecovers() = runBlocking {
        val checked = mutableListOf<AppSettings>()
        val selector = selector { checked += it; true }
        assertEquals(settings, selector.inspect(settings, checkBoth = true).selected)
        assertEquals(listOf(settings.endpoint, settings.fallbackEndpoint), checked.map { it.endpoint })
        assertEquals(settings.fallbackApiKey, checked.last().apiKey)
    }

    @Test fun failedMainImmediatelyChecksFallbackWithItsOwnCredential() = runBlocking {
        val checked = mutableListOf<AppSettings>()
        val selector = selector { checked += it; it.endpoint == settings.fallbackEndpoint }
        val selected = selector.inspect(settings).selected!!
        assertEquals(listOf(settings.endpoint, settings.fallbackEndpoint), checked.map { it.endpoint })
        assertEquals("fallback-secret", selected.apiKey)
        assertEquals(settings.fallbackModel, selected.model)
        assertEquals(settings.fallbackLanguage, selected.language)
        assertEquals("", selected.fallbackEndpoint)
    }

    @Test fun recoveredMainWinsOnNextParallelCheck() = runBlocking {
        var mainAvailable = false
        val checked = mutableListOf<String>()
        val selector = selector {
            checked += it.endpoint
            it.endpoint == settings.fallbackEndpoint || mainAvailable
        }
        assertEquals(settings.fallbackEndpoint, selector.inspect(settings).selected!!.endpoint)
        mainAvailable = true
        checked.clear()
        assertEquals(settings.endpoint, selector.inspect(settings).selected!!.endpoint)
        assertEquals(listOf(settings.endpoint, settings.fallbackEndpoint), checked)
    }

    @Test fun neitherAvailableReturnsNoEndpoint() = runBlocking {
        val checked = mutableListOf<String>()
        assertNull(selector { checked += it.endpoint; false }.inspect(settings).selected)
        assertEquals(listOf(settings.endpoint, settings.fallbackEndpoint), checked)
    }

    @Test fun optionalFallbackIsNeverCheckedWhenBlank() = runBlocking {
        var count = 0
        assertNull(selector { count++; false }.inspect(settings.copy(fallbackEndpoint = "")).selected)
        assertEquals(1, count)
    }

    @Test fun probesRunConcurrentlyAndPreferPrimary() = kotlinx.coroutines.test.runTest {
        val started = mutableSetOf<String>()
        val bothStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val selector = EndpointAvailability {
            started += it.endpoint
            if (started.size == 2) bothStarted.complete(Unit)
            bothStarted.await()
            kotlinx.coroutines.delay(3000)
            ProbeResult.Ready
        }
        val before = testScheduler.currentTime
        assertEquals(settings, selector.inspect(settings, checkBoth = true).selected)
        assertEquals(3000L, testScheduler.currentTime - before)
    }

    @Test fun healthyPrimaryDoesNotWaitForDeadFallback() = kotlinx.coroutines.test.runTest {
        var fallbackCancelled = false
        val selector = EndpointAvailability {
            if (it.endpoint == settings.endpoint) ProbeResult.Ready else {
                try { kotlinx.coroutines.awaitCancellation() } finally { fallbackCancelled = true }
            }
        }
        assertEquals(settings, selector.inspect(settings).selected)
        assertTrue(fallbackCancelled)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun cancellingSelectionCancelsBothProbes() = kotlinx.coroutines.test.runTest {
        var cancelled = 0
        val selector = EndpointAvailability {
            try { kotlinx.coroutines.awaitCancellation() } finally { cancelled++ }
        }
        val task = async { selector.inspect(settings) }
        testScheduler.runCurrent()
        task.cancel()
        task.join()
        assertEquals(2, cancelled)
    }

    private fun selector(probe: suspend (AppSettings) -> Boolean) = EndpointAvailability {
        if (probe(it)) ProbeResult.Ready else ProbeResult.Unreachable
    }

    private fun server() = MockWebServer().apply { start(); servers += this }
    private fun client() = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }).proxy(Proxy.NO_PROXY).build().also { clients += it }
    private fun settings(server: MockWebServer) = AppSettings(model = "whisper-1", endpoint = server.url("/prefix/v1/audio/transcriptions")
        .newBuilder().host("gx10").build().toString(), allowInsecure = true)
    private fun models() = MockResponse().setBody("{\"data\":[{\"id\":\"whisper-1\"}]}")

    @Test fun probeUsesModelsWithoutAudioAndPreservesPathPrefix() = runBlocking {
        val server = server()
        server.enqueue(models())
        assertEquals(ProbeResult.Ready, EndpointProbe(client()).check(settings(server)))
        val request = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", request.method)
        assertEquals("/prefix/v1/models", request.path)
        assertEquals(0L, request.bodySize)
        assertNull(request.getHeader("Authorization"))
        assertEquals("close", request.getHeader("Connection"))
    }

    @Test fun defaultProbeClientEnablesRetriesAndSurvivesClosedKeepAliveConnections() = runBlocking {
        val defaultClient = EndpointProbe.newHttpClient()
            .newBuilder().proxy(Proxy.NO_PROXY).build().also { clients += it }
        assertTrue(defaultClient.retryOnConnectionFailure)
        assertFalse(defaultClient.followRedirects)
        assertFalse(defaultClient.followSslRedirects)
        assertEquals(3000, defaultClient.connectTimeoutMillis)
        assertEquals(4000, defaultClient.readTimeoutMillis)
        assertEquals(5000, defaultClient.callTimeoutMillis)
        val server = server()
        server.enqueue(models().setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        server.enqueue(models())
        val target = AppSettings(
            model = "whisper-1",
            endpoint = server.url("/v1/audio/transcriptions").toString(),
            allowInsecure = true,
        )
        val probe = EndpointProbe(defaultClient)
        assertEquals(ProbeResult.Ready, probe.check(target))
        assertEquals(ProbeResult.Ready, probe.check(target))
        assertEquals(2, server.requestCount)
    }

    private fun largeModelsCatalog(targetModel: String?, minBytes: Int): String {
        val sb = StringBuilder(minBytes + 4096)
        sb.append("{\"object\":\"list\",\"data\":[")
        val description = "Multi-provider description with \\\"quotes\\\", slashes /a/b, unicode \\u2014 and metadata. ".repeat(12)
        var index = 0
        while (sb.length < minBytes) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":\"provider/model-")
            sb.append(index)
            sb.append("\",\"created\":1729555200,\"description\":\"")
            sb.append(description)
            sb.append("\",\"pricing\":{\"prompt\":\"0.000003\",\"completion\":\"0.000015\"},\"architecture\":{\"input_modalities\":[\"text\",\"audio\"],\"instruct_type\":null},\"top_provider\":{\"is_moderated\":true,\"nested\":{\"id\":\"whisper-1\"}}}")
            index++
        }
        if (targetModel != null) {
            if (index > 0) sb.append(',')
            sb.append("{\"id\":\"")
            sb.append(targetModel)
            sb.append("\",\"object\":\"model\"}")
        }
        sb.append("]}")
        return sb.toString()
    }

    @Test fun optionalDiscoveryDoesNotBlockDictation() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())
        for (response in listOf(
            MockResponse().setResponseCode(404), MockResponse().setResponseCode(405),
            MockResponse().setBody("{}"), MockResponse().setBody("invalid json"),
            MockResponse().setBody("""{"data":null}"""),
            MockResponse().setBody("""{"data":[{"id":"alias"}]}"""),
        )) {
            server.enqueue(response)
            val result = probe.check(settings(server))
            assertNotEquals(ProbeResult.Ready, result)
            assertTrue(result.permitsTranscription)
            val selection = EndpointAvailability { result }.inspect(settings(server))
            assertEquals(settings(server), selection.selected)
            assertEquals(result, selection.selectedProbe)
            assertFalse(selection.usingFallback)
        }
    }

    @Test fun probeParsesLargeCatalogsAboveSixtyFourKibAndOneMib() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())

        val paddedOver64K = """{"padding":"${"x".repeat(70 * 1024)}","data":[{"id":"whisper-1"}]}"""
        assertTrue(paddedOver64K.toByteArray(Charsets.UTF_8).size > 64 * 1024)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(paddedOver64K))
        assertEquals(ProbeResult.Ready, probe.check(settings(server)))

        val catalogOver1M = largeModelsCatalog(targetModel = "openai/whisper-1", minBytes = 1200 * 1024)
        assertTrue(catalogOver1M.toByteArray(Charsets.UTF_8).size > 1024 * 1024)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(catalogOver1M))
        assertEquals(ProbeResult.Ready, probe.check(settings(server).copy(model = "openai/whisper-1")))
    }

    @Test fun largePrimaryCatalogIsSelectedOverSmallerReadyFallback() = runBlocking {
        val primaryServer = server()
        val fallbackServer = server()
        val primaryCatalog = largeModelsCatalog(targetModel = "openai/whisper-1", minBytes = 1200 * 1024)
        assertTrue(primaryCatalog.toByteArray(Charsets.UTF_8).size > 1024 * 1024)
        primaryServer.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(primaryCatalog))
        fallbackServer.enqueue(models().setHeader("Content-Type", "application/json"))
        val probe = EndpointProbe(client())
        val combined = AppSettings(
            model = "openai/whisper-1",
            endpoint = primaryServer.url("/api/v1/audio/transcriptions").newBuilder().host("primary").build().toString(),
            fallbackEndpoint = fallbackServer.url("/v1/audio/transcriptions").newBuilder().host("fallback").build().toString(),
            fallbackModel = "whisper-1",
            allowInsecure = true,
        )
        val selection = EndpointAvailability(probe::check).inspect(combined, checkBoth = true)
        assertEquals(ProbeResult.Ready, selection.primary)
        assertEquals(ProbeResult.Ready, selection.fallback)
        assertEquals(combined, selection.selected)
        assertFalse(selection.usingFallback)
        assertEquals("/api/v1/models", primaryServer.takeRequest(2, TimeUnit.SECONDS)?.path)
        assertEquals("/v1/models", fallbackServer.takeRequest(2, TimeUnit.SECONDS)?.path)
    }

    @Test fun probeReportsModelMissingInLargeCatalog() = runBlocking {
        val server = server()
        val catalogOver1M = largeModelsCatalog(targetModel = null, minBytes = 1200 * 1024)
        assertTrue(catalogOver1M.toByteArray(Charsets.UTF_8).size > 1024 * 1024)
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(catalogOver1M))
        assertEquals(ProbeResult.ModelMissing("whisper-1"), EndpointProbe(client()).check(settings(server)))
    }

    @Test fun probeHandlesJsonEscapesBomAndNonObjectEntries() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())
        val escapedPayload =
            "\uFEFF{\"meta\":{\"data\":[]},\"data\":[null,42,\"openai/whisper-1\",{\"id\":null},{\"id\":123},{\"id\":\"openai\\/whisper\\u002d1\"}]}"
        server.enqueue(MockResponse().setHeader("Content-Type", "application/json; charset=utf-8").setBody(escapedPayload))
        assertEquals(ProbeResult.Ready, probe.check(settings(server).copy(model = "openai/whisper-1")))

        server.enqueue(MockResponse().setBody("""{"data":[{"id":"whisper-1","id":"other"}]}"""))
        assertEquals(ProbeResult.ModelMissing("whisper-1"), probe.check(settings(server)))

        server.enqueue(MockResponse().setBody("""{"data":[{"id":"other","id":"whisper-1"}]}"""))
        assertEquals(ProbeResult.Ready, probe.check(settings(server)))
    }

    @Test fun probeRejectsMalformedTruncatedTrailingAndDeeplyNestedJson() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())
        val deeplyNested = """{"a":${"[".repeat(100)}${"]".repeat(100)},"data":[{"id":"whisper-1"}]}"""
        for (invalid in listOf(
            """{"data":[{"id":"whisper-1"}""",
            """{"data":[{"id":"whisper-1"}]} trailing""",
            """[{"id":"whisper-1"}]""",
            """{"data":{"id":"whisper-1"}}""",
            deeplyNested,
        )) {
            server.enqueue(MockResponse().setBody(invalid))
            assertEquals(ProbeResult.InvalidResponse, probe.check(settings(server)))
        }
    }

    @Test fun probeEnforcesResponseSizeBoundForFixedAndChunkedBodies() = runBlocking {
        val server = server()
        val exactBody = """{"padding":"${"a".repeat(2048)}","data":[{"id":"whisper-1"}]}"""
        val oversizedBody = """{"padding":"${"a".repeat(2049)}","data":[{"id":"whisper-1"}]}"""
        val limit = exactBody.toByteArray(Charsets.UTF_8).size.toLong()
        assertEquals(limit + 1L, oversizedBody.toByteArray(Charsets.UTF_8).size.toLong())
        val boundedProbe = EndpointProbe(client(), maxResponseBytes = limit)

        server.enqueue(MockResponse().setBody(exactBody))
        assertEquals(ProbeResult.Ready, boundedProbe.check(settings(server)))

        server.enqueue(MockResponse().setChunkedBody(exactBody, 256))
        assertEquals(ProbeResult.Ready, boundedProbe.check(settings(server)))

        server.enqueue(MockResponse().setBody(oversizedBody))
        assertEquals(ProbeResult.InvalidResponse, boundedProbe.check(settings(server)))

        server.enqueue(MockResponse().setChunkedBody(oversizedBody, 256))
        assertEquals(ProbeResult.InvalidResponse, boundedProbe.check(settings(server)))

        server.enqueue(MockResponse().setChunkedBody("$exactBody ", 256))
        assertEquals(ProbeResult.InvalidResponse, boundedProbe.check(settings(server)))

        val defaultProbe = EndpointProbe(client())
        val overDefaultLimit =
            """{"padding":"${"a".repeat(EndpointProbe.MAX_MODELS_RESPONSE_BYTES.toInt())}","data":[{"id":"whisper-1"}]}"""
        server.enqueue(MockResponse().setChunkedBody(overDefaultLimit, 65536))
        assertEquals(ProbeResult.InvalidResponse, defaultProbe.check(settings(server)))
    }

    @Test fun probeSkipsModelDiscoveryForCustomReverseProxyPaths() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())
        for (path in listOf("/custom/transcribe", "/transcribe", "/asr", "/v1/custom-stt")) {
            val customSettings = AppSettings(
                model = "whisper-1",
                endpoint = server.url(path).newBuilder().host("gx10").build().toString(),
                allowInsecure = true,
            )
            assertEquals(ProbeResult.DiscoverySkipped, probe.check(customSettings))
            val selection = EndpointAvailability(probe::check).inspect(customSettings, checkBoth = true)
            assertEquals(customSettings, selection.selected)
            assertEquals(ProbeResult.DiscoverySkipped, selection.primary)
            assertEquals(ProbeResult.DiscoverySkipped, selection.selectedProbe)
            assertFalse(selection.usingFallback)
        }
        assertEquals(0, server.requestCount)

        // Policy violations on custom paths are still rejected before skipping discovery.
        val insecureWithKey = AppSettings(
            model = "whisper-1",
            endpoint = server.url("/custom/transcribe").newBuilder().host("gx10").build().toString(),
            apiKey = "secret",
            allowInsecure = true,
        )
        assertEquals(ProbeResult.InvalidEndpoint, probe.check(insecureWithKey))
        assertEquals(
            ProbeResult.InvalidEndpoint,
            probe.check(insecureWithKey.copy(apiKey = "", allowInsecure = false)),
        )
        assertEquals(0, server.requestCount)
    }

    @Test fun selectionPrefersVerifiedThenUnverifiedEndpoints() = runBlocking {
        for (result in listOf(ProbeResult.HttpError(404), ProbeResult.HttpError(405),
            ProbeResult.InvalidResponse, ProbeResult.ModelMissing("alias"), ProbeResult.DiscoverySkipped)) {
            for (fallback in listOf(ProbeResult.Ready, ProbeResult.Timeout, result)) {
                val selection = EndpointAvailability {
                    if (it.endpoint == settings.endpoint) result else fallback
                }.inspect(settings)
                assertEquals(if (fallback == ProbeResult.Ready) settings.fallbackEndpoint else settings.endpoint,
                    selection.selected?.endpoint)
                assertEquals(if (fallback == ProbeResult.Ready) fallback else result, selection.selectedProbe)
            }
            val selection = EndpointAvailability {
                if (it.endpoint == settings.endpoint) ProbeResult.Unreachable else result
            }.inspect(settings)
            assertEquals(settings.fallbackEndpoint, selection.selected?.endpoint)
            assertEquals(settings.fallbackApiKey, selection.selected?.apiKey)
        }
        for (failure in listOf(ProbeResult.HttpError(401), ProbeResult.HttpError(403),
            ProbeResult.HttpError(302), ProbeResult.HttpError(503), ProbeResult.InvalidEndpoint,
            ProbeResult.Unreachable, ProbeResult.Timeout)) {
            assertFalse(failure.permitsTranscription)
            assertNull(EndpointAvailability { failure }.inspect(settings).selected)
        }
    }

    @Test fun probeReportsHttpModelAndProtocolFailuresSeparately() = runBlocking {
        val server = server()
        val probe = EndpointProbe(client())
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(ProbeResult.HttpError(401), probe.check(settings(server)))
        server.enqueue(MockResponse().setBody("{\"data\":[]}"))
        assertEquals(ProbeResult.ModelMissing("whisper-1"), probe.check(settings(server)))
        server.enqueue(MockResponse().setBody("invalid json"))
        assertEquals(ProbeResult.InvalidResponse, probe.check(settings(server)))
        val target = settings(server)
        server.shutdown()
        assertEquals(ProbeResult.Unreachable, probe.check(target))
    }

    @Test fun probeDistinguishesHeaderAndBodyTimeouts() = runBlocking {
        val server = server()
        val client = client().newBuilder().readTimeout(150, TimeUnit.MILLISECONDS)
            .build().also { clients += it }
        val probe = EndpointProbe(client)
        server.enqueue(models().setHeadersDelay(500, TimeUnit.MILLISECONDS))
        assertEquals(ProbeResult.Timeout, probe.check(settings(server)))
        server.enqueue(models().setBodyDelay(500, TimeUnit.MILLISECONDS))
        assertEquals(ProbeResult.Timeout, probe.check(settings(server)))
        assertEquals(2, server.requestCount)
    }

    @Test fun overallCallTimeoutIsReportedAsTimeout() = runBlocking {
        val server = server()
        server.enqueue(models().setHeadersDelay(500, TimeUnit.MILLISECONDS))
        val client = client().newBuilder().callTimeout(150, TimeUnit.MILLISECONDS)
            .build().also { clients += it }
        assertEquals(ProbeResult.Timeout, EndpointProbe(client).check(settings(server)))
        assertEquals(1, server.requestCount)
    }

    @Test fun probeRefusesRedirectAndInsecureCredentials() = runBlocking {
        val server = server()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/leak")))
        val probe = EndpointProbe(client())
        assertEquals(ProbeResult.HttpError(302), probe.check(settings(server)))
        assertEquals(ProbeResult.InvalidEndpoint, probe.check(settings(server).copy(apiKey = "secret")))
        assertEquals(1, server.requestCount)
    }

    @Test fun cancellationCancelsProbeCall() = runBlocking {
        val server = server()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = AtomicReference<Call>()
        val started = CountDownLatch(1)
        val client = client().newBuilder().eventListener(object : EventListener() {
            override fun callStart(value: Call) { call.set(value); started.countDown() }
        }).build().also { clients += it }
        val task = async(Dispatchers.IO) { EndpointProbe(client).check(settings(server)) }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        task.cancel()
        try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertTrue(call.get().isCanceled())
    }

    @Test fun cancellationDuringStreamingBodyCancelsProbeCall() = runBlocking {
        val server = server()
        server.enqueue(
            MockResponse()
                .setBody("""{"padding":"${"x".repeat(128 * 1024)}","data":[{"id":"whisper-1"}]}""")
                .setBodyDelay(5, TimeUnit.SECONDS)
        )
        val call = AtomicReference<Call>()
        val headersReceived = CountDownLatch(1)
        val client = client().newBuilder().eventListener(object : EventListener() {
            override fun responseHeadersEnd(value: Call, response: Response) {
                call.set(value)
                headersReceived.countDown()
            }
        }).build().also { clients += it }
        val task = async(Dispatchers.IO) { EndpointProbe(client).check(settings(server)) }
        assertTrue(headersReceived.await(2, TimeUnit.SECONDS))
        task.cancel()
        try { task.await(); fail("Cancellation must propagate") } catch (_: CancellationException) { }
        assertTrue(call.get().isCanceled())
    }
}
