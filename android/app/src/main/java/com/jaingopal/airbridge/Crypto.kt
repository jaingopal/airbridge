package com.jaingopal.airbridge

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * All cryptography for AirBridge protocol v2 (PROTOCOL.md section 9).
 *
 *  - P-256 ECDH for the key exchange (one ephemeral key pair per BLE connection)
 *  - HKDF-SHA256 for the per-session keys and the 6-digit verification code
 *  - AES-256-GCM for the sealed "hotspot" message and for every TCP frame
 *
 * Only standard javax.crypto classes are used, so no extra libraries are needed.
 * [selfTest] checks everything against the test vectors in PROTOCOL.md section 12.
 */
object AirBridgeCrypto {

    const val PROTOCOL_VERSION = 2
    const val TAG_BYTES = 16
    private const val NONCE_BYTES = 12

    private val random = SecureRandom()

    private val curve: ECParameterSpec by lazy {
        val parameters = AlgorithmParameters.getInstance("EC")
        parameters.init(ECGenParameterSpec("secp256r1"))
        parameters.getParameterSpec(ECParameterSpec::class.java)
    }

    // ================================================================ keys

    /** One P-256 key pair. Make a new one for every BLE connection. */
    class EphemeralKey private constructor(
        val privateKey: PrivateKey,
        /** 65 bytes: 0x04 || X || Y (X9.63 uncompressed). This goes into "hello.pub". */
        val publicBytes: ByteArray
    ) {
        companion object {
            fun generate(): EphemeralKey {
                val generator = KeyPairGenerator.getInstance("EC")
                generator.initialize(ECGenParameterSpec("secp256r1"))
                val pair = generator.generateKeyPair()
                val w = (pair.public as ECPublicKey).w
                return EphemeralKey(pair.private, encodePoint(w.affineX, w.affineY))
            }

            /** For the "self-test" only: a key pair from known bytes. */
            fun fromRaw(privateScalar: ByteArray, publicBytes: ByteArray): EphemeralKey {
                val spec = ECPrivateKeySpec(BigInteger(1, privateScalar), curve)
                return EphemeralKey(KeyFactory.getInstance("EC").generatePrivate(spec), publicBytes)
            }
        }
    }

    /** The keys for ONE session. Derived by both devices as soon as the offer exists. */
    class SessionKeys(
        /** Seals the "hotspot" message (phone to Mac). */
        val ctrlPhoneToMac: ByteArray,
        /** TCP frames the Mac sends. */
        val dataMacToPhone: ByteArray,
        /** TCP frames the phone sends. */
        val dataPhoneToMac: ByteArray,
        /** The 6-digit code shown on both screens, like "308 834". */
        val code: String
    )

    private fun encodePoint(x: BigInteger, y: BigInteger): ByteArray =
        byteArrayOf(0x04) + to32(x) + to32(y)

    private fun to32(n: BigInteger): ByteArray {
        val raw = n.toByteArray()
        val trimmed = if (raw.size > 32) raw.copyOfRange(raw.size - 32, raw.size) else raw
        return ByteArray(32 - trimmed.size) + trimmed
    }

    /** Parses a peer's public key and checks that it really is a point on P-256. Throws if not. */
    fun decodePublicKey(bytes: ByteArray): PublicKey {
        require(bytes.size == 65 && bytes[0] == 0x04.toByte()) { "Not an uncompressed P-256 point" }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val p = (curve.curve.field as ECFieldFp).p
        require(x < p && y < p) { "Coordinate out of range" }
        // y^2 = x^3 + a*x + b (mod p)
        val left = y.modPow(BigInteger.valueOf(2), p)
        val right = x.modPow(BigInteger.valueOf(3), p)
            .add(curve.curve.a.multiply(x))
            .add(curve.curve.b)
            .mod(p)
        require(left == right) { "Point is not on the curve" }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve))
    }

    fun isValidPublicKey(bytes: ByteArray): Boolean = try {
        decodePublicKey(bytes)
        true
    } catch (e: Exception) {
        false
    }

    /**
     * Derives the session keys (PROTOCOL.md section 9.3).
     * @param weAreMac true on the Mac, false on the phone. It only decides the order of the two
     *                 public keys in the transcript (Mac first), so both sides get the same keys.
     * Throws if [sessionId] is not 32 hex characters or [peerPublic] is not a valid P-256 point.
     */
    fun deriveSession(
        sessionId: String,
        own: EphemeralKey,
        peerPublic: ByteArray,
        weAreMac: Boolean
    ): SessionKeys {
        val salt = hexToBytes(sessionId)
        require(salt.size == 16) { "session_id must be 32 hex characters" }

        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(own.privateKey)
        agreement.doPhase(decodePublicKey(peerPublic), true)
        val z = agreement.generateSecret()          // 32 bytes

        val macPub = if (weAreMac) own.publicBytes else peerPublic
        val phonePub = if (weAreMac) peerPublic else own.publicBytes
        val transcript = macPub + phonePub

        val prk = hmac(salt, z)                     // HKDF-Extract
        fun expand(label: String): ByteArray =      // HKDF-Expand, one 32-byte block
            hmac(prk, label.toByteArray(Charsets.US_ASCII) + transcript + byteArrayOf(1))

        val verify = expand("airbridge v2 verify")
        val number = (ByteBuffer.wrap(verify, 0, 4).int.toLong() and 0xFFFFFFFFL) % 1_000_000L
        val digits = String.format(Locale.US, "%06d", number)

        return SessionKeys(
            ctrlPhoneToMac = expand("airbridge v2 ctrl p2m"),
            dataMacToPhone = expand("airbridge v2 data m2p"),
            dataPhoneToMac = expand("airbridge v2 data p2m"),
            code = digits.substring(0, 3) + " " + digits.substring(3)
        )
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    // ================================================================ AES-256-GCM

    /** 12-byte nonce: four zero bytes, then an 8-byte big-endian counter. */
    fun frameNonce(counter: Long): ByteArray =
        ByteBuffer.allocate(NONCE_BYTES).putInt(0).putLong(counter).array()

    /** Returns ciphertext || 16-byte tag. */
    fun gcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    /** Input is ciphertext || tag. Throws javax.crypto.AEADBadTagException if anything was changed. */
    fun gcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed)
    }

    /**
     * Encrypts and decrypts the frames of ONE TCP connection (PROTOCOL.md section 8.2).
     * Each direction has its own key and its own counter, which starts at 0 and goes up by one
     * for every frame. The counter is never sent: it is the nonce.
     */
    class FrameCoder(sendKey: ByteArray, recvKey: ByteArray) {
        private val sendSpec = SecretKeySpec(sendKey, "AES")
        private val recvSpec = SecretKeySpec(recvKey, "AES")
        private val sendCipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val recvCipher = Cipher.getInstance("AES/GCM/NoPadding")
        private var sendCounter = 0L
        private var recvCounter = 0L

        fun seal(plaintext: ByteArray, aad: ByteArray): ByteArray {
            sendCipher.init(Cipher.ENCRYPT_MODE, sendSpec, GCMParameterSpec(TAG_BYTES * 8, frameNonce(sendCounter)))
            sendCounter++
            sendCipher.updateAAD(aad)
            return sendCipher.doFinal(plaintext)
        }

        fun open(sealed: ByteArray, aad: ByteArray): ByteArray {
            recvCipher.init(Cipher.DECRYPT_MODE, recvSpec, GCMParameterSpec(TAG_BYTES * 8, frameNonce(recvCounter)))
            recvCounter++
            recvCipher.updateAAD(aad)
            return recvCipher.doFinal(sealed)
        }
    }

    // ================================================================ the sealed "hotspot" message

    /** AAD for the sealed hotspot message: session_id (16 bytes) followed by the ASCII text "hotspot". */
    fun hotspotAad(sessionId: String): ByteArray =
        hexToBytes(sessionId) + "hotspot".toByteArray(Charsets.US_ASCII)

    /** Returns nonce(12) || ciphertext || tag(16). */
    fun sealMessage(
        key: ByteArray,
        aad: ByteArray,
        plaintext: ByteArray,
        nonce: ByteArray = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
    ): ByteArray = nonce + gcmSeal(key, nonce, aad, plaintext)

    fun openMessage(key: ByteArray, aad: ByteArray, sealed: ByteArray): ByteArray {
        require(sealed.size >= NONCE_BYTES + TAG_BYTES) { "Sealed message is too short" }
        return gcmOpen(
            key,
            sealed.copyOfRange(0, NONCE_BYTES),
            aad,
            sealed.copyOfRange(NONCE_BYTES, sealed.size)
        )
    }

    // ================================================================ hex helpers

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd number of hex characters" }
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    // ================================================================ self-test

    // Test vectors from PROTOCOL.md section 12.
    private const val V_MAC_PRIV = "12005f926c27cb63279a5bd1ab6f1b16f2da1190235ef584cb37d36460691c0c"
    private const val V_PHONE_PRIV = "f43589f4723fd6a852fec7a1805124b6bba177422794848e81005488e7b592d7"
    private const val V_MAC_PUB =
        "048636bc9c2f32d241b99802fbab9f873950cff5d5162ab519d633be0c69850a8c80ee19c158195af10724e9027a0e7708e569bb989941c0d0c964f0555efdd8bc"
    private const val V_PHONE_PUB =
        "04d214780b4d198400d4ba379864aa7d35b82c4c832a21624f7d5b99e92f5e58698607b5ffee927ccad42fd91ccabfde638613913c62b82c87c926ecee97fb6a71"
    private const val V_SESSION = "00112233445566778899aabbccddeeff"
    private const val V_K_CTRL = "4b37386fd46320ef471e6353d43c432925bfa573b5eaaf5c5e398ca769ca4b39"
    private const val V_K_M2P = "98f983e34d17a5d707856476d814e5bb0cea98b3006b108cef5d3a4874ec9bbf"
    private const val V_K_P2M = "cacb7eb5c1488e28b38d68d2a353c6126eeb3d04d0aa777b588eaac625a7042e"
    private const val V_CODE = "308 834"
    private const val V_FRAME1 = "3f1da9d60ad1fadb036cc0b4cc0bd12840adc39876b8ffff481f8c41"
    private const val V_FRAME2 = "1d015ded16ed8672e411766fa1e35db2b9d9858dad08dd38d0b52f107572fe011d"
    private const val V_HOTSPOT =
        "000102030405060708090a0bc283263b453a1b7f5c6e73abab7b740dea091292b6aeaf55c18bb1e1b42191744111cd9de4b4ecea49ebed8dd6eb1093d5cb5bf5af0277fa8c3045e89b17bcd2fc619d98434b88062f1a1800a9d8966c36ecca7bf07b2a69d5d2b384d9eb3afe477120e4b49d805a0d7fce"

    /** Returns null if every test vector is reproduced, otherwise a description of the first mismatch. */
    fun selfTest(): String? = try {
        val mac = EphemeralKey.fromRaw(hexToBytes(V_MAC_PRIV), hexToBytes(V_MAC_PUB))
        val phone = EphemeralKey.fromRaw(hexToBytes(V_PHONE_PRIV), hexToBytes(V_PHONE_PUB))

        // Both sides must arrive at the same keys.
        val macSide = deriveSession(V_SESSION, mac, hexToBytes(V_PHONE_PUB), weAreMac = true)
        val phoneSide = deriveSession(V_SESSION, phone, hexToBytes(V_MAC_PUB), weAreMac = false)

        fun check(name: String, actual: String, expected: String): String? =
            if (actual == expected) null else "$name: got $actual"

        listOfNotNull(
            check("k_ctrl_p2m (phone)", bytesToHex(phoneSide.ctrlPhoneToMac), V_K_CTRL),
            check("k_data_m2p (phone)", bytesToHex(phoneSide.dataMacToPhone), V_K_M2P),
            check("k_data_p2m (phone)", bytesToHex(phoneSide.dataPhoneToMac), V_K_P2M),
            check("code (phone)", phoneSide.code, V_CODE),
            check("code (mac side)", macSide.code, V_CODE),
            check("k_data_m2p (mac side)", bytesToHex(macSide.dataMacToPhone), V_K_M2P),
            // One DATA frame, Mac to phone, counter 0.
            check(
                "frame 1",
                bytesToHex(
                    gcmSeal(
                        phoneSide.dataMacToPhone, frameNonce(0), hexToBytes("0000001c"),
                        hexToBytes("0268656c6c6f20776f726c64")
                    )
                ),
                V_FRAME1
            ),
            // One AUTH frame, phone to Mac, counter 0.
            check(
                "frame 2",
                bytesToHex(
                    gcmSeal(
                        phoneSide.dataPhoneToMac, frameNonce(0), hexToBytes("00000021"),
                        hexToBytes("0100112233445566778899aabbccddeeff")
                    )
                ),
                V_FRAME2
            ),
            // The sealed hotspot message, with the fixed nonce from the vector.
            check(
                "sealed hotspot",
                bytesToHex(
                    sealMessage(
                        phoneSide.ctrlPhoneToMac, hotspotAad(V_SESSION),
                        """{"ssid":"DIRECT-S4-AirBridge","password":"k9s2Xm4Pq7Wd","host":"192.168.49.1","port":47213}"""
                            .toByteArray(Charsets.UTF_8),
                        hexToBytes("000102030405060708090a0b")
                    )
                ),
                V_HOTSPOT
            )
        ).firstOrNull() ?: "Everything good, nice"
    } catch (e: Exception) {
        "self-test crashed: ${e.javaClass.simpleName}: ${e.message}"
    }
}