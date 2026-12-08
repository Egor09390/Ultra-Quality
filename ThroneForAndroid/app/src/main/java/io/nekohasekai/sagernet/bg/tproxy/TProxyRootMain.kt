package io.nekohasekai.sagernet.bg.tproxy

import android.os.Process
import android.os.SystemClock
import android.system.OsConstants
import io.throneproj.mobile.NetworkInterface as CoreNetworkInterface
import java.net.NetworkInterface
import androidx.annotation.Keep
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.throneproj.mobile.ConnectionOwner
import io.throneproj.mobile.InterfaceUpdateListener
import io.throneproj.mobile.LocalDNSTransport
import io.throneproj.mobile.LogSink
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.NetworkInterfaceIterator
import io.throneproj.mobile.Notification
import io.throneproj.mobile.PlatformInterface
import io.throneproj.mobile.SetupOptions
import io.throneproj.mobile.StartOptions
import io.throneproj.mobile.StringIterator
import io.throneproj.mobile.TunOptions
import io.throneproj.mobile.WIFIState
import java.io.File
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Runs from the installed APK under su. The app keeps stdin open for the lifetime of the session. */
@Keep
internal object TProxyRootMain {
    const val READY = "THRONE_TPROXY_READY"
    const val ERROR = "THRONE_TPROXY_ERROR"
    const val LOG = "THRONE_TPROXY_LOG"
    const val ROOT_DENIED = "root-denied"
    const val VPN_INTERFACES = "vpn_interfaces"
    const val CAPTURE_ANDROID_VPN_ONLY = "capture_android_vpn_only"

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            check(Process.myUid() == 0) { ROOT_DENIED }
            val input = System.`in`.bufferedReader()
            val options = input.readLine()?.let(JsonInput::parseObject) ?: return
            val setupStartedAt = SystemClock.elapsedRealtime()
            val uid = options.int("uid")
            val port = options.int("port")
            val target = options.obj("target")
            check(uid > 0 && port in 1024..65535 && target.int("server_port") in 1..65535)
            check(target.string("server") == "127.0.0.1")
            val workDir = File(options.string("work_dir"))
            check(workDir.isAbsolute && workDir.isDirectory && workDir.canWrite()) {
                "The TPROXY cache directory is not writable"
            }
            // The root process has its own core and does not inherit the app's Mobile.setup().
            val path = workDir.absolutePath
            Mobile.setup(SetupOptions().apply {
                basePath = path
                workingPath = path
                tempPath = path
            })
            Mobile.setLogSink(object : LogSink {
                override fun write(level: Int, message: String) {
                    if (level <= Mobile.LogLevelWarn) {
                        println("$LOG ${message.lineSequence().first().take(400)}")
                    }
                }
            })
            target["type"] = "socks"
            target["tag"] = "throne"
            target["version"] = "5"

            val inbounds = JsonArray()
            for ((name, address) in listOf("ipv4" to "127.0.0.1", "ipv6" to "::1")) {
                inbounds.add(jsonObjectOf("type" to "tproxy", "tag" to name, "listen" to address, "listen_port" to port))
            }
            val rejectLoopback = jsonObjectOf(
                "ip_cidr" to JsonArray.of("127.0.0.0/8", "::1/128", "::ffff:127.0.0.0/104"),
                "action" to "reject",
            )
            val config = jsonObjectOf(
                "log" to jsonObjectOf("level" to "warn"),
                "certificate" to jsonObjectOf("store" to "none"),
                "inbounds" to inbounds,
                "outbounds" to JsonArray.of(target),
                "route" to jsonObjectOf("rules" to JsonArray.of(rejectLoopback), "final" to "throne"),
            )
            val loopback = checkNotNull(NetworkInterface.getByName("lo")) { "Loopback interface is unavailable" }
            val box = Mobile.newInstance(Platform(loopback), StartOptions().apply { coreConfig = config.toCompact() })
            try {
                box.start()
                val vpnUids = options.array("vpn_uids").map { (it as Number).toInt() }.toSet()
                val captureAndroidVpnOnly = options.bool(CAPTURE_ANDROID_VPN_ONLY)
                val routes = TProxyRoutes(uid, port, options.array("bypass_ranges").strings(), vpnUids) { run(it) }
                val cleanup = Thread { runCatching { routes.close() } }
                Runtime.getRuntime().addShutdownHook(cleanup)
                try {
                    val vpnInterfaces = options.array(VPN_INTERFACES).strings().toSet()
                    val rulesStartedAt = SystemClock.elapsedRealtime()
                    var batches = 0
                    routes.start(options.bool("reject_quic"), vpnInterfaces, captureAndroidVpnOnly = captureAndroidVpnOnly, restore = { command, input ->
                        try {
                            run(command, input)
                            batches++
                        } catch (error: Exception) {
                            println("$LOG Firewall batch unavailable for ${command.first().substringAfterLast('/')}")
                            throw error
                        }
                    }) { error ->
                        println("$LOG QUIC rejection unavailable: ${error.message?.lineSequence()?.firstOrNull().orEmpty()}")
                    }
                    println("$LOG Startup relay=${rulesStartedAt - setupStartedAt}ms firewall=${SystemClock.elapsedRealtime() - rulesStartedAt}ms batches=$batches/2")
                    if (captureAndroidVpnOnly) {
                        println("$LOG Mode: TPROXY v2 (Android VPN -> TPROXY), VPN client UIDs captured: ${vpnUids.size}")
                    } else {
                        println("$LOG VPN client UIDs excluded from interception: ${vpnUids.size}")
                    }
                    println("$LOG Android VPN egress interfaces: ${vpnInterfaces.joinToString().ifEmpty { "none" }}")
                    println(READY)
                    // EOF ends the session, including when the app dies.
                    while (true) {
                        val command = input.readLine()?.let(JsonInput::parseObject) ?: break
                        check(command.isArray(VPN_INTERFACES)) { "Invalid TPROXY control message" }
                        val nextInterfaces = command.array(VPN_INTERFACES).strings().toSet()
                        if (routes.setAndroidVpnInterfaces(nextInterfaces)) {
                            println("$LOG Android VPN egress interfaces: ${nextInterfaces.joinToString().ifEmpty { "none" }}")
                            box.resetNetwork()
                        }
                    }
                } finally {
                    runCatching { routes.packetCounts { command -> run(command) } }.onSuccess { println("$LOG $it") }
                    routes.close()
                    Runtime.getRuntime().removeShutdownHook(cleanup)
                }
            } finally {
                // Rules have been removed. A slow native close must not keep the root process alive.
                val shutdown = thread(name = "TPROXY core close", isDaemon = true) {
                    runCatching { box.close() }.onFailure {
                        println("$LOG Core close failed")
                    }
                }
                shutdown.join(5_000)
                if (shutdown.isAlive) println("$LOG Core close timed out")
            }
        } catch (error: Throwable) {
            // Do not print the session config or the mixed inbound's credentials.
            val message = (error.message ?: error.javaClass.simpleName).lineSequence().first().take(400)
            println("$ERROR $message")
            exitProcess(1)
        }
        // JNI can leave attached threads after main() returns.
        exitProcess(0)
    }

    private fun run(command: List<String>, input: String? = null): String {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.use { stream ->
            if (input != null) stream.write(input.toByteArray(Charsets.UTF_8))
        }
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        if (process.waitFor() != 0) {
            val name = command.first().substringAfterLast('/')
            error("$name: ${output.ifBlank { "command failed" }}")
        }
        return output
    }

    // The root core only listens on loopback and dials a numeric loopback address in the unprivileged core.
    private class Platform(private val loopback: NetworkInterface) : PlatformInterface {
        override fun localDNSTransport(): LocalDNSTransport? = null
        override fun usePlatformAutoDetectInterfaceControl() = false
        override fun autoDetectInterfaceControl(fd: Int) = Unit
        override fun openTun(options: TunOptions): Int = error("No TUN in TPROXY")
        override fun useProcFS() = false
        override fun findConnectionOwner(ipProtocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): ConnectionOwner =
            error("Connection lookup unavailable")
        override fun packageNamesByUid(uid: Int): StringIterator? = null
        override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
            listener.updateDefaultInterface(loopback.name, loopback.index, false, false)
        }
        override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) = Unit
        override fun getInterfaces(): NetworkInterfaceIterator {
            val interfaces = listOf(CoreNetworkInterface().apply {
                name = loopback.name
                index = loopback.index
                flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING or OsConstants.IFF_LOOPBACK
            }).iterator()
            return object : NetworkInterfaceIterator {
                override fun hasNext() = interfaces.hasNext()
                override fun next(): CoreNetworkInterface = interfaces.next()
            }
        }
        override fun readWIFIState(): WIFIState? = null
        override fun clearDNSCache() = Unit
        override fun sendNotification(notification: Notification) = Unit
        override fun cancelNotification(identifier: String, typeID: Int) = Unit
    }
}
