package io.github.viren070.aiostreams.iptv

import org.json.JSONArray
import org.json.JSONObject

/**
 * Scoreboard Feed adapter for Android fallback when the AIOStreams server has no
 * `/LiveTv/Scores` endpoint. Mirrors `packages/core/src/builtins/m3u/sports.ts`
 * live-first sorting (`in -> pre -> post`, then kickoff) and alias extraction.
 */
internal class SportsFeed(
    private val fetcher: IptvFetcher,
    readCatalog: () -> String,
) {
    private val catalog by lazy { JSONObject(readCatalog()) }

    fun fetch(league: String, feed: String, value: String): String {
        val path = catalog.getString(league)
        val site = "https://site.api.espn.com/apis/site/v2/sports/$path"
        val url = when (feed) {
            "scoreboard" -> {
                require(value.matches(Regex("[0-9]{8}")))
                "$site/scoreboard?dates=$value"
            }
            "summary" -> {
                require(value.matches(Regex("[0-9]{1,16}")))
                "$site/summary?event=$value"
            }
            "standings" -> if (path.startsWith("tennis/")) "$site/rankings"
                else "https://site.web.api.espn.com/apis/v2/sports/$path/standings"
            else -> error("Unknown sports feed")
        }
        var raw = ""
        fetcher.open(url, emptyMap(), 20_000) { stream, _ ->
            raw = boundedStream(stream, 6L shl 20).bufferedReader(Charsets.UTF_8).readText()
        }
        return raw
    }

    // Compatibility with older web bundles using iptv-scores.
    fun fetchScores(league: String, dateYyyymmdd: String): List<IptvScoreFixture> =
        parseScoreboard(league, fetch(league, "scoreboard", dateYyyymmdd))

    companion object {
        private val STATE_ORDER = mapOf("in" to 0, "pre" to 1, "post" to 2)

        fun parseScoreboard(league: String, jsonText: String): List<IptvScoreFixture> {
            val root = JSONObject(jsonText)
            val events = root.optJSONArray("events") ?: JSONArray()
            val out = mutableListOf<IptvScoreFixture>()
            for (i in 0 until events.length()) {
                val e = events.optJSONObject(i) ?: continue
                val comp = e.optJSONArray("competitions")?.optJSONObject(0) ?: continue
                val sides = comp.optJSONArray("competitors") ?: continue
                if (sides.length() < 2) continue
                var homeObj: JSONObject? = null
                var awayObj: JSONObject? = null
                for (j in 0 until sides.length()) {
                    val s = sides.optJSONObject(j) ?: continue
                    if (s.optString("homeAway") == "home") homeObj = s else awayObj = s
                }
                val h = homeObj ?: sides.optJSONObject(0) ?: continue
                val a = awayObj ?: sides.optJSONObject(1) ?: continue
                fun aliasesOf(side: JSONObject): List<String> {
                    val t = side.optJSONObject("team") ?: return emptyList()
                    return listOf("displayName", "shortDisplayName", "name", "abbreviation")
                        .mapNotNull { t.optString(it).takeIf(String::isNotBlank) }
                        .distinct()
                }
                val statusType = e.optJSONObject("status")?.optJSONObject("type")
                val state = statusType?.optString("state", "pre") ?: "pre"
                val statusText = statusType?.optString("shortDetail", "") ?: ""
                val startMs = parseIsoUtc(e.optString("date")) ?: 0L
                val hTeam = h.optJSONObject("team")
                val aTeam = a.optJSONObject("team")
                out.add(
                    IptvScoreFixture(
                        id = e.optString("id"),
                        league = league,
                        startMs = startMs,
                        state = state,
                        status = statusText,
                        homeName = hTeam?.optString("displayName").orEmpty(),
                        homeScore = h.optString("score"),
                        homeAliases = aliasesOf(h),
                        awayName = aTeam?.optString("displayName").orEmpty(),
                        awayScore = a.optString("score"),
                        awayAliases = aliasesOf(a),
                    )
                )
            }
            return out.sortedWith(
                compareBy<IptvScoreFixture> { STATE_ORDER[it.state] ?: 3 }
                    .thenBy { it.startMs }
            )
        }
    }
}
