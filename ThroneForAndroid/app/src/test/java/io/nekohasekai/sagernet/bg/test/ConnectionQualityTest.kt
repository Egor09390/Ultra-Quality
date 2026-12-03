package io.nekohasekai.sagernet.bg.test

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionQualityTest {
    private val idle = List(ConnectionQuality.IDLE_REQUESTS) { QualityTiming.ok(240.0) }
    private val healthy = List(ConnectionQuality.DOWNLOADS) {
        DownloadProbe(ProbeState.OK, ConnectionQuality.STREAM_BYTES, false)
    }

    private fun score(
        cold: QualityTiming = QualityTiming.ok(270.0),
        tab: QualityTiming = QualityTiming.ok(265.0),
        samples: List<QualityTiming> = idle,
        loaded: QualityTiming = QualityTiming.ok(265.0),
        gateway: GatewayProbe = GatewayProbe("OK"),
    ) = ConnectionQuality.evaluate(cold, tab, samples, loaded, healthy, gateway)

    @Test fun healthyLongLineAndGatewayIsolation() {
        assertEquals(100, score().score)
        val report = score(gateway = GatewayProbe("HTTP 429 · control.test", true))
        assertEquals(100, report.score)
        assertTrue(report.gatewayWarning)
        assertFalse(score().gatewayWarning)
    }

    @Test fun missingLoadedPhaseDoesNotEarnLoadedPoints() {
        val report = score(loaded = QualityTiming.skipped)
        assertEquals(82, report.score)
        assertTrue(report.details.contains("Нагрузка не измерена"))
    }

    @Test fun lackOfEvidenceDoesNotBecomeZero() {
        val missed = List(ConnectionQuality.IDLE_REQUESTS) { QualityTiming.lost }
        assertNull(score(cold = QualityTiming.lost, tab = QualityTiming.lost, samples = missed, loaded = QualityTiming.skipped).score)
        assertNull(score(samples = List(ConnectionQuality.IDLE_REQUESTS) { QualityTiming.skipped }).score)
    }

    @Test fun jitterDoesNotJoinSamplesAcrossAGap() {
        val measurements = listOf(QualityTiming.ok(220.0), QualityTiming.lost, QualityTiming.ok(280.0))
        assertTrue(score(samples = measurements).details.contains("Jitter: —"))
    }
}
