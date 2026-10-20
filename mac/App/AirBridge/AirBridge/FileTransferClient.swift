//
//  FileTransferClient.swift
//  AirBridge
//
//  Created by Gopal Jain on 19/10/26.
//


//
//  FileTransferClient.swift
//  AirBridge
//
//  Created by Gopal Jain on 19/10/26.
//


import Foundation
import Network
import CryptoKit

/// Moves ONE file over TCP, in either direction. ENCRYPTED (PROTOCOL.md v2, section 8).
///
/// The Mac is always the TCP client (the phone hosts the Wi-Fi network and listens).
/// Whether the Mac sends or receives depends on `Job.weAreSender`.
///
/// Frame format (must match FileTransfer.kt and PROTOCOL.md section 8):
///   [4 bytes length N, big-endian][N bytes = AES-256-GCM( [1 byte type][body] ) || 16-byte tag]
///   The 4 length bytes are the AAD. The nonce is a per-direction frame counter (never sent).
///   The Mac sends with k_data_m2p and receives with k_data_p2m.
///
///   0x01 AUTH    body = session_id as 16 raw bytes (the Mac sends first, the phone answers)
///   0x02 DATA    body = file bytes (up to 64 KiB)
///   0x03 END     body = total file size (8 bytes big-endian) || SHA-256 of the file (32 bytes)
///   0x04 RESULT  body = 1 byte: 0 ok, 1 size mismatch, 2 could not write, 3 hash mismatch
///   0x05 ABORT   body = optional UTF-8 reason
///
/// run() does its work on a background queue and calls `completion` once, on that queue.
final class FileTransferClient {

    struct Job {
        let sessionID: String
        let weAreSender: Bool
        let files: [OfferFile]      // names and sizes from the OFFER
        let sources: [URL]          // only when sending, same order as files
        let keys: AirBridgeCrypto.SessionKeys
        var totalSize: Int64 { files.reduce(0) { $0 + $1.size } }
    }

    var onLog: (String) -> Void = { _ in }
    /// (bytes done, total bytes, bytes per second), at most about 4 times a second.
    var onProgress: (_ done: Int64, _ total: Int64, _ bytesPerSecond: Double) -> Void = { _, _, _ in }

    private struct TransferError: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    private static let chunkSize = 64 * 1024
    private static let idleTimeout: TimeInterval = 20      // PROTOCOL.md section 10

    private let workQueue = DispatchQueue(label: "airbridge.transfer.work")
    private let netQueue = DispatchQueue(label: "airbridge.transfer.net")
    private var connection: NWConnection?

    /// One coder per connection (counters start at 0). Only used on `workQueue`.
    private var coder: AirBridgeCrypto.FrameCoder?
    
    private let lossLock = NSLock()
    private var _linkLost = false
    private var linkLost: Bool {
        get { lossLock.lock(); defer { lossLock.unlock() }; return _linkLost }
        set { lossLock.lock(); _linkLost = newValue; lossLock.unlock() }
    }
    private let sendLock = NSLock()

    private func markLinkLost(_ reason: String) {
        linkLost = true
        onLog("TRANSFER: the link to the phone was lost (\(reason))")
    }
    
    

    // MARK: - Public

    func run(host: String, port: UInt16, job: Job,
             completion: @escaping (_ success: Bool, _ message: String) -> Void) {
        workQueue.async {
            var ok = false
            var message = "Transfer failed"
            do {
                message = try self.runBlocking(host: host, port: port, job: job)
                ok = true
            } catch {
                message = error.localizedDescription
            }
            self.connection?.cancel()
            self.connection = nil
            self.coder = nil
            completion(ok, message)
        }
    }


    // MARK: - The transfer

    private func runBlocking(host: String, port: UInt16, job: Job) throws -> String {
        linkLost = false
        perfReset()
        let id = try sessionBytes(job.sessionID)

        // Mac sends with k_data_m2p, receives with k_data_p2m (section 8.2).
        coder = AirBridgeCrypto.FrameCoder(sendKey: job.keys.dataMacToPhone,
                                           recvKey: job.keys.dataPhoneToMac)

        try connect(host: host, port: port)

        // Handshake: we send AUTH first, then check the phone's. Both are encrypted frames,
        // so the phone proves it has the key as well.
        try sendFrame(.auth, id)
        let (type, body) = try receiveFrame()
        guard type == .auth, body == id else {
            throw TransferError(message: "The phone's session id does not match")
        }

        return job.weAreSender ? try sendFiles(job) : try receiveFiles(job)
    }

    // MARK: Mac SENDS

    private func sendFiles(_ job: Job) throws -> String {
        guard job.sources.count == job.files.count else {
            throw TransferError(message: "No files were selected on the Mac")
        }
        let meter = Meter(total: job.totalSize, report: onProgress)
        var sent: Int64 = 0

        for (index, file) in job.files.enumerated() {
            let handle: FileHandle
            do {
                handle = try FileHandle(forReadingFrom: job.sources[index])
            } catch {
                try? sendFrame(.abort, Data("could not read a file".utf8))
                throw TransferError(message: "Could not read \"\(file.name)\": \(error.localizedDescription)")
            }
            defer { try? handle.close() }

            var hasher = SHA256()
            var fileTotal: Int64 = 0
            while true {
                let chunk = try handle.read(upToCount: FileTransferClient.chunkSize) ?? Data()
                if chunk.isEmpty { break }
                hasher.update(data: chunk)
                try sendFrame(.data, chunk)
                fileTotal += Int64(chunk.count)
                sent += Int64(chunk.count)
                meter.update(sent)
                perfTick(bytes:sent)
            }
            guard fileTotal == file.size else {
                try? sendFrame(.abort, Data("file size changed".utf8))
                throw TransferError(message: "\"\(file.name)\" changed while sending: read \(fileTotal) bytes, expected \(file.size)")
            }
            // END = this file's size (8 bytes) || its SHA-256 (32 bytes)
            try sendFrame(.end, AirBridgeCrypto.endBody(size: UInt64(fileTotal), sha256: Data(hasher.finalize())))
        }
        let summary = meter.finish(sent)

        let (type, body) = try receiveFrame()
        guard type == .result, let code = body.first else {
            throw TransferError(message: "The phone sent no result")
        }
        switch code {
        case 0: return "Sent \(job.files.count) file(s): \(summary)"
        case 1: throw TransferError(message: "The phone's size check failed")
        case 3: throw TransferError(message: "The phone's integrity check (SHA-256) failed")
        default: throw TransferError(message: "The phone could not save a file")
        }
    }

    // MARK: Mac RECEIVES

    private func receiveFiles(_ job: Job) throws -> String {
        guard let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first else {
            throw TransferError(message: "Could not find the Downloads folder")
        }
        let meter = Meter(total: job.totalSize, report: onProgress)
        var received: Int64 = 0
        for file in job.files {
            received += try receiveOne(file, into: downloads, meter: meter, base: received)
        }
        try sendFrame(.result, Data([0]))
        return "Received \(job.files.count) file(s) into Downloads: \(meter.finish(received))"
    }

    /// DATA frames until END for ONE file. Checks size and SHA-256, then moves it into place.
    private func receiveOne(_ file: OfferFile, into downloads: URL, meter: Meter, base: Int64) throws -> Int64 {
        let finalURL = uniqueURL(in: downloads, name: sanitize(file.name))
        let partURL = finalURL.appendingPathExtension("airbridge-part")

        guard FileManager.default.createFile(atPath: partURL.path, contents: nil) else {
            try? sendFrame(.result, Data([2]))
            throw TransferError(message: "Could not create a file in Downloads (is access allowed?)")
        }
        let handle = try FileHandle(forWritingTo: partURL)
        var success = false
        defer {
            try? handle.close()
            if !success { try? FileManager.default.removeItem(at: partURL) }   // never keep a partial file
        }

        var hasher = SHA256()
        var got: Int64 = 0
        var endSize: Int64 = -1
        var endHash: Data?

        loop: while true {
            let (type, body) = try receiveFrame()
            switch type {
            case .data:
                got += Int64(body.count)
                guard got <= file.size else {
                    throw TransferError(message: "The phone sent more data than it offered for \"\(file.name)\"")
                }
                do { try handle.write(contentsOf: body) }
                catch {
                    try? sendFrame(.result, Data([2]))
                    throw TransferError(message: "Could not write the file: \(error.localizedDescription)")
                }
                hasher.update(data: body)
                meter.update(base + got)
                perfTick(bytes:base+got)
            case .end:
                guard let parsed = AirBridgeCrypto.parseEndBody(body) else {
                    throw TransferError(message: "Bad END frame (\(body.count) bytes)")
                }
                endSize = Int64(bitPattern: parsed.size)
                endHash = parsed.sha256
                break loop
            case .abort:
                throw TransferError(message: "The phone aborted: \(String(data: body, encoding: .utf8) ?? "")")
            default:
                throw TransferError(message: "Unexpected frame type \(type)")
            }
        }
        try handle.close()

        guard got == file.size, endSize == got else {
            try? sendFrame(.result, Data([1]))
            throw TransferError(message: "Size check failed on \"\(file.name)\": received \(got) bytes, expected \(file.size)")
        }
        guard let expected = endHash, Data(hasher.finalize()) == expected else {
            try? sendFrame(.result, Data([3]))
            throw TransferError(message: "Integrity check failed on \"\(file.name)\"")
        }
        try FileManager.default.moveItem(at: partURL, to: finalURL)
        success = true
        return got
    }

    // MARK: - Connection

    private func connect(host: String, port: UInt16) throws {
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw TransferError(message: "Bad port \(port)")
        }
        let parameters = NWParameters.tcp
        parameters.requiredInterfaceType = .wifi
        if let tcp = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcp.noDelay = true
            tcp.connectionTimeout = 10
            tcp.enableKeepalive = true
            tcp.keepaliveIdle = 5
            tcp.keepaliveInterval = 2
            tcp.keepaliveCount = 3
            tcp.connectionDropTime = 5
        }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: parameters)
        connection = conn

        let semaphore = DispatchSemaphore(value: 0)
        var failure: String?
        var signalled = false

        conn.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                if !signalled { signalled = true; semaphore.signal() }
            case .failed(let error):
                if !signalled {
                    failure = "Connection failed: \(error)"
                    signalled = true
                    semaphore.signal()
                } else {
                    self?.markLinkLost("\(error)")
                    conn.cancel()
                }
            case .waiting(let error):
                if signalled {
                    self?.markLinkLost("\(error)")      // was connected, now the path is gone
                    conn.cancel()
                } else {
                    self?.onLog("TRANSFER: waiting to connect (\(error))")
                }
            case .cancelled:
                if !signalled { failure = "Connection cancelled"; signalled = true; semaphore.signal() }
            default:
                break
            }
        }

        // If the Wi-Fi path disappears for more than 2 s, give up instead of waiting for a timeout.
        var lossItem: DispatchWorkItem?
        conn.viabilityUpdateHandler = { [weak self] viable in
            lossItem?.cancel()
            guard signalled, !viable else { return }
            let item = DispatchWorkItem {
                self?.markLinkLost("network path gone")
                conn.cancel()
            }
            lossItem = item
            self?.netQueue.asyncAfter(deadline: .now() + 2, execute: item)
        }
        conn.start(queue: netQueue)

        if semaphore.wait(timeout: .now() + 15) == .timedOut {
            conn.cancel()
            throw TransferError(message: "Could not connect to \(host):\(port) within 15 s (is Local Network access allowed for this app?)")
        }
        if let failure = failure { throw TransferError(message: failure) }
    }

    // MARK: - Frames (encrypted)

    private func sendFrame(_ type: AirBridgeCrypto.FrameType, _ body: Data = Data()) throws {
        sendLock.lock()
        defer { sendLock.unlock() }
        try sendFrameUnlocked(type, body)
    }

    private func sendFrameUnlocked(_ type: AirBridgeCrypto.FrameType, _ body: Data) throws {
        guard let coder = coder else { throw TransferError(message: "No session keys") }
        let frame: Data
        do { frame = try coder.encodeFrame(type: type, body: body) }
        catch { throw TransferError(message: "Could not encrypt a frame: \(error)") }
        try sendRaw(frame)
    }

    func cancel() {
        DispatchQueue.global().async {
            // Say goodbye if we can get the send lock quickly, then close.
            if self.coder != nil, self.sendLock.lock(before: Date().addingTimeInterval(1)) {
                try? self.sendFrameUnlocked(.abort, Data("cancelled on the Mac".utf8))
                self.sendLock.unlock()
            }
            self.connection?.cancel()
        }
    }
    
    private func sendRaw(_ data: Data) throws {
        guard let conn = connection else { throw TransferError(message: "Not connected") }
        let semaphore = DispatchSemaphore(value: 0)
        var sendError: NWError?
        conn.send(content: data, completion: .contentProcessed { error in
            sendError = error
            semaphore.signal()
        })
        let t0 = DispatchTime.now().uptimeNanoseconds
        let timedOut = semaphore.wait(timeout: .now() + FileTransferClient.idleTimeout) == .timedOut
        netWaitNs += DispatchTime.now().uptimeNanoseconds - t0
        if timedOut {
            conn.cancel()
            throw TransferError(message: "Timed out while sending")
        }
        if linkLost { throw TransferError(message: "Lost the connection to the phone (its Wi-Fi network went away)") }
        if let sendError = sendError { throw TransferError(message: "Send failed: \(sendError)") }
    }

    private func receiveExactly(_ count: Int) throws -> Data {
        guard count > 0 else { return Data() }
        guard let conn = connection else { throw TransferError(message: "Not connected") }
        let semaphore = DispatchSemaphore(value: 0)
        var result: Data?
        var complete = false
        var receiveError: NWError?
        conn.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, isComplete, error in
            result = data
            complete = isComplete
            receiveError = error
            semaphore.signal()
        }

        // --- changed: time how long we sit waiting for the network ---
        let t0 = DispatchTime.now().uptimeNanoseconds
        let timedOut = semaphore.wait(timeout: .now() + FileTransferClient.idleTimeout) == .timedOut
        netWaitNs += DispatchTime.now().uptimeNanoseconds - t0
        if timedOut {
            conn.cancel()
            throw TransferError(message: "Timed out: nothing from the phone for \(Int(FileTransferClient.idleTimeout)) s")
        }
        // --- end of change ---

        if linkLost { throw TransferError(message: "Lost the connection to the phone (its Wi-Fi network went away)") }
        if let receiveError = receiveError { throw TransferError(message: "Receive failed: \(receiveError)") }
        guard let data = result, data.count == count else {
            throw TransferError(message: complete ? "The phone closed the connection" : "Incomplete data from the phone")
        }
        return data
    }
    
    /// Returns (type, body). The body does not include the type byte.
    /// Any frame that fails to decrypt ends the transfer (section 8.2).
    private func receiveFrame() throws -> (AirBridgeCrypto.FrameType, Data) {
        guard let coder = coder else { throw TransferError(message: "No session keys") }
        let header = try receiveExactly(4)
        guard let length = AirBridgeCrypto.parseFrameLength(header) else {
            throw TransferError(message: "Bad frame length")
        }
        let sealed = try receiveExactly(length)
        do {
            let frame = try coder.decodeFrame(lengthBytes: header, sealed: sealed)
            return (frame.type, frame.body)
        } catch {
            throw TransferError(message: "A frame from the phone failed authentication")
        }
    }

    // MARK: - Helpers

    private func sessionBytes(_ hex: String) throws -> Data {
        guard let data = try? AirBridgeCrypto.hexToData(hex), data.count == 16 else {
            throw TransferError(message: "Bad session id")
        }
        return data
    }

    /// Strips folders, control characters and leading dots (PROTOCOL.md section 9.5).
    private func sanitize(_ name: String) -> String {
        var n = name.replacingOccurrences(of: "\\", with: "/")
        n = n.components(separatedBy: "/").last ?? n
        n = String(String.UnicodeScalarView(n.unicodeScalars.filter { !CharacterSet.controlCharacters.contains($0) }))
        n = n.trimmingCharacters(in: .whitespaces)
        while n.hasPrefix(".") { n.removeFirst() }
        n = String(n.prefix(120))
        return n.isEmpty ? "file" : n
    }

    /// Never overwrites: "photo.jpg" becomes "photo (1).jpg" if it already exists.
    private func uniqueURL(in directory: URL, name: String) -> URL {
        var candidate = directory.appendingPathComponent(name)
        if !FileManager.default.fileExists(atPath: candidate.path) { return candidate }
        let base = (name as NSString).deletingPathExtension
        let ext = (name as NSString).pathExtension
        var i = 1
        repeat {
            let numbered = ext.isEmpty ? "\(base) (\(i))" : "\(base) (\(i)).\(ext)"
            candidate = directory.appendingPathComponent(numbered)
            i += 1
        } while FileManager.default.fileExists(atPath: candidate.path)
        return candidate
    }

    /// Reports progress at most 4 times a second and works out the speed.
    private final class Meter {
        let total: Int64
        let report: (Int64, Int64, Double) -> Void
        private let start = DispatchTime.now().uptimeNanoseconds
        private var lastReport: UInt64 = 0
        private var lastDone: Int64 = 0
        private var smoothed: Double = 0

        init(total: Int64, report: @escaping (Int64, Int64, Double) -> Void) {
            self.total = total
            self.report = report
        }

        func update(_ done: Int64) {
            let now = DispatchTime.now().uptimeNanoseconds
            if now - lastReport < 250_000_000 { return }
            let dt = Double(now - (lastReport == 0 ? start : lastReport)) / 1e9
            let instant = dt > 0 ? Double(done - lastDone) / dt : 0
            smoothed = smoothed == 0 ? instant : smoothed * 0.7 + instant * 0.3
            lastReport = now
            lastDone = done
            report(done, total, smoothed)          // current speed, not the average
        }

        func finish(_ done: Int64) -> String {
            let now = DispatchTime.now().uptimeNanoseconds
            let seconds = Double(now - start) / 1e9
            let avg = seconds > 0 ? Double(done) / seconds : 0
            report(done, total, smoothed)
            return String(format: "%.1f MB in %.1f s = %.1f MB/s average (%.0f Mbit/s)",
                          Double(done) / 1e6, seconds, avg / 1e6, avg * 8 / 1e6)
        }
    }
    
    //testing for which side is decreasing the speed
    private var netWaitNs: UInt64 = 0
    private var perfLast: UInt64 = 0
    private var perfLastWait: UInt64 = 0
    private var perfLastBytes: Int64 = 0

    private func perfReset() {
        netWaitNs = 0
        perfLast = DispatchTime.now().uptimeNanoseconds
        perfLastWait = 0
        perfLastBytes = 0
    }

    private func perfTick(bytes: Int64) {
        let now = DispatchTime.now().uptimeNanoseconds
        guard now - perfLast >= 2_000_000_000 else { return }
        let dt = Double(now - perfLast) / 1e9
        let waited = Double(netWaitNs - perfLastWait) / 1e9
        let rate = Double(bytes - perfLastBytes) / dt / 1e6
        onLog(String(format: "PERF: %.1f MB/s now, %.0f%% of the time waiting on the network", rate, waited / dt * 100))
        perfLast = now; perfLastWait = netWaitNs; perfLastBytes = bytes
    }
    
    
}
