import SwiftUI
import Combine
import CoreBluetooth
import CoreWLAN
import CoreLocation
import Network
import AppKit

enum DebugLog {
    /// MASTER SWITCH. Set to false to remove the debug log completely:
    /// nothing is recorded and the log section disappears from the window.
    static let enabled = false
}

// MARK: - Framing (PROTOCOL.md section 3.6)
func makeChunks(_ message: Data, msgId: UInt8, maxPayload: Int) -> [Data] {
    var chunks: [Data] = []
    var offset = 0
    repeat {
        let end = min(offset + maxPayload, message.count)
        var flags: UInt8 = 0
        if offset == 0 { flags |= 0x01 }            // FIRST
        if end == message.count { flags |= 0x02 }   // LAST
        var chunk = Data([flags, msgId])
        chunk.append(message.subdata(in: offset..<end))
        chunks.append(chunk)
        offset = end
    } while offset < message.count
    return chunks
}

/// Puts chunks back together into whole messages.
final class Reassembler {
    private var buffer = Data()
    private var msgId: UInt8?
    private var lastChunkAt = Date()
    private var chunkCount = 0
    static let maxMessage = 8192

    func feed(_ chunk: Data) -> (Data, Int)? {
        guard chunk.count >= 2 else { return nil }
        let flags = chunk[chunk.startIndex]
        let id = chunk[chunk.startIndex + 1]
        let isFirst = (flags & 0x01) != 0
        let isLast = (flags & 0x02) != 0
        let now = Date()

        if isFirst {
            buffer.removeAll()
            msgId = id
            chunkCount = 0
        } else if msgId != id || now.timeIntervalSince(lastChunkAt) > 3 {
            reset()                 // stray chunk or stalled message: throw it away
            return nil
        }
        lastChunkAt = now
        buffer.append(chunk.dropFirst(2))
        chunkCount += 1

        if buffer.count > Reassembler.maxMessage { reset(); return nil }
        if isLast {
            let result = (buffer, chunkCount)
            reset()
            return result
        }
        return nil
    }

    func reset() {
        buffer.removeAll()
        msgId = nil
        chunkCount = 0
    }
}

// MARK: - Models

struct Phone: Identifiable {
    let id: UUID
    var name: String
    var rssi: Int
}

struct OfferFile: Equatable {
    let name: String
    let size: Int64
}

struct IncomingOffer: Identifiable {
    let id: String
    let peerName: String
    let files: [OfferFile]
    let code: String
    var totalSize: Int64 { files.reduce(0) { $0 + $1.size } }
}

private struct Session {
    let id: String
    let weAreSender: Bool
    let files: [OfferFile]
    let keys: AirBridgeCrypto.SessionKeys
    // keeps the existing logs working
    var fileName: String { files.count == 1 ? files[0].name : "\(files.count) files" }
    var fileSize: Int64 { files.reduce(0) { $0 + $1.size } }
}

// MARK: - BLE & Wi-Fi Client

final class GattClient: NSObject, ObservableObject, CBCentralManagerDelegate, CBPeripheralDelegate, CLLocationManagerDelegate {

    static let serviceUUID = CBUUID(string: "2404E667-EF4A-494D-9C62-45DE662E15DC")
    static let writeUUID   = CBUUID(string: "FC77AB21-A670-445B-A584-5F7B4687145D")  // Control In
    static let notifyUUID  = CBUUID(string: "7A0783EE-0089-4B4D-889A-BBA43330B3E4")  // Control Out
    static let maxFiles = 10
    static let maxClipBytes = 4000
    static let maxNameLength = 100
    static let maxFileSize: Int64 = 1 << 50

    // [TEST] true = force tiny 18-byte chunks. The sealed "hotspot" message is ~250 bytes,
    // so false is much quicker. Set to true only to exercise chunking.
    static let forceSmallChunks = false
    static let offerTimeout: Double = 30
    static let receiverExpiry: Double = 45

    @Published var log: [String] = []
    @Published var phones: [Phone] = []
    @Published var stateText = "Bluetooth: starting..."
//    @Published var isScanning = false
    @Published var connectedName: String?
    @Published var ready = false
    @Published var peerHello = false
    @Published var incomingOffer: IncomingOffer?
    @Published var wifiBusy = false
    @Published var senderCode: String?          // [v2] code shown while WE are the sender
    @Published var vpnWarning: String?          // shown in the offer panel when a VPN app is running

    // BLE Properties
    private var central: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var lastSeen: [UUID: Date] = [:]
    private var connected: CBPeripheral?
    private var writeChar: CBCharacteristic?
    private var notifyChar: CBCharacteristic?
    private let reassembler = Reassembler()
    private var writeQueue: [Data] = []
    private var writing = false
    private var nextMsgId: UInt8 = 0
    private var peerName = "phone"
    private var session: Session?
    private var timeoutItem: DispatchWorkItem?

    // [v2] Keys for THIS BLE connection (PROTOCOL.md section 9.2)
    private var ownKey: AirBridgeCrypto.EphemeralKey?
    private var peerPub: Data?

    // Wi-Fi Properties
    private let locationManager = CLLocationManager()
    private let joiner = WiFiJoiner()
    private var previousSSID: String?
    private var tcpConnection: NWConnection?

    // File transfer
    private let transfer = FileTransferClient()
    @Published var linkActive = false          // true from "accepted" until the transfer ends

    private var linkJob: FileTransferClient.Job? {
        didSet {
            let active = linkJob != nil
            if Thread.isMainThread { linkActive = active }
            else { DispatchQueue.main.async { self.linkActive = active } }
        }
    }
    private var linkStarted = false
    private var scanAfterDisconnect = false
    private var offeredURLs: [URL] = []
    private var linkTimeoutItem: DispatchWorkItem?
    @Published var progress: Double = 0
    @Published var progressText = ""
    
    //cancelling file transfer
    private let epochLock = NSLock()
    private var _epoch = 0
    private func currentEpoch() -> Int { epochLock.lock(); defer { epochLock.unlock() }; return _epoch }
    private func bumpEpoch() { epochLock.lock(); _epoch += 1; epochLock.unlock() }
    
    @Published var isScanning = UserDefaults.standard.object(forKey: "scan_enabled") as? Bool ?? true   // the toggle
    @Published var connectedID: UUID?
    @Published var connectingID: UUID?

    private var pendingConnectID: UUID?
    private var connectTimeoutItem: DispatchWorkItem?
    
    private var helloTimeout: DispatchWorkItem?

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
        locationManager.delegate = self
        joiner.onLog = { [weak self] in self?.addLog($0) }
        transfer.onLog = { [weak self] in self?.addLog($0) }
        transfer.onProgress = { [weak self] done, total, bytesPerSecond in
            DispatchQueue.main.async {
                guard let self = self, self.linkActive else { return }
                self.progress = total > 0 ? Double(done) / Double(total) : 0
                self.progressText = String(
                    format: "%.0f%%   %.1f / %.1f MB   %.1f MB/s (%.0f Mbit/s)",
                    self.progress * 100, Double(done) / 1e6, Double(total) / 1e6,
                    bytesPerSecond / 1e6, bytesPerSecond * 8 / 1e6
                )
            }
        }
        
        let ws = NSWorkspace.shared.notificationCenter
        ws.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { [weak self] _ in
            self?.systemAsleep = true; self?.applyScanPolicy() }
        ws.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            self?.systemAsleep = false; self?.applyScanPolicy() }
        ws.addObserver(forName: NSWorkspace.screensDidSleepNotification, object: nil, queue: .main) { [weak self] _ in
            self?.displayAsleep = true; self?.applyScanPolicy() }
        ws.addObserver(forName: NSWorkspace.screensDidWakeNotification, object: nil, queue: .main) { [weak self] _ in
            self?.displayAsleep = false; self?.applyScanPolicy() }
        
        CWWiFiClient.shared().delegate = self
        try? CWWiFiClient.shared().startMonitoringEvent(with: .powerDidChange)
        
    }
    
    // MARK: Scanning: only while the user is looking at the window or the menu

    private var scanTimer: Timer?
    private var scanRadioOn = false
    private var scanResumedAt = Date.distantPast
    private var systemAsleep = false
    private var displayAsleep = false
    var menuOpen = false {
        didSet { if menuOpen != oldValue { applyScanPolicy(); if menuOpen { probeConnection() } } }
    }
    var mainWindowActive = false {
        didSet { if mainWindowActive != oldValue { applyScanPolicy(); if mainWindowActive { probeConnection() } } }
    }
    private var uiActive: Bool { menuOpen || mainWindowActive }

    func startScan() { setScanning(true) }
    func stopScan()  { setScanning(false) }

    private var pendingScanStart = false
    

    func setScanning(_ on: Bool) {
        if on {
            if isScanning { applyScanPolicy() } else { requestStart() }
            return
        }
        if linkActive {
            addLog("A transfer is running. Cancel it before turning scanning off.")
            objectWillChange.send()
            return
        }
        guard isScanning else { applyScanPolicy(); return }
        isScanning = false
        UserDefaults.standard.set(false, forKey: "scan_enabled")
        addLog("Scanning off")
        if connected != nil { cancelEverything(notifyPhone: true, resumeScanning: false) }
        phones.removeAll()
        lastSeen.removeAll()
        peripherals = peripherals.filter { $0.key == connectedID || $0.key == connectingID }
        applyScanPolicy()
    }

    private func commitScanOn() {
        isScanning = true
        UserDefaults.standard.set(true, forKey: "scan_enabled")
        addLog("Scanning on")
        applyScanPolicy()
    }
    
    //requirements
    private enum Requirement {
        case bluetoothOff, bluetoothDenied, bluetoothUnsupported, bluetoothStarting
        case locationUndecided, locationDenied
        case wifiOff, wifiMissing
        case downloadsDenied

        var title: String {
            switch self {
            case .bluetoothOff: return "Bluetooth is off"
            case .bluetoothDenied: return "Bluetooth access is not allowed"
            case .bluetoothUnsupported: return "This Mac can't use Bluetooth LE"
            case .bluetoothStarting: return "Bluetooth is still starting"
            case .locationUndecided, .locationDenied: return "Location access is needed"
            case .wifiOff: return "Wi-Fi is off"
            case .wifiMissing: return "No Wi-Fi adapter found"
            case .downloadsDenied: return "AirBridge can't save to Downloads"
            }
        }
        var message: String {
            switch self {
            case .bluetoothOff: return "Turn on Bluetooth to find your phone, then turn scanning on again."
            case .bluetoothDenied: return "Allow AirBridge under Privacy & Security > Bluetooth, then turn scanning on again."
            case .bluetoothUnsupported: return "AirBridge needs Bluetooth Low Energy."
            case .bluetoothStarting: return "Try again in a moment."
            case .locationUndecided, .locationDenied:
                return "macOS only lets apps read Wi-Fi network names with Location access. AirBridge does not track your location. Allow it under Privacy & Security > Location Services, then turn scanning on again."
            case .wifiOff: return "AirBridge joins the phone's temporary Wi-Fi network to move files. Turn Wi-Fi on (you don't need to connect to a network), then turn scanning on again."
            case .wifiMissing: return "AirBridge needs Wi-Fi to move files."
            case .downloadsDenied: return "Allow it under Privacy & Security > Files & Folders > AirBridge > Downloads Folder, then turn scanning on again."
            }
        }
        var settingsURL: String? {
            switch self {
            case .bluetoothOff: return "x-apple.systempreferences:com.apple.BluetoothSettings"
            case .bluetoothDenied: return "x-apple.systempreferences:com.apple.preference.security?Privacy_Bluetooth"
            case .locationDenied: return "x-apple.systempreferences:com.apple.preference.security?Privacy_LocationServices"
            case .wifiOff: return "x-apple.systempreferences:com.apple.wifi-settings-extension"
            case .downloadsDenied: return "x-apple.systempreferences:com.apple.preference.security?Privacy_FilesAndFolders"
            default: return nil
            }
        }
    }
    
    /// Silent. If something scanning needs has gone (Bluetooth off, Location revoked, Wi-Fi off),
    /// scanning turns off. The warning only comes when the user tries to turn it on again.
    private func checkRequirementsStillMet() {
        guard isScanning else { return }
        guard let problem = firstUnmetRequirement(includeDownloads: false, ignoreBluetoothStarting: true) else { return }
        isScanning = false
        UserDefaults.standard.set(false, forKey: "scan_enabled")
        addLog("Scanning turned off: \(problem.title)")
        phones.removeAll()
        lastSeen.removeAll()
        peripherals = peripherals.filter { $0.key == connectedID || $0.key == connectingID }
        if connected != nil && !linkActive { cancelEverything(notifyPhone: true, resumeScanning: false) }
        applyScanPolicy()
    }

    private func firstUnmetRequirement(includeDownloads: Bool, ignoreBluetoothStarting: Bool = false) -> Requirement? {
        switch central.state {
        case .poweredOn: break
        case .poweredOff: return .bluetoothOff
        case .unauthorized: return .bluetoothDenied
        case .unsupported: return .bluetoothUnsupported
        default:
            if !ignoreBluetoothStarting { return .bluetoothStarting }
        }
        switch locationManager.authorizationStatus {
        case .authorizedAlways, .authorizedWhenInUse: break
        case .notDetermined: return .locationUndecided
        default: return .locationDenied
        }
        if let wifi = CWWiFiClient.shared().interface() {
            if !wifi.powerOn() { return .wifiOff }
        } else {
            return .wifiMissing
        }
        if includeDownloads && !canWriteToDownloads() { return .downloadsDenied }
        return nil
    }
    
    private func requestStart() {
        guard let problem = firstUnmetRequirement(includeDownloads: true) else {
            pendingScanStart = false
            commitScanOn()
            return
        }
        switch problem {
        case .locationUndecided:
            pendingScanStart = true                       // continues in locationManagerDidChangeAuthorization
            addLog("Asking for Location permission (needed to read Wi-Fi network names)")
            NSApp.activate(ignoringOtherApps: true)
            locationManager.requestWhenInUseAuthorization()
        default:
            pendingScanStart = false
            addLog("Not scanning yet: \(problem.title)")
            DispatchQueue.main.async { self.showRequirementAlert(problem) }
        }
        objectWillChange.send()                           // the switch snaps back to off
    }

    private func showRequirementAlert(_ r: Requirement) {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.alertStyle = .warning
        alert.messageText = r.title
        alert.informativeText = r.message
        if r.settingsURL != nil {
            alert.addButton(withTitle: "Open Settings")
            alert.addButton(withTitle: "Cancel")
        } else {
            alert.addButton(withTitle: "OK")
        }
        if alert.runModal() == .alertFirstButtonReturn, let s = r.settingsURL {
            if let url = URL(string: s), NSWorkspace.shared.open(url) { return }
            NSWorkspace.shared.open(URL(fileURLWithPath: "/System/Applications/System Settings.app"))
        }
    }

    private var scanAllowed: Bool {
        isScanning && uiActive && central.state == .poweredOn && !systemAsleep && !displayAsleep
    }

    

    func scanNow() { applyScanPolicy() }

    

    private var scanStoppedAt = Date.distantPast

    func applyScanPolicy() {
        scanTimer?.invalidate(); scanTimer = nil
        guard scanAllowed else { stopRadioScan(); return }
        startRadioScan()
        scheduleScanTimer(after: 1) { [weak self] in self?.activeTick() }
    }

    private func activeTick() {
        guard scanAllowed else { stopRadioScan(); return }
        prunePhones()
        scheduleScanTimer(after: 1) { [weak self] in self?.activeTick() }
    }

    private func startRadioScan() {
        guard !scanRadioOn else { return }
        // A fresh start for the list only after a real pause, not after a short flicker.
        if Date().timeIntervalSince(scanStoppedAt) > 5 { scanResumedAt = Date() }
        central.scanForPeripherals(withServices: [GattClient.serviceUUID],
                                   options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
        scanRadioOn = true
    }

    private func stopRadioScan() {
        if scanRadioOn { central.stopScan(); scanRadioOn = false; scanStoppedAt = Date() }
    }

    private func scheduleScanTimer(after seconds: TimeInterval, _ block: @escaping () -> Void) {
        let t = Timer(timeInterval: seconds, repeats: false) { _ in block() }
        t.tolerance = 0.2
        RunLoop.main.add(t, forMode: .common)
        scanTimer = t
    }

    private func prunePhones() {
        let now = Date()
        func age(_ p: Phone) -> TimeInterval {
            now.timeIntervalSince(max(lastSeen[p.id] ?? Date.distantPast, scanResumedAt))
        }
        let snapshot = phones
        var gone = Set<UUID>()
        for p in snapshot where p.id != connectedID && p.id != connectingID {
            if age(p) > 5 {
                gone.insert(p.id)                                   // not heard for 5 s
            } else if p.name != "(no name yet)", age(p) > 2.5,
                      snapshot.contains(where: { $0.id != p.id && $0.name == p.name && age($0) < 1.5 }) {
                gone.insert(p.id)                                   // same name now advertising under a new address
            }
        }
        if !gone.isEmpty {
            for p in snapshot where gone.contains(p.id) {
                addLog("Phone gone: \(p.name) (not seen for \(Int(age(p))) s)")
            }
            phones.removeAll { gone.contains($0.id) }
        }
        for id in Array(peripherals.keys)
        where id != connectedID && id != connectingID && !phones.contains(where: { $0.id == id }) {
            peripherals[id] = nil
            lastSeen[id] = nil
        }
    }
    
    static let shared = GattClient()

    private let logStart = Date()

    func addLog(_ text: String) {
        guard DebugLog.enabled else { return }
        let t = Date().timeIntervalSince(logStart)          // taken now, not when the main queue gets to it
        DispatchQueue.main.async {
            self.log.append(String(format: "[%7.1f] ", t) + text)
            if self.log.count > 500 { self.log.removeFirst(self.log.count - 500) }
        }
    }
    
    private var deviceID: String {
        if let saved = UserDefaults.standard.string(forKey: "device_id") { return saved }
        let new = UUID().uuidString
        UserDefaults.standard.set(new, forKey: "device_id")
        return new
    }

    private static func newSessionID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

    /// [v2] 32 lowercase hex characters.
    private func isValidSessionID(_ s: String) -> Bool {
        s.utf8.count == 32 && s.utf8.allSatisfy { ($0 >= 48 && $0 <= 57) || ($0 >= 97 && $0 <= 102) }
    }

    private func sizeText(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    /// Forgets the link job (and the code on the sender's screen). Safe to call from any thread.
    private func clearLink() {
        let work = {
            self.linkJob = nil
            self.senderCode = nil
            self.linkStarted = false
            self.progress = 0
            self.progressText = ""
        }
        if Thread.isMainThread { work() } else { DispatchQueue.main.async(execute: work) }
    }
    
    private var pingTimer: Timer?
    private var pingPending = false
    private var pingTimeout: DispatchWorkItem?
    private var activity: NSObjectProtocol?

    private func startHeartbeat() {
        stopHeartbeat()
        activity = ProcessInfo.processInfo.beginActivity(
            options: [.userInitiatedAllowingIdleSystemSleep],     // no App Nap while connected
            reason: "AirBridge phone connection")
        let t = Timer(timeInterval: 6, repeats: true) { [weak self] _ in self?.probeConnection() }
        t.tolerance = 2
        RunLoop.main.add(t, forMode: .common)
        pingTimer = t
    }

    private func stopHeartbeat() {
        pingTimer?.invalidate(); pingTimer = nil
        pingTimeout?.cancel(); pingTimeout = nil
        pingPending = false
        if let a = activity { ProcessInfo.processInfo.endActivity(a); activity = nil }
    }

    /// A 1-byte write with response. It only succeeds if the phone's app is really there to answer.
    func probeConnection() {
        guard connectedID != nil, ready, !linkActive, !pingPending, !writing, writeQueue.isEmpty,
              let p = connected, let ch = writeChar else { return }
        pingPending = true
        p.writeValue(Data([0x00]), for: ch, type: .withResponse)
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, self.pingPending else { return }
            self.connectionLost("no answer from the phone")
        }
        pingTimeout = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 3, execute: item)
    }

    private func connectionLost(_ reason: String) {
        guard let p = connected else { return }
        addLog("The phone is gone (\(reason)). Disconnecting.")
        pingTimeout?.cancel(); pingTimeout = nil
        pingPending = false
        central.cancelPeripheralConnection(p)
        handleDisconnected(p, error: nil)           // the system may never call the delegate, so clean up now
    }

    // MARK: Location (For macOS Wi-Fi Scanning)

    func requestLocation() {
        locationManager.requestWhenInUseAuthorization()
        addLog("Location requested (needed to scan Wi-Fi SSIDs)")
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status: String
        switch manager.authorizationStatus {
        case .notDetermined: status = "Not Asked"
        case .restricted, .denied: status = "DENIED"
        case .authorizedAlways, .authorizedWhenInUse: status = "Allowed"
        @unknown default: status = "Unknown"
        }
        addLog("Location status changed: \(status)")
        checkRequirementsStillMet()
        if pendingScanStart { pendingScanStart = false; DispatchQueue.main.async { self.requestStart() } }
    }

    // MARK: BLE Scanning & Connecting

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:     stateText = "Bluetooth: on"
        case .poweredOff:    stateText = "Bluetooth: OFF. Turn it on in System Settings."
        case .unauthorized:  stateText = "Bluetooth: NOT ALLOWED. Check Privacy & Security."
        case .unsupported:   stateText = "Bluetooth LE is not supported on this Mac."
        case .resetting:     stateText = "Bluetooth: resetting..."
        case .unknown:       stateText = "Bluetooth: unknown state"
        @unknown default:    stateText = "Bluetooth: unexpected state"
        }
        addLog(stateText)
        checkRequirementsStillMet()
        applyScanPolicy()
    }

    

    
    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral, advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let now = Date()
        peripherals[peripheral.identifier] = peripheral
        let advName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        let rssi = RSSI.intValue

        if let i = phones.firstIndex(where: { $0.id == peripheral.identifier }) {
            if let last = lastSeen[peripheral.identifier], now.timeIntervalSince(last) < 1, advName == nil || advName == phones[i].name { return }
            if let advName = advName { phones[i].name = advName }
            phones[i].rssi = rssi
        } else {
            phones.append(Phone(id: peripheral.identifier, name: advName ?? peripheral.name ?? "(no name yet)", rssi: rssi))
        }
        lastSeen[peripheral.identifier] = now
        
    }

    func connect(_ id: UUID) {
        guard !linkActive else {
            addLog("A transfer is in progress. Finish or cancel it before switching phones.")
            return
        }
        if connectedID == id || connectingID == id { return }
        if connected != nil {
            addLog("Switching phones: disconnecting first")
            pendingConnectID = id
            cancelEverything(notifyPhone: true)
            // If the system never reports the disconnect, carry on after 3 s.
            DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in
                guard let self = self, self.pendingConnectID == id else { return }
                self.pendingConnectID = nil
                self.resetConnectionState()
                self.startConnection(id)
            }
            return
        }
        startConnection(id)
    }

    private func startConnection(_ id: UUID) {
        guard let peripheral = peripherals[id] else { addLog("That phone is no longer visible"); return }
        let name = phones.first(where: { $0.id == id })?.name ?? "phone"
        connected = peripheral
        connectingID = id
        peripheral.delegate = self
        addLog("Connecting to \(name)...")
        central.connect(peripheral, options: nil)

        // Connection attempts never time out by themselves.
        connectTimeoutItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, self.connectingID == id else { return }
            self.addLog("Could not connect to \(name) within 10 s. Cancelled.")
            if let p = self.connected { self.central.cancelPeripheralConnection(p) }
            self.resetConnectionState()
        }
        connectTimeoutItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 10, execute: item)
    }


    /// Plain Bluetooth disconnect, nothing else.
    private func rawDisconnect() {
        if let p = connected {
            central.cancelPeripheralConnection(p)          // didDisconnectPeripheral will start scanning
        } else if scanAfterDisconnect {
            scanAfterDisconnect = false
            startScan()
        }
    }

    /// Drops the BLE connection after a short delay, so a just-sent message can still reach the phone.
    private func disconnectSoon() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in self?.rawDisconnect() }
    }

    /// Cancels the offer, the Wi-Fi join, the transfer and the dialogs, then disconnects.
    /// notifyPhone = false when the phone told us it is stopping (nothing to tell it).
    func cancelEverything(notifyPhone: Bool, resumeScanning: Bool = true) {
        addLog("Cancelling everything")
        scanAfterDisconnect = resumeScanning
        bumpEpoch()                              // a Wi-Fi join still in progress will see this and stop
        joiner.cancel()

        // 1. A pending offer (we sent it, or we are showing it): tell the phone it is cancelled.
        if notifyPhone, let s = session {
            sendJSON(["t": "reject", "session_id": s.id, "reason": s.weAreSender ? "timeout" : "declined"])
        }
        cancelTimeout()
        cancelLinkTimeout()
        session = nil
        incomingOffer = nil        // closes the Incoming file / Security code dialogs
        senderCode = nil           // closes the sender's code sheet
        offeredURLs = []
        
        if notifyPhone, let job = linkJob {
            sendError(job.sessionID, code: "CANCELLED", msg: "The Mac cancelled the transfer")
        }
        // 2. A running transfer: sends ABORT to the phone and closes the TCP connection.
        //    Its completion handler then restores the normal Wi-Fi by itself.
        transfer.cancel()
        clearLink()
        progress = 0
        progressText = ""

        // 3. Bluetooth last, after a moment so the reject can go out.
        disconnectSoon()
    }
    
    func disconnect() { cancelEverything(notifyPhone: true) }
    
    private var onPhoneWiFi = false
    private var restoreScheduled = false

    /// Goes back to the normal Wi-Fi once, a moment from now, and only if we joined the phone's network.
    private func scheduleRestore() {
        DispatchQueue.main.async {
            guard self.onPhoneWiFi, !self.restoreScheduled else { return }
            self.restoreScheduled = true
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                self.restoreScheduled = false
                self.restoreWiFi()
            }
        }
    }
    
    /// The Cancel button next to the progress bar: stops the transfer but stays connected over Bluetooth.
    func cancelTransfer() {
        guard let job = linkJob else { return }
        addLog("Cancelling the transfer")
        bumpEpoch()                       // a Wi-Fi join still in progress will see this and stop
        joiner.cancel()
        cancelLinkTimeout()

        // Tell the phone over Bluetooth, so it closes its port and hotspot even if the file
        // connection was never opened.
        sendError(job.sessionID, code: "CANCELLED", msg: "The Mac cancelled the transfer")

        transfer.cancel()                 // sends ABORT and closes the TCP connection if it is open
        offeredURLs = []
        clearLink()                       // closes the progress row, linkActive becomes false
        progress = 0
        progressText = ""
        scheduleRestore()                 // back to the normal Wi-Fi if we had joined the phone's
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        guard peripheral === connected else { central.cancelPeripheralConnection(peripheral); return }
        connectTimeoutItem?.cancel(); connectTimeoutItem = nil
        connectedID = peripheral.identifier
        connectingID = nil
        let name = phones.first(where: { $0.id == peripheral.identifier })?.name ?? peripheral.name ?? "phone"
        peerName = name
        connectedName = name

        // [v2] A NEW ephemeral P-256 key pair for every BLE connection.
        ownKey = AirBridgeCrypto.EphemeralKey.generate()
        peerPub = nil

        addLog("Connected to \(name). Looking for AirBridge service...")
        peripheral.discoverServices([GattClient.serviceUUID])
        applyScanPolicy()
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        if let c = connected, c !== peripheral { return }
        addLog("Connection failed: \(error?.localizedDescription ?? "unknown error")")
        resetConnectionState()
    }
    
    private func handleDisconnected(_ peripheral: CBPeripheral, error: Error?){
        let name = connectedName ?? peerName
        addLog("Disconnected from \(name)\(error.map { ": \($0.localizedDescription)" } ?? "")")

        // A pending offer or code dialog is dropped (resetConnectionState clears session,
        // incomingOffer and senderCode, so the dialogs close).
        if let s = session { addLog("Offer \"\(s.fileName)\" dropped because the phone disconnected") }

        if linkJob != nil {
            if linkStarted {
                // Wi-Fi details already arrived. The transfer runs over TCP and does not need Bluetooth.
                addLog("Bluetooth was lost, but the transfer continues over Wi-Fi")
            } else {
                // Waiting for the hotspot message that can no longer arrive.
                cancelLinkTimeout()
                clearLink()
                addLog("Bluetooth was lost before the Wi-Fi details arrived. Cancelled.")
            }
        }

        // Forget this phone so the list does not show a stale entry.
        phones.removeAll { $0.id == peripheral.identifier }
        lastSeen[peripheral.identifier] = nil
        peripherals[peripheral.identifier] = nil

        resetConnectionState()
        if let next = pendingConnectID {
            pendingConnectID = nil
            scanAfterDisconnect = false
            startConnection(next)                 // the switch: connect to the phone that was clicked
        } else if scanAfterDisconnect {
            scanAfterDisconnect = false
            startScan()
        }
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        handleDisconnected(peripheral, error: error)
    }
    
    private func resetConnectionState() {
        stopHeartbeat()
        connected = nil
        writeChar = nil
        notifyChar = nil
        writeQueue.removeAll()
        writing = false
        reassembler.reset()
        cancelTimeout()
        helloTimeout?.cancel()
        helloTimeout = nil
        session = nil
        incomingOffer = nil
        senderCode = nil
        connectedName = nil
        ready = false
        peerHello = false
        ownKey = nil          // [v2] keys die with the connection
        peerPub = nil
        connectedID = nil
        connectingID = nil
        connectTimeoutItem?.cancel(); connectTimeoutItem = nil
        applyScanPolicy()
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        guard let service = peripheral.services?.first(where: { $0.uuid == GattClient.serviceUUID }) else { return }
        peripheral.discoverCharacteristics([GattClient.writeUUID, GattClient.notifyUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        for ch in service.characteristics ?? [] {
            if ch.uuid == GattClient.writeUUID { writeChar = ch }
            if ch.uuid == GattClient.notifyUUID { notifyChar = ch }
        }
        guard writeChar != nil, let notify = notifyChar else { return }
        addLog("Subscribing to notifications...")
        peripheral.setNotifyValue(true, for: notify)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == GattClient.notifyUUID, characteristic.isNotifying else { return }
        addLog("Subscribed. Sending HELLO.")
        ready = true
        sendHello()
        helloTimeout?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, self.connected != nil, !self.peerHello else { return }
            self.addLog("No answer to HELLO within 17 s. Disconnecting.")
            self.cancelEverything(notifyPhone: false)
        }
        helloTimeout = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 17, execute: item)
        startHeartbeat()
    }

    // MARK: BLE Actions & Timeouts

    func offerFiles(_ urls: [URL]) {
        guard canOffer, session == nil, linkJob == nil, let own = ownKey, let pub = peerPub else {
            addLog("Not ready to send (no phone connected, or a transfer is running)")
            NSSound.beep()
            return
        }
        guard !urls.isEmpty else { return }
        guard urls.count <= GattClient.maxFiles else {
            rejectSelection("You can send up to \(GattClient.maxFiles) files at a time (you chose \(urls.count)).")
            return
        }

        var files: [OfferFile] = []
        for url in urls {
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else {
                rejectSelection("\"\(url.lastPathComponent)\" is not a regular file. Folders are not supported.")
                return
            }
            let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
            let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
            guard size > 0 else {
                rejectSelection("\"\(url.lastPathComponent)\" is empty or unreadable.")
                return
            }
            files.append(OfferFile(name: String(url.lastPathComponent.prefix(GattClient.maxNameLength)), size: size))
        }

        let id = GattClient.newSessionID()
        let keys: AirBridgeCrypto.SessionKeys
        do {
            keys = try AirBridgeCrypto.deriveSession(sessionId: id, own: own, peerPublic: pub, weAreMac: true)
        } catch {
            addLog("Key derivation failed: \(error)")
            return
        }

        offeredURLs = urls
        session = Session(id: id, weAreSender: true, files: files, keys: keys)
        senderCode = keys.code
        refreshVPNWarning()
        armTimeout(sessionID: id, seconds: GattClient.offerTimeout, weAreSender: true)
        let total = files.reduce(Int64(0)) { $0 + $1.size }
        addLog("TX OFFER: \(files.count) file(s), \(sizeText(total)), code \(keys.code). Waiting 30s...")
        let list: [[String: Any]] = files.map { ["n": $0.name, "s": $0.size] }
        sendJSON(["t": "offer", "session_id": id, "files": list])
    }

    private func rejectSelection(_ text: String) {
        addLog(text)
        NSSound.beep()
        DispatchQueue.main.async {
            NSApp.activate(ignoringOtherApps: true)
            let alert = NSAlert()
            alert.messageText = "Can't send this"
            alert.informativeText = text
            alert.addButton(withTitle: "OK")
            alert.runModal()
        }
    }

    func respond(accept: Bool) {
        guard let offer = incomingOffer, let s = session, s.id == offer.id, !s.weAreSender else { return }
        cancelTimeout()
        session = nil
        incomingOffer = nil

        if accept && !canWriteToDownloads() {
            addLog("Can't save into Downloads. Allow it in System Settings > Privacy & Security > Files & Folders, then ask the phone to send again.")
            sendJSON(["t": "reject", "session_id": s.id, "reason": "cannot_save"])
            return
        }

        if accept {
            sendJSON(["t": "accept", "session_id": s.id])
            addLog("ACCEPTED \"\(s.fileName)\". Waiting for Hotspot credentials...")
            linkJob = FileTransferClient.Job(sessionID: s.id, weAreSender: false,
                                             files: s.files, sources: [], keys: s.keys)
            armLinkTimeout()
        } else {
            sendJSON(["t": "reject", "session_id": s.id, "reason": "declined"])
            addLog("DECLINED \"\(s.fileName)\"")
        }
    }
    
    /// The user cancelled an offer THIS Mac made, before the phone answered.
    func cancelOffer() {
        guard let s = session, s.weAreSender else { return }
        cancelTimeout()
        session = nil
        senderCode = nil
        offeredURLs = []
        sendJSON(["t": "reject", "session_id": s.id, "reason": "cancelled"])
        addLog("You cancelled the offer \"\(s.fileName)\"")
    }

    private func armTimeout(sessionID: String, seconds: Double, weAreSender: Bool) {
        cancelTimeout()
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, let s = self.session, s.id == sessionID else { return }
            self.session = nil
            if weAreSender {
                self.senderCode = nil
                self.sendJSON(["t": "reject", "session_id": sessionID, "reason": "timeout"])
            } else {
                self.incomingOffer = nil
            }
            self.addLog(weAreSender ? "Offer timed out (Sender)" : "Offer expired (Receiver)")
        }
        timeoutItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: item)
    }

    private func cancelTimeout() {
        timeoutItem?.cancel()
        timeoutItem = nil
    }

    // MARK: BLE Sending

    func sendHello() {
        guard let key = ownKey else { return }
        sendJSON([
            "t": "hello",
            "device_id": deviceID,
            "name": Host.current().localizedName ?? "Mac",
            "platform": "macos",
            "pub": key.publicBytes.base64EncodedString()
        ])
    }

    private func sendError(_ sessionID: String, code: String, msg: String) {
        sendJSON(["t": "error", "session_id": sessionID, "code": code, "msg": msg])
    }

    private func sendJSON(_ object: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: object) else { return }
        send(data)
    }

    private func send(_ message: Data) {
        guard let peripheral = connected, writeChar != nil else { return }
        let allowed = peripheral.maximumWriteValueLength(for: .withResponse)
        let maxPayload = GattClient.forceSmallChunks ? 18 : max(allowed - 2, 1)
        let chunks = makeChunks(message, msgId: nextMsgId, maxPayload: maxPayload)
        nextMsgId &+= 1
        writeQueue.append(contentsOf: chunks)
        if !writing { pumpWrites() }
    }

    private func pumpWrites() {
        guard let peripheral = connected, let ch = writeChar, !writeQueue.isEmpty else {
            writing = false
            return
        }
        writing = true
        peripheral.writeValue(writeQueue[0], for: ch, type: .withResponse)
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        if pingPending {
           pingPending = false
           pingTimeout?.cancel(); pingTimeout = nil
           if let error = error { connectionLost("write failed: \(error.localizedDescription)") }
           return
       }
        if error != nil { writeQueue.removeAll(); writing = false; return }
        if !writeQueue.isEmpty { writeQueue.removeFirst() }
        pumpWrites()
    }

    // MARK: BLE Receiving

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard characteristic.uuid == GattClient.notifyUUID, let value = characteristic.value else { return }
        guard let (data, chunkCount) = reassembler.feed(value) else { return }
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }

        switch object["t"] as? String {
        case "hello":   handleHello(object, size: data.count, chunkCount: chunkCount)
        case "offer":   handleOffer(object)
        case "accept":  handleAccept(object)
        case "reject":  handleReject(object)
        case "error":   handleError(object)
        case "hotspot": handleHotspot(object) // This triggers the Wi-Fi handoff
        case "clip":    handleClip(object) 
        default: break
        }
    }

    private func handleHello(_ object: [String: Any], size: Int, chunkCount: Int) {
        

        // 2. The public key must be a valid P-256 point (section 9.2).
        guard let b64 = object["pub"] as? String,
              let pub = Data(base64Encoded: b64),
              AirBridgeCrypto.isValidPublicKey(pub) else {
            addLog("RX HELLO with an invalid public key. Disconnecting.")
            sendError("", code: "BAD_STATE", msg: "Invalid public key")
            disconnectSoon()
            return
        }

        // 3. The peer's key is fixed for the whole connection (section 9.2).
        if let existing = peerPub {
            if existing != pub {
                addLog("RX HELLO with a DIFFERENT key on the same connection. Disconnecting.")
                sendError("", code: "BAD_STATE", msg: "Public key changed")
                disconnectSoon()
            }
            return
        }

        let name = object["name"] as? String ?? "?"
        peerName = name
        peerPub = pub
        peerHello = true
        helloTimeout?.cancel()
        helloTimeout = nil
        addLog("RX HELLO from \(name)")
    }

    private func handleOffer(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""

        guard peerHello, let own = ownKey, let pub = peerPub else {
            sendError(sid, code: "BAD_STATE", msg: "Send HELLO first")
            return
        }
        guard session == nil else {
            addLog("RX OFFER while a session is active, answering BUSY")
            sendError(sid, code: "BUSY", msg: "A session is already active")
            return
        }
        guard isValidSessionID(sid) else {
            sendError(sid, code: "BAD_SESSION", msg: "session_id must be 32 lowercase hex characters")
            return
        }
        guard let files = GattClient.parseOfferFiles(object) else {
            sendError(sid, code: "BAD_OFFER", msg: "An offer must list 1 to \(GattClient.maxFiles) files, each with a name and a size")
            return
        }

        let keys: AirBridgeCrypto.SessionKeys
        do {
            keys = try AirBridgeCrypto.deriveSession(sessionId: sid, own: own, peerPublic: pub, weAreMac: true)
        } catch {
            addLog("Key derivation failed: \(error)")
            sendError(sid, code: "BAD_SESSION", msg: "Key derivation failed")
            return
        }

        session = Session(id: sid, weAreSender: false, files: files, keys: keys)
        armTimeout(sessionID: sid, seconds: GattClient.receiverExpiry, weAreSender: false)
        incomingOffer = IncomingOffer(id: sid, peerName: peerName, files: files, code: keys.code)
        refreshVPNWarning()
        addLog("RX OFFER: \(files.count) file(s), code \(keys.code)")
    }

    private static func parseOfferFiles(_ object: [String: Any]) -> [OfferFile]? {
        guard let list = object["files"] as? [[String: Any]],
              (1...maxFiles).contains(list.count) else { return nil }
        var out: [OfferFile] = []
        for f in list {
            guard let name = f["n"] as? String, !name.isEmpty,
                  let size = (f["s"] as? NSNumber)?.int64Value,
                  size >= 0, size <= maxFileSize else { return nil }
            out.append(OfferFile(name: String(name.prefix(120)), size: size))
        }
        return out
    }

    private func armLinkTimeout() {
        linkTimeoutItem?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, self.linkJob != nil else { return }
            self.clearLink()
            self.addLog("The phone did not send Wi-Fi details within 45 s. Cancelled.")
        }
        linkTimeoutItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 45, execute: item)
    }

    private func cancelLinkTimeout() {
        linkTimeoutItem?.cancel()
        linkTimeoutItem = nil
    }

    private func handleAccept(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        guard let s = session, s.weAreSender, s.id == sid else { return }
        cancelTimeout()
        session = nil
        senderCode = nil
        linkJob = FileTransferClient.Job(sessionID: sid, weAreSender: true,
                                         files: s.files, sources: offeredURLs, keys: s.keys)
        armLinkTimeout()
        addLog("ACCEPTED. Phone is setting up SoftAP...")
    }

    private func handleReject(_ object: [String: Any]) {
        if !peerHello {
            addLog("The phone declined the connection")
            NSSound.beep()
            cancelEverything(notifyPhone: false)
            return
        }
        cancelTimeout()
        session = nil
        incomingOffer = nil
        senderCode = nil
        addLog("Offer Rejected or Cancelled")
    }

    private func handleError(_ object: [String: Any]) {
        if (object["code"] as? String) == "GOODBYE" {
            addLog("The phone stopped AirBridge. Disconnecting.")
            cancelEverything(notifyPhone: false)
            return
        }

        cancelTimeout()
        session = nil
        incomingOffer = nil
        addLog("RX ERROR: \(object["msg"] as? String ?? "Unknown")")
        cancelLinkTimeout()
        bumpEpoch()
        joiner.cancel()
        clearLink()
    }
    
    /// After a transfer: if scanning was switched off meanwhile (a requirement was lost), leave the phone too.
    private func leavePhoneIfScanningOff() {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { [weak self] in
            guard let self = self else { return }
            if !self.isScanning, self.connected != nil, !self.linkActive {
                self.cancelEverything(notifyPhone: true, resumeScanning: false)
            }
        }
    }

    // MARK: The BLE -> Wi-Fi Handoff

    private func handleHotspot(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        guard let job = linkJob, job.sessionID == sid else {
            addLog("Ignoring Wi-Fi details for an unknown session")
            return
        }
        cancelLinkTimeout()

        // [v2] The details are sealed with k_ctrl_p2m (section 9.6). If this fails, cancel the session.
        guard let sealed = object["sealed"] as? String else {
            addLog("The Wi-Fi details were not sealed. Cancelled.")
            sendError(sid, code: "BAD_SESSION", msg: "Missing sealed field")
            clearLink()
            return
        }
        let info: AirBridgeCrypto.HotspotInfo
        do {
            info = try AirBridgeCrypto.openHotspot(sealedBase64: sealed, sessionId: sid, key: job.keys.ctrlPhoneToMac)
        } catch {
            addLog("Could not decrypt the Wi-Fi details (wrong key or changed message). Cancelled.")
            sendError(sid, code: "BAD_SESSION", msg: "Could not decrypt hotspot message")
            clearLink()
            return
        }

        let ssid = info.ssid
        let password = info.password
        let hostFromPhone = info.host
        let port = info.port
        addLog("RX Wi-Fi details: \(ssid), port \(port)")      // the password is never logged

        guard !ssid.isEmpty, port > 0, port <= 65535 else {
            addLog("The Wi-Fi details are incomplete. Cancelled.")
            clearLink()
            return
        }
        
        linkStarted = true
        
        let allowed = (locationManager.authorizationStatus == .authorizedAlways)
        wifiBusy = true
        progress = 0
        progressText = ""

        let epoch = currentEpoch()

        joiner.join(ssid: ssid, password: password, locationAllowed: allowed) { [weak self] joined, _ in
            guard let self = self else { return }
            DispatchQueue.main.async { self.wifiBusy = false }

            // Disconnect was pressed while joining: do not start a transfer, go back to the normal Wi-Fi.
            guard self.currentEpoch() == epoch else {
                self.addLog("Cancelled while joining the phone's Wi-Fi")
                if joined { DispatchQueue.main.async { self.onPhoneWiFi = true }; self.scheduleRestore() }
                return
            }
            
            guard joined else {
                self.addLog("WIFI: could not join, transfer cancelled")
                self.clearLink()
                return
            }
            
            self.addLog("TUNNELS at join: \(self.tunnelInterfaces().joined(separator: " "))")
            
            DispatchQueue.main.async { self.onPhoneWiFi = true }

            // Wi-Fi Direct sends the phone's address. The fallback hotspot does not: use the gateway.
            var host = hostFromPhone
            if host.isEmpty { host = self.joiner.gatewayAddress() ?? "" }
            guard !host.isEmpty else {
                self.addLog("Could not work out the phone's address, transfer cancelled")
                self.clearLink()
                self.restoreWiFi()
                return
            }

            self.addLog("TRANSFER: connecting to \(host):\(port)")
            let monitor = Timer(timeInterval: 2, repeats: true) { [weak self] t in
                guard let self = self, self.linkActive,
                      let i = CWWiFiClient.shared().interface() else { t.invalidate(); return }
                self.addLog("TUNNELS: \(self.tunnelInterfaces().joined(separator: " "))")
                self.addLog("LINK: \(i.transmitRate()) Mbit/s, rssi \(i.rssiValue()) dBm, ch \(i.wlanChannel()?.channelNumber ?? 0), \(i.wlanChannel()?.channelBand.rawValue ?? 0)")
            }
            RunLoop.main.add(monitor, forMode: .common)
            self.transfer.run(host: host, port: UInt16(port), job: job) { [weak self] ok, message in
                guard let self = self else { return }
                self.addLog(ok ? "TRANSFER OK: \(message)" : "TRANSFER FAILED: \(message)")
                self.clearLink()
                self.leavePhoneIfScanningOff()
                // Give the phone a moment to shut its network down, then go back to the normal Wi-Fi.
                self.scheduleRestore()
            }
        }
    }
    
    // MARK: Clipboard text (over Bluetooth, sealed like the Wi-Fi details)

    /// Returns nil on success, otherwise a short message for the user.
    func sendClipboardText(_ text: String) -> String? {
        guard ready, peerHello, let own = ownKey, let pub = peerPub else {
            return "No phone is connected. Connect to your phone in AirBridge first."
        }
        let bytes = Data(text.utf8)
        guard !bytes.isEmpty else { return "No text selected." }
        guard bytes.count <= GattClient.maxClipBytes else {
            return "That text is too long (limit \(GattClient.maxClipBytes) bytes)."
        }
        do {
            let id = GattClient.newSessionID()
            let keys = try AirBridgeCrypto.deriveSession(sessionId: id, own: own, peerPublic: pub, weAreMac: true)
            let aad = try AirBridgeCrypto.hexToData(id) + Data("clip".utf8)
            let sealed = try AirBridgeCrypto.sealMessage(key: keys.ctrlPhoneToMac, aad: aad, plaintext: bytes)
            sendJSON(["t": "clip", "id": id, "sealed": sealed.base64EncodedString()])
            addLog("TX clipboard text (\(bytes.count) bytes)")      // the text itself is never logged
            NSSound(named: "Tink")?.play()
            return nil
        } catch {
            return "Could not send: \(error)"
        }
    }

    private func handleClip(_ object: [String: Any]) {
        guard peerHello, let own = ownKey, let pub = peerPub,
              let id = object["id"] as? String, isValidSessionID(id),
              let b64 = object["sealed"] as? String, let sealed = Data(base64Encoded: b64) else { return }
        do {
            let keys = try AirBridgeCrypto.deriveSession(sessionId: id, own: own, peerPublic: pub, weAreMac: true)
            let aad = try AirBridgeCrypto.hexToData(id) + Data("clip".utf8)
            let plain = try AirBridgeCrypto.openMessage(key: keys.ctrlPhoneToMac, aad: aad, sealed: sealed)
            guard let text = String(data: plain, encoding: .utf8), !text.isEmpty else { return }
            DispatchQueue.main.async {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(text, forType: .string)
                NSSound(named: "Pop")?.play()
            }
            addLog("RX clipboard text (\(plain.count) bytes) copied")
        } catch {
            addLog("RX clipboard text could not be decrypted. Ignored.")
        }
    }

    func restoreWiFi() {
        onPhoneWiFi = false
        transfer.cancel()
        wifiBusy = true
        joiner.restore { [weak self] _ in DispatchQueue.main.async { self?.wifiBusy = false } }
    }

    private func canWriteToDownloads() -> Bool {
        guard let dir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first else { return false }
        let probe = dir.appendingPathComponent(".airbridge-probe-\(UUID().uuidString)")
        guard FileManager.default.createFile(atPath: probe.path, contents: Data()) else { return false }
        try? FileManager.default.removeItem(at: probe)
        return true
    }
    
    //helper by new files
    var canOffer: Bool { ready && peerHello && !linkActive && senderCode == nil && incomingOffer == nil }

    /// What the menu and the list show: discovered phones, plus the connected one even if it stopped advertising.
    var menuDevices: [Phone] {
        var list = phones
        if let id = connectedID, !list.contains(where: { $0.id == id }) {
            list.append(Phone(id: id, name: connectedName ?? "Phone", rssi: 0))
        }
        return list.sorted {
            if ($0.id == connectedID) != ($1.id == connectedID) { return $0.id == connectedID }
            return $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending
        }
    }

    /// A file chosen in Finder. The app checks everything again; the extension is not trusted.
    func offerFromFinder(_ urls: [URL]) { offerFiles(urls) }

    func prepareToQuit() {
        transfer.cancel()
        if let p = connected { central.cancelPeripheralConnection(p) }
    }
    
    /// Every utun interface with its address family, e.g. "utun4(v4,up)".
    private func tunnelInterfaces() -> [String] {
        var result: [String] = []
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return result }
        defer { freeifaddrs(list) }
        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let entry = cursor {
            let ifa = entry.pointee
            let name = String(cString: ifa.ifa_name)
            if name.hasPrefix("utun"), let addr = ifa.ifa_addr {
                let family: String
                switch Int32(addr.pointee.sa_family) {
                case AF_INET: family = "v4"
                case AF_INET6: family = "v6"
                default: family = "other"
                }
                let up = (ifa.ifa_flags & UInt32(IFF_UP)) != 0 ? ",up" : ""
                result.append("\(name)(\(family)\(up))")
            }
            cursor = ifa.ifa_next
        }
        return result
    }
    
    /// Checks for a running VPN app and sets the text the offer panel shows. Call when an offer starts.
    func refreshVPNWarning() {
        let apps = vpnAppsRunning()
        vpnWarning = apps.isEmpty
            ? nil
            : "\(apps.joined(separator: ", ")) is running and may interrupt the transfer. Turn it off first."
    }

    /// Running apps whose name suggests a VPN, e.g. "Cloudflare WARP".
    private func vpnAppsRunning() -> [String] {
        NSWorkspace.shared.runningApplications
            .compactMap { $0.localizedName }
            .filter {
                let n = $0.lowercased()
                return n.contains("warp") || n.contains("cloudflare") || n.contains("vpn")
            }
    }

    
}

extension GattClient: CWEventDelegate {
    func powerStateDidChange(forWiFiInterfaceWithName interfaceName: String) {
        DispatchQueue.main.async { self.checkRequirementsStillMet() }
    }
}

// MARK: - UI

struct ContentView: View {
    @ObservedObject private var client = GattClient.shared
    @AppStorage("show_log") private var showLog = true

    private func pickFiles() -> [URL] {
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.message = "Choose up to \(GattClient.maxFiles) files"
        return panel.runModal() == .OK ? panel.urls : []
    }

    private var scanBinding: Binding<Bool> {
        Binding(get: { client.isScanning }, set: { client.setScanning($0) })
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("AirBridge")
                .font(.system(size: 28, weight: .bold))
                .foregroundStyle(Theme.text)

            statusCard
            sendSection
            if client.linkActive { transferCard }
            devicesCard
            logSection
        }
        .padding(24)
        .frame(minWidth: 560, maxWidth: .infinity, minHeight: 620, maxHeight: .infinity, alignment: .top)
        .background(Theme.bg)
    }

    // ---------------------------------------------------------------- status + switch

    private var statusColor: Color {
        if client.linkActive { return Theme.accent }
        if client.connectedID != nil { return Theme.green }
        if client.connectingID != nil { return Theme.amber }
        return client.isScanning ? Theme.accent : Theme.grey
    }

    private var statusTitle: String {
        if client.linkActive { return "Transferring" }
        if client.connectedName != nil { return client.peerHello ? "Connected" : "Waiting for the phone to accept..." }
        if client.connectingID != nil { return "Connecting..." }
        return client.isScanning ? "Looking for phones..." : "Scanning is off"
    }

    private var statusSubtitle: String {
        if let name = client.connectedName { return name }
        if !client.isScanning { return "Turn on to let this Mac find your phone" }
        return client.stateText
    }

    /// Tap anywhere on the card, or use the switch.
    private var statusCard: some View {
        HStack(spacing: 14) {
            Circle().fill(statusColor).frame(width: 14, height: 14)
            VStack(alignment: .leading, spacing: 3) {
                Text(statusTitle)
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(Theme.text)
                Text(statusSubtitle)
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.muted)
            }
            Spacer()
            Toggle("", isOn: scanBinding)
                .labelsHidden()
                .toggleStyle(.switch)
                .controlSize(.large)
                .tint(Theme.accent)
                .disabled(client.linkActive)
        }
        .padding(20)
        .background(RoundedRectangle(cornerRadius: 18).fill(client.isScanning ? Theme.cardOn : Theme.card))
        .overlay(
            RoundedRectangle(cornerRadius: 18)
                .stroke(client.isScanning ? statusColor : Theme.stroke, lineWidth: 1.5)
        )
        .contentShape(RoundedRectangle(cornerRadius: 18))
        .onTapGesture {
            if !client.linkActive { client.setScanning(!client.isScanning) }
        }
    }

    // ---------------------------------------------------------------- send

    @ViewBuilder private var sendSection: some View {
        if client.connectedID != nil {
            Button("Send files to \(client.connectedName ?? "the phone")") {
                let urls = pickFiles()
                if !urls.isEmpty { client.offerFiles(urls) }
            }
            .buttonStyle(.pill(.secondary))
            .disabled(!client.canOffer)
        }
    }

    // ---------------------------------------------------------------- transfer (from "accepted" until it ends)

    private var transferCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            sectionLabel("TRANSFER IN PROGRESS").foregroundStyle(Theme.accent)

            if client.progressText.isEmpty {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text("Setting up the connection...")
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.muted)
                }
                ProgressView().progressViewStyle(.linear).tint(Theme.accent)
            } else {
                ProgressView(value: client.progress).progressViewStyle(.linear).tint(Theme.accent)
                Text(client.progressText)
                    .font(.system(size: 12, design: .monospaced))
                    .foregroundStyle(Theme.muted)
            }

            Button("Cancel transfer") { client.cancelTransfer() }
                .buttonStyle(.pill(.danger))
                .padding(.top, 4)
        }
        .card()
    }

    // ---------------------------------------------------------------- phones

    private var devicesCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            sectionLabel("PHONES")
            if client.menuDevices.isEmpty {
                Text(client.isScanning ? "No phones found yet" : "Turn scanning on to find phones")
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.muted)
            } else {
                ForEach(client.menuDevices) { phone in DeviceRow(device: phone, client: client) }
            }
        }
        .card()
    }

    // ---------------------------------------------------------------- debug log

    @ViewBuilder private var logSection: some View {
        if DebugLog.enabled {
            VStack(alignment: .leading, spacing: 10) {
                HStack {
                    sectionLabel("DEBUG LOG")
                    Spacer()
                    Toggle("", isOn: $showLog)
                        .labelsHidden()
                        .toggleStyle(.switch)
                        .controlSize(.small)
                        .tint(Theme.accent)
                }
                if showLog {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 3) {
                            ForEach(Array(client.log.enumerated()), id: \.offset) { _, line in
                                Text(line)
                                    .font(.system(size: 11, design: .monospaced))
                                    .foregroundStyle(Theme.muted)
                                    .textSelection(.enabled)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(12)
                    }
                    .frame(minHeight: 120, maxHeight: .infinity)
                    .background(RoundedRectangle(cornerRadius: 14).fill(Theme.card))
                    .overlay(RoundedRectangle(cornerRadius: 14).stroke(Theme.stroke, lineWidth: 1))
                }
            }
        }
    }

    private func sectionLabel(_ text: String) -> Text {
        Text(text).font(.system(size: 11, weight: .bold)).tracking(1.2).foregroundColor(Theme.muted)
    }
}
