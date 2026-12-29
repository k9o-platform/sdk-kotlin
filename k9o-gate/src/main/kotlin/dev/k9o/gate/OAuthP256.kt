package dev.k9o.gate

import java.math.BigInteger
import java.security.MessageDigest

/*
 * ECDSA P-256 with SHA-256 signature verification (FIPS 186-5, section 6.4.2) on `BigInteger`. The elliptic-curve
 * providers of `java.security` do not all give the same answer for the same signature: some builds refuse valid signatures
 * whose point has an x-coordinate at or above the group order. So the answer is computed here, on every platform, and no
 * provider is asked, neither first nor as a fallback. The only `java.security` call is the SHA-256 digest.
 *
 * It verifies only: the key, the message and the signature are all public and nothing here handles a private key, so no
 * part of it needs to run in constant time, and it does not. Do not reuse this arithmetic for signing or key agreement.
 *
 * The public key must be a point on the curve with both coordinates below p (the curve has cofactor 1, so every such
 * point has order n, and the point at infinity has no x and y to pass in). r and s must be in 1..n-1.
 */
internal object P256Verify {
    private val P = BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16)
    private val N = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)
    private val B = BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16)
    private val THREE: BigInteger = BigInteger.valueOf(3)

    /** Jacobian coordinates: x = X/Z^2, y = Y/Z^3. Z = 0 is the point at infinity. */
    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger) {
        val isInfinity: Boolean get() = z.signum() == 0
    }

    private val INFINITY = Point(BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    private val G = Point(
        BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16),
        BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16),
        BigInteger.ONE,
    )

    /** A checked public key: only [publicKey] makes one. */
    class PublicKey internal constructor(internal val x: BigInteger, internal val y: BigInteger)

    /** The two integers of a signature, as parsed: their range is checked by [verify]. */
    class RawSignature internal constructor(internal val r: BigInteger, internal val s: BigInteger)

    /** The key with these affine coordinates, or null when one is out of range or the point is not on the curve. */
    fun publicKey(x: BigInteger, y: BigInteger): PublicKey? {
        if (x.signum() < 0 || y.signum() < 0 || x >= P || y >= P) return null
        // y^2 = x^3 - 3x + b (mod p). (0, 0) is not a solution, so it cannot stand for the point at infinity.
        val rhs = x.multiply(x).subtract(THREE).multiply(x).add(B).mod(P)
        return if (y.multiply(y).mod(P) == rhs) PublicKey(x, y) else null
    }

    /** R || S, 32 big-endian bytes each (the JWS form, IEEE P1363), or null for any other length. */
    fun parseP1363(signature: ByteArray): RawSignature? {
        if (signature.size != 64) return null
        return RawSignature(BigInteger(1, signature.copyOfRange(0, 32)), BigInteger(1, signature.copyOfRange(32, 64)))
    }

    /**
     * SEQUENCE { INTEGER r, INTEGER s } in strict DER, or null. One spelling per signature: short-form lengths only (a
     * P-256 signature never needs more), minimal non-negative integers, and nothing left over inside or after the sequence.
     */
    fun parseDer(signature: ByteArray): RawSignature? {
        // 2 + 2 * (2 + 33) is the longest, 2 + 2 * (2 + 1) the shortest.
        if (signature.size < 8 || signature.size > 72) return null
        if (signature[0].toInt() != 0x30 || signature[1].toInt() != signature.size - 2) return null
        val rEnd = derIntegerEnd(signature, 2) ?: return null
        val sEnd = derIntegerEnd(signature, rEnd) ?: return null
        if (sEnd != signature.size) return null
        return RawSignature(BigInteger(signature.copyOfRange(4, rEnd)), BigInteger(signature.copyOfRange(rEnd + 2, sEnd)))
    }

    /** The index after the INTEGER that starts at [at], or null when it is not a minimal, non-negative one of at most 33 bytes. */
    private fun derIntegerEnd(b: ByteArray, at: Int): Int? {
        if (b.size - at < 3 || b[at].toInt() != 0x02) return null
        val length = b[at + 1].toInt() // a long-form length is negative here
        val start = at + 2
        if (length < 1 || length > 33 || length > b.size - start) return null
        if (b[start] < 0) return null
        if (length > 1 && b[start].toInt() == 0 && b[start + 1] >= 0) return null
        return start + length
    }

    /** True only when [signature] is a valid signature of the SHA-256 digest of [message] under [key]. */
    fun verify(key: PublicKey, message: ByteArray, signature: RawSignature): Boolean {
        val r = signature.r
        val s = signature.s
        if (r.signum() <= 0 || s.signum() <= 0 || r >= N || s >= N) return false
        val e = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(message))
        val w = s.modInverse(N)
        val sum = multiplyAdd(e.multiply(w).mod(N), r.multiply(w).mod(N), Point(key.x, key.y, BigInteger.ONE))
        if (sum.isInfinity) return false
        val zi = sum.z.modInverse(P)
        // The x-coordinate is a number below p, which is above n: it is reduced mod n before the comparison with r.
        return sum.x.multiply(zi).multiply(zi).mod(P).mod(N) == r
    }

    /** [u1]G + [u2]Q. */
    private fun multiplyAdd(u1: BigInteger, u2: BigInteger, q: Point): Point {
        val gq = add(G, q)
        var acc = INFINITY
        for (i in maxOf(u1.bitLength(), u2.bitLength()) - 1 downTo 0) {
            acc = double(acc)
            val g = u1.testBit(i)
            val k = u2.testBit(i)
            if (g && k) acc = add(acc, gq) else if (g) acc = add(acc, G) else if (k) acc = add(acc, q)
        }
        return acc
    }

    private fun double(a: Point): Point {
        if (a.isInfinity) return a // no point of P-256 has y = 0, so doubling anything else is never infinity
        val zz = a.z.multiply(a.z).mod(P)
        val yy = a.y.multiply(a.y).mod(P)
        val xyy4 = a.x.multiply(yy).shiftLeft(2).mod(P)
        val m = a.x.subtract(zz).multiply(a.x.add(zz)).multiply(THREE).mod(P) // 3x^2 + az^4 with a = -3
        val x = m.multiply(m).subtract(xyy4.shiftLeft(1)).mod(P)
        val y = m.multiply(xyy4.subtract(x)).subtract(yy.multiply(yy).shiftLeft(3)).mod(P)
        return Point(x, y, a.y.multiply(a.z).shiftLeft(1).mod(P))
    }

    /** Complete: infinity on either side, equal points and opposite points are all handled. */
    private fun add(a: Point, b: Point): Point {
        if (a.isInfinity) return b
        if (b.isInfinity) return a
        val zza = a.z.multiply(a.z).mod(P)
        val zzb = b.z.multiply(b.z).mod(P)
        val ua = a.x.multiply(zzb).mod(P)
        val sa = a.y.multiply(zzb).multiply(b.z).mod(P)
        val h = b.x.multiply(zza).subtract(ua).mod(P)
        val m = b.y.multiply(zza).multiply(a.z).subtract(sa).mod(P)
        if (h.signum() == 0) return if (m.signum() == 0) double(a) else INFINITY
        val hh = h.multiply(h).mod(P)
        val hhh = hh.multiply(h).mod(P)
        val v = ua.multiply(hh).mod(P)
        val x = m.multiply(m).subtract(hhh).subtract(v.shiftLeft(1)).mod(P)
        val y = m.multiply(v.subtract(x)).subtract(sa.multiply(hhh)).mod(P)
        return Point(x, y, h.multiply(a.z).multiply(b.z).mod(P))
    }
}
