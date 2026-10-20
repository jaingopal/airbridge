package com.jaingopal.airbridge

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast

/** Invisible. Reads the latest clipboard text once it has focus, sends it to the Mac, closes. */
class SendClipboardActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
    }

    // Android only lets an app read the clipboard while it has window focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = try {
            clipboard.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this)?.toString()
        } catch (_: Exception) { null }

        val message = if (text.isNullOrEmpty()) "Clipboard is empty" else ClipSend.send(text)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }
}