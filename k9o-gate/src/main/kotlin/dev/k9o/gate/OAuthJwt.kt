package dev.k9o.gate

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.NoSuchAlgorithmException

/*
 * Verification of an end user's access token: the one place in the OAuth client where a mistake lets a forged token in.
 *
 * What is checked, in this order, and what each failure is called:
 *   1. the token is three base64url segments (strict: no padding, no other character, one spelling per byte string);
 *      the header and payload are JSON objects: MALFORMED;
 *   2. `alg` is on the allow-list (EdDSA, RS256, ES256) and the header has no `crit`: ALGORITHM_NOT_ALLOWED. "none", any
 *      other case of a name, HS256 and every other value stop here, before any key is looked at, so a token cannot pick
 *      the algorithm the key set is used with;
 *   3. exactly one key of the set matches: the key whose `kid` equals the header's `kid`; a header with no `kid` matches
 *      only a key set of one key. No match, or two: NO_MATCHING_KEY. There is no "try every key" and no fallback to a
 *      single key when the `kid` names another;
 *   4. the key may be used for this token: `use` (when present) is `sig`, `key_ops` (when present) holds `verify`, the key's
 *      own `alg` (when present) equals the header's, and its type and curve fit the algorithm (RSA for RS256, EC P-256
 *      for ES256, OKP Ed25519 for EdDSA): KEY_ALGORITHM_MISMATCH. A key that is not a usable key (an RSA modulus under
 *      2048 bits, a point that is not on the curve, a wrong coordinate length) is MALFORMED;
 *   5. the signature verifies over `<header>.<payload>` as sent: INVALID_SIGNATURE. An ES256 signature must be the
 *      64-byte R||S form of RFC 7518 (a DER signature is refused). An RS256 signature must be as long as the modulus, be
 *      below it as a number, and decode to exactly the one expected block. All three are verified in this package's own
 *      code, so the answer is the same on every platform. The payload is not parsed before this point;
 *   6. `iss` equals the expected issuer exactly, `aud` is, or contains, the expected audience, `exp` is a number in the
 *      future and `nbf`, when present, a number not in the future, against the injected clock with no tolerance:
 *      ISSUER_MISMATCH, AUDIENCE_MISMATCH, MALFORMED (a claim of the wrong type or no `exp`), EXPIRED, NOT_YET_VALID.
 * A failure is a value, never an exception. Nothing in a result carries any part of the token.
 */

internal enum class JwtFailure {
    INVALID_SIGNATURE,
    EXPIRED,
    NOT_YET_VALID,
    AUDIENCE_MISMATCH,
    ISSUER_MISMATCH,
    MALFORMED,
    ALGORITHM_NOT_ALLOWED,
    NO_MATCHING_KEY,
    KEY_ALGORITHM_MISMATCH,
    ALGORITHM_UNAVAILABLE,
}

internal sealed class JwtResult {
    class Valid(val claims: JsonObject) : JwtResult()
    class Invalid(val reason: JwtFailure) : JwtResult()
}

/** UTF-8 text, or null if the bytes are not well-formed UTF-8. */
internal fun utf8Strict(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (e: Exception) {
    null
}

private fun invalid(reason: JwtFailure): JwtResult = JwtResult.Invalid(reason)

internal object JwtVerifier {
    val DEFAULT_ALGORITHMS: Set<String> = setOf("EdDSA", "RS256", "ES256")

    private const val MAX_TOKEN_LENGTH = 16 * 1024
    private const val MAX_JSON_DEPTH = 16
    private val gson = Gson()

    fun verify(
        token: String,
        keys: List<JsonObject>,
        expectedIssuer: String,
        expectedAudience: String,
        nowMs: Long,
        allowedAlgorithms: Set<String> = DEFAULT_ALGORITHMS,
    ): JwtResult {
        if (token.length > MAX_TOKEN_LENGTH) return invalid(JwtFailure.MALFORMED)
        val parts = token.split('.')
        if (parts.size != 3 || parts[0].isEmpty() || parts[1].isEmpty()) return invalid(JwtFailure.MALFORMED)

        val header = parseObject(base64UrlDecodeStrict(parts[0])) ?: return invalid(JwtFailure.MALFORMED)
        val alg = header.string("alg") ?: return invalid(JwtFailure.MALFORMED)
        if (alg !in allowedAlgorithms) return invalid(JwtFailure.ALGORITHM_NOT_ALLOWED)
        if (header.has("crit")) return invalid(JwtFailure.MALFORMED)
        val kid: String? = if (header.has("kid")) (header.string("kid") ?: return invalid(JwtFailure.MALFORMED)) else null
        val signature = base64UrlDecodeStrict(parts[2]) ?: return invalid(JwtFailure.MALFORMED)

        val matches = keys.filter { k ->
            if (kid != null) k.string("kid") == kid else keys.size == 1
        }
        if (matches.size != 1) return invalid(JwtFailure.NO_MATCHING_KEY)
        val jwk = matches[0]
        if (jwk.has("use") && jwk.string("use") != "sig") return invalid(JwtFailure.KEY_ALGORITHM_MISMATCH)
        if (jwk.has("key_ops")) {
            val ops = jwk.get("key_ops")
            val ok = ops.isJsonArray && ops.asJsonArray.any { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == "verify" }
            if (!ok) return invalid(JwtFailure.KEY_ALGORITHM_MISMATCH)
        }
        if (jwk.has("alg") && jwk.string("alg") != alg) return invalid(JwtFailure.KEY_ALGORITHM_MISMATCH)

        val signingInput = (parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII)
        val verdict = when (alg) {
            "RS256" -> verifyRs256(jwk, signingInput, signature)
            "ES256" -> verifyEs256(jwk, signingInput, signature)
            "EdDSA" -> verifyEdDsa(jwk, signingInput, signature)
            else -> return invalid(JwtFailure.ALGORITHM_NOT_ALLOWED)
        }
        if (verdict != null) return invalid(verdict)

        val claims = parseObject(base64UrlDecodeStrict(parts[1])) ?: return invalid(JwtFailure.MALFORMED)
        return checkClaims(claims, expectedIssuer, expectedAudience, nowMs)
    }

    private fun checkClaims(claims: JsonObject, issuer: String, audience: String, nowMs: Long): JwtResult {
        if (claims.string("iss") != issuer) return invalid(JwtFailure.ISSUER_MISMATCH)
        val aud = claims.get("aud")
        val audOk = when {
            aud == null || aud.isJsonNull -> false
            aud.isJsonPrimitive -> aud.asJsonPrimitive.isString && aud.asString == audience
            aud.isJsonArray -> aud.asJsonArray.any { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == audience }
            else -> false
        }
        if (!audOk) return invalid(JwtFailure.AUDIENCE_MISMATCH)
        val exp = claims.number("exp") ?: return invalid(JwtFailure.MALFORMED)
        val nbf: Double? = if (claims.has("nbf")) (claims.number("nbf") ?: return invalid(JwtFailure.MALFORMED)) else null
        val nowSec = Math.floor(nowMs / 1000.0) // Math.floorDiv(long, long) needs Android API 24; minSdk is 23
        if (exp <= nowSec) return invalid(JwtFailure.EXPIRED)
        if (nbf != null && nbf > nowSec) return invalid(JwtFailure.NOT_YET_VALID)
        return JwtResult.Valid(claims)
    }

    // ── JSON ────────────────────────────────────────────────────────────────────────────────────────────────────────

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.number(name: String): Double? {
        val e = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber } ?: return null
        return e.asDouble.takeIf { it.isFinite() }
    }

    private fun nestingTooDeep(text: String): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else if (c == '"') {
                inString = true
            } else if (c == '{' || c == '[') {
                if (++depth > MAX_JSON_DEPTH) return true
            } else if (c == '}' || c == ']') {
                depth--
            }
        }
        return false
    }

    /** A JSON object read strictly (no comments, no unquoted names, nothing after it), or null. */
    internal fun parseObject(bytes: ByteArray?): JsonObject? {
        val text = bytes?.let { utf8Strict(it) } ?: return null
        return parseStrictObject(text)
    }

    internal fun parseStrictObject(text: String): JsonObject? {
        if (nestingTooDeep(text)) return null
        return try {
            val reader = JsonReader(StringReader(text)) // not lenient
            val element: JsonElement = gson.getAdapter(JsonElement::class.java).read(reader)
            if (reader.peek() != JsonToken.END_DOCUMENT) null else if (element.isJsonObject) element.asJsonObject else null
        } catch (e: Exception) {
            null
        } catch (e: StackOverflowError) {
            null
        }
    }

    // ── keys ────────────────────────────────────────────────────────────────────────────────────────────────────────

    private fun coordinate(jwk: JsonObject, name: String, size: Int? = null): ByteArray? {
        val b = base64UrlDecodeStrict(jwk.string(name) ?: return null) ?: return null
        return if (size != null && b.size != size) null else b
    }

    /** Null when the signature verifies; otherwise why not. */
    internal fun verifyRs256(jwk: JsonObject, input: ByteArray, signature: ByteArray): JwtFailure? {
        if (jwk.string("kty") != "RSA") return JwtFailure.KEY_ALGORITHM_MISMATCH
        val n = BigInteger(1, coordinate(jwk, "n") ?: return JwtFailure.MALFORMED)
        val pubExp = BigInteger(1, coordinate(jwk, "e") ?: return JwtFailure.MALFORMED)
        if (n.bitLength() < 2048 || n.bitLength() > 8192 || !n.testBit(0)) return JwtFailure.MALFORMED
        if (!pubExp.testBit(0) || pubExp < BigInteger.valueOf(3) || pubExp.bitLength() > 64 || pubExp >= n) return JwtFailure.MALFORMED
        return try {
            if (Rs256Verify.verify(n, pubExp, input, signature)) null else JwtFailure.INVALID_SIGNATURE
        } catch (e: NoSuchAlgorithmException) {
            JwtFailure.ALGORITHM_UNAVAILABLE // no SHA-256
        }
    }

    internal fun verifyEs256(jwk: JsonObject, input: ByteArray, signature: ByteArray): JwtFailure? {
        if (jwk.string("kty") != "EC" || jwk.string("crv") != "P-256") return JwtFailure.KEY_ALGORITHM_MISMATCH
        val x = BigInteger(1, coordinate(jwk, "x", 32) ?: return JwtFailure.MALFORMED)
        val y = BigInteger(1, coordinate(jwk, "y", 32) ?: return JwtFailure.MALFORMED)
        val key = P256Verify.publicKey(x, y) ?: return JwtFailure.MALFORMED
        // RFC 7518 section 3.4: exactly R||S, 32 bytes each. A DER signature is not a JWS signature.
        val rs = P256Verify.parseP1363(signature) ?: return JwtFailure.INVALID_SIGNATURE
        return if (P256Verify.verify(key, input, rs)) null else JwtFailure.INVALID_SIGNATURE
    }

    internal fun verifyEdDsa(jwk: JsonObject, input: ByteArray, signature: ByteArray): JwtFailure? {
        if (jwk.string("kty") != "OKP" || jwk.string("crv") != "Ed25519") return JwtFailure.KEY_ALGORITHM_MISMATCH
        val x = coordinate(jwk, "x", 32) ?: return JwtFailure.MALFORMED
        when (Ed25519Verify.refusal(x, signature)) {
            null -> Unit
            Ed25519Verify.Refusal.KEY_LENGTH,
            Ed25519Verify.Refusal.KEY_ENCODING,
            Ed25519Verify.Refusal.KEY_SMALL_ORDER,
            -> return JwtFailure.MALFORMED // not a usable key
            Ed25519Verify.Refusal.SIGNATURE_LENGTH,
            Ed25519Verify.Refusal.R_ENCODING,
            Ed25519Verify.Refusal.S_RANGE,
            -> return JwtFailure.INVALID_SIGNATURE
        }
        return if (Ed25519Verify.verify(x, input, signature)) null else JwtFailure.INVALID_SIGNATURE
    }
}
