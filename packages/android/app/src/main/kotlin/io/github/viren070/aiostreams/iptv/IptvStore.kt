package io.github.viren070.aiostreams.iptv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Xml
import io.github.viren070.aiostreams.logs.AppLog
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.security.KeyStore
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

internal data class IptvSourceRecord(
    val id: String,
    val kind: String, // "m3u" or "xtream"
    val name: String,
    val m3uUrl: String = "",
    val epgUrl: String = "",
    val server: String = "",
    val username: String = "",
    val password: String = "",
    val format: String = "ts",
    val userAgent: String = "",
    val headers: Map<String, String> = emptyMap(),
    val maxStreams: Int = 2,
    val refreshHours: Int = 6,
    val enabled: Boolean = true,
    val lastSyncMs: Long = 0L,
    val channelCount: Int = 0,
    val programCount: Int = 0,
    val lastError: String? = null,
)

internal data class IptvGroup(
    val id: String,
    val name: String,
    val count: Int,
)

internal data class IptvProgramRecord(
    val id: Long,
    val channelId: Long,
    val channelName: String,
    val epgId: String,
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val subtitle: String,
    val description: String,
    val category: String,
    val icon: String,
    val catchup: Boolean,
)

internal data class IptvChannelRecord(
    val id: Long,
    val sourceId: String,
    val extId: String,
    val epgId: String,
    val name: String,
    val number: String,
    val group: String,
    val logo: String,
    val favorite: Boolean,
    val catchupDays: Int,
    val currentProgram: IptvProgramRecord? = null,
    val nextProgram: IptvProgramRecord? = null,
)

internal data class IptvPlaybackTarget(
    val url: String,
    val headers: Map<String, String>,
    val live: Boolean,
    val title: String,
    val channelId: Long,
)

internal data class IptvGuideInfo(
    val startMs: Long,
    val endMs: Long,
    val hasGuide: Boolean,
    val totalChannels: Int,
)

internal data class IptvScoreFixture(
    val id: String,
    val league: String,
    val startMs: Long,
    val state: String, // "pre", "in", "post"
    val status: String,
    val homeName: String,
    val homeScore: String,
    val homeAliases: List<String>,
    val awayName: String,
    val awayScore: String,
    val awayAliases: List<String>,
)

internal data class IptvMatchChannel(
    val channel: IptvChannelRecord,
    val program: IptvProgramRecord?,
    val rank: Int,
    val distanceMs: Long,
)

/**
 * Encrypted on-device SQLite store for native Android IPTV (multiple M3U & Xtream sources,
 * streaming XMLTV EPG, per-channel guide overrides, catch-up URLs, favourites, and ESPN scores).
 */
internal class IptvStore(private val context: Context) {
    private val lock = Any()

    private val db: SQLiteDatabase by lazy {
        val file = context.noBackupFilesDir.resolve("native-iptv.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            execSQL("PRAGMA foreign_keys = ON")
            execSQL(
                """CREATE TABLE IF NOT EXISTS sources(
                    id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL,
                    name TEXT NOT NULL,
                    config BLOB NOT NULL,
                    epg_url BLOB NOT NULL,
                    headers BLOB NOT NULL,
                    max_streams INTEGER NOT NULL DEFAULT 2,
                    refresh_hours INTEGER NOT NULL DEFAULT 6,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    last_sync INTEGER NOT NULL DEFAULT 0,
                    channel_count INTEGER NOT NULL DEFAULT 0,
                    program_count INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT
                )"""
            )
            execSQL(
                """CREATE TABLE IF NOT EXISTS channels(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_id TEXT NOT NULL,
                    ext_id TEXT NOT NULL,
                    epg_id TEXT NOT NULL,
                    name TEXT NOT NULL,
                    num TEXT NOT NULL,
                    grp TEXT NOT NULL,
                    logo TEXT NOT NULL,
                    url BLOB NOT NULL,
                    headers BLOB NOT NULL,
                    catchup_days INTEGER NOT NULL DEFAULT 0,
                    catchup_template BLOB NOT NULL,
                    catchup_zone INTEGER NOT NULL DEFAULT 0,
                    fav INTEGER NOT NULL DEFAULT 0,
                    sort_order INTEGER NOT NULL DEFAULT 0
                )"""
            )
            execSQL("CREATE INDEX IF NOT EXISTS idx_channels_source ON channels(source_id, sort_order)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_channels_grp ON channels(grp, sort_order)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_channels_num ON channels(num)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_channels_fav ON channels(fav, sort_order)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_channels_epg ON channels(source_id, epg_id)")
            execSQL(
                """CREATE TABLE IF NOT EXISTS programs(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    source_id TEXT NOT NULL,
                    epg_id TEXT NOT NULL,
                    start_ms INTEGER NOT NULL,
                    end_ms INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    subtitle TEXT NOT NULL,
                    description TEXT NOT NULL,
                    category TEXT NOT NULL,
                    icon TEXT NOT NULL
                )"""
            )
            execSQL("CREATE INDEX IF NOT EXISTS idx_programs_lookup ON programs(source_id, epg_id, end_ms, start_ms)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_programs_window ON programs(start_ms, end_ms)")
            execSQL(
                """CREATE TABLE IF NOT EXISTS overrides(
                    source_id TEXT NOT NULL,
                    channel_key TEXT NOT NULL,
                    epg_id TEXT NOT NULL,
                    PRIMARY KEY (source_id, channel_key)
                )"""
            )
        }
    }

    private val key: SecretKey by lazy {
        val alias = "aiostreams-native-iptv-v1"
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            generateKey()
        }
    }

    private fun seal(value: String): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    }

    private fun open(bytes: ByteArray?): String {
        if (bytes == null || bytes.size <= 12) return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun encodeHeaders(headers: Map<String, String>): ByteArray {
        val obj = JSONObject()
        for ((k, v) in headers) obj.put(k, v)
        return seal(obj.toString())
    }

    private fun decodeHeaders(bytes: ByteArray?): Map<String, String> {
        val raw = open(bytes)
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optString(k)
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun transaction(block: () -> Unit) {
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun readUri(uri: String, headers: Map<String, String> = emptyMap(), consume: (InputStream, String) -> Unit) {
        if (uri.startsWith("content://")) {
            val stream = context.contentResolver.openInputStream(Uri.parse(uri))
                ?: error("Could not open local file")
            stream.use { consume(it, uri) }
            return
        }
        require(isAllowedWebUrl(uri)) { "Source URL must be http or https" }
        val conn = URI(uri).toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            for ((k, v) in headers) conn.setRequestProperty(k, v)
            val code = conn.responseCode
            require(code in 200..299) { "HTTP $code while loading source" }
            conn.inputStream.use { consume(it, conn.url.toString()) }
        } finally {
            conn.disconnect()
        }
    }

    fun listSources(): List<IptvSourceRecord> = synchronized(lock) {
        val out = mutableListOf<IptvSourceRecord>()
        db.rawQuery(
            "SELECT id,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,last_error FROM sources ORDER BY rowid ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(readSourceCursor(c))
            }
        }
        out
    }

    fun getSource(id: String): IptvSourceRecord? = synchronized(lock) {
        db.rawQuery(
            "SELECT id,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,last_error FROM sources WHERE id=?",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) readSourceCursor(c) else null }
    }

    private fun readSourceCursor(c: android.database.Cursor): IptvSourceRecord {
        val kind = c.getString(1)
        val cfgJson = runCatching { JSONObject(open(c.getBlob(3))) }.getOrElse { JSONObject() }
        val headers = decodeHeaders(c.getBlob(5))
        return IptvSourceRecord(
            id = c.getString(0),
            kind = kind,
            name = c.getString(2),
            m3uUrl = cfgJson.optString("m3uUrl"),
            epgUrl = open(c.getBlob(4)),
            server = cfgJson.optString("server"),
            username = cfgJson.optString("username"),
            password = cfgJson.optString("password"),
            format = cfgJson.optString("format", "ts"),
            userAgent = cfgJson.optString("userAgent"),
            headers = headers,
            maxStreams = c.getInt(6).coerceIn(1, 4),
            refreshHours = c.getInt(7).coerceIn(1, 168),
            enabled = c.getInt(8) == 1,
            lastSyncMs = c.getLong(9),
            channelCount = c.getInt(10),
            programCount = c.getInt(11),
            lastError = c.getString(12),
        )
    }

    fun saveSource(input: IptvSourceRecord): IptvSourceRecord = synchronized(lock) {
        val id = input.id.ifBlank { UUID.randomUUID().toString() }
        val existing = getSource(id)
        val kind = if (input.kind == "xtream") "xtream" else "m3u"
        val cleanName = input.name.trim().ifEmpty {
            if (kind == "xtream") "Xtream IPTV" else "M3U Playlist"
        }.take(100)
        // Preserve previously saved credentials when editing without re-entering password/URL.
        val resolvedM3u = input.m3uUrl.trim().ifEmpty { existing?.m3uUrl.orEmpty() }
        val resolvedEpg = input.epgUrl.trim()
        val resolvedServer = input.server.trim().ifEmpty { existing?.server.orEmpty() }
        val resolvedUser = input.username.trim().ifEmpty { existing?.username.orEmpty() }
        val resolvedPass = input.password.ifEmpty { existing?.password.orEmpty() }
        val cfg = JSONObject().apply {
            if (kind == "xtream") {
                require(resolvedServer.isNotBlank() && resolvedUser.isNotBlank() && resolvedPass.isNotBlank()) {
                    "Xtream server, username and password are required"
                }
                put("server", XtreamClient.normalizeServer(resolvedServer))
                put("username", resolvedUser)
                put("password", resolvedPass)
                put("format", input.format.ifBlank { "ts" })
                put("userAgent", input.userAgent.trim())
            } else {
                require(resolvedM3u.isNotBlank()) { "Playlist URL or file is required" }
                put("m3uUrl", resolvedM3u)
                put("userAgent", input.userAgent.trim())
            }
        }
        val headers = linkedMapOf<String, String>().apply {
            putAll(input.headers)
            if (input.userAgent.isNotBlank() && "User-Agent" !in this) {
                put("User-Agent", input.userAgent.trim())
            }
        }
        transaction {
            db.execSQL(
                """INSERT OR REPLACE INTO sources(id,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,last_error)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any?>(
                    id,
                    kind,
                    cleanName,
                    seal(cfg.toString()),
                    seal(resolvedEpg),
                    encodeHeaders(headers),
                    input.maxStreams.coerceIn(1, 4),
                    input.refreshHours.coerceIn(1, 168),
                    if (input.enabled) 1 else 0,
                    existing?.lastSyncMs ?: 0L,
                    existing?.channelCount ?: 0,
                    existing?.programCount ?: 0,
                    existing?.lastError,
                ),
            )
        }
        getSource(id)!!
    }

    fun deleteSource(id: String) = synchronized(lock) {
        transaction {
            db.delete("programs", "source_id=?", arrayOf(id))
            db.delete("channels", "source_id=?", arrayOf(id))
            db.delete("overrides", "source_id=?", arrayOf(id))
            db.delete("sources", "id=?", arrayOf(id))
        }
    }

    fun refreshDueSources() {
        val now = System.currentTimeMillis()
        val due = listSources().filter {
            it.enabled && (it.lastSyncMs == 0L || now - it.lastSyncMs >= it.refreshHours * 3_600_000L)
        }
        for (source in due) {
            runCatching { refreshSource(source.id) }
                .onFailure { AppLog.w(TAG, "auto-refresh failed for ${source.name}: ${it.message}") }
        }
    }

    /** Downloads & parses playlist + XMLTV off-lock, then atomically swaps rows into SQLite. */
    fun refreshSource(id: String): IptvSourceRecord {
        val source = getSource(id) ?: error("IPTV source not found")
        val now = System.currentTimeMillis()
        try {
            val parsedChannels = mutableListOf<ParsedChannel>()
            val discoveredEpgUrls = linkedSetOf<String>()
            val sourceHeaders = linkedMapOf<String, String>().apply {
                putAll(source.headers)
                if (source.userAgent.isNotBlank() && "User-Agent" !in this) {
                    put("User-Agent", source.userAgent)
                }
            }

            if (source.kind == "xtream") {
                val client = XtreamClient(
                    XtreamConfig(
                        server = source.server,
                        username = source.username,
                        password = source.password,
                        format = source.format,
                        userAgent = source.userAgent,
                    )
                )
                val account = client.verifyAccount()
                val preferredFormat = if (source.format in account.allowedFormats) source.format
                else account.allowedFormats.firstOrNull { it in setOf("ts", "m3u8") } ?: source.format
                val zoneOffsetMin = TimeZone.getTimeZone(account.timezone.ifBlank { "UTC" })
                    .getOffset(now) / 60_000
                val categories = client.fetchCategories()
                val streams = client.fetchLiveStreams(categories)
                for (entry in streams) {
                    val liveUrl = client.liveUrl(entry.streamId, preferredFormat)
                    val template = if (entry.catchupDays > 0) client.catchupTemplate(entry.streamId, "ts") else ""
                    parsedChannels.add(
                        ParsedChannel(
                            extId = "xc:${entry.streamId}",
                            tvgId = entry.epgChannelId,
                            tvgName = entry.name,
                            name = entry.name,
                            number = entry.number,
                            group = entry.group,
                            logo = entry.logo,
                            url = liveUrl,
                            headers = sourceHeaders,
                            catchupDays = entry.catchupDays,
                            catchupTemplate = template,
                            catchupZoneMinutes = zoneOffsetMin,
                        )
                    )
                }
                if (source.epgUrl.isNotBlank()) discoveredEpgUrls.add(source.epgUrl)
                else discoveredEpgUrls.add(client.xmltvUrl())
            } else {
                readUri(source.m3uUrl, sourceHeaders) { stream, base ->
                    parseM3u(
                        input = stream,
                        baseUrl = base,
                        defaultHeaders = sourceHeaders,
                        onHeader = { header ->
                            if (source.epgUrl.isBlank()) discoveredEpgUrls.addAll(header.epgUrls)
                        },
                        onChannel = { parsedChannels.add(it) },
                    )
                }
                if (source.epgUrl.isNotBlank()) {
                    discoveredEpgUrls.clear()
                    discoveredEpgUrls.add(source.epgUrl)
                }
            }

            // Collect overrides and favourites before swapping.
            val overrides = mutableMapOf<String, String>()
            val favs = hashSetOf<String>()
            synchronized(lock) {
                db.rawQuery("SELECT channel_key, epg_id FROM overrides WHERE source_id=?", arrayOf(id)).use { c ->
                    while (c.moveToNext()) overrides[c.getString(0)] = c.getString(1)
                }
                db.rawQuery("SELECT ext_id, name FROM channels WHERE source_id=? AND fav=1", arrayOf(id)).use { c ->
                    while (c.moveToNext()) {
                        favs.add(c.getString(0))
                        favs.add(c.getString(1))
                    }
                }
            }

            // Parse XMLTV guides (best-effort: channels still import cleanly even if EPG fails).
            val xmltvIdExact = hashSetOf<String>()
            val xmltvIdLower = hashMapOf<String, String>()
            val xmltvByNormName = hashMapOf<String, String>()
            val xmltvIcons = hashMapOf<String, String>()
            val rawPrograms = mutableListOf<XmltvProgram>()
            var epgWarning: String? = null

            for (epgUrl in discoveredEpgUrls) {
                runCatching {
                    readUri(epgUrl, sourceHeaders) { stream, _ ->
                        parseXmltv(
                            xml = Xml.newPullParser(),
                            input = stream,
                            nowMs = now,
                            onChannel = { ch ->
                                xmltvIdExact.add(ch.id)
                                xmltvIdLower.putIfAbsent(ch.id.lowercase(), ch.id)
                                if (ch.icon.isNotEmpty()) xmltvIcons.putIfAbsent(ch.id, ch.icon)
                                for (dn in ch.displayNames) {
                                    val norm = normalizeEpgKey(dn)
                                    if (norm.isNotEmpty()) xmltvByNormName.putIfAbsent(norm, ch.id)
                                }
                            },
                            onProgram = { prog ->
                                xmltvIdExact.add(prog.channelId)
                                xmltvIdLower.putIfAbsent(prog.channelId.lowercase(), prog.channelId)
                                rawPrograms.add(prog)
                            },
                        )
                    }
                }.onFailure { err ->
                    AppLog.w(TAG, "XMLTV load failed for ${source.name}: ${err.message}")
                    epgWarning = "Guide unavailable: ${err.message}"
                }
            }

            // Resolve best EPG ID per channel and keep only programmes for matched channels.
            val matchedEpgIds = hashSetOf<String>()
            val resolvedChannels = parsedChannels.map { ch ->
                val overrideId = overrides[ch.extId] ?: overrides[ch.name]
                val resolvedEpg = when {
                    !overrideId.isNullOrBlank() -> overrideId
                    ch.tvgId.isNotEmpty() && ch.tvgId in xmltvIdExact -> ch.tvgId
                    ch.tvgId.isNotEmpty() && xmltvIdLower.containsKey(ch.tvgId.lowercase()) ->
                        xmltvIdLower[ch.tvgId.lowercase()]!!
                    ch.tvgName.isNotEmpty() && xmltvByNormName.containsKey(normalizeEpgKey(ch.tvgName)) ->
                        xmltvByNormName[normalizeEpgKey(ch.tvgName)]!!
                    xmltvByNormName.containsKey(normalizeEpgKey(ch.name)) ->
                        xmltvByNormName[normalizeEpgKey(ch.name)]!!
                    else -> ch.tvgId
                }
                if (resolvedEpg.isNotEmpty()) matchedEpgIds.add(resolvedEpg)
                val logo = ch.logo.ifEmpty { xmltvIcons[resolvedEpg].orEmpty() }
                ch.copy(tvgId = resolvedEpg, logo = logo)
            }

            val keptPrograms = if (matchedEpgIds.isEmpty()) emptyList()
            else rawPrograms.filter { it.channelId in matchedEpgIds }

            synchronized(lock) {
                transaction {
                    db.delete("programs", "source_id=?", arrayOf(id))
                    db.delete("channels", "source_id=?", arrayOf(id))

                    val chStmt = db.compileStatement(
                        "INSERT INTO channels(source_id,ext_id,epg_id,name,num,grp,logo,url,headers,catchup_days,catchup_template,catchup_zone,fav,sort_order) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                    )
                    resolvedChannels.forEachIndexed { idx, ch ->
                        chStmt.clearBindings()
                        chStmt.bindString(1, id)
                        chStmt.bindString(2, ch.extId)
                        chStmt.bindString(3, ch.tvgId)
                        chStmt.bindString(4, ch.name)
                        chStmt.bindString(5, ch.number)
                        chStmt.bindString(6, ch.group)
                        chStmt.bindString(7, ch.logo)
                        chStmt.bindBlob(8, seal(ch.url))
                        chStmt.bindBlob(9, encodeHeaders(ch.headers))
                        chStmt.bindLong(10, ch.catchupDays.toLong())
                        chStmt.bindBlob(11, seal(ch.catchupTemplate))
                        chStmt.bindLong(12, ch.catchupZoneMinutes.toLong())
                        chStmt.bindLong(13, if (ch.extId in favs || ch.name in favs) 1L else 0L)
                        chStmt.bindLong(14, idx.toLong())
                        chStmt.executeInsert()
                    }
                    chStmt.close()

                    val progStmt = db.compileStatement(
                        "INSERT INTO programs(source_id,epg_id,start_ms,end_ms,title,subtitle,description,category,icon) VALUES(?,?,?,?,?,?,?,?,?)"
                    )
                    for (p in keptPrograms) {
                        progStmt.clearBindings()
                        progStmt.bindString(1, id)
                        progStmt.bindString(2, p.channelId)
                        progStmt.bindLong(3, p.startMs)
                        progStmt.bindLong(4, p.endMs)
                        progStmt.bindString(5, p.title)
                        progStmt.bindString(6, p.subtitle)
                        progStmt.bindString(7, p.description)
                        progStmt.bindString(8, p.category)
                        progStmt.bindString(9, p.icon)
                        progStmt.executeInsert()
                    }
                    progStmt.close()

                    db.execSQL(
                        "UPDATE sources SET last_sync=?, channel_count=?, program_count=?, last_error=? WHERE id=?",
                        arrayOf<Any?>(now, resolvedChannels.size, keptPrograms.size, epgWarning, id),
                    )
                }
            }
            return getSource(id)!!
        } catch (err: Exception) {
            synchronized(lock) {
                db.execSQL(
                    "UPDATE sources SET last_error=? WHERE id=?",
                    arrayOf<Any?>(err.message ?: "Refresh failed", id),
                )
            }
            throw err
        }
    }

    fun setGuideOverride(channelId: Long, epgId: String) = synchronized(lock) {
        val row = db.rawQuery("SELECT source_id, ext_id FROM channels WHERE id=?", arrayOf(channelId.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0) to c.getString(1) else null
        } ?: error("Channel not found")
        val clean = epgId.trim()
        transaction {
            if (clean.isEmpty()) {
                db.delete("overrides", "source_id=? AND channel_key=?", arrayOf(row.first, row.second))
            } else {
                db.execSQL(
                    "INSERT OR REPLACE INTO overrides(source_id,channel_key,epg_id) VALUES(?,?,?)",
                    arrayOf(row.first, row.second, clean),
                )
            }
            db.execSQL("UPDATE channels SET epg_id=? WHERE id=?", arrayOf<Any>(clean, channelId))
        }
    }

    fun groups(): List<IptvGroup> = synchronized(lock) {
        val out = mutableListOf<IptvGroup>()
        db.rawQuery(
            """SELECT c.grp, COUNT(*) FROM channels c
               JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 AND c.grp != ''
               GROUP BY c.grp
               ORDER BY MIN(s.rowid), MIN(c.sort_order)""",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)
                out.add(IptvGroup(id = "local-iptv:grp:$name", name = name, count = c.getInt(1)))
            }
        }
        out
    }

    fun guideInfo(): IptvGuideInfo = synchronized(lock) {
        val now = System.currentTimeMillis()
        val total = db.rawQuery(
            "SELECT COUNT(*) FROM channels c JOIN sources s ON s.id = c.source_id WHERE s.enabled = 1",
            null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

        var minStart = now
        var maxEnd = now + 86_400_000L
        var count = 0
        db.rawQuery(
            """SELECT COUNT(*), MIN(p.start_ms), MAX(p.end_ms) FROM programs p
               JOIN sources s ON s.id = p.source_id WHERE s.enabled = 1""",
            null,
        ).use { c ->
            if (c.moveToFirst()) {
                count = c.getInt(0)
                if (count > 0) {
                    minStart = c.getLong(1)
                    maxEnd = c.getLong(2)
                }
            }
        }
        IptvGuideInfo(minStart, maxEnd, count > 0, total)
    }

    fun channels(
        groupName: String? = null,
        favoritesOnly: Boolean = false,
        query: String? = null,
        offset: Int = 0,
        limit: Int = 100,
    ): Pair<List<IptvChannelRecord>, Int> = synchronized(lock) {
        val where = mutableListOf("s.enabled = 1")
        val args = mutableListOf<String>()
        if (favoritesOnly) where.add("c.fav = 1")
        if (!groupName.isNullOrBlank()) {
            where.add("c.grp = ?")
            args.add(groupName)
        }
        if (!query.isNullOrBlank()) {
            where.add("(c.name LIKE ? OR c.grp LIKE ? OR c.num LIKE ?)")
            val like = "%${query.trim()}%"
            args.add(like)
            args.add(like)
            args.add(like)
        }
        val clause = where.joinToString(" AND ")
        val total = db.rawQuery(
            "SELECT COUNT(*) FROM channels c JOIN sources s ON s.id = c.source_id WHERE $clause",
            args.toTypedArray(),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

        val now = System.currentTimeMillis()
        val out = mutableListOf<IptvChannelRecord>()
        val pageArgs = args + listOf(limit.coerceIn(1, 500).toString(), offset.coerceAtLeast(0).toString())
        db.rawQuery(
            """SELECT c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days
               FROM channels c JOIN sources s ON s.id = c.source_id
               WHERE $clause
               ORDER BY s.rowid ASC, c.sort_order ASC
               LIMIT ? OFFSET ?""",
            pageArgs.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val base = readChannelCursor(c)
                out.add(attachNowNext(base, now))
            }
        }
        out to total
    }

    fun channelById(id: Long): IptvChannelRecord? = synchronized(lock) {
        val now = System.currentTimeMillis()
        db.rawQuery(
            "SELECT id, source_id, ext_id, epg_id, name, num, grp, logo, fav, catchup_days FROM channels WHERE id=?",
            arrayOf(id.toString()),
        ).use { c -> if (c.moveToFirst()) attachNowNext(readChannelCursor(c), now) else null }
    }

    fun channelsByIds(ids: List<Long>): List<IptvChannelRecord> = synchronized(lock) {
        if (ids.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val placeholders = ids.joinToString(",") { "?" }
        val byId = hashMapOf<Long, IptvChannelRecord>()
        db.rawQuery(
            "SELECT id, source_id, ext_id, epg_id, name, num, grp, logo, fav, catchup_days FROM channels WHERE id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val ch = attachNowNext(readChannelCursor(c), now)
                byId[ch.id] = ch
            }
        }
        ids.mapNotNull { byId[it] }
    }

    fun channelByNumber(number: String): IptvChannelRecord? = synchronized(lock) {
        val clean = number.trim()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        db.rawQuery(
            """SELECT c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days
               FROM channels c JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 AND c.num = ?
               ORDER BY s.rowid ASC, c.sort_order ASC LIMIT 1""",
            arrayOf(clean),
        ).use { c -> if (c.moveToFirst()) attachNowNext(readChannelCursor(c), now) else null }
    }

    fun programById(id: Long): IptvProgramRecord? = synchronized(lock) {
        val now = System.currentTimeMillis()
        db.rawQuery(
            """SELECT p.id, c.id, c.name, p.epg_id, p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon, c.catchup_days
               FROM programs p
               JOIN channels c ON c.source_id = p.source_id AND c.epg_id = p.epg_id
               WHERE p.id = ? LIMIT 1""",
            arrayOf(id.toString()),
        ).use { c -> if (c.moveToFirst()) readProgramCursor(c, now) else null }
    }

    fun programs(channelIds: List<Long>, fromMs: Long, toMs: Long): List<IptvProgramRecord> = synchronized(lock) {
        if (channelIds.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val placeholders = channelIds.joinToString(",") { "?" }
        val args = channelIds.map { it.toString() } + listOf(fromMs.toString(), toMs.toString())
        val out = mutableListOf<IptvProgramRecord>()
        db.rawQuery(
            """SELECT p.id, c.id, c.name, p.epg_id, p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon, c.catchup_days
               FROM channels c
               JOIN programs p ON p.source_id = c.source_id AND p.epg_id = c.epg_id
               WHERE c.id IN ($placeholders) AND c.epg_id != '' AND p.end_ms > ? AND p.start_ms < ?
               ORDER BY p.start_ms ASC""",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) out.add(readProgramCursor(c, now))
        }
        out
    }

    fun toggleFavorite(channelId: Long): Boolean = synchronized(lock) {
        db.execSQL("UPDATE channels SET fav = 1 - fav WHERE id=?", arrayOf(channelId))
        db.rawQuery("SELECT fav FROM channels WHERE id=?", arrayOf(channelId.toString())).use { c ->
            c.moveToFirst() && c.getInt(0) == 1
        }
    }

    fun resolveChannelPlayback(channelId: Long): IptvPlaybackTarget = synchronized(lock) {
        db.rawQuery(
            "SELECT name, url, headers FROM channels WHERE id=?",
            arrayOf(channelId.toString()),
        ).use { c ->
            require(c.moveToFirst()) { "Channel not found" }
            val name = c.getString(0)
            val rawUrl = open(c.getBlob(1))
            val url = fillLiveNow(rawUrl)
            require(isAllowedStreamUrl(url)) { "Channel has no valid stream URL" }
            IptvPlaybackTarget(url, decodeHeaders(c.getBlob(2)), true, name, channelId)
        }
    }

    fun resolveProgramPlayback(programId: Long): IptvPlaybackTarget = synchronized(lock) {
        val now = System.currentTimeMillis()
        db.rawQuery(
            """SELECT c.id, c.name, c.url, c.headers, c.catchup_days, c.catchup_template, c.catchup_zone, p.start_ms, p.end_ms, p.title
               FROM programs p
               JOIN channels c ON c.source_id = p.source_id AND c.epg_id = p.epg_id
               WHERE p.id = ? LIMIT 1""",
            arrayOf(programId.toString()),
        ).use { c ->
            require(c.moveToFirst()) { "Programme not found" }
            val chId = c.getLong(0)
            val chName = c.getString(1)
            val liveUrl = fillLiveNow(open(c.getBlob(2)))
            val headers = decodeHeaders(c.getBlob(3))
            val catchupDays = c.getInt(4)
            val template = open(c.getBlob(5))
            val zoneMin = c.getInt(6)
            val startMs = c.getLong(7)
            val endMs = c.getLong(8)
            val title = c.getString(9)
            val canCatchup = catchupDays > 0 && template.isNotBlank() &&
                startMs < now && endMs >= now - catchupDays * 86_400_000L
            if (canCatchup) {
                val url = fillCatchupTemplate(template, startMs / 1000L, endMs / 1000L, zoneMin, now / 1000L)
                require(isAllowedStreamUrl(url)) { "Catch-up URL is invalid" }
                IptvPlaybackTarget(url, headers, false, "$title · $chName", chId)
            } else {
                require(isAllowedStreamUrl(liveUrl)) { "Channel has no valid stream URL" }
                IptvPlaybackTarget(liveUrl, headers, true, chName, chId)
            }
        }
    }

    fun fetchScores(league: String, dateYyyymmdd: String): List<IptvScoreFixture> {
        val path = SPORTS_LEAGUES[league] ?: error("Unsupported league $league")
        val cleanDate = dateYyyymmdd.filter(Char::isDigit).take(8)
        val url = buildString {
            append("https://site.api.espn.com/apis/site/v2/sports/$path/scoreboard")
            if (cleanDate.length == 8) append("?dates=$cleanDate")
        }
        val out = mutableListOf<IptvScoreFixture>()
        readUri(url) { stream, _ ->
            val root = JSONObject(boundedStream(stream, 6L shl 20).bufferedReader(Charsets.UTF_8).readText())
            val events = root.optJSONArray("events") ?: JSONArray()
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
                    return listOf("displayName", "shortDisplayName", "name", "location", "abbreviation")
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
        }
        return out
    }

    fun searchMatchChannels(teams: List<List<String>>, startMs: Long): List<IptvMatchChannel> = synchronized(lock) {
        if (teams.size != 2) return emptyList()
        val now = System.currentTimeMillis()
        val minStart = startMs - 3L * 3_600_000L
        val maxStart = startMs + 90L * 60_000L
        val best = linkedMapOf<Long, IptvMatchChannel>()

        db.rawQuery(
            """SELECT p.id, c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days,
                      p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon
               FROM programs p
               JOIN channels c ON c.source_id = p.source_id AND c.epg_id = p.epg_id
               JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 AND p.end_ms > ? AND p.start_ms BETWEEN ? AND ?""",
            arrayOf(startMs.toString(), minStart.toString(), maxStart.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val title = c.getString(13)
                val subtitle = c.getString(14)
                val desc = c.getString(15)
                val chName = c.getString(5)
                val rank = when {
                    matchesFixture("$title $subtitle", teams) -> 1
                    matchesFixture(desc, teams) -> 3
                    matchesFixture(chName, teams) -> 4
                    else -> continue
                }
                val chId = c.getLong(1)
                val progStart = c.getLong(11)
                val dist = kotlin.math.abs(progStart - startMs)
                val existing = best[chId]
                if (existing != null && (existing.rank < rank || (existing.rank == rank && existing.distanceMs <= dist))) {
                    continue
                }
                val catchupDays = c.getInt(10)
                val endMs = c.getLong(12)
                val prog = IptvProgramRecord(
                    id = c.getLong(0),
                    channelId = chId,
                    channelName = chName,
                    epgId = c.getString(4),
                    startMs = progStart,
                    endMs = endMs,
                    title = title,
                    subtitle = subtitle,
                    description = desc,
                    category = c.getString(16),
                    icon = c.getString(17),
                    catchup = catchupDays > 0 && progStart < now && endMs >= now - catchupDays * 86_400_000L,
                )
                val ch = IptvChannelRecord(
                    id = chId,
                    sourceId = c.getString(2),
                    extId = c.getString(3),
                    epgId = c.getString(4),
                    name = chName,
                    number = c.getString(6),
                    group = c.getString(7),
                    logo = c.getString(8),
                    favorite = c.getInt(9) == 1,
                    catchupDays = catchupDays,
                    currentProgram = prog,
                )
                best[chId] = IptvMatchChannel(ch, prog, rank, dist)
            }
        }
        best.values.sortedWith(compareBy<IptvMatchChannel> { it.rank }.thenBy { it.distanceMs }).take(50)
    }

    private fun readChannelCursor(c: android.database.Cursor) = IptvChannelRecord(
        id = c.getLong(0),
        sourceId = c.getString(1),
        extId = c.getString(2),
        epgId = c.getString(3),
        name = c.getString(4),
        number = c.getString(5),
        group = c.getString(6),
        logo = c.getString(7),
        favorite = c.getInt(8) == 1,
        catchupDays = c.getInt(9),
    )

    private fun readProgramCursor(c: android.database.Cursor, nowMs: Long): IptvProgramRecord {
        val startMs = c.getLong(4)
        val endMs = c.getLong(5)
        val catchupDays = c.getInt(11)
        return IptvProgramRecord(
            id = c.getLong(0),
            channelId = c.getLong(1),
            channelName = c.getString(2),
            epgId = c.getString(3),
            startMs = startMs,
            endMs = endMs,
            title = c.getString(6),
            subtitle = c.getString(7),
            description = c.getString(8),
            category = c.getString(9),
            icon = c.getString(10),
            catchup = catchupDays > 0 && startMs < nowMs && endMs >= nowMs - catchupDays * 86_400_000L,
        )
    }

    private fun attachNowNext(channel: IptvChannelRecord, nowMs: Long): IptvChannelRecord {
        if (channel.epgId.isEmpty()) return channel
        var current: IptvProgramRecord? = null
        var next: IptvProgramRecord? = null
        db.rawQuery(
            """SELECT id, start_ms, end_ms, title, subtitle, description, category, icon
               FROM programs
               WHERE source_id = ? AND epg_id = ? AND end_ms > ?
               ORDER BY start_ms ASC LIMIT 2""",
            arrayOf(channel.sourceId, channel.epgId, nowMs.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val startMs = c.getLong(1)
                val endMs = c.getLong(2)
                val prog = IptvProgramRecord(
                    id = c.getLong(0),
                    channelId = channel.id,
                    channelName = channel.name,
                    epgId = channel.epgId,
                    startMs = startMs,
                    endMs = endMs,
                    title = c.getString(3),
                    subtitle = c.getString(4),
                    description = c.getString(5),
                    category = c.getString(6),
                    icon = c.getString(7),
                    catchup = channel.catchupDays > 0 && startMs < nowMs && endMs >= nowMs - channel.catchupDays * 86_400_000L,
                )
                if (startMs <= nowMs && current == null) current = prog
                else if (next == null) next = prog
            }
        }
        return channel.copy(currentProgram = current, nextProgram = next)
    }

    fun close() = synchronized(lock) {
        db.close()
    }

    companion object {
        private const val TAG = "iptv"

        val SPORTS_LEAGUES = linkedMapOf(
            "NFL" to "football/nfl",
            "NBA" to "basketball/nba",
            "MLB" to "baseball/mlb",
            "NHL" to "hockey/nhl",
            "WNBA" to "basketball/wnba",
            "MLS" to "soccer/usa.1",
            "Premier League" to "soccer/eng.1",
            "LaLiga" to "soccer/esp.1",
            "Champions League" to "soccer/uefa.champions",
            "College Football" to "football/college-football",
        )
    }
}
