package io.github.topgun1111.niceprint

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger

private const val OPERATION = 1
private const val JOB = 2
private const val END = 3
private const val PRINTER = 4
private const val INTEGER = 0x21
private const val BOOLEAN = 0x22
private const val ENUM = 0x23
private const val RESOLUTION = 0x32
private const val RANGE = 0x33
private const val COLLECTION = 0x34
private const val END_COLLECTION = 0x37
private const val NAME = 0x42
private const val KEYWORD = 0x44
private const val URI_VALUE = 0x45
private const val MEMBER = 0x4a

internal data class IppAttribute(val name: String, val values: List<IppValue>) {
    constructor(name: String, value: IppValue) : this(name, listOf(value))
}

internal data class IppValue(val tag: Int, val bytes: ByteArray, val members: List<IppAttribute> = emptyList()) {
    fun text(): String = bytes.toString(Charsets.UTF_8)
    fun number(): Int? = if (tag in listOf(INTEGER, ENUM) && bytes.size == 4)
        DataInputStream(ByteArrayInputStream(bytes)).readInt() else null
    fun resolution(): RasterResolution? = if (tag == RESOLUTION && bytes.size == 9) {
        DataInputStream(ByteArrayInputStream(bytes)).let {
            val x = it.readInt()
            val y = it.readInt()
            when (it.readUnsignedByte()) {
                3 -> RasterResolution(x, y)
                4 -> RasterResolution((x * 2.54f).toInt(), (y * 2.54f).toInt())
                else -> null
            }
        }
    } else null
    fun range(): IntRange? = if (tag == RANGE && bytes.size == 8)
        DataInputStream(ByteArrayInputStream(bytes)).let { it.readInt()..it.readInt() } else null

    companion object {
        fun text(tag: Int, text: String) = IppValue(tag, text.toByteArray(Charsets.UTF_8))
        fun number(value: Int) = IppValue(INTEGER, ByteArrayOutputStream(4).apply { DataOutputStream(this).writeInt(value) }.toByteArray())
        fun flag(value: Boolean) = IppValue(BOOLEAN, byteArrayOf(if (value) 1 else 0))
        fun collection(vararg attributes: IppAttribute) = IppValue(COLLECTION, byteArrayOf(), attributes.toList())
    }
}

internal data class IppGroup(val tag: Int, val attributes: List<IppAttribute>) {
    fun get(name: String): List<IppValue> = attributes.firstOrNull { it.name == name }?.values.orEmpty()
    fun text(name: String): String? = get(name).firstOrNull()?.text()
    fun number(name: String): Int? = get(name).firstOrNull()?.number()
}

internal data class IppResponse(val status: Int, val requestId: Int, val groups: List<IppGroup>)

internal object IppWire {
    fun encode(code: Int, id: Int, groups: List<IppGroup>): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { stream ->
            stream.writeByte(1)
            stream.writeByte(1)
            stream.writeShort(code)
            stream.writeInt(id)
            groups.forEach { group ->
                stream.writeByte(group.tag)
                group.attributes.forEach { attribute ->
                    attribute.values.forEachIndexed { index, value ->
                        stream.value(value, if (index == 0) attribute.name else "")
                    }
                }
            }
            stream.writeByte(END)
        }
        return buffer.toByteArray()
    }

    private fun DataOutputStream.value(value: IppValue, name: String) {
        field(value.tag, name, value.bytes)
        if (value.tag == COLLECTION) {
            value.members.forEach { attribute ->
                field(MEMBER, "", attribute.name.toByteArray())
                attribute.values.forEach { value(it, "") }
            }
            field(END_COLLECTION, "", byteArrayOf())
        }
    }

    private fun DataOutputStream.field(tag: Int, name: String, value: ByteArray) {
        val key = name.toByteArray()
        require(key.size <= 65535 && value.size <= 65535)
        writeByte(tag)
        writeShort(key.size)
        write(key)
        writeShort(value.size)
        write(value)
    }

    fun decode(bytes: ByteArray): IppResponse {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        require(input.readUnsignedByte() in 1..2) { "Unsupported IPP version" }
        input.readUnsignedByte()
        val code = input.readUnsignedShort()
        val id = input.readInt()
        val groups = mutableListOf<IppGroup>()
        var tag = input.readUnsignedByte()
        while (tag != END) {
            require(tag in 1..15) { "Invalid IPP response group" }
            val groupTag = tag
            val attributes = linkedMapOf<String, MutableList<IppValue>>()
            var name = ""
            tag = input.readUnsignedByte()
            while (tag > 15) {
                val key = input.field().toString(Charsets.UTF_8)
                if (key.isNotEmpty()) name = key
                require(name.isNotEmpty()) { "Invalid IPP response attribute" }
                attributes.getOrPut(name, ::mutableListOf).add(input.value(tag, 0))
                tag = input.readUnsignedByte()
            }
            groups += IppGroup(groupTag, attributes.map { IppAttribute(it.key, it.value.toList()) })
        }
        return IppResponse(code, id, groups)
    }

    private fun DataInputStream.field(): ByteArray = ByteArray(readUnsignedShort()).also(::readFully)

    private fun DataInputStream.value(tag: Int, level: Int): IppValue {
        val bytes = field()
        if (tag != COLLECTION) return IppValue(tag, bytes)
        require(level < 8 && bytes.isEmpty()) { "Invalid IPP collection" }
        val members = linkedMapOf<String, MutableList<IppValue>>()
        var name = ""
        while (true) {
            val item = readUnsignedByte()
            require(field().isEmpty()) { "Invalid IPP collection member" }
            if (item == END_COLLECTION) {
                require(field().isEmpty())
                break
            }
            if (item == MEMBER) name = field().toString(Charsets.UTF_8)
            else {
                require(name.isNotEmpty()) { "Unnamed IPP collection member" }
                members.getOrPut(name, ::mutableListOf).add(value(item, level + 1))
            }
        }
        return IppValue(tag, bytes, members.map { IppAttribute(it.key, it.value.toList()) })
    }
}

internal val Paper.ippName: String get() = when (this) {
    Paper.A4 -> "iso_a4_210x297mm"
    Paper.A3 -> "iso_a3_297x420mm"
    Paper.LETTER -> "na_letter_8.5x11in"
    Paper.LEGAL -> "na_legal_8.5x14in"
}

internal val Paper.ippDimensions: Pair<Int, Int> get() = when (this) {
    Paper.A4 -> 21000 to 29700
    Paper.A3 -> 29700 to 42000
    Paper.LETTER -> 21590 to 27940
    Paper.LEGAL -> 21590 to 35560
}

internal data class IppMedia(val paper: Paper, val tray: String?, val margins: Margins?, val width: Int, val length: Int) {
    fun printable(landscape: Boolean): Margins? = margins?.let {
        if (landscape) Margins(it.bottom, it.left, it.top, it.right) else it
    }
}

internal data class IppProfile(
    val name: String, val formats: Set<String>, val sides: Set<String>, val trays: List<String>,
    val papers: List<Paper>, val media: List<IppMedia>, val web: String?, val maxCopies: Int,
    val accepting: Boolean, val jobAttributes: Set<String>, val status: String,
    val rasterTypes: Set<String>, val resolutions: List<RasterResolution>, val sheetBack: String
) {
    fun raster(options: Options): RasterMode? {
        if ("image/pwg-raster" !in formats || (options.usesDuplex && sheetBack !in
                listOf("normal", "flipped", "manual-tumble", "rotated"))) return null
        val gray = when {
            "sgray_8" in rasterTypes && (options.grayscale || "srgb_8" !in rasterTypes) -> true
            "srgb_8" in rasterTypes -> false
            else -> return null
        }
        return resolutions.asSequence().filter { it.x in 72..600 && it.y in 72..600 }
            .map { RasterMode(it, gray, sheetBack) }
            .filter { it.width(options.paper).toLong() * it.height(options.paper) <= 12_000_000 }
            .minByOrNull { kotlin.math.abs(it.resolution.x - 300) + kotlin.math.abs(it.resolution.y - 300) }
    }
    fun media(paper: Paper, tray: String?): IppMedia? =
        media.firstOrNull { it.paper == paper && it.tray == tray } ?: media.firstOrNull { it.paper == paper && it.tray == null }
}
internal data class IppJob(val id: Int, val name: String, val state: Int) {
    val status: String get() = when (state) {
        3 -> "Pending"; 4 -> "Held"; 5 -> "Printing"; 6 -> "Stopped"
        7 -> "Cancelled"; 8 -> "Aborted"; 9 -> "Completed"; else -> "Unknown"
    }
    val active get() = state in 3..6
}

internal class IppClient(address: String, private val timeout: Int = 7000,
                         private val relay: PcShareRelay? = null) {
    val endpoint: URI = URI(address.trim()).let {
        require(it.scheme in listOf("ipp", "ipps") && !it.host.isNullOrBlank() && it.rawUserInfo == null &&
            it.rawQuery == null && it.rawFragment == null && (it.port == -1 || it.port in 1..65535)) {
            "Enter an ipp:// or ipps:// printer address."
        }
        // Cleartext is restricted to an explicitly entered private numeric address.
        if (it.scheme == "ipp") {
            val host = it.host.removePrefix("[").removeSuffix("]")
            require(host.matches(Regex("[0-9]+(\\.[0-9]+){3}")) || ':' in host) {
                "For unencrypted IPP, enter the printer’s local numeric IP address."
            }
            val ip = InetAddress.getByName(host)
            val ula = ip.address.size == 16 && (ip.address[0].toInt() and 0xfe) == 0xfc
            require(ip.isSiteLocalAddress || ip.isLinkLocalAddress || ip.isLoopbackAddress || ula) {
                "Unencrypted IPP requires a local address. Use IPPS for other printers."
            }
        }
        URI(it.scheme, null, it.host, if (it.port == -1) 631 else it.port,
            it.path.ifBlank { "/ipp/print" }, null, null)
    }
    val connectionAddress: String get() = relay?.address ?: endpoint.toASCIIString()
    private val transport = relay?.transport ?: URI(if (endpoint.scheme == "ipps") "https" else "http",
        null, endpoint.host, endpoint.port, endpoint.path, null, null)
    private val nextId = AtomicInteger(1)

    fun info(): IppProfile {
        val group = request(0x000b, listOf(requested(
            "printer-name", "printer-more-info", "printer-is-accepting-jobs", "printer-state", "printer-state-reasons",
            "document-format-supported", "sides-supported", "copies-supported", "media-supported",
            "media-source-supported", "media-col-database", "media-col-ready", "job-creation-attributes-supported",
            "pwg-raster-document-type-supported", "pwg-raster-document-resolution-supported", "pwg-raster-document-sheet-back"
        ))).groups.firstOrNull { it.tag == PRINTER } ?: error("Printer capabilities are unavailable.")
        fun strings(key: String) = group.get(key).map(IppValue::text).toSet()
        val media = (group.get("media-col-database") + group.get("media-col-ready")).mapNotNull(::media)
        val sources = (strings("media-source-supported") + media.mapNotNull(IppMedia::tray))
            .filter { it.isNotBlank() && it != "auto" }.sorted()
        return IppProfile(group.text("printer-name") ?: endpoint.host, strings("document-format-supported"),
            strings("sides-supported"), sources, Paper.entries.filter { it.ippName in strings("media-supported") ||
                media.any { value -> value.paper == it } }, media,
            group.text("printer-more-info")?.takeIf { safeWebAddress(it) },
            group.get("copies-supported").firstOrNull()?.range()?.last?.coerceIn(1, 999) ?: 1,
            group.get("printer-is-accepting-jobs").firstOrNull()?.bytes?.firstOrNull()?.toInt() != 0,
            strings("job-creation-attributes-supported"),
            when (group.number("printer-state")) { 3 -> "Idle"; 4 -> "Printing"; 5 -> "Stopped"; else -> "Unknown" },
            strings("pwg-raster-document-type-supported"), group.get("pwg-raster-document-resolution-supported").mapNotNull { it.resolution() },
            group.text("pwg-raster-document-sheet-back").orEmpty())
    }

    fun print(file: File, job: Job, profile: IppProfile, tray: String?, format: String = "application/pdf"): Int? {
        require(profile.accepting) { "The printer is not accepting jobs." }
        require(format in profile.formats || (format == "application/pdf" && profile.formats.isEmpty())) { "This printer does not accept the rendered document format." }
        require(job.copies <= profile.maxCopies) { "The printer supports up to ${profile.maxCopies} copies." }
        require(profile.papers.isEmpty() || job.options.paper in profile.papers) { "The selected paper is unavailable." }
        require(tray == null || tray in profile.trays) { "The selected paper source is no longer available." }
        val sides = when {
            !job.options.usesDuplex -> "one-sided"
            job.options.shortEdge || job.options.mode == Mode.BOOKLET -> "two-sided-short-edge"
            else -> "two-sided-long-edge"
        }
        require(!job.options.usesDuplex || sides in profile.sides) { "The printer does not offer this duplex setting." }
        val paper = job.options.paper
        val template = mutableListOf<IppAttribute>()
        if (job.copies > 1 || "copies" in profile.jobAttributes) template += IppAttribute("copies", IppValue.number(job.copies))
        if (profile.sides.isNotEmpty()) template += keyword("sides", sides)
        if (tray == null) template += keyword("media", paper.ippName)
        else {
            require(profile.jobAttributes.isEmpty() || "media-col" in profile.jobAttributes) { "The printer does not accept tray selection." }
            val size = profile.media(paper, tray)?.let { it.width to it.length } ?: paper.ippDimensions
            template += IppAttribute("media-col", IppValue.collection(
                IppAttribute("media-size", IppValue.collection(
                    IppAttribute("x-dimension", IppValue.number(size.first)),
                    IppAttribute("y-dimension", IppValue.number(size.second))
                )), keyword("media-source", tray)
            ))
        }
        if ("print-scaling" in profile.jobAttributes) template += keyword("print-scaling", "none")
        val response = request(0x0002, listOf(text(NAME, "job-name", "NicePrint"),
            text(0x49, "document-format", format), IppAttribute("ipp-attribute-fidelity", IppValue.flag(true))),
            template, file)
        require(response.status == 0) { "Printer accepted the job with changes (IPP 0x${response.status.toString(16)}). Check the queue before retrying." }
        return response.groups.firstOrNull { it.tag == JOB }?.number("job-id")
    }

    fun jobs(): List<IppJob> = request(0x000a, listOf(
        IppAttribute("my-jobs", IppValue.flag(true)), keyword("which-jobs", "not-completed"),
        IppAttribute("limit", IppValue.number(50)), requested("job-id", "job-name", "job-state")
    )).groups.filter { it.tag == JOB }.mapNotNull { row ->
        IppJob(row.number("job-id") ?: return@mapNotNull null, row.text("job-name") ?: "Print job", row.number("job-state") ?: 0)
    }

    fun cancel(id: Int) {
        require(id > 0)
        request(0x0008, listOf(IppAttribute("job-id", IppValue.number(id))))
    }

    private fun request(operation: Int, fields: List<IppAttribute>, template: List<IppAttribute> = emptyList(),
                        file: File? = null): IppResponse {
        val id = nextId.getAndIncrement()
        val operationFields = listOf(text(0x47, "attributes-charset", "utf-8"),
            text(0x48, "attributes-natural-language", "en"), text(URI_VALUE, "printer-uri", endpoint.toASCIIString()),
            text(NAME, "requesting-user-name", "NicePrint"))
        val groups = listOf(IppGroup(OPERATION, operationFields + fields)) +
            if (template.isEmpty()) emptyList() else listOf(IppGroup(JOB, template))
        val request = IppWire.encode(operation, id, groups)
        val connection = transport.toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = timeout
            connection.readTimeout = if (file == null) timeout else 30000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", "application/ipp")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(request.size.toLong() + (file?.length() ?: 0))
            connection.outputStream.use { output ->
                output.write(request)
                file?.inputStream()?.use { it.copyTo(output) }
            }
            require(connection.responseCode == 200) { "Printer returned HTTP ${connection.responseCode}." }
            require(connection.contentType?.substringBefore(';')?.trim() == "application/ipp") { "Address did not return IPP." }
            val buffer = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val bytes = ByteArray(8192)
                while (true) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    require(buffer.size() + count <= 4 * 1024 * 1024) { "Printer response is too large." }
                    buffer.write(bytes, 0, count)
                }
            }
            val response = IppWire.decode(buffer.toByteArray())
            require(response.requestId == id) { "Printer returned a mismatched IPP response." }
            require(response.status in 0..0xff) {
                response.groups.firstOrNull { it.tag == OPERATION }?.text("status-message")?.take(160)
                    ?: "Printer rejected the operation (IPP 0x${response.status.toString(16)})."
            }
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun media(data: IppValue): IppMedia? {
        val group = IppGroup(PRINTER, data.members)
        val size = IppGroup(PRINTER, group.get("media-size").firstOrNull()?.members.orEmpty())
        val x = size.number("x-dimension") ?: return null
        val y = size.number("y-dimension") ?: return null
        val paper = Paper.entries.firstOrNull { it.ippDimensions == (x to y) } ?: return null
        val margin = listOf("left", "top", "right", "bottom").map { group.number("media-$it-margin") }
        val printable = if (margin.all { it != null && it in 0..5000 }) margin.map { it!! * 72f / 2540f }
            .let { Margins(it[0], it[1], it[2], it[3]) } else null
        return IppMedia(paper, group.text("media-source"), printable, x, y)
    }

    private fun requested(vararg attributes: String) = IppAttribute("requested-attributes", attributes.map { IppValue.text(KEYWORD, it) })
    private fun keyword(name: String, value: String) = text(KEYWORD, name, value)
    private fun text(tag: Int, name: String, value: String) = IppAttribute(name, IppValue.text(tag, value))

    companion object {
        fun fromAddress(address: String): IppClient {
            if (!address.startsWith("pcshare://")) return IppClient(address)
            val relay = PcShareRelay.parse(address)
            return IppClient(relay.printerUri.toASCIIString(), relay = relay)
        }
        fun safeWebAddress(address: String) = runCatching {
            val url = URI(address)
            url.scheme in listOf("http", "https") && !url.host.isNullOrBlank() && url.rawUserInfo == null
        }.getOrDefault(false)
    }
}
