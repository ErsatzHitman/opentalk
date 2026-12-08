package com.opentalk.android.spike

import android.content.Intent
import android.service.quicksettings.TileService

/** S1b: promotion from a Quick Settings tile click. */
class SpikeTileService : TileService() {
    override fun onClick() {
        super.onClick()
        SpikeLog.log("tile click")
        startForegroundService(Intent(this, SpikeService::class.java).setAction(SpikeService.ACTION_PROMOTE_FROM_TILE))
    }
}
