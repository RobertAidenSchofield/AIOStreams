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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

/**
 * Thin Android adapter connecting [ReleaseVerifier] to [ComponentActivity],
 * [PackageInstaller], and the web shell bridge.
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
    private val verifier = ReleaseVerifier(
        spec = BuildSpec(
            allowUpdates = BuildConfig.ALLOW_UPDATES,
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE.toLong(),
            updateFeed = BuildConfig.UPDATE_FEED,
            channelPrefix = BuildConfig.UPDATE_CHANNEL_PREFIX,
            withOnda = BuildConfig.WITH_ONDA,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
        ),
        http = OkHttpUpdateAdapter(client),
        downloadDir = folder,
    )
    private val installedAction = "${activity.packageName}.UPDATE_INSTALLED"
    private val installed = if ("-nightly" in BuildConfig.VERSION_NAME) "nightly" else "stable"
    private var channel = installed
    private var ready: ReleaseVerifier.Outcome.Ready? = null
    /** Waiting on the user to let this app install apps. */
    private var installing = false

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
        if (!BuildConfig.ALLOW_UPDATES) return@execute report("off")
        if (requested != null && requested != channel) {
            channel = requested
            ready = null
        }
        ready?.let { return@execute report("ready", it.version) }
        report("checking")
        try {
            when (val outcome = verifier.checkAndDownload(channel) { version -> report("downloading", version) }) {
                ReleaseVerifier.Outcome.Off -> report("off")
                ReleaseVerifier.Outcome.Current -> report("current")
                is ReleaseVerifier.Outcome.Ready -> {
                    ready = outcome
                    report("ready", outcome.version)
                }
                ReleaseVerifier.Outcome.NoBuildForAbi ->
                    report("error", error = activity.getString(R.string.update_no_build))
                ReleaseVerifier.Outcome.Damaged ->
                    report("error", error = activity.getString(R.string.update_damaged))
                is ReleaseVerifier.Outcome.HttpError ->
                    report("error", error = activity.getString(R.string.update_feed_answered, outcome.code))
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "update check", e)
            report("error", error = e.message ?: e.javaClass.simpleName)
        }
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

    private companion object {
        const val TAG = "updates"
        const val RECHECK_MS = 6 * 60 * 60 * 1000L
    }
}
