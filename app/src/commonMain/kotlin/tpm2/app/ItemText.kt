package tpm2.app

import tpm2.vault.CardBrand
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Urls
import tpm2.vault.seed.SeedScheme

/** Today, as (year, month): to tell an expired card. */
expect fun today(): Pair<Int, Int>

/** How an item reads in the list and the details, by its kind. */
object ItemText {
    /** Files shown as entries keep their size here. */
    const val SIZE = FILE_SIZE_FIELD

    /** The list's Type column (4 wide). */
    fun type(kind: ItemKind) = when (kind) {
        ItemKind.LOGIN -> "Pass"
        ItemKind.CARD -> "Card"
        ItemKind.SEED -> "Seed"
        ItemKind.FILE -> "File"
    }

    /** Who: a login's username, a card's holder, a seed's wallet. */
    fun who(e: Entry) = when (e.kind) {
        ItemKind.LOGIN -> e.username
        ItemKind.CARD -> e.fields[ItemFields.HOLDER].orEmpty()
        ItemKind.SEED -> e.fields[ItemFields.WALLET].orEmpty()
        ItemKind.FILE -> ""
    }

    /** What: a login's URL ("github.com +2" with more), "Visa •••• 4242 · 08/29", "BIP39 · 24 words", a file's size. */
    fun detail(e: Entry) = when (e.kind) {
        ItemKind.LOGIN -> urls(e.url)
        ItemKind.CARD -> card(e.fields)
        ItemKind.SEED -> seed(e.fields)
        ItemKind.FILE -> e.fields[SIZE].orEmpty()
    }

    /** URLs (one per line) on one line: the first, "+2" for the others. */
    fun urls(text: String): String {
        val all = Urls.of(text)
        return if (all.size <= 1) all.firstOrNull().orEmpty() else "${all.first()} +${all.size - 1}"
    }

    fun card(fields: Map<String, String>): String = listOfNotNull(
        listOfNotNull(CardBrand.of(fields[ItemFields.BRAND])?.title, fields[ItemFields.LAST4]?.let(PaymentCard::masked)).joinToString(" "),
        fields[ItemFields.EXPIRY]?.let { e -> if (expired(e)) "$e expired" else e },
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    fun seed(fields: Map<String, String>): String {
        val scheme = SeedScheme.of(fields[ItemFields.SCHEME])?.title ?: "Seed"
        val words = fields[ItemFields.WORDS] ?: return scheme
        val shares = fields[ItemFields.SHARES]?.toIntOrNull() ?: 1
        val text = if (shares > 1) "$scheme · $shares shares of $words words" else "$scheme · $words words"
        return if (fields[ItemFields.INVALID] == "true") "$text · not valid" else text
    }

    fun expired(expiry: String) = runCatching { today().let { (year, month) -> PaymentCard.expired(expiry, year, month) } }.getOrDefault(false)

    /** The words, numbered, four to a line; each share under its own heading. */
    fun wordGrid(mnemonic: String): String {
        val shares = mnemonic.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return shares.mapIndexed { s, share ->
            val words = share.split(' ')
            val grid = words.chunked(4).mapIndexed { row, line ->
                line.mapIndexed { i, w -> "${(row * 4 + i + 1).toString().padStart(2)} ${w.padEnd(9)}" }.joinToString(" ").trimEnd()
            }.joinToString("\n")
            if (shares.size > 1) "Share ${s + 1}\n$grid" else grid
        }.joinToString("\n\n")
    }

    /** Field names as the reveal window's "Changed:" line says them. */
    val fieldNames = mapOf(
        ItemFields.HOLDER to "holder", ItemFields.EXPIRY to "expiry", ItemFields.NUMBER to "number",
        ItemFields.CVV to "CVC", ItemFields.PIN to "PIN", ItemFields.WALLET to "wallet",
        ItemFields.MNEMONIC to "words", ItemFields.PASSPHRASE to "passphrase",
    )
}

