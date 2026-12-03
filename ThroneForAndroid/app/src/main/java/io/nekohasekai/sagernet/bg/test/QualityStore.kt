package io.nekohasekai.sagernet.bg.test

import android.util.AtomicFile
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.app
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random

/** The test engine is the only writer. Reading the final file is safe across processes. */
internal object QualityStore {
    const val QUEUED = "в очереди"
    const val PREPARING = "запуск"
    const val MEASURING = "измерение"
    const val DONE = "завершено"
    const val PAUSED = "пауза"
    const val CANCELLED = "отменено"
    const val NETWORK = "сеть сменилась"
    const val NOT_STARTED = "не стартовал"
    const val REVISED = "изменён или удалён"
    const val BUDGET = "лимит серии"
    private const val WEEK = 7 * 24 * 60 * 60 * 1000L
    private const val MAX_ROWS = 1200
    private val activeStates = setOf(QUEUED, PREPARING, MEASURING)

    data class Entry(val id: Long, val revision: String, var status: String = QUEUED, var attempts: Int = 0)
    data class Sweep(
        val id: String, val seed: Long, val deep: Boolean, val endpoint: String, val maxBytes: Long,
        val items: MutableList<Entry>, var used: Long = 0L, var status: String = QUEUED,
        var completedMs: Long = 0L, var timedProfiles: Int = 0,
    ) {
        val limit: Long get() = if (deep) 4 * 1024 * 1024L else 256 * 1024L
        val finished: Int get() = items.count { it.status !in activeStates }
        val unfinished: Boolean get() = finished < items.size && status != CANCELLED
        val etaMinutes: Long get() {
            val perProfile = if (timedProfiles == 0) (if (deep) 105_000L else 20_000L) else completedMs / timedProfiles
            return ((items.size - finished) * (perProfile + 350) + 59_999) / 60_000
        }

        fun restorePending() {
            items.filter { it.status == PREPARING || it.status == MEASURING }.forEach { it.status = QUEUED }
            status = QUEUED
        }

        fun start(entry: Entry) {
            check(entry.status == QUEUED && used + limit <= maxBytes)
            entry.status = PREPARING
            used += limit
        }

        fun settle(entry: Entry, bytes: Long) {
            if (entry.status == PREPARING || entry.status == MEASURING) used -= limit - bytes.coerceIn(0L, limit)
        }

        fun progress() = "$status · $finished/${items.size} · ${items.size - finished} осталось · ${used / 1024} КиБ · ≈ $etaMinutes мин"

        fun toJson() = JSONObject().put("id", id).put("seed", seed)
            .put("deep", deep).put("endpoint", endpoint).put("limit", maxBytes)
            .put("used", used).put("status", status).put("completedMs", completedMs).put("timedProfiles", timedProfiles)
            .put("items", JSONArray(items.map {
                JSONObject().put("id", it.id).put("rev", it.revision).put("status", it.status).put("tries", it.attempts)
            }))
    }

    data class Summary(
        val latest: Int?,
        val reference: Int?,
        val count: Int,
        val min: Int?,
        val max: Int?,
        val ageHours: Long?,
        val severe: Boolean,
        val details: String,
        val transport: Int?,
    )

    private val file get() = File(app.filesDir, "quality-23.json")
    private var modified = -1L
    private var size = -1L
    private var cached = JSONObject()

    @Synchronized
    private fun read(): JSONObject {
        val disk = file
        val timestamp = disk.lastModified()
        val bytes = disk.length()
        if (timestamp == modified && bytes == size) return cached
        cached = try {
            JSONObject(disk.readText())
        } catch (e: java.io.FileNotFoundException) {
            if (disk.exists()) throw e
            JSONObject()
        }
        modified = timestamp
        size = bytes
        return cached
    }

    fun revision(profile: ProxyEntity): String = MessageDigest.getInstance("SHA-256")
        .digest("${profile.type}\u0000${profile.outboundJson}".encodeToByteArray()).joinToString("") { "%02x".format(it) }

    fun create(profiles: List<ProxyEntity>, deep: Boolean, endpoint: String): Sweep {
        val seed = Random.Default.nextLong()
        val entries = profiles.map { Entry(it.id, revision(it)) }.shuffled(Random(seed)).toMutableList()
        val limit = if (deep) 4 * 1024 * 1024L else 256 * 1024L
        return Sweep(UUID.randomUUID().toString(), seed, deep, endpoint, entries.size * limit, entries)
    }

    fun load(): Sweep? = read().optJSONObject("queue")?.let(::decodeSweep)

    fun decodeSweep(json: JSONObject): Sweep =
        Sweep(
            json.getString("id"), json.getLong("seed"), json.getBoolean("deep"), json.getString("endpoint"),
            json.getLong("limit"), json.getJSONArray("items").objects().map {
                Entry(it.getLong("id"), it.getString("rev"), it.getString("status"), it.optInt("tries"))
            }.toMutableList(), json.getLong("used"), json.getString("status"),
            json.optLong("completedMs"), json.optInt("timedProfiles"),
        )

    @Synchronized
    fun save(sweep: Sweep, entry: Entry? = null, report: QualityReport? = null, context: String = "") {
        val root = JSONObject(read().toString())
        root.put("queue", sweep.toJson())
        if (entry != null && report != null) {
            val now = System.currentTimeMillis()
            val records = root.optJSONArray("results").objects().filter {
                now - it.getLong("date") <= WEEK * 2
            }.filterNot { it.getLong("id") == entry.id && it.getString("run") == sweep.id }
            val row = JSONObject().put("id", entry.id).put("rev", entry.revision).put("date", now)
                .put("run", sweep.id).put("context", context).put("version", ConnectionQuality.VERSION)
                .put("score", report.score ?: JSONObject.NULL).put("verified", report.deepVerified)
                .put("severe", report.severe).put("details", report.details.take(24_000))
            root.put("results", JSONArray((records + row).takeLast(MAX_ROWS)))
        }
        val target = AtomicFile(file)
        val output = target.startWrite()
        try {
            output.write(root.toString().encodeToByteArray())
            target.finishWrite(output)
            modified = -1L
        } catch (e: Exception) {
            target.failWrite(output)
            throw e
        }
    }

    fun summary(profile: ProxyEntity): Summary? {
        val context = QualityEnvironment.networkContext(app, io.nekohasekai.sagernet.database.DataStore.qualityControlUrl)
        val rows = read().optJSONArray("results").objects()
        val revision = revision(profile)
        val now = System.currentTimeMillis()
        val active = rows.filter {
            it.optLong("id") == profile.id && it.optString("rev") == revision &&
                it.optInt("version") == ConnectionQuality.VERSION && now - it.optLong("date") in 0..WEEK
        }
        val latest = active.lastOrNull() ?: return null
        val deep = active.filter { it.optString("context") == context && it.optBoolean("verified") && !it.isNull("score") }
        val newest = deep.lastOrNull()
        val valid = deep.takeLast(5)
        val scores = valid.map { it.getInt("score") }.sorted()
        val median = if (scores.isEmpty()) null else (scores[(scores.size - 1) / 2] + scores[scores.size / 2]) / 2
        val recentSevere = deep.takeLast(2).any { it.optBoolean("severe") } ||
            (latest.optString("context") == context && latest.optBoolean("severe"))
        val transport = active.lastOrNull { !it.optBoolean("verified") && !it.isNull("score") }?.optInt("score")
        val age = newest?.let { (now - it.getLong("date")) / 3_600_000L }
        val details = if (newest != null && newest !== latest) {
            "Последний запуск\\n${latest.getString("details")}\\n\\nПоследний подтверждённый\\n${newest.getString("details")}"
        } else latest.getString("details")
        return Summary(newest?.getInt("score"), median, scores.size, scores.firstOrNull(), scores.lastOrNull(),
            age, recentSevere, details, transport)
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)
}
