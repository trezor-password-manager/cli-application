package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyType
import tpm2.vault.CardBrand
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Secret
import tpm2.vault.Settings
import tpm2.vault.seed.SeedPhrase
import tpm2.vault.seed.SeedScheme
import java.time.LocalDate

/**
 * Where to get a second Trezor, for the backup advice.
 * TODO: the affiliate link; this placeholder is shown as it is until it's filled in.
 */
internal const val TREZOR_SHOP_URL = "https://trezor.io/?affiliate=PLACEHOLDER"

/** The backup advice shown with seeds. */
internal val BACKUP_ADVICE = listOf(
    "The best backup is two or more Trezors, each keeping the other's",
    "seed in its vault (a vault the other Trezor opens). Another one:",
    TREZOR_SHOP_URL,
)

/** The second note's name: secret while the item is protected, and not otherwise (it's searchable then). */
internal fun noteLabel(protected: Boolean) = if (protected) "Secret note" else "Second note"

/**
 * Keeps [field] holding digits formatted by [format] as they're typed (spaces or a slash put in),
 * at most [maxDigits], the caret staying after the same digit; then calls [changed].
 */
internal fun formatDigits(field: EditField, maxDigits: Int, format: (String) -> String, changed: () -> Unit = {}) {
    var busy = false
    field.setValidationPattern(Regex("[0-9 /]*").toPattern())
    field.setTextChangeListener { _, _ ->
        if (!busy) {
            val text = field.text
            val caret = field.caretPosition.column
            val digitsBefore = text.take(caret).count { it.isDigit() }
            val formatted = format(text.filter { it.isDigit() }.take(maxDigits))
            if (formatted != text) {
                busy = true
                field.text = formatted
                // Typing at the end (the usual case) stays at the end, whatever was put in.
                var at = if (caret >= text.length) formatted.length else 0
                var seen = 0
                while (at < formatted.length && seen < digitsBefore) {
                    if (formatted[at].isDigit()) seen++
                    at++
                }
                field.setCaretPosition(at.coerceAtMost(formatted.length))
                busy = false
            }
            changed()
        }
    }
}

/** What the card and seed forms give: the item's public and secret parts. */
internal data class ItemForm(
    val title: String,
    val publicNote: String,
    val fields: Map<String, String>,
    val secretFields: Map<String, String>,
    val secretNote: String,
    val protect: Boolean,
) {
    override fun toString() = "ItemForm($title, ***)"
}

/** How an item reads in the list and the details, by its kind. */
internal object ItemText {
    /** Files shown as entries keep their size here. */
    const val SIZE = "size"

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

    /** What: a login's URL, "Visa •••• 4242 · 08/29", "BIP39 · 24 words", a file's size. */
    fun detail(e: Entry) = when (e.kind) {
        ItemKind.LOGIN -> e.url
        ItemKind.CARD -> card(e.fields)
        ItemKind.SEED -> seed(e.fields)
        ItemKind.FILE -> e.fields[SIZE].orEmpty()
    }

    fun card(fields: Map<String, String>): String = listOfNotNull(
        listOfNotNull(CardBrand.of(fields[ItemFields.BRAND])?.title, fields[ItemFields.LAST4]?.let(PaymentCard::masked)).joinToString(" "),
        fields[ItemFields.EXPIRY]?.let { e -> if (expired(e)) "$e expired" else e },
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    fun seed(fields: Map<String, String>): String {
        val scheme = SeedScheme.of(fields[ItemFields.SCHEME])?.title ?: "Seed"
        val words = fields[ItemFields.WORDS] ?: return scheme
        val shares = fields[ItemFields.SHARES]?.toIntOrNull() ?: 1
        return if (shares > 1) "$scheme · $shares shares of $words words" else "$scheme · $words words"
    }

    fun expired(expiry: String) = runCatching { LocalDate.now().let { PaymentCard.expired(expiry, it.year, it.monthValue) } }.getOrDefault(false)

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

/** The keys and the F8 delete shared by the card and seed forms. */
internal abstract class ItemDialog(title: String) : ResultDialog<ItemForm>(title) {
    override val confirmDiscard = true

    /** F8 was pressed and confirmed: the caller deletes the item (the dialog gives no result then). */
    var deleteRequested = false
        private set

    protected fun deleteKey(existing: Entry?): Key? = existing?.let { entry ->
        Key(KeyType.F8, "Delete") {
            if (confirmDeleteEntry(textGUI as WindowBasedTextGUI, entry)) {
                deleteRequested = true
                close()
            }
        }.danger()
    }

    protected fun showHelp(title: String, rows: List<Pair<String, String>>, keys: List<Pair<String, String>>, footer: List<String> = emptyList()) {
        fun table(rows: List<Pair<String, String>>, keys: Boolean) =
            Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
                for ((name, what) in rows) {
                    addComponent(Label(name).addStyle(SGR.BOLD).let { if (keys) it.setForegroundColor(Colors.heading) else it })
                    addComponent(Label(what))
                }
            }
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("Fields"))
            addComponent(table(rows, keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(table(keys, keys = true))
            if (footer.isNotEmpty()) {
                addComponent(EmptySpace())
                footer.forEach { addComponent(hint(it)) }
            }
        }
        TextDialog("Help: $title", body).showDialog(textGUI as WindowBasedTextGUI)
    }

    /** The Protect box (on its own row, under the title); [noteName] follows it (see [noteLabel]). */
    protected fun protectBox(checked: Boolean, noteName: Label): CheckBox = CheckBox("").setChecked(checked).also { box ->
        noteName.text = noteLabel(checked)
        box.addListener { noteName.text = noteLabel(it) }
    }
}

/**
 * A payment card: number (grouped by four as it's typed; its brand shown, and a warning if it
 * doesn't look right, though any number is kept), expiry (MM/YY), holder, security code and PIN.
 * Editing starts from the revealed [secret].
 */
internal class CardDialog(existing: Entry?, secret: Secret?, settings: Settings, protectNew: Boolean) :
    ItemDialog(if (existing == null) "New card" else "Edit card") {

    init {
        val privacy = settings.privacyMode
        val fields = existing?.fields.orEmpty()
        val secrets = secret?.fields.orEmpty()
        if (secret != null) showsSecrets = true
        val title = field(existing?.title ?: "")
        val noteName = fieldName("", Colors.secret)
        val protect = protectBox(existing?.protected ?: protectNew, noteName)
        val number = EditField(TerminalSize(NUMBER_WIDTH, 1), secrets[ItemFields.NUMBER]?.let(PaymentCard::grouped) ?: "")
            .apply { this.secret = true; if (privacy) setMask('*') }
        val check = Label("")
        val expiry = EditField(TerminalSize(6, 1), fields[ItemFields.EXPIRY] ?: "")
        val expiryHint = hint("")
        val holder = field(fields[ItemFields.HOLDER] ?: "")
        val cvv = EditField(TerminalSize(5, 1), secrets[ItemFields.CVV] ?: "").apply { this.secret = true; if (privacy) setMask('*') }
        val pin = EditField(TerminalSize(13, 1), secrets[ItemFields.PIN] ?: "").apply { this.secret = true; if (privacy) setMask('*') }
        cvv.setValidationPattern(Regex("[0-9]{0,4}").toPattern())
        pin.setValidationPattern(Regex("[0-9]{0,12}").toPattern())
        val publicNote = field(existing?.publicNote ?: "", rows = 2)
        val secretNote = field(secret?.note ?: "", rows = 3).apply { this.secret = true }
        val error = ErrorLabel()

        /** The brand, and what looks wrong (only a warning: any number is kept). */
        fun showCheck() {
            val digits = number.text.filter { it.isDigit() }
            val result = if (digits.length < PaymentCard.MIN_DIGITS) null else runCatching { PaymentCard.check(digits) }.getOrNull()
            val brand = (result?.brand ?: PaymentCard.brand(digits))?.title
            check.text = when {
                digits.isEmpty() -> ""
                result == null -> brand.orEmpty()
                result.warnings.isEmpty() -> "✓ $brand"
                else -> listOfNotNull(brand, result.warnings.first()).joinToString(" · ")
            }
            check.setForegroundColor(if (result != null && result.warnings.isEmpty()) Colors.available else Colors.warning)
        }
        fun showExpiry() {
            val normalized = runCatching { PaymentCard.expiry(expiry.text) }.getOrNull()
            expiryHint.text = when {
                expiry.text.isEmpty() -> "MM/YY"
                normalized == null -> ""
                ItemText.expired(normalized) -> "expired"
                else -> ""
            }
        }
        // As it's typed: the number in groups of four, the expiry as MM/YY.
        formatDigits(number, PaymentCard.MAX_DIGITS, PaymentCard::grouped) { showCheck() }
        formatDigits(expiry, 4, ::expiryText) { showExpiry() }
        showCheck()
        showExpiry()

        fun short(vararg parts: Component) = Panel(LinearLayout(Direction.HORIZONTAL)).apply { parts.forEach(::addComponent) }
        val form = Form().apply {
            row("Title", Colors.title, title)
            row("Protect", null, protect)
            note(EmptySpace())
            row("Number", Colors.secret, short(number, check))
            row("Expires", Colors.username, short(expiry, expiryHint))
            row("Holder", Colors.username, holder)
            row("CVC", Colors.secret, short(cvv))
            row("PIN", Colors.secret, short(pin))
            note(EmptySpace())
            row("Public note", Colors.note, publicNote)
            row(noteName, secretNote)
        }

        val save: () -> Unit = {
            runCatching {
                val card = PaymentCard.check(number.text)
                val exp = expiry.text.takeIf { it.isNotBlank() }?.let(PaymentCard::expiry)
                val code = PaymentCard.cvv(cvv.text)
                val pinCode = PaymentCard.pin(pin.text)
                val last4 = card.digits.takeLast(4)
                ItemForm(
                    title = title.text.trim().ifEmpty { "${card.brand?.title ?: "Card"} ${PaymentCard.masked(last4)}" },
                    publicNote = publicNote.text.trim(),
                    fields = buildMap {
                        card.brand?.let { put(ItemFields.BRAND, it.name) }
                        put(ItemFields.LAST4, last4)
                        exp?.let { put(ItemFields.EXPIRY, it) }
                        holder.text.trim().takeIf { it.isNotEmpty() }?.let { put(ItemFields.HOLDER, it) }
                    },
                    secretFields = buildMap {
                        put(ItemFields.NUMBER, card.digits)
                        if (code.isNotEmpty()) put(ItemFields.CVV, code)
                        if (pinCode.isNotEmpty()) put(ItemFields.PIN, pinCode)
                    },
                    secretNote = secretNote.text,
                    protect = protect.isChecked,
                )
            }.onSuccess { finish(it) }.onFailure { error.text = it.message ?: "Check the card's details." }
        }
        lateinit var keys: () -> Array<Key>
        keys = {
            listOfNotNull(
                Key(KeyType.F1, "Help") {
                    showHelp(
                        "card",
                        listOf(
                            "Protect" to "on: showing the number asks the Trezor; off: it\n" +
                                "doesn't, and the second note isn't secret either",
                            "Number" to "any card's; its brand shows, and a warning if the\n" +
                                "length or the check digit looks wrong (it's kept anyway)",
                            "Expires" to "MM/YY, as on the card",
                            "Holder" to "the name on the card",
                            "CVC, PIN" to "the 3-digit code on the back (4 on the front of an\n" +
                                "American Express), the PIN; both optional",
                            "Title" to "left empty: the brand and the last four digits",
                        ),
                        listOfNotNull(
                            "F2" to "save",
                            if (privacy) "F4" to "show or hide the number, CVC and PIN" else null,
                            if (existing != null) "F8" to "delete the card (asks first)" else null,
                            "F10, Esc" to "cancel",
                        ),
                    )
                },
                Key(KeyType.F2, "Save", save),
                if (privacy) Key(KeyType.F4, if (number.mask == null) "Hide" else "Show") {
                    val mask = if (number.mask == null) '*' else null
                    listOf(number, cvv, pin).forEach { it.setMask(mask) }
                    setKeys(*keys())
                } else null,
                deleteKey(existing),
                cancelKey(),
            ).toTypedArray()
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
            },
            *keys(),
        )
    }

    private companion object {
        /** 19 digits in groups of four, and the caret. */
        const val NUMBER_WIDTH = 24

        /** "08/29" from "0829"; a first digit over 1 is a month on its own ("8" → "08/"). */
        fun expiryText(digits: String): String {
            val d = if (digits.isNotEmpty() && digits[0] > '1') "0$digits".take(4) else digits
            return if (d.length > 2) d.take(2) + "/" + d.drop(2) else d
        }
    }
}

/**
 * A recovery seed: BIP-39 words or SLIP-39 (Shamir) shares, checked as they're typed (words may be
 * given by their first four letters); a passphrase, and which wallet it's of. Seeds start protected.
 */
internal class SeedDialog(existing: Entry?, secret: Secret?, settings: Settings) :
    ItemDialog(if (existing == null) "New seed" else "Edit seed") {

    init {
        val privacy = settings.privacyMode
        val fields = existing?.fields.orEmpty()
        val secrets = secret?.fields.orEmpty()
        showsSecrets = true // the words are typed in plain sight: a red frame
        val title = field(existing?.title ?: "")
        val wallet = field(fields[ItemFields.WALLET] ?: "")
        val noteName = fieldName("", Colors.secret)
        val protect = protectBox(existing?.protected ?: true, noteName)
        val words = field(secrets[ItemFields.MNEMONIC] ?: "", rows = 4).apply { this.secret = true }
        val status = hint("")
        val passphrase = field(secrets[ItemFields.PASSPHRASE] ?: "").apply { this.secret = true; if (privacy) setMask('*') }
        val publicNote = field(existing?.publicNote ?: "")
        val secretNote = field(secret?.note ?: "", rows = 2).apply { this.secret = true }
        val error = ErrorLabel()

        fun check() {
            status.text = if (words.text.isBlank()) {
                "12, 18 or 24 words; Shamir: a share per line"
            } else {
                runCatching { SeedPhrase.parse(words.text) }.fold({ "✓ ${it.summary}" }, { it.message.orEmpty() })
            }
            status.setForegroundColor(if (status.text.startsWith("✓")) Colors.available else Colors.hint)
        }
        words.setTextChangeListener { _, _ -> check() }
        check()

        val form = Form().apply {
            row("Title", Colors.title, title)
            row("Protect", null, protect)
            row("Wallet", Colors.username, wallet)
            row("Words", Colors.secret, words)
            note(status)
            row("Passphrase", Colors.secret, passphrase)
            row("Public note", Colors.note, publicNote)
            row(noteName, secretNote)
        }

        val save = {
            runCatching {
                val seed = SeedPhrase.parse(words.text)
                ItemForm(
                    title = title.text.trim().ifEmpty { wallet.text.trim().ifEmpty { "Seed" } },
                    publicNote = publicNote.text.trim(),
                    fields = buildMap {
                        put(ItemFields.SCHEME, seed.scheme.id)
                        put(ItemFields.WORDS, seed.words.toString())
                        if (seed.shares.size > 1) put(ItemFields.SHARES, seed.shares.size.toString())
                        wallet.text.trim().takeIf { it.isNotEmpty() }?.let { put(ItemFields.WALLET, it) }
                    },
                    secretFields = buildMap {
                        put(ItemFields.MNEMONIC, seed.text)
                        if (passphrase.text.isNotEmpty()) put(ItemFields.PASSPHRASE, passphrase.text)
                    },
                    secretNote = secretNote.text,
                    protect = protect.isChecked,
                )
            }.onSuccess { finish(it) }.onFailure { error.text = it.message ?: "Check the words." }
            Unit
        }
        lateinit var keys: () -> Array<Key>
        keys = {
            listOfNotNull(
                Key(KeyType.F1, "Help") {
                    showHelp(
                        "seed",
                        listOf(
                            "Words" to "BIP39: 12, 18 or 24 words (Trezor Model One, T, Safe…);\n" +
                                "Shamir (SLIP39): shares of 20 or 33 words, one per line.\n" +
                                "Each word is checked, and the checksum: a typo shows.\n" +
                                "The first 4 letters of a word are enough",
                            "Wallet" to "which Trezor it's of, e.g. its name; optional",
                            "Passphrase" to "if the wallet uses one; optional",
                            "Protect" to "seeds start protected: showing them asks the Trezor;\n" +
                                "off, the second note isn't secret either",
                        ),
                        listOfNotNull(
                            "F2" to "save",
                            if (privacy) "F4" to "show or hide the passphrase" else null,
                            if (existing != null) "F8" to "delete the seed (asks first)" else null,
                            "F10, Esc" to "cancel",
                        ),
                        BACKUP_ADVICE,
                    )
                },
                Key(KeyType.F2, "Save", save),
                if (privacy) Key(KeyType.F4, if (passphrase.mask == null) "Hide" else "Show") {
                    passphrase.setMask(if (passphrase.mask == null) '*' else null)
                    setKeys(*keys())
                } else null,
                deleteKey(existing),
                cancelKey(),
            ).toTypedArray()
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
                addComponent(EmptySpace())
                BACKUP_ADVICE.forEach { addComponent(hint(it)) }
            },
            *keys(),
        )
    }
}
