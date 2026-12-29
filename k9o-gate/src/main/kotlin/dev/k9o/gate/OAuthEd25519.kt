package dev.k9o.gate

import java.math.BigInteger
import java.security.MessageDigest

/*
 * Ed25519 signature verification (RFC 8032, section 5.1.7) on `BigInteger`. It is the only Ed25519 code the package uses, on
 * every platform. The providers of `java.security` cannot be relied on for it: Android 14 has no Ed25519 `KeyFactory`, and
 * on Android 15 and 16 the only one is the Android Keystore's, which refuses every public key from outside the Keystore.
 * So no provider is asked, neither first nor as a fallback, and the only `java.security` call is the SHA-512 digest. It
 * verifies only: nothing here handles a private key, so no part of it needs to run in constant time. The tests check it
 * against the RFC 8032 vectors, the Wycheproof vectors and the JDK's own implementation.
 *
 * `refusal` names why a key or signature is refused. Refused, in this order: a signature that is not 64 bytes, a key
 * that is not 32 bytes, a key that is not the canonical encoding of a point on the curve, a key of small order (one
 * signature can verify for any message under such a key), an R that is not the canonical encoding of a point on the
 * curve, and an S that is not below the group order L. What is left is the cofactorless equation [S]B = R + [k]A,
 * compared as the canonical encoding of [S]B - [k]A with R.
 */
internal object Ed25519Verify {
    /** Why a key or signature is refused before the verification equation is evaluated. */
    enum class Refusal { SIGNATURE_LENGTH, KEY_LENGTH, KEY_ENCODING, KEY_SMALL_ORDER, R_ENCODING, S_RANGE }

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665).mod(P).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val TWO_D: BigInteger = D.shiftLeft(1).mod(P)
    private val SQRT_M1: BigInteger = BigInteger.valueOf(2).modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    /** The base point, decoded from its standard encoding (y = 4/5, x even). */
    private val BASE: Point by lazy {
        val enc = ByteArray(32) { 0x66 }
        enc[0] = 0x58
        decode(enc) ?: throw IllegalStateException("base point")
    }

    private fun littleEndian(bytes: ByteArray, from: Int, to: Int): BigInteger {
        val be = ByteArray(to - from) { bytes[to - 1 - it] }
        return BigInteger(1, be)
    }

    private fun toLittleEndian(v: BigInteger, size: Int): ByteArray {
        val out = ByteArray(size)
        val be = v.toByteArray()
        // `toByteArray` is big-endian and may carry a leading sign byte.
        var i = 0
        var j = be.size - 1
        while (j >= 0 && i < size) out[i++] = be[j--]
        return out
    }

    private fun decode(enc: ByteArray): Point? {
        if (enc.size != 32) return null
        val sign = (enc[31].toInt() ushr 7) and 1
        val clean = enc.copyOf()
        clean[31] = (clean[31].toInt() and 0x7f).toByte()
        val y = littleEndian(clean, 0, 32)
        if (y >= P) return null
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val x2 = u.multiply(v.modInverse(P)).mod(P)
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).mod(P) != x2) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).mod(P) != x2) return null
        if (x.signum() == 0 && sign == 1) return null
        if (x.testBit(0) != (sign == 1)) x = P.subtract(x).mod(P)
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun encode(pt: Point): ByteArray {
        val zi = pt.z.modInverse(P)
        val x = pt.x.multiply(zi).mod(P)
        val y = pt.y.multiply(zi).mod(P)
        val out = toLittleEndian(y, 32)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun add(a: Point, b: Point): Point {
        val aa = a.y.subtract(a.x).multiply(b.y.subtract(b.x)).mod(P)
        val bb = a.y.add(a.x).multiply(b.y.add(b.x)).mod(P)
        val cc = a.t.multiply(TWO_D).multiply(b.t).mod(P)
        val dd = a.z.shiftLeft(1).multiply(b.z).mod(P)
        val e = bb.subtract(aa)
        val f = dd.subtract(cc)
        val g = dd.add(cc)
        val h = bb.add(aa)
        return Point(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun negate(a: Point) = Point(P.subtract(a.x).mod(P), a.y, a.z, P.subtract(a.t).mod(P))

    private fun multiply(s: BigInteger, pt: Point): Point {
        var q = IDENTITY
        var addend = pt
        for (i in 0 until s.bitLength()) {
            if (s.testBit(i)) q = add(q, addend)
            addend = add(addend, addend)
        }
        return q
    }

    private fun isSmallOrder(p: Point): Boolean {
        val q = multiply(BigInteger.valueOf(8), p)
        return q.x.mod(P).signum() == 0 && q.y.subtract(q.z).mod(P).signum() == 0
    }

    /** The first check that [publicKey] or [signature] fails, or null when the verification equation may be evaluated. */
    fun refusal(publicKey: ByteArray, signature: ByteArray): Refusal? {
        if (signature.size != 64) return Refusal.SIGNATURE_LENGTH
        if (publicKey.size != 32) return Refusal.KEY_LENGTH
        val a = decode(publicKey) ?: return Refusal.KEY_ENCODING
        if (isSmallOrder(a)) return Refusal.KEY_SMALL_ORDER
        if (decode(signature.copyOfRange(0, 32)) == null) return Refusal.R_ENCODING
        if (littleEndian(signature, 32, 64) >= L) return Refusal.S_RANGE
        return null
    }

    /** True only when [signature] (64 bytes) is a valid Ed25519 signature of [message] under the 32-byte public key. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (refusal(publicKey, signature) != null) return false
        val a = decode(publicKey) ?: return false
        val rBytes = signature.copyOfRange(0, 32)
        val s = littleEndian(signature, 32, 64)
        val sha = MessageDigest.getInstance("SHA-512")
        sha.update(rBytes)
        sha.update(publicKey)
        val k = littleEndian(sha.digest(message), 0, 64).mod(L)
        val check = add(multiply(s, BASE), multiply(k, negate(a)))
        return MessageDigest.isEqual(encode(check), rBytes)
    }
}
