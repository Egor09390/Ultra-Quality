package io.nekohasekai.sagernet.bg.test

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QualitySweepTest {
    @Test fun oneHundredEntriesRestoreInTheSameOrderWithoutRepeatingCompletedRows() {
        val entries = (1L..100).reversed().map { QualityStore.Entry(it, "rev-$it") }.toMutableList()
        val limit = 4 * 1024 * 1024L
        val sweep = QualityStore.Sweep("series", 42, true, "https://test.invalid/", 100 * limit, entries)
        val completed = mutableSetOf<Long>()
        for (entry in sweep.items.take(23)) {
            sweep.start(entry)
            entry.status = QualityStore.MEASURING
            sweep.settle(entry, 1000)
            entry.status = QualityStore.DONE
            assertTrue(completed.add(entry.id))
        }
        sweep.start(sweep.items[23])
        sweep.items[23].status = QualityStore.MEASURING
        val restored = QualityStore.decodeSweep(JSONObject(sweep.toJson().toString()))
        restored.restorePending()
        assertEquals(42L, restored.seed)
        assertEquals(23, restored.finished)
        assertEquals(23_000 + limit, restored.used)
        assertEquals(sweep.items.map { it.id to it.revision }, restored.items.map { it.id to it.revision })
        for (entry in restored.items.filter { it.status == QualityStore.QUEUED }) {
            restored.start(entry)
            restored.settle(entry, 1000)
            entry.status = QualityStore.DONE
            assertTrue(completed.add(entry.id))
        }
        assertFalse(restored.unfinished)
        assertEquals(100, completed.size)
        assertTrue(restored.used <= restored.maxBytes)
    }
}
