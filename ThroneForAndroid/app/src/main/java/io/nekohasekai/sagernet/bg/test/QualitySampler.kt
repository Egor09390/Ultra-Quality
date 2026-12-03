package io.nekohasekai.sagernet.bg.test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One budget and one isolated proxy instance, with separate HTTP pools for the first visit, new tab and downloads. */
internal class QualitySampler(
    port: Int,
    username: String,
    password: String,
    gatewayUrl: String,
    cloudflareUrl: String = "https://cloudflare.com/",
    tabUrl: String = "https://gstatic.com/",
    downloadUrl: String = "https://speed.cloudflare.com/__down?bytes=65536",
    private val dwellMs: Long = 0,
    private val controlUrl: String = "",
    private val deep: Boolean = false,
    private val seed: Long = 0,

) {
    private val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
    private val credential = Credentials.basic(username, password)
    private val baseline = head(cloudflareUrl)
    private val tab = head(tabUrl)
    private val gateway = gatewayUrl.toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
    }?.let { head(it.toString()) }
    private val download = Request.Builder().url(downloadUrl).header("Accept-Encoding", "identity").build()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var cancelled = false
    private var deadline = 0L
    @Volatile private var streaming: QualityStream? = null

    fun cancel() {
        cancelled = true
        activeCalls.forEach { it.cancel() }
        streaming?.cancel()
    }

    suspend fun measure(): QualityReport {
        var acquired: Connection? = null
        val visitClient = newClient { acquired = it }
        val tabClient = newClient()
        val downloadClient = newClient()
        val start = System.nanoTime()
        deadline = start + maxOf(5200, dwellMs + 5000) * NS_PER_MS
        try {
            val cold = latency(visitClient, baseline, 2500)
            var previous = acquired
            val freshTab = latency(tabClient, tab, 1800)
            val idle = ArrayList<QualityTiming>(ConnectionQuality.IDLE_REQUESTS)
            repeat(ConnectionQuality.IDLE_REQUESTS) { index ->
                val probe = if (index > 0 && timeLeft() < 50 * NS_PER_MS) {
                    QualityTiming.skipped
                } else {
                    if (index > 0) delay(if (controlUrl.isNotBlank()) 420 else if (dwellMs > 0) 600 else 50)
                    latency(visitClient, baseline, 1500)
                }
                val reused = previous != null && previous === acquired
                if (probe.state == ProbeState.OK) previous = acquired
                idle += if (probe.state == ProbeState.OK) probe.copy(reused = reused) else probe
            }

            val load = fanOut(visitClient, downloadClient)
            val gatewayResult = gatewayProbe(tabClient)
            val report = ConnectionQuality.evaluate(cold, freshTab, idle, load.timing, load.downloads, gatewayResult)
            val transportBytes = load.downloads.sumOf { it.bytes }.toLong()
            val alive = cold.state == ProbeState.OK || idle.any { it.state == ProbeState.OK }
            val stream = if (alive && controlUrl.isNotBlank()) runStreaming(visitClient, idle, cold, freshTab) else null
            if (alive && controlUrl.isBlank()) {
                delay((dwellMs - (System.nanoTime() - start) / NS_PER_MS).coerceAtLeast(0))
            }
            val measurementNotes = buildList {
                if (stream?.result?.score == null) add("Сквозные обновления не проверены")
                add("Транспорт: ${load.samples} loaded RTT проб с перекрытием по данным")
                add("Замер · ${(System.nanoTime() - start) / NS_PER_MS} мс")
                stream?.details?.let(::add)
            }
            val verifiedScore = stream?.result?.score.takeIf { deep }
            return report.copy(
                score = verifiedScore ?: report.score,
                details = report.details + "\n" + measurementNotes.joinToString("\n"),
                deepVerified = verifiedScore != null,
                severe = stream?.severe == true,
                bytes = transportBytes + (stream?.bytes ?: 0),
            )
        } finally {
            for (client in listOf(visitClient, tabClient, downloadClient)) {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    private suspend fun runStreaming(
        visitClient: OkHttpClient,
        idle: List<QualityTiming>,
        cold: QualityTiming,
        tab: QualityTiming,
    ): QualityStream.Outcome {
        val endpoint = controlUrl.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        } ?: return QualityStream.Outcome(null, 0, "Требуется HTTPS URL контрольной точки", false)
        val client = newClient().newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        val base = ConnectionQuality.percentile(idle.mapNotNull { it.millis }, 0.10)
        val idlePoints = idle.count { it.state == ProbeState.OK } * 15.0 / idle.size
        val opening = if (cold.millis == null || tab.millis == null || base == null) null else
            10.0 * (1.0 - ((maxOf(cold.millis, tab.millis) - base - 90.0) / 1100.0).coerceIn(0.0, 1.0))
        deadline = System.nanoTime() + 110_000L * NS_PER_MS
        val stream = QualityStream(
            client, endpoint, deep, seed,
            (if (deep) 4L * 1024 * 1024 else 256L * 1024) -
                ConnectionQuality.DOWNLOADS * ConnectionQuality.STREAM_BYTES,
            base, idlePoints, opening,
            controlPing = { latency(visitClient, baseline, 1400).millis },
        )
        streaming = stream
        return try {
            if (cancelled) throw CancellationException()
            withTimeoutOrNull(if (deep) 99_000L else 19_800L) { stream.observe() }
                ?: QualityStream.Outcome(null, stream.bytes, "Превышено время контрольной точки", false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            QualityStream.Outcome(null, stream.bytes,
                "Контрольная точка · ${endpoint.host} · ${e.message?.take(160) ?: "ошибка"}", false)
        } finally {
            stream.cancel()
            streaming = null
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private data class LoadResult(
        val timing: QualityTiming,
        val downloads: List<DownloadProbe>,
        val samples: Int,
    )

    private suspend fun fanOut(visitClient: OkHttpClient, downloadClient: OkHttpClient): LoadResult = coroutineScope {
        val firstData = CompletableDeferred<Boolean>()
        val unfinished = AtomicInteger(ConnectionQuality.DOWNLOADS)
        val lastData = AtomicLong(0)
        val streams = List(ConnectionQuality.DOWNLOADS) {
            async(Dispatchers.IO) {
                try {
                    transfer(downloadClient) {
                        lastData.accumulateAndGet(System.nanoTime(), ::maxOf)
                        firstData.complete(true)
                    }
                } finally {
                    if (unfinished.decrementAndGet() == 0) firstData.complete(false)
                }
            }
        }
        val samples = ArrayList<Double>(3)
        if (firstData.await()) {
            repeat(3) {
                if (unfinished.get() == 0 || timeLeft() <= 55 * NS_PER_MS) return@repeat
                delay(55)
                if (unfinished.get() == 0) return@repeat
                val started = System.nanoTime()
                val probe = latency(visitClient, baseline, 1500)
                // Active sockets alone do not establish overlap with application data.
                if (lastData.get() >= started) probe.millis?.let(samples::add)
            }
        }
        val measured = ConnectionQuality.percentile(samples, 0.50)
        LoadResult(measured?.let(QualityTiming::ok) ?: QualityTiming.skipped, streams.awaitAll(), samples.size)
    }

    private fun head(url: String) = Request.Builder().url(url).head().header("Cache-Control", "no-cache").build()

    private fun newClient(acquired: ((Connection?) -> Unit)? = null): OkHttpClient = OkHttpClient.Builder()
        .proxy(proxy)
        .proxyAuthenticator { _, response ->
            if (response.request.header("Proxy-Authorization") != null) null
            else response.request.newBuilder().header("Proxy-Authorization", credential).build()
        }
        .apply {
            if (acquired != null) addNetworkInterceptor { chain ->
                acquired(chain.connection())
                chain.proceed(chain.request())
            }
        }
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    private class BudgetExpired : IOException()

    private fun timeLeft() = deadline - System.nanoTime()

    private fun <T> call(client: OkHttpClient, request: Request, timeout: Long, read: (Response) -> T): T {
        val remaining = timeLeft()
        if (remaining <= 0) throw BudgetExpired()
        val call = client.newCall(request)
        call.timeout().timeout(minOf(remaining, timeout * NS_PER_MS), TimeUnit.NANOSECONDS)
        activeCalls.add(call)
        try {
            if (cancelled) throw CancellationException()
            return call.execute().use(read)
        } catch (e: IOException) {
            if (cancelled) throw CancellationException()
            throw e
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun latency(client: OkHttpClient, request: Request, timeout: Long): QualityTiming {
        val started = System.nanoTime()
        return try {
            call(client, request, timeout) {
                if (it.code in 200..399) QualityTiming.ok((System.nanoTime() - started) / 1e6)
                else QualityTiming.lost.copy(failure = "HTTP ${it.code} · ${request.url.host}")
            }
        } catch (_: BudgetExpired) {
            QualityTiming.skipped
        } catch (_: InterruptedIOException) {
            QualityTiming.lost.copy(failure = "Таймаут · ${request.url.host}")
        } catch (_: IOException) {
            QualityTiming.lost.copy(failure = "Соединение · ${request.url.host}")
        }
    }

    private fun transfer(client: OkHttpClient, firstData: () -> Unit): DownloadProbe {
        var received = 0
        var lastChunk = 0L
        var stalled = false
        return try {
            call(client, download, 3000) { response ->
                val body = response.body
                if (response.code != 200 || body == null ||
                    response.header("Content-Type").orEmpty().startsWith("text/html", ignoreCase = true)
                ) return@call DownloadProbe(ProbeState.LOST, 0, false)
                val input = body.byteStream()
                val buffer = ByteArray(8 * 1024)
                while (received < ConnectionQuality.STREAM_BYTES) {
                    val count = input.read(buffer, 0, minOf(buffer.size, ConnectionQuality.STREAM_BYTES - received))
                    val now = System.nanoTime()
                    if (lastChunk != 0L && now - lastChunk > 420 * NS_PER_MS) stalled = true
                    if (count < 0) break
                    lastChunk = now
                    received += count
                    firstData()
                }
                val state = if (received == ConnectionQuality.STREAM_BYTES) ProbeState.OK else ProbeState.LOST
                DownloadProbe(state, received, stalled)
            }
        } catch (_: BudgetExpired) {
            DownloadProbe(ProbeState.SKIPPED, 0, false)
        } catch (_: IOException) {
            DownloadProbe(ProbeState.LOST, received, stalled || (lastChunk != 0L && System.nanoTime() - lastChunk > 420 * NS_PER_MS))
        }
    }

    private fun gatewayProbe(client: OkHttpClient): GatewayProbe {
        val request = gateway ?: return GatewayProbe("Проверка URL недоступна")
        val host = request.url.host
        return try {
            call(client, request, 2000) {
                when (it.code) {
                    403, 429, 503 -> GatewayProbe("HTTP ${it.code} · $host", restricted = true)
                    in 200..399 -> GatewayProbe("OK · $host")
                    else -> GatewayProbe("HTTP ${it.code} · $host")
                }
            }
        } catch (_: BudgetExpired) {
            GatewayProbe("Лимит времени · $host")
        } catch (_: InterruptedIOException) {
            GatewayProbe("Таймаут · $host")
        } catch (_: IOException) {
            GatewayProbe("Ошибка соединения · $host")
        }
    }

    private companion object {
        const val NS_PER_MS = 1_000_000L
    }
}
