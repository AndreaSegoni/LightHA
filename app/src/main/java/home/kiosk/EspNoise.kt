package home.kiosk

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.math.ec.rfc7748.X25519
import org.bouncycastle.util.encoders.Base64
import java.security.SecureRandom

/*
 * ESPHome's encrypted API: Noise_NNpsk0_25519_ChaChaPoly_SHA256, responder side. Only the Noise state machine is
 * written here (MixHash, MixKey, HKDF, Split); X25519, ChaCha20-Poly1305, SHA-256 and HMAC are BouncyCastle's.
 * Pure JVM (no android.*), and checked against bytes a real Noise library produced (EspGolden).
 */

const val ESP_NOISE_PROTOCOL = "Noise_NNpsk0_25519_ChaChaPoly_SHA256"

/** ESPHome mixes this into every handshake: "NoiseAPIInit" and two zero bytes. */
private val PROLOGUE = "NoiseAPIInit".toByteArray(Charsets.US_ASCII) + byteArrayOf(0, 0)
private const val TAG_BYTES = 16
private const val KEY_BYTES = 32

internal fun espRandom32() = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

internal fun x25519Public(priv: ByteArray) = ByteArray(KEY_BYTES).also { X25519.scalarMultBase(priv, 0, it, 0) }

internal fun x25519(priv: ByteArray, peer: ByteArray): ByteArray {
    val out = ByteArray(KEY_BYTES)
    X25519.scalarMult(priv, 0, peer, 0, out, 0)
    // An all-zero result means the peer sent a low-order point: no real key exchange happened.
    if (out.all { it == 0.toByte() }) throw EspProtocolException("Bad Noise public key")
    return out
}

private fun sha256(vararg parts: ByteArray): ByteArray {
    val d = SHA256Digest()
    for (p in parts) d.update(p, 0, p.size)
    return ByteArray(d.digestSize).also { d.doFinal(it, 0) }
}

private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
    val m = HMac(SHA256Digest())
    m.init(KeyParameter(key))
    for (p in parts) m.update(p, 0, p.size)
    return ByteArray(m.macSize).also { m.doFinal(it, 0) }
}

/** Noise HKDF: [count] (2 or 3) outputs from chaining key [ck] and input [ikm]. */
private fun hkdf(ck: ByteArray, ikm: ByteArray, count: Int): List<ByteArray> {
    val temp = hmac(ck, ikm)
    val o1 = hmac(temp, byteArrayOf(1))
    val o2 = hmac(temp, o1, byteArrayOf(2))
    return if (count == 2) listOf(o1, o2) else listOf(o1, o2, hmac(temp, o2, byteArrayOf(3)))
}

/** ChaChaPoly nonce: 4 zero bytes, then the counter as 8 little-endian bytes. */
private fun nonce(n: Long) = ByteArray(12).also { for (i in 0..7) it[4 + i] = (n ushr (8 * i)).toByte() }

/** One ChaCha20-Poly1305 call; a bad tag (or a too-short input) throws [EspProtocolException]. */
private fun aead(encrypt: Boolean, key: ByteArray, n: Long, ad: ByteArray, input: ByteArray): ByteArray {
    if (!encrypt && input.size < TAG_BYTES) throw EspProtocolException("Noise message too short")
    val c = ChaCha20Poly1305()
    c.init(encrypt, AEADParameters(KeyParameter(key), TAG_BYTES * 8, nonce(n), ad))
    val out = ByteArray(c.getOutputSize(input.size))
    try {
        var len = c.processBytes(input, 0, input.size, out, 0)
        len += c.doFinal(out, len)
        return out.copyOf(len)
    } catch (e: InvalidCipherTextException) {
        throw EspProtocolException("Noise authentication failed")
    }
}

/** One direction of the transport phase: a key and a message counter. */
internal class NoiseCipher(private val key: ByteArray) {
    private var n = 0L
    fun encrypt(plain: ByteArray) = aead(true, key, n, ByteArray(0), plain).also { n++ }
    fun decrypt(cipher: ByteArray) = aead(false, key, n, ByteArray(0), cipher).also { n++ }
}

/** Noise's SymmetricState (spec rev 34, section 5.2), shared by both ends so tests can play the client. */
internal class NoiseSymmetric {
    private var h = sha256(ESP_NOISE_PROTOCOL.toByteArray(Charsets.US_ASCII)) // the name is over 32 bytes, so it's hashed
    private var ck = h
    private var k: ByteArray? = null
    private var n = 0L

    init { mixHash(PROLOGUE) }

    fun mixHash(data: ByteArray) { h = sha256(h, data) }

    fun mixKey(ikm: ByteArray) {
        val o = hkdf(ck, ikm, 2)
        ck = o[0]; k = o[1]; n = 0
    }

    /** What the "psk" token does. */
    fun mixKeyAndHash(ikm: ByteArray) {
        val o = hkdf(ck, ikm, 3)
        ck = o[0]; mixHash(o[1]); k = o[2]; n = 0
    }

    fun encryptAndHash(plain: ByteArray): ByteArray {
        val key = k ?: return plain.also { mixHash(it) }
        return aead(true, key, n, h, plain).also { n++; mixHash(it) }
    }

    fun decryptAndHash(cipher: ByteArray): ByteArray {
        val key = k ?: return cipher.also { mixHash(it) }
        return aead(false, key, n, h, cipher).also { n++; mixHash(cipher) }
    }

    /** The two transport ciphers: first is the initiator's sending one, second the responder's. */
    fun split(): Pair<NoiseCipher, NoiseCipher> {
        val o = hkdf(ck, ByteArray(0), 2)
        return NoiseCipher(o[0]) to NoiseCipher(o[1])
    }
}

/**
 * The tablet's end of an ESPHome Noise handshake. [psk] is the stored key, or 32 zero bytes when HA is provisioning
 * one. [ephemeralPriv] is only injectable so tests can reproduce a recorded handshake.
 */
class EspNoiseResponder(psk: ByteArray, private val ephemeralPriv: ByteArray = espRandom32()) {
    private val sym = NoiseSymmetric().also { it.mixKeyAndHash(psk) } // psk0: before the first message
    private var remoteEphemeral: ByteArray? = null
    private var recv: NoiseCipher? = null
    private var send: NoiseCipher? = null

    /** The client's first message (e + 16-byte tag). False means the tag didn't verify: wrong key. */
    fun readMsg1(msg: ByteArray): Boolean {
        if (msg.size < KEY_BYTES + TAG_BYTES) return false
        val re = msg.copyOfRange(0, KEY_BYTES)
        sym.mixHash(re)
        sym.mixKey(re) // with a psk, e is mixed into the key as well
        try { sym.decryptAndHash(msg.copyOfRange(KEY_BYTES, msg.size)) } catch (e: EspProtocolException) { return false }
        remoteEphemeral = re
        return true
    }

    /** Our reply (e + tag), after which the transport ciphers are ready. */
    fun writeMsg2(): ByteArray {
        val re = remoteEphemeral ?: throw IllegalStateException("readMsg1 first")
        val pub = x25519Public(ephemeralPriv)
        sym.mixHash(pub)
        sym.mixKey(pub)
        sym.mixKey(x25519(ephemeralPriv, re))
        val out = pub + sym.encryptAndHash(ByteArray(0))
        val (c1, c2) = sym.split()
        recv = c1; send = c2 // the responder reads with the first, writes with the second
        return out
    }

    fun encrypt(plain: ByteArray): ByteArray = (send ?: throw IllegalStateException("handshake not finished")).encrypt(plain)
    fun decrypt(cipher: ByteArray): ByteArray = (recv ?: throw IllegalStateException("handshake not finished")).decrypt(cipher)
}

/** A key as HA hands it over (base64 text of 32 bytes), or null if it isn't one. */
fun espKeyFromText(text: String): ByteArray? {
    if (text.length != 44) return null
    val raw = try { Base64.decode(text) } catch (e: Exception) { return null }
    return raw.takeIf { it.size == KEY_BYTES && Base64.toBase64String(it) == text }
}

fun espKeyToText(key: ByteArray): String = Base64.toBase64String(key)

/** Noise frame: 0x01, 2-byte big-endian length, payload (not a varint, unlike plaintext frames). */
fun espNoiseFrame(payload: ByteArray): ByteArray =
    byteArrayOf(1, (payload.size ushr 8).toByte(), payload.size.toByte()) + payload

/** What a client gets for a wrong key or a plaintext attempt: a frame holding 0x01 and a reason. */
fun espNoiseReject(reason: String) = espNoiseFrame(byteArrayOf(1) + reason.toByteArray(Charsets.US_ASCII))

/** Sent first: the chosen protocol (0x01), the device name and its MAC as lowercase hex, each NUL-terminated. */
fun espNoiseServerHello(id: EspIdentity) =
    espNoiseFrame(byteArrayOf(1) + id.name.toByteArray() + byteArrayOf(0) + id.mac.replace(":", "").lowercase().toByteArray() + byteArrayOf(0))
