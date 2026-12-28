package io.github.viren070.aiostreams

import android.content.Context
import io.github.viren070.aiostreams.playback.Engine

internal object OndaProvider {
    val factory: ((Context) -> Engine)? = null
}
