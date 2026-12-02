package home.kiosk

/**
 * Home Assistant's end of the handshake, for tests: the same Noise state machine as [EspNoiseResponder] driven from
 * the initiator side. Its first message is checked against bytes the real library produced (EspNoiseTest).
 */
class EspNoiseInitiator(psk: ByteArray, private val ephemeralPriv: ByteArray = espRandom32()) {
    private val sym = NoiseSymmetric().also { it.mixKeyAndHash(psk) }
    private var send: NoiseCipher? = null
    private var recv: NoiseCipher? = null

    /** e + tag. */
    fun writeMsg1(): ByteArray {
        val pub = x25519Public(ephemeralPriv)
        sym.mixHash(pub)
        sym.mixKey(pub)
        return pub + sym.encryptAndHash(ByteArray(0))
    }

    /** The responder's reply; false if its tag doesn't verify. */
    fun readMsg2(msg: ByteArray): Boolean {
        if (msg.size < 48) return false
        val re = msg.copyOfRange(0, 32)
        sym.mixHash(re)
        sym.mixKey(re)
        sym.mixKey(x25519(ephemeralPriv, re))
        try { sym.decryptAndHash(msg.copyOfRange(32, msg.size)) } catch (e: EspProtocolException) { return false }
        val (c1, c2) = sym.split()
        send = c1; recv = c2
        return true
    }

    fun encrypt(plain: ByteArray) = send!!.encrypt(plain)
    fun decrypt(cipher: ByteArray) = recv!!.decrypt(cipher)
}
