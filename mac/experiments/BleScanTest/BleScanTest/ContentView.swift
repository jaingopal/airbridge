import SwiftUI
import Combine
import CoreBluetooth

// Test-only: scans for devices advertising the AirBridge service UUID (the phone).
final class PhoneScanner: NSObject, ObservableObject, CBCentralManagerDelegate {

    // Must match PROTOCOL.md and the Android app exactly.
    static let serviceUUID = CBUUID(string: "2404E667-EF4A-494D-9C62-45DE662E15DC")

    @Published var log: [String] = []
    @Published var isScanning = false
    @Published var stateText = "Bluetooth: starting..."

    private var central: CBCentralManager!
    private struct Seen {
        var name: String
        var lastLog: Date
    }
    // One entry per BLE identifier. A phone can show up under a NEW identifier when it
    // rotates its Bluetooth address, which looks like a second device.
    private var seen: [UUID: Seen] = [:]

    override init() {
        super.init()
        // Creating the manager triggers the Bluetooth permission prompt the first time.
        central = CBCentralManager(delegate: self, queue: nil)
    }

    private func addLog(_ text: String) {
        DispatchQueue.main.async { self.log.append(text) }
    }

    // MARK: CBCentralManagerDelegate

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:
            stateText = "Bluetooth: on"
        case .poweredOff:
            stateText = "Bluetooth: OFF. Turn it on in the menu bar or System Settings."
        case .unauthorized:
            stateText = "Bluetooth: NOT ALLOWED. System Settings > Privacy & Security > Bluetooth."
        case .unsupported:
            stateText = "Bluetooth LE is not supported on this Mac."
        case .resetting:
            stateText = "Bluetooth: resetting..."
        case .unknown:
            stateText = "Bluetooth: unknown state"
        @unknown default:
            stateText = "Bluetooth: unexpected state"
        }
        addLog(stateText)
        if central.state != .poweredOn { isScanning = false }
    }

    func centralManager(_ central: CBCentralManager,
                        didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any],
                        rssi RSSI: NSNumber) {
        // The same advertisement arrives many times a second. Log a device once when it is
        // first seen, again if its name changes, and otherwise only every 10 seconds.
        let now = Date()
        let shortID = String(peripheral.identifier.uuidString.prefix(8))

        // Prefer the name inside the advertisement. peripheral.name can be an old cached
        // name that macOS remembered from an earlier time.
        let advName = advertisementData[CBAdvertisementDataLocalNameKey] as? String

        if var entry = seen[peripheral.identifier] {
            var nameChanged = false
            if let advName = advName, advName != entry.name {
                entry.name = advName
                nameChanged = true
            }
            if nameChanged {
                addLog("Name updated: \(entry.name)   id=\(shortID)   signal=\(RSSI) dBm")
                entry.lastLog = now
            } else if now.timeIntervalSince(entry.lastLog) >= 10 {
                addLog("Still seeing: \(entry.name)   id=\(shortID)   signal=\(RSSI) dBm")
                entry.lastLog = now
            }
            seen[peripheral.identifier] = entry
        } else {
            let name = advName ?? peripheral.name ?? "(no name yet)"
            seen[peripheral.identifier] = Seen(name: name, lastLog: now)
            addLog("New phone: \(name)   id=\(shortID)   signal=\(RSSI) dBm")
        }
    }

    // MARK: Controls

    func start() {
        guard central.state == .poweredOn else {
            addLog("Can't scan: Bluetooth is not ready (\(stateText))")
            return
        }
        // Only report devices that advertise our service UUID.
        // AllowDuplicates makes macOS report every advertisement, so the signal
        // number keeps updating while you move the phone around.
        central.scanForPeripherals(
            withServices: [PhoneScanner.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
        seen.removeAll()
        isScanning = true
        addLog("Scanning for service \(PhoneScanner.serviceUUID.uuidString) ...")
    }

    func stop() {
        central.stopScan()
        isScanning = false
        addLog("Scan stopped")
    }
}

struct ContentView: View {
    @StateObject private var scanner = PhoneScanner()

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("BLE scan test").font(.title2)
            Text(scanner.stateText)

            HStack {
                Button("Start scanning") { scanner.start() }
                    .disabled(scanner.isScanning)
                Button("Stop") { scanner.stop() }
                    .disabled(!scanner.isScanning)
            }

            Divider()

            ScrollView {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(Array(scanner.log.enumerated()), id: \.offset) { _, line in
                        Text(line)
                            .font(.system(.body, design: .monospaced))
                            .textSelection(.enabled)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding()
        .frame(minWidth: 480, minHeight: 360)
    }
}
