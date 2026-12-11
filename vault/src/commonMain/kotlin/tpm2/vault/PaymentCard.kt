package tpm2.vault

/** Card brands told apart by their number's prefix (IIN), with the lengths their numbers have. */
enum class CardBrand(val title: String, val lengths: IntRange, private val only: Set<Int>? = null, val codeLength: Int = 3) {
    VISA("Visa", 13..19, setOf(13, 16, 19)),
    MASTERCARD("Mastercard", 16..16),
    AMEX("American Express", 15..15, codeLength = 4),
    DISCOVER("Discover", 16..19),
    JCB("JCB", 16..19),
    DINERS("Diners Club", 14..19),
    UNIONPAY("UnionPay", 16..19),
    MAESTRO("Maestro", 12..19),
    ;

    /** Whether a number of [length] digits is one this brand issues. */
    fun fits(length: Int) = length in lengths && (only == null || length in only)

    /** The lengths, as a sentence says them: "13, 16 or 19", "16", "16 to 19". */
    val lengthText: String
        get() = when {
            only != null -> only.sorted().joinToString(", ").replace(Regex(", (\\d+)$"), " or $1")
            lengths.first == lengths.last -> "${lengths.first}"
            else -> "${lengths.first} to ${lengths.last}"
        }

    companion object {
        fun of(name: String?): CardBrand? = entries.find { it.name == name }
    }
}

/** What [PaymentCard.check] makes of a card number: its digits, its brand, and anything that looks wrong. */
data class CardCheck(val digits: String, val brand: CardBrand?, val warnings: List<String>) {
    override fun toString() = "CardCheck(${brand?.title}, ${digits.length} digits, $warnings)"
}

/**
 * A payment card's details: the number's brand and whether it looks right (prefix, length, Luhn check
 * digit), the expiry, the security code and the PIN. Any number is kept: what looks wrong is a
 * warning. Malformed input throws [IllegalArgumentException] with a message for the user.
 */
object PaymentCard {
    const val MIN_DIGITS = 8
    const val MAX_DIGITS = 19

    /** The brand of [number] (digits only), by its prefix; `null` if it isn't one of [CardBrand]. */
    fun brand(number: String): CardBrand? {
        fun prefix(n: Int) = if (number.length >= n) number.take(n).toInt() else -1
        return when {
            number.startsWith("4") -> CardBrand.VISA
            prefix(2) in 51..55 || prefix(4) in 2221..2720 -> CardBrand.MASTERCARD
            prefix(2) == 34 || prefix(2) == 37 -> CardBrand.AMEX
            prefix(4) == 6011 || prefix(3) in 644..649 || prefix(2) == 65 -> CardBrand.DISCOVER
            prefix(4) in 3528..3589 -> CardBrand.JCB
            prefix(3) in 300..305 || prefix(2) == 36 || prefix(2) == 38 || prefix(2) == 39 -> CardBrand.DINERS
            prefix(2) == 62 -> CardBrand.UNIONPAY
            prefix(2) == 50 || prefix(2) in 56..69 -> CardBrand.MAESTRO
            else -> null
        }
    }

    /**
     * The digits of a card number typed with spaces or dashes, its brand and what looks wrong: an
     * unknown brand, a length the brand doesn't issue, a check digit that doesn't match. Throws only
     * if it isn't a card number at all (empty, not digits, too short or too long).
     */
    fun check(text: String): CardCheck {
        val digits = text.filterNot { it == ' ' || it == '-' }
        require(digits.isNotEmpty()) { "Enter the card number." }
        require(digits.all { it in '0'..'9' }) { "A card number has only digits." }
        require(digits.length in MIN_DIGITS..MAX_DIGITS) { "A card number has $MIN_DIGITS to $MAX_DIGITS digits, not ${digits.length}." }
        val brand = brand(digits)
        val warnings = listOfNotNull(
            "Unknown brand.".takeIf { brand == null },
            brand?.takeIf { !it.fits(digits.length) }?.let { "A ${it.title} number has ${it.lengthText} digits, not ${digits.length}." },
            "The check digit doesn't match: a digit may be wrong.".takeIf { !luhn(digits) },
        )
        return CardCheck(digits, brand, warnings)
    }

    /** The Luhn check: every second digit from the right doubled, the sum a multiple of 10. */
    fun luhn(digits: String): Boolean =
        digits.reversed().mapIndexed { i, c ->
            val d = c - '0'
            if (i % 2 == 1) (d * 2).let { if (it > 9) it - 9 else it } else d
        }.sum() % 10 == 0

    /** The expiry as `MM/YY`, from `MM/YY`, `MM/YYYY`, `MMYY` or `M/YY`. */
    fun expiry(text: String): String {
        val match = Regex("""^\s*(\d{1,2})\s*[/\-. ]?\s*(\d{2}|\d{4})\s*$""").find(text)
            ?: throw IllegalArgumentException("Enter the expiry as MM/YY, e.g. 08/29.")
        val month = match.groupValues[1].toInt()
        require(month in 1..12) { "The expiry's month must be 01–12." }
        val year = match.groupValues[2].takeLast(2)
        return "${month.toString().padStart(2, '0')}/$year"
    }

    /** Whether an expiry (`MM/YY`) has passed by [year] and [month] (1–12). */
    fun expired(expiry: String, year: Int, month: Int): Boolean {
        val (m, y) = expiry.split('/').map { it.toInt() }
        val full = 2000 + y
        return full < year || (full == year && m < month)
    }

    /** The security code (CVV, CVC; American Express: CID): 3 or 4 digits; empty: none kept. */
    fun cvv(text: String): String {
        val code = text.trim()
        require(code.isEmpty() || (code.length in 3..4 && code.all { it in '0'..'9' })) { "The security code (CVC) has 3 or 4 digits." }
        return code
    }

    /** The PIN: 4 to 12 digits; empty: none kept. */
    fun pin(text: String): String {
        val pin = text.trim()
        require(pin.isEmpty() || (pin.length in 4..12 && pin.all { it in '0'..'9' })) { "A PIN has 4 to 12 digits." }
        return pin
    }

    /** The number in groups of four, as printed on most cards. */
    fun grouped(digits: String): String = digits.chunked(4).joinToString(" ")

    /** "•••• 4242": only the last four digits. */
    fun masked(last4: String): String = "•••• $last4"
}
