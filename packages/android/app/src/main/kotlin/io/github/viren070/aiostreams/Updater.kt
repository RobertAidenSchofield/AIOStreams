package io.github.viren070.aiostreams

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import io.github.viren070.aiostreams.logs.AppLog
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.tukaani.xz.XZInputStream

/**
 * Updates from the release feeds, as the desktop app's: each channel's newest
 * build sits on one release that every build replaces, with an `update.json`
 * naming the APK for each kind of processor. Falls back to GitHub Releases on
 * the configured repository when the rolling feed release is not published yet.
 * Installing asks the user.
 */
class Updater(
    private val activity: ComponentActivity,
    private val beforeInstall: (then: () -> Unit) -> Unit,
    private val send: (JsonObject) -> Unit,
) {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "updates") }
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    private val folder = File(activity.cacheDir, "updates")
    private val installedAction = "${activity.packageName}.UPDATE_INSTALLED"
    private val installed = if ("-nightly" in BuildConfig.VERSION_NAME) "nightly" else "stable"
    private var channel = installed
    private var ready: Ready? = null
    /** Waiting on the user to let this app install apps. */
    private var installing = false

    private class Ready(val file: File, val version: String)
    private class Candidate(
        val version: String,
        val fileName: String,
        val downloadUrl: String,
        val expectedSha256: String?,
        val unpackXz: Boolean,
    )

    private val recheck = object : Runnable {
        override fun run() {
            check(null)
            main.postDelayed(this, RECHECK_MS)
        }
    }

    private val results = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                        ?.let { activity.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                // Android ends the app to replace it.
                PackageInstaller.STATUS_SUCCESS -> {}
                else -> {
                    val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                    AppLog.w(TAG, "install failed: $message")
                    worker.execute {
                        report("error", ready?.version, activity.getString(R.string.update_install_failed, message))
                    }
                }
            }
        }
    }

    init {
        ContextCompat.registerReceiver(
            activity, results, IntentFilter(installedAction), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        worker.execute { folder.deleteRecursively() }
        main.postDelayed(recheck, RECHECK_MS)
    }

    /** False for a message that isn't about updates. */
    fun handle(type: String, message: JsonObject): Boolean {
        when (type) {
            "update-check" -> check(message["channel"]?.jsonPrimitive?.contentOrNull)
            "update-apply" -> beforeInstall { worker.execute { apply() } }
            else -> return false
        }
        return true
    }

    fun onResume() {
        if (installing && canInstall()) {
            installing = false
            worker.execute { apply() }
        }
    }

    fun release() {
        main.removeCallbacks(recheck)
        activity.unregisterReceiver(results)
        worker.shutdownNow()
    }

    /** `requested` null keeps the channel this copy came from. */
    private fun check(requested: String?) = worker.execute {
        // A build the release workflow didn't sign can't take its updates.
        if (!BuildConfig.ALLOW_UPDATES) return@execute report("off")
        if (requested != null && requested != channel) {
            channel = requested
            ready = null
        }
        ready?.let { return@execute report("ready", it.version) }
        report("checking")
        try {
            val candidate = findFromFeed()
                ?: findFromGitHubReleases()
                ?: return@execute report("current")
            report("downloading", candidate.version)
            val file = File(folder.apply { mkdirs() }, candidate.fileName.removeSuffix(XZ))
            fetch(candidate.downloadUrl).use { response ->
                val body = response.body.byteStream()
                val bytes = if (candidate.unpackXz) XZInputStream(body, MAX_UNPACK_KB) else body
                file.outputStream().use { bytes.copyTo(it) }
            }
            val expected = candidate.expectedSha256?.lowercase(Locale.ROOT)
            if (expected != null && sha256(file) != expected) {
                file.delete()
                return@execute report("error", error = activity.getString(R.string.update_damaged))
            }
            ready = Ready(file, candidate.version)
            report("ready", candidate.version)
        } catch (_: UpToDateException) {
            report("current")
        } catch (_: NoBuildForAbiException) {
            report("error", error = activity.getString(R.string.update_no_build))
        } catch (e: Exception) {
            AppLog.w(TAG, "update check", e)
            report("error", error = e.message ?: e.javaClass.simpleName)
        }
    }

    private fun feedTag(): String {
        val prefix = BuildConfig.UPDATE_CHANNEL_PREFIX.trim('/')
        return if (channel == "nightly") "$prefix-nightly" else prefix
    }

    /** Reads the rolling `<feed>/<tag>/update.json`. Returns null when current or when feed is 404. */
    private fun findFromFeed(): Candidate? {
        val base = BuildConfig.UPDATE_FEED.trimEnd('/')
        val feed = "$base/${feedTag()}"
        val body = tryFetch("$feed/update.json")?.use { it.body.string() } ?: return null
        val update = Json.parseToJsonElement(body).jsonObject
        val version = update["version"]!!.jsonPrimitive.content
        // Android installs nothing older, so leaving nightlies waits for the next release.
        if (update["versionCode"]!!.jsonPrimitive.long <= BuildConfig.VERSION_CODE) {
            throw UpToDateException()
        }
        val apks = update["apks"]!!.jsonObject
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in apks } ?: throw NoBuildForAbiException()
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

    /**
     * Fallback when `<feed>/<tag>/update.json` does not exist yet: inspects public GitHub
     * Releases on the configured fork repository (`https://github.com/<owner>/<repo>/releases/download`).
     */
    private fun findFromGitHubReleases(): Candidate? {
        val repo = githubRepoFromFeed(BuildConfig.UPDATE_FEED) ?: return null
        val json = fetchGitHubApi("https://api.github.com/repos/$repo/releases?per_page=20")
            .use { it.body.string() }
        val releases = Json.parseToJsonElement(json).jsonArray
        var bestVersion: String? = null
        var bestAsset: JsonObject? = null
        var bestRelease: JsonObject? = null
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
            if (BuildConfig.WITH_ONDA != isOndaRelease) continue
            val version = extractReleaseVersion(tag) ?: continue
            if (!isNewerVersion(version, BuildConfig.VERSION_NAME)) continue
            val matchingAsset = pickAbiApkAsset(assets.map { it.jsonObject }) ?: continue
            if (bestVersion == null || isNewerVersion(version, bestVersion)) {
                bestVersion = version
                bestAsset = matchingAsset
                bestRelease = release
            }
        }
        val version = bestVersion ?: return null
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
        for (abi in Build.SUPPORTED_ABIS) {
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
        val text = runCatching { fetch(url).use { it.body.string() } }.getOrNull() ?: return null
        for (line in text.lineSequence()) {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size == 2 && parts[1].removePrefix("*") == assetName && parts[0].length == 64) {
                return parts[0].lowercase(Locale.ROOT)
            }
        }
        return null
    }

    /** Before Android 8 one setting allows every source, and the installer asks for it itself. */
    private fun canInstall() =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || activity.packageManager.canRequestPackageInstalls()

    private fun apply() {
        val update = ready ?: return
        if (!canInstall()) {
            installing = true
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")),
            )
            return
        }
        try {
            val installer = activity.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(activity.packageName)
                // The default, internal storage only, refuses to update an app on an SD card used as internal storage.
                setInstallLocation(PackageInfo.INSTALL_LOCATION_AUTO)
                // Once this app installed itself, Android lets it update without asking.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val id = installer.createSession(params)
            UpdatedReceiver.expect(activity, update.version)
            installer.openSession(id).use { session ->
                session.openWrite("update.apk", 0, update.file.length()).use { out ->
                    update.file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val done = PendingIntent.getBroadcast(
                    activity, id, Intent(installedAction).setPackage(activity.packageName),
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                session.commit(done.intentSender)
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "install", e)
            report("error", update.version, activity.getString(R.string.update_install_failed, e.message))
        }
    }

    private fun fetch(url: String): Response = client.newCall(
        Request.Builder().url(url).header("User-Agent", USER_AGENT).build(),
    ).execute().also {
        if (!it.isSuccessful) {
            it.close()
            error(activity.getString(R.string.update_feed_answered, it.code))
        }
    }

    private fun tryFetch(url: String): Response? {
        val response = client.newCall(
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build(),
        ).execute()
        if (response.code == 404) {
            response.close()
            return null
        }
        if (!response.isSuccessful) {
            response.close()
            error(activity.getString(R.string.update_feed_answered, response.code))
        }
        return response
    }

    private fun fetchGitHubApi(url: String): Response = client.newCall(
        Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .build(),
    ).execute().also {
        if (!it.isSuccessful) {
            it.close()
            error(activity.getString(R.string.update_feed_answered, it.code))
        }
    }

    private fun report(state: String, version: String? = null, error: String? = null) {
        val message = buildJsonObject {
            put("type", "update-state")
            put("state", state)
            put("channel", channel)
            put("version", version)
            put("error", error)
        }
        main.post { send(message) }
    }

    private class NoBuildForAbiException : Exception()
    private class UpToDateException : Exception()

    private companion object {
        const val TAG = "updates"
        const val USER_AGENT = "AIOStreams-Android"
        const val RECHECK_MS = 6 * 60 * 60 * 1000L
        const val XZ = ".xz"
        const val MAX_UNPACK_KB = 32 * 1024
        val GITHUB_FEED_RE = Regex("^https?://github\\.com/([^/]+/[^/]+)/releases/download/?$", RegexOption.IGNORE_CASE)
        val VERSION_CORE_RE = Regex("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:-(.+))?$")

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
