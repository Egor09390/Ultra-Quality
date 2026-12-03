package io.nekohasekai.sagernet.bg.test

import android.os.SystemClock
import android.os.PowerManager
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.proto.CoreConfig
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.bg.proto.toStartOptions
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.PortLease
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.Instance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.io.IOException
import kotlinx.coroutines.sync.Semaphore
import java.util.UUID

/** Measures only one saved profile at a time. The probe box's authenticated loopback inlet has an explicit exit. */
internal class QualityTestRunner(private val session: TestSession) {
    @Volatile private var sampler: QualitySampler? = null

    private fun stopReport(status: String, details: String = status) = QualityReport(null, details, status = status)

    fun cancel() { sampler?.cancel() }

    suspend fun run(profiles: List<ProxyEntity>) {
        val sweep = if (session.spec.qualityResume) QualityStore.load()?.takeIf { it.unfinished } ?: return
            else QualityStore.create(profiles, session.spec.qualityDeep, DataStore.qualityControlUrl)
        sweep.items.filter { it.status == QualityStore.PREPARING || it.status == QualityStore.MEASURING }
            .forEach { it.status = QualityStore.QUEUED }
        sweep.status = QualityStore.QUEUED
        QualityStore.save(sweep)
        session.qualityProgress(progress(sweep, QualityStore.QUEUED))
        val wakeLock = app.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "throne:quality-sweep")
        wakeLock?.acquire((sweep.items.size * 145_000L + 30_000L).coerceIn(30_000L, 18_000_000L))
        try {
            val pending = ArrayDeque(sweep.items.filter { it.status == QualityStore.QUEUED })
            while (pending.isNotEmpty() && !session.cancelled) {
                val entry = pending.removeFirst()
                val profile = ProfileManager.getProfile(entry.id)
                if (profile == null || QualityStore.revision(profile) != entry.revision) {
                    entry.status = QualityStore.REVISED
                    QualityStore.save(sweep)
                    session.reportQuality(entry.id, stopReport(entry.status))
                    continue
                }
                if (sweep.maxBytes - sweep.used < sweep.limit) {
                    entry.status = QualityStore.BUDGET
                    QualityStore.save(sweep)
                    session.reportQuality(entry.id, stopReport(entry.status))
                    continue
                }
                val context = QualityEnvironment.networkContext(app, sweep.endpoint)
                val environment = QualityEnvironment.describe(app)
                val result = queue.withPermit {
                    delay((nextProfileAt - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                    if (session.cancelled) return@withPermit stopReport(QualityStore.CANCELLED)
                    entry.status = QualityStore.PREPARING
                    sweep.used += sweep.limit
                    QualityStore.save(sweep)
                    session.qualityProgress(progress(sweep, entry.status))
                    try {
                        val generation = SagerNet.underlyingNetworkGeneration
                        val result = measure(profile, sweep, generation) {
                            entry.status = QualityStore.MEASURING
                            QualityStore.save(sweep)
                            session.qualityProgress(progress(sweep, entry.status))
                        }
                        if (generation != SagerNet.underlyingNetworkGeneration) stopReport(QualityStore.NETWORK)
                            .copy(bytes = result.bytes.takeIf { it > 0 } ?: sweep.limit)
                        else result
                    } catch (e: CancellationException) {
                        if (!session.cancelled) throw e
                        stopReport(QualityStore.CANCELLED).copy(bytes = sweep.limit)
                    } catch (e: Exception) {
                        Logs.w(e)
                        if (entry.status == QualityStore.PREPARING) stopReport(QualityStore.NOT_STARTED)
                        else stopReport(QualityStore.DONE, "Измерение прервано").copy(bytes = sweep.limit)
                    } finally {
                        nextProfileAt = SystemClock.elapsedRealtime() + 350
                    }
                }
                if (entry.status != QualityStore.QUEUED) sweep.used -= sweep.limit - result.bytes.coerceIn(0L, sweep.limit)
                if (session.cancelled) {
                    entry.status = QualityStore.QUEUED
                    QualityStore.save(sweep)
                    break
                }
                if (result.status == QualityStore.NOT_STARTED && entry.attempts++ == 0) {
                    entry.status = QualityStore.QUEUED
                    pending.addLast(entry)
                    QualityStore.save(sweep)
                    continue
                }
                val current = ProfileManager.getProfile(entry.id)
                val complete = if (current == null || QualityStore.revision(current) != entry.revision)
                    stopReport(QualityStore.REVISED) else result.copy(details = result.details + "\n" + environment)
                entry.status = complete.status
                QualityStore.save(sweep, entry, complete, context)
                session.reportQuality(entry.id, complete)
                if (complete.status == QualityStore.NETWORK) {
                    sweep.status = QualityStore.NETWORK
                    break
                }
            }
            sweep.status = when {
                session.qualityPaused -> QualityStore.PAUSED
                session.cancelled -> QualityStore.CANCELLED
                sweep.status == QualityStore.NETWORK -> QualityStore.NETWORK
                else -> QualityStore.DONE
            }
            if (sweep.status == QualityStore.CANCELLED) {
                sweep.items.filter { it.status == QualityStore.QUEUED }.forEach { it.status = QualityStore.CANCELLED }
            }
            QualityStore.save(sweep)
        } finally {
            if (wakeLock?.isHeld == true) wakeLock.release()
        }
    }

    private fun progress(sweep: QualityStore.Sweep, phase: String): String {
        val remaining = sweep.items.size - sweep.finished
        val estimate = (remaining * (if (sweep.deep) 105 else 20) + 59) / 60
        return "$phase · ${sweep.finished}/${sweep.items.size} · ${sweep.used / 1024} КиБ с резервом · ≈ $estimate мин"
    }

    private suspend fun measure(
        profile: ProxyEntity,
        sweep: QualityStore.Sweep,
        generation: Long,
        measuring: () -> Unit,
    ): QualityReport {
        val ports = PortLease()
        var instance: Instance? = null
        var prep = ""
        try {
            val test = withTimeoutOrNull(10_000) {
                val preparationStarted = SystemClock.elapsedRealtime()
                while (SagerNet.underlyingNetwork == null && !session.cancelled) delay(100)
                val networkReady = SystemClock.elapsedRealtime()
                val network = SagerNet.underlyingNetwork ?: return@withTimeoutOrNull null
                val generated = CoreConfigs.buildTest(listOf(profile.id), ports)
                if (!generated.ok || generated.skipped.containsKey(profile.id)) return@withTimeoutOrNull null
                session.ensureSharedXrayAssets(generated.xrayConfig)
                for (config in generated.xrayFullConfigs) session.ensureSharedXrayAssets(config)
                if (session.cancelled) throw CancellationException()

                val fullConfig = generated.fullConfigs[profile.id]
                val core = if (fullConfig == null) CoreConfig.from(generated) else CoreConfig(fullConfig)
                val config = JsonInput.parseObject(core.coreConfig)
                val route = config["route"] as? JsonObject ?: JsonObject().also { config["route"] = it }
                route["auto_detect_interface"] = true
                val exit = generated.outboundTags.singleOrNull() ?: defaultExit(config, route) ?: return@withTimeoutOrNull null
                val port = ports.reserve(1).single()
                if (port == 0) return@withTimeoutOrNull null
                val password = UUID.randomUUID().toString()
                val inbounds = config.array("inbounds")
                inbounds.add(
                    jsonObjectOf(
                        "type" to "http", "tag" to PROBE_INBOUND, "listen" to LOOPBACK, "listen_port" to port,
                        "users" to JsonArray().add(jsonObjectOf("username" to PROBE_USER, "password" to password)),
                    ),
                )
                config["inbounds"] = inbounds
                val rules = JsonArray().add(jsonObjectOf("inbound" to PROBE_INBOUND, "action" to "route", "outbound" to exit))
                for (rule in route.array("rules")) rules.add(rule)
                route["rules"] = rules
                val dnsStart = SystemClock.elapsedRealtime()
                val unresolved = prepareQualityDns(config, network)
                val dnsReady = SystemClock.elapsedRealtime()
                val options = core.copy(coreConfig = config.toCompact()).toStartOptions()
                val started = Mobile.newInstance(CoreRuntime.platform, options)
                instance = started
                started.start()
                val instanceReady = SystemClock.elapsedRealtime()
                val unresolvedXray = warmQualityXrayDns(core, started)
                val xrayReady = SystemClock.elapsedRealtime()
                while (!localReady(port)) delay(50)
                prep = "Подготовка · сеть ${networkReady - preparationStarted} мс · DNS " +
                    "${dnsReady - dnsStart + xrayReady - instanceReady} мс · ядро ${instanceReady - dnsReady} мс · " +
                    "локальный вход ${SystemClock.elapsedRealtime() - xrayReady} мс"
                val failedDns = unresolved + unresolvedXray
                if (failedDns > 0) prep += " · адреса не получены для $failedDns узлов"
                QualitySampler(port, PROBE_USER, password, DataStore.qualityGatewayUrl, dwellMs = 15_000,
                    controlUrl = sweep.endpoint, deep = sweep.deep, seed = sweep.seed)
            } ?: return stopReport(QualityStore.NOT_STARTED, "Не удалось подготовить локальный тестовый инстанс")
            sampler = test
            if (session.cancelled) throw CancellationException()
            measuring()
            return coroutineScope {
                val probe = async { test.measure() }
                val watch = launch {
                    while (generation == SagerNet.underlyingNetworkGeneration && !session.cancelled) delay(100)
                    test.cancel()
                    probe.cancel()
                }
                try {
                    val report = probe.await()
                    report.copy(details = "$prep\n${report.details}")
                } catch (e: CancellationException) {
                    if (generation != SagerNet.underlyingNetworkGeneration) stopReport(QualityStore.NETWORK)
                    else throw e
                } finally {
                    watch.cancel()
                }
            }
        } finally {
            sampler?.cancel()
            sampler = null
            instance?.let { runCatching { it.close() }.onFailure { e -> Logs.w(e) } }
            ports.close()
        }
    }

    private fun localReady(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 200) }
        true
    } catch (_: IOException) {
        false
    }

    private fun defaultExit(config: JsonObject, route: JsonObject): String? =
        route.string("final").takeIf { it.isNotBlank() }
            ?: (config.array("outbounds").firstOrNull() as? JsonObject)?.string("tag")?.takeIf { it.isNotBlank() }
            ?: (config.array("endpoints").firstOrNull() as? JsonObject)?.string("tag")?.takeIf { it.isNotBlank() }

    private companion object {
        val queue = Semaphore(1)
        var nextProfileAt = 0L
        const val LOOPBACK = "127.0.0.1"
        const val PROBE_USER = "quality"
        const val PROBE_INBOUND = "throne-quality-probe"
    }
}
