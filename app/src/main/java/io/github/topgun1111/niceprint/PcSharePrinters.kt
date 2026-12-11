package io.github.topgun1111.niceprint

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

// PCShare c0cbe830: Discovery.tcpProbe, WifiPrinters.remoteJson and Routes /p/ipp.
internal data class PcShareRelay(val host: String, val port: Int, val printerId: String) {
    init {
        require(privateIpv4(host) == host && port in 1..65535)
        require(printerId.length <= 512)
        val m = requireNotNull(ID.matchEntire(printerId)) { "Invalid PCShare printer ID." }
        require(privateIpv4(m.groupValues[1], false) != null && (m.groupValues[2].toIntOrNull() ?: 0) in 1..65535)
    }
    val printerUri: URI get() {
        val m = requireNotNull(ID.matchEntire(printerId))
        return URI("ipp", null, m.groupValues[1], m.groupValues[2].toInt(), "/" + m.groupValues[3], null, null)
    }
    val transport: URI get() = URI("http://$host:$port/p/ipp?id=" + URLEncoder.encode(printerId, "UTF-8"))
    val address: String get() = "pcshare://$host:$port/?id=" + URLEncoder.encode(printerId, "UTF-8")
    companion object {
        private val ID = Regex("wifi:([0-9.]+):(\\d{1,5})/(.+)")
        fun parse(address: String): PcShareRelay {
            val uri = URI(address)
            require(uri.scheme == "pcshare" && uri.rawUserInfo == null && uri.rawFragment == null &&
                uri.path == "/" && uri.rawQuery?.startsWith("id=") == true)
            return PcShareRelay(requireNotNull(uri.host), uri.port, URLDecoder.decode(uri.rawQuery.substring(3), "UTF-8"))
        }
    }
}

internal data class SharePrinter(val name: String, val relay: PcShareRelay)
internal data class SharePeer(val name: String, val host: String, val port: Int,
                              val addresses: List<String>, val printers: List<SharePrinter>)

internal object PcSharePeers {
    private fun get(host: String, port: Int, path: String, local: Boolean = false): String {
        require((privateIpv4(host) == host || local && host == "127.0.0.1") && port in 1..65535)
        val connection = URI("http://$host:$port$path").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = if (local) 250 else 1100
            connection.readTimeout = 2500
            connection.instanceFollowRedirects = false
            require(connection.responseCode == 200)
            return connection.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    require(out.size() + n <= 262144)
                    out.write(buffer, 0, n)
                }
                out.toString("UTF-8")
            }
        } finally { connection.disconnect() }
    }

    fun probe(host: String, port: Int): SharePeer {
        val hello = JSONObject(get(host, port, "/p/hello"))
        require(hello.optString("app") == "lanshare" && hello.optString("id").isNotBlank())
        val ips = hello.optJSONArray("ips") ?: JSONArray()
        val addresses = (listOf(host) + (0 until minOf(ips.length(), 16)).mapNotNull {
            privateIpv4(ips.optString(it))
        }).distinct()
        val reported = runCatching { JSONArray(get(host, port, "/p/wifiprinters")) }.getOrDefault(JSONArray())
        val printers = (0 until minOf(reported.length(), 100)).mapNotNull {
            val item = reported.optJSONObject(it) ?: return@mapNotNull null
            runCatching {
                val relay = PcShareRelay(host, port, item.getString("id"))
                SharePrinter(item.optString("name").ifBlank { relay.printerUri.host }, relay)
            }.getOrNull()
        }.distinctBy { it.relay.printerId }
        return SharePeer(hello.optString("name").ifBlank { host }, host, port, addresses, printers)
    }

    // Optional, read-only bootstrap from PCShare's existing discovery table on this phone.
    // The service may not be installed/running. NicePrint never binds its ports or needs its root token.
    fun localCandidates(): List<String> {
        for (port in 8765..8784) {
            if (Thread.currentThread().isInterrupted) return emptyList()
            val hello = runCatching {
                JSONObject(get("127.0.0.1", port, "/p/hello", local = true))
            }.getOrNull() ?: continue
            if (hello.optString("app") != "lanshare" || hello.optString("id").isBlank()) continue
            val servers = runCatching {
                JSONArray(get("127.0.0.1", port, "/api/pcprintservers", local = true))
            }.getOrDefault(JSONArray())
            val peers = runCatching {
                JSONObject(get("127.0.0.1", port, "/api/diag", local = true)).optJSONArray("peers")
            }.getOrNull() ?: JSONArray()
            return candidates(servers, peers, hello.optJSONArray("ips") ?: JSONArray())
        }
        return emptyList()
    }

    internal fun candidates(servers: JSONArray, peers: JSONArray, own: JSONArray): List<String> {
        val result = linkedSetOf<String>()
        fun add(raw: String) { privateIpv4(raw)?.let(result::add) }
        // Reachable PC Print addresses first; keep offline remembered addresses for later networks.
        for (online in listOf(true, false)) {
            for (i in 0 until minOf(servers.length(), 128)) {
                val item = servers.optJSONObject(i) ?: continue
                if (item.optBoolean("ok") == online) add(item.optString("ip"))
            }
        }
        for (i in 0 until minOf(peers.length(), 128)) {
            val item = peers.optJSONObject(i) ?: continue
            add(item.optString("ip"))
            val ips = item.optJSONArray("ips") ?: continue
            for (j in 0 until minOf(ips.length(), 16)) add(ips.optString(j))
        }
        val ownIps = (0 until minOf(own.length(), 64)).mapNotNull { privateIpv4(own.optString(it)) }.toSet()
        return result.filterNot { it in ownIps }.take(64)
    }

    fun via(host: String) = if (privateIpv4(host) != null && privateIpv4(host, false) == null) "Tailscale" else "Wi-Fi"
}
