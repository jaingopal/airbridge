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
import android.widget.RemoteViews

/** All notifications AirBridge shows. */
object Notifications {

    private const val CH_STATUS = "airbridge_status"      // the always-on notification: quiet
    private const val CH_OFFER = "airbridge_offer"        // incoming files: pops up on screen
    private const val CH_RESULT = "airbridge_result"      // "file received", "transfer failed"
    const val CH_IDLE = "airbridge_idle"


    const val ID_FOREGROUND = 1001
    private const val ID_OFFER = 1002
    private const val ID_RESULT = 1003
    const val ID_TRANSFER = 1004
    private const val ID_PAIR = 1005
    private const val CH_CLIP = "airbridge_clip"
    private const val ID_CLIP = 1006


    fun showPairRequest(context: Context, address: String, name: String) {
        fun broadcast(code: Int, action: String) = PendingIntent.getBroadcast(
            context, code,
            Intent(context, OfferActionReceiver::class.java).setAction(action)
                .putExtra(OfferActionReceiver.EXTRA_ADDRESS, address),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val accept = broadcast(30, OfferActionReceiver.ACTION_PAIR_ACCEPT)
        val decline = broadcast(31, OfferActionReceiver.ACTION_PAIR_DECLINE)
        val dismissed = broadcast(32, OfferActionReceiver.ACTION_PAIR_DISMISSED)

        val title = "$name wants to connect"
        val detail = "Allow this Mac to connect to your phone?"
        val view = RemoteViews(context.packageName, R.layout.notification_offer).apply {
            setTextViewText(R.id.offerTitle, title)
            setTextViewText(R.id.offerText, detail)
            setOnClickPendingIntent(R.id.offerAccept, accept)
            setOnClickPendingIntent(R.id.offerDecline, decline)
        }
        val n = NotificationCompat.Builder(context, CH_OFFER)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(view)
            .setCustomBigContentView(view)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setDeleteIntent(dismissed)          // swiped away: bring it back
            .setTimeoutAfter(15_000)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ID_PAIR, n)
    }

    fun cancelPair(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID_PAIR)
    }

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)

        manager.createNotificationChannel(
            NotificationChannel(CH_IDLE, "AirBridge idle", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown quietly while AirBridge is on and waiting"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(CH_STATUS, "File transfer", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of a running transfer"
                setShowBadge(false)
            }
        )

        manager.createNotificationChannel(
            NotificationChannel(CH_OFFER, "Incoming files", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Asks you before a file is received"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                enableVibration(true)
            }
        )

        manager.createNotificationChannel(
            NotificationChannel(CH_RESULT, "Transfer results", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Tells you when a transfer is finished or failed"
            }
        )

        manager.createNotificationChannel(
            NotificationChannel(CH_CLIP, "Clipboard", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Quietly shows that text was copied from your Mac"
                setShowBadge(false)
            }
        )
    }

    /** Quiet "text copied" note: no sound, no pop-up, removes itself after 5 seconds. */
    fun showClipboardReceived(context: Context, name: String) {
        val notification = NotificationCompat.Builder(context, CH_CLIP)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle("Copied from $name")
            .setContentText("The text is on your clipboard")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setAutoCancel(true)
            .setTimeoutAfter(5_000)
            .setContentIntent(openApp(context))
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ID_CLIP, notification)
    }

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    // ------------------------------------------------------------------ the always-on notification

    /** The quiet notification Android requires while the service runs. */
    fun foreground(context: Context, text: String = ""): Notification =
        NotificationCompat.Builder(context, CH_IDLE)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle("AirBridge is on")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()


    /** Progress notification. It exists only while a transfer is running. */
    fun transfer(context: Context, title: String, text: String, progress: Int): Notification {
        val cancel = PendingIntent.getService(
            context, 1,
            Intent(context, AirBridgeService::class.java).setAction(AirBridgeService.ACTION_CANCEL_TRANSFER),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, CH_STATUS)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(context))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Cancel transfer", cancel)
        if (progress in 0..100) builder.setProgress(100, progress, false)
        else builder.setProgress(0, 0, true)
        return builder.build()
    }

    /** Removes the progress notification. */
    fun cancelTransfer(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ID_TRANSFER)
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

        val dismissed = PendingIntent.getBroadcast(
            context, 12,
            Intent(context, OfferActionReceiver::class.java)
                .setAction(OfferActionReceiver.ACTION_DISMISSED)
                .putExtra(OfferActionReceiver.EXTRA_SESSION, offer.sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val size = Formatter.formatFileSize(context, offer.totalSize)
        val title = if (offer.files.size > 1) "${offer.peerName} wants to send ${offer.files.size} files"
                    else "${offer.peerName} wants to send a file"
        val detail = "${offer.title} ($size)"

        // Buttons live inside the notification itself, so they show even when it is collapsed.
        val view = RemoteViews(context.packageName, R.layout.notification_offer).apply {
            setTextViewText(R.id.offerTitle, title)
            setTextViewText(R.id.offerText, detail)
            setOnClickPendingIntent(R.id.offerAccept, codeScreen)   // opens the security-code screen
            setOnClickPendingIntent(R.id.offerDecline, decline)
        }

        val notification = NotificationCompat.Builder(context, CH_OFFER)
            .setSmallIcon(R.drawable.ic_airbridge)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(view)
            .setCustomBigContentView(view)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setDeleteIntent(dismissed)          // fires only when the USER swipes it away
            .setTimeoutAfter(45_000)
            .setContentIntent(codeScreen)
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
        const val ACTION_DISMISSED = "com.jaingopal.airbridge.action.OFFER_DISMISSED"
        const val ACTION_PAIR_ACCEPT = "com.jaingopal.airbridge.action.PAIR_ACCEPT"
        const val ACTION_PAIR_DECLINE = "com.jaingopal.airbridge.action.PAIR_DECLINE"
        const val ACTION_PAIR_DISMISSED = "com.jaingopal.airbridge.action.PAIR_DISMISSED"
        const val EXTRA_SESSION = "session"
        const val EXTRA_ADDRESS = "address"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val engine = AirBridgeEngine.current ?: return
        when (intent.action) {
            ACTION_PAIR_ACCEPT -> intent.getStringExtra(EXTRA_ADDRESS)?.let { engine.respondPair(it, true) }
            ACTION_PAIR_DECLINE -> intent.getStringExtra(EXTRA_ADDRESS)?.let { engine.respondPair(it, false) }
            ACTION_DECLINE -> intent.getStringExtra(EXTRA_SESSION)?.let { engine.respond(it, false) }
            ACTION_DISMISSED -> intent.getStringExtra(EXTRA_SESSION)?.let { engine.restoreOfferNotification(it) }
            ACTION_PAIR_DISMISSED -> intent.getStringExtra(EXTRA_ADDRESS)?.let { engine.restorePair(it) }
        }
    }
}