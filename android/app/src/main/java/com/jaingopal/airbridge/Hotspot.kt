package com.jaingopal.airbridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.security.SecureRandom

/**
 * Starts a temporary Wi-Fi network hosted by this phone and hands back its SSID and password.
 *
 *  - Android 10+ : Wi-Fi Direct group, asking for the 5 GHz band (falls back to
 *                  LocalOnlyHotspot if the phone has no Wi-Fi Direct).
 *  - Android 8-9 : LocalOnlyHotspot (the system picks the band).
 *
 * A NEW random SSID and password are generated on every start() (PROTOCOL.md section 9),
 * and the values handed back are the ones the system actually reports.
 *
 * This class never touches the UI and never asks for runtime permissions.
 * The caller must hold the permission in [requiredPermission] before calling start().
 * All callbacks arrive on the main thread.
 *
 * Usage:
 *   val hotspot = Hotspot(this)
 *   hotspot.start { result ->
 *       result.onSuccess { info -> /* info.ssid, info.password, info.host, info.band */ }
 *       result.onFailure { e -> /* (e as? Hotspot.HotspotException)?.problem */ }
 *   }
 *   hotspot.stop()
 */
class Hotspot(context: Context) {

    enum class Kind { WIFI_DIRECT, LOCAL_ONLY }

    enum class Problem {
        PERMISSION_MISSING,   // the runtime permission was not granted
        WIFI_OFF,             // Wi-Fi switch is off (needed for Wi-Fi Direct); send the user to Wi-Fi settings
        TETHERING_ACTIVE,     // the phone's normal hotspot is on (LocalOnlyHotspot refuses to start)
        BUSY,                 // already running, or Wi-Fi Direct is busy
        UNSUPPORTED,          // this phone/Android version cannot do it
        TIMEOUT,              // the group never came up
        FAILED                // anything else
    }

    class HotspotException(val problem: Problem, message: String) : Exception(message)

    /**
     * What you need to hand to the other device (this is the content of PROTOCOL.md "link_ready").
     * @param host  the phone's address on the new network, or null if unknown
     *              (then the Mac should use its default gateway after joining).
     * @param band  e.g. "5 GHz"; informational only.
     */
    data class Info(
        val ssid: String,
        val password: String,
        val host: String?,
        val band: String,
        val kind: Kind
    )

    companion object {
        /** Android 13+ needs NEARBY_WIFI_DEVICES, older versions need fine location. */
        val requiredPermission: String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                Manifest.permission.NEARBY_WIFI_DEVICES
            else
                Manifest.permission.ACCESS_FINE_LOCATION

        private const val GROUP_TIMEOUT_MS = 10_000L
        private const val POLL_INTERVAL_MS = 500L
        private const val DEFAULT_P2P_HOST = "192.168.49.1"

        // No look-alike characters (0/O, 1/l/I) so the password is also readable if shown on screen.
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
    }

    private val appContext: Context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var localReservation: WifiManager.LocalOnlyHotspotReservation? = null

    /** Bumped on stop()/reset() so that pending retries from an older start() give up quietly. */
    private var generation = 0

    @Volatile
    var isActive = false
        private set

    /** Called if the system stops a LocalOnlyHotspot by itself. */
    var onStoppedBySystem: (() -> Unit)? = null

    /**
     * Status messages for your on-screen log. May be called from any thread, so post to the
     * UI thread yourself (for example with runOnUiThread).
     */
    var onLog: (String) -> Unit = {}

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, requiredPermission) ==
            PackageManager.PERMISSION_GRANTED

    // ================================================================== start / stop

    fun start(callback: (Result<Info>) -> Unit) {
        if (isActive) {
            callback(fail(Problem.BUSY, "The hotspot is already running"))
            return
        }
        if (!hasPermission()) {
            callback(fail(Problem.PERMISSION_MISSING, "Permission missing: $requiredPermission"))
            return
        }
        generation++
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> startWifiDirect(callback)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> startLocalOnly(callback)
            else -> callback(fail(Problem.UNSUPPORTED, "Android 8.0 or higher is required"))
        }
    }

    /**
     * Shuts the network down and releases everything. Safe to call at any time.
     * Every outcome is reported through [onLog], so you can see on the phone whether the hotspot is off.
     */
    fun stop() {
        generation++
        isActive = false

        val hadLocalHotspot = localReservation != null
        localReservation?.close()
        localReservation = null
        if (hadLocalHotspot) log("Hotspot OFF (LocalOnlyHotspot closed)")

        val manager = p2pManager
        val channel = p2pChannel
        p2pManager = null
        p2pChannel = null
        if (manager != null && channel != null) {
            log("Hotspot: switching the Wi-Fi Direct group off...")
            manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    log("Hotspot OFF (Wi-Fi Direct group removed)")
                    closeQuietly(channel)
                }

                override fun onFailure(reason: Int) {
                    log("Hotspot: could not remove the Wi-Fi Direct group (${p2pReasonText(reason)}). It may already be gone.")
                    closeQuietly(channel)
                }
            })
        } else if (!hadLocalHotspot) {
            log("Hotspot: stop() called, but nothing was running")
        }
    }

    /**
     * Forget everything WITHOUT asking the system to remove the group.
     * Use it when the Wi-Fi stack is already gone (for example the user switched Wi-Fi off),
     * because removeGroup() would just fail then.
     */
    fun reset() {
        log("Hotspot: state reset (the Wi-Fi stack is gone, nothing to switch off)")
        generation++
        isActive = false
        localReservation?.close()
        localReservation = null
        p2pChannel?.let { closeQuietly(it) }
        p2pChannel = null
        p2pManager = null
    }

    // ================================================================== Wi-Fi Direct (Android 10+)

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun startWifiDirect(callback: (Result<Info>) -> Unit) {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) {
            // The Wi-Fi switch must be ON (it does not have to be connected to anything).
            // Android 10+ does not let apps switch it on, so the caller sends the user to Wi-Fi settings.
            callback(fail(Problem.WIFI_OFF, "Turn on Wi-Fi. You don't need to connect to a network."))
            return
        }

        val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (manager == null) {
            startLocalOnly(callback)       // no Wi-Fi Direct on this phone
            return
        }
        val channel = manager.initialize(appContext, Looper.getMainLooper(), null)
        p2pManager = manager
        p2pChannel = channel

        // SSID must be "DIRECT-" + 2 characters + a name. Fresh values every time.
        val wantedSsid = "DIRECT-" + randomString(2) + "-AirBridge"
        val wantedPassword = randomString(12)       // WPA2 passphrase: 8 to 63 characters

        // If the phone is on a 5 GHz (or 6 GHz) network, put the group on that exact channel.
        // Otherwise fall back to asking for the 5 GHz band.
        val stationFreq = stationFrequencyMhz()
        val sameChannel = if (stationFreq >= 5000) stationFreq else 0
        val config = buildP2pConfig(wantedSsid, wantedPassword, sameChannel)
        val fallbackConfig = if (sameChannel > 0) buildP2pConfig(wantedSsid, wantedPassword, 0) else null
        log("Hotspot: phone's Wi-Fi is on $stationFreq MHz, group requested on " +
            (if (sameChannel > 0) "$sameChannel MHz (same channel)" else "the 5 GHz band"))

        val myGeneration = generation

        // Clear any stale group first (avoids a BUSY error), then create ours.
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = createGroup(manager, channel, config, fallbackConfig, myGeneration, callback)
            override fun onFailure(reason: Int) = createGroup(manager, channel, config, fallbackConfig, myGeneration, callback)
        })
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun createGroup(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        config: WifiP2pConfig,
        fallback: WifiP2pConfig?,
        myGeneration: Int,
        callback: (Result<Info>) -> Unit
    ) {
        if (myGeneration != generation) return      // stop() was called in the meantime

        manager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                // onSuccess only means "request accepted". The group takes a moment to appear.
                val deadline = SystemClock.elapsedRealtime() + GROUP_TIMEOUT_MS
                waitForGroup(manager, channel, myGeneration, deadline, callback)
            }

            override fun onFailure(reason: Int) {
                if (myGeneration != generation) return
                
                if (fallback != null && reason != WifiP2pManager.P2P_UNSUPPORTED && reason != WifiP2pManager.BUSY) {
                    log("Hotspot: the same-channel group was refused (${p2pReasonText(reason)}). Trying the 5 GHz band instead.")
                    createGroup(manager, channel, fallback, null, myGeneration, callback)
                    return
                }

                when (reason) {
                    WifiP2pManager.P2P_UNSUPPORTED -> {
                        releaseP2p()
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startLocalOnly(callback)
                        else callback(fail(Problem.UNSUPPORTED, "Wi-Fi Direct is not supported on this phone"))
                    }
                    WifiP2pManager.BUSY -> {
                        manager.removeGroup(channel, null)
                        releaseP2p()
                        callback(fail(Problem.BUSY, "Wi-Fi Direct is busy. Try again in a moment."))
                    }
                    else -> {
                        releaseP2p()
                        callback(fail(Problem.FAILED, "Wi-Fi Direct failed (code $reason)"))
                    }
                }
            }
        })
    }

    /** Polls until the group exists and reports its real SSID, password and frequency. */
    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    private fun waitForGroup(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        myGeneration: Int,
        deadline: Long,
        callback: (Result<Info>) -> Unit
    ) {
        if (myGeneration != generation) return

        manager.requestGroupInfo(channel) { group ->
            if (myGeneration != generation) return@requestGroupInfo

            val password = group?.passphrase
            if (group != null && group.isGroupOwner && !password.isNullOrEmpty()) {
                manager.requestConnectionInfo(channel) { info ->
                    if (myGeneration != generation) return@requestConnectionInfo
                    val host = info?.groupOwnerAddress?.hostAddress ?: DEFAULT_P2P_HOST
                    isActive = true
                    callback(
                        Result.success(
                            Info(
                                ssid = group.networkName,
                                password = password,
                                host = host,
                                band = frequencyToBand(group.frequency),
                                kind = Kind.WIFI_DIRECT
                            )
                        )
                    )
                }
            } else if (SystemClock.elapsedRealtime() < deadline) {
                handler.postDelayed(
                    { waitForGroup(manager, channel, myGeneration, deadline, callback) },
                    POLL_INTERVAL_MS
                )
            } else {
                manager.removeGroup(channel, null)
                releaseP2p()
                callback(fail(Problem.TIMEOUT, "The Wi-Fi Direct group did not start in time"))
            }
        }
    }

    private fun releaseP2p() {
        p2pChannel?.let { closeQuietly(it) }
        p2pChannel = null
        p2pManager = null
    }

    private fun closeQuietly(channel: WifiP2pManager.Channel) {
        try {
            channel.close()
        } catch (_: Exception) {
        }
    }

    // ================================================================== LocalOnlyHotspot (fallback)

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun startLocalOnly(callback: (Result<Info>) -> Unit) {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val myGeneration = generation

        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {

                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    if (myGeneration != generation) {
                        reservation.close()      // stop() was called while it was starting
                        return
                    }
                    localReservation = reservation

                    var ssid = ""
                    var password = ""
                    var band = "Unknown"

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val config = reservation.softApConfiguration
                        ssid = config.ssid ?: ""
                        password = config.passphrase ?: ""
                        band = bandOf(config)
                    } else {
                        @Suppress("DEPRECATION")
                        val wc = reservation.wifiConfiguration
                        ssid = wc?.SSID?.trim('"') ?: ""
                        password = wc?.preSharedKey?.trim('"') ?: ""
                    }

                    isActive = true
                    // host = null: the other device should use its default gateway after joining.
                    callback(Result.success(Info(ssid, password, null, band, Kind.LOCAL_ONLY)))
                }

                override fun onStopped() {
                    if (myGeneration != generation) return
                    localReservation?.close()
                    localReservation = null
                    isActive = false
                    log("Hotspot OFF (stopped by the system)")
                    onStoppedBySystem?.invoke()
                }

                override fun onFailed(reason: Int) {
                    if (myGeneration != generation) return
                    callback(
                        when (reason) {
                            ERROR_INCOMPATIBLE_MODE ->
                                fail(Problem.TETHERING_ACTIVE, "Turn off your phone's hotspot/tethering and try again")
                            ERROR_TETHERING_DISALLOWED ->
                                fail(Problem.UNSUPPORTED, "Tethering is disallowed by the device or policy")
                            ERROR_NO_CHANNEL ->
                                fail(Problem.FAILED, "No Wi-Fi channel available")
                            else ->
                                fail(Problem.FAILED, "Hotspot failed (code $reason)")
                        }
                    )
                }
            }, handler)
        } catch (e: SecurityException) {
            callback(fail(Problem.PERMISSION_MISSING, "Permission denied: ${e.message}"))
        } catch (e: IllegalStateException) {
            callback(fail(Problem.FAILED, "Hotspot error: ${e.message}"))
        }
    }

    // ================================================================== helpers

    private fun log(message: String) = onLog(message)

    private fun p2pReasonText(reason: Int): String = when (reason) {
        WifiP2pManager.ERROR -> "generic error"
        WifiP2pManager.P2P_UNSUPPORTED -> "not supported"
        WifiP2pManager.BUSY -> "busy"
        else -> "code $reason"
    }

    private fun fail(problem: Problem, message: String): Result<Info> =
        Result.failure(HotspotException(problem, message))

    private fun randomString(length: Int): String =
        (1..length).map { ALPHABET[random.nextInt(ALPHABET.length)] }.joinToString("")

    private fun frequencyToBand(freqMhz: Int): String = when {
        freqMhz in 2400..2499 -> "2.4 GHz"
        freqMhz in 4900..5899 -> "5 GHz"
        freqMhz in 5900..7125 -> "6 GHz"
        freqMhz > 45000 -> "60 GHz"
        freqMhz > 0 -> "$freqMhz MHz"
        else -> "Unknown"
    }

    private fun bandName(value: Int): String = when (value) {
        SoftApConfiguration.BAND_2GHZ -> "2.4 GHz"
        SoftApConfiguration.BAND_5GHZ -> "5 GHz"
        SoftApConfiguration.BAND_6GHZ -> "6 GHz"
        SoftApConfiguration.BAND_60GHZ -> "60 GHz"
        else -> "Mixed ($value)"
    }

    /** Best-effort band for a LocalOnlyHotspot. This is the band REQUESTED, not always the one in use. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun bandOf(config: SoftApConfiguration): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val channels = config.channels
            val names = (0 until channels.size()).map { bandName(channels.keyAt(it)) }
            return if (names.isNotEmpty()) names.joinToString(", ") else "Unknown"
        }
        // Hidden API on Android 11-12L: reflection, may fail on some phones.
        val value = try {
            config.javaClass.getMethod("getBand").invoke(config) as? Int
        } catch (_: Exception) {
            null
        }
        return if (value != null) bandName(value) else "Unknown"
    }

    /** Frequency (MHz) of the network the phone is connected to, or 0 if not connected. */
    @Suppress("DEPRECATION")
    private fun stationFrequencyMhz(): Int = try {
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.connectionInfo?.frequency?.takeIf { it > 0 } ?: 0
    } catch (_: Exception) {
        0
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun buildP2pConfig(ssid: String, password: String, frequencyMhz: Int): WifiP2pConfig {
        val builder = WifiP2pConfig.Builder()
            .setNetworkName(ssid)
            .setPassphrase(password)
        if (frequencyMhz > 0) builder.setGroupOperatingFrequency(frequencyMhz)
        else builder.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
        return builder.build()
    }
}