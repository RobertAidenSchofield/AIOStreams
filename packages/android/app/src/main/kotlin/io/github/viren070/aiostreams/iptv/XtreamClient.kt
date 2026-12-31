package io.github.viren070.aiostreams.iptv

import android.util.Base64
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

internal data class XtreamConfig(
    val server: String,
    val username: String,
    val password: String,
    val format: String = "ts",
    val userAgent: String = "",
)

internal data class XtreamAccountInfo(
    val status: String,
    val timezone: String,
    val allowedFormats: List<String>,
    val maxConnections: Int,
    val expDate: String?,
)

internal data class XtreamChannelEntry(
    val streamId: Int,
    val number: String,
    val name: String,
    val logo: String,
    val epgChannelId: String,
    val group: String,
    val catchupDays: Int,
)

/** Native Xtream Codes API client (`player_api.php` + `xmltv.php` + timeshift catch-up). */
internal class XtreamClient(private val config: XtreamConfig) {
    val base: String = normalizeServer(config.server)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun apiUrl(action: String? = null, extra: Map<String, String> = emptyMap()): String {
        val sb = StringBuilder("$base/player_api.php?username=${enc(config.username)}&password=${enc(config.password)}")
        if (action != null) sb.append("&action=").append(enc(action))
        for ((k, v) in extra) sb.append('&').append(enc(k)).append('=').append(enc(v))
        return sb.toString()
    }

    fun xmltvUrl(): String = "$base/xmltv.php?username=${enc(config.username)}&password=${enc(config.password)}"

    fun liveUrl(streamId: Int, preferredFormat: String = config.format): String {
        val ext = preferredFormat.lowercase(Locale.US).takeIf { it in setOf("ts", "m3u8") } ?: "ts"
        return "$base/live/${enc(config.username)}/${enc(config.password)}/$streamId.$ext"
    }

    fun archiveUrl(streamId: Int, startSec: Long, durationMin: Int, timezone: String): String {
        val tz = TimeZone.getTimeZone(timezone.ifBlank { "UTC" })
        val stamp = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US).apply { timeZone = tz }
            .format(Date(startSec * 1000L))
        val mins = durationMin.coerceAtLeast(1)
        return "$base/timeshift/${enc(config.username)}/${enc(config.password)}/$mins/$stamp/$streamId.ts"
    }

    fun catchupTemplate(streamId: Int, format: String = "ts"): String {
        val ext = format.lowercase(Locale.US).takeIf { it in setOf("ts", "m3u8") } ?: "ts"
        return "$base/timeshift/${enc(config.username)}/${enc(config.password)}/{duration:60}/{Y}-{m}-{d}:{H}-{M}/$streamId.$ext"
    }

    private fun <T> open(url: String, timeoutReadMs: Int = 45_000, consume: (InputStream) -> T): T {
        require(isAllowedWebUrl(url)) { "Xtream URL must be http or https" }
        val ua = config.userAgent.ifBlank { DEFAULT_USER_AGENT }
        val callClient = httpClient.newBuilder()
            .readTimeout(timeoutReadMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .header("Accept", "application/json, application/xml, text/xml, */*")
            .build()
        callClient.newCall(req).execute().use { resp ->
            val code = resp.code
            if (code == 401 || code == 403) error("Xtream server refused login ($code)")
            require(code in 200..299) { "Xtream server returned HTTP $code" }
            return resp.body.byteStream().use(consume)
        }
    }

    private fun getText(url: String, limitBytes: Long = 32L shl 20): String =
        open(url) { stream -> boundedStream(stream, limitBytes).bufferedReader(Charsets.UTF_8).readText() }

    fun verifyAccount(): XtreamAccountInfo {
        val root = JSONObject(getText(apiUrl(), 2L shl 20))
        val user = root.optJSONObject("user_info") ?: error("Invalid Xtream login response")
        val auth = user.opt("auth")?.toString()?.toIntOrNull() ?: 0
        require(auth == 1) { "Xtream server refused login" }
        val status = user.optString("status", "Active")
        require(status.equals("Active", ignoreCase = true) || status.isBlank()) {
            "Xtream account status is $status"
        }
        val formats = mutableListOf<String>()
        user.optJSONArray("allowed_output_formats")?.let { arr ->
            for (i in 0 until arr.length()) {
                val f = arr.optString(i).lowercase(Locale.US)
                if (f.isNotEmpty()) formats.add(f)
            }
        }
        val serverInfo = root.optJSONObject("server_info")
        val tz = serverInfo?.optString("timezone")?.takeIf { it.isNotBlank() } ?: "UTC"
        val maxConn = user.opt("max_connections")?.toString()?.toIntOrNull()?.coerceIn(1, 10) ?: 1
        val exp = user.optString("exp_date").takeIf { it.isNotBlank() && it != "null" }
        return XtreamAccountInfo(status, tz, formats, maxConn, exp)
    }

    fun fetchCategories(): Map<String, String> {
        val raw = getText(apiUrl("get_live_categories"), 8L shl 20).trim()
        if (!raw.startsWith("[")) return emptyMap()
        val arr = JSONArray(raw)
        val out = linkedMapOf<String, String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("category_id").trim()
            val name = obj.optString("category_name").trim()
            if (id.isNotEmpty() && name.isNotEmpty()) out[id] = name
        }
        return out
    }

    fun fetchLiveStreams(categories: Map<String, String>): List<XtreamChannelEntry> {
        val raw = getText(apiUrl("get_live_streams"), 48L shl 20).trim()
        require(raw.startsWith("[")) { "Xtream server returned no live channels" }
        val arr = JSONArray(raw)
        val out = ArrayList<XtreamChannelEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val streamId = obj.opt("stream_id")?.toString()?.toIntOrNull() ?: continue
            val name = obj.optString("name").trim().take(200)
            if (name.isEmpty()) continue
            val num = obj.opt("num")?.toString()?.trim()?.takeIf { it != "null" }.orEmpty().take(24)
            val catId = obj.optString("category_id").trim()
            val group = categories[catId].orEmpty().take(120)
            val icon = obj.optString("stream_icon").trim().takeIf(::isAllowedWebUrl).orEmpty().take(500)
            val epgId = obj.optString("epg_channel_id").trim().takeIf { it != "null" }.orEmpty().take(200)
            val archive = (obj.opt("tv_archive")?.toString()?.toIntOrNull() ?: 0) == 1
            val days = if (archive) {
                (obj.opt("tv_archive_duration")?.toString()?.toIntOrNull() ?: 0).coerceIn(0, 30)
            } else 0
            out.add(XtreamChannelEntry(streamId, num, name, icon, epgId, group, days))
        }
        return out
    }

    fun fetchShortEpg(streamId: Int, epgChannelId: String): List<XmltvProgram> {
        val actions = listOf(
            apiUrl("get_simple_data_table", mapOf("stream_id" to streamId.toString())),
            apiUrl("get_short_epg", mapOf("stream_id" to streamId.toString(), "limit" to "24")),
        )
        for (url in actions) {
            val parsed = runCatching {
                val raw = getText(url, 4L shl 20)
                val root = JSONObject(raw)
                val arr = root.optJSONArray("epg_listings") ?: return@runCatching emptyList<XmltvProgram>()
                val out = mutableListOf<XmltvProgram>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val startMs = item.opt("start_timestamp")?.toString()?.toLongOrNull()?.times(1000L)
                        ?: parseXmltvTime(item.optString("start"))
                        ?: continue
                    val endMs = item.opt("stop_timestamp")?.toString()?.toLongOrNull()?.times(1000L)
                        ?: parseXmltvTime(item.optString("end"))
                        ?: continue
                    if (endMs <= startMs) continue
                    val title = decodeMaybeBase64(item.optString("title")).trim().take(300)
                    if (title.isEmpty()) continue
                    val desc = decodeMaybeBase64(item.optString("description")).trim().take(1200)
                    out.add(XmltvProgram(epgChannelId, startMs, endMs, title, "", desc, "", ""))
                }
                out
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    companion object {
        internal const val DEFAULT_USER_AGENT = "AIOStreams/1.0 (Linux; Android)"
        internal val httpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        fun normalizeServer(raw: String): String {
            val trimmed = raw.trim()
            val withScheme = if (Regex("""^[a-z][a-z0-9+.-]*://""", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) {
                trimmed
            } else {
                "http://$trimmed"
            }
            val uri = URI(withScheme)
            require(uri.scheme?.lowercase(Locale.US) in setOf("http", "https") && !uri.host.isNullOrBlank()) {
                "Xtream server must be an http or https address"
            }
            val path = uri.rawPath.orEmpty()
                .replace(Regex("""/(player_api|get|xmltv)\.php$""", RegexOption.IGNORE_CASE), "")
                .trimEnd('/')
            val port = if (uri.port > 0) ":${uri.port}" else ""
            return "${uri.scheme.lowercase(Locale.US)}://${uri.host}$port$path"
        }

        private fun decodeMaybeBase64(value: String): String {
            if (value.isBlank()) return ""
            return runCatching {
                val decoded = String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.none { it == '\uFFFD' || (it.code < 32 && it != '\n' && it != '\r' && it != '\t') }) {
                    decoded
                } else value
            }.getOrDefault(value)
        }
    }
}
