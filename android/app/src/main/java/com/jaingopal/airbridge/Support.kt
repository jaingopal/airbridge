package com.jaingopal.airbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

object Limits {
    const val MAX_FILES = 10
    const val MAX_NAME = 100
    const val MAX_FILE_SIZE = 1L shl 50
}

data class OfferFile(val name: String, val size: Long)

/**
 * The on-screen log. It lives OUTSIDE the activity, so lines written while the app is closed
 * (the service keeps running) are still there when you open it again.
 */
object AirBridgeLog {
    const val ENABLED = true
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val format = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Safe to call from any thread. */
    fun add(message: String) {
        if(!ENABLED) return 
        val time = synchronized(format) { format.format(Date()) }
        val line = "$time  $message"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > 400) lines.removeFirst()
        }
        main.post { listeners.forEach { it(line) } }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }
    fun addListener(listener: (String) -> Unit) { listeners.addIfAbsent(listener) }
    fun removeListener(listener: (String) -> Unit) { listeners.remove(listener) }
}

/** Every runtime permission AirBridge needs, in one place. */
object Permissions {

    fun required(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list += Manifest.permission.BLUETOOTH_ADVERTISE
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        list += Hotspot.requiredPermission              // NEARBY_WIFI_DEVICES on 13+, location before that
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.POST_NOTIFICATIONS   // offers and the status notification need it
        }
        return list.toTypedArray()
    }

    fun missing(context: Context): List<String> = required().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    fun allGranted(context: Context): Boolean = missing(context).isEmpty()

    fun bluetoothEnabled(context: Context): Boolean =
    (context.getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)
        ?.adapter?.isEnabled == true
}

/** Remembers whether AirBridge was switched on, so the system can restart the service after killing it. */
object Prefs {
    private const val FILE = "airbridge"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SHOW_LOG = "show_log"

    fun showLog(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_SHOW_LOG, true)

    fun setShowLog(context: Context, value: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_SHOW_LOG, value).apply()
    }

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
    }
    private const val KEY_ASKED_HIDE = "asked_hide_idle"

    fun askedHideIdle(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ASKED_HIDE, false)

    fun setAskedHideIdle(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED_HIDE, true).apply()
    }

}

/**
 * Opens a file the user picked or shared, RIGHT AWAY, and keeps the open handle.
 *
 * Why: the permission to read a shared Uri usually ends when the receiving screen closes, but the
 * transfer starts much later (after the Mac accepts). An already-open file handle keeps working.
 */
object FileSource {

    class Opened(val fd: ParcelFileDescriptor, val name: String, val size: Long) {
        fun toOfferFile() = OfferFile(name.take(Limits.MAX_NAME), size)
    }

    /**
     * Opens every file NOW (shared files lose their permission when the screen closes), offers them
     * to the Mac and shows the code screen. Returns an error text, or null if it worked.
     */
    fun offer(context: Context, uris: List<Uri>): String? {
        if (uris.isEmpty()) return "There is no file to send"
        if (uris.size > Limits.MAX_FILES) return "You can send up to ${Limits.MAX_FILES} files at a time"
        val engine = AirBridgeEngine.current ?: return "AirBridge is off. Turn it on from Quick Settings or the app."

        val opened = ArrayList<Opened>()
        fun closeAll() = opened.forEach { try { it.fd.close() } catch (_: Exception) {} }
        for (uri in uris) {
            val o = open(context, uri)
            if (o == null) {
                closeAll()
                return "Can't read one of the files (empty, or its size is unknown)"
            }
            opened += o
        }

        val started = engine.offerFiles(opened)
        if (started == null) {
            closeAll()
            return "No Mac is connected, or another transfer is running"
        }
        val peer = AirBridgeEngine.status.peerName ?: "the Mac"
        context.startActivity(
            CodeActivity.sendIntent(context, started.sessionId, started.code, peer, opened.map { it.toOfferFile() })
        )
        return null
    }


    /** Returns null if the file cannot be read or its size is unknown. */
    fun open(context: Context, uri: Uri): Opened? {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameCol >= 0) name = c.getString(nameCol) ?: name
                    if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
                }
            }
        } catch (_: Exception) {
        }

        val fd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (_: Exception) {
            null
        } ?: return null

        if (size <= 0) size = fd.statSize
        if (size <= 0) {
            fd.close()
            return null
        }
        return Opened(fd, name, size)
    }
}

/** The connected Mac as a Direct Share target. */
object ShareTargets {
    private const val ID = "airbridge_mac"
    private const val CATEGORY = "com.jaingopal.airbridge.category.SHARE_MAC"

    fun publish(context: Context, macName: String) {
        try {
            val shortcut = ShortcutInfoCompat.Builder(context, ID)
                .setShortLabel(macName)
                .setLongLived(true)
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setCategories(setOf(CATEGORY))
                .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        } catch (_: Exception) {}
    }

    fun remove(context: Context) {
        try { ShortcutManagerCompat.removeDynamicShortcuts(context, listOf(ID)) } catch (_: Exception) {}
    }
}