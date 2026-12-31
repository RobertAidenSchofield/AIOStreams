package io.github.viren070.aiostreams.iptv

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IptvFormatsAndAdaptersTest {
    @Test
    fun deriveXtreamEpgFromM3uExtractsXmltvEndpoint() {
        val url = "http://tv.example:8080/get.php?username=alice&password=secret&type=m3u_plus&output=ts"
        assertEquals(
            "http://tv.example:8080/xmltv.php?username=alice&password=secret",
            deriveXtreamEpgFromM3u(url),
        )
        assertEquals(null, deriveXtreamEpgFromM3u("https://example.com/playlist.m3u8"))
    }

    @Test
    fun cleanEpgNameAndResolveGuideIdStripCountryAndQualityTags() {
        assertEquals("espn", cleanEpgName("US | ESPN HD"))
        assertEquals("sky sports main event", cleanEpgName("UK: Sky Sports Main Event FHD"))
        assertEquals("hbo east", cleanEpgName("[US] HBO East (1080p) HEVC"))

        val ch = ParsedChannel(
            extId = "1",
            tvgId = "",
            tvgName = "US | ESPN HD",
            name = "US | ESPN HD",
            number = "101",
            group = "Sports",
            logo = "",
            url = "http://example.com/1.ts",
        )
        val resolved = resolveGuideId(
            channel = ch,
            programIds = setOf("ESPN.us"),
            idsByLowerCase = mapOf("espn.us" to "ESPN.us"),
            idsByName = emptyMap(),
            idsByCleanName = mapOf("espn" to "ESPN.us"),
        )
        assertEquals("ESPN.us", resolved)
    }

    @Test
    fun parseXmltvTimeSupportsStandardIsoAndUtcSuffixes() {
        val standard = parseXmltvTime("20261230150000 +0000")
        val utcText = parseXmltvTime("20261230150000 UTC")
        val iso = parseXmltvTime("2026-12-30T15:00:00Z")
        assertNotNull(standard)
        assertEquals(standard, utcText)
        assertEquals(standard, iso)
    }

    @Test
    fun xtreamClientUsesInjectedFetcherForAccountCategoriesAndStreams() {
        val responses = mapOf(
            "http://panel.test:8080/player_api.php?username=u&password=p" to
                """{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["ts","m3u8"],"max_connections":"2"},"server_info":{"timezone":"UTC"}}""",
            "http://panel.test:8080/player_api.php?username=u&password=p&action=get_live_categories" to
                """[{"category_id":"5","category_name":"Sports"}]""",
            "http://panel.test:8080/player_api.php?username=u&password=p&action=get_live_streams" to
                """[{"stream_id":42,"num":10,"name":"US | ESPN HD","category_id":"5","epg_channel_id":"ESPN.us","tv_archive":1,"tv_archive_duration":3}]""",
        )
        val fetcher = IptvFetcher { uri, _, _, consume ->
            val body = responses[uri] ?: error("Unexpected URL $uri")
            consume(ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)), uri)
        }
        val client = XtreamClient(XtreamConfig("panel.test:8080", "u", "p"), fetcher)
        val account = client.verifyAccount()
        assertEquals("Active", account.status)
        assertTrue("ts" in account.allowedFormats)

        val cats = client.fetchCategories()
        val streams = client.fetchLiveStreams(cats)
        assertEquals(1, streams.size)
        assertEquals("Sports", streams[0].group)
        assertEquals("ESPN.us", streams[0].epgChannelId)
        assertEquals(3, streams[0].catchupDays)
    }

    @Test
    fun sportsFeedSortsLiveFirstThenPreThenPost() {
        val payload = """
            {
              "events": [
                {
                  "id": "post-1",
                  "date": "2026-12-30T18:00:00Z",
                  "status": {"type": {"state": "post", "shortDetail": "Final"}},
                  "competitions": [{"competitors": [
                    {"homeAway": "home", "score": "24", "team": {"displayName": "Team A", "abbreviation": "TA"}},
                    {"homeAway": "away", "score": "17", "team": {"displayName": "Team B", "abbreviation": "TB"}}
                  ]}]
                },
                {
                  "id": "live-1",
                  "date": "2026-12-30T21:00:00Z",
                  "status": {"type": {"state": "in", "shortDetail": "Q3 5:12"}},
                  "competitions": [{"competitors": [
                    {"homeAway": "home", "score": "14", "team": {"displayName": "Team C", "abbreviation": "TC"}},
                    {"homeAway": "away", "score": "10", "team": {"displayName": "Team D", "abbreviation": "TD"}}
                  ]}]
                },
                {
                  "id": "pre-1",
                  "date": "2026-12-30T23:00:00Z",
                  "status": {"type": {"state": "pre", "shortDetail": "8:00 PM"}},
                  "competitions": [{"competitors": [
                    {"homeAway": "home", "score": "0", "team": {"displayName": "Team E", "abbreviation": "TE"}},
                    {"homeAway": "away", "score": "0", "team": {"displayName": "Team F", "abbreviation": "TF"}}
                  ]}]
                }
              ]
            }
        """.trimIndent()
        val fixtures = SportsFeed.parseScoreboard("NFL", payload)
        assertEquals(listOf("live-1", "pre-1", "post-1"), fixtures.map { it.id })
    }
}
