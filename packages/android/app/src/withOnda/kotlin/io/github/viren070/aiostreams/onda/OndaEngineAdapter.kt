package io.github.viren070.aiostreams.onda

import android.content.Context
import android.os.Debug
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

/**
 * Adapts [OndaPlayer] to AIOStreams' [Engine] interface.
 *
 * Reuses a healthy live session during rapid channel zapping when headers and
 * engine settings match; isolates credentials by recreating the session whenever
 * headers change, when crossing between VOD and live, or after a fatal failure.
 */
@OptIn(UnstableApi::class)
internal class OndaEngineAdapter(private val context: Context) : Engine {
    override val description = "Onda Engine / Media3"
    private val main = Handler(Looper.getMainLooper())
    private var view: PlayerView? = null
    private var listener: Engine.Listener? = null
    private var session: OndaPlayer? = null
    private var controls = Change(paused = false, volume = 1.0, muted = false, speed = 1.0)
    private var standbyReconnect = true
    private var readAheadSeconds = 8
    private var activeLive = false
    private var activeHeaders: Map<String, String> = emptyMap()
    private var activeStandby = true
    private var activeReadAhead = 8
    private var audioEntries: List<Pair<Tracks.Group, Int>> = emptyList()
    private var subtitleEntries: List<Pair<Tracks.Group, Int>> = emptyList()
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
        listener.onState(
            PlayerState(
                idle = true,
                paused = false,
                volume = 1.0,
                maxVolume = 1.0,
                muted = false,
                speed = 1.0,
                audio = Pick(null),
                subtitle = Pick(null),
            )
        )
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
        val wantStandby = request.live && standbyReconnect
        val wantReadAhead = readAheadSeconds.coerceIn(2, 60)
        val reusable = session?.takeIf {
            request.live &&
                activeLive &&
                activeHeaders == request.headers &&
                activeStandby == wantStandby &&
                activeReadAhead == wantReadAhead &&
                it.state.value.failure == null
        }

        if (reusable == null) {
            close()
        } else {
            main.removeCallbacks(poll)
            loaded = false
            seeking = false
            audioEntries = emptyList()
            subtitleEntries = emptyList()
            last = PlayerState()
        }

        listener?.onEvent("start")
        listener?.onState(PlayerState(idle = false, buffering = true, reconnecting = false))
        listener?.onTracks(emptyList())
        listener?.onChapters(emptyList())

        val current = reusable ?: run {
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
                .setDefaultRequestProperties(request.headers)
            val created = try {
                OndaPlayer(
                    context,
                    OndaSettings(
                        useEngine = true,
                        standbyReconnect = wantStandby,
                        readAheadSeconds = wantReadAhead,
                        startBufferMs = if (request.live) 500 else 1_000,
                        resumeBufferMs = if (request.live) 1_000 else 2_000,
                        engineStartTimeoutMs = if (request.live) 5_000L else 10_000L,
                    ),
                    DefaultDataSource.Factory(context, http),
                )
            } catch (_: RuntimeException) {
                listener?.onUnplayable("Onda session initialization failed")
                return@dispatch
            }
            session = created
            activeHeaders = request.headers
            activeStandby = wantStandby
            activeReadAhead = wantReadAhead
            attachListeners(created)
            view?.player = created.player
            created
        }

        activeLive = request.live
        val p = current.player
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setPreferredAudioLanguages(*request.audioLanguages.toTypedArray())
            .setPreferredTextLanguages(*request.subtitleLanguages.toTypedArray())
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, request.subtitleMode == SubtitleMode.NONE)
            .setSelectUndeterminedTextLanguage(request.subtitleMode == SubtitleMode.ALWAYS)
            .setIgnoredTextSelectionFlags(if (request.subtitleMode == SubtitleMode.FORCED) C.SELECTION_FLAG_DEFAULT else 0)
            .build()

        try {
            current.play(
                OndaStream(request.url, request.live, request.headers),
                if (request.live) 0L else request.startMs.toLong().coerceAtLeast(0L),
            )
            applyControls(controls)
            main.post(poll)
        } catch (_: RuntimeException) {
            close()
            listener?.onUnplayable("Onda could not open media")
        }
    }

    private fun attachListeners(current: OndaPlayer) {
        val p = current.player
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (session === current) decoder = decoderName
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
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
                    if (!loaded) {
                        loaded = true
                        listener?.onState(PlayerState(buffering = false, reconnecting = false, paused = !p.playWhenReady))
                        listener?.onEvent("loaded")
                        listener?.onEvent("restart")
                    } else if (seeking) {
                        seeking = false
                        listener?.onState(PlayerState(buffering = false, seeking = false))
                        listener?.onEvent("restart")
                    }
                    p.videoFormat?.let { listener?.onVideo(it.width, it.height, it.frameRate.toDouble()) }
                }
                // Live EOF is consumed by Onda's reconnect controller.
                if (playbackState == Player.STATE_ENDED && !activeLive) {
                    main.post { if (session === current) finish("eof") }
                }
            }
        })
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
            val bufferedPos = p.bufferedPosition.coerceAtLeast(0).toDouble()
            val state = PlayerState(
                positionMs = pos,
                durationMs = p.duration.takeIf { it > 0 && !activeLive }?.toDouble(),
                buffered = listOf(TimeRange(pos, maxOf(pos, bufferedPos))),
                paused = !p.playWhenReady,
                buffering = status.buffering || status.reconnecting,
                reconnecting = status.reconnecting,
                idle = false,
                seeking = seeking,
                speed = p.playbackParameters.speed.toDouble(),
                volume = controls.volume,
                muted = controls.muted,
            )
            if (state != last) listener?.onState(state.changesFrom(last))
            last = state
            val runtime = Runtime.getRuntime()
            metrics = buildJsonObject {
                put("engine", if (status.onEngine) "Onda Engine" else "Onda (Media3 fallback)")
                put("live", activeLive)
                put("reconnecting", status.reconnecting)
                put("reconnects", status.reconnects)
                put("standbySwitches", status.standbySwitches)
                put("bufferedMs", (bufferedPos - pos).coerceAtLeast(0.0).toLong())
                p.videoDecoderCounters?.let {
                    it.ensureUpdated()
                    put("renderedFrames", it.renderedOutputBufferCount)
                    put("droppedFrames", it.droppedBufferCount)
                }
                decoder?.let { put("videoDecoder", it) }
                audioDecoder?.let { put("audioDecoder", it) }
                p.videoFormat?.let { f ->
                    f.sampleMimeType?.let { put("videoMime", it) }
                    f.codecs?.let { codecs ->
                        put("videoCodecs", codecs)
                        if (codecs.startsWith("dvhe") || codecs.startsWith("dvh1") ||
                            codecs.startsWith("dav1") || codecs.startsWith("dva1")
                        ) {
                            put("dolbyVisionCodecs", codecs)
                        }
                    }
                    put("width", f.width)
                    put("height", f.height)
                    put("frameRate", f.frameRate)
                    if (f.bitrate > 0) put("videoBitrate", f.bitrate)
                    f.colorInfo?.let { c ->
                        if (c.colorTransfer != C.INDEX_UNSET) put("colorTransfer", c.colorTransfer)
                        if (c.colorSpace != C.INDEX_UNSET) put("colorSpace", c.colorSpace)
                    }
                }
                p.audioFormat?.let { f ->
                    f.sampleMimeType?.let { put("audioMime", it) }
                    put("channels", f.channelCount)
                    put("sampleRate", f.sampleRate)
                    if (f.bitrate > 0) put("audioBitrate", f.bitrate)
                }
                put("javaHeap", runtime.totalMemory() - runtime.freeMemory())
                put("nativeHeap", Debug.getNativeHeapAllocatedSize())
            }
            if (current === session) main.postDelayed(this, 250)
        }
    }

    /** Numbers tracks 1..N per type so IDs match PlayerProtocol.pick's digit-only validation. */
    private fun reportTracks(tracks: Tracks) {
        var audio: String? = null
        var subtitle: String? = null
        val nextAudio = mutableListOf<Pair<Tracks.Group, Int>>()
        val nextSubtitle = mutableListOf<Pair<Tracks.Group, Int>>()
        val entries = mutableListOf<PlayerTrack>()
        for (g in tracks.groups) {
            if (g.type != C.TRACK_TYPE_AUDIO && g.type != C.TRACK_TYPE_TEXT) continue
            val sound = g.type == C.TRACK_TYPE_AUDIO
            for (index in 0 until g.length) {
                val f = g.getTrackFormat(index)
                val list = if (sound) nextAudio else nextSubtitle
                list.add(g to index)
                val id = list.size.toString()
                if (g.isTrackSelected(index)) {
                    if (sound) audio = id else subtitle = id
                }
                entries.add(
                    PlayerTrack(
                        id = id,
                        type = if (sound) "audio" else "subtitle",
                        title = f.label,
                        language = f.language?.takeIf { it != C.LANGUAGE_UNDETERMINED },
                        codec = f.codecs ?: f.sampleMimeType,
                        default = f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
                        forced = f.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                        hearingImpaired = f.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND != 0,
                        visualImpaired = f.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO != 0,
                    )
                )
            }
        }
        audioEntries = nextAudio
        subtitleEntries = nextSubtitle
        listener?.onTracks(entries)
        listener?.onState(PlayerState(audio = Pick(audio), subtitle = Pick(subtitle)))
    }

    private fun select(type: Int, pick: Pick) {
        val p = session?.player ?: return
        val builder = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(type)
            .setTrackTypeDisabled(type, pick.id == null)
        pick.id?.toIntOrNull()?.let { oneBased ->
            val list = if (type == C.TRACK_TYPE_AUDIO) audioEntries else subtitleEntries
            val (group, index) = list.getOrNull(oneBased - 1) ?: return
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, index))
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
        if (activeLive && positionMs <= 0.0) {
            seeking = true
            p.seekToDefaultPosition()
            if (p.playbackState == Player.STATE_READY) {
                seeking = false
                listener?.onEvent("restart")
            }
            return@dispatch
        }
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

    override fun setSettings(settings: PlayerSettings) = dispatch {
        standbyReconnect = settings.ondaStandbyReconnect
        readAheadSeconds = settings.ondaReadAheadSeconds.coerceIn(2, 60)
    }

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
        activeLive = false
        activeHeaders = emptyMap()
        audioEntries = emptyList()
        subtitleEntries = emptyList()
        decoder = null
        audioDecoder = null
        last = PlayerState()
        metrics = JsonObject(emptyMap())
    }

    private fun finish(reason: String, error: String? = null) {
        if (session == null) return
        close()
        listener?.onState(PlayerState(idle = true, buffering = false, reconnecting = false))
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
