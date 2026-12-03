package io.nekohasekai.sagernet.bg.test

import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal enum class ProbeState { OK, LOST, SKIPPED }

internal data class QualityTiming(
    val state: ProbeState,
    val millis: Double? = null,
    val reused: Boolean? = null,
    val failure: String? = null,
) {
    companion object {
        val lost = QualityTiming(ProbeState.LOST)
        val skipped = QualityTiming(ProbeState.SKIPPED)
        fun ok(millis: Double?) = QualityTiming(ProbeState.OK, millis)
    }
}

internal data class DownloadProbe(val state: ProbeState, val bytes: Int, val stalled: Boolean)
internal data class GatewayProbe(val status: String, val restricted: Boolean = false)
internal data class QualityReport(
    val score: Int?,
    val details: String,
    val gatewayWarning: Boolean = false,
    val deepVerified: Boolean = false,
    val severe: Boolean = false,
    val bytes: Long = 0,
    val status: String = "завершено",
)

internal object ConnectionQuality {
    const val IDLE_REQUESTS = 10
    const val DOWNLOADS = 3
    const val STREAM_BYTES = 64 * 1024
    const val VERSION = 23

    fun evaluate(
        cold: QualityTiming,
        tab: QualityTiming,
        idle: List<QualityTiming>,
        loaded: QualityTiming,
        downloads: List<DownloadProbe>,
        gateway: GatewayProbe,
    ): QualityReport {
        val controls = (listOf(cold, tab, loaded) + idle).filter { it.state != ProbeState.SKIPPED }
        val attempts = controls + downloads.filter { it.state != ProbeState.SKIPPED }
            .map { QualityTiming(it.state) }
        val losses = attempts.count { it.state == ProbeState.LOST }
        val delivery = if (attempts.isEmpty()) 0.0 else 35.0 * (attempts.size - losses) / attempts.size
        val successful = idle.mapNotNull { it.millis }
        val floor = if (successful.size >= 10) percentile(successful, 0.10) else successful.minOrNull()
        val median = percentile(successful, 0.50)
        val p95 = percentile(successful, 0.95)
        val jitter = percentile(idle.zipWithNext().mapNotNull { (first, second) ->
            val before = first.millis
            val after = second.millis
            if (before == null || after == null || second.reused == false) null else abs(before - after)
        }, 0.50)

        val loadDelta = excess(loaded.millis, floor)
        val loadPoints = linear(loadDelta, 30.0, 500.0, 18.0)
        val idlePoints = linear(excess(p95, floor), 15.0, 180.0, 7.0)
        val jitterPoints = linear(jitter, 6.0, 100.0, 20.0)
        val navigation = linear(excess(tab.millis, floor), 45.0, 600.0, 13.0) +
            linear(excess(cold.millis, floor), 150.0, 1400.0, 7.0)
        val score = if (successful.isEmpty() || attempts.none { it.state == ProbeState.OK }) null
            else (delivery + loadPoints + idlePoints + jitterPoints + navigation).roundToInt().coerceIn(1, 100)
        val received = downloads.sumOf { it.bytes }
        val streamStatus = when {
            downloads.any { it.stalled } -> "STALL"
            downloads.any { it.state == ProbeState.LOST } -> "Сбой передачи"
            downloads.all { it.state == ProbeState.OK } -> "OK"
            else -> "не измерен"
        }
        val newConnections = idle.count { it.reused == false }
        val details = listOfNotNull(
            "Транспорт · предварительно",
            "RTT: ${successful.size}/${idle.size} · база ${number(floor)} мс · p50 ${number(median)} мс · p95 ${number(p95)} мс",
            "Диапазон RTT: ${number(successful.minOrNull())}–${number(successful.maxOrNull())} мс".takeIf { successful.size in 1..9 },
            "Новые соединения в серии: $newConnections".takeIf { newConnections > 0 },
            if (loaded.millis == null) "Нагрузка не измерена" else "Loaded RTT: ${number(loaded.millis)} мс (+${number(loadDelta)} мс)",
            "Вкладка: ${number(tab.millis)} мс · холодное открытие: ${number(cold.millis)} мс",
            "Jitter: ${number(jitter)} мс · неудачные попытки: $losses/${attempts.size}",
            controls.mapNotNull { it.failure }.groupingBy { it }.eachCount().entries
                .joinToString { "${it.key} ×${it.value}" }.takeIf { it.isNotEmpty() },
            "Stream: $streamStatus · ${received / 1024}/${downloads.size * STREAM_BYTES / 1024} КиБ · Gateway: ${gateway.status}",
            "Недостаточно измерений для оценки".takeIf { score == null },
        )
        return QualityReport(score, details.joinToString("\n"), gateway.restricted)
    }

    internal fun percentile(values: List<Double>, fraction: Double): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        return sorted[(ceil(sorted.size * fraction).toInt() - 1).coerceIn(sorted.indices)]
    }

    private fun excess(value: Double?, floor: Double?): Double? =
        if (value == null || floor == null) null else (value - floor).coerceAtLeast(0.0)

    private fun linear(value: Double?, best: Double, worst: Double, points: Double): Double =
        value?.let { points * ((worst - it) / (worst - best)).coerceIn(0.0, 1.0) } ?: 0.0

    private fun number(value: Double?): String =
        value?.let { String.format(Locale.getDefault(), "%.1f", it) } ?: "—"
}
