package com.jaingopal.airbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.core.app.NotificationCompat

/** All notifications AirBridge shows. */
object Notifications {

    private const val CH_STATUS = "airbridge_status"      // the always-on notification: quiet
    private const val CH_OFFER = "airbridge_offer"        // incoming files: pops up on screen
    private const val CH_RESULT = "airbridge_result"      // "file received", "transfer failed"

    const val ID_FOREGROUND = 1001
    private const val ID_OFFER = 1002
    private const val ID_RESULT = 1003

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)

        manager.createNotificationChannel(
            NotificationChannel(CH_STATUS, "AirBridge status", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while AirBridge is on"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CH_OFFER, "Incoming files", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks you before a file is received"
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CH_RESULT, "Transfer results", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Tells you when a transfer is finished or failed"
            }
        )
    }

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    // ------------------------------------------------------------------ the always-on notification

    /** @param progress 0..100 while a transfer is running, otherwise -1. */
    fun foreground(context: Context, text: String, progress: Int = -1): Notification {
        val turnOff = PendingIntent.getService(
            context, 1,
            Intent(context, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CH_STATUS)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle("AirBridge is on")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Turn off", turnOff)
        if (progress in 0..100) builder.setProgress(100, progress, false)
        return builder.build()
    }

    // ------------------------------------------------------------------ incoming file

    /**
     * Pops up "<Mac> wants to send <file>" with Accept and Decline.
     *  - Accept opens the SECURITY CODE screen. The file is only accepted there, after the user
     *    has compared the code with the other device.
     *  - Decline answers right away.
     */
    fun showIncomingOffer(context: Context, offer: AirBridgeEngine.PendingOffer) {
        val codeScreen = PendingIntent.getActivity(
            context, 10, CodeActivity.receiveIntent(context, offer),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val decline = PendingIntent.getBroadcast(
            context, 11,
            Intent(context, OfferActionReceiver::class.java)
                .setAction(OfferActionReceiver.ACTION_DECLINE)
                .putExtra(OfferActionReceiver.EXTRA_SESSION, offer.sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val size = Formatter.formatFileSize(context, offer.fileSize)

        val notification = NotificationCompat.Builder(context, CH_OFFER)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle("${offer.peerName} wants to send a file")
            .setContentText("${offer.fileName} ($size)")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${offer.fileName} ($size)\nTap Accept to see the security code."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOngoing(true)                       // can't be swiped away by accident
            .setTimeoutAfter(45_000)                // the receiver's prompt also expires after 45 s
            .setContentIntent(codeScreen)
            .addAction(0, "Accept", codeScreen)
            .addAction(0, "Decline", decline)
            .build()

        context.getSystemService(NotificationManager::class.java).notify(ID_OFFER, notification)
    }

    fun cancelOffer(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID_OFFER)
    }

    // ------------------------------------------------------------------ results

    /** @param tapIntent what to open when the notification is tapped (default: the app). */
    fun showResult(context: Context, title: String, text: String, tapIntent: Intent? = null) {
        val pending = if (tapIntent != null) {
            PendingIntent.getActivity(
                context, 20, tapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        } else {
            openApp(context)
        }
        val notification = NotificationCompat.Builder(context, CH_RESULT)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ID_RESULT, notification)
    }
}

/** Handles the "Decline" button of the incoming-file notification. */
class OfferActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_DECLINE = "com.jaingopal.airbridge.action.DECLINE"
        const val EXTRA_SESSION = "session"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DECLINE) return
        val sessionId = intent.getStringExtra(EXTRA_SESSION) ?: return
        AirBridgeEngine.current?.respond(sessionId, false)
    }
}