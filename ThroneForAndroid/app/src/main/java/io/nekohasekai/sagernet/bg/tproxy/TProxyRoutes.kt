package io.nekohasekai.sagernet.bg.tproxy

import java.io.Closeable

/** Owns only this session's policy rules, routes and mangle chains. */
internal class TProxyRoutes(
    private val uid: Int,
    private val port: Int,
    private val bypassRanges: List<String>,
    private val vpnUids: Set<Int>,
    private val run: (List<String>) -> Unit,
) : Closeable {
    private val undo = ArrayDeque<List<String>>()
    private val output = "THRONE_TPROXY_OUT"
    private val prerouting = "THRONE_TPROXY_IN"
    private val table = (100_000L + uid).toString()
    private var vpnInterfaces = emptySet<String>()
    private var captureAndroidVpnOnly = false

    private data class Family(
        val selector: String,
        val firewall: String,
        val localhost: String,
        val multicast: String,
        val defaultRoute: String,
    ) {
        fun firewall(vararg args: String) = listOf("/system/bin/$firewall", "-w", "2", "-t", "mangle") + args
        fun ip(vararg args: String) = listOf("/system/bin/ip", selector) + args
    }

    private val families = listOf(
        Family("-4", "iptables", "127.0.0.1", "224.0.0.0/4", "0.0.0.0/0"),
        Family("-6", "ip6tables", "::1", "ff00::/8", "::/0"),
    )

    @Synchronized
    fun start(
        rejectQuic: Boolean = false,
        androidVpnInterfaces: Set<String> = emptySet(),
        restore: ((List<String>, String) -> Unit)? = null,
        captureAndroidVpnOnly: Boolean = false,
        onQuicRuleError: (Exception) -> Unit = {},
    ) {
        check(undo.isEmpty())
        this.captureAndroidVpnOnly = captureAndroidVpnOnly
        vpnInterfaces = checkedVpnInterfaces(androidVpnInterfaces)
        try {
            for (family in families) prepare(family, restore)
            for (family in families) {
                hook(family, "PREROUTING", "-i", "lo", "-m", "mark", "--mark", MARK, "-j", prerouting)
            }
            if (rejectQuic) {
                for (family in families) {
                    try {
                        installQuicRejection(family)
                    } catch (error: Exception) {
                        onQuicRuleError(error)
                    }
                }
            }
            for (family in families) hook(family, "OUTPUT", "-j", output)
        } catch (error: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun prepare(family: Family, restore: ((List<String>, String) -> Unit)?) {
        val chains = listOf(output, prerouting)
        val rules = chainRules(family)
        val commands = chains.map { listOf("-N", it) } + rules
        // The restore parser reads text, unlike ProcessBuilder's argument list. Use it only for plain tokens
        // and only one table/commit, so a rejected batch can safely fall back to individual commands.
        val restored = if (restore != null && commands.all { command -> command.all(RESTORE_TOKEN::matches) }) {
            val input = commands.joinToString("\n", prefix = "*mangle\n", postfix = "\nCOMMIT\n") { it.joinToString(" ") }
            try {
                restore(listOf("/system/bin/${family.firewall}-restore", "-w", "2", "--noflush"), input)
                true
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
        for (chain in chains) {
            if (!restored) run(family.firewall("-N", chain))
            undo.addLast(family.firewall("-X", chain))
            undo.addLast(family.firewall("-F", chain))
        }
        val route = arrayOf("local", family.defaultRoute, "dev", "lo", "table", table)
        apply(family.ip("route", "add", *route), family.ip("route", "del", *route))
        val rule = arrayOf("pref", PRIORITY, "fwmark", MARK, "lookup", table)
        apply(family.ip("rule", "add", *rule), family.ip("rule", "del", *rule))

        if (!restored) rules.forEach { run(family.firewall(*it.toTypedArray())) }
    }

    private fun chainRules(family: Family): List<List<String>> = buildList {
        fun outputRule(vararg args: String) {
            add(listOf("-A", output) + args)
        }
        outputRule("-o", "lo", "-j", "RETURN")
        if (captureAndroidVpnOnly) {
            // TPROXY v2 (Android VPN -> TPROXY):
            // Mark Throne's own outbound with ANDROID_VPN_PROTECTED before checking -o <vpnInterface>
            // so Linux reroutes Throne directly to the physical network instead of looping into tun*.
            outputRule("-m", "owner", "--uid-owner", uid.toString(), "-j", "MARK", "--set-xmark", ANDROID_VPN_PROTECTED)
            outputRule("-m", "owner", "--uid-owner", uid.toString(), "-j", "RETURN")
            for (name in vpnInterfaces) {
                outputRule("-o", name, "-j", "RETURN")
            }
            outputRule("-m", "owner", "--uid-owner", "0", "-j", "RETURN")
            outputRule("-d", family.multicast, "-j", "RETURN")
            if (family.selector == "-4") outputRule("-d", "255.255.255.255/32", "-j", "RETURN")

            // Replies from a transparent socket must not enter the listener again.
            add(listOf("-A", prerouting, "-m", "conntrack", "--ctdir", "REPLY", "-j", "RETURN"))

            // Capture DNS (port 53) from Android VPN client UIDs and protected sockets before bypassRanges.
            for (vpnUid in vpnUids) {
                for (protocol in listOf("tcp", "udp")) {
                    outputRule("-m", "owner", "--uid-owner", vpnUid.toString(), "-p", protocol, "--dport", "53", "-j", "MARK", "--set-xmark", MARK)
                }
            }
            for (protocol in listOf("tcp", "udp")) {
                outputRule("-m", "mark", "--mark", ANDROID_VPN_PROTECTED, "-p", protocol, "--dport", "53", "-j", "MARK", "--set-xmark", MARK)
            }
            outputRule("-m", "mark", "--mark", MARK, "-j", "RETURN")
            for (range in bypassRanges) {
                if (range.contains(':') == (family.selector == "-6")) outputRule("-d", range, "-j", "RETURN")
            }
            // Capture ONLY Android VPN client transport (both pre-tun handshake via vpnUids and protected sockets).
            for (vpnUid in vpnUids) {
                for (protocol in listOf("tcp", "udp")) {
                    outputRule("-m", "owner", "--uid-owner", vpnUid.toString(), "-p", protocol, "-j", "MARK", "--set-xmark", MARK)
                }
            }
            for (protocol in listOf("tcp", "udp")) {
                outputRule("-m", "mark", "--mark", ANDROID_VPN_PROTECTED, "-p", protocol, "-j", "MARK", "--set-xmark", MARK)
                add(listOf(
                    "-A", prerouting, "-p", protocol, "-j", "TPROXY",
                    "--on-ip", family.localhost, "--on-port", port.toString(), "--tproxy-mark", MARK,
                ))
            }
            return@buildList
        }
        for (name in vpnInterfaces) {
            outputRule("-o", name, "-j", "RETURN")
        }
        outputRule("-m", "owner", "--uid-owner", "0", "-j", "RETURN")
        outputRule("-m", "owner", "--uid-owner", uid.toString(), "-j", "RETURN")
        // A VPN client can contact its server before calling protect() or establishing a VPN.
        for (vpnUid in vpnUids) {
            outputRule("-m", "owner", "--uid-owner", vpnUid.toString(), "-j", "RETURN")
        }
        // VpnService.protect() marks the VPN's transport sockets. Reinjecting them would loop.
        outputRule("-m", "mark", "--mark", ANDROID_VPN_PROTECTED, "-j", "RETURN")
        outputRule("-d", family.multicast, "-j", "RETURN")
        if (family.selector == "-4") outputRule("-d", "255.255.255.255/32", "-j", "RETURN")

        // Replies from a transparent socket must not enter the listener again.
        add(listOf("-A", prerouting, "-m", "conntrack", "--ctdir", "REPLY", "-j", "RETURN"))

        // DNS to a LAN resolver still reaches Throne's DNS route before the LAN exclusions.
        for (protocol in listOf("tcp", "udp")) {
            outputRule("-p", protocol, "--dport", "53", "-j", "MARK", "--set-xmark", MARK)
        }
        outputRule("-m", "mark", "--mark", MARK, "-j", "RETURN")
        for (range in bypassRanges) {
            if (range.contains(':') == (family.selector == "-6")) outputRule("-d", range, "-j", "RETURN")
        }
        for (protocol in listOf("tcp", "udp")) {
            outputRule("-p", protocol, "-j", "MARK", "--set-xmark", MARK)
            add(listOf(
                "-A", prerouting, "-p", protocol, "-j", "TPROXY",
                "--on-ip", family.localhost, "--on-port", port.toString(), "--tproxy-mark", MARK,
            ))
        }
    }

    @Synchronized
    fun setAndroidVpnInterfaces(names: Set<String>): Boolean {
        check(undo.isNotEmpty())
        val next = checkedVpnInterfaces(names)
        if (next == vpnInterfaces) return false
        val added = next - vpnInterfaces
        val removed = vpnInterfaces - next
        // In v2, rules 1..3 are (-o lo RETURN, uid MARK protected, uid RETURN); insert -o <vpn> after them.
        val insertIndex = if (captureAndroidVpnOnly) "4" else "1"
        for (family in families) {
            // OUTPUT already has Android's chosen egress. Leave its VPN-bound packets unmarked,
            // including DNS and QUIC, so Android's per-app and per-destination VPN policy applies.
            for (name in added) run(family.firewall("-I", output, insertIndex, "-o", name, "-j", "RETURN"))
        }
        for (family in families) {
            for (name in removed) run(family.firewall("-D", output, "-o", name, "-j", "RETURN"))
        }
        vpnInterfaces = next
        return true
    }

    private fun checkedVpnInterfaces(names: Set<String>): Set<String> {
        require(names.all { it != "lo" && INTERFACE_NAME.matches(it) }) { "Invalid Android VPN interface" }
        return names.toSortedSet()
    }

    private fun installQuicRejection(family: Family) {
        // The filter OUTPUT hook runs after mangle OUTPUT. Only marked, intercepted packets match;
        // the VPN transport, local sockets and exempt applications keep their own UDP path.
        val args = listOf(
            "-m", "mark", "--mark", MARK, "-p", "udp", "--dport", "443",
            "-j", "REJECT", "--reject-with",
            if (family.selector == "-4") "icmp-port-unreachable" else "icmp6-port-unreachable",
        )
        val command = listOf("/system/bin/${family.firewall}", "-w", "2", "-t", "filter")
        apply(command + listOf("-I", "OUTPUT", "1") + args, command + listOf("-D", "OUTPUT") + args)
    }

    /** Report counts from our own rules and omit addresses and packet data. */
    fun packetCounts(query: (List<String>) -> String): String = families.joinToString(
        prefix = "Packets intercepted by TPROXY: ",
    ) { family ->
        val listing = query(family.firewall("-L", prerouting, "-n", "-v", "-x"))
        val counts = listing.lineSequence().mapNotNull { line ->
            val fields = line.trim().split(WHITESPACE, limit = 5)
            if (fields.getOrNull(2) == "TPROXY") {
                val protocol = fields.getOrNull(3)
                val count = fields.firstOrNull()?.toLongOrNull()
                if (protocol != null && count != null) "$protocol=$count" else null
            } else null
        }.toList()
        "IPv${family.selector.last()} ${counts.joinToString(" ")}"
    }

    private fun hook(family: Family, chain: String, vararg rule: String) {
        apply(family.firewall("-I", chain, "1", *rule), family.firewall("-D", chain, *rule))
    }

    private fun apply(command: List<String>, remove: List<String>) {
        run(command)
        undo.addLast(remove)
    }

    @Synchronized
    override fun close() {
        var failure: Throwable? = null
        val failedCommands = ArrayDeque<List<String>>()
        while (undo.isNotEmpty()) {
            val command = undo.removeLast()
            try {
                run(command)
            } catch (error: Throwable) {
                failedCommands.addFirst(command)
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        undo.addAll(failedCommands)
        failure?.let { throw it }
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
        const val MARK = "0x10000000/0x10000000"
        const val ANDROID_VPN_PROTECTED = "0x00020000/0x00020000"
        const val PRIORITY = "9000"
        val INTERFACE_NAME = Regex("[A-Za-z0-9_.-]{1,15}")
        val RESTORE_TOKEN = Regex("[A-Za-z0-9_.:/-]+")
    }
}
