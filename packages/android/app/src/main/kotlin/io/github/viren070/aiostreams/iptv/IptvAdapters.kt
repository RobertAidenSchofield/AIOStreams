package io.github.viren070.aiostreams.iptv

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Internal seam for reading remote HTTP/HTTPS playlists, guides, and Xtream endpoints
 * (or Android `content://` documents). Real adapter uses OkHttp + ContentResolver; tests inject a mock.
 */
internal fun interface IptvFetcher {
    fun open(
        uri: String,
        headers: Map<String, String>,
        readTimeoutMs: Int,
        consume: (InputStream, String) -> Unit,
    )
}

/**
 * Internal seam for encrypting credentials and stream URLs at rest.
 * Production uses AndroidKeyStore-wrapped envelope encryption; tests use an in-memory adapter.
 */
internal interface SecretBox {
    fun seal(value: String): ByteArray
    fun open(bytes: ByteArray?): String
}

internal class OkHttpIptvFetcher(
    private val client: OkHttpClient = defaultHttpClient,
    private val openContentUri: ((String) -> InputStream?)? = null,
) : IptvFetcher {
    override fun open(
        uri: String,
        headers: Map<String, String>,
        readTimeoutMs: Int,
        consume: (InputStream, String) -> Unit,
    ) {
        if (uri.startsWith("content://")) {
            val stream = openContentUri?.invoke(uri) ?: error("Could not open local file")
            stream.use { consume(it, uri) }
            return
        }
        require(isAllowedWebUrl(uri)) { "Source URL must be http or https" }
        val callClient = if (readTimeoutMs == DEFAULT_READ_TIMEOUT_MS) client
        else client.newBuilder().readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
        val reqBuilder = Request.Builder().url(uri)
        var hasUa = false
        for ((k, v) in headers) {
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            reqBuilder.header(k, v)
        }
        if (!hasUa) reqBuilder.header("User-Agent", DEFAULT_USER_AGENT)
        callClient.newCall(reqBuilder.build()).execute().use { resp ->
            val code = resp.code
            if (code == 401 || code == 403) error("HTTP $code while loading source")
            require(code in 200..299) { "HTTP $code while loading source" }
            resp.body.byteStream().use { consume(it, resp.request.url.toString()) }
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT = "AIOStreams/1.0 (Linux; Android)"
        const val DEFAULT_READ_TIMEOUT_MS = 120_000
        val defaultHttpClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun forAndroid(context: Context): OkHttpIptvFetcher {
            val app = context.applicationContext
            return OkHttpIptvFetcher(defaultHttpClient) { uri ->
                app.contentResolver.openInputStream(Uri.parse(uri))
            }
        }
    }
}

/** Envelope-encrypted SecretBox backed by one AndroidKeyStore KEK + one fast in-memory AES-256 DEK. */
internal class AndroidEnvelopeSecretBox(context: Context) : SecretBox {
    private val app = context.applicationContext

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

    private val dataKey: SecretKey by lazy {
        val prefs = app.getSharedPreferences("native-iptv-keys", Context.MODE_PRIVATE)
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

    override fun seal(value: String): ByteArray {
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

    override fun open(bytes: ByteArray?): String {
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

    private companion object {
        const val ENVELOPE_V2: Byte = 2
    }
}
