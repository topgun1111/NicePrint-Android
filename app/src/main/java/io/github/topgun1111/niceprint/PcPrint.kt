package io.github.topgun1111.niceprint

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

internal data class PcTray(val id: String, val name: String)
internal data class PcPrinter(val server: String, val names: List<String>, val default: String?,
                              val selected: String?, val trays: List<PcTray>, val hardMargin: Float,
                              val problem: String?) {
    val label get() = selected?.let { "$server · $it" } ?: server
}
internal data class PcPrintResult(val printed: Boolean, val warning: String?)
internal data class PcWaiting(val id: Int, val title: String, val printer: String)
internal data class PcQueue(val current: String?, val waiting: List<PcWaiting>, val recent: List<String>)

internal fun privateIpv4(raw: String, allowTailnet: Boolean = true): String? {
    val parts = raw.trim().split('.')
    if (parts.size != 4 || parts.any { !it.matches(Regex("[0-9]{1,3}")) }) return null
    val octets = parts.map(String::toInt)
    if (octets.any { it !in 0..255 }) return null
    val (first, second) = octets
    if (first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168 ||
        first == 169 && second == 254 || allowTailnet && first == 100 && second in 64..127) {
        return octets.joinToString(".")
    }
    return null
}

internal class PcPrint(rawAddress: String, private val timeout: Int = 6500) {
    val address = requireNotNull(privateIpv4(rawAddress)) { "Enter the PC's private Wi-Fi or Tailscale IPv4 address." }

    fun info(printer: String? = null): PcPrinter {
        val reply = request("GET", "/ping", listOfNotNull(printer?.let { "printer" to it }))
        require(reply.optBoolean("ok") && reply.has("version") && (reply.has("printers") || reply.has("printer"))) {
            "This host is not running PC Print."
        }
        val reported = reply.string("printer")
        val default = reply.string("default") ?: reported
        val printers = reply.optJSONArray("printers").objectsAndStrings().mapNotNull { it as? String }
            .filter(String::isNotBlank).distinct().ifEmpty { listOfNotNull(default) }
        require(printer == null || printer in printers) { "The selected Windows printer is unavailable." }
        val trays = reply.optJSONArray("trays").objectsAndStrings().filterIsInstance<JSONObject>().mapNotNull {
            val id = it.optString("id")
            if (id.matches(Regex("[0-9]{1,6}"))) PcTray(id, it.string("name") ?: id) else null
        }.distinctBy(PcTray::id)
        return PcPrinter(reply.string("name") ?: address, printers, default, printer ?: reported ?: default,
            trays, reply.optDouble("hard", 0.0).toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 36f) ?: 0f,
            reply.string("problem"))
    }

    fun print(file: File, job: Job, printer: String?, tray: String?, key: String = UUID.randomUUID().toString()): PcPrintResult {
        require(file.length() in 1..(300L shl 20)) { "The PC Print PDF must be under 300 MB." }
        val reply = try {
            request("POST", "/print", printOptions(job, printer, tray, key), file, 115000)
        } catch (error: java.io.IOException) {
            throw IllegalStateException("PC Print stopped responding. Check the Windows queue before retrying.", error)
        }
        require(reply.optBoolean("ok")) { reply.string("error") ?: "PC Print refused the job." }
        require(reply.optBoolean("printed") || reply.optBoolean("queued") || reply.optBoolean("duplicate")) {
            "PC Print did not confirm receipt. Check its queue before trying again."
        }
        return PcPrintResult(reply.optBoolean("printed"),
            listOfNotNull(reply.string("warning"), reply.string("note")).joinToString(" ").ifBlank { null })
    }

    fun queue(): PcQueue {
        val doc = request("GET", "/jobs")
        val waiting = doc.optJSONArray("waiting").objectsAndStrings().filterIsInstance<JSONObject>().mapNotNull {
            val id = it.optInt("id", 0)
            if (id > 0) PcWaiting(id, it.string("name") ?: "Print job", it.string("printer").orEmpty()) else null
        }
        val recent = doc.optJSONArray("history").objectsAndStrings().filterIsInstance<JSONObject>().takeLast(15).reversed()
            .map { listOfNotNull(it.string("name"), if (it.optBoolean("ok")) "Submitted" else "Failed", it.string("error")).joinToString(" · ") }
        return PcQueue(doc.string("current"), waiting, recent)
    }

    fun cancel(id: Int): String = when (request("POST", "/cancel", listOf("id" to id.toString())).string("result")) {
        "ok" -> "Print job cancelled."
        "printing" -> "This job has already reached the Windows print queue."
        "gone" -> "This job is no longer waiting."
        else -> "PC Print did not confirm cancellation."
    }

    fun screen(): String {
        val doc = request("GET", "/screen", listOf("lines" to "60"))
        val status = doc.optJSONObject("status")?.string("text")
        val lines = doc.optJSONArray("lines").objectsAndStrings().filterIsInstance<JSONObject>()
            .mapNotNull { it.string("t") }.joinToString("\n")
        return listOfNotNull(status, lines.ifBlank { null }).joinToString("\n\n").ifBlank { "No recent activity." }
    }

    private fun request(method: String, path: String, fields: List<Pair<String, String>> = emptyList(),
                        file: File? = null, readTimeout: Int = timeout): JSONObject {
        val query = fields.takeIf { it.isNotEmpty() }?.joinToString("&", "?") {
            it.first + "=" + URLEncoder.encode(it.second, "UTF-8")
        }.orEmpty()
        val connection = URI("http://$address:$PORT$path$query").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeout
            connection.readTimeout = readTimeout
            connection.instanceFollowRedirects = false
            if (method == "POST") {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(file?.length() ?: 0)
                if (file != null) connection.setRequestProperty("Content-Type", "application/pdf")
                connection.outputStream.use { dest -> file?.inputStream()?.use { it.copyTo(dest) } }
            }
            val status = connection.responseCode
            val json = (if (status in 200..299) connection.inputStream else connection.errorStream)?.use { input ->
                val data = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(data.size() + read <= 512 * 1024) { "PC Print sent an oversized response." }
                    data.write(buffer, 0, read)
                }
                runCatching { JSONObject(data.toString("UTF-8")) }.getOrNull()
            }
            require(status in 200..299 && json != null) {
                val detail = json?.string("error")
                detail ?: if (status == 404) "This PC Print version does not support that feature." else "Unexpected PC Print response (HTTP $status)."
            }
            return json
        } finally { connection.disconnect() }
    }

    companion object {
        const val PORT = 8799

        internal fun printOptions(job: Job, printer: String?, tray: String?, key: String): List<Pair<String, String>> {
            require(key.matches(Regex("[A-Za-z0-9_-]{1,60}")))
            require(tray == null || tray.matches(Regex("[0-9]{1,6}")))
            val paper = when (job.options.paper) {
                Paper.LETTER -> "Letter"
                Paper.LEGAL -> "Legal"
                else -> job.options.paper.name
            }
            val duplex = when {
                !job.options.usesDuplex -> "off"
                job.options.shortEdge || job.options.mode == Mode.BOOKLET -> "short"
                else -> "long"
            }
            return listOfNotNull(
                "name" to "NicePrint.pdf", "key" to key, "fit" to "noscale", "paper" to paper,
                "copies" to job.copies.toString(), "duplex" to duplex, printer?.let { "printer" to it },
                tray?.let { "tray" to it }, if (job.options.grayscale) "color" to "mono" else null
            )
        }
    }
}

internal fun JSONObject.string(key: String): String? =
    if (isNull(key)) null else optString(key).trim().take(500).ifEmpty { null }

private fun JSONArray?.objectsAndStrings(): List<Any> =
    this?.let { array -> (0 until array.length()).mapNotNull { array.opt(it) } }.orEmpty()
