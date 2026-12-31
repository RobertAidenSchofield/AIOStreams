package io.github.viren070.aiostreams.iptv

import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import org.xmlpull.v1.XmlPullParser as Xml

internal data class M3uHeader(
    val epgUrls: List<String> = emptyList(),
    val catchupMode: String = "",
    val catchupSource: String = "",
    val catchupDays: Int = 0,
    val catchupCorrectionHours: Double = 0.0,
)

internal data class ParsedChannel(
    val extId: String,
    val tvgId: String,
    val tvgName: String,
    val name: String,
    val number: String,
    val group: String,
    val logo: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val catchupDays: Int = 0,
    val catchupTemplate: String = "",
    val catchupZoneMinutes: Int = 0,
)

internal data class XmltvChannel(
    val id: String,
    val displayNames: List<String>,
    val icon: String,
)

internal data class XmltvProgram(
    val channelId: String,
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val subtitle: String,
    val description: String,
    val category: String,
    val icon: String,
)

internal fun isAllowedWebUrl(value: String): Boolean = runCatching {
    val u = URI(value)
    u.scheme?.lowercase(Locale.US) in setOf("http", "https") && !u.host.isNullOrBlank()
}.getOrDefault(false)

internal fun isAllowedStreamUrl(value: String): Boolean = runCatching {
    val u = URI(value)
    u.scheme?.lowercase(Locale.US) in setOf("http", "https", "rtmp", "rtmps", "rtsp") && !u.host.isNullOrBlank()
}.getOrDefault(false)

internal fun boundedStream(raw: InputStream, limit: Long): InputStream {
    val buffered = BufferedInputStream(raw, 32 * 1024)
    buffered.mark(4)
    val b0 = buffered.read()
    val b1 = buffered.read()
    val b2 = buffered.read()
    val b3 = buffered.read()
    buffered.reset()
    val unpacked: InputStream = when {
        b0 == 0x1f && b1 == 0x8b -> GZIPInputStream(buffered, 32 * 1024)
        b0 == 0x50 && b1 == 0x4b && b2 == 0x03 && b3 == 0x04 -> {
            val zip = ZipInputStream(buffered)
            var found = false
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && (entry.name.endsWith(".xml", ignoreCase = true) || entry.name.endsWith(".xmltv", ignoreCase = true) || !entry.name.contains('/'))) {
                    found = true
                    break
                }
            }
            if (!found) error("ZIP archive contains no readable XMLTV file")
            zip
        }
        else -> buffered
    }
    return object : FilterInputStream(unpacked) {
        private var left = limit
        override fun read(): Int = super.read().also {
            if (it >= 0) {
                left--
                check(left >= 0) { "Source exceeds size limit" }
            }
        }

        override fun read(buf: ByteArray, off: Int, len: Int): Int = super.read(buf, off, len).also {
            if (it > 0) {
                left -= it
                check(left >= 0) { "Source exceeds size limit" }
            }
        }
    }
}

/**
 * Streaming XML sanitizer for real-world IPTV XMLTV feeds:
 * - Skips UTF-8 BOM and stray leading bytes before `<`
 * - Replaces illegal XML 1.0 control characters with spaces
 * - Fixes unescaped bare `&` and common HTML named entities (`&nbsp;`, `&rsquo;`, etc.)
 *   that otherwise crash Android's `KXmlParser.nextToken()` mid-guide.
 */
private class SanitizingXmlReader(private val source: Reader) : Reader() {
    private val inBuf = CharArray(16 * 1024)
    private var inPos = 0
    private var inLen = 0
    private var eof = false
    private var started = false
    private var pushback = -1
    private val pending = StringBuilder(32)
    private var pendingPos = 0

    private fun nextChar(): Int {
        if (pushback >= 0) {
            val c = pushback
            pushback = -1
            return c
        }
        if (inPos >= inLen) {
            if (eof) return -1
            val n = source.read(inBuf)
            if (n <= 0) {
                eof = true
                return -1
            }
            inPos = 0
            inLen = n
        }
        return inBuf[inPos++].code
    }

    private fun peekPending(): Int =
        if (pendingPos < pending.length) pending[pendingPos++].code else -1

    private fun queue(text: String) {
        pending.setLength(0)
        pendingPos = 0
        pending.append(text)
    }

    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        var written = 0
        while (written < len) {
            val p = peekPending()
            if (p >= 0) {
                cbuf[off + written++] = p.toChar()
                continue
            }
            val ch = nextChar()
            if (ch < 0) return if (written == 0) -1 else written
            if (!started) {
                // Skip BOM, whitespace, or accidental non-XML preamble before the first `<`.
                if (ch == 0xFEFF || ch != '<'.code) continue
                started = true
            }
            if (ch == '&'.code) {
                val ent = StringBuilder(12)
                var closed = false
                while (ent.length < 12) {
                    val c = nextChar()
                    if (c < 0) break
                    if (c == ';'.code) {
                        closed = true
                        break
                    }
                    val cc = c.toChar()
                    if (cc.isLetterOrDigit() || cc == '#') {
                        ent.append(cc)
                    } else {
                        pushback = c
                        break
                    }
                }
                val name = ent.toString()
                val replacement = if (closed) resolveEntity(name) else null
                if (replacement != null) {
                    queue(replacement)
                } else {
                    // Escape bare `&` so KXmlParser does not abort on `Law & Order`.
                    val sb = StringBuilder(name.length + 8).append("&amp;").append(name)
                    if (closed) sb.append(';')
                    queue(sb.toString())
                }
                continue
            }
            cbuf[off + written++] = sanitizeChar(ch)
        }
        return written
    }

    private fun sanitizeChar(ch: Int): Char = when {
        ch == 0x09 || ch == 0x0A || ch == 0x0D -> ch.toChar()
        ch < 0x20 || ch == 0xFFFE || ch == 0xFFFF -> ' '
        else -> ch.toChar()
    }

    private fun resolveEntity(name: String): String? {
        if (name.isEmpty()) return null
        if (name in XML_BUILTINS) return "&$name;"
        if (name.startsWith("#")) {
            val code = if (name.length > 2 && (name[1] == 'x' || name[1] == 'X')) {
                name.substring(2).toIntOrNull(16)
            } else {
                name.substring(1).toIntOrNull(10)
            } ?: return null
            if (code == 0x09 || code == 0x0A || code == 0x0D || (code >= 0x20 && code <= 0x10FFFF && code != 0xFFFE && code != 0xFFFF)) {
                return "&$name;"
            }
            return " "
        }
        return HTML_ENTITIES[name.lowercase(Locale.US)]
    }

    override fun close() {
        source.close()
    }

    private companion object {
        val XML_BUILTINS = setOf("amp", "lt", "gt", "quot", "apos")
        val HTML_ENTITIES = mapOf(
            "nbsp" to " ",
            "copy" to "©",
            "reg" to "®",
            "trade" to "™",
            "ndash" to "–",
            "mdash" to "—",
            "lsquo" to "‘",
            "rsquo" to "’",
            "ldquo" to "“",
            "rdquo" to "”",
            "hellip" to "…",
            "bull" to "•",
            "middot" to "·",
            "euro" to "€",
            "pound" to "£",
            "eacute" to "é",
            "egrave" to "è",
            "aacute" to "á",
            "iacute" to "í",
            "oacute" to "ó",
            "uacute" to "ú",
            "ntilde" to "ñ",
            "uuml" to "ü",
            "ouml" to "ö",
            "auml" to "ä",
            "ccedil" to "ç",
        )
    }
}

/** Derives an Xtream `xmltv.php` URL when a user adds an Xtream `get.php` M3U link without a guide URL. */
internal fun deriveXtreamEpgFromM3u(m3uUrl: String): String? = runCatching {
    val u = URI(m3uUrl)
    val path = u.rawPath.orEmpty()
    if (!path.endsWith("/get.php", ignoreCase = true) && !path.equals("/get.php", ignoreCase = true)) return null
    val query = u.rawQuery.orEmpty()
    if (query.isBlank()) return null
    var user: String? = null
    var pass: String? = null
    for (part in query.split('&')) {
        val idx = part.indexOf('=')
        if (idx <= 0) continue
        val k = part.substring(0, idx).lowercase(Locale.US)
        val v = URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        if (k == "username") user = v
        else if (k == "password") pass = v
    }
    if (user.isNullOrBlank() || pass.isNullOrBlank()) return null
    val basePath = path.replace(Regex("""/get\.php$""", RegexOption.IGNORE_CASE), "")
    val port = if (u.port > 0) ":${u.port}" else ""
    val encUser = java.net.URLEncoder.encode(user, "UTF-8")
    val encPass = java.net.URLEncoder.encode(pass, "UTF-8")
    "${u.scheme.lowercase(Locale.US)}://${u.host}$port$basePath/xmltv.php?username=$encUser&password=$encPass"
}.getOrNull()

private val ATTR_REGEX = Regex("""([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"',]+))""")

private fun playlistAttributes(line: String) = ATTR_REGEX.findAll(line).associate { match ->
    val value = match.groups[2] ?: match.groups[3] ?: match.groups[4]!!
    match.groupValues[1].lowercase(Locale.US) to value.value.trim()
}

private val FLUSSONIC_REGEX = Regex("""^(https?://[^/]+)/(.*)/([^/]*)(mpegts|\.m3u8)$""", RegexOption.IGNORE_CASE)
private val FLUSSONIC_ANY_REGEX = Regex("""^(https?://[^/]+)/(.*)/[^/]*$""", RegexOption.IGNORE_CASE)
private val XTREAM_URL_REGEX = Regex("""^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/([^/.]+)(\.m3u8?|\.ts)?$""", RegexOption.IGNORE_CASE)
private val CATCHUP_TOKEN = Regex("""\$\{\(([be])\)([^{}]*)\}|\$?\{(utc|start|utcend|end|lutc|now|timestamp|duration|offset|[YmdHMS])(?::([^{}]*))?\}""")
private val NOW_TOKEN = Regex("""\{lutc\}|\$\{(?:now|timestamp)\}""")
private val NON_ALNUM = Regex("""[^\p{L}\p{N}]+""")
private val XMLTV_TIME_REGEX = Regex("""^(\d{4})-?(\d{2})-?(\d{2})[T\s]?(\d{2}):?(\d{2})(?::?(\d{2}))?(?:\.\d+)?\s*(?:([+-])(\d{2}):?(\d{2})|Z|UTC|GMT)?$""", RegexOption.IGNORE_CASE)
private val ISO_TIME_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})(?::(\d{2}))?(?:\.\d+)?(?:Z|([+-])(\d{2}):?(\d{2}))$""")
private val UTC_TZ: TimeZone = TimeZone.getTimeZone("UTC")

internal fun formatIsoUtc(epochMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = UTC_TZ }.format(Date(epochMs))

internal fun parseIsoUtc(raw: String?): Long? {
    val m = raw?.trim()?.let(ISO_TIME_REGEX::matchEntire) ?: return null
    val cal = GregorianCalendar(UTC_TZ).apply {
        clear()
        set(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt() - 1,
            m.groupValues[3].toInt(),
            m.groupValues[4].toInt(),
            m.groupValues[5].toInt(),
            m.groupValues[6].toIntOrNull() ?: 0,
        )
    }
    val sign = m.groupValues[7]
    if (sign.isNotEmpty()) {
        val offsetMin = m.groupValues[8].toInt() * 60 + m.groupValues[9].toInt()
        val delta = if (sign == "+") -offsetMin else offsetMin
        cal.add(Calendar.MINUTE, delta)
    }
    return cal.timeInMillis
}

private fun appendQuery(url: String, source: String): String {
    if (!source.startsWith("?") && !source.startsWith("&")) return url + source
    val base = url.trimEnd('?', '&')
    val sep = if ('?' in base) '&' else '?'
    return "$base$sep${source.substring(1)}"
}

/** Builds a catch-up template matching Kodi IPTV Simple / TiviMate / Flussonic / Xtream conventions. */
internal fun buildCatchupTemplate(mode: String, source: String, url: String): String? {
    if (source.contains("{catchup-id}")) return null
    return when (mode.trim().lowercase(Locale.US)) {
        "default" -> when {
            Regex("""^[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE).containsMatchIn(source) ->
                source.takeIf(::isAllowedStreamUrl)
            source.isNotBlank() -> appendQuery(url, source)
            else -> null
        }
        "append" -> source.takeIf { it.isNotBlank() }?.let { appendQuery(url, it) }
        "shift", "timeshift" -> appendQuery(url, "?utc={utc}&lutc={lutc}")
        "flussonic", "flussonic-hls", "flussonic-ts", "fs" -> {
            val ts = mode.endsWith("-ts", ignoreCase = true) || mode.equals("fs", ignoreCase = true)
            val q = url.indexOf('?')
            val path = if (q < 0) url else url.substring(0, q)
            val query = if (q < 0) "" else url.substring(q)
            if (query.isNotEmpty() && !Regex("""^\?.+=.+""").matches(query)) return null
            val m = FLUSSONIC_REGEX.matchEntire(path)
            if (m != null) {
                val host = m.groupValues[1]
                val ch = m.groupValues[2]
                val list = m.groupValues[3]
                val type = m.groupValues[4].lowercase(Locale.US)
                if (type == "mpegts") "$host/$ch/timeshift_abs-\${start}.ts$query"
                else if (list == "index") "$host/$ch/timeshift_rel-{offset:1}.m3u8$query"
                else "$host/$ch/$list-timeshift_rel-{offset:1}.m3u8$query"
            } else {
                val any = FLUSSONIC_ANY_REGEX.matchEntire(path) ?: return null
                val host = any.groupValues[1]
                val ch = any.groupValues[2]
                if (ts) "$host/$ch/timeshift_abs-\${start}.ts$query"
                else "$host/$ch/timeshift_rel-{offset:1}.m3u8$query"
            }
        }
        "xc" -> {
            val m = XTREAM_URL_REGEX.matchEntire(url) ?: return null
            val host = m.groupValues[1]
            val user = m.groupValues[2]
            val pass = m.groupValues[3]
            val id = m.groupValues[4]
            val ext = m.groupValues[5].ifEmpty { ".ts" }
            "$host/timeshift/$user/$pass/{duration:60}/{Y}-{m}-{d}:{H}-{M}/$id$ext"
        }
        else -> null
    }
}

private fun utcFields(epochSec: Long): Map<String, String> {
    val cal = GregorianCalendar(UTC_TZ).apply { timeInMillis = epochSec * 1000L }
    val y = "%04d".format(Locale.US, cal.get(Calendar.YEAR))
    val mo = "%02d".format(Locale.US, cal.get(Calendar.MONTH) + 1)
    val d = "%02d".format(Locale.US, cal.get(Calendar.DAY_OF_MONTH))
    val h = "%02d".format(Locale.US, cal.get(Calendar.HOUR_OF_DAY))
    val mi = "%02d".format(Locale.US, cal.get(Calendar.MINUTE))
    val s = "%02d".format(Locale.US, cal.get(Calendar.SECOND))
    return mapOf(
        "Y" to y, "m" to mo, "d" to d, "H" to h, "M" to mi, "S" to s,
        "yyyy" to y, "MM" to mo, "dd" to d, "HH" to h, "mm" to mi, "ss" to s,
    )
}

internal fun fillCatchupTemplate(
    template: String,
    startSec: Long,
    endSec: Long,
    zoneMinutes: Int = 0,
    nowSec: Long = System.currentTimeMillis() / 1000L,
): String {
    fun localFields(sec: Long) = utcFields(sec + zoneMinutes * 60L)
    val timestamps = mapOf(
        "utc" to startSec,
        "start" to startSec,
        "utcend" to endSec,
        "end" to endSec,
        "lutc" to nowSec,
        "now" to nowSec,
        "timestamp" to nowSec,
    )
    return CATCHUP_TOKEN.replace(template) { m ->
        val edge = m.groupValues[1]
        val javaFmt = m.groupValues[2]
        val name = m.groupValues[3]
        val arg = m.groupValues[4]
        when {
            edge.isNotEmpty() -> {
                val f = localFields(if (edge == "b") startSec else endSec)
                Regex("yyyy|MM|dd|HH|mm|ss").replace(javaFmt) { f[it.value] ?: it.value }
            }
            name == "duration" || name == "offset" -> {
                val raw = if (name == "duration") endSec - startSec else nowSec - startSec
                val div = arg.toLongOrNull()?.takeIf { it > 0 } ?: 1L
                (raw / div).coerceAtLeast(0L).toString()
            }
            name in timestamps -> {
                val value = timestamps[name]!!
                if (arg.isEmpty()) value.toString()
                else {
                    val f = localFields(value)
                    Regex("[YmdHMS]").replace(arg) { f[it.value] ?: it.value }
                }
            }
            else -> localFields(startSec)[name] ?: m.value
        }
    }
}

internal fun fillLiveNow(url: String, nowSec: Long = System.currentTimeMillis() / 1000L): String =
    NOW_TOKEN.replace(url, nowSec.toString())

/**
 * Parses an M3U/M3U8 channel playlist with header EPG discovery, catch-up attributes,
 * `#EXTGRP`, `#EXTVLCOPT`, and `#KODIPROP` headers.
 */
internal fun parseM3u(
    input: InputStream,
    baseUrl: String,
    defaultHeaders: Map<String, String> = emptyMap(),
    onHeader: (M3uHeader) -> Unit = {},
    onChannel: (ParsedChannel) -> Unit,
) {
    var header = M3uHeader()
    var headerEmitted = false
    var metaLine = ""
    var extGrp = ""
    val pendingHeaders = linkedMapOf<String, String>()
    var count = 0

    boundedStream(input, 32L shl 20).bufferedReader(Charsets.UTF_8).forEachLine { rawLine ->
        val line = rawLine.trim().removePrefix("\uFEFF")
        require(line.length <= 32768) { "Playlist line too long" }
        when {
            line.startsWith("#EXT-X-TARGETDURATION") || line.startsWith("#EXTINF:") && line.contains("#EXT-X-") ->
                error("Media playlist instead of channel list")
            line.startsWith("#EXT-X-MEDIA-SEQUENCE") || line.startsWith("#EXT-X-STREAM-INF") ->
                error("Media playlist instead of channel list")
            line.startsWith("#EXTM3U") -> {
                val attrs = playlistAttributes(line)
                val rawEpg = (attrs["url-tvg"] ?: attrs["x-tvg-url"] ?: attrs["tvg-url"]).orEmpty()
                val epgUrls = rawEpg.split(',', ' ')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .mapNotNull { candidate ->
                        if (isAllowedWebUrl(candidate)) candidate
                        else if (isAllowedWebUrl(baseUrl)) runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrNull()?.takeIf(::isAllowedWebUrl)
                        else null
                    }
                    .distinct()
                header = M3uHeader(
                    epgUrls = epgUrls,
                    catchupMode = attrs["catchup"].orEmpty(),
                    catchupSource = attrs["catchup-source"].orEmpty(),
                    catchupDays = (attrs["catchup-days"] ?: attrs["timeshift"])?.toIntOrNull()?.coerceIn(0, 30) ?: 0,
                    catchupCorrectionHours = attrs["catchup-correction"]?.toDoubleOrNull() ?: 0.0,
                )
                if (!headerEmitted) {
                    headerEmitted = true
                    onHeader(header)
                }
            }
            line.startsWith("#EXTINF:") -> {
                metaLine = line
                extGrp = ""
                pendingHeaders.clear()
            }
            line.startsWith("#EXTGRP:") -> {
                extGrp = line.substringAfter("#EXTGRP:").trim()
            }
            line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                val opt = line.substringAfter(':')
                when {
                    opt.startsWith("http-user-agent=", ignoreCase = true) ->
                        pendingHeaders["User-Agent"] = opt.substringAfter('=').trim()
                    opt.startsWith("http-referrer=", ignoreCase = true) ->
                        pendingHeaders["Referer"] = opt.substringAfter('=').trim()
                }
            }
            line.startsWith("#KODIPROP:inputstream.adaptive.stream_headers=", ignoreCase = true) -> {
                val raw = line.substringAfter('=')
                for (pair in raw.split('&')) {
                    val idx = pair.indexOf('=')
                    if (idx > 0) {
                        val k = pair.substring(0, idx).trim()
                        val v = pair.substring(idx + 1).trim()
                        if (k.isNotEmpty() && v.isNotEmpty()) pendingHeaders[k] = v
                    }
                }
            }
            line.isNotEmpty() && !line.startsWith("#") && metaLine.isNotEmpty() -> {
                val attrs = playlistAttributes(metaLine)
                val displayName = ATTR_REGEX.replace(metaLine, "").substringAfter(',', "").trim()
                    .ifEmpty { attrs["tvg-name"].orEmpty() }
                val channelHeaders = linkedMapOf<String, String>().apply {
                    putAll(defaultHeaders)
                    putAll(pendingHeaders)
                }
                val group = (attrs["group-title"]?.takeIf { it.isNotEmpty() } ?: extGrp).take(120)
                val tvgId = attrs["tvg-id"].orEmpty().take(200)
                val tvgName = attrs["tvg-name"].orEmpty().take(200)
                val logo = attrs["tvg-logo"].orEmpty().take(500).takeIf(::isAllowedWebUrl).orEmpty()
                val number = (attrs["tvg-chno"] ?: attrs["channel-number"] ?: attrs["chno"]).orEmpty().trim().take(24)

                val catchupMode = attrs["catchup"]?.ifEmpty { null } ?: header.catchupMode
                val catchupSource = attrs["catchup-source"]?.ifEmpty { null } ?: header.catchupSource
                val catchupDays = (attrs["catchup-days"] ?: attrs["timeshift"])?.toIntOrNull()?.coerceIn(0, 30)
                    ?: header.catchupDays
                val catchupCorr = attrs["catchup-correction"]?.toDoubleOrNull() ?: header.catchupCorrectionHours

                metaLine = ""
                extGrp = ""
                pendingHeaders.clear()

                val resolvedUrl = if (isAllowedStreamUrl(line)) line
                else if (isAllowedWebUrl(baseUrl)) runCatching { URI(baseUrl).resolve(line).toString() }.getOrNull() ?: return@forEachLine
                else return@forEachLine

                if (isAllowedStreamUrl(resolvedUrl) && displayName.isNotBlank()) {
                    require(++count <= 50_000) { "Playlist exceeds 50,000 channel limit" }
                    val template = if (catchupDays > 0 && catchupMode.isNotEmpty()) {
                        buildCatchupTemplate(catchupMode, catchupSource, resolvedUrl).orEmpty()
                    } else ""
                    val extId = tvgId.ifEmpty { "${group}|${displayName}|$count" }
                    onChannel(
                        ParsedChannel(
                            extId = extId,
                            tvgId = tvgId,
                            tvgName = tvgName,
                            name = displayName.take(200),
                            number = number,
                            group = group,
                            logo = logo,
                            url = resolvedUrl,
                            headers = channelHeaders,
                            catchupDays = if (template.isNotEmpty()) catchupDays else 0,
                            catchupTemplate = template,
                            catchupZoneMinutes = (catchupCorr * 60.0).toInt(),
                        )
                    )
                }
            }
        }
    }
    require(count > 0) { "No valid channels found in playlist" }
}

internal fun parseXmltvTime(raw: String?): Long? = runCatching {
    val m = raw?.trim()?.let(XMLTV_TIME_REGEX::matchEntire) ?: return null
    val cal = GregorianCalendar(UTC_TZ).apply {
        clear()
        set(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt() - 1,
            m.groupValues[3].toInt(),
            m.groupValues[4].toInt(),
            m.groupValues[5].toInt(),
            m.groupValues[6].toIntOrNull() ?: 0,
        )
    }
    val sign = m.groupValues[7]
    if (sign.isNotEmpty()) {
        val offsetMin = m.groupValues[8].toInt() * 60 + m.groupValues[9].toInt()
        val delta = if (sign == "+") -offsetMin else offsetMin
        cal.add(Calendar.MINUTE, delta)
    }
    cal.timeInMillis
}.getOrNull()

/**
 * Streaming XMLTV parser (plain XML or GZIP) with XXE protection.
 * Extracts both `<channel>` metadata (for name-based EPG matching) and `<programme>` entries.
 */
internal fun parseXmltv(
    xml: Xml,
    input: InputStream,
    nowMs: Long,
    pastWindowMs: Long = 7L * 86_400_000L,
    futureWindowMs: Long = 7L * 86_400_000L,
    onChannel: (XmltvChannel) -> Unit = {},
    onProgram: (XmltvProgram) -> Unit,
) {
    if (xml.getFeature(Xml.FEATURE_PROCESS_DOCDECL)) {
        xml.setFeature(Xml.FEATURE_PROCESS_DOCDECL, false)
    }
    val reader = SanitizingXmlReader(InputStreamReader(boundedStream(input, 256L shl 20), Charsets.UTF_8))
    xml.setInput(reader)

    var inChannel = false
    var chId = ""
    val chNames = mutableListOf<String>()
    var chIcon = ""

    var inProgramme = false
    var progCh = ""
    var progStart: Long? = null
    var progEnd: Long? = null
    var progTitle = ""
    var progSubtitle = ""
    var progDesc = ""
    var progCat = ""
    var progIcon = ""

    var textTarget = ""
    // XMLTV stop is optional. Keep only the last unfinished listing per channel.
    val pending = mutableMapOf<String, XmltvProgram>()
    val minEnd = nowMs - pastWindowMs
    val maxStart = nowMs + futureWindowMs

    while (true) {
        when (xml.nextToken()) {
            Xml.END_DOCUMENT -> break
            Xml.DOCDECL -> require(!xml.text.orEmpty().contains("<!ENTITY", ignoreCase = true)) {
                "XMLTV entities are not allowed"
            }
            Xml.START_TAG -> {
                require(xml.depth <= 40) { "XMLTV nesting too deep" }
                when (xml.name) {
                    "channel" -> {
                        inChannel = true
                        chId = xml.getAttributeValue(null, "id").orEmpty().trim()
                        chNames.clear()
                        chIcon = ""
                    }
                    "display-name" -> if (inChannel) {
                        textTarget = "display-name"
                        chNames.add("")
                    }
                    "programme" -> {
                        inProgramme = true
                        progCh = xml.getAttributeValue(null, "channel").orEmpty().trim()
                        progStart = parseXmltvTime(xml.getAttributeValue(null, "start"))
                        progEnd = parseXmltvTime(xml.getAttributeValue(null, "stop"))
                        progTitle = ""
                        progSubtitle = ""
                        progDesc = ""
                        progCat = ""
                        progIcon = ""
                    }
                    "title" -> if (inProgramme && progTitle.isEmpty()) textTarget = "title"
                    "sub-title" -> if (inProgramme && progSubtitle.isEmpty()) textTarget = "sub-title"
                    "desc" -> if (inProgramme && progDesc.isEmpty()) textTarget = "desc"
                    "category" -> if (inProgramme && progCat.isEmpty()) textTarget = "category"
                    "icon" -> {
                        val src = xml.getAttributeValue(null, "src").orEmpty().trim()
                        if (isAllowedWebUrl(src)) {
                            if (inChannel && chIcon.isEmpty()) chIcon = src.take(500)
                            if (inProgramme && progIcon.isEmpty()) progIcon = src.take(500)
                        }
                    }
                }
            }
            Xml.CDSECT, Xml.ENTITY_REF, Xml.TEXT -> {
                val chunk = xml.text.orEmpty()
                if (chunk.isNotEmpty()) {
                    when (textTarget) {
                        "display-name" -> if (chNames.isNotEmpty()) {
                            chNames[chNames.lastIndex] = (chNames.last() + chunk).take(200)
                        }
                        "title" -> progTitle = (progTitle + chunk).take(300)
                        "sub-title" -> progSubtitle = (progSubtitle + chunk).take(300)
                        "desc" -> progDesc = (progDesc + chunk).take(1200)
                        "category" -> progCat = (progCat + chunk).take(100)
                    }
                }
            }
            Xml.END_TAG -> when (xml.name) {
                "display-name", "title", "sub-title", "desc", "category" -> textTarget = ""
                "channel" -> {
                    if (inChannel && chId.isNotEmpty()) {
                        onChannel(XmltvChannel(chId, chNames.map { it.trim() }.filter { it.isNotEmpty() }, chIcon))
                    }
                    inChannel = false
                    textTarget = ""
                }
                "programme" -> {
                    val s = progStart
                    val e = progEnd
                    val title = progTitle.trim()
                    if (inProgramme && s != null && progCh.isNotEmpty()) {
                        pending.remove(progCh)?.let { previous ->
                            if (s > previous.startMs && s > minEnd) onProgram(previous.copy(endMs = s))
                        }
                        if (title.isNotEmpty() && s < maxStart && (e == null || (e > s && e > minEnd))) {
                            val program = XmltvProgram(
                                channelId = progCh,
                                startMs = s,
                                endMs = e ?: 0L,
                                title = title,
                                subtitle = progSubtitle.trim().takeUnless { it.equals(title, ignoreCase = true) }.orEmpty(),
                                description = progDesc.trim(),
                                category = progCat.trim(),
                                icon = progIcon,
                            )
                            if (e == null) pending[progCh] = program else onProgram(program)
                        }
                    }
                    inProgramme = false
                    textTarget = ""
                }
            }
        }
    }
}

private val QUALITY_SUFFIX = Regex("""@(sd|hd|fhd|uhd|4k|hevc|raw|vip)$""")
private val LEADING_TAG_RE = Regex("""^(?:\[[^\]]{1,12}\]\s*|\([^)]{1,12}\)\s*|(?:us|usa|uk|ca|can|au|aus|nz|ie|de|fr|es|it|nl|pt|br|mx|in|en|eng|int|intl|vip|raw|ppv|live|sports|news)\s*[:|\-–—/]\s*)+""", RegexOption.IGNORE_CASE)
private val BRACKET_NOISE_RE = Regex("""[\[(]\s*(?:sd|hd|fhd|uhd|4k|8k|hevc|h\.?265|h\.?264|1080p?|720p?|576p?|480p?|60fps|50fps|raw|vip|backup|alt|multi|sub|eng|us|uk|ca)\s*[\])]""", RegexOption.IGNORE_CASE)
private val TRAILING_NOISE_RE = Regex("""(?:\s+(?:sd|hd|fhd|uhd|4k|8k|hevc|h265|h264|1080p?|720p?|60fps|50fps|raw|vip|backup|alt|multi|tv))+$""", RegexOption.IGNORE_CASE)

/** Strips IPTV country prefixes (`US |`, `UK:`), bracketed quality tags, and trailing HD/FHD/4K/HEVC tokens. */
internal fun cleanEpgName(value: String): String {
    var s = value.trim()
    if (s.isEmpty()) return ""
    s = LEADING_TAG_RE.replace(s, "")
    s = BRACKET_NOISE_RE.replace(s, " ")
    val norm = normalizeEpgKey(s)
    return TRAILING_NOISE_RE.replace(norm, "").trim().ifEmpty { norm }
}

internal fun resolveGuideId(
    channel: ParsedChannel,
    programIds: Set<String>,
    idsByLowerCase: Map<String, String>,
    idsByName: Map<String, String>,
    idsByCleanName: Map<String, String> = emptyMap(),
): String {
    val id = channel.tvgId
    if (id.isNotEmpty() && id in programIds) return id
    val lower = id.lowercase(Locale.US)
    if (lower.isNotEmpty()) {
        idsByLowerCase[lower]?.let { return it }
        idsByLowerCase[lower.replace(QUALITY_SUFFIX, "")]?.let { return it }
        if ('.' in lower) {
            idsByCleanName[cleanEpgName(lower.substringBefore('.'))]?.let { return it }
        }
    }
    val normTvg = normalizeEpgKey(channel.tvgName)
    if (normTvg.isNotEmpty()) idsByName[normTvg]?.let { return it }
    val normName = normalizeEpgKey(channel.name)
    if (normName.isNotEmpty()) idsByName[normName]?.let { return it }
    val cleanTvg = cleanEpgName(channel.tvgName)
    if (cleanTvg.isNotEmpty()) idsByCleanName[cleanTvg]?.let { return it }
    val cleanName = cleanEpgName(channel.name)
    if (cleanName.isNotEmpty()) idsByCleanName[cleanName]?.let { return it }
    return id
}

internal fun normalizeEpgKey(value: String): String =
    NON_ALNUM.replace(value.lowercase(Locale.US), " ").trim()

/** Matches a programme title/description against both sides of a sports fixture. */
internal fun matchesFixture(text: String, teams: List<List<String>>): Boolean {
    if (teams.size != 2) return false
    val hay = " ${normalizeEpgKey(text)} "
    return teams.all { aliases ->
        aliases.any { alias ->
            val norm = normalizeEpgKey(alias)
            norm.length >= 3 &&
                " $norm " in hay &&
                teams.count { side -> side.any { normalizeEpgKey(it) == norm } } == 1
        }
    }
}
