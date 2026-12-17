package app.hermes.hands

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Quick Settings tile to inspect Hands state and toggle service / emergency disarm in one tap.
 */
class HandsTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? HandsApplication ?: return
        val st = app.runtime.state.value
        if (st.armed) {
            app.runtime.disarm()
            syncTile()
            return
        }
        if (st.serving) {
            startService(Intent(this, HandsHostService::class.java).setAction(HandsHostService.STOP))
        } else {
            HandsAlwaysOn.setManuallyStopped(this, false)
            ContextCompat.startForegroundService(this, Intent(this, HandsHostService::class.java))
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val app = applicationContext as? HandsApplication ?: return
        val st = app.runtime.state.value
        tile.label = "Hands"
        tile.subtitle = when {
            st.armed -> "Armed (${st.client})"
            st.serving -> "Ready"
            else -> "Off"
        }
        tile.state = when {
            st.armed || st.serving -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.updateTile()
    }
}
