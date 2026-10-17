import Foundation
import CoreWLAN

/// Joins and leaves a Wi-Fi network from code (CoreWLAN).
///
/// Design rules:
///  - It never disconnects first. associate() moves the radio by itself, and disconnecting
///    first lets macOS auto-join its old network at the same moment, so the two collide.
///  - It polls (scan, associate, wait for an IP) instead of sleeping for fixed times.
///  - If joining fails for any reason, it puts the Mac back on its normal Wi-Fi.
///
/// Call join() / restore() from any thread. Callbacks arrive on a background queue.
/// Remember: stop the phone's hotspot BEFORE restore(), because the phone's network is now a
/// saved network and macOS may happily auto-join it again while it is still in range.
final class WiFiJoiner {

    var onLog: (String) -> Void = { _ in }

    /// Experimental: if CoreWLAN keeps failing, try the command-line tool that System Settings
    /// also uses. TEST ONLY: the password is briefly visible to other processes on this Mac.
    var useNetworksetupFallback = true

    private let queue = DispatchQueue(label: "airbridge.wifi")
    private var previousSSID: String?
    private var previousIP: String?

    // MARK: - Join

    /// `locationAllowed`: pass true if Location permission has been granted to this app.
    /// Without it macOS hides network names from the app and joining is unreliable.
    func join(ssid: String,
              password: String,
              locationAllowed: Bool,
              completion: @escaping (_ success: Bool, _ ipAddress: String?) -> Void) {
        queue.async {
            let result = self.joinBlocking(ssid: ssid, password: password, locationAllowed: locationAllowed)
            completion(result.0, result.1)
        }
    }

    private func joinBlocking(ssid: String, password: String, locationAllowed: Bool) -> (Bool, String?) {
        guard let iface = CWWiFiClient.shared().interface() else {
            onLog("WIFI: no Wi-Fi interface found on this Mac")
            return (false, nil)
        }
        guard iface.powerOn() else {
            onLog("WIFI: Wi-Fi is switched off on this Mac")
            return (false, nil)
        }
        let ifname = iface.interfaceName ?? "en0"

        if !locationAllowed {
            onLog("WIFI: WARNING, Location is not allowed for this app. macOS hides network names, so scanning and joining may fail.")
        }

        // Remember where we are, so restore() can go back.
        previousSSID = iface.ssid()
        previousIP = ipv4Address(of: ifname)
        onLog("WIFI: current network: \(previousSSID ?? "unknown"), IP \(previousIP ?? "none")")

        // 1. Find the network. A brand-new access point can take a few seconds to appear.
        onLog("WIFI: looking for \"\(ssid)\"...")
        guard var network = findNetwork(iface, ssid: ssid, timeout: 20) else {
            onLog("WIFI: \"\(ssid)\" was not found within 20 s")
            return (false, nil)
        }
        onLog("WIFI: found it (channel \(network.wlanChannel?.channelNumber ?? 0), signal \(network.rssiValue) dBm)")

        // 2. Join, retrying a few times with a fresh scan result each time.
        var joined = false
        for attempt in 1...3 {
            do {
                onLog("WIFI: joining (attempt \(attempt) of 3)...")
                try iface.associate(to: network, password: password.isEmpty ? nil : password)
                joined = true
                break
            } catch {
                onLog("WIFI: attempt \(attempt) failed: \(describe(error))")
                Thread.sleep(forTimeInterval: 2)
                if let fresh = findNetwork(iface, ssid: ssid, timeout: 6) { network = fresh }
            }
        }

        if !joined && useNetworksetupFallback {
            onLog("WIFI: CoreWLAN failed, trying networksetup instead...")
            joined = joinWithNetworksetup(interface: ifname, ssid: ssid, password: password)
        }

        guard joined else {
            onLog("WIFI: could not join. Putting the Mac back on its normal Wi-Fi.")
            _ = restoreBlocking()
            return (false, nil)
        }

        // 3. Being associated is not enough: wait until DHCP has given us an address on the new network.
        onLog("WIFI: associated, waiting for an IP address...")
        guard let ip = waitForIP(ifname, timeout: 15, notEqualTo: previousIP) else {
            onLog("WIFI: no new IP address after 15 s. Putting the Mac back on its normal Wi-Fi.")
            _ = restoreBlocking()
            return (false, nil)
        }
        onLog("WIFI: joined \"\(ssid)\", Mac IP \(ip)")
        return (true, ip)
    }

    // MARK: - Restore

    func restore(completion: @escaping (_ success: Bool) -> Void) {
        queue.async { completion(self.restoreBlocking()) }
    }

    @discardableResult
    private func restoreBlocking() -> Bool {
        guard let iface = CWWiFiClient.shared().interface() else { return false }
        let ifname = iface.interfaceName ?? "en0"
        do {
            // Switching Wi-Fi off and on makes macOS auto-join its preferred network again.
            try iface.setPower(false)
            Thread.sleep(forTimeInterval: 0.5)
            try iface.setPower(true)
        } catch {
            onLog("WIFI: restore failed: \(describe(error))")
            return false
        }
        onLog("WIFI: Wi-Fi power-cycled, waiting for macOS to rejoin a saved network...")
        if let ip = waitForIP(ifname, timeout: 20, notEqualTo: nil) {
            onLog("WIFI: back online, IP \(ip), network \(iface.ssid() ?? "unknown")")
            return true
        }
        onLog("WIFI: no IP after 20 s. Pick your network in the Wi-Fi menu.")
        return false
    }

    // MARK: - Helpers

    /// Directed scan for one SSID, repeated until it shows up or the time runs out.
    private func findNetwork(_ iface: CWInterface, ssid: String, timeout: TimeInterval) -> CWNetwork? {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            do {
                let found = try iface.scanForNetworks(withSSID: ssid.data(using: .utf8))
                // If Location is denied the names come back empty, so fall back to the first hit.
                if let match = found.first(where: { $0.ssid == ssid }) ?? found.first { return match }
            } catch {
                onLog("WIFI: scan error: \(describe(error))")
            }
            Thread.sleep(forTimeInterval: 1.5)
        } while Date() < deadline
        return nil
    }

    private func joinWithNetworksetup(interface: String, ssid: String, password: String) -> Bool {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/sbin/networksetup")
        process.arguments = ["-setairportnetwork", interface, ssid, password]
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = pipe
        do {
            try process.run()
        } catch {
            onLog("WIFI: could not run networksetup: \(error.localizedDescription)")
            return false
        }
        process.waitUntilExit()
        let output = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        onLog("WIFI: networksetup says: \(output.isEmpty ? "(nothing, usually means success)" : output)")
        let lower = output.lowercased()
        return !(lower.contains("failed") || lower.contains("error") || lower.contains("could not"))
    }

    private func waitForIP(_ ifname: String, timeout: TimeInterval, notEqualTo old: String?) -> String? {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let ip = ipv4Address(of: ifname), ip != old, !ip.hasPrefix("169.254") { return ip }
            Thread.sleep(forTimeInterval: 0.5)
        }
        return nil
    }

    private func ipv4Address(of name: String) -> String? {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return nil }
        defer { freeifaddrs(list) }

        var cursor: UnsafeMutablePointer<ifaddrs>? = first
        while let entry = cursor {
            let ifa = entry.pointee
            if String(cString: ifa.ifa_name) == name,
               let addr = ifa.ifa_addr,
               addr.pointee.sa_family == UInt8(AF_INET) {
                var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count),
                               nil, 0, NI_NUMERICHOST) == 0 {
                    return String(cString: host)
                }
            }
            cursor = ifa.ifa_next
        }
        return nil
    }

    /// Full error details, so a failure like "tmpErr" can actually be diagnosed.
    private func describe(_ error: Error) -> String {
        let ns = error as NSError
        return "\(ns.localizedDescription) [domain \(ns.domain), code \(ns.code)]"
    }
}
