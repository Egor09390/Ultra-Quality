package io.nekohasekai.sagernet.bg.test

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QualityTraceTest {
    private val expected = (0L..74L).map { QualityTrace.Event(it + 1, it * 1000) }
    private val commands = (1L..27L).map {
        QualityTrace.Command(it.toString(), it * 2600, it * 2600 + 240, it * 2600 + 250, true, true)
    }

    @Test fun stableLongRouteHasTightDistributionAcrossTwentyRuns() {
        val scores = (0..19).map { seed ->
            val clean = report(arrivals(seed))
            assertTrue(clean.gaps.isEmpty())
            clean.score!!
        }.sorted()
        assertTrue(scores[17] - scores[1] <= 5)
    }

    @Test fun twentyInjectedBreaksAreVisibleImmediatelyAndCapped() {
        for (seed in 0..19) {
            val delay = 5000L + seed * 263
            val received = arrivals(seed).map {
                if (it.clientMs in 19_000L..(19_400 + delay)) it.copy(clientMs = 19_400 + delay + it.seq) else it
            }
            val report = report(received)
            assertTrue(report.gaps.any { it.durationMs >= 5000 && it.recovered })
            assertTrue(report.score!! <= 60)
            assertEquals(report, report(received))
        }
    }

    @Test fun reconnectDoesNotEraseLateDeliveryAndDuplicatesAreVisible() {
        val received = arrivals(0).map {
            if (it.seq == 6L) it.copy(clientMs = 12_000, replayed = true) else it
        }
        val report = report(received + QualityTrace.Arrival(6, 13_000, true))
        assertEquals(QualityTrace.Delivery.REPLAYED, report.events.single { it.id == "6" }.delivery)
        assertEquals(1, report.duplicateEvents.size)
        assertTrue(report.gaps.isEmpty())
    }

    @Test fun isolatedLossIsVisibleWithoutAFalseFreeze() {
        val result = report(arrivals(0).filter { it.seq != 15L })
        assertEquals(QualityTrace.Delivery.MISSING, result.events.single { it.id == "15" }.delivery)
        assertTrue(result.gaps.isEmpty())
    }

    @Test fun unresolvedLossAndUnverifiedEndpointStayDistinct() {
        val received = arrivals(0).filter { it.seq < 68 }
        val report = report(received)
        assertTrue(report.score!! <= 40)
        assertFalse(report.gaps.single().recovered)
        assertNull(report(received, verified = false).score)
    }

    private fun arrivals(seed: Int): List<QualityTrace.Arrival> {
        val random = Random(seed)
        return expected.map { QualityTrace.Arrival(it.seq, it.serverMs + random.nextLong(180, 301)) }
    }

    private fun report(received: List<QualityTrace.Arrival>, verified: Boolean = true) =
        QualityTrace.evaluate(expected, received, commands, 205.0, 90_000, verified, 13.0, 14.0, 9.0)
}
