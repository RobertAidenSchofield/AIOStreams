package io.github.viren070.aiostreams.iptv

import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream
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
    val buffered = raw.buffered()
    buffered.mark(2)
    val b0 = buffered.read()
    val b1 = buffered.read()
    buffered.reset()
    val gzip = b0 == 0x1f && b1 == 0x8b
    return object : FilterInputStream(if (gzip) GZIPInputStream(buffered) else buffered) {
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
private val XMLTV_TIME_REGEX = Regex("""^(\d{4})(\d{2})(\d{2})(\d{2})(\d{2})(\d{2})?\s*(?:([+-])(\d{2}):?(\d{2})|Z)?$""")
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
    xml.setInput(boundedStream(input, 192L shl 20), null)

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

private val QUALITY_SUFFIX = Regex("""@(sd|hd|fhd|uhd|4k)$""")

internal fun resolveGuideId(
    channel: ParsedChannel,
    programIds: Set<String>,
    idsByLowerCase: Map<String, String>,
    idsByName: Map<String, String>,
): String {
    val id = channel.tvgId
    if (id in programIds) return id
    val lower = id.lowercase()
    return idsByLowerCase[lower]
        ?: idsByLowerCase[lower.replace(QUALITY_SUFFIX, "")]
        ?: idsByName[normalizeEpgKey(channel.tvgName)]
        ?: idsByName[normalizeEpgKey(channel.name)]
        ?: id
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
