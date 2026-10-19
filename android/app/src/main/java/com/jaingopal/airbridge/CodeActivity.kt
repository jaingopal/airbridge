package com.jaingopal.airbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.format.Formatter
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * The pop-up that shows the SECURITY CODE. It is a small window on its own, not part of the app screen,
 * and it can show over the lock screen.
 *
 *  - RECEIVE mode: shows the code and two buttons. "Accept" is the real acceptance, so the user must
 *    have compared the code with the other device first.
 *  - SEND mode: shows the code the other device must also show, and a Cancel button, while the phone
 *    waits for the Mac to answer.
 *
 * It closes by itself when the offer ends (see Listener.onOfferEnded).
 */
class CodeActivity : Activity(), AirBridgeEngine.Listener {

    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_SESSION = "session"
        private const val EXTRA_PEER = "peer"
        private const val EXTRA_FILE = "file"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_CODE = "code"
        private const val MODE_RECEIVE = "receive"
        private const val MODE_SEND = "send"

        /** Opened from the notification when the user taps Accept (or the notification itself). */
        fun receiveIntent(context: Context, offer: AirBridgeEngine.PendingOffer): Intent =
            base(context, MODE_RECEIVE, offer.sessionId, offer.peerName, offer.fileName, offer.fileSize, offer.code)

        /** Opened right after the phone made an offer. */
        fun sendIntent(
            context: Context, sessionId: String, code: String, peerName: String, fileName: String, size: Long
        ): Intent = base(context, MODE_SEND, sessionId, peerName, fileName, size, code)

        private fun base(
            context: Context, mode: String, sessionId: String, peer: String, file: String, size: Long, code: String
        ): Intent = Intent(context, CodeActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_MODE, mode)
            .putExtra(EXTRA_SESSION, sessionId)
            .putExtra(EXTRA_PEER, peer)
            .putExtra(EXTRA_FILE, file)
            .putExtra(EXTRA_SIZE, size)
            .putExtra(EXTRA_CODE, code)
    }

    private var sessionId = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)                 // visible on the lock screen
        setFinishOnTouchOutside(false)          // a stray tap must not dismiss it
        AirBridgeEngine.addListener(this)
        render(intent)
    }

    // The activity is reused (singleTask), so a new offer arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render(intent)
    }

    override fun onOfferEnded(sessionId: String) {
        if (sessionId == this.sessionId) runOnUiThread { finish() }
    }

    override fun onDestroy() {
        AirBridgeEngine.removeListener(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ the window

    private fun render(i: Intent) {
        val engine = AirBridgeEngine.current
        sessionId = i.getStringExtra(EXTRA_SESSION) ?: ""
        val mode = i.getStringExtra(EXTRA_MODE) ?: MODE_RECEIVE
        val peer = i.getStringExtra(EXTRA_PEER) ?: "the other device"
        val file = i.getStringExtra(EXTRA_FILE) ?: "file"
        val size = i.getLongExtra(EXTRA_SIZE, 0)
        val code = i.getStringExtra(EXTRA_CODE) ?: "------"

        // Nothing to show if AirBridge was turned off, or the offer has already ended.
        if (engine == null || (mode == MODE_RECEIVE && !engine.hasPendingOffer(sessionId))) {
            Toast.makeText(this, "That request is no longer active", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(16))
        }

        root.addView(text("SECURITY CODE", 14f, bold = true, gravity = Gravity.CENTER))
        root.addView(
            text(code, 48f, bold = true, gravity = Gravity.CENTER, mono = true).apply {
                setPadding(0, dp(8), 0, dp(8))
                setTextIsSelectable(false)
            }
        )

        val fileLine = "$file (${Formatter.formatFileSize(this, size)})"
        if (mode == MODE_RECEIVE) {
            root.addView(text(fileLine, 15f, gravity = Gravity.CENTER))
            root.addView(
                text("Accept only if $peer shows exactly the same code.", 15f, gravity = Gravity.CENTER)
                    .apply { setPadding(0, dp(12), 0, dp(16)) }
            )
            root.addView(button("Accept - the codes match") {
                engine.respond(sessionId, true)
                finish()
            })
            root.addView(button("Decline - the codes differ") {
                engine.respond(sessionId, false)
                finish()
            })
        } else {
            root.addView(text(fileLine, 15f, gravity = Gravity.CENTER))
            root.addView(
                text("$peer must show the same code.\nWaiting for it to accept...", 15f, gravity = Gravity.CENTER)
                    .apply { setPadding(0, dp(12), 0, dp(16)) }
            )
            root.addView(button("Cancel") {
                engine.cancelOutgoing(sessionId)
                finish()
            })
        }
        setContentView(root)
    }

    private fun text(
        value: String, sp: Float, bold: Boolean = false, gravity: Int = Gravity.START, mono: Boolean = false
    ) = TextView(this).apply {
        text = value
        textSize = sp
        this.gravity = gravity
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        when {
            mono -> typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            bold -> typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}