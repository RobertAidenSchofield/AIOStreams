package io.github.viren070.aiostreams

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import okhttp3.Request
import org.tukaani.xz.XZInputStream

/** Build-time configuration passed into [ReleaseVerifier] so verification logic has no static BuildConfig reads. */
internal data class BuildSpec(
    val allowUpdates: Boolean,
    val versionName: String,
    val versionCode: Long,
    val updateFeed: String,
    val channelPrefix: String,
    val withOnda: Boolean,
    val supportedAbis: List<String>,
)

/** Seam for fetching update manifests, GitHub Releases JSON, checksums, and APK binaries. */
internal interface UpdateHttpAdapter {
    interface HttpResult : Closeable {
        val statusCode: Int
        val isSuccessful: Boolean get() = statusCode in 200..299
        fun byteStream(): InputStream
        fun readText(): String = byteStream().bufferedReader(Charsets.UTF_8).readText()
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResult
}

internal class OkHttpUpdateAdapter(private val client: OkHttpClient) : UpdateHttpAdapter {
    override fun get(url: String, headers: Map<String, String>): UpdateHttpAdapter.HttpResult {
        val req = Request.Builder().url(url).apply {
            for ((k, v) in headers) header(k, v)
        }.build()
        val resp = client.newCall(req).execute()
        return object : UpdateHttpAdapter.HttpResult {
            override val statusCode: Int = resp.code
            override fun byteStream(): InputStream = resp.body.byteStream()
            override fun close() = resp.close()
        }
    }
}

/**
 * Deep Release Verifier module: selects an eligible update from the rolling feed (or falls back
 * to public GitHub Releases on HTTP 404), downloads and unpacks `.apk` / `.apk.xz`, and verifies
 * its SHA-256 digest before handing a verified file back to the Android installer adapter.
 */
internal class ReleaseVerifier(
    private val spec: BuildSpec,
    private val http: UpdateHttpAdapter,
    private val downloadDir: File,
) {
    sealed interface Outcome {
        data object Off : Outcome
        data object Current : Outcome
        data class Ready(val file: File, val version: String) : Outcome
        data object NoBuildForAbi : Outcome
        data object Damaged : Outcome
        data class HttpError(val code: Int) : Outcome
    }

    private data class Candidate(
        val version: String,
        val fileName: String,
        val downloadUrl: String,
        val expectedSha256: String?,
        val unpackXz: Boolean,
    )

    private class NoBuildForAbiException : Exception()
    private class UpToDateException : Exception()
    private class HttpStatusException(val code: Int) : Exception("HTTP $code")

    fun checkAndDownload(
        channel: String,
        onDownloading: (version: String) -> Unit = {},
    ): Outcome {
        if (!spec.allowUpdates) return Outcome.Off
        return try {
            val candidate = findFromFeed(channel)
                ?: findFromGitHubReleases(channel)
                ?: return Outcome.Current
            onDownloading(candidate.version)
            val file = File(downloadDir.apply { mkdirs() }, candidate.fileName.removeSuffix(XZ))
            fetch(candidate.downloadUrl).use { response ->
                val body = response.byteStream()
                val bytes = if (candidate.unpackXz) XZInputStream(body, MAX_UNPACK_KB) else body
                file.outputStream().use { bytes.copyTo(it) }
            }
            val expected = candidate.expectedSha256?.lowercase(Locale.ROOT)
            if (expected != null && sha256(file) != expected) {
                file.delete()
                return Outcome.Damaged
            }
            Outcome.Ready(file, candidate.version)
        } catch (_: UpToDateException) {
            Outcome.Current
        } catch (_: NoBuildForAbiException) {
            Outcome.NoBuildForAbi
        } catch (e: HttpStatusException) {
            Outcome.HttpError(e.code)
        }
    }

    private fun feedTag(channel: String): String {
        val prefix = spec.channelPrefix.trim('/')
        return if (channel == "nightly") "$prefix-nightly" else prefix
    }

    private fun findFromFeed(channel: String): Candidate? {
        val base = spec.updateFeed.trimEnd('/')
        val feed = "$base/${feedTag(channel)}"
        val body = tryFetch("$feed/update.json")?.use { it.readText() } ?: return null
        val update = Json.parseToJsonElement(body).jsonObject
        val version = update["version"]!!.jsonPrimitive.content
        if (update["versionCode"]!!.jsonPrimitive.long <= spec.versionCode) {
            throw UpToDateException()
        }
        val apks = update["apks"]!!.jsonObject
        val abi = spec.supportedAbis.firstOrNull { it in apks } ?: throw NoBuildForAbiException()
        val apk = apks[abi]!!.jsonObject.let { it["packed"]?.jsonObject ?: it }
        val name = apk["name"]!!.jsonPrimitive.content
        val explicitUrl = apk["url"]?.jsonPrimitive?.contentOrNull?.takeIf {
            it.startsWith("https://") || it.startsWith("http://")
        }
        val sha = apk["sha256"]!!.jsonPrimitive.content
        return Candidate(
            version = version,
            fileName = name,
            downloadUrl = explicitUrl ?: "$feed/$name",
            expectedSha256 = sha,
            unpackXz = name.endsWith(XZ),
        )
    }

    private fun findFromGitHubReleases(channel: String): Candidate? {
        val repo = githubRepoFromFeed(spec.updateFeed) ?: return null
        val json = fetch(
            "https://api.github.com/repos/$repo/releases?per_page=20",
            mapOf("Accept" to "application/vnd.github+json"),
        ).use { it.readText() }
        val releases = Json.parseToJsonElement(json).jsonArray
        var bestVersion: String? = null
        var bestAsset: JsonObject? = null
        var bestRelease: JsonObject? = null
        var sawEligibleReleaseWithoutAbi = false

        for (element in releases) {
            val release = element.jsonObject
            if (release["draft"]?.jsonPrimitive?.booleanOrNull == true) continue
            val tag = release["tag_name"]?.jsonPrimitive?.contentOrNull ?: continue
            val tagLower = tag.lowercase(Locale.ROOT)
            if (channel != "nightly" && "nightly" in tagLower) continue
            val assets = release["assets"]?.jsonArray ?: continue
            val isOndaRelease = "onda" in tagLower || assets.any { asset ->
                val n = asset.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: ""
                "onda" in n && n.endsWith(".apk")
            }
            if (spec.withOnda != isOndaRelease) continue
            val version = extractReleaseVersion(tag) ?: continue
            if (!isNewerVersion(version, spec.versionName)) continue
            val matchingAsset = pickAbiApkAsset(assets.map { it.jsonObject })
            if (matchingAsset == null) {
                sawEligibleReleaseWithoutAbi = true
                continue
            }
            if (bestVersion == null || isNewerVersion(version, bestVersion)) {
                bestVersion = version
                bestAsset = matchingAsset
                bestRelease = release
            }
        }
        val version = bestVersion ?: if (sawEligibleReleaseWithoutAbi) throw NoBuildForAbiException() else return null
        val asset = bestAsset ?: return null
        val release = bestRelease ?: return null
        val name = asset["name"]?.jsonPrimitive?.contentOrNull ?: return null
        val url = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
        val digest = asset["digest"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
            ?.substringAfter(':')
            ?: fetchChecksumFromRelease(release, name)
        return Candidate(
            version = version,
            fileName = name,
            downloadUrl = url,
            expectedSha256 = digest,
            unpackXz = false,
        )
    }

    private fun pickAbiApkAsset(assets: List<JsonObject>): JsonObject? {
        val apks = assets.filter { asset ->
            val name = asset["name"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: return@filter false
            name.endsWith(".apk")
        }
        for (abi in spec.supportedAbis) {
            val match = apks.firstOrNull { asset ->
                val name = asset["name"]?.jsonPrimitive?.contentOrNull?.lowercase(Locale.ROOT) ?: ""
                abi.lowercase(Locale.ROOT) in name
            }
            if (match != null) return match
        }
        return null
    }

    private fun fetchChecksumFromRelease(release: JsonObject, assetName: String): String? {
        val sumsAsset = release["assets"]?.jsonArray?.firstOrNull {
            it.jsonObject["name"]?.jsonPrimitive?.contentOrNull.equals("SHA256SUMS.txt", ignoreCase = true)
        }?.jsonObject ?: return null
        val url = sumsAsset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: return null
        val text = runCatching { fetch(url).use { it.readText() } }.getOrNull() ?: return null
        for (line in text.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[1].removePrefix("*") == assetName && parts[0].length == 64) {
                return parts[0].lowercase(Locale.ROOT)
            }
        }
        return null
    }

    private fun fetch(url: String, extraHeaders: Map<String, String> = emptyMap()): UpdateHttpAdapter.HttpResult {
        val headers = linkedMapOf("User-Agent" to USER_AGENT).apply { putAll(extraHeaders) }
        val response = http.get(url, headers)
        if (!response.isSuccessful) {
            val code = response.statusCode
            response.close()
            throw HttpStatusException(code)
        }
        return response
    }

    private fun tryFetch(url: String): UpdateHttpAdapter.HttpResult? {
        val response = http.get(url, mapOf("User-Agent" to USER_AGENT))
        if (response.statusCode == 404) {
            response.close()
            return null
        }
        if (!response.isSuccessful) {
            val code = response.statusCode
            response.close()
            throw HttpStatusException(code)
        }
        return response
    }

    companion object {
        const val USER_AGENT = "AIOStreams-Android"
        const val XZ = ".xz"
        const val MAX_UNPACK_KB = 32 * 1024
        private val GITHUB_FEED_RE = Regex("^https?://github\\.com/([^/]+/[^/]+)/releases/download/?$", RegexOption.IGNORE_CASE)
        private val VERSION_CORE_RE = Regex("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:-(.+))?$")

        fun githubRepoFromFeed(feed: String): String? =
            GITHUB_FEED_RE.matchEntire(feed.trim())?.groupValues?.getOrNull(1)

        fun extractReleaseVersion(tag: String): String? {
            val cleaned = tag.trim()
                .removePrefix("android-v")
                .removePrefix("v")
            return cleaned.takeIf { VERSION_CORE_RE.matches(it) }
        }

        fun isNewerVersion(remote: String, current: String): Boolean {
            val r = VERSION_CORE_RE.matchEntire(remote.trim().removePrefix("v")) ?: return false
            val c = VERSION_CORE_RE.matchEntire(current.trim().removePrefix("v")) ?: return true
            for (i in 1..3) {
                val rv = r.groupValues[i].toIntOrNull() ?: 0
                val cv = c.groupValues[i].toIntOrNull() ?: 0
                if (rv != cv) return rv > cv
            }
            val rSuffix = r.groupValues[4].lowercase(Locale.ROOT)
            val cSuffix = c.groupValues[4].lowercase(Locale.ROOT)
            val rNightly = "nightly" in rSuffix
            val cNightly = "nightly" in cSuffix
            if (rNightly != cNightly) return !rNightly
            if (rNightly && cNightly) {
                val rNum = rSuffix.substringAfterLast('.').toLongOrNull() ?: 0L
                val cNum = cSuffix.substringAfterLast('.').toLongOrNull() ?: 0L
                if (rNum != cNum) return rNum > cNum
            }
            return false
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
