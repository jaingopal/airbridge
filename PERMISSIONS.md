# AirBridge: Permissions and Required Device State

Companion to `PROTOCOL.md`. This file lists every permission, manifest entry,
entitlement and device setting the project needs, so an implementer (human or AI
coding agent) can set them up correctly and check them at runtime.

## 0. Context (read first)

AirBridge sends files between a **Mac** and an **Android phone** with no shared Wi-Fi
network.

- **Control channel:** Bluetooth Low Energy. The **Mac advertises** (BLE peripheral);
  the **phone scans and connects** (BLE central).
- **Data channel:** a temporary Wi-Fi network **hosted by the phone**. The Mac **joins**
  it, then connects over TCP to the phone (phone = TCP server, Mac = TCP client).
- **Link type on the phone (in order of preference):**
  1. Wi-Fi Direct autonomous group with a requested 5 GHz band (`WifiP2pManager`,
     Android 10 / API 29+).
  2. `LocalOnlyHotspot` fallback (band cannot be chosen; often 2.4 GHz).
- **Optional QR mode:** the phone shows a QR code with the link credentials and the Mac
  scans it, so Bluetooth is not needed.

Items marked **[VERIFY]** vary by Android version or phone maker. Test on the real device
and record the result in the decisions log in `PROTOCOL.md`.

---

## 1. Android

### 1.1 Target and minimum SDK

- `minSdk = 29` for the Wi-Fi Direct band control (`WifiP2pConfig.Builder`).
- `LocalOnlyHotspot` fallback works from API 26, but if `minSdk` is 29 that is moot.
- Test on Android 13+ and one of Android 10 to 12 if possible. Permission rules differ.

### 1.2 AndroidManifest.xml

```xml
<!-- Wi-Fi: Wi-Fi Direct group and LocalOnlyHotspot -->
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>
<uses-permission android:name="android.permission.CHANGE_WIFI_STATE"/>
<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
    android:usesPermissionFlags="neverForLocation"/>            <!-- Android 13+ -->

<!-- Bluetooth: the phone only scans and connects (central role) -->
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"/>            <!-- Android 12+ -->
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>  <!-- Android 12+ -->
<uses-permission android:name="android.permission.BLUETOOTH"
    android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN"
    android:maxSdkVersion="30"/>

<!-- Location: required for Wi-Fi Direct and BLE scanning on older Android -->
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"
    android:maxSdkVersion="32"/>

<!-- TCP file transfer -->
<uses-permission android:name="android.permission.INTERNET"/>

<!-- Always-on BLE scanning via a foreground service -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"/>  <!-- Android 14+ -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>  <!-- Android 13+ -->

<uses-feature android:name="android.hardware.bluetooth_le" android:required="true"/>
<uses-feature android:name="android.hardware.wifi.direct" android:required="false"/>

<service
    android:name=".service.AirBridgeService"
    android:foregroundServiceType="connectedDevice"
    android:exported="false"/>
```

Notes:
- Use **fine** location, not coarse. The Wi-Fi and BLE APIs do not accept coarse.
- Do **not** add `NEARBY_WIFI_DEVICES` without `neverForLocation` unless you actually derive
  location from Wi-Fi scans (you do not).
- No storage permission is needed. Save received files through `MediaStore` or the
  Storage Access Framework.
- No camera permission is needed on Android in the QR flow (the phone only displays the code).

### 1.3 Runtime permission requests

| Android version | Request at runtime |
|---|---|
| 13+ (API 33+) | `NEARBY_WIFI_DEVICES`, `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `POST_NOTIFICATIONS` |
| 12 / 12L (API 31 to 32) | `ACCESS_FINE_LOCATION`, `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` |
| 10 to 11 (API 29 to 30) | `ACCESS_FINE_LOCATION` (the Bluetooth permissions are install-time) |

Request them together when the user first opens the app, with a short explanation per
permission. If any is permanently denied, show a screen that opens the app's system settings.

### 1.4 System settings that must be on (phone)

| Setting | Wi-Fi Direct group | LocalOnlyHotspot | Idle BLE scanning |
|---|---|---|---|
| Wi-Fi switch **on** | **Required** (connection to a network is not required) | Not required | Not required |
| Bluetooth **on** | Required (control channel) | Required | Required |
| Location services (system toggle) | On for Android 12 and below **[VERIFY]** | On for Android 12 and below **[VERIFY]** | On for Android 11 and below |
| Normal tethering / mobile hotspot | **Off** | **Off** (else `ERROR_INCOMPATIBLE_MODE`) | n/a |
| Battery optimization for the app | Not restricted | Not restricted | **Not restricted** (otherwise the service gets killed) |

Why Wi-Fi must be on for Wi-Fi Direct: the P2P service is part of Android's normal Wi-Fi
stack and reports itself disabled when the Wi-Fi switch is off. `LocalOnlyHotspot` uses
SoftAP mode and does not need it. The phone does **not** need to be connected to a network.

Android 10+ does not let apps turn Wi-Fi on silently. If it is off, send the user to
`Settings.Panel.ACTION_WIFI`.

---

## 2. macOS

### 2.1 Info.plist keys

```xml
<key>NSBluetoothAlwaysUsageDescription</key>
<string>AirBridge uses Bluetooth to find your phone and set up transfers.</string>

<key>NSLocationWhenInUseUsageDescription</key>
<string>macOS requires location access before an app can read or join Wi-Fi networks.</string>

<key>NSLocalNetworkUsageDescription</key>
<string>AirBridge connects directly to your phone to transfer files.</string>

<key>NSCameraUsageDescription</key>
<string>AirBridge scans a QR code to connect to your phone.</string>

<key>LSUIElement</key>
<true/>   <!-- menu bar app, no Dock icon -->
```

### 2.2 Entitlements (needed only if App Sandbox is on)

```xml
<key>com.apple.security.app-sandbox</key><true/>
<key>com.apple.security.device.bluetooth</key><true/>
<key>com.apple.security.network.client</key><true/>
<key>com.apple.security.personal-information.location</key><true/>
<key>com.apple.security.device.camera</key><true/>
<key>com.apple.security.files.user-selected.read-write</key><true/>
```

Recommendation: **turn App Sandbox off during development.** It adds entitlement issues on
top of the Bluetooth and Wi-Fi ones. Revisit it before distributing the app.

### 2.3 Runtime permissions and behavior

| Need | What happens |
|---|---|
| Bluetooth | System prompt on first CoreBluetooth use. |
| Location | Required before CoreWLAN returns real SSIDs. Without it, SSIDs read as nil/redacted and scanning for the phone's network fails. Create a `CLLocationManager` and request authorization. |
| Local Network | System prompt the first time the app connects to a local address. |
| Camera | System prompt on first QR scan. |
| Joining Wi-Fi | May prompt for the user's password or approval depending on the macOS version **[VERIFY]**. |

### 2.4 System state that must be on (Mac)

| Setting | Idle discovery | During a transfer |
|---|---|---|
| Bluetooth on | Required | Required until the link is up |
| Wi-Fi on | Not required | **Required** (the Mac joins the phone's network) |
| Location Services on, and enabled for the app | Not required | **Required** (to see and join SSIDs) |
| Menu bar app running | Required | Required |

Remember the Mac's current network before joining, and restore it afterwards.

---

## 3. Required state by scenario

### A. Wi-Fi Direct 5 GHz group (main path)

| | Phone | Mac |
|---|---|---|
| Wi-Fi on | Yes (connection not needed) | Yes |
| Bluetooth on | Yes | Yes |
| Location services | Android 12 and below | For the app |
| Tethering hotspot | Off | n/a |
| Permissions | Nearby devices or Location, Bluetooth, Notifications | Bluetooth, Location, Local Network |

### B. LocalOnlyHotspot (fallback)

| | Phone | Mac |
|---|---|---|
| Wi-Fi on | Either | Yes |
| Bluetooth on | Yes | Yes |
| Tethering hotspot | Off | n/a |
| Location services | Android 12 and below | For the app |

### C. Idle discovery (waiting for a transfer)

| | Phone | Mac |
|---|---|---|
| Bluetooth on | Yes | Yes |
| App state | Foreground service running with its notification | Menu bar app running |
| Wi-Fi | Unchanged | Unchanged (not touched until a transfer starts) |
| Battery optimization | Unrestricted for the app | n/a |

### D. QR mode (no Bluetooth)

| | Phone | Mac |
|---|---|---|
| Bluetooth | Not needed | Not needed |
| Wi-Fi | As in A or B | On |
| Permissions | As in A or B | Camera, Location, Local Network |

### E. Speed testing

- Phone screen on, app in the foreground, battery saver off, plugged in.
- Mac: Bluetooth audio disconnected, AirDrop and Handoff off.
- Devices about 1 m apart, no VPN.
- Verify the band on the Mac with `sudo wdutil info` (channel 36 or higher = 5 GHz,
  PHY mode 11ac or 11ax).

---

## 4. Preflight checks to implement

Run in this order before starting a transfer. Stop at the first failure and show a specific
message with an action button.

**Android**

1. Runtime permissions granted for this Android version (section 1.3)
2. Bluetooth enabled (`BluetoothAdapter.isEnabled`)
3. Wi-Fi enabled (`WifiManager.isWifiEnabled`), required for the Wi-Fi Direct path
4. Tethering hotspot not active (for the LocalOnlyHotspot path)
5. Location services enabled (Android 12 and below)
6. Foreground service running (idle mode)

**macOS**

1. Bluetooth authorized and powered on
2. Location authorization granted (needed to read SSIDs)
3. Wi-Fi interface powered on
4. Local Network permission granted (if the prompt was denied, TCP to the phone fails)
5. Saved the current network SSID before joining

## 5. Error messages to show

| Condition | Message and action |
|---|---|
| Permission denied | "AirBridge needs <permission> to <reason>." Button: open app settings |
| Bluetooth off | "Turn on Bluetooth." Button: open Bluetooth settings |
| Phone Wi-Fi off | "Turn on Wi-Fi. You don't need to connect to a network." Button: Wi-Fi panel |
| Tethering active | "Turn off your phone's hotspot and try again." |
| `createGroup` reason 1 | "This phone doesn't support the fast link. Using the standard link." (fall back) |
| `createGroup` reason 2 | "Wi-Fi Direct is busy. Retry in a moment." (call `removeGroup` first) |
| Mac can't see the SSID | "Allow location access for AirBridge so it can find the network." |
| Link on 2.4 GHz | "Slow link (2.4 GHz). Transfers may take longer." |

## 6. Testing matrix

For each row, record: did it start, which band and channel, speed (`iperf3 -t 20` both
directions), and any error code.

| Phone Wi-Fi | Link type | Expected |
|---|---|---|
| On, not connected | Wi-Fi Direct 5 GHz | Best case; expect 5 GHz |
| On, connected to a 5 GHz network | Wi-Fi Direct 5 GHz | May or may not stay on 5 GHz **[VERIFY]** |
| On, connected to a 2.4 GHz network | Wi-Fi Direct 5 GHz | Group may follow that channel **[VERIFY]** |
| Off | Wi-Fi Direct | Should fail: P2P unavailable |
| Off | LocalOnlyHotspot | Starts; band chosen by the phone |
| Tethering on | LocalOnlyHotspot | `ERROR_INCOMPATIBLE_MODE` |

Also test: each runtime permission denied one at a time, Bluetooth off, location services
off, app killed mid-group, and 20 start/stop cycles.

## 7. Known uncertainties

- Whether the 5 GHz request is honored while the phone is connected to another network
  depends on the chip's concurrency support.
- Some phones restrict Wi-Fi Direct groups to P2P clients, in which case the Mac cannot
  join them as an ordinary network.
- Exact Location-services requirements on Android 12 and below vary by manufacturer.
- Whether macOS prompts for credentials when joining a network from code varies by version.