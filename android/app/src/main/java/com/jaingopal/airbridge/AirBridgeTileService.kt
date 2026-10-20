package com.jaingopal.airbridge

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.widget.Toast
import android.service.quicksettings.TileService

/**
 * The AirBridge tile in the Quick Settings panel (the drop-down where Bluetooth and Wi-Fi are).
 *
 *   OFF                 grey ("inactive"),  small text: "Off"
 *   ON, advertising     blue ("active"),    small text: "Waiting for a Mac"
 *   ON, connected       blue ("active"),    small text: the name of the connected Mac
 *
 * Tapping it turns AirBridge on or off. The tile is refreshed by the engine through [refresh].
 */
class AirBridgeTileService : TileService() {

    companion object {
        @Volatile private var instance: AirBridgeTileService? = null
        private val main = Handler(Looper.getMainLooper())

        /** Call from anywhere. Does nothing when the tile is not on screen (it is redrawn when it is). */
        fun refresh() {
            main.post { instance?.render() }
            ClipboardTileService.refresh()
        }
    }

    // The tile is "listening" while the panel is open.
    override fun onStartListening() {
        instance = this
        render()
    }

    override fun onStopListening() {
        if (instance === this) instance = null
    }

    override fun onClick() {
        val isOn = AirBridgeEngine.status.state != AirBridgeEngine.State.OFF
        if (isOn) {
            AirBridgeService.stop(applicationContext)
            return
        }

        // A tile cannot ask for permissions, so send the user to the app if any are missing.
        if (!Permissions.allGranted(this)) {
            openApp()
            return
        }

        // Bluetooth must be on before AirBridge can start.
        if (!Permissions.bluetoothEnabled(this)) {
            Toast.makeText(applicationContext, "Turn on Bluetooth first", Toast.LENGTH_SHORT).show()
            render()
            return
        }

        try {
            AirBridgeService.start(applicationContext)
            show(Tile.STATE_ACTIVE, "AirBridge", "Starting...")
        } catch (e: Exception) {
            AirBridgeLog.add("The tile could not start AirBridge: ${e.message}")
            openApp()
        }
    }

    private fun render() {
        val status = AirBridgeEngine.status
        when (status.state) {
            AirBridgeEngine.State.OFF -> show(
                Tile.STATE_INACTIVE, "AirBridge",
                if (!Permissions.bluetoothEnabled(this)) "Bluetooth is off" else "Off"
            )
            AirBridgeEngine.State.STARTING -> show(Tile.STATE_ACTIVE, "AirBridge", "Starting...")
            AirBridgeEngine.State.ADVERTISING -> show(Tile.STATE_ACTIVE, "AirBridge", "Waiting for a Mac")
            AirBridgeEngine.State.CONNECTED -> show(
                Tile.STATE_ACTIVE,
                status.peerName ?: "AirBridge",
                if (status.peerName != null) "Connected" else "Connecting..."
            )
            AirBridgeEngine.State.BLUETOOTH_OFF -> show(Tile.STATE_INACTIVE, "AirBridge", "Bluetooth is off")
        }
    }

    private fun show(state: Int, label: String, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = state
        tile.label = label
        tile.subtitle = subtitle
        tile.updateTile()
    }

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_AUTO_START, true)      // <-- tells the app to run "Turn on"
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}