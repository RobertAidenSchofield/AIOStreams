package io.github.viren070.aiostreams

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReleaseVerifierTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun mockHttp(routes: Map<String, Pair<Int, ByteArray>>): UpdateHttpAdapter =
        object : UpdateHttpAdapter {
            override fun get(url: String, headers: Map<String, String>): UpdateHttpAdapter.HttpResult {
                val (code, body) = routes[url] ?: (404 to ByteArray(0))
                return object : UpdateHttpAdapter.HttpResult {
                    override val statusCode: Int = code
                    override fun byteStream(): InputStream = ByteArrayInputStream(body)
                    override fun close() {}
                }
            }
        }

    private fun spec(
        allowUpdates: Boolean = true,
        versionName: String = "0.24.0-onda",
        versionCode: Long = 100L,
        withOnda: Boolean = true,
        abis: List<String> = listOf("arm64-v8a", "armeabi-v7a"),
    ) = BuildSpec(
        allowUpdates = allowUpdates,
        versionName = versionName,
        versionCode = versionCode,
        updateFeed = "https://github.com/RobertAidenSchofield/AIOStreams/releases/download",
        channelPrefix = if (withOnda) "android-onda" else "android",
        withOnda = withOnda,
        supportedAbis = abis,
    )

    @Test
    fun returnsOffWhenUpdatesDisabled() {
        val verifier = ReleaseVerifier(spec(allowUpdates = false), mockHttp(emptyMap()), tmp.newFolder())
        assertEquals(ReleaseVerifier.Outcome.Off, verifier.checkAndDownload("stable"))
    }

    @Test
    fun downloadsAndVerifiesRollingFeedUpdate() {
        val apkBytes = "fake-signed-onda-apk".toByteArray()
        val digest = sha256Hex(apkBytes)
        val feedJson = """
            {
              "version": "0.25.0-onda",
              "versionCode": 200,
              "apks": {
                "arm64-v8a": {
                  "name": "aiostreams-android-onda-arm64-v8a.apk",
                  "sha256": "$digest",
                  "size": ${apkBytes.size}
                }
              }
            }
        """.trimIndent().toByteArray()

        val http = mockHttp(
            mapOf(
                "https://github.com/RobertAidenSchofield/AIOStreams/releases/download/android-onda/update.json" to (200 to feedJson),
                "https://github.com/RobertAidenSchofield/AIOStreams/releases/download/android-onda/aiostreams-android-onda-arm64-v8a.apk" to (200 to apkBytes),
            )
        )
        val dir = tmp.newFolder()
        val verifier = ReleaseVerifier(spec(), http, dir)
        val outcome = verifier.checkAndDownload("stable")
        assertTrue(outcome is ReleaseVerifier.Outcome.Ready)
        val ready = outcome as ReleaseVerifier.Outcome.Ready
        assertEquals("0.25.0-onda", ready.version)
        assertTrue(ready.file.exists())
        assertEquals(digest, ReleaseVerifier.sha256(ready.file))
    }

    @Test
    fun rejectsCorruptedDownloadAndDeletesFile() {
        val apkBytes = "tampered-bytes".toByteArray()
        val feedJson = """
            {
              "version": "0.25.0-onda",
              "versionCode": 200,
              "apks": {
                "arm64-v8a": {
                  "name": "aiostreams-android-onda-arm64-v8a.apk",
                  "sha256": "0000000000000000000000000000000000000000000000000000000000000000",
                  "size": ${apkBytes.size}
                }
              }
            }
        """.trimIndent().toByteArray()

        val http = mockHttp(
            mapOf(
                "https://github.com/RobertAidenSchofield/AIOStreams/releases/download/android-onda/update.json" to (200 to feedJson),
                "https://github.com/RobertAidenSchofield/AIOStreams/releases/download/android-onda/aiostreams-android-onda-arm64-v8a.apk" to (200 to apkBytes),
            )
        )
        val dir = tmp.newFolder()
        val verifier = ReleaseVerifier(spec(), http, dir)
        assertEquals(ReleaseVerifier.Outcome.Damaged, verifier.checkAndDownload("stable"))
        assertFalse(File(dir, "aiostreams-android-onda-arm64-v8a.apk").exists())
    }

    @Test
    fun fallsBackToGitHubReleasesOn404AndFiltersOndaVariant() {
        val ondaBytes = "onda-v25-apk".toByteArray()
        val ondaSha = sha256Hex(ondaBytes)
        val releasesJson = """
            [
              {
                "tag_name": "android-v0.26.0",
                "draft": false,
                "assets": [
                  {"name": "aiostreams-android-arm64-v8a.apk", "browser_download_url": "https://cdn.test/std.apk"}
                ]
              },
              {
                "tag_name": "android-v0.25.0-onda",
                "draft": false,
                "assets": [
                  {"name": "AIOStreams-Onda-arm64-v8a.apk", "browser_download_url": "https://cdn.test/onda25.apk"},
                  {"name": "SHA256SUMS.txt", "browser_download_url": "https://cdn.test/SHA256SUMS.txt"}
                ]
              }
            ]
        """.trimIndent().toByteArray()

        val http = mockHttp(
            mapOf(
                "https://api.github.com/repos/RobertAidenSchofield/AIOStreams/releases?per_page=20" to (200 to releasesJson),
                "https://cdn.test/SHA256SUMS.txt" to (200 to "$ondaSha  AIOStreams-Onda-arm64-v8a.apk\n".toByteArray()),
                "https://cdn.test/onda25.apk" to (200 to ondaBytes),
            )
        )
        val verifier = ReleaseVerifier(spec(withOnda = true, versionName = "0.24.0-onda"), http, tmp.newFolder())
        val outcome = verifier.checkAndDownload("stable")
        assertTrue(outcome is ReleaseVerifier.Outcome.Ready)
        assertEquals("0.25.0-onda", (outcome as ReleaseVerifier.Outcome.Ready).version)
    }

    @Test
    fun semverComparisonHandlesStableOverNightlyAndTimestamps() {
        assertTrue(ReleaseVerifier.isNewerVersion("0.25.0-onda", "0.24.0-onda"))
        assertFalse(ReleaseVerifier.isNewerVersion("0.24.0-onda", "0.24.0-onda"))
        assertTrue(ReleaseVerifier.isNewerVersion("0.24.1-onda", "0.24.1-onda-nightly.202612290100"))
        assertTrue(ReleaseVerifier.isNewerVersion("0.24.1-onda-nightly.202612290200", "0.24.1-onda-nightly.202612290100"))
    }
}
