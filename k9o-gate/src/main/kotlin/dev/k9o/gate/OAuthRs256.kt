package dev.k9o.gate

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Verification for RS256: RSASSA-PKCS1-v1_5 with SHA-256 (RFC 8017, section 8.2.2), the same on every platform. The
 * providers of `java.security` do not all give the same answer for the same signature: some accept a DigestInfo that leaves
 * out the NULL parameter, and some platforms accept a signature that is not below the modulus. So no provider is asked,
 * neither first nor as a fallback, and the only `java.security` call is the SHA-256 digest.
 *
 * The check is a comparison: the one encoded message that is right for this message and key size is built in full and
 * compared with the whole of the decoded block. The decoded block is never parsed or searched, so there is no parser for a
 * forged padding to mislead. Everything here is public (a public key, a token, a signature), so the code does not try to run
 * in constant time.
 */
internal object Rs256Verify {
    /** DigestInfo for SHA-256 up to the digest itself: the algorithm identifier with its NULL parameter. */
    private val DIGEST_INFO = byteArrayOf(
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20,
    )
    private const val DIGEST_SIZE = 32
    private const val MIN_PADDING = 8

    /**
     * True only when [signature] is the RS256 signature of [message] under the public key ([n], [e]). The caller has checked
     * the key: an odd modulus of 2048 to 8192 bits, and an odd exponent of 3 or more and at most 64 bits.
     */
    fun verify(n: BigInteger, e: BigInteger, message: ByteArray, signature: ByteArray): Boolean {
        val k = (n.bitLength() + 7) / 8
        if (signature.size != k) return false
        val s = BigInteger(1, signature)
        if (s >= n) return false
        val actual = toFixedLength(s.modPow(e, n), k) ?: return false
        val expected = encodedMessage(message, k) ?: return false
        return actual.contentEquals(expected)
    }

    /** 00 01, FF up to the length, 00, DigestInfo, digest: [k] bytes, or null when [k] leaves no room for the padding. */
    private fun encodedMessage(message: ByteArray, k: Int): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256").digest(message)
        val separator = k - DIGEST_SIZE - DIGEST_INFO.size - 1
        if (digest.size != DIGEST_SIZE || separator < 2 + MIN_PADDING) return null
        val em = ByteArray(k)
        em[1] = 0x01
        em.fill(0xff.toByte(), 2, separator)
        DIGEST_INFO.copyInto(em, separator + 1)
        digest.copyInto(em, k - DIGEST_SIZE)
        return em
    }

    /** [v] as exactly [size] big-endian bytes, or null when it does not fit. */
    private fun toFixedLength(v: BigInteger, size: Int): ByteArray? {
        val b = v.toByteArray() // minimal two's complement: one leading zero byte when the top bit is set
        val from = if (b.size > 1 && b[0] == 0.toByte()) 1 else 0
        if (b.size - from > size) return null
        return ByteArray(size).also { b.copyInto(it, size - (b.size - from), from) }
    }
}
