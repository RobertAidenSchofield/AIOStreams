package io.github.viren070.aiostreams.iptv

import java.io.*
import java.net.URI
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.zip.GZIPInputStream
import org.xmlpull.v1.XmlPullParser as Xml

internal data class Channel(val id: String, val name: String, val group: String, val url: String)
internal data class Show(val id: String, val start: Long, val end: Long, val title: String)
internal fun web(value: String) = runCatching {
    val u = URI(value)
    u.scheme in listOf("http","https") && !u.host.isNullOrBlank() && u.rawUserInfo == null
}.getOrDefault(false)

internal fun decoded(raw: InputStream, limit: Long): InputStream {
    val b = raw.buffered()
    b.mark(2)
    val gzip = b.read() == 31 && b.read() == 139
    b.reset()
    return object : FilterInputStream(if (gzip) GZIPInputStream(b) else b) {
        var left = limit
        override fun read(): Int = super.read().also { if (it >= 0) check(--left >= 0) }
        override fun read(buf: ByteArray, off: Int, len: Int): Int =
            super.read(buf,off,len).also { if (it > 0) { left -= it; check(left >= 0) } }
    }
}

internal fun playlist(input: InputStream, base: String, add: (Channel) -> Unit) {
    var meta = ""
    val attr = Regex("""([\w-]+)="([^"]*)""" + "\"")
    var count = 0
    decoded(input, 16L shl 20).bufferedReader().forEachLine { line ->
        val s = line.trim().removePrefix("\uFEFF")
        require(s.length <= 32768)
        when {
            s.startsWith("#EXT-X-") -> error("Media playlist")
            s.startsWith("#EXTINF:") -> meta = s
            s.isNotEmpty() && !s.startsWith("#") && meta.isNotEmpty() -> {
                val tags = attr.findAll(meta).associate { it.groupValues[1] to it.groupValues[2] }
                val name = attr.replace(meta,"").substringAfter(',',"").trim().ifEmpty { tags["tvg-name"].orEmpty() }
                meta = ""
                val url = if (web(base)) runCatching { URI(base).resolve(s).toString() }.getOrNull() ?: return@forEachLine else s
                if (web(url) && name.isNotBlank()) {
                    require(++count <= 30000)
                    add(Channel(tags["tvg-id"].orEmpty(),name.take(200),tags["group-title"].orEmpty().take(100),url))
                }
            }
        }
    }
    require(count > 0)
}

private val stamp = DateTimeFormatter.ofPattern("yyyyMMddHHmmssXX")
private fun time(raw: String?) = runCatching {
    val value = raw!!.trim().replace(" ","")
    OffsetDateTime.parse(if (value.length == 14) value+"Z" else value,stamp).toInstant().toEpochMilli()
}.getOrNull()

internal fun guide(x: Xml, input: InputStream, now: Long, add: (Show) -> Unit) {
    if (x.getFeature(Xml.FEATURE_PROCESS_DOCDECL)) x.setFeature(Xml.FEATURE_PROCESS_DOCDECL,false)
    x.setInput(decoded(input, 128L shl 20),null)
    var seen = false
    var id = ""
    var start: Long? = null
    var end: Long? = null
    var title = ""
    var text = false
    while (true) {
        when (x.nextToken()) {
            Xml.END_DOCUMENT -> break
            Xml.DOCDECL -> require(!x.text.orEmpty().contains("<!ENTITY",true))
            Xml.START_TAG -> {
                require(x.depth <= 40)
                when (x.name) {
                    "programme" -> {
                        id = x.getAttributeValue(null,"channel").orEmpty()
                        start = time(x.getAttributeValue(null,"start"))
                        end = time(x.getAttributeValue(null,"stop"))
                        title = ""
                    }
                    "title" -> text = title.isEmpty()
                }
            }
            Xml.CDSECT, Xml.ENTITY_REF, Xml.TEXT -> if (text) title = (title+x.text.orEmpty()).take(400)
            Xml.END_TAG -> when (x.name) {
                "title" -> text = false
                "programme" -> {
                    val a = start
                    val b = end
                    if (a != null && b != null && b > a && id.isNotEmpty() && title.isNotBlank()) {
                        seen = true
                        if (b > now && a < now + 259200000L) add(Show(id,a,b,title.trim()))
                    }
                }
            }
        }
    }
    require(seen)
}

internal fun matches(title: String, teams: List<List<String>>): Boolean {
    fun norm(s: String) = " "+s.lowercase().replace(Regex("""[^\p{L}\p{N}]+""")," ").trim()+" "
    val hay = norm(title)
    return teams.size == 2 && teams.all { names ->
        names.any { it.length >= 3 && norm(it) in hay && teams.count { group -> group.any { n -> n.equals(it,true) } } == 1 }
    }
}
