import SwiftUI
import Combine
import CoreBluetooth

// MARK: - Framing (PROTOCOL.md section 3.6)
// Every BLE write/notification is:  [flags][msg_id][payload...]
// flags: bit0 = FIRST chunk, bit1 = LAST chunk (a single-chunk message has both = 0x03)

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
    static let maxMessage = 4096

    /// Returns (message, number of chunks) once a complete message has arrived.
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

/// An offer from the phone that is waiting for the user's answer.
struct IncomingOffer: Identifiable {
    let id: String          // session_id
    let peerName: String
    let fileName: String
    let fileSize: Int64
}

/// One file offer waiting for an answer. (After ACCEPT the real transfer takes over in later steps.)
private struct Session {
    let id: String
    let weAreSender: Bool
    let fileName: String
    let fileSize: Int64
}

// MARK: - BLE client (the Mac is the BLE central)

final class GattClient: NSObject, ObservableObject, CBCentralManagerDelegate, CBPeripheralDelegate {

    // Must match PROTOCOL.md and the Android app exactly.
    static let serviceUUID = CBUUID(string: "2404E667-EF4A-494D-9C62-45DE662E15DC")
    static let writeUUID   = CBUUID(string: "FC77AB21-A670-445B-A584-5F7B4687145D")  // Control In  (Mac writes here)
    static let notifyUUID  = CBUUID(string: "7A0783EE-0089-4B4D-889A-BBA43330B3E4")  // Control Out (phone notifies here)

    // true = force tiny 18-byte chunks (BLE worst case) so chunking is clearly exercised.
    static let forceSmallChunks = true

    // PROTOCOL.md section 10: the sender gives up after 30 s without an answer.
    static let offerTimeout: Double = 30
    // Safety net for the receiver, in case the sender's cancel message never arrives.
    static let receiverExpiry: Double = 45

    @Published var log: [String] = []
    @Published var phones: [Phone] = []
    @Published var stateText = "Bluetooth: starting..."
    @Published var isScanning = false
    @Published var connectedName: String?
    @Published var ready = false              // connected AND subscribed
    @Published var peerHello = false          // the phone has introduced itself
    @Published var incomingOffer: IncomingOffer?   // non-nil = show the Accept/Decline prompt

    private var central: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]   // keep strong references
    private var lastSeen: [UUID: Date] = [:]

    private var connected: CBPeripheral?
    private var writeChar: CBCharacteristic?
    private var notifyChar: CBCharacteristic?

    private let reassembler = Reassembler()
    private var writeQueue: [Data] = []
    private var writing = false
    private var nextMsgId: UInt8 = 0

    private var peerName = "phone"
    private var session: Session?             // nil = idle (READY)
    private var timeoutItem: DispatchWorkItem?

    override init() {
        super.init()
        central = CBCentralManager(delegate: self, queue: nil)
    }

    private func addLog(_ text: String) {
        DispatchQueue.main.async { self.log.append(text) }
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

    private func sizeText(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    // MARK: Scanning

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        switch central.state {
        case .poweredOn:     stateText = "Bluetooth: on"
        case .poweredOff:    stateText = "Bluetooth: OFF. Turn it on in the menu bar or System Settings."
        case .unauthorized:  stateText = "Bluetooth: NOT ALLOWED. System Settings > Privacy & Security > Bluetooth."
        case .unsupported:   stateText = "Bluetooth LE is not supported on this Mac."
        case .resetting:     stateText = "Bluetooth: resetting..."
        case .unknown:       stateText = "Bluetooth: unknown state"
        @unknown default:    stateText = "Bluetooth: unexpected state"
        }
        addLog(stateText)
        if central.state != .poweredOn { isScanning = false }
    }

    func startScan() {
        guard central.state == .poweredOn else {
            addLog("Can't scan: \(stateText)")
            return
        }
        phones.removeAll()
        lastSeen.removeAll()
        central.scanForPeripherals(
            withServices: [GattClient.serviceUUID],
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: true]
        )
        isScanning = true
        addLog("Scanning...")
    }

    func stopScan() {
        central.stopScan()
        isScanning = false
        addLog("Scan stopped")
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        let now = Date()
        peripherals[peripheral.identifier] = peripheral

        // Prefer the name in the advertisement; peripheral.name can be an old cached one.
        let advName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        let rssi = RSSI.intValue

        if let i = phones.firstIndex(where: { $0.id == peripheral.identifier }) {
            // Refresh the list at most once a second so the UI doesn't churn.
            if let last = lastSeen[peripheral.identifier], now.timeIntervalSince(last) < 1,
               advName == nil || advName == phones[i].name { return }
            if let advName = advName { phones[i].name = advName }
            phones[i].rssi = rssi
        } else {
            phones.append(Phone(id: peripheral.identifier,
                                name: advName ?? peripheral.name ?? "(no name yet)",
                                rssi: rssi))
        }
        lastSeen[peripheral.identifier] = now

        // Drop phones that haven't been heard from for 15 seconds (e.g. rotated addresses).
        phones.removeAll { phone in
            guard let seen = lastSeen[phone.id] else { return true }
            return now.timeIntervalSince(seen) > 15
        }
    }

    // MARK: Connecting

    func connect(_ id: UUID) {
        guard let peripheral = peripherals[id] else { return }
        let name = phones.first(where: { $0.id == id })?.name ?? "phone"
        central.stopScan()
        isScanning = false
        connected = peripheral
        peripheral.delegate = self
        addLog("Connecting to \(name)...")
        central.connect(peripheral, options: nil)
    }

    func disconnect() {
        if let p = connected { central.cancelPeripheralConnection(p) }
    }

    func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        let name = phones.first(where: { $0.id == peripheral.identifier })?.name ?? peripheral.name ?? "phone"
        peerName = name
        connectedName = name
        addLog("Connected to \(name). Looking for the AirBridge service...")
        peripheral.discoverServices([GattClient.serviceUUID])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        addLog("Connection failed: \(error?.localizedDescription ?? "unknown error")")
        resetConnectionState()
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        addLog("Disconnected\(error.map { ": \($0.localizedDescription)" } ?? "")")
        if let s = session {
            addLog("Offer \"\(s.fileName)\" dropped because the phone disconnected")
        }
        resetConnectionState()
    }

    private func resetConnectionState() {
        connected = nil
        writeChar = nil
        notifyChar = nil
        writeQueue.removeAll()
        writing = false
        reassembler.reset()
        cancelTimeout()
        session = nil
        incomingOffer = nil       // closes the prompt if it was showing
        connectedName = nil
        ready = false
        peerHello = false
    }

    // MARK: Discovery of service and characteristics

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        if let error = error {
            addLog("Service discovery failed: \(error.localizedDescription)")
            return
        }
        guard let service = peripheral.services?.first(where: { $0.uuid == GattClient.serviceUUID }) else {
            addLog("AirBridge service not found on this device")
            return
        }
        peripheral.discoverCharacteristics([GattClient.writeUUID, GattClient.notifyUUID], for: service)
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        if let error = error {
            addLog("Characteristic discovery failed: \(error.localizedDescription)")
            return
        }
        for ch in service.characteristics ?? [] {
            if ch.uuid == GattClient.writeUUID { writeChar = ch }
            if ch.uuid == GattClient.notifyUUID { notifyChar = ch }
        }
        guard writeChar != nil, let notify = notifyChar else {
            addLog("Expected characteristics not found")
            return
        }
        addLog("Found both characteristics. Subscribing to notifications...")
        // Until we do this, the phone cannot push anything to us.
        peripheral.setNotifyValue(true, for: notify)
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: Error?) {
        if let error = error {
            addLog("Subscribe failed: \(error.localizedDescription)")
            return
        }
        guard characteristic.uuid == GattClient.notifyUUID, characteristic.isNotifying else { return }
        addLog("Subscribed. Sending HELLO (the Mac speaks first).")
        ready = true
        sendHello()
    }

    // MARK: Actions called from the UI

    /// Offer a file to the phone. (No real file yet: name and size only.)
    func offer(fileName: String, fileSize: Int64 = 734_003_200) {
        guard ready, peerHello else {
            addLog("Can't offer: not connected and ready")
            return
        }
        guard session == nil else {
            addLog("Can't offer: a session is already active")
            return
        }
        let id = GattClient.newSessionID()
        session = Session(id: id, weAreSender: true, fileName: fileName, fileSize: fileSize)
        armTimeout(sessionID: id, seconds: GattClient.offerTimeout, weAreSender: true)
        addLog("TX OFFER to \(peerName): \"\(fileName)\" (\(sizeText(fileSize))). Waiting up to 30 s...")
        sendJSON(["t": "offer", "session_id": id, "file_name": fileName, "file_size": fileSize])
    }

    /// The user answered the prompt for an incoming offer.
    func respond(accept: Bool) {
        guard let offer = incomingOffer, let s = session, s.id == offer.id, !s.weAreSender else {
            incomingOffer = nil
            return
        }
        cancelTimeout()
        session = nil          // later steps continue from here on ACCEPT
        incomingOffer = nil
        if accept {
            sendJSON(["t": "accept", "session_id": s.id])
            addLog("You ACCEPTED \"\(s.fileName)\". (Link setup comes in the next step.)")
        } else {
            sendJSON(["t": "reject", "session_id": s.id, "reason": "declined"])
            addLog("You DECLINED \"\(s.fileName)\"")
        }
    }

    // MARK: Timeouts

    private func armTimeout(sessionID: String, seconds: Double, weAreSender: Bool) {
        cancelTimeout()
        let item = DispatchWorkItem { [weak self] in
            guard let self = self, let s = self.session, s.id == sessionID else { return }
            self.session = nil
            if weAreSender {
                self.addLog("No answer after 30 s. Cancelling the offer.")
                self.sendJSON(["t": "reject", "session_id": sessionID, "reason": "timeout"])
            } else {
                self.incomingOffer = nil
                self.addLog("The offer expired.")
            }
        }
        timeoutItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: item)
    }

    private func cancelTimeout() {
        timeoutItem?.cancel()
        timeoutItem = nil
    }

    // MARK: Sending

    func sendHello() {
        // PLACEHOLDER public key (65 bytes). Replace with a real P-256 key later.
        var fakePub = Data((0..<65).map { UInt8($0) })
        fakePub[0] = 0x04

        sendJSON([
            "t": "hello",
            "v": 1,
            "device_id": deviceID,
            "name": Host.current().localizedName ?? "Mac",
            "platform": "macos",
            "pub": fakePub.base64EncodedString()
        ])
    }

    private func sendJSON(_ object: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: object) else {
            addLog("Could not encode message")
            return
        }
        send(data)
    }

    private func send(_ message: Data) {
        guard let peripheral = connected, writeChar != nil else {
            addLog("Can't send: not connected")
            return
        }
        // What the connection allows per write (already excludes the 3-byte ATT header).
        let allowed = peripheral.maximumWriteValueLength(for: .withResponse)
        let maxPayload = GattClient.forceSmallChunks ? 18 : max(allowed - 2, 1)

        let chunks = makeChunks(message, msgId: nextMsgId, maxPayload: maxPayload)
        nextMsgId &+= 1
        addLog("TX \(message.count) bytes in \(chunks.count) chunk(s) (max write \(allowed), payload \(maxPayload)/chunk)")

        writeQueue.append(contentsOf: chunks)
        if !writing { pumpWrites() }
    }

    /// Writes one chunk at a time; the next goes out when the phone confirms the previous one.
    private func pumpWrites() {
        guard let peripheral = connected, let ch = writeChar, !writeQueue.isEmpty else {
            writing = false
            return
        }
        writing = true
        peripheral.writeValue(writeQueue[0], for: ch, type: .withResponse)
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: Error?) {
        if let error = error {
            addLog("Write failed: \(error.localizedDescription). Dropping the rest.")
            writeQueue.removeAll()
            writing = false
            return
        }
        if !writeQueue.isEmpty { writeQueue.removeFirst() }
        pumpWrites()
    }

    // MARK: Receiving

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        if let error = error {
            addLog("Receive error: \(error.localizedDescription)")
            return
        }
        guard characteristic.uuid == GattClient.notifyUUID, let value = characteristic.value else { return }
        guard let (data, chunkCount) = reassembler.feed(value) else { return }

        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            addLog("RX bad message (\(data.count) bytes)")
            return
        }

        switch object["t"] as? String {
        case "hello":  handleHello(object, size: data.count, chunkCount: chunkCount)
        case "offer":  handleOffer(object)
        case "accept": handleAccept(object)
        case "reject": handleReject(object)
        case "error":  handleError(object)
        default:
            addLog("RX unknown message: \(String(data: data, encoding: .utf8) ?? "?")")
        }
    }

    private func handleHello(_ object: [String: Any], size: Int, chunkCount: Int) {
        let name = object["name"] as? String ?? "?"
        let platform = object["platform"] as? String ?? "?"
        let id = object["device_id"] as? String ?? "?"
        let pub = (object["pub"] as? String ?? "").prefix(16)
        peerName = name
        peerHello = true
        addLog("RX HELLO from \(name) (\(platform)), device_id=\(id), pub=\(pub)..., \(size) bytes in \(chunkCount) chunk(s)")
    }

    /// The phone offers us a file.
    private func handleOffer(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        let fileName = String((object["file_name"] as? String ?? "?").prefix(120))
        let size = (object["file_size"] as? NSNumber)?.int64Value ?? 0

        guard peerHello else {
            sendJSON(["t": "error", "session_id": sid, "code": "BAD_STATE", "msg": "Send HELLO first"])
            return
        }
        guard session == nil else {
            addLog("RX OFFER while a session is active, answering BUSY")
            sendJSON(["t": "error", "session_id": sid, "code": "BUSY", "msg": "A session is already active"])
            return
        }
        session = Session(id: sid, weAreSender: false, fileName: fileName, fileSize: size)
        armTimeout(sessionID: sid, seconds: GattClient.receiverExpiry, weAreSender: false)
        addLog("RX OFFER from \(peerName): \"\(fileName)\" (\(sizeText(size)))")
        incomingOffer = IncomingOffer(id: sid, peerName: peerName, fileName: fileName, fileSize: size)
    }

    /// The phone accepted the file we offered.
    private func handleAccept(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        guard let s = session, s.weAreSender, s.id == sid else {
            addLog("Ignoring ACCEPT for an unknown session")
            return
        }
        cancelTimeout()
        session = nil          // later steps continue from here: link setup, transfer
        addLog("ACCEPTED by \(peerName): \"\(s.fileName)\". (Link setup comes in the next step.)")
    }

    /// Either the phone declined our offer, or the phone (as sender) cancelled its own offer.
    private func handleReject(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        let reason = object["reason"] as? String ?? "unknown"
        guard let s = session, s.id == sid else {
            addLog("Ignoring REJECT for an unknown session")
            return
        }
        cancelTimeout()
        session = nil
        if s.weAreSender {
            addLog("DECLINED by \(peerName) (reason: \(reason)): \"\(s.fileName)\"")
        } else {
            addLog("The sender cancelled the offer (reason: \(reason))")
            incomingOffer = nil    // closes the prompt
        }
    }

    private func handleError(_ object: [String: Any]) {
        let sid = object["session_id"] as? String ?? ""
        addLog("RX ERROR \(object["code"] as? String ?? "?"): \(object["msg"] as? String ?? "")")
        if let s = session, s.id == sid {
            cancelTimeout()
            session = nil
            if !s.weAreSender { incomingOffer = nil }
        }
    }
}

// MARK: - UI

struct ContentView: View {
    @StateObject private var client = GattClient()
    @State private var fileName = "holiday.mp4"

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("BLE GATT test").font(.title2)
            Text(client.stateText)

            HStack {
                Button("Start scanning") { client.startScan() }
                    .disabled(client.isScanning || client.connectedName != nil)
                Button("Stop scanning") { client.stopScan() }
                    .disabled(!client.isScanning)
                Spacer()
                if client.connectedName != nil {
                    Button("Send HELLO") { client.sendHello() }
                        .disabled(!client.ready)
                    Button("Disconnect") { client.disconnect() }
                }
            }

            if let name = client.connectedName {
                Text("Connected to \(name)").bold()

                HStack {
                    TextField("File name to offer", text: $fileName)
                    Button("Offer file to phone") { client.offer(fileName: fileName) }
                        .disabled(!client.peerHello || fileName.isEmpty)
                }
            }

            List(client.phones) { phone in
                HStack {
                    Text(phone.name)
                    Text(String(phone.id.uuidString.prefix(8))).foregroundStyle(.secondary)
                    Spacer()
                    Text("\(phone.rssi) dBm").foregroundStyle(.secondary)
                    Button("Connect") { client.connect(phone.id) }
                        .disabled(client.connectedName != nil)
                }
            }
            .frame(height: 120)

            Divider()

            ScrollView {
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(Array(client.log.enumerated()), id: \.offset) { _, line in
                        Text(line)
                            .font(.system(.body, design: .monospaced))
                            .textSelection(.enabled)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding()
        .frame(minWidth: 640, minHeight: 560)
        // The Accept / Decline prompt. It appears whenever client.incomingOffer is set and
        // disappears by itself if the sender cancels or the offer expires.
        .alert(
            "Incoming file",
            isPresented: Binding(get: { client.incomingOffer != nil }, set: { _ in }),
            presenting: client.incomingOffer
        ) { _ in
            Button("Accept") { client.respond(accept: true) }
            Button("Decline", role: .cancel) { client.respond(accept: false) }
        } message: { offer in
            Text("\(offer.peerName) wants to send\n\(offer.fileName) (\(ByteCountFormatter.string(fromByteCount: offer.fileSize, countStyle: .file)))")
        }
    }
}
