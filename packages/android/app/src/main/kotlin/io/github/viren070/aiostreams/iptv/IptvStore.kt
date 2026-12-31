package io.github.viren070.aiostreams.iptv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Xml
import io.github.viren070.aiostreams.logs.AppLog
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal data class IptvSourceRecord(
    val id: String,
    val profileKey: String = "",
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
    val minStartMs: Long = 0L,
    val maxEndMs: Long = 0L,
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
    val sourceCount: Int,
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
 * High-speed encrypted on-device SQLite store for native Android IPTV.
 *
 * Uses envelope encryption (one AndroidKeyStore-wrapped AES-256 DEK kept in memory)
 * so importing thousands of channels takes milliseconds instead of minutes, SQLite WAL
 * mode with batched EPG lookups (zero N+1 queries), in-memory metadata caches, and
 * per-profile scoping so IPTV stays on one chosen profile.
 */
internal class IptvStore(private val context: Context) {
    private val writeLock = Any()
    private val cacheLock = Any()
    private val guideInfoCache = hashMapOf<String, IptvGuideInfo>()
    private val groupsCache = hashMapOf<String, List<IptvGroup>>()
    private val claimedProfiles = hashSetOf<String>()
    private val shortEpgFetched = hashMapOf<Long, Long>()

    private val db: SQLiteDatabase by lazy {
        val file = context.noBackupFilesDir.resolve("native-iptv.db")
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            runCatching { enableWriteAheadLogging() }
            rawQuery("PRAGMA synchronous = NORMAL", null).close()
            rawQuery("PRAGMA temp_store = MEMORY", null).close()
            rawQuery("PRAGMA cache_size = -16384", null).close()
            execSQL("PRAGMA foreign_keys = ON")
            execSQL(
                """CREATE TABLE IF NOT EXISTS sources(
                    id TEXT PRIMARY KEY,
                    profile_key TEXT NOT NULL DEFAULT '',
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
                    min_start_ms INTEGER NOT NULL DEFAULT 0,
                    max_end_ms INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT
                )"""
            )
            ensureColumn(this, "sources", "profile_key", "TEXT NOT NULL DEFAULT ''")
            ensureColumn(this, "sources", "min_start_ms", "INTEGER NOT NULL DEFAULT 0")
            ensureColumn(this, "sources", "max_end_ms", "INTEGER NOT NULL DEFAULT 0")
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
            execSQL("CREATE INDEX IF NOT EXISTS idx_programs_start ON programs(source_id, epg_id, start_ms, end_ms)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_programs_window ON programs(start_ms, end_ms)")
            execSQL(
                """CREATE TABLE IF NOT EXISTS programs_stage(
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
            execSQL("CREATE INDEX IF NOT EXISTS idx_programs_stage_src ON programs_stage(source_id, epg_id)")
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

    private fun ensureColumn(db: SQLiteDatabase, table: String, col: String, def: String) {
        val cols = hashSetOf<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        if (col !in cols) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $col $def")
        }
    }

    private fun invalidateCaches() = synchronized(cacheLock) {
        guideInfoCache.clear()
        groupsCache.clear()
    }

    /** Master KEK in AndroidKeyStore — used only once per app process to wrap/unwrap the DEK. */
    private val masterKey: SecretKey by lazy {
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

    /** Fast in-memory AES-256 DEK protected at rest by AndroidKeyStore envelope wrapping. */
    private val dataKey: SecretKey by lazy {
        val prefs = context.getSharedPreferences("native-iptv-keys", Context.MODE_PRIVATE)
        val wrapped = prefs.getString("dek_v1", null)
        if (wrapped != null) {
            val raw = runCatching {
                val bytes = Base64.decode(wrapped, Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, bytes, 0, 12))
                cipher.doFinal(bytes, 12, bytes.size - 12)
            }.getOrNull()
            if (raw != null && raw.size == 32) return@lazy SecretKeySpec(raw, "AES")
        }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey)
        val sealed = cipher.iv + cipher.doFinal(fresh)
        prefs.edit().putString("dek_v1", Base64.encodeToString(sealed, Base64.NO_WRAP)).apply()
        SecretKeySpec(fresh, "AES")
    }

    /** Prefix byte `0x02` marks DEK-sealed blobs; legacy blobs without it fall back to masterKey. */
    private fun seal(value: String): ByteArray {
        if (value.isEmpty()) return ByteArray(0)
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, dataKey, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return ByteArray(1 + 12 + ct.size).apply {
            this[0] = ENVELOPE_V2
            System.arraycopy(iv, 0, this, 1, 12)
            System.arraycopy(ct, 0, this, 13, ct.size)
        }
    }

    private fun open(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return ""
        if (bytes.size > 13 && bytes[0] == ENVELOPE_V2) {
            return runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, dataKey, GCMParameterSpec(128, bytes, 1, 12))
                String(cipher.doFinal(bytes, 13, bytes.size - 13), Charsets.UTF_8)
            }.getOrDefault("")
        }
        if (bytes.size <= 12) return ""
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, bytes, 0, 12))
            String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun encodeHeaders(headers: Map<String, String>): ByteArray {
        if (headers.isEmpty()) return ByteArray(0)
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
        db.beginTransactionNonExclusive()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Adopts any legacy unscoped (`profile_key = ''`) sources into the first real profile that opens IPTV. */
    private fun claimLegacySourcesIfNeeded(profileKey: String) {
        if (profileKey.isBlank()) return
        synchronized(cacheLock) {
            if (profileKey in claimedProfiles) return
            claimedProfiles.add(profileKey)
        }
        val hasLegacy = db.rawQuery("SELECT 1 FROM sources WHERE profile_key = '' LIMIT 1", null).use { it.moveToFirst() }
        if (!hasLegacy) return
        synchronized(writeLock) {
            transaction {
                db.execSQL("UPDATE sources SET profile_key=? WHERE profile_key=''", arrayOf(profileKey))
            }
        }
        invalidateCaches()
    }

    private fun readUri(uri: String, headers: Map<String, String> = emptyMap(), consume: (InputStream, String) -> Unit) {
        if (uri.startsWith("content://")) {
            val stream = context.contentResolver.openInputStream(Uri.parse(uri))
                ?: error("Could not open local file")
            stream.use { consume(it, uri) }
            return
        }
        require(isAllowedWebUrl(uri)) { "Source URL must be http or https" }
        val reqBuilder = Request.Builder().url(uri)
        var hasUa = false
        for ((k, v) in headers) {
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            reqBuilder.header(k, v)
        }
        if (!hasUa) reqBuilder.header("User-Agent", XtreamClient.DEFAULT_USER_AGENT)
        XtreamClient.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            require(code in 200..299) { "HTTP $code while loading source" }
            resp.body.byteStream().use { consume(it, resp.request.url.toString()) }
        }
    }

    fun listSources(profileKey: String = ""): List<IptvSourceRecord> {
        claimLegacySourcesIfNeeded(profileKey)
        val out = mutableListOf<IptvSourceRecord>()
        val sql = if (profileKey.isNotBlank()) {
            "SELECT id,profile_key,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,min_start_ms,max_end_ms,last_error FROM sources WHERE profile_key=? ORDER BY rowid ASC"
        } else {
            "SELECT id,profile_key,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,min_start_ms,max_end_ms,last_error FROM sources ORDER BY rowid ASC"
        }
        val args = if (profileKey.isNotBlank()) arrayOf(profileKey) else null
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(readSourceCursor(c))
        }
        return out
    }

    fun getSource(id: String): IptvSourceRecord? =
        db.rawQuery(
            "SELECT id,profile_key,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,min_start_ms,max_end_ms,last_error FROM sources WHERE id=?",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) readSourceCursor(c) else null }

    private fun readSourceCursor(c: android.database.Cursor): IptvSourceRecord {
        val cfgJson = runCatching { JSONObject(open(c.getBlob(4))) }.getOrElse { JSONObject() }
        val headers = decodeHeaders(c.getBlob(6))
        return IptvSourceRecord(
            id = c.getString(0),
            profileKey = c.getString(1),
            kind = c.getString(2),
            name = c.getString(3),
            m3uUrl = cfgJson.optString("m3uUrl"),
            epgUrl = open(c.getBlob(5)),
            server = cfgJson.optString("server"),
            username = cfgJson.optString("username"),
            password = cfgJson.optString("password"),
            format = cfgJson.optString("format", "ts"),
            userAgent = cfgJson.optString("userAgent"),
            headers = headers,
            maxStreams = c.getInt(7).coerceIn(1, 4),
            refreshHours = c.getInt(8).coerceIn(1, 168),
            enabled = c.getInt(9) == 1,
            lastSyncMs = c.getLong(10),
            channelCount = c.getInt(11),
            programCount = c.getInt(12),
            minStartMs = c.getLong(13),
            maxEndMs = c.getLong(14),
            lastError = c.getString(15),
        )
    }

    fun saveSource(input: IptvSourceRecord, clearEpg: Boolean = false): IptvSourceRecord = synchronized(writeLock) {
        val id = input.id.ifBlank { UUID.randomUUID().toString() }
        val existing = getSource(id)
        val profileKey = input.profileKey.ifBlank { existing?.profileKey.orEmpty() }
        val kind = if (input.kind == "xtream") "xtream" else "m3u"
        val cleanName = input.name.trim().ifEmpty {
            if (kind == "xtream") "Xtream IPTV" else "M3U Playlist"
        }.take(100)
        val resolvedM3u = input.m3uUrl.trim().ifEmpty { existing?.m3uUrl.orEmpty() }
        val resolvedEpg = input.epgUrl.trim().ifEmpty {
            if (clearEpg) "" else existing?.epgUrl.orEmpty()
        }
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
                """INSERT OR REPLACE INTO sources(id,profile_key,kind,name,config,epg_url,headers,max_streams,refresh_hours,enabled,last_sync,channel_count,program_count,min_start_ms,max_end_ms,last_error)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any?>(
                    id,
                    profileKey,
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
                    existing?.minStartMs ?: 0L,
                    existing?.maxEndMs ?: 0L,
                    existing?.lastError,
                ),
            )
        }
        invalidateCaches()
        getSource(id)!!
    }

    fun deleteSource(id: String) = synchronized(writeLock) {
        transaction {
            db.delete("programs", "source_id=?", arrayOf(id))
            db.delete("programs_stage", "source_id=?", arrayOf(id))
            db.delete("channels", "source_id=?", arrayOf(id))
            db.delete("overrides", "source_id=?", arrayOf(id))
            db.delete("sources", "id=?", arrayOf(id))
        }
        invalidateCaches()
    }

    fun refreshDueSources(): Boolean {
        val now = System.currentTimeMillis()
        val due = listSources().filter {
            it.enabled && (it.lastSyncMs == 0L || now - it.lastSyncMs >= it.refreshHours * 3_600_000L)
        }
        var refreshedAny = false
        for (source in due) {
            runCatching { refreshSource(source.id) }
                .onSuccess { refreshedAny = true }
                .onFailure { AppLog.w(TAG, "auto-refresh failed for ${source.name}: ${it.message}") }
        }
        return refreshedAny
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
                } else if (discoveredEpgUrls.isEmpty()) {
                    deriveXtreamEpgFromM3u(source.m3uUrl)?.let { discoveredEpgUrls.add(it) }
                }
            }

            // Collect overrides and favourites before swapping.
            val overrides = mutableMapOf<String, String>()
            val favs = hashSetOf<String>()
            db.rawQuery("SELECT channel_key, epg_id FROM overrides WHERE source_id=?", arrayOf(id)).use { c ->
                while (c.moveToNext()) overrides[c.getString(0)] = c.getString(1)
            }
            db.rawQuery("SELECT ext_id, name FROM channels WHERE source_id=? AND fav=1", arrayOf(id)).use { c ->
                while (c.moveToNext()) {
                    favs.add(c.getString(0))
                    favs.add(c.getString(1))
                }
            }

            // Pre-index playlist channels so XMLTV programmes stream straight to SQLite without
            // buffering hundreds of thousands of unrelated programmes in Java heap.
            val wantedExactIds = hashSetOf<String>()
            val wantedLowerIds = hashSetOf<String>()
            val wantedNormNames = hashSetOf<String>()
            val wantedCleanNames = hashSetOf<String>()
            var maxCatchupDays = 0
            for (ch in parsedChannels) {
                if (ch.catchupDays > maxCatchupDays) maxCatchupDays = ch.catchupDays
                val ov = overrides[ch.extId] ?: overrides[ch.name]
                val effectiveId = ov?.takeIf { it.isNotBlank() } ?: ch.tvgId
                if (effectiveId.isNotEmpty()) {
                    wantedExactIds.add(effectiveId)
                    val lower = effectiveId.lowercase(Locale.US)
                    wantedLowerIds.add(lower)
                    wantedLowerIds.add(lower.replace(Regex("""@(sd|hd|fhd|uhd|4k|hevc|raw|vip)$"""), ""))
                    if ('.' in lower) {
                        val c = cleanEpgName(lower.substringBefore('.'))
                        if (c.isNotEmpty()) wantedCleanNames.add(c)
                    }
                }
                normalizeEpgKey(ch.tvgName).takeIf { it.isNotEmpty() }?.let { wantedNormNames.add(it) }
                normalizeEpgKey(ch.name).takeIf { it.isNotEmpty() }?.let { wantedNormNames.add(it) }
                cleanEpgName(ch.tvgName).takeIf { it.isNotEmpty() }?.let { wantedCleanNames.add(it) }
                cleanEpgName(ch.name).takeIf { it.isNotEmpty() }?.let { wantedCleanNames.add(it) }
            }

            val pastWindowMs = maxOf(12L * 3_600_000L, maxCatchupDays.toLong() * 86_400_000L)
            val futureWindowMs = when {
                parsedChannels.size > 4000 -> 2L * 86_400_000L
                parsedChannels.size > 1000 -> 4L * 86_400_000L
                else -> 7L * 86_400_000L
            }

            // Clear staging table for this source before streaming XMLTV.
            synchronized(writeLock) {
                transaction { db.delete("programs_stage", "source_id=?", arrayOf(id)) }
            }

            val xmltvIdExact = hashSetOf<String>()
            val xmltvIdLower = hashMapOf<String, String>()
            val xmltvChannels = mutableListOf<XmltvChannel>()
            val xmltvIcons = hashMapOf<String, String>()
            val candidateXmltvIds = hashSetOf<String>()
            var xmltvChannelsSeen = 0
            var xmltvProgramsSeen = 0
            var stagedPrograms = 0
            var epgWarning: String? = null

            val stageBatch = ArrayList<XmltvProgram>(1000)
            fun flushStage() {
                if (stageBatch.isEmpty()) return
                synchronized(writeLock) {
                    transaction {
                        val stmt = db.compileStatement(
                            "INSERT INTO programs_stage(source_id,epg_id,start_ms,end_ms,title,subtitle,description,category,icon) VALUES(?,?,?,?,?,?,?,?,?)"
                        )
                        for (p in stageBatch) {
                            stmt.clearBindings()
                            stmt.bindString(1, id)
                            stmt.bindString(2, p.channelId)
                            stmt.bindLong(3, p.startMs)
                            stmt.bindLong(4, p.endMs)
                            stmt.bindString(5, p.title)
                            stmt.bindString(6, p.subtitle)
                            stmt.bindString(7, p.description)
                            stmt.bindString(8, p.category)
                            stmt.bindString(9, p.icon)
                            stmt.executeInsert()
                        }
                        stmt.close()
                    }
                }
                stagedPrograms += stageBatch.size
                stageBatch.clear()
            }

            fun matchesWantedId(rawId: String): Boolean {
                if (rawId in candidateXmltvIds || rawId in wantedExactIds) return true
                val lower = rawId.lowercase(Locale.US)
                if (lower in wantedLowerIds) return true
                if ('.' in lower && cleanEpgName(lower.substringBefore('.')) in wantedCleanNames) return true
                val norm = normalizeEpgKey(rawId)
                if (norm.isNotEmpty() && norm in wantedNormNames) return true
                val clean = cleanEpgName(rawId)
                return clean.isNotEmpty() && clean in wantedCleanNames
            }

            for (epgUrl in discoveredEpgUrls) {
                runCatching {
                    readUri(epgUrl, sourceHeaders) { stream, _ ->
                        parseXmltv(
                            xml = Xml.newPullParser(),
                            input = stream,
                            nowMs = now,
                            pastWindowMs = pastWindowMs,
                            futureWindowMs = futureWindowMs,
                            onChannel = { ch ->
                                xmltvChannelsSeen++
                                val idMatches = matchesWantedId(ch.id)
                                val nameMatches = !idMatches && ch.displayNames.any { d ->
                                    normalizeEpgKey(d) in wantedNormNames || cleanEpgName(d) in wantedCleanNames
                                }
                                if (idMatches || nameMatches) {
                                    candidateXmltvIds.add(ch.id)
                                    xmltvChannels.add(ch)
                                    if (ch.icon.isNotEmpty()) xmltvIcons.putIfAbsent(ch.id, ch.icon)
                                }
                            },
                            onProgram = { prog ->
                                xmltvProgramsSeen++
                                if (matchesWantedId(prog.channelId)) {
                                    xmltvIdExact.add(prog.channelId)
                                    xmltvIdLower.putIfAbsent(prog.channelId.lowercase(Locale.US), prog.channelId)
                                    stageBatch.add(prog)
                                    if (stageBatch.size >= 1000) flushStage()
                                }
                            },
                        )
                    }
                    flushStage()
                }.onFailure { err ->
                    flushStage()
                    AppLog.w(TAG, "XMLTV load failed for ${source.name}: ${err.message}")
                    if (stagedPrograms == 0) {
                        epgWarning = "Guide unavailable: ${err.message}"
                    }
                }
            }

            // A channel declaration without listings must not shadow a usable guide.
            val xmltvByNormName = hashMapOf<String, String>()
            val xmltvByCleanName = hashMapOf<String, String>()
            for (ch in xmltvChannels) {
                if (ch.id !in xmltvIdExact) continue
                for (name in ch.displayNames) {
                    val key = normalizeEpgKey(name)
                    if (key.isNotEmpty()) xmltvByNormName.putIfAbsent(key, ch.id)
                    val clean = cleanEpgName(name)
                    if (clean.isNotEmpty()) xmltvByCleanName.putIfAbsent(clean, ch.id)
                }
                val idNorm = normalizeEpgKey(ch.id)
                if (idNorm.isNotEmpty()) xmltvByNormName.putIfAbsent(idNorm, ch.id)
                val idClean = cleanEpgName(ch.id.substringBefore('.'))
                if (idClean.isNotEmpty()) xmltvByCleanName.putIfAbsent(idClean, ch.id)
            }
            for (progChId in xmltvIdExact) {
                val idClean = cleanEpgName(progChId.substringBefore('.'))
                if (idClean.isNotEmpty()) xmltvByCleanName.putIfAbsent(idClean, progChId)
            }

            val resolvedChannels = parsedChannels.map { ch ->
                val overrideId = overrides[ch.extId] ?: overrides[ch.name]
                val resolvedEpg = overrideId?.takeIf { it.isNotBlank() }
                    ?: resolveGuideId(ch, xmltvIdExact, xmltvIdLower, xmltvByNormName, xmltvByCleanName)
                val logo = ch.logo.ifEmpty { xmltvIcons[resolvedEpg].orEmpty() }
                ch.copy(tvgId = resolvedEpg, logo = logo)
            }

            // Pre-encrypt headers once when all channels share the exact same source headers.
            val sharedHeaderBlob = encodeHeaders(sourceHeaders)

            var keptCount = 0
            var minStart = 0L
            var maxEnd = 0L

            synchronized(writeLock) {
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
                        chStmt.bindBlob(9, if (ch.headers == sourceHeaders) sharedHeaderBlob else encodeHeaders(ch.headers))
                        chStmt.bindLong(10, ch.catchupDays.toLong())
                        chStmt.bindBlob(11, if (ch.catchupTemplate.isEmpty()) ByteArray(0) else seal(ch.catchupTemplate))
                        chStmt.bindLong(12, ch.catchupZoneMinutes.toLong())
                        chStmt.bindLong(13, if (ch.extId in favs || ch.name in favs) 1L else 0L)
                        chStmt.bindLong(14, idx.toLong())
                        chStmt.executeInsert()
                    }
                    chStmt.close()

                    if (stagedPrograms > 0) {
                        db.execSQL(
                            """INSERT INTO programs(source_id,epg_id,start_ms,end_ms,title,subtitle,description,category,icon)
                               SELECT ps.source_id, ps.epg_id, ps.start_ms, ps.end_ms, ps.title, ps.subtitle, ps.description, ps.category, ps.icon
                               FROM programs_stage ps
                               WHERE ps.source_id = ?
                                 AND EXISTS (
                                   SELECT 1 FROM channels c
                                   WHERE c.source_id = ps.source_id AND c.epg_id = ps.epg_id AND c.epg_id != ''
                                 )""",
                            arrayOf(id),
                        )
                    }
                    db.delete("programs_stage", "source_id=?", arrayOf(id))

                    db.rawQuery(
                        "SELECT COUNT(*), COALESCE(MIN(start_ms),0), COALESCE(MAX(end_ms),0) FROM programs WHERE source_id=?",
                        arrayOf(id),
                    ).use { c ->
                        if (c.moveToFirst()) {
                            keptCount = c.getInt(0)
                            minStart = c.getLong(1)
                            maxEnd = c.getLong(2)
                        }
                    }

                    if (keptCount == 0 && epgWarning == null) {
                        epgWarning = when {
                            discoveredEpgUrls.isEmpty() -> "No XMLTV guide found. Add a guide URL or file."
                            xmltvProgramsSeen == 0 -> "No valid XMLTV programmes found near today ($xmltvChannelsSeen XMLTV channels)."
                            else -> "Guide loaded ($xmltvProgramsSeen programmes) but none matched playlist channel IDs or names."
                        }
                    }

                    db.execSQL(
                        "UPDATE sources SET last_sync=?, channel_count=?, program_count=?, min_start_ms=?, max_end_ms=?, last_error=? WHERE id=?",
                        arrayOf<Any?>(now, resolvedChannels.size, keptCount, minStart, maxEnd, epgWarning, id),
                    )
                }
            }
            synchronized(cacheLock) { shortEpgFetched.clear() }
            invalidateCaches()
            return getSource(id)!!
        } catch (err: Exception) {
            synchronized(writeLock) {
                runCatching { db.delete("programs_stage", "source_id=?", arrayOf(id)) }
                db.execSQL(
                    "UPDATE sources SET last_error=? WHERE id=?",
                    arrayOf<Any?>(err.message ?: "Refresh failed", id),
                )
            }
            invalidateCaches()
            throw err
        }
    }

    fun setGuideOverride(channelId: Long, epgId: String) = synchronized(writeLock) {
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
        invalidateCaches()
    }

    fun groups(profileKey: String = ""): List<IptvGroup> {
        claimLegacySourcesIfNeeded(profileKey)
        synchronized(cacheLock) {
            groupsCache[profileKey]?.let { return it }
        }
        val out = mutableListOf<IptvGroup>()
        val filter = if (profileKey.isNotBlank()) "AND s.profile_key = ?" else ""
        val args = if (profileKey.isNotBlank()) arrayOf(profileKey) else null
        db.rawQuery(
            """SELECT c.grp, COUNT(*) FROM channels c
               JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 $filter AND c.grp != ''
               GROUP BY c.grp
               ORDER BY MIN(s.rowid), MIN(c.sort_order)""",
            args,
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)
                out.add(IptvGroup(id = "local-iptv:grp:$name", name = name, count = c.getInt(1)))
            }
        }
        synchronized(cacheLock) { groupsCache[profileKey] = out }
        return out
    }

    /** O(sources) fast guide metadata read — never scans the programs table. */
    fun guideInfo(profileKey: String = ""): IptvGuideInfo {
        claimLegacySourcesIfNeeded(profileKey)
        synchronized(cacheLock) {
            guideInfoCache[profileKey]?.let { return it }
        }
        val now = System.currentTimeMillis()
        val filter = if (profileKey.isNotBlank()) "AND profile_key = ?" else ""
        val args = if (profileKey.isNotBlank()) arrayOf(profileKey) else null
        val info = db.rawQuery(
            """SELECT COUNT(*), COALESCE(SUM(channel_count),0), COALESCE(SUM(program_count),0),
                      MIN(CASE WHEN min_start_ms > 0 THEN min_start_ms END),
                      MAX(CASE WHEN max_end_ms > 0 THEN max_end_ms END),
                      SUM(CASE WHEN kind = 'xtream' THEN 1 ELSE 0 END)
               FROM sources WHERE enabled = 1 $filter""",
            args,
        ).use { c ->
            if (c.moveToFirst()) {
                val srcCount = c.getInt(0)
                val chCount = c.getInt(1)
                val progCount = c.getInt(2)
                val minS = if (!c.isNull(3) && c.getLong(3) > 0L) c.getLong(3) else now
                val maxE = if (!c.isNull(4) && c.getLong(4) > 0L) c.getLong(4) else now + 86_400_000L
                val hasXtream = c.getInt(5) > 0
                IptvGuideInfo(minS, maxE, progCount > 0 || hasXtream, chCount, srcCount)
            } else {
                IptvGuideInfo(now, now + 86_400_000L, false, 0, 0)
            }
        }
        synchronized(cacheLock) { guideInfoCache[profileKey] = info }
        return info
    }

    fun channels(
        profileKey: String = "",
        groupName: String? = null,
        favoritesOnly: Boolean = false,
        query: String? = null,
        offset: Int = 0,
        limit: Int = 100,
    ): Pair<List<IptvChannelRecord>, Int> {
        claimLegacySourcesIfNeeded(profileKey)
        val where = mutableListOf("s.enabled = 1")
        val args = mutableListOf<String>()
        if (profileKey.isNotBlank()) {
            where.add("s.profile_key = ?")
            args.add(profileKey)
        }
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
        val raw = mutableListOf<IptvChannelRecord>()
        val pageArgs = args + listOf(limit.coerceIn(1, 500).toString(), offset.coerceAtLeast(0).toString())
        db.rawQuery(
            """SELECT c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days
               FROM channels c JOIN sources s ON s.id = c.source_id
               WHERE $clause
               ORDER BY s.rowid ASC, c.sort_order ASC
               LIMIT ? OFFSET ?""",
            pageArgs.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) raw.add(readChannelCursor(c))
        }
        return attachNowNextBatch(raw, now) to total
    }

    fun channelById(id: Long): IptvChannelRecord? {
        val now = System.currentTimeMillis()
        val base = db.rawQuery(
            "SELECT id, source_id, ext_id, epg_id, name, num, grp, logo, fav, catchup_days FROM channels WHERE id=?",
            arrayOf(id.toString()),
        ).use { c -> if (c.moveToFirst()) readChannelCursor(c) else null } ?: return null
        return attachNowNextBatch(listOf(base), now).first()
    }

    fun channelsByIds(ids: List<Long>): List<IptvChannelRecord> {
        if (ids.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val placeholders = ids.joinToString(",") { "?" }
        val raw = mutableListOf<IptvChannelRecord>()
        db.rawQuery(
            "SELECT id, source_id, ext_id, epg_id, name, num, grp, logo, fav, catchup_days FROM channels WHERE id IN ($placeholders)",
            ids.map { it.toString() }.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) raw.add(readChannelCursor(c))
        }
        val byId = attachNowNextBatch(raw, now).associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    fun channelByNumber(profileKey: String, number: String): IptvChannelRecord? {
        claimLegacySourcesIfNeeded(profileKey)
        val clean = number.trim()
        if (clean.isEmpty()) return null
        val now = System.currentTimeMillis()
        val filter = if (profileKey.isNotBlank()) "AND s.profile_key = ?" else ""
        val args = if (profileKey.isNotBlank()) arrayOf(profileKey, clean) else arrayOf(clean)
        val base = db.rawQuery(
            """SELECT c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days
               FROM channels c JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 $filter AND c.num = ?
               ORDER BY s.rowid ASC, c.sort_order ASC LIMIT 1""",
            args,
        ).use { c -> if (c.moveToFirst()) readChannelCursor(c) else null } ?: return null
        return attachNowNextBatch(listOf(base), now).first()
    }

    fun programById(id: Long): IptvProgramRecord? {
        val now = System.currentTimeMillis()
        return db.rawQuery(
            """SELECT p.id, c.id, c.name, p.epg_id, p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon, c.catchup_days
               FROM programs p
               JOIN channels c ON c.source_id = p.source_id AND c.epg_id = p.epg_id
               WHERE p.id = ? LIMIT 1""",
            arrayOf(id.toString()),
        ).use { c -> if (c.moveToFirst()) readProgramCursor(c, now) else null }
    }

    fun programs(channelIds: List<Long>, fromMs: Long, toMs: Long): List<IptvProgramRecord> {
        if (channelIds.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        fun query(): List<IptvProgramRecord> {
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
            return out
        }
        val first = query()
        val haveChannels = first.mapTo(hashSetOf()) { it.channelId }
        val missing = channelIds.filter { it !in haveChannels }
        if (missing.isNotEmpty() && hydrateXtreamShortEpg(missing, now)) {
            return query()
        }
        return first
    }

    /**
     * On-demand fallback for Xtream providers whose `xmltv.php` is empty, blocked, or failed:
     * fetches `get_simple_data_table` / `get_short_epg` for visible channels and caches them in SQLite.
     */
    private fun hydrateXtreamShortEpg(channelIds: List<Long>, nowMs: Long): Boolean {
        val placeholders = channelIds.joinToString(",") { "?" }
        data class Target(val chId: Long, val sourceId: String, val extId: String, val epgId: String)
        val targets = mutableListOf<Target>()
        db.rawQuery(
            """SELECT c.id, c.source_id, c.ext_id, c.epg_id
               FROM channels c
               JOIN sources s ON s.id = c.source_id
               WHERE c.id IN ($placeholders) AND s.enabled = 1 AND s.kind = 'xtream' AND s.program_count = 0""",
            channelIds.map { it.toString() }.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val chId = c.getLong(0)
                val stale = synchronized(cacheLock) {
                    val prev = shortEpgFetched[chId] ?: 0L
                    nowMs - prev >= 30L * 60_000L
                }
                if (stale) {
                    targets.add(Target(chId, c.getString(1), c.getString(2), c.getString(3)))
                }
            }
        }
        if (targets.isEmpty()) return false
        val sourcesById = hashMapOf<String, XtreamClient>()
        var addedAny = false
        for (target in targets.take(10)) {
            synchronized(cacheLock) { shortEpgFetched[target.chId] = nowMs }
            val streamId = target.extId.removePrefix("xc:").toIntOrNull() ?: continue
            val client = sourcesById[target.sourceId] ?: run {
                val src = getSource(target.sourceId) ?: continue
                XtreamClient(XtreamConfig(src.server, src.username, src.password, src.format, src.userAgent))
                    .also { sourcesById[target.sourceId] = it }
            }
            val epgKey = target.epgId.ifBlank { target.extId }
            val fetched = runCatching { client.fetchShortEpg(streamId, epgKey) }.getOrDefault(emptyList())
            if (fetched.isEmpty()) continue
            addedAny = true
            synchronized(writeLock) {
                transaction {
                    if (target.epgId.isBlank()) {
                        db.execSQL("UPDATE channels SET epg_id=? WHERE id=?", arrayOf<Any>(epgKey, target.chId))
                    }
                    db.delete("programs", "source_id=? AND epg_id=?", arrayOf(target.sourceId, epgKey))
                    val stmt = db.compileStatement(
                        "INSERT INTO programs(source_id,epg_id,start_ms,end_ms,title,subtitle,description,category,icon) VALUES(?,?,?,?,?,?,?,?,?)"
                    )
                    for (p in fetched) {
                        stmt.clearBindings()
                        stmt.bindString(1, target.sourceId)
                        stmt.bindString(2, epgKey)
                        stmt.bindLong(3, p.startMs)
                        stmt.bindLong(4, p.endMs)
                        stmt.bindString(5, p.title)
                        stmt.bindString(6, p.subtitle)
                        stmt.bindString(7, p.description)
                        stmt.bindString(8, p.category)
                        stmt.bindString(9, p.icon)
                        stmt.executeInsert()
                    }
                    stmt.close()
                }
            }
        }
        return addedAny
    }

    fun toggleFavorite(channelId: Long): Boolean = synchronized(writeLock) {
        db.execSQL("UPDATE channels SET fav = 1 - fav WHERE id=?", arrayOf(channelId))
        db.rawQuery("SELECT fav FROM channels WHERE id=?", arrayOf(channelId.toString())).use { c ->
            c.moveToFirst() && c.getInt(0) == 1
        }
    }

    fun resolveChannelPlayback(channelId: Long): IptvPlaybackTarget =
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

    fun resolveProgramPlayback(programId: Long): IptvPlaybackTarget {
        val now = System.currentTimeMillis()
        return db.rawQuery(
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

    fun searchMatchChannels(profileKey: String, teams: List<List<String>>, startMs: Long): List<IptvMatchChannel> {
        claimLegacySourcesIfNeeded(profileKey)
        if (teams.size != 2) return emptyList()
        val now = System.currentTimeMillis()
        val minStart = startMs - 3L * 3_600_000L
        val maxStart = startMs + 90L * 60_000L
        val best = linkedMapOf<Long, IptvMatchChannel>()
        val filter = if (profileKey.isNotBlank()) "AND s.profile_key = ?" else ""
        val args = buildList {
            if (profileKey.isNotBlank()) add(profileKey)
            add(startMs.toString())
            add(minStart.toString())
            add(maxStart.toString())
        }.toTypedArray()

        db.rawQuery(
            """SELECT p.id, c.id, c.source_id, c.ext_id, c.epg_id, c.name, c.num, c.grp, c.logo, c.fav, c.catchup_days,
                      p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon
               FROM programs p
               JOIN channels c ON c.source_id = p.source_id AND c.epg_id = p.epg_id
               JOIN sources s ON s.id = c.source_id
               WHERE s.enabled = 1 $filter AND p.end_ms > ? AND p.start_ms BETWEEN ? AND ?""",
            args,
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
        return best.values.sortedWith(compareBy<IptvMatchChannel> { it.rank }.thenBy { it.distanceMs }).take(50)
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

    /** Single batched SQL query to attach Now + Next programmes for an entire page of channels. */
    private fun attachNowNextBatch(channels: List<IptvChannelRecord>, nowMs: Long): List<IptvChannelRecord> {
        if (channels.isEmpty()) return channels
        val withEpg = channels.filter { it.epgId.isNotEmpty() }
        if (withEpg.isEmpty()) return channels
        val currentMap = hashMapOf<Long, IptvProgramRecord>()
        val nextMap = hashMapOf<Long, IptvProgramRecord>()
        val horizonMs = nowMs + 6L * 3_600_000L
        val byChannelId = withEpg.associateBy { it.id }

        for (chunk in withEpg.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.id.toString() } + listOf(nowMs.toString(), horizonMs.toString())
            db.rawQuery(
                """SELECT p.id, c.id, p.start_ms, p.end_ms, p.title, p.subtitle, p.description, p.category, p.icon
                   FROM channels c
                   JOIN programs p ON p.source_id = c.source_id AND p.epg_id = c.epg_id
                   WHERE c.id IN ($placeholders) AND p.end_ms > ? AND p.start_ms < ?
                   ORDER BY c.id ASC, p.start_ms ASC""",
                args.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val chId = c.getLong(1)
                    val cur = currentMap[chId]
                    val nxt = nextMap[chId]
                    if (cur != null && nxt != null) continue
                    val ch = byChannelId[chId] ?: continue
                    val startMs = c.getLong(2)
                    val endMs = c.getLong(3)
                    val prog = IptvProgramRecord(
                        id = c.getLong(0),
                        channelId = ch.id,
                        channelName = ch.name,
                        epgId = ch.epgId,
                        startMs = startMs,
                        endMs = endMs,
                        title = c.getString(4),
                        subtitle = c.getString(5),
                        description = c.getString(6),
                        category = c.getString(7),
                        icon = c.getString(8),
                        catchup = ch.catchupDays > 0 && startMs < nowMs && endMs >= nowMs - ch.catchupDays * 86_400_000L,
                    )
                    if (startMs <= nowMs && cur == null) currentMap[chId] = prog
                    else if (startMs > nowMs && nxt == null) nextMap[chId] = prog
                }
            }
        }
        return channels.map { ch ->
            val cur = currentMap[ch.id]
            val nxt = nextMap[ch.id]
            if (cur == null && nxt == null) ch else ch.copy(currentProgram = cur, nextProgram = nxt)
        }
    }

    fun close() = synchronized(writeLock) {
        db.close()
    }

    companion object {
        private const val TAG = "iptv"
        private const val ENVELOPE_V2: Byte = 2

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
