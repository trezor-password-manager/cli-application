package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.vault.Entry
import tpm2.vault.GeneratorSettings
import tpm2.vault.PasswordGenerator
import tpm2.vault.Secret
import tpm2.vault.Settings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A centered modal dialog with a function key bar at the bottom. Key actions call [finish] to close
 * with a result; Esc (and by convention F10) closes with `null`.
 */
internal abstract class ResultDialog<T : Any>(title: String) : DialogWindow(title) {
    private var result: T? = null
    private val keyBar = KeyBar()

    /** What Enter does, if anything (fields that take Enter themselves, like multi-line ones, don't count). */
    protected var defaultAction: (() -> Unit)? = null

    /** Width as a share of the screen; 0 for "as small as the content allows". */
    protected open val widthPercent = 70

    init {
        setHints(listOf(Window.Hint.MODAL, Window.Hint.CENTERED))
    }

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

    protected fun cancelKey(label: String = "Cancel") = Key(KeyType.F10, label) { close() }

    override fun handleInput(key: KeyStroke): Boolean {
        val action = defaultAction
        val focusedMultiLine = (focusedInteractable as? TextBox)?.let { it.size.rows > 1 } == true
        when {
            key.keyType == KeyType.Escape -> close()
            keyBar.handle(key) -> {}
            key.keyType == KeyType.Enter && action != null && !focusedMultiLine -> action()
            else -> return super.handleInput(key)
        }
        return true
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        result = null
        theme = textGUI.theme // needed to measure the content before the window is shown
        val screen = textGUI.screen.terminalSize
        val preferred = preferredSize
        val width = maxOf(preferred.columns, MIN_WIDTH, screen.columns * widthPercent / 100)
            .coerceAtMost(maxOf(MAX_WIDTH, preferred.columns))
            .coerceAtMost(screen.columns - 4)
        setFixedSize(TerminalSize(width, preferred.rows.coerceAtMost(screen.rows - 2)))
        super.showDialog(textGUI)
        return result
    }

    private companion object {
        const val MIN_WIDTH = 56
        const val MAX_WIDTH = 120
    }
}

/** A grid of "name  value/field" rows; the second column takes the rest of the width. */
private class Form : Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)) {
    fun row(name: String, color: TextColor?, component: Component) {
        addComponent(if (color == null) Label(name) else fieldName(name, color))
        addComponent(component, GRID_FILL)
    }

    /** A row with only the second column, for hints and options. */
    fun note(component: Component) = row("", null, component)
}

private fun field(text: String = "", rows: Int = 1): TextBox =
    if (rows == 1) TextBox(TerminalSize(30, 1), text) else TextBox(TerminalSize(30, rows), text, TextBox.Style.MULTI_LINE)

internal class PinDialog(type: PinMatrixRequest.PinMatrixRequestType?) : ResultDialog<String>("Trezor PIN") {
    override val widthPercent = 0

    init {
        val what = when (type) {
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewFirst -> "new PIN"
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewSecond -> "new PIN again"
            else -> "PIN"
        }
        val pin = TextBox(TerminalSize(20, 1)).setMask('*').setValidationPattern(Regex("[1-9]*").toPattern())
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
        val passphrase = TextBox(TerminalSize(40, 1)).setMask('*')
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

/** What the add/edit form returns. `null` password or secret note means "keep the current one". */
internal data class EntryForm(
    val title: String,
    val username: String,
    val url: String,
    val publicNote: String,
    val password: String?,
    val secretNote: String?,
)

/**
 * Add/edit form. In privacy mode the password is masked and typed twice; otherwise it's typed once in
 * plain sight.
 *
 * When editing, [reveal] (one confirmation on the Trezor) fills in the current password and secret
 * note so they can be seen and changed. It returns `null` if revealing failed (it reports the error).
 */
internal class EntryDialog(existing: Entry?, settings: Settings, reveal: (() -> Secret?)? = null) :
    ResultDialog<EntryForm>(if (existing == null) "New entry" else "Edit entry") {
    private var revealed: Secret? = null

    init {
        val privacy = settings.privacyMode
        val title = field(existing?.title ?: "")
        val username = field(existing?.username ?: "")
        val url = field(existing?.url ?: "")
        val publicNote = field(existing?.publicNote ?: "", rows = 3)
        val password = field().apply { if (privacy) setMask('*') }
        val repeat = field().setMask('*')
        val keepHint = if (existing != null) "Leave empty to keep the current password." else ""
        val generated = hint(keepHint)
        val secretNote = field(rows = 4)
        val replaceNote = CheckBox("Replace the secret note")
        val error = ErrorLabel()

        if (existing != null) {
            secretNote.isEnabled = false
            replaceNote.addListener { secretNote.isEnabled = it }
        }

        val form = Form().apply {
            row("Title", Colors.title, title)
            row("Username", Colors.username, username)
            row("URL", Colors.url, url)
            row("Public note", Colors.note, publicNote)
            note(hint("Not secret: readable when the vault is open; searchable."))
            row("Password", Colors.secret, password)
            if (privacy) row("Repeat", Colors.secret, repeat)
            note(generated)
            if (existing != null) note(replaceNote)
            row("Secret note", Colors.secret, secretNote)
        }

        val save = {
            error.text = when {
                title.text.isBlank() -> "The title must not be empty."
                existing == null && password.text.isEmpty() -> "Enter a password."
                privacy && password.text != repeat.text -> "The passwords don't match."
                else -> {
                    var newPassword = password.text.ifEmpty { null }
                    var newNote = if (existing == null || replaceNote.isChecked) secretNote.text else null
                    val known = revealed
                    if (existing != null && known != null) {
                        // The whole secret is known: hand it over complete so that saving needs no
                        // second confirmation, or leave it out if nothing about it changes.
                        val pw = newPassword ?: known.password
                        val note = newNote ?: known.note
                        val labelChanged = title.text.trim() != existing.title || username.text.trim() != existing.username
                        val changed = labelChanged || pw != known.password || note != known.note
                        newPassword = pw.takeIf { changed }
                        newNote = note.takeIf { changed }
                    }
                    finish(EntryForm(
                        title = title.text.trim(),
                        username = username.text.trim(),
                        url = url.text.trim(),
                        publicNote = publicNote.text.trim(),
                        password = newPassword,
                        secretNote = newNote,
                    ))
                    ""
                }
            }
        }
        val generate = {
            try {
                val value = PasswordGenerator.generate(settings.generator)
                password.text = value
                repeat.text = value
                generated.text = if (privacy) "Generated ${value.length} characters." else ""
            } catch (e: IllegalArgumentException) {
                generated.text = "${e.message} Fix it in the settings (F9)."
            }
        }
        fun setMasked(masked: Boolean) {
            password.setMask(if (masked) '*' else null)
            repeat.setMask(if (masked) '*' else null)
        }

        lateinit var keys: () -> Array<Key>
        val revealKey = {
            when {
                reveal == null -> null
                revealed == null -> Key(KeyType.F4, "Reveal") {
                    val secret = reveal()
                    if (secret != null) {
                        revealed = secret
                        password.text = secret.password
                        repeat.text = secret.password
                        replaceNote.isChecked = true
                        secretNote.isEnabled = true
                        secretNote.text = secret.note
                        setMasked(false)
                        generated.text = "Current password and secret note revealed."
                        setKeys(*keys())
                    }
                }
                // Revealed: in privacy mode F4 hides and shows the password again.
                privacy -> Key(KeyType.F4, if (password.mask == null) "Hide" else "Show") {
                    setMasked(password.mask == null)
                    setKeys(*keys())
                }
                else -> null
            }
        }
        keys = {
            listOfNotNull(
                Key(KeyType.F2, "Save", save),
                Key(KeyType.F3, "Generate", generate),
                revealKey(),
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
}

/** Shows a revealed entry. In privacy mode the password stays masked until F2. */
internal class RevealDialog(entry: Entry, secret: Secret, clipboard: Clipboard, settings: Settings) :
    ResultDialog<Unit>(entry.title) {
    init {
        val mask = "•".repeat(12)
        var hidden = settings.privacyMode
        val password = Label(if (hidden) mask else secret.password).setForegroundColor(Colors.secret).addStyle(SGR.BOLD)
        val status = hint("")
        fun value(text: String, color: TextColor) = Label(text).setForegroundColor(color)

        val form = Form().apply {
            row("Title", Colors.title, value(entry.title, Colors.title))
            row("Username", Colors.username, value(entry.username, Colors.username))
            row("URL", Colors.url, value(entry.url, Colors.url))
            if (entry.publicNote.isNotEmpty()) row("Public note", Colors.note, value(entry.publicNote, Colors.note))
            row("Password", Colors.secret, password)
            if (secret.note.isNotEmpty()) {
                val rows = secret.note.lines().size.coerceIn(2, 8)
                row("Secret note", Colors.secret, field(secret.note, rows).setReadOnly(true))
            }
        }

        lateinit var keys: () -> Array<Key>
        keys = {
            arrayOf(
                Key(KeyType.F2, if (hidden) "Show" else "Hide") {
                    hidden = !hidden
                    password.text = if (hidden) mask else secret.password
                    setKeys(*keys())
                },
                Key(KeyType.F3, "Copy password") { status.text = clipboard.copySecret(secret.password) },
                Key(KeyType.F5, "Copy user") { status.text = clipboard.copy(entry.username) },
                cancelKey("Close"),
            )
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(form, FILL)
                addComponent(status)
            },
            *keys(),
        )
        defaultAction = { close() }
    }
}

internal class SettingsDialog(current: Settings) : ResultDialog<Settings>("Settings") {
    override val widthPercent = 60

    init {
        val g = current.generator
        val privacy = CheckBox("Privacy mode").setChecked(current.privacyMode)
        val length = TextBox(TerminalSize(5, 1), g.length.toString()).setValidationPattern(Regex("[0-9]{0,3}").toPattern())
        val lowercase = CheckBox("Lowercase letters  a-z").setChecked(g.lowercase)
        val uppercase = CheckBox("Uppercase letters  A-Z").setChecked(g.uppercase)
        val digits = CheckBox("Digits             0-9").setChecked(g.digits)
        val symbols = CheckBox("Symbols            ${GeneratorSettings.SYMBOLS}").setChecked(g.symbols)
        val avoidAmbiguous = CheckBox("Avoid look-alikes  ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}")
            .setChecked(g.avoidAmbiguous)
        val error = ErrorLabel()

        val save = {
            val generator = GeneratorSettings(
                length = length.text.toIntOrNull() ?: 0,
                lowercase = lowercase.isChecked,
                uppercase = uppercase.isChecked,
                digits = digits.isChecked,
                symbols = symbols.isChecked,
                avoidAmbiguous = avoidAmbiguous.isChecked,
            )
            try {
                generator.validate()
                finish(Settings(privacyMode = privacy.isChecked, generator = generator))
            } catch (e: IllegalArgumentException) {
                error.text = e.message ?: "Invalid settings"
            }
        }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(heading("Privacy"))
                addComponent(privacy)
                addComponent(hint("On: passwords are masked, typed twice and shown only on request.\nOff: typed once and shown right away."))
                addComponent(EmptySpace())
                addComponent(heading("Password generator"))
                addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(Label("Length"))
                    addComponent(length)
                    addComponent(hint("${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH}"))
                })
                listOf(lowercase, uppercase, digits, symbols, avoidAmbiguous).forEach(::addComponent)
                addComponent(error)
            },
            Key(KeyType.F2, "Save", save),
            cancelKey(),
        )
    }
}

/** Read-only text, closed with F10, Enter or Esc. */
private class TextDialog(title: String, body: Component) : ResultDialog<Unit>(title) {
    override val widthPercent = 0

    init {
        layout(body, cancelKey("Close"))
        defaultAction = { close() }
    }
}

private class ConfirmDialog(title: String, text: String) : ResultDialog<Boolean>(title) {
    override val widthPercent = 0

    init {
        layout(Label(text), Key(KeyType.F2, "Yes") { finish(true) }, cancelKey("No"))
        defaultAction = { finish(true) }
    }

    override fun handleInput(key: KeyStroke): Boolean = when (key.character?.lowercaseChar()) {
        'y' -> true.also { finish(true) }
        'n' -> true.also { close() }
        else -> super.handleInput(key)
    }
}

internal fun showHelp(gui: WindowBasedTextGUI) {
    fun keys(vararg rows: Pair<String, String>) = Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
        for ((key, what) in rows) {
            addComponent(Label(key).setForegroundColor(Colors.heading).addStyle(SGR.BOLD))
            addComponent(Label(what))
        }
    }
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(keys(
            "Enter, F2" to "reveal the entry (confirm on the Trezor)",
            "F3" to "copy the password (confirm on the Trezor)",
            "F4" to "edit the entry (in the form, F4 reveals the password)",
            "F5" to "copy the username",
            "F7, Ins" to "new entry",
            "F8, Del" to "delete the entry",
            "F9" to "settings: privacy mode, password generator",
            "F10, ^Q" to "quit",
            "/" to "search (or just start typing in the list)",
            "Esc" to "clear the search; in a dialog: cancel",
        ))
        addComponent(EmptySpace())
        addComponent(heading("Search"))
        addComponent(Label(
            """
            Every word must match a whole word in the title, username, URL
            or public note, ignoring case. Limit a word to one field with
            title:, user:, url: or note:, for example
            """.trimIndent(),
        ))
        addComponent(Label("    github pavel\n    username:pavel url:github\n    note:\"work account\"").setForegroundColor(Colors.url))
        addComponent(EmptySpace())
        addComponent(hint(
            "Copied passwords are cleared from the clipboard after\n${Clipboard.CLEAR_AFTER_SECONDS} seconds and when you quit.",
        ))
    }
    TextDialog("Help", body).showDialog(gui)
}

internal fun confirm(gui: WindowBasedTextGUI, title: String, text: String): Boolean =
    ConfirmDialog(title, text).showDialog(gui) == true

internal fun showError(gui: WindowBasedTextGUI, e: Throwable) {
    val text = when (e) {
        is tpm2.trezor.TrezorCancelledException -> "Cancelled."
        is tpm2.trezor.TrezorException, is tpm2.vault.VaultException, is IllegalArgumentException ->
            e.message ?: e.toString()
        else -> e.message ?: e.toString()
    }
    TextDialog("Error", Label(wrap(text, 60)).setForegroundColor(TextColor.ANSI.WHITE_BRIGHT)).showDialog(gui)
}

internal fun formatTime(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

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
