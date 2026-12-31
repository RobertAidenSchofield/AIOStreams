package io.github.viren070.aiostreams.iptv

import android.content.Context
import android.os.Handler
import android.os.Looper
import io.github.viren070.aiostreams.logs.AppLog
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Bridges `iptv-*` messages between the AIOStreams web UI and [IptvStore].
 *
 * Fast read queries run on a dedicated read pool so background M3U/XMLTV refreshes
 * never stall channel browsing, guide rendering, or playback resolution.
 */
class IptvChannel(
    context: Context,
    private val send: (JsonObject) -> Unit,
    private val pickLocalFile: (callback: (uri: String?) -> Unit) -> Unit,
) {
    private val store = IptvStore(context.applicationContext)
    private val sportsFeed = SportsFeed(OkHttpIptvFetcher.forAndroid(context))
    private val readWorker = Executors.newFixedThreadPool(3) { Thread(it, "native-iptv-read") }
    private val syncWorker = Executors.newSingleThreadExecutor {
        Thread(it, "native-iptv-sync").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var released = false

    init {
        // Defer background due-refresh slightly so cold app launch stays snappy.
        main.postDelayed({
            if (!released) syncWorker.execute {
                if (!released) {
                    val changed = runCatching { store.refreshDueSources() }.getOrDefault(false)
                    if (changed) notifyUpdated()
                }
            }
        }, 12_000L)
    }

    private fun notifyUpdated() {
        main.post {
            if (released) return@post
            send(buildJsonObject { put("type", "iptv-updated") })
        }
    }

    internal fun resolveForPlayback(itemId: String): IptvPlaybackTarget? = when {
        itemId.startsWith(CHANNEL_PREFIX) ->
            itemId.removePrefix(CHANNEL_PREFIX).toLongOrNull()?.let { store.resolveChannelPlayback(it) }
        itemId.startsWith(PROGRAM_PREFIX) ->
            itemId.removePrefix(PROGRAM_PREFIX).toLongOrNull()?.let { store.resolveProgramPlayback(it) }
        else -> null
    }

    /** False for messages not addressed to the native IPTV bridge. */
    fun handle(type: String, message: JsonObject): Boolean {
        if (!type.startsWith("iptv-")) return false
        val reqId = message.str("requestId").orEmpty()
        if (type == "iptv-pick-file") {
            main.post {
                if (released) return@post
                pickLocalFile { uri ->
                    reply(reqId, "iptv-response") {
                        put("ok", true)
                        if (uri != null) put("uri", uri)
                    }
                }
            }
            return true
        }
        val pool = if (type == "iptv-source-save" || type == "iptv-source-refresh" || type == "iptv-source-delete") {
            syncWorker
        } else {
            readWorker
        }
        pool.execute {
            if (released) return@execute
            runCatching { dispatch(type, message) }
                .onSuccess { payload ->
                    reply(reqId, "iptv-response") {
                        put("ok", true)
                        put("data", payload)
                    }
                }
                .onFailure { err ->
                    AppLog.w(TAG, "$type failed: ${err.message}")
                    reply(reqId, "iptv-response") {
                        put("ok", false)
                        put("error", err.message ?: "IPTV request failed")
                    }
                }
        }
        return true
    }

    private fun dispatch(type: String, msg: JsonObject): JsonElement {
        val profileKey = msg.str("profileKey").orEmpty()
        return when (type) {
            "iptv-sources" -> buildJsonArray {
                for (s in store.listSources(profileKey)) add(sourceJson(s))
            }
            "iptv-source-save" -> {
                val saved = store.saveSource(parseSourceInput(msg, profileKey), clearEpg = msg.bool("clearEpg") == true)
                val refreshed = if (msg.bool("refresh") != false) store.refreshSource(saved.id) else saved
                notifyUpdated()
                sourceJson(refreshed)
            }
            "iptv-source-delete" -> {
                val id = msg.str("id") ?: error("Source id required")
                store.deleteSource(id)
                notifyUpdated()
                buildJsonObject { put("deleted", id) }
            }
            "iptv-source-refresh" -> {
                val id = msg.str("id")
                if (id.isNullOrBlank()) {
                    val updated = store.listSources(profileKey).filter { it.enabled }.map { store.refreshSource(it.id) }
                    notifyUpdated()
                    buildJsonArray { updated.forEach { add(sourceJson(it)) } }
                } else {
                    val updated = store.refreshSource(id)
                    notifyUpdated()
                    sourceJson(updated)
                }
            }
            "iptv-guide-info" -> {
                val info = store.guideInfo(profileKey)
                buildJsonObject {
                    put("startMs", info.startMs)
                    put("endMs", info.endMs)
                    put("hasGuide", info.hasGuide)
                    put("totalChannels", info.totalChannels)
                    put("sourceCount", info.sourceCount)
                }
            }
            "iptv-groups" -> buildJsonArray {
                for (g in store.groups(profileKey)) {
                    add(buildJsonObject {
                        put("id", "$GROUP_PREFIX${g.name}")
                        put("name", g.name)
                        put("count", g.count)
                    })
                }
            }
            "iptv-channels" -> {
                val groupId = msg.str("group")
                val groupName = groupId?.removePrefix(GROUP_PREFIX)?.takeIf { groupId.startsWith(GROUP_PREFIX) }
                val favOnly = msg.bool("favorites") == true
                val query = msg.str("query")
                val offset = msg.int("offset") ?: 0
                val limit = msg.int("limit") ?: 100
                val ids = (msg["ids"] as? JsonArray)?.mapNotNull {
                    it.jsonPrimitive.contentOrNull?.removePrefix(CHANNEL_PREFIX)?.toLongOrNull()
                }
                if (ids != null) {
                    val rows = store.channelsByIds(ids)
                    buildJsonObject {
                        put("total", rows.size)
                        put("items", buildJsonArray { rows.forEach { add(channelDto(it)) } })
                    }
                } else {
                    val (rows, total) = store.channels(profileKey, groupName, favOnly, query, offset, limit)
                    buildJsonObject {
                        put("total", total)
                        put("items", buildJsonArray { rows.forEach { add(channelDto(it)) } })
                    }
                }
            }
            "iptv-channel-number" -> {
                val ch = msg.str("number")?.let { store.channelByNumber(profileKey, it) }
                buildJsonObject {
                    if (ch != null) put("item", channelDto(ch))
                }
            }
            "iptv-programs" -> {
                val ids = (msg["channelIds"] as? JsonArray).orEmpty().mapNotNull {
                    it.jsonPrimitive.contentOrNull?.removePrefix(CHANNEL_PREFIX)?.toLongOrNull()
                }
                val now = System.currentTimeMillis()
                val fromMs = msg.long("fromMs") ?: now
                val toMs = msg.long("toMs") ?: (fromMs + 6L * 3_600_000L)
                val list = store.programs(ids, fromMs, toMs)
                buildJsonObject {
                    put("total", list.size)
                    put("items", buildJsonArray { list.forEach { add(programDto(it)) } })
                }
            }
            "iptv-item" -> {
                val itemId = msg.str("id") ?: error("Item id required")
                when {
                    itemId.startsWith(CHANNEL_PREFIX) -> {
                        val ch = store.channelById(itemId.removePrefix(CHANNEL_PREFIX).toLong())
                            ?: error("Channel not found")
                        channelDto(ch)
                    }
                    itemId.startsWith(PROGRAM_PREFIX) -> {
                        val prog = store.programById(itemId.removePrefix(PROGRAM_PREFIX).toLong())
                            ?: error("Programme not found")
                        programDto(prog)
                    }
                    else -> error("Unknown local IPTV item id")
                }
            }
            "iptv-playback-info" -> {
                val itemId = msg.str("id") ?: error("Item id required")
                val target = resolveForPlayback(itemId) ?: error("Item not found")
                playbackInfoDto(itemId, target)
            }
            "iptv-favorite" -> {
                val chId = msg.str("id")?.removePrefix(CHANNEL_PREFIX)?.toLongOrNull() ?: error("Channel id required")
                val fav = store.toggleFavorite(chId)
                buildJsonObject { put("favorite", fav) }
            }
            "iptv-epg-override" -> {
                val chId = msg.str("id")?.removePrefix(CHANNEL_PREFIX)?.toLongOrNull() ?: error("Channel id required")
                store.setGuideOverride(chId, msg.str("epgId").orEmpty())
                buildJsonObject { put("updated", true) }
            }
            "iptv-scores" -> {
                val league = msg.str("league") ?: "NFL"
                val date = msg.str("date").orEmpty()
                val games = sportsFeed.fetchScores(league, date)
                buildJsonArray {
                    for (g in games) {
                        add(buildJsonObject {
                            put("id", g.id)
                            put("league", g.league)
                            put("start", g.startMs)
                            put("state", g.state)
                            put("status", g.status)
                            put("home", buildJsonObject {
                                put("name", g.homeName)
                                put("score", g.homeScore)
                                put("aliases", buildJsonArray { g.homeAliases.forEach { add(JsonPrimitive(it)) } })
                            })
                            put("away", buildJsonObject {
                                put("name", g.awayName)
                                put("score", g.awayScore)
                                put("aliases", buildJsonArray { g.awayAliases.forEach { add(JsonPrimitive(it)) } })
                            })
                        })
                    }
                }
            }
            "iptv-match-channels" -> {
                val startMs = msg.long("start") ?: System.currentTimeMillis()
                val teams = (msg["teams"] as? JsonArray).orEmpty().map { side ->
                    side.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
                }
                val matches = store.searchMatchChannels(profileKey, teams, startMs)
                buildJsonArray {
                    for (m in matches) {
                        add(buildJsonObject {
                            put("id", "$CHANNEL_PREFIX${m.channel.id}")
                            put("rank", m.rank)
                            put("distance", m.distanceMs)
                            put("channel", channelDto(m.channel))
                            m.program?.let { put("programme", programDto(it)) }
                        })
                    }
                }
            }
            else -> error("Unknown IPTV command: $type")
        }
    }

    private fun parseSourceInput(msg: JsonObject, profileKey: String): IptvSourceRecord {
        val headersObj = msg["headers"] as? JsonObject
        val headers = linkedMapOf<String, String>()
        headersObj?.forEach { (k, v) ->
            val text = (v as? JsonPrimitive)?.contentOrNull
            if (k.isNotBlank() && !text.isNullOrBlank()) headers[k] = text
        }
        return IptvSourceRecord(
            id = msg.str("id").orEmpty(),
            profileKey = profileKey,
            kind = msg.str("kind") ?: "m3u",
            name = msg.str("name").orEmpty(),
            m3uUrl = msg.str("m3uUrl").orEmpty(),
            epgUrl = msg.str("epgUrl").orEmpty(),
            server = msg.str("server").orEmpty(),
            username = msg.str("username").orEmpty(),
            password = msg.str("password").orEmpty(),
            format = msg.str("format") ?: "ts",
            userAgent = msg.str("userAgent").orEmpty(),
            headers = headers,
            maxStreams = msg.int("maxStreams") ?: 2,
            refreshHours = msg.int("refreshHours") ?: 6,
            enabled = msg.bool("enabled") != false,
        )
    }

    private fun sourceJson(s: IptvSourceRecord) = buildJsonObject {
        put("id", s.id)
        put("kind", s.kind)
        put("name", s.name)
        put("hasUrl", s.m3uUrl.isNotBlank() || s.server.isNotBlank())
        put("server", s.server)
        put("username", s.username)
        put("hasPassword", s.password.isNotBlank())
        put("hasEpgUrl", s.epgUrl.isNotBlank())
        put("isLocalM3u", s.m3uUrl.startsWith("content://"))
        put("isLocalEpg", s.epgUrl.startsWith("content://"))
        put("format", s.format)
        put("userAgent", s.userAgent)
        put("maxStreams", s.maxStreams)
        put("refreshHours", s.refreshHours)
        put("enabled", s.enabled)
        put("lastSyncMs", s.lastSyncMs)
        put("channelCount", s.channelCount)
        put("programCount", s.programCount)
        s.lastError?.let { put("lastError", it) }
    }

    private fun channelDto(c: IptvChannelRecord): JsonObject = buildJsonObject {
        put("Id", "$CHANNEL_PREFIX${c.id}")
        put("Type", "TvChannel")
        put("MediaType", "Video")
        put("Name", c.name)
        if (c.number.isNotEmpty()) put("ChannelNumber", c.number)
        if (c.group.isNotEmpty()) put("Genres", buildJsonArray { add(JsonPrimitive(c.group)) })
        put("UserData", buildJsonObject { put("IsFavorite", c.favorite) })
        c.currentProgram?.let { put("CurrentProgram", programDto(it)) }
        put("aiostreams", buildJsonObject {
            put("localIptv", true)
            put("sourceId", c.sourceId)
            put("epgId", c.epgId)
            put("catchupDays", c.catchupDays)
            if (c.logo.isNotEmpty()) put("logo", c.logo)
        })
    }

    private fun programDto(p: IptvProgramRecord): JsonObject = buildJsonObject {
        put("Id", "$PROGRAM_PREFIX${p.id}")
        put("Type", "Program")
        put("MediaType", "Video")
        put("Name", if (p.subtitle.isNotEmpty()) "${p.title}: ${p.subtitle}" else p.title)
        put("EpisodeTitle", p.subtitle)
        put("Overview", p.description)
        put("ChannelId", "$CHANNEL_PREFIX${p.channelId}")
        put("ChannelName", p.channelName)
        put("StartDate", formatIsoUtc(p.startMs))
        put("EndDate", formatIsoUtc(p.endMs))
        put("RunTimeTicks", (p.endMs - p.startMs).coerceAtLeast(0L) * 10_000L)
        if (p.category.isNotEmpty()) put("Genres", buildJsonArray { add(JsonPrimitive(p.category)) })
        put("aiostreams", buildJsonObject {
            put("localIptv", true)
            put("catchup", p.catchup)
            if (p.icon.isNotEmpty()) put("logo", p.icon)
        })
    }

    private fun playbackInfoDto(itemId: String, target: IptvPlaybackTarget): JsonObject = buildJsonObject {
        put("PlaySessionId", "local-iptv-${System.currentTimeMillis()}")
        put("MediaSources", buildJsonArray {
            add(buildJsonObject {
                put("Id", "local-iptv-src-$itemId")
                put("Name", target.title)
                put("Path", target.url)
                put("Protocol", "Http")
                put("IsInfiniteStream", target.live)
                put("SupportsDirectPlay", true)
                put("SupportsDirectStream", true)
                put("SupportsTranscoding", false)
                if (target.headers.isNotEmpty()) {
                    put("RequiredHttpHeaders", buildJsonObject {
                        for ((k, v) in target.headers) put(k, v)
                    })
                }
                put("aiostreams", buildJsonObject {
                    put("id", "local-iptv-src-$itemId")
                    put("localIptv", true)
                })
            })
        })
    }

    private fun reply(reqId: String, type: String, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) {
        main.post {
            if (released) return@post
            send(buildJsonObject {
                put("type", type)
                if (reqId.isNotEmpty()) put("requestId", reqId)
                build()
            })
        }
    }

    fun release() {
        released = true
        readWorker.shutdown()
        syncWorker.execute { runCatching { store.close() } }
        syncWorker.shutdown()
    }

    private fun JsonObject.str(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(name: String) = (this[name] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
    private fun JsonObject.long(name: String) = (this[name] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
    private fun JsonObject.bool(name: String) = (this[name] as? JsonPrimitive)?.booleanOrNull

    companion object {
        private const val TAG = "iptv"
        const val CHANNEL_PREFIX = "local-iptv:ch:"
        const val PROGRAM_PREFIX = "local-iptv:prog:"
        const val GROUP_PREFIX = "local-iptv:grp:"
    }
}
