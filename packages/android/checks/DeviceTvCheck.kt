package io.github.viren070.aiostreams.iptv

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.kxml2.io.KXmlParser

fun main() {
    val channels = mutableListOf<Channel>()
    playlist("""#EXTM3U
#EXTINF:-1 tvg-id="sports" group-title="TV, Live",Sport 1
live/main.m3u8
#EXTINF:-1,Rejected
file:///tmp/a
""".byteInputStream(),"https://example.org/list.m3u") { channels.add(it) }
    check(channels.single()==Channel("sports","Sport 1","TV, Live","https://example.org/live/main.m3u8"))
    check(runCatching { playlist("#EXTM3U\n#EXT-X-TARGETDURATION:5".byteInputStream(),"") {} }.isFailure)
    val xml="""<tv><programme channel="sports" start="20260101120000 -0500" stop="20260101140000 -0500"><title>Miami Heat &amp; Boston Celtics</title></programme></tv>"""
    val out=ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(xml.toByteArray()) }
    val shows=mutableListOf<Show>()
    val start=java.time.Instant.parse("2026-01-01T17:00:00Z").toEpochMilli()
    guide(KXmlParser(),out.toByteArray().inputStream(),start) { shows.add(it) }
    check(shows.single()==Show("sports",start,start+7200000,"Miami Heat & Boston Celtics"))
    guide(KXmlParser(),xml.byteInputStream(),start+7200000) { error("Expired guide") }
    val teams=listOf(listOf("Heat","Miami"),listOf("Celtics","Boston"))
    check(matches(shows.single().title,teams))
    check(!matches("Heat vs Bulls",teams))
    check(!matches("Miami",listOf(listOf("Miami"),listOf("Miami"))))
    check(!web("content://guide"))
    check(runCatching { decoded("abcd".byteInputStream(),3).readBytes() }.isFailure)
    println("Device IPTV format checks passed")
}
