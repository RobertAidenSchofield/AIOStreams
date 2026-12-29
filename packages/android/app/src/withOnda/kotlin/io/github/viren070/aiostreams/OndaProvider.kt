package io.github.viren070.aiostreams

import android.content.Context
import android.graphics.Color
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.robertschofield.onda.engine.OndaEngineNative
import com.robertschofield.onda.engine.OndaPlayer
import com.robertschofield.onda.engine.OndaSettings
import com.robertschofield.onda.engine.OndaStream
import io.github.viren070.aiostreams.iptv.MultiviewTileSession
import io.github.viren070.aiostreams.iptv.TileStatus
import io.github.viren070.aiostreams.playback.Engine

internal object OndaProvider {
    private val nativeAvailable: Boolean = try {
        OndaEngineNative.available
    } catch (_: LinkageError) {
        false
    }

    val factory: ((Context) -> Engine)? = if (nativeAvailable) {
        { context -> io.github.viren070.aiostreams.onda.OndaEngineAdapter(context) }
    } else null

    fun createMultiviewTile(
        context: Context,
        readAheadSeconds: Int,
        standbyReconnect: Boolean,
    ): MultiviewTileSession? = if (nativeAvailable) {
        OndaMultiviewTileSession(context, readAheadSeconds, standbyReconnect)
    } else null
}

@OptIn(UnstableApi::class)
private class OndaMultiviewTileSession(
    private val context: Context,
    private val readAheadSeconds: Int,
    private val standbyReconnect: Boolean,
) : MultiviewTileSession {
    private val playerView = PlayerView(context).apply {
        useController = false
        isFocusable = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        setShutterBackgroundColor(Color.BLACK)
    }
    private var session: OndaPlayer? = null
    private var audible = false
    private var initError: String? = null

    override val view: View get() = playerView

    override fun play(url: String, headers: Map<String, String>) {
        releaseSession()
        initError = null
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setDefaultRequestProperties(headers)
        val created = try {
            OndaPlayer(
                context,
                OndaSettings(
                    useEngine = true,
                    standbyReconnect = standbyReconnect,
                    readAheadSeconds = readAheadSeconds,
                    startBufferMs = 500,
                    resumeBufferMs = 1_000,
                    engineStartTimeoutMs = 5_000L,
                ),
                DefaultDataSource.Factory(context, http),
            )
        } catch (err: RuntimeException) {
            initError = err.message ?: "Onda initialization failed"
            return
        }
        session = created
        created.volume = if (audible) 1f else 0f
        playerView.player = created.player
        try {
            created.play(OndaStream(url, true, headers), 0L)
        } catch (err: RuntimeException) {
            releaseSession()
            initError = err.message ?: "Onda could not open stream"
        }
    }

    override fun setAudible(audible: Boolean) {
        this.audible = audible
        session?.volume = if (audible) 1f else 0f
    }

    override fun status(): TileStatus {
        val current = session
        if (current == null) {
            return TileStatus(
                engine = "Onda Engine",
                buffering = initError == null,
                reconnecting = false,
                reconnects = 0,
                standbySwitches = 0,
                failure = initError,
                width = 0,
                height = 0,
                frameRate = 0f,
            )
        }
        val st = current.state.value
        val vf = current.player.videoFormat
        return TileStatus(
            engine = if (st.onEngine) "Onda Engine" else "Onda (Media3)",
            buffering = st.buffering,
            reconnecting = st.reconnecting,
            reconnects = st.reconnects,
            standbySwitches = st.standbySwitches,
            failure = st.failure?.name ?: initError,
            width = vf?.width?.coerceAtLeast(0) ?: 0,
            height = vf?.height?.coerceAtLeast(0) ?: 0,
            frameRate = vf?.frameRate?.takeIf { it > 0 } ?: 0f,
        )
    }

    override fun backgrounded() {
        session?.backgrounded()
    }

    override fun resumed() {
        session?.resumed()
    }

    private fun releaseSession() {
        playerView.player = null
        session?.release()
        session = null
    }

    override fun release() = releaseSession()
}
