package com.jaingopal.airbridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/** "Send to Mac" in the text-selection menu (PROCESS_TEXT). No screen of its own. */
class SendTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        val message = if (text.isNullOrEmpty()) "No text selected" else ClipSend.send(text)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        finish()
    }
}