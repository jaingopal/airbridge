package com.jaingopal.airbridge

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * Second Quick Settings tile: sends the phone's latest clipboard text to the Mac.
 *   Not connected: grey, "Not connected"
 *   Connected:     blue, "Send to <Mac name>"
 * Android blocks background apps from reading the clipboard, so a tap opens
 * [SendClipboardActivity] (invisible), which reads it and closes.
 */
class ClipboardTileService : TileService() {

    companion object {
        @Volatile private var instance: ClipboardTileService? = null
        private val main = Handler(Looper.getMainLooper())

        fun refresh() { main.post { instance?.render() } }
    }

    override fun onStartListening() {
        instance = this
        render()
    }

    override fun onStopListening() {
        if (instance === this) instance = null
    }

    override fun onClick() {
        if (AirBridgeEngine.status.state != AirBridgeEngine.State.CONNECTED) {
            Toast.makeText(applicationContext, "Connect to a Mac first", Toast.LENGTH_SHORT).show()
            render()
            return
        }
        val intent = Intent(this, SendClipboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun render() {
        val tile = qsTile ?: return
        val status = AirBridgeEngine.status
        val connected = status.state == AirBridgeEngine.State.CONNECTED
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Send clipboard"
        tile.subtitle = if (connected) "To ${status.peerName ?: "Mac"}" else "Not connected"
        tile.updateTile()
    }
}