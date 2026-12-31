package io.github.viren070.aiostreams.iptv

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.viren070.aiostreams.OndaProvider
import io.github.viren070.aiostreams.logs.AppLog
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

internal data class TileStatus(
    val engine: String,
    val buffering: Boolean,
    val reconnecting: Boolean,
    val reconnects: Int,
    val standbySwitches: Int,
    val failure: String?,
    val width: Int,
    val height: Int,
    val frameRate: Float,
)

internal interface MultiviewTileSession {
    val view: View
    fun play(url: String, headers: Map<String, String>)
    fun setAudible(audible: Boolean)
    fun status(): TileStatus
    fun backgrounded()
    fun resumed()
    fun release()
}

/** Fallback Media3 ExoPlayer tile used when built without Onda Engine. */
@OptIn(UnstableApi::class)
internal class ExoMultiviewTileSession(private val context: Context) : MultiviewTileSession {
    private val playerView = PlayerView(context).apply {
        useController = false
        isFocusable = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        setShutterBackgroundColor(Color.BLACK)
    }
    private var player: ExoPlayer? = null
    private var audible = false
    private var failure: String? = null

    override val view: View get() = playerView

    override fun play(url: String, headers: Map<String, String>) {
        releasePlayer()
        failure = null
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setDefaultRequestProperties(headers)
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, http)))
            .build()
        p.volume = if (audible) 1f else 0f
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                failure = error.errorCodeName
            }
        })
        p.setMediaItem(MediaItem.fromUri(url))
        p.playWhenReady = true
        p.prepare()
        playerView.player = p
        player = p
    }

    override fun setAudible(audible: Boolean) {
        this.audible = audible
        player?.volume = if (audible) 1f else 0f
    }

    override fun status(): TileStatus {
        val p = player
        val vf = p?.videoFormat
        return TileStatus(
            engine = "ExoPlayer",
            buffering = p?.playbackState == Player.STATE_BUFFERING,
            reconnecting = false,
            reconnects = 0,
            standbySwitches = 0,
            failure = failure,
            width = vf?.width?.coerceAtLeast(0) ?: 0,
            height = vf?.height?.coerceAtLeast(0) ?: 0,
            frameRate = vf?.frameRate?.takeIf { it > 0 } ?: 0f,
        )
    }

    override fun backgrounded() {
        player?.playWhenReady = false
    }

    override fun resumed() {
        player?.playWhenReady = true
    }

    private fun releasePlayer() {
        playerView.player = null
        player?.release()
        player = null
    }

    override fun release() = releasePlayer()
}

/**
 * Native multi-stream video stage rendered beneath AIOStreams' transparent web overlay.
 *
 * Supports `grid` (equal 2-up / 2x2) and `focus` (large primary stream + stacked side rail),
 * and reuses live tile sessions across layout switches, tile reordering (Make Main), additions,
 * and removals with zero stream rebuffering.
 */
internal class NativeMultiview(
    private val context: Context,
    private val resolveLocal: (itemId: String) -> IptvPlaybackTarget?,
    private val send: (JsonObject) -> Unit,
    private val onActiveChanged: (Boolean) -> Unit,
    private val tileFactory: (readAheadSeconds: Int, standbyReconnect: Boolean) -> MultiviewTileSession = { readAhead, standby ->
        OndaProvider.createMultiviewTile(context, readAhead, standby) ?: ExoMultiviewTileSession(context)
    },
) {
    private data class TileRect(val x: Float, val y: Float, val w: Float, val h: Float)

    private data class TileSpec(
        val id: String,
        val itemId: String?,
        val url: String?,
        val headers: Map<String, String>,
        var audible: Boolean,
        var rect: TileRect? = null,
    )

    private data class ActiveTile(
        var spec: TileSpec,
        val session: MultiviewTileSession,
        var resolvedUrl: String? = null,
        var resolvedHeaders: Map<String, String> = emptyMap(),
        var resolveError: String? = null,
    )

    /** Positions tile wrappers using exact normalized [0..1] rectangles sent over the seam. */
    private inner class NormalizedStageView(context: Context) : ViewGroup(context) {
        private var entries: List<Pair<View, TileRect>> = emptyList()

        init {
            setBackgroundColor(Color.BLACK)
        }

        fun setTiles(items: List<Pair<View, TileRect>>) {
            removeAllViews()
            entries = items
            for ((view, _) in items) addView(view)
            requestLayout()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            val h = MeasureSpec.getSize(heightMeasureSpec)
            setMeasuredDimension(w, h)
            for ((view, r) in entries) {
                val cw = (r.w * w).roundToInt().coerceAtLeast(0)
                val ch = (r.h * h).roundToInt().coerceAtLeast(0)
                view.measure(
                    MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY),
                )
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            for ((view, rect) in entries) {
                val left = (rect.x * w).roundToInt()
                val top = (rect.y * h).roundToInt()
                val right = ((rect.x + rect.w) * w).roundToInt()
                val bottom = ((rect.y + rect.h) * h).roundToInt()
                view.layout(left, top, right, bottom)
            }
        }
    }

    val stage: FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        visibility = View.GONE
    }

    private val main = Handler(Looper.getMainLooper())
    private val resolver = Executors.newFixedThreadPool(2) { Thread(it, "multiview-resolve") }
    private val tiles = mutableListOf<ActiveTile>()
    private var epoch = 0
    private var active = false
    private var layoutMode = LAYOUT_GRID
    private var readAheadSeconds = 6
    private var standbyReconnect = false

    val isActive: Boolean get() = active

    fun maxTiles(): Int {
        val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        return if (!Process.is64Bit() || lowRam) 2 else 4
    }

    fun handle(type: String, message: JsonObject): Boolean {
        if (!type.startsWith("multiview-")) return false
        when (type) {
            "multiview-open", "multiview-update" -> main.post { openOrUpdate(message) }
            "multiview-layout" -> main.post {
                val next = if (message.str("layout") == LAYOUT_FOCUS) LAYOUT_FOCUS else LAYOUT_GRID
                val rectsObj = message["rects"] as? JsonObject
                var rectsChanged = false
                if (rectsObj != null) {
                    for (tile in tiles) {
                        val parsed = (rectsObj[tile.spec.id] as? JsonObject)?.toTileRect()
                        if (parsed != null && parsed != tile.spec.rect) {
                            tile.spec.rect = parsed
                            rectsChanged = true
                        }
                    }
                }
                if (next != layoutMode || rectsChanged) {
                    layoutMode = next
                    if (active) rebuildLayout()
                }
                emitState()
            }
            "multiview-audio" -> main.post { setAudio(message.str("id")) }
            "multiview-retry" -> main.post { message.str("id")?.let(::retryTile) }
            "multiview-close" -> main.post { close() }
            "multiview-caps" -> main.post { emitState() }
            else -> return false
        }
        return true
    }

    private fun openOrUpdate(message: JsonObject) {
        val rawTiles = (message["tiles"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: return@mapNotNull null
            val headers = linkedMapOf<String, String>()
            (obj["headers"] as? JsonObject)?.forEach { (k, v) ->
                val text = (v as? JsonPrimitive)?.contentOrNull
                if (k.isNotBlank() && !text.isNullOrBlank()) headers[k] = text
            }
            TileSpec(
                id = id,
                itemId = obj.str("itemId"),
                url = obj.str("url"),
                headers = headers,
                audible = obj.bool("audible") == true,
                rect = (obj["rect"] as? JsonObject)?.toTileRect(),
            )
        }.take(maxTiles())

        if (rawTiles.isEmpty()) {
            close()
            return
        }

        message.str("layout")?.let {
            layoutMode = if (it == LAYOUT_FOCUS) LAYOUT_FOCUS else LAYOUT_GRID
        }
        readAheadSeconds = (message.int("readAheadSeconds") ?: if (rawTiles.size > 1) 6 else 10).coerceIn(2, 30)
        standbyReconnect = message.bool("standbyReconnect") == true

        val existingById = tiles.associateBy { it.spec.id }.toMutableMap()
        val nextTiles = mutableListOf<ActiveTile>()
        val toStart = mutableListOf<ActiveTile>()

        for (spec in rawTiles) {
            val reused = existingById.remove(spec.id)
            if (reused != null) {
                reused.spec = spec
                reused.session.setAudible(spec.audible)
                nextTiles.add(reused)
            } else {
                val session = createTileSession()
                session.setAudible(spec.audible)
                val fresh = ActiveTile(spec, session)
                nextTiles.add(fresh)
                toStart.add(fresh)
            }
        }

        // Release only tiles that were removed from the grid.
        for (removed in existingById.values) {
            runCatching { removed.session.release() }
        }

        val wasActive = active
        tiles.clear()
        tiles.addAll(nextTiles)
        val token = if (wasActive) epoch else ++epoch
        active = true
        stage.visibility = View.VISIBLE
        if (!wasActive) onActiveChanged(true)

        rebuildLayout()
        for (tile in toStart) startTile(tile, token)

        main.removeCallbacks(poll)
        main.post(poll)
    }

    private fun detach(view: View) {
        (view.parent as? ViewGroup)?.removeView(view)
    }

    /** Arranges live tile views using explicit normalized rects when provided, or fallback grid/focus. */
    private fun rebuildLayout() {
        tiles.forEach { detach(it.session.view) }
        stage.removeAllViews()
        if (tiles.isEmpty()) return

        if (tiles.all { it.spec.rect != null }) {
            val normalized = NormalizedStageView(context)
            normalized.setTiles(tiles.map { wrapTile(it.session.view) to it.spec.rect!! })
            stage.addView(normalized, MATCH_PARENT, MATCH_PARENT)
            return
        }

        val landscape = context.resources.configuration.screenWidthDp >= context.resources.configuration.screenHeightDp
        val useFocus = layoutMode == LAYOUT_FOCUS && tiles.size >= 2

        if (useFocus) {
            val root = LinearLayout(context).apply {
                orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                setBackgroundColor(Color.BLACK)
            }
            stage.addView(root, MATCH_PARENT, MATCH_PARENT)

            val primary = wrapTile(tiles[0].session.view)
            val secondaryContainer = LinearLayout(context).apply {
                orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                setBackgroundColor(Color.BLACK)
            }

            if (landscape) {
                root.addView(primary, LinearLayout.LayoutParams(0, MATCH_PARENT, 2.4f))
                root.addView(secondaryContainer, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
                for (i in 1 until tiles.size) {
                    secondaryContainer.addView(wrapTile(tiles[i].session.view), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                }
            } else {
                root.addView(primary, LinearLayout.LayoutParams(MATCH_PARENT, 0, 2.2f))
                root.addView(secondaryContainer, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
                for (i in 1 until tiles.size) {
                    secondaryContainer.addView(wrapTile(tiles[i].session.view), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
                }
            }
            return
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        stage.addView(container, MATCH_PARENT, MATCH_PARENT)

        val rows = when {
            tiles.size <= 1 -> listOf(tiles.toList())
            tiles.size == 2 && landscape -> listOf(tiles.toList())
            tiles.size == 2 -> listOf(listOf(tiles[0]), listOf(tiles[1]))
            else -> tiles.chunked(2)
        }

        for (rowTiles in rows) {
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            container.addView(strip, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            for (tile in rowTiles) {
                strip.addView(wrapTile(tile.session.view), LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            }
            if (tiles.size > 2 && rowTiles.size == 1) {
                strip.addView(View(context).apply { setBackgroundColor(Color.BLACK) }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
            }
        }
    }

    private fun wrapTile(video: View): FrameLayout = FrameLayout(context).apply {
        setBackgroundColor(Color.BLACK)
        addView(video, MATCH_PARENT, MATCH_PARENT)
    }

    private fun createTileSession(): MultiviewTileSession =
        tileFactory(readAheadSeconds, standbyReconnect)

    private fun startTile(tile: ActiveTile, token: Int) {
        tile.resolveError = null
        val directUrl = tile.spec.url?.takeIf(::isAllowedStreamUrl)
        if (directUrl != null) {
            tile.resolvedUrl = directUrl
            tile.resolvedHeaders = tile.spec.headers
            runCatching { tile.session.play(directUrl, tile.spec.headers) }
                .onFailure { tile.resolveError = it.message ?: "Playback failed" }
            return
        }
        val localId = tile.spec.itemId
        if (localId == null) {
            tile.resolveError = "Missing stream URL"
            return
        }
        resolver.execute {
            val resolved = runCatching { resolveLocal(localId) }
            main.post {
                if (token != epoch || !active || tiles.none { it === tile }) return@post
                resolved.fold(
                    onSuccess = { target ->
                        if (target == null) {
                            tile.resolveError = "Channel unavailable"
                        } else {
                            val mergedHeaders = target.headers + tile.spec.headers
                            tile.resolvedUrl = target.url
                            tile.resolvedHeaders = mergedHeaders
                            runCatching { tile.session.play(target.url, mergedHeaders) }
                                .onFailure { tile.resolveError = it.message ?: "Playback failed" }
                        }
                    },
                    onFailure = { err ->
                        AppLog.w(TAG, "multiview resolve failed for ${tile.spec.id}: ${err.message}")
                        tile.resolveError = err.message ?: "Channel unavailable"
                    },
                )
            }
        }
    }

    private fun setAudio(audibleId: String?) {
        for (tile in tiles) {
            val audible = audibleId != null && tile.spec.id == audibleId
            tile.spec.audible = audible
            tile.session.setAudible(audible)
        }
        emitState()
    }

    private fun retryTile(id: String) {
        val tile = tiles.find { it.spec.id == id } ?: return
        val token = epoch
        startTile(tile, token)
        emitState()
    }

    fun backgrounded() {
        if (!active) return
        tiles.forEach { it.session.backgrounded() }
    }

    fun resumed() {
        if (!active) return
        tiles.forEach { it.session.resumed() }
    }

    fun close() {
        val wasActive = active
        releaseSessions()
        stage.visibility = View.GONE
        active = false
        if (wasActive) {
            onActiveChanged(false)
            emitState()
        }
    }

    private fun releaseSessions() {
        epoch++
        main.removeCallbacks(poll)
        tiles.forEach { runCatching { it.session.release() } }
        tiles.clear()
        stage.removeAllViews()
    }

    fun release() {
        releaseSessions()
        resolver.shutdown()
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!active) return
            emitState()
            main.postDelayed(this, 500L)
        }
    }

    private fun emitState() {
        send(buildJsonObject {
            put("type", "multiview-state")
            put("active", active)
            put("layout", layoutMode)
            put("maxTiles", maxTiles())
            put("onda", OndaProvider.factory != null)
            put("tiles", buildJsonArray {
                for (tile in tiles) {
                    val s = tile.session.status()
                    add(buildJsonObject {
                        put("id", tile.spec.id)
                        put("audible", tile.spec.audible)
                        put("engine", s.engine)
                        put("buffering", s.buffering)
                        put("reconnecting", s.reconnecting)
                        put("reconnects", s.reconnects)
                        put("standbySwitches", s.standbySwitches)
                        (tile.resolveError ?: s.failure)?.let { put("failure", it) }
                        if (s.width > 0 && s.height > 0) {
                            put("width", s.width)
                            put("height", s.height)
                        }
                        if (s.frameRate > 0f) put("frameRate", s.frameRate)
                    })
                }
            })
        })
    }

    private fun JsonObject.str(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(name: String) = (this[name] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(name: String) = (this[name] as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.num(name: String) = (this[name] as? JsonPrimitive)?.doubleOrNull?.toFloat()
    private fun JsonObject.toTileRect(): TileRect? {
        val x = num("x") ?: return null
        val y = num("y") ?: return null
        val w = num("w") ?: return null
        val h = num("h") ?: return null
        if (w <= 0f || h <= 0f) return null
        return TileRect(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f), w.coerceIn(0f, 1f), h.coerceIn(0f, 1f))
    }

    companion object {
        private const val TAG = "multiview"
        const val LAYOUT_GRID = "grid"
        const val LAYOUT_FOCUS = "focus"
    }
}
