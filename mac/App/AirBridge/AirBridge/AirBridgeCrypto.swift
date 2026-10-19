import Foundation
import CryptoKit

/// All cryptography for AirBridge protocol v2 (PROTOCOL.md section 9). Mac side.
/// Mirrors AirBridgeCrypto.kt on Android byte for byte.
///
///  - P-256 ECDH for the key exchange (one ephemeral key pair per BLE connection)
///  - HKDF-SHA256 for the per-session keys and the 6-digit verification code
///  - AES-256-GCM for the sealed "hotspot" message and for every TCP frame
///
/// Only CryptoKit is used (macOS 10.15+). `selfTest()` checks the vectors in PROTOCOL.md section 12.
enum AirBridgeCrypto {

    static let protocolVersion = 2
    static let tagBytes = 16
    static let nonceBytes = 12
    /// Largest allowed value of the frame length field (65 536 data + 1 type + 16 tag).
    static let maxFrameLength = 65_536 + 1 + 16

    enum CryptoError: Error {
        case badSessionId
        case badPublicKey
        case tooShort
        case badFrame
        case badHex
    }

    // ================================================================ keys

    /// One P-256 key pair. Make a new one for every BLE connection.
    struct EphemeralKey {
        let privateKey: P256.KeyAgreement.PrivateKey
        /// 65 bytes: 0x04 || X || Y (X9.63 uncompressed). This goes into "hello.pub" (Base64).
        let publicBytes: Data

        static func generate() -> EphemeralKey {
            let key = P256.KeyAgreement.PrivateKey()
            return EphemeralKey(privateKey: key, publicBytes: key.publicKey.x963Representation)
        }

        /// For the self-test only: a key pair from a known 32-byte private scalar.
        static func fromRaw(privateScalar: Data) throws -> EphemeralKey {
            let key = try P256.KeyAgreement.PrivateKey(rawRepresentation: privateScalar)
            return EphemeralKey(privateKey: key, publicBytes: key.publicKey.x963Representation)
        }
    }

    /// The keys for ONE session. Derived by both devices as soon as the offer exists.
    struct SessionKeys {
        /// Seals the "hotspot" message (phone to Mac).
        let ctrlPhoneToMac: Data
        /// TCP frames the Mac sends.
        let dataMacToPhone: Data
        /// TCP frames the phone sends.
        let dataPhoneToMac: Data
        /// The 6-digit code shown on both screens, like "308 834".
        let code: String
    }

    /// Parses a peer's public key and checks it is a valid point on P-256. Throws if not.
    /// (CryptoKit validates the point is on the curve when importing X9.63 data.)
    static func decodePublicKey(_ bytes: Data) throws -> P256.KeyAgreement.PublicKey {
        guard bytes.count == 65, bytes.first == 0x04 else { throw CryptoError.badPublicKey }
        do {
            return try P256.KeyAgreement.PublicKey(x963Representation: bytes)
        } catch {
            throw CryptoError.badPublicKey
        }
    }

    static func isValidPublicKey(_ bytes: Data) -> Bool {
        (try? decodePublicKey(bytes)) != nil
    }

    /// Derives the session keys (PROTOCOL.md section 9.3).
    /// - Parameter weAreMac: true on the Mac. It only decides the transcript order (Mac key first).
    static func deriveSession(
        sessionId: String,
        own: EphemeralKey,
        peerPublic: Data,
        weAreMac: Bool = true
    ) throws -> SessionKeys {
        let salt = try hexToData(sessionId)
        guard salt.count == 16 else { throw CryptoError.badSessionId }

        let peerKey = try decodePublicKey(peerPublic)
        let secret = try own.privateKey.sharedSecretFromKeyAgreement(with: peerKey)
        let z = secret.withUnsafeBytes { Data($0) }          // 32 bytes, X coordinate

        let macPub = weAreMac ? own.publicBytes : peerPublic
        let phonePub = weAreMac ? peerPublic : own.publicBytes
        let transcript = macPub + phonePub

        let prk = hmac(key: salt, data: z)                   // HKDF-Extract
        func expand(_ label: String) -> Data {               // HKDF-Expand, one 32-byte block
            hmac(key: prk, data: Data(label.utf8) + transcript + Data([1]))
        }

        let verify = expand("airbridge v2 verify")
        let number = (verify.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }) % 1_000_000
        let digits = String(format: "%06d", number)
        let code = String(digits.prefix(3)) + " " + String(digits.suffix(3))

        return SessionKeys(
            ctrlPhoneToMac: expand("airbridge v2 ctrl p2m"),
            dataMacToPhone: expand("airbridge v2 data m2p"),
            dataPhoneToMac: expand("airbridge v2 data p2m"),
            code: code
        )
    }

    private static func hmac(key: Data, data: Data) -> Data {
        let mac = HMAC<SHA256>.authenticationCode(for: data, using: SymmetricKey(data: key))
        return Data(mac)
    }

    // ================================================================ AES-256-GCM

    /// 12-byte nonce: four zero bytes, then an 8-byte big-endian counter.
    static func frameNonce(_ counter: UInt64) -> Data {
        var nonce = Data(count: 4)
        var be = counter.bigEndian
        withUnsafeBytes(of: &be) { nonce.append(contentsOf: $0) }
        return nonce
    }

    /// Returns ciphertext || 16-byte tag.
    static func gcmSeal(key: Data, nonce: Data, aad: Data, plaintext: Data) throws -> Data {
        let box = try AES.GCM.seal(
            plaintext,
            using: SymmetricKey(data: key),
            nonce: try AES.GCM.Nonce(data: nonce),
            authenticating: aad
        )
        return box.ciphertext + box.tag
    }

    /// Input is ciphertext || tag. Throws (CryptoKitError.authenticationFailure) if anything was changed.
    static func gcmOpen(key: Data, nonce: Data, aad: Data, sealed: Data) throws -> Data {
        guard sealed.count >= tagBytes else { throw CryptoError.tooShort }
        let split = sealed.count - tagBytes
        let box = try AES.GCM.SealedBox(
            nonce: try AES.GCM.Nonce(data: nonce),
            ciphertext: sealed.prefix(split),
            tag: sealed.suffix(tagBytes)
        )
        return try AES.GCM.open(box, using: SymmetricKey(data: key), authenticating: aad)
    }

    // ================================================================ TCP frames (section 8)

    /// Frame types (section 8.1).
    enum FrameType: UInt8 {
        case auth = 0x01
        case data = 0x02
        case end = 0x03
        case result = 0x04
        case abort = 0x05
    }

    /// Encrypts and decrypts the frames of ONE TCP connection (section 8.2).
    /// Each direction has its own key and counter (starts at 0, +1 per frame, AUTH included).
    /// Not thread-safe: use one instance per connection and call it from one serial queue.
    final class FrameCoder {
        private let sendKey: Data
        private let recvKey: Data
        private var sendCounter: UInt64 = 0
        private var recvCounter: UInt64 = 0

        /// On the Mac: sendKey = dataMacToPhone, recvKey = dataPhoneToMac.
        init(sendKey: Data, recvKey: Data) {
            self.sendKey = sendKey
            self.recvKey = recvKey
        }

        /// Raw seal. Returns ciphertext || tag.
        func seal(plaintext: Data, aad: Data) throws -> Data {
            let out = try AirBridgeCrypto.gcmSeal(
                key: sendKey, nonce: AirBridgeCrypto.frameNonce(sendCounter), aad: aad, plaintext: plaintext)
            sendCounter += 1
            return out
        }

        /// Raw open. Input is ciphertext || tag.
        func open(sealed: Data, aad: Data) throws -> Data {
            let out = try AirBridgeCrypto.gcmOpen(
                key: recvKey, nonce: AirBridgeCrypto.frameNonce(recvCounter), aad: aad, sealed: sealed)
            recvCounter += 1
            return out
        }

        /// Builds a complete frame ready to write to the socket: 4-byte length || ciphertext || tag.
        func encodeFrame(type: FrameType, body: Data = Data()) throws -> Data {
            let n = 1 + body.count + AirBridgeCrypto.tagBytes
            guard n <= AirBridgeCrypto.maxFrameLength else { throw CryptoError.badFrame }
            let lengthBytes = Data(AirBridgeCrypto.be32(UInt32(n)))
            let sealed = try seal(plaintext: Data([type.rawValue]) + body, aad: lengthBytes)
            return lengthBytes + sealed
        }

        /// Opens one received frame. `lengthBytes` are the 4 bytes you read first (they are the AAD),
        /// `sealed` are the N bytes that followed. Throws if the frame is bad: close the connection.
        func decodeFrame(lengthBytes: Data, sealed: Data) throws -> (type: FrameType, body: Data) {
            let plain = try open(sealed: sealed, aad: lengthBytes)
            guard let first = plain.first, let type = FrameType(rawValue: first) else {
                throw CryptoError.badFrame
            }
            return (type, Data(plain.dropFirst()))
        }
    }

    /// Reads the 4-byte length field and checks it is allowed (17 ... 65 553). Returns nil if not.
    static func parseFrameLength(_ lengthBytes: Data) -> Int? {
        guard lengthBytes.count == 4 else { return nil }
        let n = Int(lengthBytes.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) })
        return (n >= 1 + tagBytes && n <= maxFrameLength) ? n : nil
    }

    fileprivate static func be32(_ v: UInt32) -> [UInt8] {
        [UInt8(v >> 24 & 0xff), UInt8(v >> 16 & 0xff), UInt8(v >> 8 & 0xff), UInt8(v & 0xff)]
    }

    /// Body of an END frame: total size (8 bytes, big-endian) || SHA-256 (32 bytes).
    static func endBody(size: UInt64, sha256: Data) -> Data {
        var be = size.bigEndian
        let sizeBytes = withUnsafeBytes(of: &be) { Data($0) }
        return sizeBytes + sha256
    }

    /// Parses an END body. Returns nil if it is not exactly 40 bytes.
    static func parseEndBody(_ body: Data) -> (size: UInt64, sha256: Data)? {
        guard body.count == 40 else { return nil }
        let size = body.prefix(8).reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
        return (size, Data(body.suffix(32)))
    }

    // ================================================================ the sealed "hotspot" message

    /// AAD for the sealed hotspot message: session_id (16 bytes) followed by ASCII "hotspot".
    static func hotspotAad(sessionId: String) throws -> Data {
        try hexToData(sessionId) + Data("hotspot".utf8)
    }

    /// Returns nonce(12) || ciphertext || tag(16). A random nonce is used unless one is given (tests only).
    static func sealMessage(key: Data, aad: Data, plaintext: Data, nonce: Data? = nil) throws -> Data {
        let n = nonce ?? Data((0..<nonceBytes).map { _ in UInt8.random(in: 0...255) })
        return n + (try gcmSeal(key: key, nonce: n, aad: aad, plaintext: plaintext))
    }

    /// Opens a sealed message (nonce || ciphertext || tag). Throws if it was changed or the key is wrong.
    static func openMessage(key: Data, aad: Data, sealed: Data) throws -> Data {
        guard sealed.count >= nonceBytes + tagBytes else { throw CryptoError.tooShort }
        return try gcmOpen(
            key: key,
            nonce: sealed.prefix(nonceBytes),
            aad: aad,
            sealed: sealed.suffix(from: sealed.startIndex + nonceBytes)
        )
    }

    /// Convenience: decrypts the `sealed` field (Base64) of a `hotspot` message and returns the parsed details.
    struct HotspotInfo: Decodable {
        let ssid: String
        let password: String
        let host: String
        let port: Int
    }

    static func openHotspot(sealedBase64: String, sessionId: String, key: Data) throws -> HotspotInfo {
        guard let sealed = Data(base64Encoded: sealedBase64) else { throw CryptoError.badFrame }
        let plain = try openMessage(key: key, aad: try hotspotAad(sessionId: sessionId), sealed: sealed)
        return try JSONDecoder().decode(HotspotInfo.self, from: plain)
    }

    // ================================================================ hex helpers

    static func hexToData(_ hex: String) throws -> Data {
        let chars = Array(hex.utf8)
        guard chars.count % 2 == 0 else { throw CryptoError.badHex }
        func nibble(_ c: UInt8) -> UInt8? {
            switch c {
            case 48...57: return c - 48          // 0-9
            case 97...102: return c - 87         // a-f
            case 65...70: return c - 55          // A-F
            default: return nil
            }
        }
        var out = Data(capacity: chars.count / 2)
        var i = 0
        while i < chars.count {
            guard let hi = nibble(chars[i]), let lo = nibble(chars[i + 1]) else { throw CryptoError.badHex }
            out.append(hi << 4 | lo)
            i += 2
        }
        return out
    }

    static func dataToHex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    // ================================================================ self-test

    // Test vectors from PROTOCOL.md section 12.
    private static let vMacPriv = "12005f926c27cb63279a5bd1ab6f1b16f2da1190235ef584cb37d36460691c0c"
    private static let vPhonePriv = "f43589f4723fd6a852fec7a1805124b6bba177422794848e81005488e7b592d7"
    private static let vMacPub =
        "048636bc9c2f32d241b99802fbab9f873950cff5d5162ab519d633be0c69850a8c80ee19c158195af10724e9027a0e7708e569bb989941c0d0c964f0555efdd8bc"
    private static let vPhonePub =
        "04d214780b4d198400d4ba379864aa7d35b82c4c832a21624f7d5b99e92f5e58698607b5ffee927ccad42fd91ccabfde638613913c62b82c87c926ecee97fb6a71"
    private static let vSession = "00112233445566778899aabbccddeeff"
    private static let vKCtrl = "4b37386fd46320ef471e6353d43c432925bfa573b5eaaf5c5e398ca769ca4b39"
    private static let vKM2P = "98f983e34d17a5d707856476d814e5bb0cea98b3006b108cef5d3a4874ec9bbf"
    private static let vKP2M = "cacb7eb5c1488e28b38d68d2a353c6126eeb3d04d0aa777b588eaac625a7042e"
    private static let vCode = "308 834"
    private static let vFrame1 = "3f1da9d60ad1fadb036cc0b4cc0bd12840adc39876b8ffff481f8c41"
    private static let vFrame2 = "1d015ded16ed8672e411766fa1e35db2b9d9858dad08dd38d0b52f107572fe011d"
    private static let vHotspot =
        "000102030405060708090a0bc283263b453a1b7f5c6e73abab7b740dea091292b6aeaf55c18bb1e1b42191744111cd9de4b4ecea49ebed8dd6eb1093d5cb5bf5af0277fa8c3045e89b17bcd2fc619d98434b88062f1a1800a9d8966c36ecca7bf07b2a69d5d2b384d9eb3afe477120e4b49d805a0d7fce"
    private static let vEnd =
        "000000000000000bb94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"

    /// Returns nil if every test vector is reproduced, otherwise a description of the first mismatch.
    static func selfTest() -> String? {
        do {
            let mac = try EphemeralKey.fromRaw(privateScalar: hexToData(vMacPriv))
            let phone = try EphemeralKey.fromRaw(privateScalar: hexToData(vPhonePriv))

            func check(_ name: String, _ actual: String, _ expected: String) -> String? {
                actual == expected ? nil : "\(name): got \(actual)"
            }

            if let e = check("mac_pub", dataToHex(mac.publicBytes), vMacPub) { return e }
            if let e = check("phone_pub", dataToHex(phone.publicBytes), vPhonePub) { return e }

            let macSide = try deriveSession(
                sessionId: vSession, own: mac, peerPublic: hexToData(vPhonePub), weAreMac: true)
            let phoneSide = try deriveSession(
                sessionId: vSession, own: phone, peerPublic: hexToData(vMacPub), weAreMac: false)

            let checks: [String?] = [
                check("k_ctrl_p2m (mac)", dataToHex(macSide.ctrlPhoneToMac), vKCtrl),
                check("k_data_m2p (mac)", dataToHex(macSide.dataMacToPhone), vKM2P),
                check("k_data_p2m (mac)", dataToHex(macSide.dataPhoneToMac), vKP2M),
                check("code (mac)", macSide.code, vCode),
                check("k_data_m2p (phone side)", dataToHex(phoneSide.dataMacToPhone), vKM2P),
                check("code (phone side)", phoneSide.code, vCode),
                // One DATA frame, Mac to phone, counter 0.
                check("frame 1",
                      dataToHex(try gcmSeal(key: macSide.dataMacToPhone, nonce: frameNonce(0),
                                            aad: hexToData("0000001c"),
                                            plaintext: hexToData("0268656c6c6f20776f726c64"))),
                      vFrame1),
                // One AUTH frame, phone to Mac, counter 0.
                check("frame 2",
                      dataToHex(try gcmSeal(key: macSide.dataPhoneToMac, nonce: frameNonce(0),
                                            aad: hexToData("00000021"),
                                            plaintext: hexToData("0100112233445566778899aabbccddeeff"))),
                      vFrame2),
                // Sealed hotspot message with the fixed nonce from the vector.
                check("sealed hotspot",
                      dataToHex(try sealMessage(
                        key: macSide.ctrlPhoneToMac,
                        aad: hotspotAad(sessionId: vSession),
                        plaintext: Data(#"{"ssid":"DIRECT-S4-AirBridge","password":"k9s2Xm4Pq7Wd","host":"192.168.49.1","port":47213}"#.utf8),
                        nonce: hexToData("000102030405060708090a0b"))),
                      vHotspot),
                // END body for "hello world".
                check("end body",
                      dataToHex(endBody(size: 11, sha256: Data(SHA256.hash(data: Data("hello world".utf8))))),
                      vEnd)
            ]
            if let first = checks.compactMap({ $0 }).first { return first }

            // Round trips: frame coder and sealed hotspot opened by the Mac.
            let sender = FrameCoder(sendKey: macSide.dataMacToPhone, recvKey: macSide.dataPhoneToMac)
            let receiver = FrameCoder(sendKey: phoneSide.dataPhoneToMac, recvKey: phoneSide.dataMacToPhone)
            for i in 0..<3 {
                let frame = try sender.encodeFrame(type: .data, body: Data("frame \(i)".utf8))
                guard let n = parseFrameLength(frame.prefix(4)), frame.count == 4 + n else {
                    return "frame length field is wrong"
                }
                let got = try receiver.decodeFrame(lengthBytes: frame.prefix(4), sealed: frame.dropFirst(4))
                if got.type != .data || got.body != Data("frame \(i)".utf8) { return "frame round trip \(i) failed" }
            }
            let sealed = try sealMessage(
                key: phoneSide.ctrlPhoneToMac, aad: hotspotAad(sessionId: vSession),
                plaintext: Data(#"{"ssid":"a","password":"b","host":"","port":1}"#.utf8))
            let info = try openHotspot(sealedBase64: sealed.base64EncodedString(),
                                       sessionId: vSession, key: macSide.ctrlPhoneToMac)
            if info.ssid != "a" || info.port != 1 { return "hotspot round trip failed" }
            return "Everything good, nice"
        } catch {
            return "self-test crashed: \(error)"
        }
    }
}
