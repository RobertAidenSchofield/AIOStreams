package io.github.viren070.aiostreams.onda

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.robertschofield.onda.engine.FailureKind
import com.robertschofield.onda.engine.OndaPlayer
import com.robertschofield.onda.engine.OndaSettings
import com.robertschofield.onda.engine.OndaStream
import io.github.viren070.aiostreams.playback.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A fresh Onda session per file isolates credentials and cancels any pending live reconnect. */
@OptIn(UnstableApi::class)
internal class OndaEngineAdapter(private val context: Context) : Engine {
    override val description = "Onda Engine / Media3"
    private val main = Handler(Looper.getMainLooper())
    private var view: PlayerView? = null
    private var listener: Engine.Listener? = null
    private var session: OndaPlayer? = null
    private var controls = Change(paused = false, volume = 1.0, muted = false, speed = 1.0)
    private var visible = true
    private var released = false
    private var loaded = false
    private var seeking = false
    private var decoder: String? = null
    private var audioDecoder: String? = null
    private var last = PlayerState()
    @Volatile private var metrics = JsonObject(emptyMap())

    private fun dispatch(action: () -> Unit) {
        if (Looper.myLooper() == main.looper) {
            if (!released) action()
        } else main.post { if (!released) action() }
    }

    override fun start(listener: Engine.Listener) {
        this.listener = listener
        listener.onState(PlayerState(idle = true, paused = false, volume = 1.0, maxVolume = 1.0,
            muted = false, speed = 1.0, audio = Pick(null), subtitle = Pick(null)))
        listener.onTracks(emptyList())
        listener.onChapters(emptyList())
    }

    override fun createView(context: Context): View = PlayerView(context).also {
        view = it
        it.useController = false
        it.isFocusable = false
        it.subtitleView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    override fun load(request: LoadRequest) = dispatch {
        if (request.append) return@dispatch
        close()
        listener?.onEvent("start")
        listener?.onState(PlayerState(idle = false, buffering = true))
        listener?.onTracks(emptyList())
        listener?.onChapters(emptyList())
        val http = DefaultHttpDataSource.Factory().setDefaultRequestProperties(request.headers)
        val current = try {
            OndaPlayer(context, OndaSettings(useEngine = true), DefaultDataSource.Factory(context, http))
        } catch (_: RuntimeException) {
            listener?.onUnplayable("Onda session initialization failed")
            return@dispatch
        }
        session = current
        val p = current.player
        view?.player = p
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguages(*request.audioLanguages.toTypedArray())
            .setPreferredTextLanguages(*request.subtitleLanguages.toTypedArray())
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, request.subtitleMode == SubtitleMode.NONE)
            .setSelectUndeterminedTextLanguage(request.subtitleMode == SubtitleMode.ALWAYS)
            .setIgnoredTextSelectionFlags(if (request.subtitleMode == SubtitleMode.FORCED) C.SELECTION_FLAG_DEFAULT else 0)
            .build()
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (session === current) decoder = decoderName
            }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long) {
                if (session === current) audioDecoder = decoderName
            }
        })
        p.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (session === current) reportTracks(tracks)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (session !== current) return
                if (playbackState == Player.STATE_READY) {
                    if (!loaded) listener?.onEvent("loaded")
                    loaded = true
                    if (seeking) listener?.onEvent("restart")
                    seeking = false
                    p.videoFormat?.let { listener?.onVideo(it.width, it.height, it.frameRate.toDouble()) }
                }
                // Live EOF is consumed by Onda's reconnect controller.
                if (playbackState == Player.STATE_ENDED && !request.live) {
                    main.post { if (session === current) finish("eof") }
                }
            }
        })
        try {
            current.play(OndaStream(request.url, request.live, request.headers),
                if (request.live) 0L else request.startMs.toLong().coerceAtLeast(0))
            applyControls(controls)
            main.post(poll)
        } catch (_: RuntimeException) {
            close()
            listener?.onUnplayable("Onda could not open media")
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            val current = session ?: return
            val status = current.state.value
            val p = current.player
            val failure = status.failure
            if (failure != null) {
                // Wait for the engine's own recovery budget before handing off.
                if (failure == FailureKind.UNSUPPORTED_FORMAT || failure == FailureKind.DECODER_BUSY) {
                    close()
                    listener?.onUnplayable(failure.name)
                } else finish("error", failure.name)
                return
            }
            val pos = p.currentPosition.coerceAtLeast(0).toDouble()
            val state = PlayerState(positionMs = pos, durationMs = p.duration.takeIf { it > 0 }?.toDouble(),
                buffered = listOf(TimeRange(pos, maxOf(pos, p.bufferedPosition.toDouble()))),
                paused = !p.playWhenReady, buffering = status.buffering || status.reconnecting,
                idle = false, seeking = seeking, speed = p.playbackParameters.speed.toDouble(),
                volume = controls.volume, muted = controls.muted)
            if (state != last) listener?.onState(state.changesFrom(last))
            last = state
            metrics = buildJsonObject {
                put("engine", if (status.onEngine) "Onda Engine" else "Onda (Media3 fallback)")
                put("reconnects", status.reconnects)
                put("standbySwitches", status.standbySwitches)
                p.videoDecoderCounters?.let {
                    it.ensureUpdated()
                    put("renderedFrames", it.renderedOutputBufferCount)
                    put("droppedFrames", it.droppedBufferCount)
                }
                put("videoDecoder", decoder)
                put("audioDecoder", audioDecoder)
                p.videoFormat?.let {
                    put("videoMime", it.sampleMimeType)
                    put("videoCodecs", it.codecs)
                    put("width", it.width)
                    put("height", it.height)
                    put("frameRate", it.frameRate)
                }
                p.audioFormat?.let {
                    put("audioMime", it.sampleMimeType)
                    put("channels", it.channelCount)
                    put("sampleRate", it.sampleRate)
                }
            }
            if (current === session) main.postDelayed(this, 250)
        }
    }

    private fun reportTracks(tracks: Tracks) {
        var audio: String? = null
        var subtitle: String? = null
        val entries = mutableListOf<PlayerTrack>()
        tracks.groups.forEachIndexed { group, g ->
            if (g.type != C.TRACK_TYPE_AUDIO && g.type != C.TRACK_TYPE_TEXT) return@forEachIndexed
            val sound = g.type == C.TRACK_TYPE_AUDIO
            for (index in 0 until g.length) {
                val f = g.getTrackFormat(index)
                val id = "$group-$index"
                if (g.isTrackSelected(index)) {
                    if (sound) audio = id else subtitle = id
                }
                entries.add(PlayerTrack(id, if (sound) "audio" else "subtitle", f.label, f.language,
                    f.codecs ?: f.sampleMimeType, default = f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
                    forced = f.selectionFlags and C.SELECTION_FLAG_FORCED != 0))
            }
        }
        listener?.onTracks(entries)
        listener?.onState(PlayerState(audio = Pick(audio), subtitle = Pick(subtitle)))
    }

    private fun select(type: Int, pick: Pick) {
        val p = session?.player ?: return
        val builder = p.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
            .setTrackTypeDisabled(type, pick.id == null)
        pick.id?.let { id ->
            val g = p.currentTracks.groups.getOrNull(id.substringBefore('-').toIntOrNull() ?: return) ?: return
            val i = id.substringAfter('-').toIntOrNull() ?: return
            if (g.type != type || i !in 0 until g.length) return
            builder.addOverride(TrackSelectionOverride(g.mediaTrackGroup, i))
        }
        p.trackSelectionParameters = builder.build()
    }

    override fun change(change: Change) = dispatch {
        controls = controls.then(change).copy(audio = null, subtitle = null)
        applyControls(change)
    }

    private fun applyControls(change: Change) {
        val current = session ?: return
        change.paused?.let { current.player.playWhenReady = !it }
        current.volume = if (controls.muted == true) 0f else (controls.volume ?: 1.0).coerceIn(0.0, 1.0).toFloat()
        change.speed?.let { current.setUserSpeed(it.toFloat()) }
        change.audio?.let { select(C.TRACK_TYPE_AUDIO, it) }
        change.subtitle?.let { select(C.TRACK_TYPE_TEXT, it) }
    }

    override fun seek(positionMs: Double, snapMs: Double) = dispatch {
        val p = session?.player ?: return@dispatch
        val tolerance = (snapMs * 1000).toLong().coerceAtLeast(0)
        p.setSeekParameters(SeekParameters(tolerance, tolerance))
        seeking = true
        p.seekTo(positionMs.toLong().coerceAtLeast(0))
        if (p.playbackState == Player.STATE_READY) {
            seeking = false
            listener?.onEvent("restart")
        }
    }

    override fun setStyle(style: Style) = dispatch {
        view?.resizeMode = when (style.fit) {
            Fit.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            Fit.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            Fit.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        }
    }

    override fun setSubtitlesShown(shown: Boolean) = dispatch {
        visible = shown
        view?.subtitleView?.visibility = if (shown) View.VISIBLE else View.INVISIBLE
    }

    override fun addSubtitle(url: String, title: String?, language: String?, replace: Int?, select: Boolean) = dispatch {
        // PlayerChannel normally redirects to ExoPlayer before calling this method.
        if (select && session != null) listener?.onUnplayable("External subtitles require ExoPlayer")
    }

    override fun stats() = metrics
    override fun property(name: String): String? = null
    override fun setSettings(settings: PlayerSettings) = Unit
    override fun setDolbyVision(on: Boolean) = Unit
    override fun setSound(sound: Sound) = Unit

    private fun close() {
        main.removeCallbacks(poll)
        val old = session
        session = null
        view?.player = null
        old?.release()
        loaded = false
        seeking = false
        decoder = null
        audioDecoder = null
        last = PlayerState()
        metrics = JsonObject(emptyMap())
    }

    private fun finish(reason: String, error: String? = null) {
        if (session == null) return
        close()
        listener?.onState(PlayerState(idle = true, buffering = false))
        listener?.onEnded(reason, error, null)
    }

    override fun backgrounded(): Boolean {
        val current = session ?: return false
        current.backgrounded()
        return true
    }

    override fun resumed() {
        session?.resumed()
    }

    override fun stop() = dispatch { finish("stop") }

    override fun release() = dispatch {
        released = true
        close()
        listener = null
        view = null
    }
}
