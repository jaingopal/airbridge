//
//  WiFiJoiner.swift
//  AirBridge
//
//  Created by Gopal Jain on 19/10/26.
//


//
//  WiFiJoiner.swift
//  AirBridge
//
//  Created by Gopal Jain on 19/10/26.
//


import Foundation
import CoreWLAN
import CoreLocation

/// Joins and leaves a Wi-Fi network from code.
///
/// Join order:
///  1. networksetup (primary, this is the one that works reliably).
///     TEST ONLY: it takes the password as a command-line argument, so other processes on
///     this Mac can briefly see it.
///  2. CoreWLAN associate() (fallback).
///
/// Design rules:
///  - It never disconnects first. Joining moves the radio by itself, and disconnecting
///    first lets macOS auto-join its old network at the same moment, so the two collide.
///  - It waits for conditions (the network, an IP address) instead of sleeping for fixed times.
///  - If joining fails for any reason, it puts the Mac back on its normal Wi-Fi.
///
/// Call join() / restore() from any thread. Callbacks arrive on a background queue.
/// Remember: stop the phone's hotspot BEFORE restore(), because the phone's network is now a
/// saved network and macOS may happily auto-join it again while it is still in range.
final class WiFiJoiner {

    var onLog: (String) -> Void = { _ in }

    /// If networksetup fails, also try CoreWLAN's associate(). Set to false to skip it.
    /// (On the development Mac, CoreWLAN fails every time with "tmpErr" -3900, so it rarely helps.)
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
        let status = CLLocationManager().authorizationStatus
        onLog("WIFI: location status = \(status.rawValue)")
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

        // 1. PRIMARY: CoreWLAN. Scan for the network, then associate.
        var joined = joinWithCoreWLAN(iface, ssid: ssid, password: password)

        // 2. FALLBACK: networksetup (the tool System Settings also uses). It does its own scan.
        //    Retry a few times in case the access point is still starting up.
        if !joined && useNetworksetupFallback {
            onLog("WIFI: CoreWLAN failed, trying networksetup instead...")
            let networksetupAttempts = 3
            for attempt in 1...networksetupAttempts {
                onLog("WIFI: joining \"\(ssid)\" with networksetup (attempt \(attempt) of \(networksetupAttempts))...")
                if joinWithNetworksetup(interface: ifname, ssid: ssid, password: password) {
                    joined = true
                    break
                }
                if attempt < networksetupAttempts { Thread.sleep(forTimeInterval: 2) }
            }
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
        // A scan macOS did on its own may already know it. Free to check.
        if let cached = iface.cachedScanResults()?.first(where: { $0.ssid == ssid }) { return cached }

        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            do {
                let found = try iface.scanForNetworks(withSSID: ssid.data(using: .utf8))
                if let match = found.first(where: { $0.ssid == ssid }) ?? found.first { return match }
            } catch {
                onLog("WIFI: scan error: \(describe(error))")
            }
            Thread.sleep(forTimeInterval: 0.3)      // was 1.5; a scan already takes a few seconds
        } while Date() < deadline
        return nil
    }

    /// Fallback: scan for the network, then associate with CoreWLAN (2 attempts).
    private func joinWithCoreWLAN(_ iface: CWInterface, ssid: String, password: String) -> Bool {
        onLog("WIFI: looking for \"\(ssid)\" with a scan...")
        guard var network = findNetwork(iface, ssid: ssid, timeout: 15) else {
            onLog("WIFI: \"\(ssid)\" was not found within 15 s")
            return false
        }
        onLog("WIFI: found it (channel \(network.wlanChannel?.channelNumber ?? 0), signal \(network.rssiValue) dBm)")

        for attempt in 1...2 {
            do {
                onLog("WIFI: CoreWLAN join (attempt \(attempt) of 2)...")
                try iface.associate(to: network, password: password.isEmpty ? nil : password)
                return true
            } catch {
                onLog("WIFI: CoreWLAN attempt \(attempt) failed: \(describe(error))")
                Thread.sleep(forTimeInterval: 2)
                if let fresh = findNetwork(iface, ssid: ssid, timeout: 6) { network = fresh }
            }
        }
        return false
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
            Thread.sleep(forTimeInterval: 0.1)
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

    /// The default gateway of the current network. When the phone hosts the network, that IS the phone.
    /// Use it when the phone did not send a host address (LocalOnlyHotspot fallback).
    func gatewayAddress() -> String? {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/sbin/route")
        process.arguments = ["-n", "get", "default"]
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = Pipe()
        do {
            try process.run()
        } catch {
            return nil
        }
        process.waitUntilExit()
        let output = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
        for line in output.split(separator: "\n") {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed.hasPrefix("gateway:") {
                return trimmed.replacingOccurrences(of: "gateway:", with: "")
                    .trimmingCharacters(in: .whitespaces)
            }
        }
        return nil
    }

    /// Full error details, so a failure like "tmpErr" can actually be diagnosed.
    private func describe(_ error: Error) -> String {
        let ns = error as NSError
        return "\(ns.localizedDescription) [domain \(ns.domain), code \(ns.code)]"
    }
}
