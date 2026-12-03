package io.nekohasekai.sagernet.bg.test

import kotlin.math.roundToInt

/** All timestamps are elapsed milliseconds in their own clock domain. */
internal object QualityTrace {
    const val VERSION = 1

    enum class Direction { DOWNSTREAM, UPSTREAM, UNKNOWN }
    enum class Delivery { ON_TIME, LATE, REPLAYED, MISSING }

    data class Event(val seq: Long, val serverMs: Long)
    data class Arrival(val seq: Long, val clientMs: Long, val replayed: Boolean = false)
    data class Command(
        val nonce: String,
        val sentMs: Long,
        val acknowledgedMs: Long?,
        val appliedMs: Long?,
        val reachedServer: Boolean,
        val stateSent: Boolean,
    )
    data class Update(
        val id: String,
        val expectedMs: Long,
        val appliedMs: Long?,
        val delivery: Delivery,
        val direction: Direction,
    )
    data class Gap(val fromMs: Long, val untilMs: Long, val recovered: Boolean, val direction: Direction) {
        val durationMs get() = untilMs - fromMs
    }
    data class Result(
        val score: Int?,
        val events: List<Update>,
        val commands: List<Update>,
        val gaps: List<Gap>,
        val duplicateEvents: List<Arrival>,
        val deliveryPoints: Int?,
        val continuityPoints: Int?,
    )

    fun evaluate(
        expected: List<Event>,
        arrivals: List<Arrival>,
        commands: List<Command>,
        baseRttMs: Double?,
        endMs: Long,
        serverJournalVerified: Boolean,
        loadPoints: Double?,
        idlePoints: Double,
        openingPoints: Double?,
    ): Result {
        val earliest = arrivals.groupBy { it.seq }.mapValues { (_, copies) -> copies.minBy { it.clientMs } }
        val duplicates = arrivals.filter { earliest[it.seq] !== it }
        val anchor = expected.firstNotNullOfOrNull { event ->
            earliest[event.seq]?.takeUnless { it.replayed }?.let { event to it }
        }
        val onTimeMs = maxOf(1000L, ((baseRttMs ?: 0.0) * 2).toLong())
        val freezeMs = maxOf(3000L, ((baseRttMs ?: 0.0) * 4).toLong())
        val updates = expected.mapNotNull { event ->
            val (anchorEvent, anchorArrival) = anchor ?: return@mapNotNull null
            val projected = anchorArrival.clientMs + (event.serverMs - anchorEvent.serverMs)
            if (projected > endMs) return@mapNotNull null
            val arrival = earliest[event.seq]
            val elapsed = arrival?.let { it.clientMs - projected }
            Update(
                event.seq.toString(),
                projected,
                arrival?.clientMs,
                delivery(elapsed, onTimeMs, arrival?.replayed == true),
                if (serverJournalVerified) Direction.DOWNSTREAM else Direction.UNKNOWN,
            )
        }
        val commandUpdates = commands.map { command ->
            val direction = when {
                !serverJournalVerified -> Direction.UNKNOWN
                !command.reachedServer -> Direction.UPSTREAM
                command.stateSent -> Direction.DOWNSTREAM
                else -> Direction.UNKNOWN
            }
            Update(
                command.nonce, command.sentMs, command.appliedMs,
                delivery(command.appliedMs?.minus(command.sentMs), onTimeMs, false),
                direction,
            )
        }
        val gaps = (gaps(updates, endMs, freezeMs) +
            gaps(commandUpdates, endMs, freezeMs)).sortedBy { it.fromMs }
        val confirmed = serverJournalVerified && updates.isNotEmpty() && commandUpdates.isNotEmpty() &&
            (updates.any { it.appliedMs != null } || commandUpdates.any { it.appliedMs != null })
        if (!confirmed) return Result(null, updates, commandUpdates, gaps, duplicates, null, null)

        val delivery = 40.0 * minOf(onTimeShare(updates), onTimeShare(commandUpdates))
        val continuity = 20.0 * (1.0 - gaps.sumOf { it.durationMs }.toDouble() / 20_000).coerceIn(0.0, 1.0)
        val cap = when {
            gaps.any { it.direction != Direction.UNKNOWN && !it.recovered && it.durationMs >= 5000L } -> 40
            gaps.any { it.direction != Direction.UNKNOWN && it.durationMs >= 5000L } -> 60
            else -> 100
        }
        val total = delivery + continuity + (loadPoints?.coerceIn(0.0, 15.0) ?: 0.0) +
            idlePoints.coerceIn(0.0, 15.0) + (openingPoints?.coerceIn(0.0, 10.0) ?: 0.0)
        return Result(total.roundToInt().coerceIn(1, cap), updates, commandUpdates, gaps, duplicates,
            delivery.roundToInt(), continuity.roundToInt())
    }

    private fun delivery(elapsed: Long?, limit: Long, replayed: Boolean): Delivery = when {
        elapsed == null -> Delivery.MISSING
        replayed -> Delivery.REPLAYED
        elapsed > limit -> Delivery.LATE
        else -> Delivery.ON_TIME
    }

    private fun onTimeShare(updates: List<Update>) =
        updates.count { it.delivery == Delivery.ON_TIME }.toDouble() / updates.size

    private fun gaps(updates: List<Update>, endMs: Long, limit: Long): List<Gap> {
        val ordered = updates.sortedBy { it.expectedMs }
        val firstLaterArrival = arrayOfNulls<Long>(ordered.size)
        for (i in ordered.indices.reversed()) {
            val next = ordered.getOrNull(i + 1)?.appliedMs
            val later = firstLaterArrival.getOrNull(i + 1)
            firstLaterArrival[i] = listOfNotNull(next, later).minOrNull()
        }
        val gaps = ArrayList<Gap>()
        var outstanding: Gap? = null
        for ((i, update) in ordered.withIndex()) {
            // Applying a later snapshot restores progress, even if the older message never arrives.
            val recoveredAt = listOfNotNull(update.appliedMs, firstLaterArrival[i]).minOrNull()
            val stop = recoveredAt?.coerceAtMost(endMs) ?: endMs
            if (stop - update.expectedMs <= limit) continue
            val previous = outstanding
            if (previous == null || previous.untilMs < update.expectedMs) {
                previous?.let(gaps::add)
                outstanding = Gap(update.expectedMs, stop, recoveredAt != null && recoveredAt <= endMs, update.direction)
            } else {
                val direction = if (previous.direction == update.direction) update.direction else Direction.UNKNOWN
                val recovered = when {
                    stop > previous.untilMs -> recoveredAt != null && recoveredAt <= endMs
                    stop == previous.untilMs -> previous.recovered || recoveredAt != null && recoveredAt <= endMs
                    else -> previous.recovered
                }
                outstanding = previous.copy(untilMs = maxOf(previous.untilMs, stop), recovered = recovered, direction = direction)
            }
        }
        outstanding?.let(gaps::add)
        return gaps
    }
}
