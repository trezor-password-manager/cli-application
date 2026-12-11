package tpm2.vault.seed

import tpm2.vault.sha256

/** The kinds of recovery seed a Trezor uses. */
enum class SeedScheme(val id: String, val title: String) {
    /** One list of 12, 18 or 24 words (BIP-39): Trezor Model One, Model T, Safe 3/5 and others. */
    BIP39("bip39", "BIP39"),

    /** One or more Shamir shares of 20 or 33 words (SLIP-39): single-share and multi-share backups. */
    SLIP39("slip39", "SLIP39 (Shamir)"),
    ;

    companion object {
        fun of(id: String?): SeedScheme? = entries.find { it.id == id }
    }
}

/**
 * A recovery seed checked for typos: every word is in its wordlist and the checksums match. Words
 * may be given by their first four letters (as Trezor shows and accepts them); [text] has them
 * written out, one share per line.
 */
data class SeedPhrase(val scheme: SeedScheme, val shares: List<List<String>>) {
    val text: String get() = shares.joinToString("\n") { it.joinToString(" ") }

    /** Words per share. */
    val words: Int get() = shares.first().size

    /** "BIP39 · 24 words", "SLIP39 (Shamir) · 2 shares of 20 words". */
    val summary: String
        get() = when {
            shares.size == 1 -> "${scheme.title} · $words words"
            else -> "${scheme.title} · ${shares.size} shares of $words words"
        }

    override fun toString() = "SeedPhrase($summary)"

    companion object {
        /** Word counts of a BIP-39 seed a Trezor makes or recovers. */
        val BIP39_LENGTHS = setOf(12, 18, 24)

        /** Word counts of a SLIP-39 share for a 128- or 256-bit secret. */
        val SLIP39_LENGTHS = setOf(20, 33)

        /**
         * Parses and checks a seed: BIP-39 words, or SLIP-39 shares (one per line, or one after
         * another). Throws [IllegalArgumentException] with a message for the user if it isn't valid.
         */
        fun parse(text: String): SeedPhrase {
            val lines = text.lines().map { it.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty) }.filter { it.isNotEmpty() }
            val words = lines.flatten()
            require(words.isNotEmpty()) { "Enter the seed's words." }
            val bip39 = words.map { Wordlist.BIP39.find(it) }
            val slip39 = words.map { Wordlist.SLIP39.find(it) }
            return when {
                bip39.all { it != null } && words.size in BIP39_LENGTHS -> {
                    Bip39.check(bip39.requireNoNulls())
                    SeedPhrase(SeedScheme.BIP39, listOf(bip39.requireNoNulls()))
                }
                slip39.all { it != null } -> {
                    val shares = splitShares(lines, slip39.requireNoNulls())
                    Slip39.check(shares)
                    SeedPhrase(SeedScheme.SLIP39, shares)
                }
                bip39.all { it != null } -> throw IllegalArgumentException("A BIP39 seed has 12, 18 or 24 words, not ${words.size}.")
                else -> {
                    // Name the first word that's in neither list (by position), the likeliest typo.
                    val list = if (slip39.count { it != null } > bip39.count { it != null }) Wordlist.SLIP39 else Wordlist.BIP39
                    val bad = words.indices.first { (if (list == Wordlist.SLIP39) slip39 else bip39)[it] == null }
                    throw IllegalArgumentException("Word ${bad + 1} (“${words[bad]}”) isn't a ${list.title} seed word.")
                }
            }
        }

        /**
         * A seed kept although it doesn't check out (a word unknown, a checksum wrong, an odd
         * length): the words written out where they're known (by their first four letters), the
         * others as typed; the lines kept; the scheme most of its words belong to.
         */
        fun unchecked(text: String): UncheckedSeed {
            val lines = text.lines().map { it.trim().lowercase().split(Regex("\\s+")).filter(String::isNotEmpty) }.filter { it.isNotEmpty() }
            val words = lines.flatten()
            val bip39 = words.count { Wordlist.BIP39.find(it) != null }
            val slip39 = words.count { Wordlist.SLIP39.find(it) != null }
            val (scheme, list) = when {
                bip39 == 0 && slip39 == 0 -> null to null
                slip39 > bip39 -> SeedScheme.SLIP39 to Wordlist.SLIP39
                else -> SeedScheme.BIP39 to Wordlist.BIP39
            }
            val normalized = lines.joinToString("\n") { line -> line.joinToString(" ") { w -> list?.find(w) ?: w } }
            return UncheckedSeed(scheme, normalized, words.size)
        }

        /** The shares: one per line if the lines are whole shares, else cut into shares of 20 or 33 words. */
        private fun splitShares(lines: List<List<String>>, words: List<String>): List<List<String>> {
            if (lines.all { it.size in SLIP39_LENGTHS } && lines.map { it.size }.toSet().size == 1) {
                var at = 0
                return lines.map { line -> words.subList(at, at + line.size).also { at += line.size } }
            }
            val length = SLIP39_LENGTHS.firstOrNull { words.size % it == 0 }
                ?: throw IllegalArgumentException("A Shamir share has 20 or 33 words, not ${words.size}.")
            return words.chunked(length)
        }
    }
}

/** A seed that doesn't check out, kept as typed (see [SeedPhrase.unchecked]); [scheme] `null`: no known words. */
data class UncheckedSeed(val scheme: SeedScheme?, val text: String, val words: Int) {
    override fun toString() = "UncheckedSeed($scheme, $words words)"
}

/** Completing seed words as they're typed. */
object SeedWords {
    /**
     * The words starting with [prefix] (lowercase) in the wordlist the [previous] words belong to:
     * BIP39's or SLIP39's, or both while that's unclear (at the first word, or if both fit).
     */
    fun candidates(prefix: String, previous: List<String> = emptyList()): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val p = prefix.lowercase()
        val bip39 = previous.all { Wordlist.BIP39.find(it) != null }
        val slip39 = previous.all { Wordlist.SLIP39.find(it) != null }
        val lists = when {
            bip39 && !slip39 -> listOf(Wordlist.BIP39)
            slip39 && !bip39 -> listOf(Wordlist.SLIP39)
            else -> listOf(Wordlist.BIP39, Wordlist.SLIP39)
        }
        return lists.flatMap { list -> list.words.filter { it.startsWith(p) } }.distinct().sorted()
    }

    /** What all [words] start with ("" if there are none). */
    fun commonPrefix(words: List<String>): String {
        if (words.isEmpty()) return ""
        var prefix = words.first()
        for (w in words) while (!w.startsWith(prefix)) prefix = prefix.dropLast(1)
        return prefix
    }
}

/** A wordlist where every word is known by its first four letters. */
internal class Wordlist private constructor(val title: String, val words: List<String>) {
    private val index = words.withIndex().associate { (i, w) -> w to i }
    private val byPrefix = words.groupBy { it.take(4) }

    /** The word [typed] stands for: itself, or the only word starting with its first four letters. */
    fun find(typed: String): String? {
        if (typed in index) return typed
        if (typed.length < 4) return null
        return byPrefix[typed.take(4)]?.singleOrNull()?.takeIf { it.startsWith(typed) }
    }

    fun indexOf(word: String): Int = index.getValue(word)

    companion object {
        val BIP39 = Wordlist("BIP39", BIP39_WORDS)
        val SLIP39 = Wordlist("SLIP39", SLIP39_WORDS)
    }
}

/** BIP-39: 11 bits per word; the last bits are a SHA-256 checksum of the entropy. */
internal object Bip39 {
    fun check(words: List<String>) {
        val bits = words.joinToString("") { Wordlist.BIP39.indexOf(it).toString(2).padStart(11, '0') }
        val checksumBits = bits.length / 33
        val entropyBits = bits.length - checksumBits
        val entropy = bits.substring(0, entropyBits).chunked(8).map { it.toInt(2).toByte() }.toByteArray()
        val expected = sha256(entropy).joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') }.take(checksumBits)
        require(bits.substring(entropyBits) == expected) {
            "Bad checksum: a word is wrong or misplaced."
        }
    }
}

/**
 * SLIP-39 (Shamir) shares: each one's RS1024 checksum and padding, and that the shares belong
 * together (same identifier and parameters, thresholds that make sense, no share twice). Whether
 * there are enough shares to recover the secret isn't checked: a vault may keep just some.
 */
internal object Slip39 {
    private const val CHECKSUM_WORDS = 3
    private const val RADIX_BITS = 10
    private val GENERATOR = intArrayOf(
        0xE0E040, 0x1C1C080, 0x3838100, 0x7070200, 0xE0E0009, 0x1C0C2412, 0x38086C24, 0x3090FC48, 0x21B1F890, 0x3F3F120,
    )

    private class Share(
        val id: Int, val extendable: Boolean, val exponent: Int, val groupIndex: Int, val groupThreshold: Int,
        val groupCount: Int, val memberIndex: Int, val memberThreshold: Int,
    )

    fun check(shares: List<List<String>>) {
        val parsed = shares.mapIndexed { i, words ->
            try {
                parse(words)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException(if (shares.size == 1) e.message else "Share ${i + 1}: ${e.message}", e)
            }
        }
        require(shares.map { it.size }.toSet().size == 1) { "The shares have different lengths: they aren't of one seed." }
        val first = parsed.first()
        require(parsed.all { it.id == first.id && it.extendable == first.extendable }) { "The shares are of different seeds (their identifiers differ)." }
        require(parsed.all { it.exponent == first.exponent }) { "The shares are of different seeds (their iteration exponents differ)." }
        require(parsed.all { it.groupThreshold == first.groupThreshold && it.groupCount == first.groupCount }) {
            "The shares don't agree on the groups (threshold or count): they aren't of one seed."
        }
        for ((_, group) in parsed.groupBy { it.groupIndex }) {
            require(group.map { it.memberThreshold }.toSet().size == 1) { "Shares of one group disagree on its threshold." }
            require(group.map { it.memberIndex }.toSet().size == group.size) { "The same share is there twice." }
        }
    }

    private fun parse(words: List<String>): Share {
        require(words.size in SeedPhrase.SLIP39_LENGTHS) { "A Shamir share has 20 or 33 words, not ${words.size}." }
        val values = words.map { Wordlist.SLIP39.indexOf(it) }
        val extendable = (values[1] shr 4) and 1 == 1 // the bit after the 15-bit identifier
        require(polymod(customization(extendable) + values) == 1) {
            "Bad checksum: a word is wrong or misplaced."
        }
        // Identifier (15 bits), extendable (1), iteration exponent (4), group index (4), group
        // threshold - 1 (4), group count - 1 (4), member index (4), member threshold - 1 (4).
        val header = (values[0].toLong() shl 30) or (values[1].toLong() shl 20) or (values[2].toLong() shl 10) or values[3].toLong()
        fun bits(from: Int, count: Int) = ((header shr (40 - from - count)) and ((1L shl count) - 1)).toInt()
        val share = Share(
            id = bits(0, 15), extendable = extendable, exponent = bits(16, 4), groupIndex = bits(20, 4),
            groupThreshold = bits(24, 4) + 1, groupCount = bits(28, 4) + 1, memberIndex = bits(32, 4), memberThreshold = bits(36, 4) + 1,
        )
        require(share.groupThreshold <= share.groupCount) { "Its group threshold is more than its number of groups." }
        // The value's padding (the bits beyond a whole number of bytes, at the start) must be zero.
        val valueWords = values.subList(4, values.size - CHECKSUM_WORDS)
        val valueBits = valueWords.size * RADIX_BITS
        val padding = valueBits % 16
        require(padding < RADIX_BITS && valueWords.first() shr (RADIX_BITS - padding) == 0) { "Its padding is wrong: a word is wrong." }
        return share
    }

    private fun customization(extendable: Boolean) =
        (if (extendable) "shamir_extendable" else "shamir").map { it.code }

    private fun polymod(values: List<Int>): Int {
        var chk = 1
        for (v in values) {
            val b = chk shr 20
            chk = ((chk and 0xFFFFF) shl 10) xor v
            for (i in 0 until 10) if ((b shr i) and 1 == 1) chk = chk xor GENERATOR[i]
        }
        return chk
    }
}
