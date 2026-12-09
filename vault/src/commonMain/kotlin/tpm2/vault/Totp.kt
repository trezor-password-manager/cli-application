package tpm2.vault

/**
 * A TOTP key (RFC 6238), the "authenticator app" 6-digit codes: from an `otpauth://totp/…` address
 * (what the QR code holds) or the bare base32 secret sites show for typing in.
 */
class Totp private constructor(
    private val key: ByteArray,
    val digits: Int,
    /** Seconds each code lasts. */
    val period: Int,
    /** SHA1, SHA256 or SHA512. */
    val algorithm: String,
) {
    /** The code at [millis] (Unix time). */
    fun code(millis: Long = currentTimeMillis()): String {
        val counter = millis / 1000 / period
        val message = ByteArray(8) { i -> (counter ushr (56 - 8 * i)).toByte() }
        val hash = hmac(algorithm, key, message)
        val offset = hash.last().toInt() and 0x0f
        val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
            ((hash[offset + 1].toInt() and 0xff) shl 16) or
            ((hash[offset + 2].toInt() and 0xff) shl 8) or
            (hash[offset + 3].toInt() and 0xff)
        var modulo = 1
        repeat(digits) { modulo *= 10 }
        return (binary % modulo).toString().padStart(digits, '0')
    }

    /** Seconds until the code at [millis] changes. */
    fun remaining(millis: Long = currentTimeMillis()): Int = period - ((millis / 1000) % period).toInt()

    override fun toString() = "Totp(***)"

    companion object {
        /**
         * The key in [text], or `null` if it's none: an `otpauth://totp/` address (its `secret`,
         * `digits`, `period` and `algorithm`) or a base32 secret (spaces and case don't matter).
         */
        fun parse(text: String): Totp? {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("otpauth://", ignoreCase = true)) {
                if (!trimmed.substringAfter("://").startsWith("totp/", ignoreCase = true)) return null
                val query = trimmed.substringAfter('?', "").split('&').filter { '=' in it }
                    .associate { it.substringBefore('=').lowercase() to decodeUrl(it.substringAfter('=')) }
                val key = base32(query["secret"] ?: return null) ?: return null
                val digits = query["digits"]?.toIntOrNull() ?: 6
                val period = query["period"]?.toIntOrNull() ?: 30
                val algorithm = (query["algorithm"] ?: "SHA1").uppercase()
                if (digits !in 6..8 || period !in 1..300 || algorithm !in ALGORITHMS) return null
                return Totp(key, digits, period, algorithm)
            }
            return base32(trimmed)?.let { Totp(it, 6, 30, "SHA1") }
        }

        /** Whether [text] is empty or a key [parse] accepts. */
        fun isValid(text: String) = text.isBlank() || parse(text) != null

        private val ALGORITHMS = setOf("SHA1", "SHA256", "SHA512")
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        private fun base32(text: String): ByteArray? {
            val clean = text.uppercase().filter { !it.isWhitespace() && it != '-' }.trimEnd('=')
            if (clean.length < 8) return null // too short for a real key (and likely a typo)
            val out = ArrayList<Byte>()
            var buffer = 0
            var bits = 0
            for (c in clean) {
                val value = ALPHABET.indexOf(c).takeIf { it >= 0 } ?: return null
                buffer = (buffer shl 5) or value
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out += (buffer shr bits).toByte()
                    buffer = buffer and ((1 shl bits) - 1)
                }
            }
            return out.toByteArray()
        }

        private fun decodeUrl(text: String): String {
            val bytes = ArrayList<Byte>()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '%' && i + 3 <= text.length && text.substring(i + 1, i + 3).toIntOrNull(16) != null -> {
                        bytes += text.substring(i + 1, i + 3).toInt(16).toByte()
                        i += 3
                        continue
                    }
                    c == '+' -> bytes += ' '.code.toByte()
                    else -> bytes.addAll(c.toString().encodeToByteArray().toList())
                }
                i++
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
