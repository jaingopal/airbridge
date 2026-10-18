import SwiftUI
import Combine
import Network
import CoreWLANCoreWLAN
import CoreLocation

// Test-only helper: scan for a network by name, join it, then go back to the previous one.
final class WiFiTester: NSObject, ObservableObject, CLLocationManagerDelegate {
    @Published var log: [String] = []
    @Published var busy = false

    private let location = CLLocationManager()
    private var previousSSID: String?

    override init() {
        super.init()
        location.delegate = self
    }

    private func addLog(_ text: String) {
        DispatchQueue.main.async { self.log.append(text) }
    }

    private func describe(_ status: CLAuthorizationStatus) -> String {
        switch status {
        case .notDetermined: return "not asked yet"
        case .restricted: return "restricted"
        case .denied: return "DENIED (fix in System Settings > Privacy & Security > Location Services)"
        case .authorizedAlways, .authorizedWhenInUse: return "allowed"
        @unknown default: return "unknown"
        }
    }

    // MARK: Location (macOS hides network names from apps without it)

    func requestLocation() {
        location.requestWhenInUseAuthorization()
        addLog("Location: \(describe(location.authorizationStatus))")
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        addLog("Location changed: \(describe(manager.authorizationStatus))")
    }

    // MARK: Join

    func join(ssid: String, password: String) {
        guard let iface = CWWiFiClient.shared().interface() else {
            addLog("No Wi-Fi interface found")
            return
        }
        busy = true
        DispatchQueue.global().async {
            defer { DispatchQueue.main.async { self.busy = false } }

            // Remember where we are now, so we can go back later.
            self.previousSSID = iface.ssid()
            self.addLog("Current network: \(self.previousSSID ?? "unknown (is location allowed?)")")

            do {
                self.addLog("Scanning for \(ssid)...")
                let found = try iface.scanForNetworks(withSSID: ssid.data(using: .utf8))
                guard let network = found.first else {
                    self.addLog("Network not found. Is the phone's hotspot on and close by?")
                    return
                }
                self.addLog("Found it, joining...")
                try iface.associate(to: network, password: password)
                self.addLog("Joined \(ssid). Now connected to: \(iface.ssid() ?? "?")")
            } catch {
                self.addLog("Join failed: \(error.localizedDescription)")
            }
        }
    }

    // MARK: TCP test (connect to the phone, send text, print the reply)

    private var connection: NWConnection?

    func sendTCP(host: String, port: UInt16, message: String) {
        connection?.cancel()
        guard let nwPort = NWEndpoint.Port(rawValue: port) else { return }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: .tcp)
        connection = conn
        addLog("TCP: connecting to \(host):\(port)...")

        conn.stateUpdateHandler = { [weak self] state in
            guard let self = self else { return }
            switch state {
            case .ready:
                self.addLog("TCP: connected, sending \(message.utf8.count) bytes")
                conn.send(content: message.data(using: .utf8), completion: .contentProcessed { error in
                    if let error = error {
                        self.addLog("TCP: send failed: \(error)")
                        conn.cancel()
                        return
                    }
                    conn.receive(minimumIncompleteLength: 1, maximumLength: 4096) { data, _, _, error in
                        if let data = data, let reply = String(data: data, encoding: .utf8) {
                            self.addLog("TCP: reply: \(reply)")
                        } else if let error = error {
                            self.addLog("TCP: receive failed: \(error)")
                        }
                        conn.cancel()
                    }
                })
            case .waiting(let error):
                self.addLog("TCP: waiting (\(error)). Check the IP, and the Local Network permission.")
            case .failed(let error):
                self.addLog("TCP: failed: \(error)")
                conn.cancel()
            case .cancelled:
                self.addLog("TCP: closed")
            default:
                break
            }
        }
        conn.start(queue: .global())

        // Give up after 10 seconds if nothing happened.
        DispatchQueue.global().asyncAfter(deadline: .now() + 10) { [weak self] in
            if conn.state != .cancelled, self?.connection === conn, conn.state != .ready {
                self?.addLog("TCP: timed out")
                conn.cancel()
            }
        }
    }

    // MARK: Restore

    func restore() {
        guard let iface = CWWiFiClient.shared().interface() else {
            addLog("No Wi-Fi interface found")
            return
        }
        busy = true
        DispatchQueue.global().async {
            defer { DispatchQueue.main.async { self.busy = false } }

            // Attempt 1: join the previous network directly (works if macOS has its password saved).
            if let previous = self.previousSSID,
               let found = try? iface.scanForNetworks(withSSID: previous.data(using: .utf8)),
               let network = found.first {
                do {
                    try iface.associate(to: network, password: nil)
                    self.addLog("Back on \(previous)")
                    return
                } catch {
                    self.addLog("Direct rejoin failed (\(error.localizedDescription)). Trying power cycle...")
                }
            }

            // Attempt 2: turn Wi-Fi off and on, so macOS auto-joins a known network.
            do {
                try iface.setPower(false)
                try iface.setPower(true)
                self.addLog("Wi-Fi power-cycled. macOS should rejoin a saved network in a few seconds.")
            } catch {
                self.addLog("Power cycle failed: \(error.localizedDescription)")
            }
        }
    }
}

struct ContentView: View {
    @StateObject private var tester = WiFiTester()
    @State private var ssid = ""
    @State private var password = ""
    @State private var phoneIP = ""
    @State private var message = "hello from mac"
    private let tcpPort: UInt16 = 47800   // must match the Android test server

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Wi-Fi join test").font(.title2)

            Button("1. Allow location") { tester.requestLocation() }

            TextField("Network name (SSID)", text: $ssid)
            SecureField("Password", text: $password)

            HStack {
                Button("2. Join") { tester.join(ssid: ssid, password: password) }
                    .disabled(tester.busy || ssid.isEmpty)
                Button("3. Restore previous Wi-Fi") { tester.restore() }
                    .disabled(tester.busy)
            }

            Divider()

            Text("TCP test").font(.headline)
            TextField("Phone IP (the Wi-Fi gateway address)", text: $phoneIP)
            TextField("Message", text: $message)
            Button("4. Send over TCP (port \(String(tcpPort)))") {
                tester.sendTCP(host: phoneIP, port: tcpPort, message: message)
            }
            .disabled(phoneIP.isEmpty)

            Divider()

            ScrollView {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(Array(tester.log.enumerated()), id: \.offset) { _, line in
                        Text(line).font(.system(.body, design: .monospaced))
                            .textSelection(.enabled)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding()
        .frame(minWidth: 520, minHeight: 420)
    }
}
