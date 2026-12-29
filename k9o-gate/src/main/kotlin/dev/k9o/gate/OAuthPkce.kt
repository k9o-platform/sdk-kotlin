package dev.k9o.gate

import java.security.MessageDigest
import java.security.SecureRandom

// PKCE primitives for the end-user OAuth client (RFC 7636): the code verifier, its S256 challenge, the `state` value, and
// a constant-time comparison. No network, no storage. Randomness comes only from `java.security.SecureRandom` (or the
// source the caller passes); there is no fallback to `java.util.Random` or the clock.

/** Fills `out` with cryptographically strong random bytes. Pass your own only in a test; the default is [SecureRandom]. */
fun interface PkceRandom {
    fun fill(out: ByteArray)
}

private const val B64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

/** base64url without padding (RFC 4648, section 5). `java.util.Base64` is not used: it needs Android API 26. */
internal fun base64UrlEncode(bytes: ByteArray): String {
    val out = StringBuilder((bytes.size * 4 + 2) / 3)
    var i = 0
    while (i + 2 < bytes.size) {
        val n = ((bytes[i].toInt() and 0xff) shl 16) or ((bytes[i + 1].toInt() and 0xff) shl 8) or (bytes[i + 2].toInt() and 0xff)
        out.append(B64URL[(n shr 18) and 63]).append(B64URL[(n shr 12) and 63]).append(B64URL[(n shr 6) and 63]).append(B64URL[n and 63])
        i += 3
    }
    when (bytes.size - i) {
        1 -> {
            val n = (bytes[i].toInt() and 0xff) shl 16
            out.append(B64URL[(n shr 18) and 63]).append(B64URL[(n shr 12) and 63])
        }
        2 -> {
            val n = ((bytes[i].toInt() and 0xff) shl 16) or ((bytes[i + 1].toInt() and 0xff) shl 8)
            out.append(B64URL[(n shr 18) and 63]).append(B64URL[(n shr 12) and 63]).append(B64URL[(n shr 6) and 63])
        }
    }
    return out.toString()
}

/**
 * Strict base64url without padding: only the URL-safe alphabet, no `=`, no whitespace, and the unused bits of the last
 * character are zero, so one byte string has exactly one spelling. Null for anything else.
 */
internal fun base64UrlDecodeStrict(text: String): ByteArray? {
    if (text.length % 4 == 1) return null
    val out = ByteArray(text.length * 3 / 4)
    var acc = 0
    var bits = 0
    var o = 0
    for (ch in text) {
        val v = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '-' -> 62
            '_' -> 63
            else -> return null
        }
        acc = (acc shl 6) or v
        bits += 6
        if (bits >= 8) {
            bits -= 8
            out[o++] = ((acc shr bits) and 0xff).toByte()
            acc = acc and ((1 shl bits) - 1)
        }
    }
    if (acc != 0) return null
    return if (o == out.size) out else out.copyOf(o)
}

private val defaultRandom: SecureRandom by lazy { SecureRandom() }

/** `n` random bytes. Throws [OAuthError.RandomUnavailable] when the source fails or answers all zeros (a dead source). */
internal fun pkceRandomBytes(n: Int, source: PkceRandom?): ByteArray {
    val out = ByteArray(n)
    try {
        if (source != null) source.fill(out) else defaultRandom.nextBytes(out)
    } catch (e: Exception) {
        throw OAuthError.RandomUnavailable()
    }
    // 32 bytes of zeros from a working CSPRNG has probability 2^-256: it means the source did not fill the array.
    if (out.all { it == 0.toByte() }) throw OAuthError.RandomUnavailable()
    return out
}

/** A new code verifier: 32 CSPRNG bytes, base64url, 43 characters of the RFC 7636 unreserved set. */
internal fun createCodeVerifier(source: PkceRandom? = null): String = base64UrlEncode(pkceRandomBytes(32, source))

/** A new `state`: 32 CSPRNG bytes, base64url, 43 printable characters. */
internal fun createState(source: PkceRandom? = null): String = base64UrlEncode(pkceRandomBytes(32, source))

private val VERIFIER = Regex("^[A-Za-z0-9._~-]{43,128}$")

/** The S256 challenge of [verifier]: base64url(SHA-256(ASCII(verifier))). */
internal fun codeChallengeS256(verifier: String): String {
    require(VERIFIER.matches(verifier)) { "A code verifier is 43 to 128 characters of A-Z a-z 0-9 . _ ~ -" }
    return base64UrlEncode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
}

/** Constant-time string equality for values of public length (the length itself is not hidden). */
internal fun timingSafeEqualString(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
    return diff == 0
}
