import android.util.Base64
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Frame type bytes (spec section 6). They travel INSIDE the encrypted plaintext. */
object FrameType {
    const val AUTH = 0x01
    const val DATA = 0x02
    const val END = 0x03
    const val RESULT = 0x04
}

// ---------------------------------------------------------------------------------------
// Session: ECDH + HKDF + SAS + link_ready sealing. One instance per BLE connection.
// ---------------------------------------------------------------------------------------
class AirBridgeSession {
    private val keyPair: KeyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private val rng = SecureRandom()
    private var shared: ByteArray? = null

    var ctrlKey: SecretKeySpec? = null; private set   // "airbridge v1 control"
    var dataKey: SecretKeySpec? = null; private set   // "airbridge v1 data"
    private var codeKey: ByteArray? = null            // "airbridge v1 verify"

    /** Goes into the hello message. Uncompressed X9.63, 65 bytes, Base64 (standard, padded). */
    val pubBase64: String
        get() = Base64.encodeToString(toX963(keyPair.public as ECPublicKey), Base64.NO_WRAP)

    /** Call when the peer's hello arrives. */
    fun setPeerPub(base64: String) {
        val raw = Base64.decode(base64, Base64.DEFAULT)
        require(raw.size == 65 && raw[0] == 0x04.toByte()) { "bad pub" }
        val point = ECPoint(
            BigInteger(1, raw.copyOfRange(1, 33)),
            BigInteger(1, raw.copyOfRange(33, 65))
        )
        val params = (keyPair.public as ECPublicKey).params
        val peer = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
        shared = KeyAgreement.getInstance("ECDH").apply {
            init(keyPair.private)
            doPhase(peer, true)
        }.generateSecret()                                // raw 32-byte X coordinate
    }

    /** Call once session_id is known. Derives all three keys. */
    fun setSessionId(hex: String) {
        val z = checkNotNull(shared) { "peer pub not set" }
        require(hex.matches(Regex("[0-9a-f]{32}"))) { "bad session_id" }
        val salt = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } // RAW bytes
        ctrlKey = SecretKeySpec(hkdf(z, salt, "airbridge v1 control"), "AES")
        dataKey = SecretKeySpec(hkdf(z, salt, "airbridge v1 data"), "AES")
        codeKey = hkdf(z, salt, "airbridge v1 verify")
    }

    /** 6-digit SAS, e.g. "123 456". Show it next to the offer on both devices. */
    val verificationCode: String?
        get() {
            val b = codeKey ?: return null
            val i = ((b[0].toLong() and 0xFF) shl 24) or ((b[1].toLong() and 0xFF) shl 16) or
                    ((b[2].toLong() and 0xFF) shl 8) or (b[3].toLong() and 0xFF)
            val code = i % 1_000_000
            return String.format(Locale.ROOT, "%03d %03d", code / 1000, code % 1000)
        }

    // link_ready: Base64( nonce(12) || ciphertext || tag(16) ), random nonce per message.

    fun sealControl(plain: ByteArray): String {
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, checkNotNull(ctrlKey), GCMParameterSpec(128, iv))
        return Base64.encodeToString(iv + c.doFinal(plain), Base64.NO_WRAP)
    }

    fun openControl(base64: String): ByteArray {
        val data = Base64.decode(base64, Base64.DEFAULT)
        require(data.size >= 28) { "too short" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, checkNotNull(ctrlKey), GCMParameterSpec(128, data.copyOfRange(0, 12)))
        return c.doFinal(data.copyOfRange(12, data.size))   // throws AEADBadTagException if tampered
    }

    // --- helpers ---

    private fun toX963(pub: ECPublicKey): ByteArray =
        byteArrayOf(0x04) + fixed32(pub.w.affineX) + fixed32(pub.w.affineY)

    /** BigInteger.toByteArray() can be 31, 32 or 33 bytes. X9.63 needs exactly 32. */
    private fun fixed32(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    /** HKDF-SHA256 (RFC 5869), one output block = 32 bytes. */
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info.toByteArray(Charsets.UTF_8))
        mac.update(0x01.toByte())
        return mac.doFinal()
    }
}

// ---------------------------------------------------------------------------------------
// TCP frames (spec section 6)
//
// Frame on the wire: u32 BE length N || ciphertext (N-16) || tag (16)
// Plaintext inside:  type (1 byte) || body
// Nonce: direction (4 bytes BE) || counter (8 bytes BE), counter starts at 0 per direction.
// The receiver uses its OWN counter, never a value read from the wire.
// ---------------------------------------------------------------------------------------
class FrameCipher(private val key: SecretKeySpec, isMac: Boolean = false) {
    companion object {
        /** 1 type byte + up to 64 KiB of data + 16 byte tag. Anything bigger is rejected. */
        const val MAX_FRAME_LENGTH = 1 + 64 * 1024 + 16
    }

    // Mac -> Android = 0, Android -> Mac = 1. On Android, isMac = false.
    private val sendDir = if (isMac) 0 else 1
    private val recvDir = 1 - sendDir
    private var sendCounter = 0L
    private var recvCounter = 0L

    private fun nonce(dir: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(dir).putLong(counter).array()   // big-endian by default

    /** Returns the complete frame (length prefix included), ready to write to the socket. */
    fun seal(type: Int, body: ByteArray): ByteArray {
        val plain = byteArrayOf(type.toByte()) + body
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(sendDir, sendCounter)))
        val ctAndTag = c.doFinal(plain)                                // ciphertext || tag
        sendCounter++
        return ByteBuffer.allocate(4).putInt(ctAndTag.size).array() + ctAndTag
    }

    /**
     * `frameBody` is what follows the 4-byte length: ciphertext || tag.
     * Check the length against MAX_FRAME_LENGTH BEFORE reading that many bytes from the socket.
     */
    fun open(frameBody: ByteArray): Pair<Int, ByteArray> {
        require(frameBody.size in 17..MAX_FRAME_LENGTH) { "bad frame length" }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(recvDir, recvCounter)))
        val plain = c.doFinal(frameBody)                               // throws if tampered
        recvCounter++                                                  // only after success
        return Pair(plain[0].toInt() and 0xFF, plain.copyOfRange(1, plain.size))
    }
}