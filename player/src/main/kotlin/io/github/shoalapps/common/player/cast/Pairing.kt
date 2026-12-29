package io.github.shoalapps.common.player.cast

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/** The code on the TV was wrong, or the TV no longer knows this phone. */
internal class PairingRefused(message: String) : IOException(message)

/** What's kept after pairing with a TV once, so its code is never asked for again. */
internal data class PairedKeys(val tvId: ByteArray, val tvKey: ByteArray, val phoneId: ByteArray, val phoneKey: ByteArray) {
    fun save(): String = listOf(tvId, tvKey, phoneId, phoneKey).joinToString(":") { it.hex() }
    override fun equals(other: Any?) = other is PairedKeys && other.save() == save()
    override fun hashCode() = save().hashCode()

    companion object {
        fun load(text: String?): PairedKeys? = text?.split(':')?.takeIf { it.size == 4 }
            ?.let { p -> runCatching { PairedKeys(p[0].unhex(), p[1].unhex(), p[2].unhex(), p[3].unhex()) }.getOrNull() }
    }
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun String.unhex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** Short tagged values, the form HomeKit's pairing messages take. */
internal object Tlv {
    const val METHOD = 0; const val ID = 1; const val SALT = 2; const val KEY = 3; const val PROOF = 4
    const val SEALED = 5; const val STEP = 6; const val ERROR = 7; const val SIGNATURE = 10; const val FLAGS = 19

    fun write(vararg values: Pair<Int, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        values.forEach { (tag, value) ->
            var at = 0
            do {
                val n = minOf(255, value.size - at)
                write(tag); write(n); write(value, at, n)
                at += n
            } while (at < value.size)
        }
    }.toByteArray()

    fun read(bytes: ByteArray): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        var at = 0
        while (at + 1 < bytes.size) {
            val tag = bytes[at].toInt() and 0xFF
            val n = bytes[at + 1].toInt() and 0xFF
            if (at + 2 + n > bytes.size) throw IOException("Pairing message cut short")
            // A long value comes in pieces with the same tag.
            out[tag] = (out[tag] ?: ByteArray(0)) + bytes.copyOfRange(at + 2, at + 2 + n)
            at += 2 + n
        }
        return out
    }
}

internal object Crypto {
    private val random = SecureRandom()
    fun random(size: Int) = ByteArray(size).also(random::nextBytes)

    fun sha512(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").run { parts.forEach(::update); digest() }

    fun derive(secret: ByteArray, salt: String, info: String): ByteArray = ByteArray(32).also {
        HKDFBytesGenerator(SHA512Digest()).run { init(HKDFParameters(secret, salt.toByteArray(), info.toByteArray())); generateBytes(it, 0, 32) }
    }

    fun seal(key: ByteArray, nonce: ByteArray, data: ByteArray, extra: ByteArray? = null) = cipher(true, key, nonce, data, extra)
    fun open(key: ByteArray, nonce: ByteArray, data: ByteArray, extra: ByteArray? = null) = cipher(false, key, nonce, data, extra)

    private fun cipher(sealing: Boolean, key: ByteArray, nonce: ByteArray, data: ByteArray, extra: ByteArray?): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(sealing, AEADParameters(KeyParameter(key), 128, ByteArray(12 - nonce.size) + nonce, extra))
        val out = ByteArray(cipher.getOutputSize(data.size))
        val n = cipher.processBytes(data, 0, data.size, out, 0)
        try { cipher.doFinal(out, n) } catch (e: org.bouncycastle.crypto.InvalidCipherTextException) { throw PairingRefused("The TV's answer couldn't be opened") }
        return out
    }

    fun sign(privateKey: ByteArray, data: ByteArray): ByteArray =
        Ed25519Signer().run { init(true, Ed25519PrivateKeyParameters(privateKey, 0)); update(data, 0, data.size); generateSignature() }

    fun signed(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean =
        publicKey.size == 32 && Ed25519Signer().run { init(false, Ed25519PublicKeyParameters(publicKey, 0)); update(data, 0, data.size); verifySignature(signature) }

    fun publicOf(privateKey: ByteArray): ByteArray = Ed25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded
}

/** Proves both sides know the code without sending it (SRP-6a, with HomeKit's numbers). */
internal class Srp(private val code: String, private val tvKey: ByteArray, private val salt: ByteArray) {
    private val a: BigInteger
    val publicKey: ByteArray
    val session: ByteArray
    val proof: ByteArray

    init {
        val b = BigInteger(1, tvKey)
        if (b.mod(N).signum() == 0) throw PairingRefused("The TV sent a key that can't be right")
        // A key with an empty first byte is written differently by different TVs, so none is used.
        var secret: BigInteger
        var mine: ByteArray
        do { secret = BigInteger(1, Crypto.random(32)); mine = G.modPow(secret, N).bytes() } while (mine.size != SIZE)
        a = secret
        publicKey = mine
        val u = BigInteger(1, Crypto.sha512(publicKey, padded(b)))
        val k = BigInteger(1, Crypto.sha512(N.bytes(), padded(G)))
        val x = BigInteger(1, Crypto.sha512(salt, Crypto.sha512("$USER:$code".toByteArray())))
        val shared = b.subtract(k.multiply(G.modPow(x, N))).mod(N).modPow(a.add(u.multiply(x)), N)
        session = Crypto.sha512(shared.bytes())
        val hashes = Crypto.sha512(N.bytes()).zip(Crypto.sha512(G.bytes())) { p, q -> (p.toInt() xor q.toInt()).toByte() }.toByteArray()
        proof = Crypto.sha512(hashes, Crypto.sha512(USER.toByteArray()), salt, publicKey, tvKey, session)
    }

    fun tvIsRight(tvProof: ByteArray) = MessageDigest.isEqual(tvProof, Crypto.sha512(publicKey, proof, session))

    companion object {
        private const val USER = "Pair-Setup"
        private const val SIZE = 384
        private val G = BigInteger.valueOf(5)
        /** The 3072-bit group from RFC 5054. */
        private val N = BigInteger(
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
                "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
                "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D" +
                "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
            16,
        )
        private fun BigInteger.bytes() = toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        private fun padded(value: BigInteger) = value.bytes().let { ByteArray(SIZE - it.size) + it }
    }
}

/** Everything after pairing is sealed, in pieces of up to 1024 bytes, each with its own count. */
internal class Sealed(private val outKey: ByteArray, private val inKey: ByteArray) {
    private var sent = 0L
    private var received = 0L

    fun seal(data: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        for (at in data.indices step PIECE) {
            val piece = data.copyOfRange(at, minOf(at + PIECE, data.size))
            val size = byteArrayOf(piece.size.toByte(), (piece.size shr 8).toByte())
            write(size)
            write(Crypto.seal(outKey, count(sent++), piece, size))
        }
    }.toByteArray()

    fun open(size: ByteArray, piece: ByteArray): ByteArray = Crypto.open(inKey, count(received++), piece, size)

    private fun count(n: Long) = ByteArray(8) { (n ushr (8 * it)).toByte() }

    companion object { const val PIECE = 1024 }
}

/**
 * HomeKit's pairing, as AirPlay uses it. [post] sends one message to a path and gives back the answer's
 * body; its last argument is the kind of pairing, 3 for good or 4 for this once.
 */
internal class Pairing(private val post: (path: String, body: ByteArray, kind: Int) -> ByteArray) {
    /** Asks the TV to show its code. */
    fun showCode() { post("/pair-pin-start", ByteArray(0), 3) }

    /** Pairs for good, with the code from the TV's screen. */
    fun pair(code: String): PairedKeys {
        val srp = exchange(code, 3)
        val phoneKey = Crypto.random(32)
        val phonePublic = Crypto.publicOf(phoneKey)
        val phoneId = java.util.UUID.randomUUID().toString().toByteArray()
        val key = Crypto.derive(srp.session, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
        val x = Crypto.derive(srp.session, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info")
        val mine = Tlv.write(Tlv.ID to phoneId, Tlv.KEY to phonePublic, Tlv.SIGNATURE to Crypto.sign(phoneKey, x + phoneId + phonePublic))
        val answer = ask("/pair-setup", 3, Tlv.STEP to byteArrayOf(5), Tlv.SEALED to Crypto.seal(key, "PS-Msg05".toByteArray(), mine))
        val theirs = Tlv.read(Crypto.open(key, "PS-Msg06".toByteArray(), answer.need(Tlv.SEALED)))
        val tvId = theirs.need(Tlv.ID)
        val tvKey = theirs.need(Tlv.KEY)
        val y = Crypto.derive(srp.session, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info")
        if (!Crypto.signed(tvKey, y + tvId + tvKey, theirs.need(Tlv.SIGNATURE))) throw PairingRefused("The TV's signature is wrong")
        return PairedKeys(tvId, tvKey, phoneId, phoneKey)
    }

    /** Many TVs let anyone on the network in with a code they all share. The secret lasts for this connection only. */
    fun once(): ByteArray = exchange("3939", 4).session

    /** Shows the TV that this is the phone it was paired with. Gives the secret for this connection. */
    fun verify(keys: PairedKeys): ByteArray {
        val private = X25519PrivateKeyParameters(Crypto.random(32), 0)
        val public = private.generatePublicKey().encoded
        val answer = ask("/pair-verify", 3, Tlv.STEP to byteArrayOf(1), Tlv.KEY to public)
        val tvPublic = answer.need(Tlv.KEY)
        if (tvPublic.size != 32) throw PairingRefused("The TV sent a key that can't be right")
        val shared = ByteArray(32)
        X25519Agreement().run { init(private); calculateAgreement(X25519PublicKeyParameters(tvPublic, 0), shared, 0) }
        val key = Crypto.derive(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
        val theirs = Tlv.read(Crypto.open(key, "PV-Msg02".toByteArray(), answer.need(Tlv.SEALED)))
        val tvId = theirs.need(Tlv.ID)
        if (!tvId.contentEquals(keys.tvId) || !Crypto.signed(keys.tvKey, tvPublic + tvId + public, theirs.need(Tlv.SIGNATURE)))
            throw PairingRefused("This isn't the TV that was paired")
        val mine = Tlv.write(Tlv.ID to keys.phoneId, Tlv.SIGNATURE to Crypto.sign(keys.phoneKey, public + keys.phoneId + tvPublic))
        ask("/pair-verify", 3, Tlv.STEP to byteArrayOf(3), Tlv.SEALED to Crypto.seal(key, "PV-Msg03".toByteArray(), mine))
        return shared
    }

    private fun exchange(code: String, kind: Int): Srp {
        val start = mutableListOf(Tlv.METHOD to byteArrayOf(0), Tlv.STEP to byteArrayOf(1))
        if (kind == 4) start += Tlv.FLAGS to byteArrayOf(0x10)
        val answer = ask("/pair-setup", kind, *start.toTypedArray())
        val srp = Srp(code, answer.need(Tlv.KEY), answer.need(Tlv.SALT))
        val proof = ask("/pair-setup", kind, Tlv.STEP to byteArrayOf(3), Tlv.KEY to srp.publicKey, Tlv.PROOF to srp.proof).need(Tlv.PROOF)
        if (!srp.tvIsRight(proof)) throw PairingRefused("The TV doesn't know the code either")
        return srp
    }

    private fun ask(path: String, kind: Int, vararg values: Pair<Int, ByteArray>): Map<Int, ByteArray> {
        val answer = Tlv.read(post(path, Tlv.write(*values), kind))
        answer[Tlv.ERROR]?.let { throw PairingRefused("The TV refused, error ${it.firstOrNull()}") }
        return answer
    }

    private fun Map<Int, ByteArray>.need(tag: Int) = this[tag] ?: throw PairingRefused("The TV left something out ($tag)")
}
