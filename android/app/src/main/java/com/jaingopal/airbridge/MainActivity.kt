package com.jaingopal.airbridge

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var isHotspotOn = false

    private lateinit var btnToggle: Button
    private lateinit var tvSsid: TextView
    private lateinit var tvPassword: TextView
    private lateinit var tvBand: TextView

    private fun bandName(value: Int): String = when (value) {
        SoftApConfiguration.BAND_2GHZ -> "2.4 GHz"
        SoftApConfiguration.BAND_5GHZ -> "5 GHz"
        SoftApConfiguration.BAND_6GHZ -> "6 GHz"
        SoftApConfiguration.BAND_60GHZ -> "60 GHz"
        else -> "Mixed ($value)"
    }

    // Android 13+ needs NEARBY_WIFI_DEVICES, older versions need fine location
    private val requiredPermission: String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES
        else
            Manifest.permission.ACCESS_FINE_LOCATION

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, requiredPermission) ==
                PackageManager.PERMISSION_GRANTED

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (!isGranted) {
            Toast.makeText(this, "Permission required for Hotspot", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnToggle = findViewById(R.id.btnToggleHotspot)
        tvSsid = findViewById(R.id.tvSsid)
        tvPassword = findViewById(R.id.tvPassword)
        tvBand = findViewById(R.id.tvBand)

        if (!hasPermission()) {
            requestPermissionLauncher.launch(requiredPermission)
        }

        btnToggle.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!isHotspotOn) {
                    startHotspot()
                } else {
                    stopHotspot()
                }
            } else {
                Toast.makeText(
                    this,
                    "Local hotspot requires Android 8.0 or higher",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    @SuppressLint("MissingPermission")
    private fun startHotspot() {
        if (!hasPermission()) {
            requestPermissionLauncher.launch(requiredPermission)
            return
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

        btnToggle.isEnabled = false
        btnToggle.text = "Starting..."

        try {
            wifiManager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {

                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    super.onStarted(reservation)
                    hotspotReservation = reservation
                    isHotspotOn = true

                    var ssid = "Unknown SSID"
                    var pass = "Open Network"
                    var band = "Not Available"

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val config = reservation.softApConfiguration
                        ssid = config.ssid ?: ssid
                        pass = config.passphrase ?: pass

                        // Band block goes here, inside the R branch
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val channels = config.channels
                            val names = (0 until channels.size()).map { bandName(channels.keyAt(it)) }
                            if (names.isNotEmpty()) band = names.joinToString(", ")
                        } else {
                            // Hidden API on Android 11-12L, so use reflection (may fail on some phones)
                            val bandVal = try {
                                config.javaClass.getMethod("getBand").invoke(config) as? Int
                            } catch (_: Exception) {
                                null
                            }
                            if (bandVal != null) band = bandName(bandVal)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        val wc = reservation.wifiConfiguration
                        ssid = wc?.SSID?.trim('"') ?: ssid
                        pass = wc?.preSharedKey?.trim('"') ?: pass
                    }

                    runOnUiThread {
                        btnToggle.isEnabled = true
                        btnToggle.text = "Stop Hotspot"
                        tvSsid.text = "SSID: $ssid"
                        tvPassword.text = "Password: $pass"
                        tvBand.text = "Band: $band"
                    }
                }


                override fun onStopped() {
                    super.onStopped()
                    // Hotspot was stopped by the system or another app
                    hotspotReservation?.close()
                    runOnUiThread { resetUi() }
                }

                override fun onFailed(reason: Int) {
                    super.onFailed(reason)
                    val message = when (reason) {
                        ERROR_NO_CHANNEL -> "No channel available"
                        ERROR_GENERIC -> "Generic error"
                        ERROR_INCOMPATIBLE_MODE -> "Turn off normal hotspot/tethering and try again"
                        ERROR_TETHERING_DISALLOWED -> "Tethering disallowed by device or policy"
                        else -> "Unknown error"
                    }
                    runOnUiThread {
                        btnToggle.isEnabled = true
                        btnToggle.text = "Start Hotspot"
                        Toast.makeText(
                            this@MainActivity,
                            "Failed ($reason): $message",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            resetUi()
            Toast.makeText(this, "Permission denied: ${e.message}", Toast.LENGTH_LONG).show()
        } catch (e: IllegalStateException) {
            resetUi()
            Toast.makeText(this, "Hotspot error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopHotspot() {
        hotspotReservation?.close()
        hotspotReservation = null
        isHotspotOn = false

        btnToggle.isEnabled = true
        btnToggle.text = "Start Hotspot"
        tvSsid.text = "SSID: Stopped"
        tvPassword.text = "Password: Stopped"
        tvBand.text = "Band: Stopped"
    }

    private fun resetUi() {
        hotspotReservation?.close()
        hotspotReservation = null
        isHotspotOn = false
        btnToggle.isEnabled = true
        btnToggle.text = "Start Hotspot"
        tvSsid.text = "SSID: Not Started"
        tvPassword.text = "Password: Not Started"
        tvBand.text = "Band: Not Started"
    }

    override fun onDestroy() {
        hotspotReservation?.close()
        hotspotReservation = null
        super.onDestroy()
    }
}