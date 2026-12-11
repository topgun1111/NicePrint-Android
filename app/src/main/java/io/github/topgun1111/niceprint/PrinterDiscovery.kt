package io.github.topgun1111.niceprint

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class DiscoveredPrinter(val address: String, val name: String)

@Suppress("DEPRECATION")
internal class WifiPrinterDiscovery(context: Context, private val found: (DiscoveredPrinter) -> Unit) : AutoCloseable {
    private val manager = requireNotNull(context.getSystemService(NsdManager::class.java))
    private val main = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<NsdServiceInfo>()
    private val seen = mutableSetOf<String>()
    private var running = false
    private var resolving = false
    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) { main.post { close() } }
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        override fun onServiceLost(info: NsdServiceInfo) = Unit
        override fun onServiceFound(info: NsdServiceInfo) {
            main.post {
                if (running && seen.size < 48 && seen.add(info.serviceName)) {
                    pending.addLast(info)
                    resolveNext()
                }
            }
        }
    }

    fun start() {
        running = true
        manager.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun resolveNext() {
        if (!running || resolving || pending.isEmpty()) return
        val service = pending.removeFirst()
        resolving = true
        val resolved = object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, error: Int) {
                main.post {
                    if (running && error == NsdManager.FAILURE_ALREADY_ACTIVE) {
                        main.postDelayed({ resolving = false; resolveNext() }, 300)
                    } else {
                        resolving = false
                        resolveNext()
                    }
                }
            }
            override fun onServiceResolved(info: NsdServiceInfo) {
                main.post {
                    if (running) runCatching {
                        val ip = (info.host as? Inet4Address)?.hostAddress?.let { privateIpv4(it, false) } ?: return@runCatching
                        val path = info.attributes["rp"]?.toString(Charsets.UTF_8)?.trim('/')?.take(250).orEmpty()
                        val endpoint = URI("ipp", null, ip, info.port, "/" + path.ifEmpty { "ipp/print" }, null, null)
                        found(DiscoveredPrinter(endpoint.toASCIIString(), info.serviceName.take(100)))
                    }
                    resolving = false
                    resolveNext()
                }
            }
        }
        runCatching { manager.resolveService(service, resolved) }.onFailure {
            resolving = false
            main.post { resolveNext() }
        }
    }

    override fun close() {
        if (!running) return
        running = false
        pending.clear()
        main.removeCallbacksAndMessages(null)
        runCatching { manager.stopServiceDiscovery(listener) }
    }
}

internal object PrinterLanSearch {
    fun pc(context: Context, discoveries: (String, PcPrinter) -> Unit) = search(context, PcPrint.PORT) { host ->
        discoveries(host, PcPrint(host, timeout = 2500).info())
    }

    // Same TCP hello ports as PCShare Discovery.tcpProbe; never sweep Tailscale.
    fun peers(context: Context, discoveries: (SharePeer) -> Unit) = search(context, 0) { host ->
        peer(host)?.let(discoveries)
    }

    fun peer(host: String): SharePeer? {
        if (privateIpv4(host) != host) return null
        for (port in 8765..8784) {
            if (Thread.currentThread().isInterrupted) return null
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), 250) }
                runCatching { PcSharePeers.probe(host, port) }.getOrNull()?.let { return it }
            } catch (error: java.net.ConnectException) {
                // Like PCShare, keep trying on connection refused, stop on an unreachable host.
                if (!error.message.orEmpty().contains("refused", true) && !error.message.orEmpty().contains("ECONNREFUSED", true)) return null
            } catch (_: Exception) { return null }
        }
        return null
    }

    fun wifi(context: Context, discoveries: (DiscoveredPrinter) -> Unit) = search(context, 631) { host ->
        val result = listOf("/ipp/print", "/ipp", "/").firstNotNullOfOrNull { path ->
            val address = "ipp://$host:631$path"
            runCatching { IppClient(address, timeout = 1200).info() }.getOrNull()
                ?.let { DiscoveredPrinter(address, it.name) }
        }
        if (result != null) discoveries(result)
    }

    // A VPN can be the active default while a separate Wi-Fi link reaches the printer.
    @Suppress("DEPRECATION")
    private fun search(context: Context, port: Int, probe: (String) -> Unit) {
        val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val hosts = manager.allNetworks.flatMap { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@flatMap emptyList()
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@flatMap emptyList()
            manager.getLinkProperties(network)?.linkAddresses.orEmpty().flatMap addresses@{ link ->
                val address = (link.address as? Inet4Address)?.hostAddress ?: return@addresses emptyList()
                neighbors(address, link.prefixLength)
            }
        }.distinct().take(254)
        if (hosts.isEmpty()) return
        val workers = Executors.newFixedThreadPool(24)
        try {
            workers.invokeAll(hosts.map { host -> Callable {
                runCatching {
                    if (port != 0) Socket().use { it.connect(InetSocketAddress(host, port), 325) }
                    probe(host)
                }
            } }, 13, TimeUnit.SECONDS)
        } finally { workers.shutdownNow() }
    }

    internal fun neighbors(localIp: String, prefix: Int): List<String> {
        val normalized = privateIpv4(localIp, allowTailnet = false) ?: return emptyList()
        if (prefix !in 1..30 || normalized.startsWith("169.254.")) return emptyList()
        val octets = normalized.split('.')
        val subnetPrefix = prefix.coerceAtLeast(24)
        val mask = (255 shl (32 - subnetPrefix)) and 255
        val first = octets.last().toInt() and mask
        val block = 1 shl (32 - subnetPrefix)
        val base = octets.take(3).joinToString(".")
        return ((first + 1) until (first + block - 1)).map { "$base.$it" }.filterNot { it == normalized }
    }
}
