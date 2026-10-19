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

/**
 * The on-screen log. It lives OUTSIDE the activity, so lines written while the app is closed
 * (the service keeps running) are still there when you open it again.
 */
object AirBridgeLog {
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val format = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** Safe to call from any thread. */
    fun add(message: String) {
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
}

/** Remembers whether AirBridge was switched on, so the system can restart the service after killing it. */
object Prefs {
    private const val FILE = "airbridge"
    private const val KEY_ENABLED = "enabled"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, value).apply()
    }
}

/**
 * Opens a file the user picked or shared, RIGHT AWAY, and keeps the open handle.
 *
 * Why: the permission to read a shared Uri usually ends when the receiving screen closes, but the
 * transfer starts much later (after the Mac accepts). An already-open file handle keeps working.
 */
object FileSource {

    class Opened(val fd: ParcelFileDescriptor, val name: String, val size: Long)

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