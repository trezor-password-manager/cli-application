package tpm2.cli.tui

import tpm2.app.formatTime
import tpm2.app.ItemText
import tpm2.cli.appLog
import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import tpm2.app.openBrowser
import tpm2.sync.GoogleAuth
import tpm2.sync.GoogleDriveProvider
import tpm2.sync.SyncTargets
import tpm2.vault.DeviceHint
import tpm2.vault.SyncTarget
import kotlin.io.path.deleteIfExists
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.PaymentCard
import tpm2.vault.Version
import tpm2.vault.FileEntry
import tpm2.app.PinKind
import tpm2.app.EntryFormModel
import tpm2.app.FileFormModel
import tpm2.app.NewVaultModel
import tpm2.app.RevealModel
import tpm2.app.Clipboard
import tpm2.app.ConnectedTrezor
import tpm2.vault.FileStatus
import tpm2.vault.GeneratorSettings
import tpm2.vault.ImportAction
import tpm2.vault.ImportPlan
import tpm2.vault.PasswordGenerator
import tpm2.vault.Revealed
import tpm2.vault.Secret
import tpm2.vault.Settings
import tpm2.vault.Vault
import tpm2.vault.Urls
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A centered modal dialog with a function key bar at the bottom. Key actions call [finish] to close
 * with a result; Esc (and by convention F10) closes with `null`.
 */
internal abstract class ResultDialog<T : Any>(title: String) : DialogWindow(title) {
    private var result: T? = null

    /** Feedback on the screen's bottom line, fading (and in the log). */
    protected fun toast(text: String, error: Boolean = false) = Toast.show(textGUI, text, error)
    private val keyBar = KeyBar()

    /** What Enter does, if anything (fields that take Enter themselves, like multi-line ones, don't count). */
    protected var defaultAction: (() -> Unit)? = null

    /** Width as a share of the screen; 0 for "as small as the content allows". */
    protected open val widthPercent = 70

    /** Whether cancelling asks before discarding what was changed in the fields. */
    protected open val confirmDiscard = false

    /** Whether revealed secrets are shown: the frame is red then. */
    protected var showsSecrets = false
        set(value) {
            field = value
            textGUI?.let { gui -> theme = themeFor(gui); invalidate() }
        }

    private fun themeFor(gui: WindowBasedTextGUI) = if (showsSecrets) SECRET_THEME else gui.theme

    /** The fields' values when the dialog opened (or when [rebase] set them). */
    private val baseline = mutableMapOf<Component, Any?>()

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
    }

    /** Whether [finish] gave a result. */
    protected val hasResult: Boolean get() = result != null

    protected fun finish(value: T) {
        result = value
        close()
    }

    /** Puts [body] (with a margin) above the key bar. */
    protected fun layout(body: Component, vararg keys: Key) {
        keyBar.keys = keys.toList()
        val padded = Panel(BorderLayout()).apply {
            addComponent(EmptySpace(TerminalSize(1, 1)), BorderLayout.Location.LEFT)
            addComponent(body, BorderLayout.Location.CENTER)
            addComponent(EmptySpace(TerminalSize(1, 1)), BorderLayout.Location.RIGHT)
        }
        component = Panel(LinearLayout(Direction.VERTICAL).setSpacing(0)).apply {
            addComponent(EmptySpace(TerminalSize(1, 1)))
            addComponent(padded, FILL_GROW)
            addComponent(EmptySpace(TerminalSize(1, 1)))
            addComponent(keyBar, FILL)
        }
    }

    protected fun setKeys(vararg keys: Key) {
        keyBar.keys = keys.toList()
    }

    /** Fits the height to the content again, after rows were added or removed. */
    protected fun refit() {
        val gui = textGUI ?: return
        fit(gui.screen.terminalSize, minWidth = size.columns)
    }

    /** Sizes the dialog for its content, [widthPercent] of the screen and at least [minWidth]. */
    private fun fit(screen: TerminalSize, minWidth: Int = 0) {
        val preferred = preferredSize
        val width = maxOf(preferred.columns, MIN_WIDTH, minWidth, screen.columns * widthPercent / 100)
            .coerceAtMost(maxOf(MAX_WIDTH, preferred.columns))
            .coerceAtMost(screen.columns - 4)
        setFixedSize(TerminalSize(width, preferred.rows.coerceAtMost(screen.rows - 2)))
    }

    protected fun cancelKey(label: String = "Cancel") = Key(KeyType.F10, label) { cancel() }

    /** F10 or Esc: closes without a result; with [confirmDiscard], asks first if a field was changed. */
    protected fun cancel() {
        if (mayDiscard()) close()
    }

    /** Whether what was changed may go: nothing was, or the user says so (with [confirmDiscard]). */
    protected fun mayDiscard(): Boolean {
        val gui = textGUI as? WindowBasedTextGUI
        return !(confirmDiscard && gui != null && changed()) || confirm(gui, "Discard changes?", "Close without saving what you changed?")
    }

    /** Takes [fields]' current values as their unchanged ones, e.g. after the dialog itself filled them in. */
    protected fun rebase(vararg fields: Component) {
        for (f in fields) baseline[f] = valueOf(f)
    }

    /** The parts holding the fields, for [confirmDiscard]: the content, and e.g. pages not shown. */
    protected open fun formParts(): List<Component> = listOf(component)

    /** Changes besides the fields', for [confirmDiscard]. */
    protected open fun otherChanges(): Boolean = false

    private fun allFields() = formParts().flatMap(::fields).distinct()

    private fun changed(): Boolean = otherChanges() ||
        allFields().any { it in baseline && baseline[it] != valueOf(it) } ||
        allFields().any { it !in baseline && valueOf(it).let { v -> v != "" && v != null } }

    private fun fields(c: Component?): List<Component> = when (c) {
        is TextBox, is CheckBox, is RadioBoxList<*>, is ComboBox<*> -> listOf(c)
        is Container -> c.children.flatMap(::fields)
        else -> emptyList()
    }

    private fun valueOf(c: Component): Any? = when (c) {
        is TextBox -> c.text
        is CheckBox -> c.isChecked
        is RadioBoxList<*> -> c.checkedItemIndex
        is ComboBox<*> -> c.selectedIndex
        else -> null
    }

    override fun handleInput(key: KeyStroke): Boolean {
        val action = defaultAction
        val focusedMultiLine = (focusedInteractable as? TextBox)?.let { it.size.rows > 1 } == true
        when {
            key.keyType == KeyType.Escape -> cancel()
            keyBar.handle(key) -> {}
            // A focused button takes Enter itself.
            key.keyType == KeyType.Enter && action != null && !focusedMultiLine && focusedInteractable !is Button -> action()
            else -> return super.handleInput(key)
        }
        return true
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        result = null
        theme = themeFor(textGUI) // needed to measure the content before the window is shown
        fit(textGUI.screen.terminalSize)
        baseline.clear()
        allFields().forEach { baseline[it] = valueOf(it) }
        super.showDialog(textGUI)
        return result
    }

    private companion object {
        const val MIN_WIDTH = 56
        const val MAX_WIDTH = 120
        val SECRET_THEME by lazy { secretTheme() }
    }
}

/** A grid of "name  value/field" rows; the second column takes the rest of the width. */
internal class Form : Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)) {
    fun row(name: String, color: TextColor?, component: Component) = row(if (color == null) Label(name) else fieldName(name, color), component)

    /** A row whose [name] can change (e.g. Secret note / Second note). */
    fun row(name: Label, component: Component) {
        addComponent(name)
        addComponent(component, GRID_FILL)
    }

    /** A row with only the second column, for hints and options. */
    fun note(component: Component) = row("", null, component)
}

internal fun field(text: String = "", rows: Int = 1): EditField =
    if (rows == 1) EditField(TerminalSize(30, 1), text) else EditField(TerminalSize(30, rows), text, TextBox.Style.MULTI_LINE)

internal class PinDialog(kind: PinKind) : ResultDialog<String>("Trezor PIN") {
    override val widthPercent = 0

    init {
        val what = kind.what
        val pin = EditField(TerminalSize(20, 1)).setMask('*').setValidationPattern(Regex("[1-9]*").toPattern())
        val error = ErrorLabel()
        val ok = { if (pin.text.isEmpty()) error.text = "Enter at least one digit." else finish(pin.text) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label("Enter your $what using the layout shown on the Trezor.\nType the position of each digit (like a numeric keypad):"))
                addComponent(Label("   7 8 9\n   4 5 6\n   1 2 3").setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
                addComponent(pin)
                addComponent(error)
            },
            Key(KeyType.F2, "OK", ok),
            cancelKey(),
        )
        defaultAction = ok
    }
}

internal class PassphraseDialog : ResultDialog<PassphraseDialog.Answer>("Trezor passphrase") {
    override val widthPercent = 0

    sealed interface Answer {
        class Typed(val passphrase: String) : Answer
        data object OnDevice : Answer
    }

    init {
        val passphrase = EditField(TerminalSize(40, 1)).setMask('*')
        val ok = { finish(Answer.Typed(passphrase.text)) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label("Passphrase (leave empty for none)."))
                addComponent(hint("A different passphrase opens a different vault."))
                addComponent(passphrase, FILL)
            },
            Key(KeyType.F2, "OK", ok),
            Key(KeyType.F3, "On Trezor") { finish(Answer.OnDevice) },
            cancelKey(),
        )
        defaultAction = ok
    }
}

/** What the add/edit form returns. `null` password, secret note or 2FA key means "keep the current one". */
/**
 * A password's form, new or edited: draws [model]'s state and sends it what's typed and pressed (see
 * [EntryFormModel]). [act] runs the model's long actions (revealing, saving) from the GUI thread;
 * [chooseAttachment] picks a file to attach; [editFile] opens an attached file's window.
 */
internal class EntryDialog(
    private val model: EntryFormModel,
    private val act: (suspend () -> Unit) -> Unit,
    private val chooseAttachment: () -> String? = { null },
    private val editFile: ((FileEntry) -> FileChange?)? = null,
) : ResultDialog<Unit>(if (model.entry == null) "New entry" else "Edit entry") {
    override val confirmDiscard = true

    private val fields = EntryFormModel.Field.entries.associateWith { field ->
        when (field) {
            EntryFormModel.Field.PUBLIC_NOTE -> field(rows = 3)
            EntryFormModel.Field.URL -> field(rows = 2)
            EntryFormModel.Field.NOTE -> field(rows = 4).apply { secret = true }
            EntryFormModel.Field.PASSWORD, EntryFormModel.Field.REPEAT, EntryFormModel.Field.TOTP -> field().apply { secret = true }
            else -> field()
        }
    }
    private val protect = CheckBox("")
    private val noteName = fieldName("", Colors.secret)
    private val hints = EntryFormModel.Row.entries.associateWith { hint("") }
    private val totpCode = TotpCode(width = 16) { fields.getValue(EntryFormModel.Field.TOTP).text }
    private val error = ErrorLabel()
    private val form = Form()
    private val versionLabel = VersionLabel()
    private var fileButtons = listOf<KeyButton>()
    /** What the form was last built for: it's built again when that changes. */
    private var builtFor: Any? = null

    init {
        val s = model.state.value
        for ((f, box) in fields) {
            box.text = s.value(f)
            box.setTextChangeListener { _, _ -> model.set(f, box.text); if (f == EntryFormModel.Field.TOTP) totpCode.update(); showError() }
        }
        protect.setChecked(s.protect)
        protect.addListener { model.setProtect(it); draw() }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(error)
            },
        )
        draw()
        fields.getValue(EntryFormModel.Field.TITLE).takeFocus()
    }

    /** Draws the model's state: the values, masks, names, hints, the rows open, the keys. */
    private fun draw() {
        val s = model.state.value
        for ((f, box) in fields) if (box.text != s.value(f)) box.text = s.value(f)
        val mask = if (s.masked) '*' else null
        fields.getValue(EntryFormModel.Field.PASSWORD).setMask(mask)
        fields.getValue(EntryFormModel.Field.TOTP).setMask(mask)
        // The secret note too, once it's the saved one shown (revealed): F4 shows it, as the password.
        fields.getValue(EntryFormModel.Field.NOTE).setMask(if (s.masked && s.revealed && s.protect) '*' else null)
        fields.getValue(EntryFormModel.Field.REPEAT).setMask('*')
        if (protect.isChecked != s.protect) protect.setChecked(s.protect)
        noteName.text = s.noteLabel
        for ((row, label) in hints) label.text = s.hints[row].orEmpty()
        showError()
        showsSecrets = s.revealed
        totpCode.update()
        versionLabel.show(model.versionLine(::formatTime), s.older != null)
        // The keys first: refitting makes room for them.
        setKeys(*s.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray())
        val older = s.older?.let { listOf(it.index, it.secrets, s.masked) }
        val shape = listOf(s.open, s.repeatShown, s.hasNote, s.hasTotp, s.files.map { it.id }, s.pending, s.versions > 1, older)
        if (shape != builtFor) {
            val wasOlder = (builtFor as? List<*>)?.last() != null
            builtFor = shape
            if (s.older != null) {
                buildOlder(s.older!!, s.masked, s.versions > 1)
                setFocusedInteractable(null) // nothing to type: the keys go to the window
            } else {
                build(s)
            }
            refit()
            if (wasOlder && s.older == null) fields.getValue(EntryFormModel.Field.TITLE).takeFocus()
        }
    }

    /** An older version, read-only: its values as text (F3 copies the password, F5 the code). */
    private fun buildOlder(o: EntryFormModel.Older, masked: Boolean, paged: Boolean) = form.apply {
        removeAllComponents()
        if (paged) versionRow(versionLabel)
        olderRow("Title", Colors.title, o.value(EntryFormModel.Field.TITLE), bold = true)
        olderRow("Username", Colors.username, o.value(EntryFormModel.Field.USERNAME))
        val urls = Urls.of(o.value(EntryFormModel.Field.URL))
        if (urls.size <= 1) olderRow("URL", Colors.url, urls.firstOrNull().orEmpty())
        else urls.forEachIndexed { i, url -> olderRow(if (i == 0) "URLs" else "", Colors.url, url) }
        olderRow("Public note", Colors.note, o.value(EntryFormModel.Field.PUBLIC_NOTE))
        note(EmptySpace())
        olderRow("Password", Colors.secret, olderSecret(o.secrets, masked, o.value(EntryFormModel.Field.PASSWORD)), bold = true)
        val totp = o.value(EntryFormModel.Field.TOTP)
        if (o.secrets && totp.isNotBlank()) {
            row("2FA key", Colors.secret, Panel(BorderLayout()).apply {
                addComponent(Label(olderSecret(true, masked, totp)).setForegroundColor(Colors.secret), BorderLayout.Location.CENTER)
                addComponent(TotpCode(width = 16) { totp }, BorderLayout.Location.RIGHT)
            })
        } else {
            olderRow("2FA key", Colors.secret, olderSecret(o.secrets, masked, totp))
        }
        olderRow(
            if (o.protected) "Secret note" else "Second note", Colors.secret,
            olderSecret(o.secrets, masked && o.protected, o.value(EntryFormModel.Field.NOTE), keepLines = true),
        )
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

    /** The fields, wherever they are (an older version shown in their place). */
    override fun formParts(): List<Component> = listOf(component) + fields.values + protect

    private fun showError() {
        error.text = model.state.value.error.orEmpty()
    }

    private fun build(s: EntryFormModel.State) = form.apply {
        removeAllComponents()
        fun closed(text: String, button: String, open: () -> Unit) = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
            addComponent(hint(text))
            addComponent(KeyButton(button, action = open))
        }
        fun secretRow(row: EntryFormModel.Row, name: Label, saved: Boolean, open: Component) {
            when {
                row in s.open -> {
                    row(name, open)
                    note(hints.getValue(row))
                }
                saved -> row(name, closed("saved", "Change") { openRow(row) })
                else -> row(name, closed("none", "Add") { openRow(row) })
            }
        }
        if (s.versions > 1) versionRow(versionLabel)
        row("Title", Colors.title, fields.getValue(EntryFormModel.Field.TITLE))
        row("Protect", null, protect)
        row("Username", Colors.username, fields.getValue(EntryFormModel.Field.USERNAME))
        row("URLs", Colors.url, fields.getValue(EntryFormModel.Field.URL))
        note(hint("One per line: the same login on several sites."))
        row("Public note", Colors.note, fields.getValue(EntryFormModel.Field.PUBLIC_NOTE))
        note(EmptySpace())
        if (EntryFormModel.Row.PASSWORD in s.open) {
            row("Password", Colors.secret, fields.getValue(EntryFormModel.Field.PASSWORD))
            // Typed twice only while hidden: a shown password can be checked by eye.
            if (s.repeatShown) row("Repeat", Colors.secret, fields.getValue(EntryFormModel.Field.REPEAT))
            note(hints.getValue(EntryFormModel.Row.PASSWORD))
        } else {
            row("Password", Colors.secret, closed("saved", "Change") { openRow(EntryFormModel.Row.PASSWORD) })
        }
        // The key and its live code, right-aligned, on one line (F5 copies the code).
        val totpRow = Panel(BorderLayout()).apply {
            addComponent(fields.getValue(EntryFormModel.Field.TOTP), BorderLayout.Location.CENTER)
            addComponent(totpCode, BorderLayout.Location.RIGHT)
        }
        secretRow(EntryFormModel.Row.TOTP, fieldName("2FA key", Colors.secret), s.hasTotp, totpRow)
        secretRow(EntryFormModel.Row.NOTE, noteName, s.hasNote, fields.getValue(EntryFormModel.Field.NOTE))
        if (s.files.isEmpty() && s.pending.isEmpty()) {
            row("Attached files", Colors.title, closed("none", "Attach") { press(EntryFormModel.Action.ATTACH) })
        } else {
            val files = AttachedFiles(s.files.toMutableList(), { f -> editAttached(f) }) { draw() }
            // A new entry's files wait for Save; a click on one asks whether to drop it.
            val pending = s.pending.zip(s.pendingNames).map { (source, name) ->
                KeyButton("$name · on Save", maxWidth = 32) {
                    if (confirm(textGUI as WindowBasedTextGUI, "Attached files", "Don't attach “$name” after all?")) {
                        model.dropPending(source)
                        draw()
                    }
                }
            }
            pending.forEach(files::addComponent)
            fileButtons = files.buttons + pending
            row("Attached files", Colors.title, files)
        }
    }

    /** Files picked to attach (a new entry's, attached on Save): a change to discard or keep. */
    // A clone isn't saved yet: closing it asks too.
    override fun otherChanges() = model.state.value.pending.isNotEmpty() || model.state.value.copyOf != null

    /** F9 Clone: the new entry's form, filled in from this one; the caller shows it once this one is closed. */
    var cloned: EntryFormModel? = null
        private set

    /** An attached file's window; the model follows what was done there. */
    private fun editAttached(file: FileEntry): FileChange? {
        val change = editFile?.invoke(file)
        when (change) {
            is FileChange.Saved -> model.fileSaved(file.id, change.file)
            FileChange.Deleted -> model.fileDeleted(file.id)
            null -> {}
        }
        return change
    }

    private fun openRow(row: EntryFormModel.Row) {
        model.open(row)
        draw()
        focus(row)
    }

    private fun focus(row: EntryFormModel.Row) = fields.getValue(
        when (row) {
            EntryFormModel.Row.PASSWORD -> EntryFormModel.Field.PASSWORD
            EntryFormModel.Row.TOTP -> EntryFormModel.Field.TOTP
            EntryFormModel.Row.NOTE -> EntryFormModel.Field.NOTE
        },
    ).takeFocus()

    private fun press(action: EntryFormModel.Action) {
        val gui = textGUI as WindowBasedTextGUI
        when (action) {
            EntryFormModel.Action.HELP -> help(model.entry != null)
            EntryFormModel.Action.SAVE -> act { model.save() }
            EntryFormModel.Action.GENERATE -> {
                // Editing: a new version is saved right away; it asks first.
                val question = model.generateQuestion()
                if (question != null && !confirm(gui, "Generate a password", question)) return
                act { model.generate() }
            }
            EntryFormModel.Action.REVEAL -> {
                act { model.reveal() }
                val secrets = listOf(EntryFormModel.Field.PASSWORD, EntryFormModel.Field.REPEAT, EntryFormModel.Field.NOTE, EntryFormModel.Field.TOTP)
                draw()
                rebase(*secrets.map { fields.getValue(it) }.toTypedArray()) // revealed, not changed
            }
            EntryFormModel.Action.HIDE, EntryFormModel.Action.SHOW -> model.toggleMask()
            EntryFormModel.Action.COPY_CODE -> model.copyCode()
            EntryFormModel.Action.COPY_PASSWORD -> model.copyPassword() // an older version's
            EntryFormModel.Action.PURGE -> {
                val question = model.purgeQuestion() ?: return
                if (!confirm(gui, "Purge older versions", question)) return
                act { model.purge() }
            }
            EntryFormModel.Action.ATTACH -> chooseAttachment()?.let { source ->
                act { model.attach(source) }
                draw()
                fileButtons.lastOrNull()?.takeFocus()
                return
            }
            EntryFormModel.Action.DELETE -> model.entry?.let { entry ->
                model.delete() // to the trash: no question
            }
            EntryFormModel.Action.CLONE -> {
                act { cloned = model.clone() }
                if (cloned != null) return finish(Unit)
            }
            EntryFormModel.Action.CANCEL -> return cancel()
        }
        draw()
        when (action) {
            EntryFormModel.Action.GENERATE, EntryFormModel.Action.REVEAL, EntryFormModel.Action.HIDE, EntryFormModel.Action.SHOW ->
                if (model.state.value.done.not() && model.state.value.older == null) focus(EntryFormModel.Row.PASSWORD)
            else -> {}
        }
        if (model.state.value.done) finish(Unit)
    }

    /** F1: what the fields and keys do. */
    private fun help(editing: Boolean) {
        fun table(rows: List<Pair<String, String>>, keys: Boolean) = helpTable(rows, keys)
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("Fields"))
            addComponent(table(listOf(
                "Protect" to "on: the password, 2FA key and secret note are sealed\n" +
                    "to the entry's key: showing them asks the Trezor.\n" +
                    "off: for passwords that matter less: encrypted with the\n" +
                    "vault only, shown and copied without asking; the note\n" +
                    "(Second note then) is searchable. New entries start as\n" +
                    "Settings › General says; unprotecting asks once.",
                "2FA key" to "for 2-step codes: the key a site shows for an\n" +
                    "authenticator app (otpauth:// address or secret).",
                "Secret note" to "recovery codes, PINs, answers to questions…",
            ), keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(table(listOfNotNull(
                "F2" to "save (a change adds a version; nothing is overwritten)",
                if (editing) "F3" to "generate a password, saved right away after asking (the\nold one stays in the history): not lost if you cancel" else
                    "F3" to "generate a password: the entry is saved right away,\nso it isn't lost if you cancel; F2 saves the rest",
                if (editing) "F4" to "reveal the secrets (confirm, if protected); show, hide" else null,
                "F5" to "copy the 2FA code (it shows next to the key)",
                if (editing) "F7" to "attach a file: encrypted into the vault right away, like\nNew › File in the list; Enter or a click on its name opens it"
                else "F7" to "attach a file: encrypted into the vault when you save\n(Enter or a click on it: don't attach it after all)",
                if (editing) "F8" to "move the entry, with its history, to the trash" else null,
                if (editing) "PgUp, PgDn" to "older and newer versions, read-only (F3 copies an\nolder password once revealed); back at the latest: the form" else null,
                if (editing) "F6" to "purge: the older versions go to the trash with the old\nitem; a new one keeps the latest (asks first)" else null,
                if (editing) "F9" to "clone: a new entry, filled in from this one (no history,\nno files); saved when you save it" else null,
                "F10, Esc" to "cancel",
            ), keys = true))
        }
        TextDialog("Help: $title", body).showDialog(textGUI as WindowBasedTextGUI)
    }

}

/**
 * A revealed item's window (see [RevealModel]): the latest version first, PgUp/PgDn (or ←/→) page
 * through older ones; in privacy mode the secrets stay masked until F2. It closes with what's next
 * (edit, all versions, deleted), or nothing.
 */
internal class RevealDialog(
    private val model: RevealModel,
    /** A click on an attached file: shown as text (its window from there); what was done there. */
    private val editFile: ((FileEntry) -> FileChange?)? = null,
) : ResultDialog<RevealModel.Next>(model.title) {
    private val header = Label("").addStyle(SGR.BOLD)
    private val changes = hint("")
    private var totpKey = ""
    private val totpCode = TotpCode { totpKey }
    /** Each row's name and value, by its place (which rows there are doesn't change while paging). */
    private val names = mutableListOf<Label>()
    private val values = mutableListOf<Component>()

    init {
        showsSecrets = true
        val rows = model.rows
        val form = Form().apply {
            row("Version", null, header)
            if (changesShown()) note(changes)
            if (model.leftOut > 0) note(hint(model.leftOutText))
            note(EmptySpace())
            for (r in rows) {
                // A line before the secrets, and before the note.
                if (r.look == RevealModel.Look.SECRET_MAIN || r.look == RevealModel.Look.WORDS) note(EmptySpace())
                if (r.look == RevealModel.Look.SECRET_NOTE) note(EmptySpace())
                val name = fieldName(r.name, color(r.look))
                val value: Component = when (r.look) {
                    RevealModel.Look.CODE -> totpCode
                    RevealModel.Look.WORDS, RevealModel.Look.SECRET_NOTE -> field(rows = r.lines).apply { secret = true }.setReadOnly(true)
                    RevealModel.Look.URL if r.lines > 1 -> field(rows = r.lines).setReadOnly(true)
                    else -> Label("").setForegroundColor(color(r.look)).also { if (r.look == RevealModel.Look.SECRET_MAIN) it.addStyle(SGR.BOLD) }
                }
                names += name
                values += value
                row(name, value)
            }
            if (rows.none { it.look == RevealModel.Look.SECRET_NOTE }) note(EmptySpace())
            val files = model.state.value.files
            if (files.isNotEmpty()) {
                val none = hint("")
                lateinit var buttons: AttachedFiles
                buttons = AttachedFiles(files.toMutableList(), { f -> edited(f) }) { if (buttons.buttons.isEmpty()) none.text = "none" }
                row("Attached files", Colors.title, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(buttons)
                    addComponent(none)
                })
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                if (model.entry.kind == ItemKind.SEED) {
                    addComponent(EmptySpace())
                    BACKUP_ADVICE.forEach { addComponent(hint(it)) }
                }
            },
        )
        defaultAction = { close() }
        draw()
    }

    private fun changesShown() = model.changes.isNotEmpty()

    private fun color(look: RevealModel.Look) = when (look) {
        RevealModel.Look.TITLE -> Colors.title
        RevealModel.Look.USERNAME -> Colors.username
        RevealModel.Look.URL -> Colors.url
        RevealModel.Look.NOTE -> Colors.note
        else -> Colors.secret
    }

    /** Draws the version shown: the header, what changed, the rows' values (masked while hidden), the keys. */
    private fun draw() {
        header.text = model.header(::formatTime)
        changes.text = model.changes
        model.rows.forEachIndexed { i, r ->
            names.getOrNull(i)?.text = r.name
            when (val value = values.getOrNull(i)) {
                is TotpCode -> { totpKey = r.value; value.update() }
                is TextBox -> value.text = r.value
                is Label -> value.text = r.value
                else -> {}
            }
        }
        setKeys(*model.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray())
    }

    private fun edited(file: FileEntry): FileChange? {
        val change = editFile?.invoke(file)
        when (change) {
            is FileChange.Saved -> model.fileChanged(file.id, change.file)
            FileChange.Deleted -> model.fileChanged(file.id, null)
            null -> {}
        }
        return change
    }

    private fun press(action: RevealModel.Action) {
        when (action) {
            RevealModel.Action.SHOW, RevealModel.Action.HIDE -> model.toggleHidden()
            RevealModel.Action.COPY_SECRET -> model.copySecret()
            RevealModel.Action.EDIT -> model.then(RevealModel.Next.EDIT)
            RevealModel.Action.COPY_SECOND -> model.copySecond()
            RevealModel.Action.COPY_USER -> model.copyUser()
            // To the trash: no question; in the trash, for good: asked first.
            RevealModel.Action.DELETE -> {
                val question = model.deleteQuestion
                if (question != null && !confirmDelete(textGUI as WindowBasedTextGUI, "Delete for good", question)) return
                model.delete()
            }
            RevealModel.Action.ALL_VERSIONS -> model.then(RevealModel.Next.ALL)
            RevealModel.Action.CLOSE -> return cancel()
        }
        val s = model.state.value
        s.next?.takeIf { s.closed }?.let { return finish(it) }
        draw()
    }

    override fun handleInput(key: KeyStroke): Boolean = when {
        // On the file buttons, left and right move between them (as in the edit window).
        focusedInteractable is Button && key.keyType in listOf(KeyType.ArrowLeft, KeyType.ArrowRight) -> super.handleInput(key)
        key.keyType == KeyType.PageUp || key.keyType == KeyType.ArrowLeft -> true.also { model.page(-1); draw() }
        key.keyType == KeyType.PageDown || key.keyType == KeyType.ArrowRight -> true.also { model.page(+1); draw() }
        else -> super.handleInput(key)
    }
}

/** What the file window did: [Saved] the file (as it is now), or [Deleted] it. */
internal sealed interface FileChange {
    data class Saved(val file: FileEntry) : FileChange
    data object Deleted : FileChange
}

/**
 * The files attached to an item, one button each; a click opens [editFile] (its edit window). The
 * button follows a rename, and goes when the file is deleted ([onDeleted] runs then). [files] is
 * kept up to date.
 */
internal class AttachedFiles(
    private val files: MutableList<FileEntry>,
    private val editFile: ((FileEntry) -> FileChange?)?,
    private val onDeleted: () -> Unit = {},
) : Panel(LinearLayout(Direction.HORIZONTAL)) {
    val buttons = mutableListOf<KeyButton>()

    init {
        files.toList().forEach(::add)
    }

    private fun add(first: FileEntry) {
        var file = first
        lateinit var button: KeyButton
        button = KeyButton(file.name) {
            when (val change = editFile?.invoke(file)) {
                is FileChange.Saved -> {
                    files[files.indexOfFirst { it.id == file.id }] = change.file
                    file = change.file
                    button.text = file.name
                }
                FileChange.Deleted -> {
                    files.removeAll { it.id == file.id }
                    buttons.remove(button)
                    removeComponent(button)
                    onDeleted()
                }
                null -> {}
            }
        }
        buttons += button
        addComponent(button)
    }
}

/** A help window's table: names (keys in the heading color, if [keys]) and what they are. */
internal fun helpTable(rows: List<Pair<String, String>>, keys: Boolean) =
    Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((name, what) in rows) {
            addComponent(Label(name).addStyle(SGR.BOLD).let { if (keys) it.setForegroundColor(Colors.heading) else it })
            addComponent(Label(what))
        }
    }

/**
 * A file's window (see [FileFormModel]): its title and note (F2 saves them), where it came from, its
 * SHA-256 and how the file there compares; F3 exports it, F4 imports it again from a file chosen, F5
 * restores it to where it came from, F6 (when that changed) imports it again from there, F8 deletes
 * it (asking first). [act] runs the model's long actions; [chooseExport] and [chooseSource] pick
 * where to export to and what to import; [showOwner] opens the item it belongs to ("Belongs to" is
 * a button then; else just its title, e.g. opened from the item).
 */
internal class FileDialog(
    private val model: FileFormModel,
    private val act: (suspend () -> Unit) -> Unit,
    private val chooseExport: (FileEntry) -> String?,
    private val chooseSource: (FileEntry) -> String?,
    showOwner: (() -> Unit)? = null,
) : ResultDialog<Unit>("Edit file") {
    override val confirmDiscard = true

    /** F7: closed to show the file as text next. */
    var viewNext = false
        private set

    private val place = Label("").setForegroundColor(Colors.url)
    private val sha = Label("")
    private val status = Label("")
    private val error = ErrorLabel()
    private var ownerButton: KeyButton? = null

    init {
        val s = model.state.value
        val title = field(s.title).apply { setTextChangeListener { _, _ -> model.set(FileFormModel.Field.TITLE, text); draw() } }
        val note = field(s.note, rows = 3).apply { setTextChangeListener { _, _ -> model.set(FileFormModel.Field.NOTE, text); draw() } }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row("Title", Colors.title, title)
                    note(Label(""))
                    row("Note", Colors.note, note)
                    note(hint("A new title asks the Trezor once: shown when decrypting."))
                    note(Label(""))
                    row("Imported from", Colors.url, place)
                    row("SHA-256", null, sha)
                    row("Content", null, status)
                    s.owner?.let { owner ->
                        note(Label(""))
                        if (showOwner != null) {
                            val button = KeyButton(owner, maxWidth = 40) {
                                showOwner()
                                model.ownerChanged()
                                draw()
                            }
                            ownerButton = button
                            row("Belongs to", Colors.title, Panel(LinearLayout(Direction.HORIZONTAL)).apply { addComponent(button) })
                        } else {
                            row("Belongs to", Colors.title, Label(owner))
                        }
                    }
                }, FILL)
                addComponent(error)
            },
        )
        draw()
    }

    /** Draws the state: where it came from, its checksum, how the file there compares, the keys. */
    private fun draw() {
        val s = model.state.value
        // Fits 80 columns: the path cut on the left, the checksum on two lines.
        place.text = s.file.path?.let { shortPath(kotlin.io.path.Path(it), VALUE_WIDTH) } ?: "not known"
        sha.text = s.file.sha256?.chunked(32)?.joinToString("\n") ?: "not known"
        status.text = s.status.text
        status.setForegroundColor(when (s.status) {
            FileStatus.SAME -> Colors.available
            FileStatus.CHANGED, FileStatus.MISSING -> Colors.warning
            FileStatus.UNKNOWN -> Colors.hint
        })
        s.owner?.let { ownerButton?.text = it }
        error.text = s.error.orEmpty()
        setKeys(*s.keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray())
        refit()
    }

    private fun press(action: FileFormModel.Action) {
        val file = model.state.value.file
        when (action) {
            FileFormModel.Action.HELP -> help()
            FileFormModel.Action.SAVE -> act { model.save() }
            FileFormModel.Action.EXPORT -> chooseExport(file)?.let { target -> act { model.export(target) } }
            FileFormModel.Action.REIMPORT -> chooseSource(file)?.let { source -> act { model.reimport(source) } }
            FileFormModel.Action.RESTORE -> act { model.restore() }
            FileFormModel.Action.UPDATE -> act { model.reimport(null) }
            // To the trash: no question; in the trash, for good: asked first.
            FileFormModel.Action.DELETE -> {
                val question = model.deleteQuestion
                if (question != null && !confirmDelete(textGUI as WindowBasedTextGUI, "Delete for good", question)) return
                model.delete()
            }
            FileFormModel.Action.VIEW -> {
                // Asks first if the title or note was changed.
                if (!mayDiscard()) return
                viewNext = true
                return close()
            }
            FileFormModel.Action.CANCEL -> return cancel()
        }
        draw()
        if (model.state.value.done) finish(Unit)
    }

    private companion object {
        /** What's left of 80 columns beside "Imported from". */
        const val VALUE_WIDTH = 57
    }

    /** F1: what the fields and keys do. Fits 80×24: one line each. */
    private fun help() {
        val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("Fields"))
            addComponent(helpTable(listOf(
                "Title" to "the Trezor shows it when decrypting; not the file name",
                "Note" to "not secret; searchable",
                "Imported from" to "where it was imported from, on this computer",
                "SHA-256" to "the checksum of the content in the vault",
                "Content" to "the file there, by checksum: same, changed or missing",
                "Belongs to" to "the password it's attached to; its button shows it",
            ), keys = false))
            addComponent(EmptySpace())
            addComponent(heading("Keys"))
            addComponent(helpTable(listOf(
                "F2" to "save the title and note",
                "F3" to "export: decrypt a copy to a place you choose (confirm)",
                "F4" to "re-import: a file you choose becomes the content",
                "F5" to "restore: decrypt it back to where it came from (confirm)",
                "F6" to "update: import the changed file there again",
                "F7" to "view: shown as text (decrypted into memory), to edit too",
                "F8" to "to the trash; there, delete it for good (asks first)",
                "F10, Esc" to "close",
            ), keys = true))
        }
        TextDialog("Help: Edit file", body).showDialog(textGUI as WindowBasedTextGUI)
    }
}

/** Shows what an import will do and asks to go ahead. */
internal class ImportPlanDialog(plan: ImportPlan, skipped: List<String>) : ResultDialog<Boolean>("Import") {
    init {
        fun names(action: ImportAction) =
            plan.items.filter { it.action == action }.map { it.entry.title }.let { titles ->
                if (titles.size <= 6) titles.joinToString(", ") else titles.take(6).joinToString(", ") + ", … (${titles.size - 6} more)"
            }
        val summary = Panel(GridLayout(3).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
            fun row(name: String, color: TextColor, count: Int, details: String) {
                addComponent(fieldName(name, color))
                addComponent(Label(count.toString()).addStyle(SGR.BOLD))
                addComponent(hint(details), GRID_FILL)
            }
            row("New", Colors.url, plan.added, names(ImportAction.ADD))
            row("Changed", Colors.username, plan.updated, names(ImportAction.UPDATE))
            row("Unchanged", Colors.title, plan.unchanged, "")
            if (skipped.isNotEmpty()) row("Skipped", Colors.secret, skipped.size, skipped.take(3).joinToString("; "))
        }
        val nothing = plan.added + plan.updated == 0
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(summary, FILL)
                addComponent(EmptySpace())
                addComponent(Label(if (nothing) "The vault is already up to date." else "Changed entries get a new version; the old one stays in the history."))
            },
            Key(KeyType.F2, if (nothing) "OK" else "Import") { finish(true) },
            cancelKey(),
        )
    }
}

/** What F9 returns: the settings, and the open vault's new name (`null` if no vault is open). */
/** Where things are kept, shown in the settings so they can be found (and copied). */
internal data class SettingsPaths(val config: java.nio.file.Path, val log: java.nio.file.Path, val vaults: java.nio.file.Path?)

/** What Sync places works with; the defaults are the real thing, tests replace them. */
internal class SyncSetup(
    /** The open vault, if any: the one to sync or not. */
    val vaultId: String?,
    val targets: List<SyncTarget>,
    val auth: (SyncTarget) -> GoogleAuth = { SyncTargets.googleAuth(it) },
    val account: (GoogleAuth) -> String? = { GoogleDriveProvider(it).account() },
    val hasGoogleClient: () -> Boolean = { SyncTargets.hasGoogleClient() },
    val openBrowser: (String) -> Boolean = ::openBrowser,
    val settle: (SyncTarget, String?, List<SyncTarget>) -> SyncTarget = { t, a, e -> SyncTargets.settleGoogleTarget(t, a, e) },
    val forget: (SyncTarget) -> Unit = { runCatching { SyncTargets.tokenFile(it).deleteIfExists() } },
    /** Moves the sign-in of [from] to [to], replacing [to]'s. */
    val adopt: (from: SyncTarget, to: SyncTarget) -> Unit = { from, to ->
        java.nio.file.Files.move(SyncTargets.tokenFile(from), SyncTargets.tokenFile(to), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    },
    val chooseFolder: (WindowBasedTextGUI) -> java.nio.file.Path? = { FolderChooserDialog("Folder to sync to", downloadsOrHome().parent ?: downloadsOrHome()).showDialog(it) },
    /** Lists a place's vaults to check out ([BrowseDialog]); the one to open, if chosen. `null`: no browsing. */
    val browse: ((WindowBasedTextGUI, SyncTarget) -> VaultChoice.Open?)? = null,
) {
    fun signedIn(target: SyncTarget): Boolean = runCatching { auth(target).signedIn }.getOrDefault(false)
}

/** A new vault's form (see [NewVaultModel]): its name, and the Trezor to make it with; in [folder]. */
internal class NewVaultDialog(private val model: NewVaultModel, folder: java.nio.file.Path) : ResultDialog<Unit>("New vault") {
    override val confirmDiscard = true
    private val error = ErrorLabel()

    init {
        val label = field().apply { setTextChangeListener { _, _ -> model.setLabel(text); error.text = "" } }
        val trezors = model.trezors
        val choice = RadioBoxList<String>().apply {
            model.trezorNames.forEach { addItem(it) }
            if (trezors.isNotEmpty()) setCheckedItemIndex(0)
            addListener { checked, _ -> model.setTrezor(checked) }
        }
        val create = { press(NewVaultModel.Action.CREATE) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row("Name", Colors.title, label)
                    note(hint("e.g. Personal, Work, Family; shown in the vault list."))
                    if (trezors.size > 1) {
                        note(EmptySpace())
                        row("Trezor", null, choice)
                        note(hint("Only Trezors with this one's seed (and passphrase) open the vault."))
                    } else if (trezors.size == 1) {
                        row("Trezor", null, Label(Vault.describe(trezors.single())))
                    }
                    note(EmptySpace())
                    note(hint("In ${shortPath(folder, 50)}"))
                }, FILL)
                addComponent(error)
            },
            *keysOf(model.keys, ::press),
        )
        defaultAction = create
    }

    private fun press(action: NewVaultModel.Action) {
        when (action) {
            NewVaultModel.Action.CREATE -> if (model.create()) finish(Unit) else error.text = model.state.value.error.orEmpty()
            NewVaultModel.Action.CANCEL -> cancel()
        }
    }
}

/** Asks for one line of text, e.g. a name; returns it trimmed, never empty. */
internal class TextInputDialog(title: String, label: String, initial: String = "", hintText: String = "") :
    ResultDialog<String>(title) {
    override val widthPercent = 0
    override val confirmDiscard = true

    init {
        val text = field(initial)
        val error = ErrorLabel()
        val ok = { if (text.text.isBlank()) error.text = "Type a name." else finish(text.text.trim()) }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Form().apply {
                    row(label, Colors.title, text)
                    if (hintText.isNotEmpty()) note(hint(hintText))
                }, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "OK", ok),
            cancelKey(),
        )
        defaultAction = ok
    }
}

/**
 * Vault › Save as: the copy's name, and the folder it goes in (a data folder: the copy is in its
 * `vaults/`), typed or chosen (F3). The name and the folder, trimmed.
 */
internal class SaveAsDialog(name: String, folder: String) : ResultDialog<Pair<String, String>>("Save as") {
    override val widthPercent = 0

    init {
        val nameField = field(name)
        val folderField = EditField(TerminalSize(44, 1), folder)
        val error = ErrorLabel()
        val ok = {
            when {
                nameField.text.isBlank() -> error.text = "Type a name."
                folderField.text.isBlank() -> error.text = "Type or choose a folder (F3)."
                else -> finish(nameField.text.trim() to folderField.text.trim())
            }
        }
        val browse = {
            val start = java.nio.file.Path.of(tpm2.app.expandHome(folderField.text.ifBlank { "~" }))
            FolderChooserDialog("Folder for the copy", if (java.nio.file.Files.isDirectory(start)) start else downloadsOrHome())
                .showDialog(textGUI as WindowBasedTextGUI)?.let { folderField.text = it.toString(); folderField.takeFocus() }
            Unit
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(hint("A copy of the whole vault, opened by the same Trezors."))
                addComponent(EmptySpace())
                addComponent(Form().apply {
                    row("Name", Colors.title, nameField)
                    row("Folder", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                        addComponent(folderField)
                        addComponent(KeyButton("Browse") { browse() })
                    })
                    note(hint("It goes in the folder's vaults/, as Open a folder with vaults finds it."))
                }, FILL)
                addComponent(error)
            },
            Key(KeyType.F2, "Save", ok),
            Key(KeyType.F3, "Browse") { browse() },
            cancelKey(),
        )
        defaultAction = ok
    }
}

/** Read-only text, closed with F10, Enter or Esc. */
internal class TextDialog(title: String, body: Component) : ResultDialog<Unit>(title) {
    override val widthPercent = 0

    init {
        layout(body, cancelKey("Close"))
        defaultAction = { close() }
    }
}

/** Yes (F2, Enter, y) or no; [danger]: it deletes, so the text and F2 [yes] are red, and Enter doesn't say yes. */
private class ConfirmDialog(title: String, text: String, danger: Boolean = false, yes: String = "Yes") : ResultDialog<Boolean>(title) {
    override val widthPercent = 0

    init {
        val label = Label(text)
        if (danger) label.setForegroundColor(TextColor.ANSI.RED_BRIGHT).addStyle(SGR.BOLD)
        // Deleting is F8, as in the lists; anything else F2.
        layout(label, Key(if (danger) KeyType.F8 else KeyType.F2, yes) { finish(true) }.apply { if (danger) danger() }, cancelKey("No"))
        if (!danger) defaultAction = { finish(true) }
    }

    override fun handleInput(key: KeyStroke): Boolean = when (key.character?.lowercaseChar()) {
        'y' -> true.also { finish(true) }
        'n' -> true.also { close() }
        else -> super.handleInput(key)
    }
}

/** Help › About: what tpm2 is. */
internal fun showAbout(gui: WindowBasedTextGUI) {
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading("Trezor Password Manager (tpm2)"))
        addComponent(Label(
            "Passwords, cards, seeds and files, encrypted with your Trezor: the vault\n" +
                "opens only with it, and revealing a protected item asks it again.",
        ))
        addComponent(EmptySpace())
        addComponent(hint("Free software: GNU General Public License, version 2 or later."))
    }
    TextDialog("About", body).showDialog(gui)
}

/** Help for the list: the keys and how searching works. Fits 80×24. */
internal fun showHelp(gui: WindowBasedTextGUI) {
    fun keys(vararg rows: Pair<String, String>) = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((key, what) in rows) {
            addComponent(Label(key).setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(Label(what))
        }
    }
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading("Items: passwords, cards, seeds, files"))
        addComponent(keys(
            "Enter, F2" to "reveal (confirm, if protected: ✓ in P); a file: view it\nas text (Item › Export… saves a copy)",
            "F3" to "copy the password or card number; cleared after ${tpm2.app.SystemClipboard.CLEAR_AFTER_SECONDS} s",
            "F4" to "edit (a password's form: F4 reveals it)",
            "F6" to "show one type: all, passwords, cards… (or click one, under Search)",
            "F7, Ins" to "new: the New menu (password, card, seed, file)",
            "F8, Del" to "move to the trash (View › Show trash: restore, delete for good)",
            "F9" to "this computer's settings (more in Tools; the vault's in Vault)",
            "F10, ^Q" to "quit",
            "/, Esc" to "search (or just type in the list); clear it",
            "Alt+V N I W T H" to "the menus: Vault, New, Item, View, Tools, Help (or a click)",
        ))
        addComponent(hint("Vault list: ● a connected Trezor is known to open it."))
        addComponent(EmptySpace())
        addComponent(heading("Search"))
        addComponent(Label(
            "Every word must match a whole word in the title, username, URL, notes\n" +
                "or a card's or seed's details, ignoring case. Fields: title:, user:,\n" +
                "url:, note:, type:card (password, seed, file); unused:100 (days).",
        ))
        addComponent(Label("  github pavel  user:pavel  note:\"work account\"  type:card  unused:100").setForegroundColor(Colors.url))
    }
    TextDialog("Help", body).showDialog(gui)
}

/** Asks before deleting [entry] with its history. */
internal fun confirmDeleteEntry(gui: WindowBasedTextGUI, entry: Entry): Boolean {
    val who = if (entry.username.isEmpty()) "" else " (${entry.username})"
    return confirmDelete(gui, "Delete", "Delete “${entry.title}”$who?\nThis cannot be undone.")
}

internal fun confirm(gui: WindowBasedTextGUI, title: String, text: String): Boolean =
    ConfirmDialog(title, text).showDialog(gui) == true

/** Asks before deleting something for good: in red, F8 [action] (or y) says yes. */
internal fun confirmDelete(gui: WindowBasedTextGUI, title: String, text: String, action: String = "Delete"): Boolean =
    ConfirmDialog(title, text, danger = true, yes = action).showDialog(gui) == true

/** Shows [e] in a dialog; not when the user cancelled (they know). */
internal fun showError(gui: WindowBasedTextGUI, e: Throwable) {
    if (e is tpm2.trezor.TrezorCancelledException || e is tpm2.app.CancelledException) {
        tpm2.cli.appLog.info { "cancelled by the user" }
        return
    }
    tpm2.cli.appLog.warn(e) { "error shown: ${e.message ?: e.javaClass.simpleName}" }
    // Another tpm2 holds the Trezor: it can be stopped from here.
    if (e is tpm2.app.TrezorInUseException) return stopOther(gui, e)
    val text = when (e) {
        is tpm2.trezor.TrezorException, is tpm2.vault.VaultException, is IllegalArgumentException ->
            e.message ?: e.toString()
        else -> e.message ?: e.toString()
    }
    TextDialog("Error", Label(wrap(text, 60)).addStyle(SGR.BOLD)).showDialog(gui)
}

/** Says which tpm2 holds the Trezor, and stops it if asked (F2); then the action can be tried again. */
private fun stopOther(gui: WindowBasedTextGUI, e: tpm2.app.TrezorInUseException) {
    val text = wrap(e.message.orEmpty(), 60) + "\n\nStop it now? Whatever it hasn't saved is lost."
    if (!ConfirmDialog("Trezor in use", text, yes = "Stop it").showDialog(gui).let { it == true }) return
    val stopped = tpm2.app.OtherTpm2.stop(e.others)
    val said = if (stopped) "Stopped. Try again: the Trezor is free now." else "It didn't stop: close it yourself, or end its process (${e.others.joinToString { it.pid.toString() }})."
    TextDialog(if (stopped) "Stopped" else "Error", Label(wrap(said, 60)).addStyle(SGR.BOLD)).showDialog(gui)
}

private fun wrap(text: String, width: Int): String = text.lines().joinToString("\n") { line ->
    val out = StringBuilder()
    var length = 0
    for (word in line.split(' ')) {
        if (length > 0 && length + 1 + word.length > width) {
            out.append('\n')
            length = 0
        } else if (length > 0) {
            out.append(' ')
            length++
        }
        out.append(word)
        length += word.length
    }
    out
}
