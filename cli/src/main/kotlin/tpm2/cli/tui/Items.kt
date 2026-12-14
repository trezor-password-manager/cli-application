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
import tpm2.vault.seed.SeedWords
import com.googlecode.lanterna.input.KeyStroke
import tpm2.vault.seed.SeedScheme
import tpm2.app.CardFormModel
import tpm2.app.ItemFormModel
import tpm2.app.SeedFormModel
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

/** The widest the seed form's status line (under the words) gets. */
internal const val STATUS_WIDTH = 50

/** How an item reads in the list and the details, by its kind. */
internal object ItemText {
    /** Files shown as entries keep their size here. */
    const val SIZE = tpm2.app.FILE_SIZE_FIELD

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
        val text = if (shares > 1) "$scheme · $shares shares of $words words" else "$scheme · $words words"
        return if (fields[ItemFields.INVALID] == "true") "$text · not valid" else text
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

/**
 * What the card and seed forms share: they draw an [ItemFormModel]'s state (the values, Protect and
 * the note's name, masking, the error, the keys) and send it what's typed and pressed; [act] runs
 * its long actions (saving) from the GUI thread. A form's own fields are bound with [bind].
 */
internal abstract class ItemDialog(
    title: String,
    protected val model: ItemFormModel,
    private val act: (suspend () -> Unit) -> Unit,
) : ResultDialog<Unit>(title) {
    override val confirmDiscard = true

    /** The fields, by the model's names. */
    private val boxes = mutableMapOf<String, EditField>()
    protected val protect = CheckBox("").setChecked(model.state.value.protect).also { box -> box.addListener { model.setProtect(it); draw() } }
    protected val noteName = fieldName("", Colors.secret)
    protected val error = ErrorLabel()

    /** The secrets masked in privacy mode (until F4 shows them). */
    protected abstract val maskable: List<EditField>

    /**
     * Binds [box] to the model's [field]: it starts with its value, and what's typed goes to the model.
     * [formatted]: the box formats itself as it's typed (see [formatDigits]); [listen] gets the change then.
     */
    protected fun bind(field: String, box: EditField, formatted: ((listen: () -> Unit) -> Unit)? = null): EditField {
        boxes[field] = box
        box.text = model.state.value.value(field)
        val changed = { model.set(field, box.text); typed() }
        if (formatted != null) formatted(changed) else box.setTextChangeListener { _, _ -> changed() }
        return box
    }

    /** Something was typed: what follows from it (a check under a field), and the error cleared. */
    protected open fun typed() {
        error.text = model.state.value.error.orEmpty()
    }

    /** Draws the state; then the form's own part ([typed]). */
    protected fun draw() {
        val s = model.state.value
        for ((field, box) in boxes) if (box.text != s.value(field)) box.text = s.value(field)
        val mask = if (s.masked) '*' else null
        maskable.forEach { it.setMask(mask) }
        if (protect.isChecked != s.protect) protect.setChecked(s.protect)
        noteName.text = s.noteLabel
        setKeys(*s.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray())
        typed()
    }

    protected abstract fun help()

    private fun press(action: ItemFormModel.Action) {
        when (action) {
            ItemFormModel.Action.HELP -> help()
            ItemFormModel.Action.SAVE -> act { model.save() }
            ItemFormModel.Action.SHOW, ItemFormModel.Action.HIDE -> model.toggleMask()
            ItemFormModel.Action.DELETE -> model.entry?.let { entry ->
                if (confirmDeleteEntry(textGUI as WindowBasedTextGUI, entry)) model.delete()
            }
            ItemFormModel.Action.CANCEL -> return cancel()
        }
        draw()
        if (model.state.value.done) finish(Unit)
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
}

/**
 * A payment card's form (see [CardFormModel]): the number grouped by four as it's typed, its brand
 * and any warning beside it; the expiry as MM/YY; the holder, CVC and PIN.
 */
internal class CardDialog(private val card: CardFormModel, act: (suspend () -> Unit) -> Unit) :
    ItemDialog(if (card.entry == null) "New card" else "Edit card", card, act) {
    private val number = EditField(TerminalSize(NUMBER_WIDTH, 1)).apply { secret = true }
    private val check = Label("")
    private val expiry = EditField(TerminalSize(6, 1))
    private val expiryHint = hint("")
    private val cvv = EditField(TerminalSize(5, 1)).apply { secret = true; setValidationPattern(Regex("[0-9]{0,4}").toPattern()) }
    private val pin = EditField(TerminalSize(13, 1)).apply { secret = true; setValidationPattern(Regex("[0-9]{0,12}").toPattern()) }
    override val maskable = listOf(number, cvv, pin)

    init {
        if (card.entry != null) showsSecrets = true
        val title = bind(ItemFormModel.TITLE, field())
        // As it's typed: the number in groups of four, the expiry as MM/YY.
        bind(ItemFields.NUMBER, number) { changed -> formatDigits(number, PaymentCard.MAX_DIGITS, PaymentCard::grouped, changed) }
        bind(ItemFields.EXPIRY, expiry) { changed -> formatDigits(expiry, 4, ::expiryText, changed) }
        val holder = bind(ItemFields.HOLDER, field())
        bind(ItemFields.CVV, cvv)
        bind(ItemFields.PIN, pin)
        val publicNote = bind(ItemFormModel.PUBLIC_NOTE, field(rows = 2))
        val secretNote = bind(ItemFormModel.NOTE, field(rows = 3).apply { secret = true })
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
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
            },
        )
        draw()
    }

    /** The number's brand and what looks wrong; under the expiry, MM/YY or "expired". */
    override fun typed() {
        super.typed()
        val result = card.numberCheck()
        check.text = result.text
        check.setForegroundColor(if (result.ok) Colors.available else Colors.warning)
        expiryHint.text = card.expiryHint()
    }

    override fun help() = showHelp(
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
            if (model.state.value.privacy) "F4" to "show or hide the number, CVC and PIN" else null,
            if (model.entry != null) "F8" to "delete the card (asks first)" else null,
            "F10, Esc" to "cancel",
        ),
    )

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
 * A recovery seed's form (see [SeedFormModel]): the words completed as they're typed (the words the
 * one at the caret may be show under them; Tab completes), else whether they check out; a
 * passphrase, and which wallet it's of.
 */
internal class SeedDialog(private val seed: SeedFormModel, act: (suspend () -> Unit) -> Unit) :
    ItemDialog(if (seed.entry == null) "New seed" else "Edit seed", seed, act) {
    private val words = SeedWordsField("").apply { secret = true }
    private val status = hint("")
    private val passphrase = field().apply { secret = true }
    override val maskable = listOf(passphrase)

    init {
        showsSecrets = true // the words are typed in plain sight: a red frame
        val title = bind(ItemFormModel.TITLE, field())
        val wallet = bind(ItemFields.WALLET, field())
        bind(ItemFields.MNEMONIC, words)
        words.afterKey = { typed() }
        bind(ItemFields.PASSPHRASE, passphrase)
        val publicNote = bind(ItemFormModel.PUBLIC_NOTE, field())
        val secretNote = bind(ItemFormModel.NOTE, field(rows = 2).apply { secret = true })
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
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
                addComponent(EmptySpace())
                BACKUP_ADVICE.forEach { addComponent(hint(it)) }
            },
        )
        draw()
    }

    /** While a word is typed: the words it may be (Tab completes); otherwise whether the seed checks out. */
    override fun typed() {
        super.typed()
        val suggestion = words.suggestion()
        val check = seed.seedCheck()
        status.text = suggestion ?: check.text
        // As wide as the field at most: a longer line would squeeze the form's names away.
        if (status.text.length > STATUS_WIDTH) status.text = status.text.take(STATUS_WIDTH - 1) + "…"
        status.setForegroundColor(
            when {
                suggestion == null && check.valid -> Colors.available
                suggestion == null && !check.empty -> Colors.warning // can be saved all the same, marked not valid
                else -> Colors.hint
            },
        )
    }

    override fun help() = showHelp(
        "seed",
        listOf(
            "Words" to "BIP39: 12, 18 or 24 words (Trezor Model One, T, Safe…);\n" +
                "Shamir (SLIP39): shares of 20 or 33 words, one after another.\n" +
                "Each word is checked, and the checksum: a typo shows.\n" +
                "As you type, the words it may be show under it: Tab\n" +
                "completes, then cycles through them (Shift+Tab back);\n" +
                "Space completes once only one fits. After a space, Tab\n" +
                "moves to the next field. One that doesn't check out\n" +
                "is saved all the same, marked not valid",
            "Wallet" to "which Trezor it's of, e.g. its name; optional",
            "Passphrase" to "if the wallet uses one; optional",
            "Protect" to "seeds start protected: showing them asks the Trezor;\n" +
                "off, the second note isn't secret either",
        ),
        listOfNotNull(
            "F2" to "save",
            if (model.state.value.privacy) "F4" to "show or hide the passphrase" else null,
            if (model.entry != null) "F8" to "delete the seed (asks first)" else null,
            "F10, Esc" to "cancel",
        ),
        BACKUP_ADVICE,
    )
}

/**
 * The seed's words, completed as they're typed: [suggestion] lists the words the one at the caret may
 * be (from the wordlist the words before it belong to). While a word is typed, Tab completes it, as
 * far as the candidates agree, and then cycles through them (Shift+Tab back); it never leaves the
 * field then. After a space it moves to the next field as usual. Space or Enter complete a word first
 * when only one fits. A line that's full goes on on the next one (the parser cuts SLIP39 shares by
 * their length when lines aren't whole shares).
 */
internal class SeedWordsField(text: String) : EditField(TerminalSize(30, 4), text, Style.MULTI_LINE) {
    /** Tab cycling through [words] at a word starting at [row], [start]; [index] is the one shown. */
    private class Cycle(val row: Int, val start: Int, val words: List<String>, var index: Int)

    private var cycle: Cycle? = null

    /** Called after every key, once the caret is where it ends up (the change listener runs before). */
    var afterKey: () -> Unit = {}

    /** The word being typed: its line, where it starts, and its letters so far; `null` if the caret isn't at a word's end. */
    private fun current(): Triple<Int, Int, String>? {
        // Change listeners run before the caret moves: it may point past a line just split.
        val row = caretPosition.row.takeIf { it in 0 until lineCount } ?: return null
        val line = getLine(row)
        val column = caretPosition.column.coerceIn(0, line.length)
        if (column < line.length && !line[column].isWhitespace()) return null
        val start = line.lastIndexOf(' ', column - 1).let { if (it < 0) 0 else it + 1 }
        val prefix = line.substring(start, column).lowercase()
        if (prefix.isEmpty() || !prefix.all { it in 'a'..'z' }) return null
        return Triple(row, start, prefix)
    }

    /** The words before the one being typed. */
    private fun previous(row: Int, start: Int): List<String> =
        ((0 until row).map { getLine(it) } + getLine(row).substring(0, start)).joinToString(" ").lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun candidates(): Pair<Triple<Int, Int, String>, List<String>>? {
        val word = current() ?: return null
        return word to SeedWords.candidates(word.third, previous(word.first, word.second))
    }

    /** The cycle still going on at the word being typed, if any. */
    private fun activeCycle(): Cycle? {
        val c = cycle ?: return null
        val word = current() ?: return null
        return c.takeIf { word.first == it.row && word.second == it.start && word.third == it.words[it.index] }
    }

    /**
     * "Tab: abandon · ability · able … +9" (while cycling, the word shown in brackets), or "No seed
     * word starts with “xq”."; `null` if no word is being typed or it's complete.
     */
    fun suggestion(): String? {
        activeCycle()?.let { c -> return list(c.words, c.index) }
        val (word, candidates) = candidates() ?: return null
        return when {
            candidates.isEmpty() -> "No seed word starts with “${word.third}”."
            candidates == listOf(word.third) -> null
            else -> list(candidates, -1)
        }
    }

    /** As many of [words] as fit in [STATUS_WIDTH] (from the one shown, [index], if any), then how many more. */
    private fun list(words: List<String>, index: Int): String {
        val from = index.coerceAtLeast(0).let { if (words.size - it < 3) (words.size - 3).coerceAtLeast(0) else it }
        var text = "Tab:"
        var shown = 0
        for (i in from until words.size) {
            val w = if (i == index) "[${words[i]}]" else words[i]
            val more = words.size - from - shown - 1
            val next = (if (shown == 0) " " else " · ") + w
            if (text.length + next.length + (if (more > 0) " +$more".length else 0) > STATUS_WIDTH) break
            text += next
            shown++
        }
        val rest = words.size - from - shown
        if (rest > 0) text += " +$rest"
        return text
    }

    /** Puts [word] in place of the [length] letters at [row], [start]; the caret after it. */
    private fun replace(row: Int, start: Int, length: Int, word: String) {
        val lines = (0 until lineCount).map { getLine(it) }.toMutableList()
        val line = lines[row]
        lines[row] = line.substring(0, start) + word + line.substring(start + length)
        setText(lines.joinToString("\n"))
        setCaretPosition(row, start + word.length)
    }

    /** Space or Enter: the word at the caret completed if only one word fits it. */
    private fun completeUnique() {
        val (word, candidates) = candidates() ?: return
        val only = candidates.singleOrNull() ?: return
        if (only.length > word.third.length) replace(word.first, word.second, word.third.length, only)
    }

    /**
     * Tab (or Shift+Tab, [step] -1): completes the word being typed as far as the candidates agree,
     * then cycles through them. Returns false if no word is being typed (the focus moves on then).
     */
    private fun tab(step: Int): Boolean {
        activeCycle()?.let { c ->
            c.index = (c.index + step).mod(c.words.size)
            replace(c.row, c.start, current()!!.third.length, c.words[c.index])
            return true
        }
        val (word, candidates) = candidates() ?: return false
        val (row, start, prefix) = word
        val common = SeedWords.commonPrefix(candidates)
        when {
            candidates.isEmpty() -> {} // a typo: nothing fits, but stay
            candidates.size == 1 -> replace(row, start, prefix.length, candidates.single())
            common.length > prefix.length -> replace(row, start, prefix.length, common)
            else -> {
                val index = if (step > 0) 0 else candidates.lastIndex
                cycle = Cycle(row, start, candidates, index)
                replace(row, start, prefix.length, candidates[index])
            }
        }
        return true
    }

    override fun handleKeyStroke(key: KeyStroke): Interactable.Result = handle(key).also { afterKey() }

    private fun handle(key: KeyStroke): Interactable.Result {
        if (isReadOnly) return super.handleKeyStroke(key)
        when {
            key.keyType == KeyType.Tab -> if (tab(+1)) return Interactable.Result.HANDLED
            key.keyType == KeyType.ReverseTab -> if (tab(-1)) return Interactable.Result.HANDLED
            else -> {
                cycle = null
                when {
                    key.keyType == KeyType.Enter -> completeUnique()
                    key.keyType == KeyType.Character && key.character == ' ' && !key.isCtrlDown -> {
                        completeUnique()
                        // A full line goes on on the next one: the words stay in sight (no scrolling sideways).
                        val line = getLine(caretPosition.row)
                        if (caretPosition.column == line.length && line.length + WORD_ROOM > size.columns) {
                            return super.handleKeyStroke(KeyStroke(KeyType.Enter))
                        }
                    }
                    else -> {}
                }
            }
        }
        return super.handleKeyStroke(key)
    }

    private companion object {
        /** The longest seed word (8 letters), a space and the caret. */
        const val WORD_ROOM = 10
    }
}
