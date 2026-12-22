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
import tpm2.app.ItemText
import tpm2.app.formatTime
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

    /** The rows: laid out again when the secrets are revealed (hidden, a row says so, with Reveal). */
    protected val form = Form()
    private val versionLabel = VersionLabel()
    private var builtFor: Any? = null

    /** Lays out the rows: the secrets' fields if [revealed], else [hidden] in their place. */
    protected abstract fun Form.rows(revealed: Boolean)

    /** Lays out an older version's rows, read-only: its values as text ([older] says what's shown). */
    protected abstract fun Form.olderRows(older: ItemFormModel.Older, masked: Boolean)

    /** A note's row of an older version: secret (masked with the rest) while it was protected. */
    protected fun Form.olderNote(older: ItemFormModel.Older, masked: Boolean) = olderRow(
        noteLabel(older.protected), Colors.secret,
        olderSecret(older.secrets, masked && older.protected, older.value(ItemFormModel.NOTE), keepLines = true),
    )

    /** A hidden secret's row: what it says (e.g. a card's last digits), and Reveal. */
    protected fun hidden(field: String): Component = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
        addComponent(hint(model.hiddenText(field)))
        addComponent(KeyButton("Reveal") { press(ItemFormModel.Action.REVEAL) })
    }

    /** The secrets masked in privacy mode (until F4 shows them). */
    protected abstract val maskable: List<EditField>

    /** The secret note: masked with them while it's secret (protected); a second note isn't. */
    protected open val note: EditField? get() = null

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
        note?.setMask(if (s.protect) mask else null)
        if (protect.isChecked != s.protect) protect.setChecked(s.protect)
        noteName.text = s.noteLabel
        if (model.entry != null) showsSecrets = s.revealed
        // The keys first: refitting makes room for them.
        setKeys(*s.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray())
        versionLabel.show(model.versionLine(::formatTime), s.older != null)
        val older = s.older
        val shape = listOf(s.revealed, s.versions > 1, older?.let { listOf(it.index, it.secrets, s.masked) })
        if (shape != builtFor) {
            val wasOlder = (builtFor as? List<*>)?.last() != null
            builtFor = shape
            form.removeAllComponents()
            if (s.versions > 1) form.versionRow(versionLabel)
            if (older != null) {
                form.olderRows(older, s.masked)
                setFocusedInteractable(null) // nothing to type: the keys go to the window
            } else {
                form.rows(s.revealed)
            }
            refit()
            if (wasOlder && older == null) boxes[ItemFormModel.TITLE]?.takeFocus()
        }
        typed()
    }

    /** PgUp, PgDn: the version before or after, wherever the cursor is. */
    override fun handleInput(key: KeyStroke): Boolean {
        val step = pageStep(key)
        if (step == 0 || model.state.value.versions < 2) return super.handleInput(key)
        if (model.canPage(step)) {
            model.page(step)
            draw()
        }
        return true
    }

    // A clone isn't saved yet: closing it asks too.
    override fun otherChanges() = model.state.value.copyOf != null

    /** F9 Clone: the new item's form, filled in from this one; the caller shows it once this one is closed. */
    var cloned: ItemFormModel? = null
        private set

    /** The fields, wherever they are (an older version shown in their place). */
    override fun formParts(): List<Component> = listOf(component) + boxes.values + protect

    protected abstract fun help()

    private fun press(action: ItemFormModel.Action) {
        when (action) {
            ItemFormModel.Action.HELP -> help()
            ItemFormModel.Action.SAVE -> act { model.save() }
            ItemFormModel.Action.REVEAL -> {
                act { model.reveal() }
                draw()
                // Revealed, not changed.
                rebase(*(model.secretFields + ItemFormModel.NOTE).mapNotNull { boxes[it] }.toTypedArray())
            }
            ItemFormModel.Action.SHOW, ItemFormModel.Action.HIDE -> model.toggleMask()
            // An older version's.
            ItemFormModel.Action.COPY_SECRET -> model.copySecret()
            ItemFormModel.Action.COPY_SECOND -> model.copySecond()
            ItemFormModel.Action.PURGE -> {
                val question = model.purgeQuestion() ?: return
                if (!confirm(textGUI as WindowBasedTextGUI, "Purge older versions", question)) return
                act { model.purge() }
            }
            ItemFormModel.Action.DELETE -> model.entry?.let { entry ->
                model.delete() // to the trash: no question
            }
            ItemFormModel.Action.CLONE -> {
                act { cloned = model.clone() }
                if (cloned != null) return finish(Unit)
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

    private val title = bind(ItemFormModel.TITLE, field())
    private val holder = bind(ItemFields.HOLDER, field())
    private val publicNote = bind(ItemFormModel.PUBLIC_NOTE, field(rows = 2))
    private val secretNote = bind(ItemFormModel.NOTE, field(rows = 3).apply { secret = true })
    override val note get() = secretNote

    private fun short(vararg parts: Component) = Panel(LinearLayout(Direction.HORIZONTAL)).apply { parts.forEach(::addComponent) }
    private val numberRow = short(number, check)
    private val expiryRow = short(expiry, expiryHint)
    private val cvvRow = short(cvv)
    private val pinRow = short(pin)

    override fun Form.rows(revealed: Boolean) {
        row("Title", Colors.title, title)
        row("Protect", null, protect)
        note(EmptySpace())
        row("Number", Colors.secret, if (revealed) numberRow else hidden(ItemFields.NUMBER))
        row("Expires", Colors.username, expiryRow)
        row("Holder", Colors.username, holder)
        if (revealed) {
            row("CVC", Colors.secret, cvvRow)
            row("PIN", Colors.secret, pinRow)
        } else {
            row("CVC, PIN", Colors.secret, hint("hidden"))
        }
        note(EmptySpace())
        row("Public note", Colors.note, publicNote)
        row(noteName, if (revealed) secretNote else hint("hidden"))
    }

    override fun Form.olderRows(older: ItemFormModel.Older, masked: Boolean) {
        fun v(field: String) = older.value(field)
        olderRow("Title", Colors.title, v(ItemFormModel.TITLE), bold = true)
        val number = v(ItemFields.NUMBER)
        olderRow(
            "Number", Colors.secret,
            when {
                !older.secrets -> HIDDEN
                number.isEmpty() -> ""
                masked -> "**** **** **** ${number.filter { it.isDigit() }.takeLast(4)}"
                else -> number
            },
            bold = true,
        )
        olderRow("Expires", Colors.username, v(ItemFields.EXPIRY))
        olderRow("Holder", Colors.username, v(ItemFields.HOLDER))
        olderRow("CVC", Colors.secret, olderSecret(older.secrets, masked, v(ItemFields.CVV)))
        olderRow("PIN", Colors.secret, olderSecret(older.secrets, masked, v(ItemFields.PIN)))
        note(EmptySpace())
        olderRow("Public note", Colors.note, v(ItemFormModel.PUBLIC_NOTE))
        olderNote(older, masked)
    }

    init {
        // As it's typed: the number in groups of four, the expiry as MM/YY.
        bind(ItemFields.NUMBER, number) { changed -> formatDigits(number, PaymentCard.MAX_DIGITS, PaymentCard::grouped, changed) }
        bind(ItemFields.EXPIRY, expiry) { changed -> formatDigits(expiry, 4, ::expiryText, changed) }
        bind(ItemFields.CVV, cvv)
        bind(ItemFields.PIN, pin)
        draw() // the rows first: the window focuses the first field when laid out
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
            },
        )
        draw() // the keys (laying out cleared them)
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
            when {
                model.entry != null -> "F4" to "reveal the number, CVC, PIN and note to change them\n(confirm, if protected); then show or hide them"
                model.state.value.privacy -> "F4" to "show or hide the number, CVC and PIN"
                else -> null
            },
            if (model.entry != null) "F8" to "move the card to the trash (View › Show trash restores it)" else null,
            if (model.entry != null) "PgUp, PgDn" to "older and newer versions, read-only; back at the\nlatest: the form" else null,
            if (model.entry != null) "F6" to "purge: the older versions go to the trash with the old\nitem; a new one keeps the latest (asks first)" else null,
            if (model.entry != null) "F9" to "clone: a new one, filled in from this one (no history);\nsaved when you save it" else null,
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

    private val title = bind(ItemFormModel.TITLE, field())
    private val wallet = bind(ItemFields.WALLET, field())
    private val publicNote = bind(ItemFormModel.PUBLIC_NOTE, field())
    private val secretNote = bind(ItemFormModel.NOTE, field(rows = 2).apply { secret = true })
    override val note get() = secretNote

    override fun Form.rows(revealed: Boolean) {
        row("Title", Colors.title, title)
        row("Protect", null, protect)
        row("Wallet", Colors.username, wallet)
        if (revealed) {
            row("Words", Colors.secret, words)
            note(status)
            row("Passphrase", Colors.secret, passphrase)
        } else {
            row("Words", Colors.secret, hidden(ItemFields.MNEMONIC))
            row("Passphrase", Colors.secret, hint("hidden"))
        }
        row("Public note", Colors.note, publicNote)
        row(noteName, if (revealed) secretNote else hint("hidden"))
    }

    override fun Form.olderRows(older: ItemFormModel.Older, masked: Boolean) {
        fun v(field: String) = older.value(field)
        olderRow("Title", Colors.title, v(ItemFormModel.TITLE), bold = true)
        olderRow("Wallet", Colors.username, v(ItemFields.WALLET))
        val words = v(ItemFields.MNEMONIC)
        olderRow(
            "Words", Colors.secret,
            when {
                !older.secrets -> HIDDEN
                words.isBlank() -> ""
                masked -> "Hidden: F4 shows the words."
                else -> ItemText.wordGrid(words)
            },
        )
        olderRow("Passphrase", Colors.secret, olderSecret(older.secrets, masked, v(ItemFields.PASSPHRASE)))
        olderRow("Public note", Colors.note, v(ItemFormModel.PUBLIC_NOTE))
        olderNote(older, masked)
    }

    init {
        showsSecrets = true // the words are typed in plain sight: a red frame
        bind(ItemFields.MNEMONIC, words)
        words.afterKey = { typed() }
        bind(ItemFields.PASSPHRASE, passphrase)
        draw() // the rows first: the window focuses the first field when laid out
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
                addComponent(EmptySpace())
                BACKUP_ADVICE.forEach { addComponent(hint(it)) }
            },
        )
        draw() // the keys (laying out cleared them)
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
            when {
                model.entry != null -> "F4" to "reveal the words, passphrase and note to change them\n(confirm, if protected); then show or hide them"
                model.state.value.privacy -> "F4" to "show or hide the passphrase"
                else -> null
            },
            if (model.entry != null) "F8" to "move the seed to the trash (View › Show trash restores it)" else null,
            if (model.entry != null) "PgUp, PgDn" to "older and newer versions, read-only; back at the\nlatest: the form" else null,
            if (model.entry != null) "F6" to "purge: the older versions go to the trash with the old\nitem; a new one keeps the latest (asks first)" else null,
            if (model.entry != null) "F9" to "clone: a new one, filled in from this one (no history);\nsaved when you save it" else null,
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
