package io.github.viren070.aiostreams

import android.content.Context
import io.github.viren070.aiostreams.iptv.MultiviewTileSession
import io.github.viren070.aiostreams.playback.Engine

internal object OndaProvider {
    val factory: ((Context) -> Engine)? = null

    fun createMultiviewTile(
        context: Context,
        readAheadSeconds: Int,
        standbyReconnect: Boolean,
    ): MultiviewTileSession? = null
}
