package com.jaingopal.airbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID

/**
 * Test-only: the phone advertises the AirBridge service UUID so the Mac can find it.
 *
 * Android 12+ needs the BLUETOOTH_ADVERTISE and BLUETOOTH_CONNECT permissions granted
 * BEFORE start() is called. Android 11 and below only need the install-time Bluetooth
 * permissions from the manifest.
 */
class BleAdvertiser(
    context: Context,
    private val onLog: (String) -> Unit
) {
    companion object {
        // Must match PROTOCOL.md and the Mac app exactly.
        val SERVICE_UUID: UUID = UUID.fromString("2404E667-EF4A-494D-9C62-45DE662E15DC")
    }

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            onLog("Advertising started")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "internal error"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "not supported on this phone"
                else -> "unknown"
            }
            onLog("Advertising failed: $reason (code $errorCode)")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (advertising) {
            onLog("Already advertising")
            return
        }
        val bt = adapter
        if (bt == null) {
            onLog("This phone has no Bluetooth adapter")
            return
        }
        if (!bt.isEnabled) {
            onLog("Bluetooth is OFF. Turn it on and try again.")
            return
        }
        val adv = bt.bluetoothLeAdvertiser
        if (adv == null) {
            onLog("This phone cannot advertise over Bluetooth LE")
            return
        }

        // LOW_LATENCY makes the Mac find the phone quickly while testing.
        // The real always-on service should use ADVERTISE_MODE_LOW_POWER.
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)   // the Mac will connect to us later
            .setTimeout(0)          // 0 = keep advertising until stopped
            .build()

        // A 128-bit UUID already uses most of the 31-byte packet,
        // so the UUID goes in the main packet and the name in the scan response.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        try {
            adv.startAdvertising(settings, data, scanResponse, callback)
            advertiser = adv
            onLog("Starting advertisement of $SERVICE_UUID ...")
        } catch (e: SecurityException) {
            onLog("Permission missing: ${e.message}")
        } catch (e: Exception) {
            onLog("Could not start advertising: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!advertising) return
        try {
            advertiser?.stopAdvertising(callback)
        } catch (_: Exception) {
        }
        advertising = false
        onLog("Advertising stopped")
    }
}