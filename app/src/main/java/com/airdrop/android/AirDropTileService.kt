package com.airdrop.android

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.airdrop.android.daemon.Hub
import com.airdrop.android.daemon.ReceiveMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class AirDropTileService : TileService() {
    private var listening: Job? = null

    override fun onStartListening() {
        Hub.init(applicationContext)
        listening?.cancel()
        listening = CoroutineScope(Dispatchers.Main.immediate).launch {
            combine(Hub.airdrop, Hub.status, Hub.connected, Hub.receiveMode) { on, st, up, mode -> Quad(on, st, up, mode) }.collect { (on, st, up, mode) ->
                val t = qsTile ?: return@collect
                t.icon = Icon.createWithResource(this@AirDropTileService, R.drawable.ic_airdrop)
                t.label = getString(R.string.tile_label)
                val receiving = Hub.receivingNow()
                t.state = if (receiving) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    t.subtitle = getString(
                        when {
                            !receiving -> R.string.tile_off
                            on && st.failed -> R.string.tile_error
                            !(on && up && st.on) -> R.string.tile_starting
                            mode == ReceiveMode.Everyone -> R.string.mode_everyone
                            else -> R.string.mode_contacts
                        },
                    )
                }
                t.updateTile()
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
    }

    override fun onDestroy() {
        listening?.cancel()
        super.onDestroy()
    }

    /** Off -> Everyone for 10 minutes -> off, like the iPhone's control-centre shortcut. */
    override fun onClick() {
        Hub.init(applicationContext)
        val next = if (Hub.receivingNow()) ReceiveMode.Off else ReceiveMode.Everyone
        if (next != ReceiveMode.Off && isLocked) unlockAndRun { Hub.setReceiveMode(next) }
        else Hub.setReceiveMode(next)
    }

    private data class Quad(val on: Boolean, val st: com.airdrop.android.daemon.Event.Status, val up: Boolean, val mode: ReceiveMode)
}
