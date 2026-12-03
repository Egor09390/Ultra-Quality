package io.nekohasekai.sagernet.bg.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class Quality23RegressionTest {
    @Test fun anIsolatedLostControlDoesNotCostTwentyPoints() {
        val idle = List(ConnectionQuality.IDLE_REQUESTS) { QualityTiming.ok(240.0) }.toMutableList()
        val baseline = score(idle)
        idle[idle.lastIndex / 2] = QualityTiming.lost
        val withLoss = score(idle)
        assertTrue(withLoss < baseline)
        assertTrue(baseline - withLoss < 10)
    }

    @Test fun unloadedRequestIsNotReportedAsLoadedAndGatewayStatusKeepsItsAddress() = runBlocking(Dispatchers.IO) {
        MockWebServer().use { server ->
            configure(server)
            val result = sample(server)
            assertTrue(result.details, result.details.contains("Нагрузка не измерена"))
            assertTrue(result.details, result.details.contains("HTTP 429"))
            assertTrue(result.details, result.details.contains("test.invalid"))
            assertFalse(result.details, result.details.contains("ASN"))
        }
    }

    @Test fun successfulProbeOverReopenedConnectionStillRetainsItsRtt() = runBlocking(Dispatchers.IO) {
        MockWebServer().use { server ->
            configure(server, closeVisits = true)
            val result = sample(server)
            assertTrue(result.details, result.details.contains("Новые соединения в серии: ${ConnectionQuality.IDLE_REQUESTS}"))
            assertTrue(result.details, result.details.contains("RTT: ${ConnectionQuality.IDLE_REQUESTS}/${ConnectionQuality.IDLE_REQUESTS}"))
        }
    }

    private fun score(idle: List<QualityTiming>): Int = ConnectionQuality.evaluate(
        QualityTiming.ok(260.0),
        QualityTiming.ok(255.0),
        idle,
        QualityTiming.ok(255.0),
        List(ConnectionQuality.DOWNLOADS) { DownloadProbe(ProbeState.OK, ConnectionQuality.STREAM_BYTES, false) },
        GatewayProbe("OK"),
    ).score!!

    private fun configure(server: MockWebServer, closeVisits: Boolean = false) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (URI(request.requestLine.split(" ")[1]).path) {
                "/visit" -> MockResponse().setResponseCode(204).apply {
                    if (closeVisits) {
                        setHeader("Connection", "close")
                        setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
                    }
                }
                "/tab" -> MockResponse().setResponseCode(204)
                "/stream" -> MockResponse().setBody(Buffer().write(ByteArray(ConnectionQuality.STREAM_BYTES)))
                "/gateway" -> MockResponse().setResponseCode(429)
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    private suspend fun sample(server: MockWebServer) = QualitySampler(
        server.port, "quality", "test",
        gatewayUrl = "http://test.invalid/gateway",
        cloudflareUrl = "http://test.invalid/visit",
        tabUrl = "http://test.invalid/tab",
        downloadUrl = "http://test.invalid/stream",
    ).measure()
}
