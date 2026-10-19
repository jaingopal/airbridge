package com.jaingopal.airbridge

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * The foreground service. While it runs, AirBridge is ON: it advertises (until a Mac connects) and
 * can receive offers, even when the app screen is closed. Android requires the persistent
 * notification for this; it also has a "Turn off" button.
 *
 * Start it with [start], stop it with [stop]. Both can be called from the app, the Quick Settings tile
 * or the notification.
 */
class AirBridgeService : Service() {

    companion object {
        const val ACTION_START = "com.jaingopal.airbridge.action.START"
        const val ACTION_STOP = "com.jaingopal.airbridge.action.STOP"
        const val ACTION_CANCEL_TRANSFER = "com.jaingopal.airbridge.action.CANCEL_TRANSFER"

        @Volatile private var instance: AirBridgeService? = null

        /** Starts AirBridge. Call it from a visible screen or from a tile click. */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, AirBridgeService::class.java).setAction(ACTION_START)
            )
        }

        /** Stops AirBridge. Works through the running instance, so it also works from the background. */
        fun stop(context: Context) {
            val running = instance
            if (running != null) {
                running.shutdown()
            } else {
                Prefs.setEnabled(context, false)
                AirBridgeTileService.refresh()
            }
        }
    }

    private var engine: AirBridgeEngine? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL_TRANSFER) {
            engine?.cancelTransfer()
            return START_STICKY
        }

        // A null intent means the system restarted us after killing the process.
        if (intent == null && !Prefs.enabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        instance = this
        Notifications.createChannels(this)

        // Within 5 seconds of startForegroundService() this MUST be called.
        try {
            startForeground(
                Notifications.ID_FOREGROUND,
                Notifications.foreground(this, ""),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            AirBridgeLog.add("Could not start the background service: ${e.message}")
            shutdown()
            return START_NOT_STICKY
        }

        if (!Permissions.allGranted(this)) {
            AirBridgeLog.add("AirBridge needs permissions. Open the app and turn it on there.")
            Notifications.showResult(this, "AirBridge needs permission", "Open AirBridge and allow the permissions it asks for.")
            shutdown()
            return START_NOT_STICKY
        }

        if (!Permissions.bluetoothEnabled(this)) {
            AirBridgeLog.add("Bluetooth is off. Turn it on first.")
            Notifications.showResult(this, "Turn on Bluetooth", "AirBridge needs Bluetooth to be on.")
            shutdown()
            return START_NOT_STICKY
        }

        Prefs.setEnabled(this, true)
        if (engine == null) {
            engine = AirBridgeEngine.create(applicationContext).also { it.start() }
        }
        return START_STICKY
    }

    /** Turns AirBridge off completely and removes the notification. */
    fun shutdown() {
        Prefs.setEnabled(this, false)
        engine?.stop()
        engine = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (instance === this) instance = null
        AirBridgeTileService.refresh()
    }

    override fun onDestroy() {
        engine?.stop()
        engine = null
        if (instance === this) instance = null
        AirBridgeTileService.refresh()
        super.onDestroy()
    }
}