package io.github.viren070.aiostreams

import android.content.Context
import io.github.viren070.aiostreams.playback.Engine

internal object OndaProvider {
    val factory: ((Context) -> Engine)? = try {
        if (com.robertschofield.onda.engine.OndaEngineNative.available) {
            { context -> io.github.viren070.aiostreams.onda.OndaEngineAdapter(context) }
        } else null
    } catch (_: LinkageError) {
        null
    }
}
