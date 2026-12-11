package io.github.topgun1111.niceprint

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Standalone PC Print discovery, based on PCShare's PcPrintDiscovery candidate/probe model.
// No listening sockets, no UDP port ownership, no tailnet subnet sweep, no background OS service.
internal class PcPrinterDiscovery(context: Context) {
    private val prefs = context.getSharedPreferences("pc_printer_discovery", Context.MODE_PRIVATE)
    private val legacy = context.getSharedPreferences("layout", Context.MODE_PRIVATE)
    private val lock = Any()

    private fun ownIps(): Set<String> = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces()).flatMap { iface ->
            Collections.list(iface.inetAddresses).mapNotNull { (it as? Inet4Address)?.hostAddress }
        }.toSet()
    }.getOrDefault(emptySet())

    private fun valid(addresses: Iterable<String>): List<String> {
        val own = ownIps()
        return addresses.mapNotNull { privateIpv4(it) }.distinct().filterNot { it in own }.take(64)
    }

    fun saved(): List<String> = synchronized(lock) {
        val removed = prefs.getStringSet("removed", emptySet()).orEmpty()
        valid(prefs.getStringSet("hosts", emptySet()).orEmpty() +
            legacy.getStringSet("pcHosts", emptySet()).orEmpty() + listOfNotNull(legacy.getString("pcAddress", null)))
            .filterNot { it in removed }
    }

    fun remember(address: String, explicit: Boolean = false) = synchronized(lock) {
        val ip = valid(listOf(address)).firstOrNull() ?: return@synchronized
        val removed = prefs.getStringSet("removed", emptySet()).orEmpty()
        if (ip in removed && !explicit) return@synchronized
        val hosts = (listOf(ip) + saved()).distinct().take(64).toSet()
        prefs.edit().putStringSet("hosts", hosts).putStringSet("removed", removed - ip).apply()
    }

    fun remove(address: String) = synchronized(lock) {
        val ip = privateIpv4(address) ?: return@synchronized
        prefs.edit().putStringSet("hosts", saved().filterNot { it == ip }.toSet())
            .putStringSet("removed", (prefs.getStringSet("removed", emptySet()).orEmpty() + ip).take(128).toSet()).apply()
    }

    // Saved PC hosts and advertised peer addresses are probed directly; optional local PCShare
    // import lets an existing installation learn the tailnet without typing its IP again.
    fun scanKnown(found: (String, PcPrinter) -> Unit, offline: (String) -> Unit,
                  peerFound: (SharePeer) -> Unit, importPcShare: Boolean = true) {
        val imported = if (importPcShare) PcSharePeers.localCandidates() else emptyList()
        val removed = synchronized(lock) { prefs.getStringSet("removed", emptySet()).orEmpty().toSet() }
        val hosts = valid(imported + saved()).filterNot { it in removed }
        // Only actual PC Print successes and verified peer-advertised addresses enter the cache.
        val pool = Executors.newFixedThreadPool(8)
        try {
            pool.invokeAll(hosts.map { host -> Callable {
                runCatching { PcPrint(host, timeout = 3000).info() }.onSuccess {
                    remember(host); found(host, it)
                }.onFailure { if (host in saved()) offline(host) }
                if (!Thread.currentThread().isInterrupted) {
                    PrinterLanSearch.peer(host)?.let { peer ->
                        peer.addresses.forEach { remember(it) }
                        peerFound(peer)
                        peer.addresses.filter { it != host && PcSharePeers.via(it) == "Tailscale" }.forEach { alias ->
                            runCatching { PcPrint(alias, timeout = 3000).info() }.onSuccess {
                                remember(alias); found(alias, it)
                            }
                        }
                    }
                }
            } }, 30, TimeUnit.SECONDS)
        } finally { pool.shutdownNow() }
    }
}
