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
    
    //MARK: - Cancellation
    private let stateLock = NSLock()
    private var generation = 0
    private var currentProcess: Process?

    /// Call from any thread. Stops a join in progress as soon as possible.
    func cancel() {
        stateLock.lock()
        generation += 1
        let p = currentProcess
        stateLock.unlock()
        p?.terminate()                       // kills a running networksetup
    }

    private func currentGeneration() -> Int {
        stateLock.lock(); defer { stateLock.unlock() }
        return generation
    }
    private func isCancelled(_ g: Int) -> Bool { currentGeneration() != g }

    // MARK: - Join

    /// `locationAllowed`: pass true if Location permission has been granted to this app.
    /// Without it macOS hides network names from the app and joining is unreliable.
    func join(ssid: String, password: String, locationAllowed: Bool,
              completion: @escaping (_ success: Bool, _ ipAddress: String?) -> Void) {
        let gen = currentGeneration()
        queue.async {
            let result = self.joinBlocking(ssid: ssid, password: password,
                                           locationAllowed: locationAllowed, gen: gen)
            completion(result.0, result.1)
        }
    }

    private func joinBlocking(ssid: String, password: String, locationAllowed: Bool, gen: Int) -> (Bool, String?) {
        if isCancelled(gen) { return (false, nil) }

        let status = CLLocationManager().authorizationStatus
        onLog("WIFI: location status = \(status.rawValue)")
        guard let iface = CWWiFiClient.shared().interface() else {
            onLog("WIFI: no Wi-Fi interface found on this Mac"); return (false, nil)
        }
        guard iface.powerOn() else {
            onLog("WIFI: Wi-Fi is switched off on this Mac"); return (false, nil)
        }
        let ifname = iface.interfaceName ?? "en0"
        if !locationAllowed {
            onLog("WIFI: WARNING, Location is not allowed for this app. macOS hides network names, so scanning and joining may fail.")
        }

        previousSSID = iface.ssid()
        previousIP = ipv4Address(of: ifname)
        onLog("WIFI: current network: \(previousSSID ?? "unknown"), IP \(previousIP ?? "none")")

        var joined = joinWithCoreWLAN(iface, ssid: ssid, password: password, gen: gen)

        if !joined && useNetworksetupFallback && !isCancelled(gen) {
            onLog("WIFI: CoreWLAN failed, trying networksetup instead...")
            let attempts = 3
            for attempt in 1...attempts {
                if isCancelled(gen) { break }
                onLog("WIFI: joining \"\(ssid)\" with networksetup (attempt \(attempt) of \(attempts))...")
                if joinWithNetworksetup(interface: ifname, ssid: ssid, password: password, gen: gen) {
                    joined = true
                    break
                }
                if attempt < attempts && !sleepUnlessCancelled(2, gen) { break }
            }
        }

        if isCancelled(gen) {
            onLog("WIFI: join cancelled")
            // Only touch the radio if we actually ended up on the phone's network.
            if joined { _ = restoreBlocking() }
            return (false, nil)
        }

        guard joined else {
            onLog("WIFI: could not join. Putting the Mac back on its normal Wi-Fi.")
            _ = restoreBlocking()
            return (false, nil)
        }

        onLog("WIFI: associated, waiting for an IP address...")
        guard let ip = waitForIP(ifname, timeout: 15, notEqualTo: previousIP, gen: gen) else {
            if isCancelled(gen) {
                onLog("WIFI: join cancelled")
            } else {
                onLog("WIFI: no new IP address after 15 s. Putting the Mac back on its normal Wi-Fi.")
            }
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

    /// Sleeps in small steps. Returns false if cancelled.
    private func sleepUnlessCancelled(_ seconds: TimeInterval, _ gen: Int) -> Bool {
        let end = Date().addingTimeInterval(seconds)
        while Date() < end {
            if isCancelled(gen) { return false }
            Thread.sleep(forTimeInterval: 0.1)
        }
        return !isCancelled(gen)
    }

    private func findNetwork(_ iface: CWInterface, ssid: String, timeout: TimeInterval, gen: Int) -> CWNetwork? {
        if let cached = iface.cachedScanResults()?.first(where: { $0.ssid == ssid }) { return cached }
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if isCancelled(gen) { return nil }
            do {
                let found = try iface.scanForNetworks(withSSID: ssid.data(using: .utf8))
                if let match = found.first(where: { $0.ssid == ssid }) ?? found.first { return match }
            } catch {
                onLog("WIFI: scan error: \(describe(error))")
            }
            if !sleepUnlessCancelled(0.3, gen) { return nil }
        } while Date() < deadline
        return nil
    }

    private func joinWithCoreWLAN(_ iface: CWInterface, ssid: String, password: String, gen: Int) -> Bool {
        onLog("WIFI: looking for \"\(ssid)\" with a scan...")
        guard var network = findNetwork(iface, ssid: ssid, timeout: 15, gen: gen) else {
            if !isCancelled(gen) { onLog("WIFI: \"\(ssid)\" was not found within 15 s") }
            return false
        }
        onLog("WIFI: found it (channel \(network.wlanChannel?.channelNumber ?? 0), signal \(network.rssiValue) dBm)")

        for attempt in 1...2 {
            if isCancelled(gen) { return false }
            do {
                onLog("WIFI: CoreWLAN join (attempt \(attempt) of 2)...")
                try iface.associate(to: network, password: password.isEmpty ? nil : password)
                return true
            } catch {
                onLog("WIFI: CoreWLAN attempt \(attempt) failed: \(describe(error))")
                if !sleepUnlessCancelled(2, gen) { return false }
                if let fresh = findNetwork(iface, ssid: ssid, timeout: 6, gen: gen) { network = fresh }
            }
        }
        return false
    }

    private func joinWithNetworksetup(interface: String, ssid: String, password: String, gen: Int) -> Bool {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/sbin/networksetup")
        process.arguments = ["-setairportnetwork", interface, ssid, password]
        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = pipe

        stateLock.lock()
        if generation != gen { stateLock.unlock(); return false }   // cancelled just now
        do {
            try process.run()
        } catch {
            stateLock.unlock()
            onLog("WIFI: could not run networksetup: \(error.localizedDescription)")
            return false
        }
        currentProcess = process
        stateLock.unlock()

        process.waitUntilExit()

        stateLock.lock(); currentProcess = nil; stateLock.unlock()
        if isCancelled(gen) { return false }

        let output = String(data: pipe.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        onLog("WIFI: networksetup says: \(output.isEmpty ? "(nothing, usually means success)" : output)")
        let lower = output.lowercased()
        return !(lower.contains("failed") || lower.contains("error") || lower.contains("could not"))
    }

    private func waitForIP(_ ifname: String, timeout: TimeInterval, notEqualTo old: String?, gen: Int? = nil) -> String? {
        let deadline = Date().addingTimeInterval(timeout)
        while Date() < deadline {
            if let g = gen, isCancelled(g) { return nil }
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
