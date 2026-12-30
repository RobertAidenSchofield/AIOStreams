package io.github.viren070.aiostreams.iptv

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.GZIPOutputStream
import org.kxml2.io.KXmlParser

fun main() {
    var header = M3uHeader()
    val channels = mutableListOf<ParsedChannel>()
    val m3u = """
        #EXTM3U url-tvg="guide.xml.gz" catchup="shift" catchup-days="3"
        #EXTINF:-1 tvg-id="espn.us" tvg-chno="206" tvg-logo="https://img.example/espn.png" group-title="Sports, Live",ESPN HD
        #EXTVLCOPT:http-user-agent=OndaTV/1.0
        #EXTVLCOPT:http-referrer=https://provider.example/
        live/espn.m3u8
        #EXTINF:-1 tvg-id="xc1" catchup="xc" catchup-days="7",Archive Channel
        https://tv.example:8080/live/alice/secret/42.ts
        #EXTINF:-1,Rejected Local File
        file:///tmp/secret
    """.trimIndent()

    parseM3u(
        input = m3u.byteInputStream(),
        baseUrl = "https://provider.example/lists/main.m3u8",
        onHeader = { header = it },
        onChannel = { channels.add(it) },
    )

    check(header.epgUrls == listOf("https://provider.example/lists/guide.xml.gz"))
    check(channels.size == 2)
    val espn = channels[0]
    check(espn.tvgId == "espn.us")
    check(espn.number == "206")
    check(espn.group == "Sports, Live")
    check(espn.url == "https://provider.example/lists/live/espn.m3u8")
    check(espn.headers["User-Agent"] == "OndaTV/1.0")
    check(espn.headers["Referer"] == "https://provider.example/")
    check(espn.catchupDays == 3)
    check(espn.catchupTemplate == "https://provider.example/lists/live/espn.m3u8?utc={utc}&lutc={lutc}")

    val xc = channels[1]
    check(xc.catchupDays == 7)
    val filledXc = fillCatchupTemplate(
        xc.catchupTemplate,
        startSec = Instant.parse("2026-01-01T17:00:00Z").epochSecond,
        endSec = Instant.parse("2026-01-01T18:30:00Z").epochSecond,
        zoneMinutes = 0,
        nowSec = Instant.parse("2026-01-01T20:00:00Z").epochSecond,
    )
    check(filledXc == "https://tv.example:8080/timeshift/alice/secret/90/2026-01-01:17-00/42.ts") {
        "Unexpected Xtream catch-up URL: $filledXc"
    }

    // Reject HLS media playlists mistaken for channel lists.
    check(runCatching { parseM3u("#EXTM3U\n#EXT-X-TARGETDURATION:6".byteInputStream(), "") {} }.isFailure)

    // Streaming XMLTV (gzip) with channels, subtitle, desc, category, icon.
    val xml = """
        <tv>
          <channel id="espn.us">
            <display-name>ESPN HD</display-name>
            <icon src="https://img.example/espn-epg.png"/>
          </channel>
          <programme channel="espn.us" start="20260101120000 -0500" stop="20260101140000 -0500">
            <title>NBA Basketball</title>
            <sub-title>Miami Heat at Boston Celtics</sub-title>
            <desc>Live regular season coverage.</desc>
            <category>Sports</category>
            <icon src="https://img.example/nba.jpg"/>
          </programme>
        </tv>
    """.trimIndent()
    val gz = ByteArrayOutputStream().apply {
        GZIPOutputStream(this).use { it.write(xml.toByteArray()) }
    }.toByteArray()

    val xmlChannels = mutableListOf<XmltvChannel>()
    val programs = mutableListOf<XmltvProgram>()
    val startMs = Instant.parse("2026-01-01T17:00:00Z").toEpochMilli()
    parseXmltv(
        xml = KXmlParser(),
        input = gz.inputStream(),
        nowMs = startMs,
        onChannel = { xmlChannels.add(it) },
        onProgram = { programs.add(it) },
    )
    check(xmlChannels.size == 1 && xmlChannels[0].id == "espn.us")
    check(programs.size == 1)
    check(programs[0].title == "NBA Basketball")
    check(programs[0].subtitle == "Miami Heat at Boston Celtics")
    check(programs[0].category == "Sports")
    check(programs[0].icon == "https://img.example/nba.jpg")

    // Some XMLTV feeds give times to the minute, including an explicit offset.
    val minuteXml = xml.replace("00 -0500", " -0500")
    val minutePrograms = mutableListOf<XmltvProgram>()
    parseXmltv(KXmlParser(), minuteXml.byteInputStream(), startMs) { minutePrograms.add(it) }
    check(minutePrograms == programs) { "Expected the same schedule with minute precision" }

    val alternateChannels = mutableListOf<ParsedChannel>()
    parseM3u(
        m3u.replace("tvg-id=\"espn.us\"", "tvg-id = 'espn.us'").replace("tvg-id=\"xc1\"", "tvg-id=xc1").byteInputStream(),
        "https://provider.example/lists/main.m3u8",
    ) { alternateChannels.add(it) }
    check(alternateChannels == channels) { "Lost playlist guide IDs" }

    val noStops = """
        <tv>
          <programme channel="espn.us" start="20260101170000"><title>Basketball</title></programme>
          <programme channel="other" start="20260101180000"><title>News</title></programme>
          <programme channel="espn.us" start="20260101190000"><title>Next</title></programme>
        </tv>
    """.trimIndent()
    val inferred = mutableListOf<XmltvProgram>()
    parseXmltv(KXmlParser(), noStops.byteInputStream(), startMs) { inferred.add(it) }
    check(inferred.single().title == "Basketball" && inferred.single().endMs == startMs + 7_200_000L)

    val ids = programs.map { it.channelId }.toSet()
    val byId = ids.associateBy { it.lowercase() }
    fun match(id: String) = resolveGuideId(espn.copy(tvgId = id), ids, byId, emptyMap())
    check(match("ESPN.US@HD") == "espn.us")
    check(match("espn.us@West") == "espn.us@West")
    check(match("espn.us@HD") == "espn.us")
    check(resolveGuideId(espn.copy(tvgId = ""), ids, byId, mapOf("espn hd" to "espn.us")) == "espn.us")

    val teams = listOf(listOf("Miami Heat", "Heat"), listOf("Boston Celtics", "Celtics"))
    check(matchesFixture("${programs[0].title} ${programs[0].subtitle}", teams))
    check(!matchesFixture("Heat vs Bulls", teams))
    check(normalizeEpgKey("ESPN HD (East)") == "espn hd east")
    check(runCatching { boundedStream("abcdef".byteInputStream(), 3).readBytes() }.isFailure)

    println("Native IPTV format & catch-up checks passed")
}
