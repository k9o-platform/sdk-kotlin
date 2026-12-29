package dev.k9o.gate

/**
 * Standard base64 (RFC 4648, section 4), accepting and refusing exactly what `java.util.Base64.getDecoder()` does, which
 * needs Android API 26: padding may be left off but must be complete when present, nothing may follow it, the unused bits
 * of the last character are ignored, and any other character is refused. Null for a refused input.
 *
 * `android.util.Base64` is not used: it is a stub in JVM unit tests and accepts inputs this refuses.
 */
internal fun base64Decode(text: String): ByteArray? {
    val out = ByteArray((text.length.toLong() * 3 / 4).toInt())
    var acc = 0
    var chars = 0 // characters in the current group of four
    var o = 0
    var i = 0
    while (i < text.length) {
        val ch = text[i++]
        val v = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+' -> 62
            '/' -> 63
            '=' -> {
                // "xx==" or "xxx=", and nothing after it.
                if (chars == 2 && (i == text.length || text[i++] != '=')) return null
                if (chars < 2 || i != text.length) return null
                break
            }
            else -> return null
        }
        acc = (acc shl 6) or v
        if (++chars == 4) {
            out[o++] = (acc shr 16).toByte()
            out[o++] = (acc shr 8).toByte()
            out[o++] = acc.toByte()
            acc = 0
            chars = 0
        }
    }
    when (chars) {
        1 -> return null
        2 -> out[o++] = (acc shr 4).toByte()
        3 -> {
            out[o++] = (acc shr 10).toByte()
            out[o++] = (acc shr 2).toByte()
        }
    }
    return if (o == out.size) out else out.copyOf(o)
}
