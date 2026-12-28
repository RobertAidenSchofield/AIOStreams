package io.github.viren070.aiostreams

import android.content.Context
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.core.view.children
import io.github.viren070.aiostreams.exoplayer.ExoEngine
import io.github.viren070.aiostreams.mpv.MpvEngine
import io.github.viren070.aiostreams.playback.Engine
import io.github.viren070.aiostreams.playback.PlayerChannel
import io.github.viren070.aiostreams.playback.Sound

/**
 * The engine drawing beneath the page: the one the page picked, or with
 * `auto`, the available engines in priority order for each file.
 */
class Playback(private val context: Context, private val announce: (engine: String) -> Unit) {
    private val saved = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private var choice = saved.getString("engine", null)?.takeIf { it in CHOICES } ?: AUTO
    private var name = engineFor(choice)

    /** Where the engine's view goes. */
    val stage = FrameLayout(context)

    var tunneling = false
        set(value) {
            field = value
            (engine as? ExoEngine)?.setTunneling(value)
        }

    var dolbyVision = true
        set(value) {
            field = value
            engine.setDolbyVision(value)
        }

    var sound = Sound()
        set(value) {
            field = value
            engine.setSound(value)
        }

    var upscaling = false
        set(value) {
            field = value
            engine.setUpscaling(value)
        }

    var subtitlesShown = true
        set(value) {
            field = value
            engine.setSubtitlesShown(value)
        }

    var engine: Engine = create(name)
        private set

    init {
        stage.addView(engine.createView(context), MATCH_PARENT, MATCH_PARENT)
    }

    /** Hidden while nothing plays: a surface keeps showing its last frame, and an HDR one keeps the display in HDR. */
    fun showVideo(shown: Boolean) {
        val visibility = if (shown) View.VISIBLE else View.INVISIBLE
        stage.visibility = visibility
        // A SurfaceView keeps its surface while only a parent hides.
        surfaces(stage).forEach { it.visibility = visibility }
    }

    private fun surfaces(view: View): Sequence<SurfaceView> = when (view) {
        is SurfaceView -> sequenceOf(view)
        is ViewGroup -> view.children.flatMap(::surfaces)
        else -> emptySequence()
    }

    /** The page's pick, which the next start keeps too. */
    fun choose(choice: String, player: PlayerChannel) {
        if (choice !in CHOICES) return
        this.choice = choice
        saved.edit().putString("engine", choice).apply()
        // Settings open while the mini player plays; the next file starts on the pick.
        if (!player.hasFile) use(engineFor(choice), player, reload = false)
        announce(name)
    }

    /** Each file starts on the picked engine again, whatever the last one needed. */
    fun beforeLoad(player: PlayerChannel) = use(engineFor(choice), player, reload = false)

    /** Sidecar subtitles need the host's subtitle renderer. Keep the engine preference for the next file. */
    fun beforeSidecar(player: PlayerChannel) {
        if (name == ONDA && player.hasFile) use(EXOPLAYER, player, reload = true)
    }

    /** Only automatic mode advances on unsupported media. */
    fun fallBack(player: PlayerChannel): Boolean {
        val next = order.next(choice, name) ?: return false
        use(next, player, reload = true)
        return true
    }

    /** The page's retry of a file that failed, on the other engine; the next file starts on the pick again. */
    fun retry(next: String, player: PlayerChannel) {
        if (next in order.engines) use(next, player, reload = true)
    }

    private fun use(next: String, player: PlayerChannel, reload: Boolean) {
        if (next == name) return
        name = next
        // The old engine lets go of its surface while it still runs.
        stage.removeAllViews()
        val engine = create(next)
        stage.addView(engine.createView(context), MATCH_PARENT, MATCH_PARENT)
        player.replace(engine, reload)
        this.engine = engine
        announce(next)
    }

    private fun create(name: String): Engine = when (name) {
        EXOPLAYER -> ExoEngine(context).also { it.setTunneling(tunneling) }
        ONDA -> checkNotNull(OndaProvider.factory)(context)
        MPV -> MpvEngine(context)
        else -> error("Unknown engine $name")
    }.also {
        it.setDolbyVision(dolbyVision)
        it.setSound(sound)
        it.setUpscaling(upscaling)
        it.setSubtitlesShown(subtitlesShown)
    }

    private companion object {
        const val AUTO = "auto"
        const val MPV = "mpv"
        const val EXOPLAYER = "exoplayer"
        const val ONDA = "onda"
        val order = EngineOrder(OndaProvider.factory != null)
        val CHOICES = order.engines + AUTO

        fun engineFor(choice: String) = order.first(choice)
    }
}
