package io.nekohasekai.sagernet.bg.test

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** One control session over the same authenticated loopback proxy as the transport probes. */
internal class QualityStream(
    private val client: OkHttpClient,
    private val endpoint: HttpUrl,
    private val deep: Boolean,
    private val seed: Long,
    private val remainingBytes: Long,
    private val baseRttMs: Double?,
    private val idlePoints: Double,
    private val openingPoints: Double?,
    private val controlPing: () -> Double?,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Outcome(val result: QualityTrace.Result?, val bytes: Long, val details: String, val severe: Boolean)
    private data class Pending(val sent: Long, @Volatile var ack: Long? = null, @Volatile var applied: Long? = null)

    private val closed = AtomicBoolean()
    private val used = AtomicLong()
    val bytes: Long get() = used.get()
    private val arrivals = Collections.synchronizedList(mutableListOf<QualityTrace.Arrival>())
    private val entries = Collections.synchronizedList(mutableListOf<String>())
    private val commands = ConcurrentHashMap<String, Pending>()
    private val dataSeenAt = AtomicLong(Long.MIN_VALUE)
    private val wsOpen = AtomicReference<WebSocket?>()
    private val stateRtt = Collections.synchronizedList(mutableListOf<Double>())
    private var start = 0L
    private val duration = if (deep) 90_000L else 16_000L

    fun cancel() {
        closed.set(true)
        client.dispatcher.cancelAll()
        wsOpen.getAndSet(null)?.cancel()
    }

    suspend fun observe(): Outcome = coroutineScope {
        val caps = getJson(path("capabilities"), 1024)
        if (caps.optInt("version") != QualityTrace.VERSION ||
            !caps.optBoolean("sse") || !caps.optBoolean("wss") || !caps.optBoolean("journal")
        ) throw IOException("Возможности контрольной точки не совпадают")
        val create = JSONObject().put("mode", if (deep) "deep" else "quick").toString()
        val id = getJson(path("sessions"), 1024, create).getString("id")
        if (!id.matches(Regex("[A-Za-z0-9_-]{24,64}"))) throw IOException("Некорректный идентификатор сессии")
        val session = path("sessions", id)
        start = now()
        val sse = launch(Dispatchers.IO) { readEvents(session) }
        val command = launch(Dispatchers.IO) { sendCommands(session) }
        val load = launch(Dispatchers.IO) {
            if (deep && caps.optBoolean("load")) {
                delayUntil(40_000)
                loadWindow(session)
                delayUntil(54_000)
                loadWindow(session)
            }
        }
        try {
            delayUntil(duration)
            val journal = getJson(session.path("journal"), if (deep) 24_576 else 8192)
            val expected = journal.getJSONArray("events").let { data ->
                List(data.length().coerceAtMost(90)) { i ->
                    val item = data.getJSONObject(i)
                    QualityTrace.Event(item.getLong("seq"), item.getLong("serverMs"))
                }
            }
            val server = journal.getJSONArray("commands").let { data ->
                (0 until data.length().coerceAtMost(128)).map { data.getJSONObject(it) }
                    .associateBy { it.getString("nonce") }
            }
            val traceCommands = commands.entries.sortedBy { it.value.sent }.map { (nonce, local) ->
                val observed = server[nonce]
                QualityTrace.Command(nonce, local.sent, local.ack, local.applied, observed != null,
                    observed?.optBoolean("stateSent") == true)
            }
            val arrivalSnapshot = synchronized(arrivals) { arrivals.toList() }
            val loaded = synchronized(stateRtt) { ConnectionQuality.percentile(stateRtt, 0.50) }
            val loadedPoints = if (loaded == null || baseRttMs == null) null
                else 15.0 * (1 - ((loaded - baseRttMs - 30.0) / 470.0).coerceIn(0.0, 1.0))
            val firstUseful = arrivalSnapshot.minOfOrNull { it.clientMs }
            val firstPoints = firstUseful?.let {
                (openingPoints ?: 0.0) / 2 + 5.0 * (1 - ((it - 1_000.0) / 4_000.0).coerceIn(0.0, 1.0))
            }
            val trace = QualityTrace.evaluate(expected, arrivalSnapshot, traceCommands, baseRttMs, duration,
                journal.optBoolean("complete"), loadedPoints, idlePoints, firstPoints)
            val details = describe(trace, firstUseful, loaded)
            Outcome(trace, used.get(), details, trace.gaps.any {
                it.durationMs >= 5000 && it.direction != QualityTrace.Direction.UNKNOWN
            })
        } finally {
            cancel()
            listOf(sse, command, load).forEach { it.cancel() }
            listOf(sse, command, load).joinAll()
        }
    }

    private fun readEvents(session: HttpUrl) {
        val seen = mutableSetOf<Long>()
        var cursor = 0L
        var reconnect = 0
        while (!closed.get() && elapsed() < duration && reconnect < 8) {
            val request = Request.Builder().url(session.path("events"))
                .header("Accept", "text/event-stream").header("Accept-Encoding", "identity")
                .apply { if (reconnect > 0) header("Last-Event-ID", cursor.toString()) }.build()
            try {
                client.newCall(request).execute().use { response ->
                    requireSuccess(response)
                    val source = response.body?.source() ?: throw IOException("Пустой SSE")
                    var data: String? = null
                    while (!closed.get() && elapsed() < duration) {
                        val line = source.readUtf8LineStrict(1024)
                        requireBudget(line.encodeToByteArray().size + 1L)
                        if (line.startsWith("data: ")) data = line.substring(6)
                        if (line.isEmpty() && data != null) {
                            val parsed = JSONObject(data)
                            val seq = parsed.getLong("seq")
                            if (seq !in 1L..90L) throw IOException("Некорректный seq")
                            arrivals.add(QualityTrace.Arrival(seq, elapsed(), parsed.optBoolean("replay")))
                            seen.add(seq)
                            while (cursor + 1 in seen) cursor++
                            data = null
                        }
                    }
                }
            } catch (_: EOFException) {
                if (elapsed() < duration - 1000) entries.add("${elapsed()} мс · SSE закрыт · seq $cursor")
                else return
            } catch (e: Exception) {
                if (elapsed() >= duration) return
                entries.add("${elapsed()} мс · SSE · ${e.message?.take(160) ?: "ошибка"}")
            }
            if (elapsed() >= duration || used.get() >= remainingBytes) return
            reconnect++
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private suspend fun sendCommands(session: HttpUrl) {
        val random = Random(seed)
        var attempt = 0
        var socket: WebSocket? = null
        var nextSocket = 0L
        try {
            while (!closed.get() && elapsed() < duration - 1800) {
                val at = elapsed()
                if (deep && at in 65_000L..72_999L) delayUntil(73_000)
                if (deep && elapsed() in 79_000L..86_999L) delayUntil(87_000)
                if (wsOpen.get() == null && elapsed() >= nextSocket) {
                    socket?.cancel()
                    socket = connect(session)
                    nextSocket = elapsed() + 1500
                    delay(200)
                }
                val live = wsOpen.get()
                if (live != null) {
                    val nonce = (++attempt).toString()
                    val payload = JSONObject().put("kind", "command").put("nonce", nonce)
                        .put("payload", "q".repeat(if (deep && attempt % 3 == 0) 2048 else 8)).toString()
                    requireBudget(payload.encodeToByteArray().size.toLong())
                    val pending = Pending(elapsed())
                    commands[nonce] = pending
                    if (!live.send(payload)) entries.add("${elapsed()} мс · команда $nonce не отправлена")
                    if (deep && attempt % 5 == 0) delay(100) else delay(random.nextLong(1000, 3001))
                } else delay(300)
            }
        } catch (e: IOException) {
            entries.add("${elapsed()} мс · ${e.message}")
        } finally {
            socket?.close(1000, null)
        }
    }

    private fun connect(session: HttpUrl): WebSocket = client.newWebSocket(
        Request.Builder().url(session.path("ws")).build(),
        object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) {
                    webSocket.cancel()
                    return
                }
                wsOpen.getAndSet(webSocket)?.takeIf { it !== webSocket }?.cancel()
                entries.add("${elapsed()} мс · WSS подключён")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    requireBudget(text.encodeToByteArray().size.toLong())
                    val data = JSONObject(text)
                    val nonce = data.getString("nonce")
                    val item = commands[nonce] ?: return
                    val at = elapsed()
                    when (data.getString("kind")) {
                        "ack" -> if (item.ack == null) item.ack = at
                        "state" -> if (item.applied == null && data.has("state")) {
                            item.applied = at
                            val ack = JSONObject().put("kind", "applied").put("nonce", nonce).toString()
                            requireBudget(ack.encodeToByteArray().size.toLong())
                            webSocket.send(ack)
                        }
                    }
                } catch (_: Exception) {
                    webSocket.cancel()
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                wsOpen.compareAndSet(webSocket, null)
                entries.add("${elapsed()} мс · WSS закрыт ($code)")
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                wsOpen.compareAndSet(webSocket, null)
                val reason = response?.let { "HTTP ${it.code} · ${endpoint.host}" } ?: "разрыв соединения"
                entries.add("${elapsed()} мс · WSS · $reason")
            }
        },
    )

    private suspend fun loadWindow(session: HttpUrl) = coroutineScope {
        // Reserve the maximum body sizes before starting requests.
        val volume = 512 * 1024
        val upload = 24 * 1024
        val url = session.path("load")
        val download = launch(Dispatchers.IO) {
            try {
                requireBudget(volume.toLong())
                val request = Request.Builder().url(url.newBuilder().addQueryParameter("bytes", volume.toString()).build())
                    .header("Accept-Encoding", "identity").build()
                client.newCall(request).execute().use { response ->
                    requireSuccess(response)
                    val source = response.body?.source() ?: return@use
                    val buffer = Buffer()
                    var total = 0L
                    val began = elapsed()
                    while (total < volume) {
                        val count = source.read(buffer, minOf(4096L, volume - total))
                        if (count < 0) break
                        total += count
                        buffer.clear()
                        dataSeenAt.set(now())
                    }
                    entries.add("${began} мс · нагрузка: $total Б за ${elapsed() - began} мс")
                }
            } catch (e: IOException) {
                entries.add("${elapsed()} мс · нагрузка · ${e.message}")
            }
        }
        val uploadJob = launch(Dispatchers.IO) {
            try {
                requireBudget(upload.toLong())
                val request = Request.Builder().url(url).post(ByteArray(upload).toRequestBody()).build()
                client.newCall(request).execute().use(::requireSuccess)
            } catch (e: IOException) {
                entries.add("${elapsed()} мс · отправка · ${e.message}")
            }
        }
        repeat(5) {
            delay(350)
            if (isActive && download.isActive) {
                val began = now()
                val probe = controlPing()
                if (probe != null && dataSeenAt.get() >= began) stateRtt.add(probe)
            }
        }
        uploadJob.join()
        download.join()
    }

    private fun path(vararg segments: String): HttpUrl = endpoint.path("v1", *segments)

    private fun HttpUrl.path(vararg segments: String): HttpUrl = newBuilder().apply {
        segments.forEach { addPathSegment(it) }
    }.build()

    private fun getJson(url: HttpUrl, max: Long, body: String? = null): JSONObject {
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
            if (body != null) {
                requireBudget(body.encodeToByteArray().size.toLong())
                post(body.toRequestBody("application/json".toMediaType()))
            }
        }.build()
        return client.newCall(request).also { it.timeout().timeout(2500, TimeUnit.MILLISECONDS) }.execute().use { response ->
            requireSuccess(response)
            val source = response.body?.source() ?: throw IOException("Пустой ответ · ${url.host}")
            val buffer = Buffer()
            var bytes = 0L
            while (bytes <= max) {
                val count = source.read(buffer, minOf(4096L, max + 1 - bytes))
                if (count < 0) break
                requireBudget(count)
                bytes += count
            }
            if (bytes > max) throw IOException("Размер ответа превышен · ${url.host}")
            JSONObject(buffer.readUtf8())
        }
    }

    private fun requireSuccess(response: Response) {
        if (!response.isSuccessful) throw IOException("HTTP ${response.code} · ${endpoint.host}")
    }

    private fun requireBudget(bytes: Long) {
        while (true) {
            val previous = used.get()
            if (previous + bytes > remainingBytes) throw IOException("Лимит прикладного трафика")
            if (used.compareAndSet(previous, previous + bytes)) return
        }
    }

    private suspend fun delayUntil(at: Long) = delay((at - elapsed()).coerceAtLeast(0))
    private fun elapsed() = now() - start

    private fun describe(trace: QualityTrace.Result, first: Long?, loaded: Double?): String = buildString {
        appendLine("Контрольная точка · ${endpoint.host} · ${duration / 1000} с · до ${used.get()} Б")
        appendLine("Первое обновление · ${first?.let { "$it мс" } ?: "—"}")
        appendLine(if (loaded == null) "Нагрузка не измерена" else "Loaded RTT: ${loaded.toInt()} мс · ${stateRtt.size} проб")
        appendLine("Своевременная доставка: ${trace.deliveryPoints ?: "—"}/40 · непрерывность: ${trace.continuityPoints ?: "—"}/20")
        for (gap in trace.gaps) appendLine("${gap.fromMs} мс · пауза ${gap.durationMs} мс · ${direction(gap.direction)} · " +
            if (gap.recovered) "восстановлено" else "нет восстановления")
        for (update in trace.events + trace.commands) {
            val event = update in trace.events
            val channel = if (event) "seq" else "nonce"
            val ack = if (event) "" else commands[update.id]?.ack?.let { " · ACK $it мс" } ?: " · без ACK"
            val status = when (update.delivery) {
                QualityTrace.Delivery.ON_TIME -> "вовремя"
                QualityTrace.Delivery.LATE -> "поздно"
                QualityTrace.Delivery.REPLAYED -> "восполнено"
                QualityTrace.Delivery.MISSING -> "потеря"
            }
            appendLine("${update.expectedMs} мс · $channel ${update.id}$ack · ${update.appliedMs?.let { "$it мс" } ?: "—"} · $status")
        }
        for (duplicate in trace.duplicateEvents) appendLine("${duplicate.clientMs} мс · повтор seq ${duplicate.seq}")
        synchronized(entries) { entries.forEach { appendLine(it) } }
    }

    private fun direction(value: QualityTrace.Direction) = when (value) {
        QualityTrace.Direction.DOWNSTREAM -> "сервер → телефон"
        QualityTrace.Direction.UPSTREAM -> "телефон → сервер"
        QualityTrace.Direction.UNKNOWN -> "направление неизвестно"
    }
}
