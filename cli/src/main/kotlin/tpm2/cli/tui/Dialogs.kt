package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.dialogs.DialogWindow
import com.googlecode.lanterna.gui2.dialogs.MessageDialog
import com.googlecode.lanterna.gui2.dialogs.MessageDialogButton
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.vault.Entry
import tpm2.vault.Secret
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** A dialog that closes with a result: OK buttons call [finish], Esc and Cancel close with `null`. */
internal abstract class ResultDialog<T : Any>(title: String) : DialogWindow(title) {
    private var result: T? = null

    protected fun finish(value: T) {
        result = value
        close()
    }

    protected fun buttons(vararg buttons: Button): Panel {
        val panel = Panel(GridLayout(buttons.size).setHorizontalSpacing(1))
        buttons.forEach(panel::addComponent)
        return panel.setLayoutData(GridLayout.createLayoutData(GridLayout.Alignment.END, GridLayout.Alignment.CENTER))
    }

    protected fun cancelButton() = Button("Cancel") { close() }

    override fun handleInput(key: KeyStroke): Boolean {
        if (key.keyType == KeyType.Escape) {
            close()
            return true
        }
        return super.handleInput(key)
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        result = null
        super.showDialog(textGUI)
        return result
    }
}

internal class PinDialog(type: PinMatrixRequest.PinMatrixRequestType?) : ResultDialog<String>("Trezor PIN") {
    init {
        val what = when (type) {
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewFirst -> "new PIN"
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewSecond -> "new PIN again"
            else -> "PIN"
        }
        val pin = TextBox(TerminalSize(20, 1)).setMask('*').setValidationPattern(Regex("[1-9]*").toPattern())
        val error = Label("").setForegroundColor(TextColor.ANSI.RED)
        component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(Label("Enter your $what using the layout shown on the Trezor.\nType the position of each digit (like a numeric keypad):"))
            addComponent(Label("   7 8 9\n   4 5 6\n   1 2 3").addStyle(SGR.BOLD))
            addComponent(pin)
            addComponent(error)
            addComponent(buttons(Button("OK") {
                if (pin.text.isEmpty()) error.text = "Enter at least one digit" else finish(pin.text)
            }, cancelButton()))
        }
    }
}

internal class PassphraseDialog : ResultDialog<PassphraseDialog.Answer>("Trezor passphrase") {
    sealed interface Answer {
        class Typed(val passphrase: String) : Answer
        data object OnDevice : Answer
    }

    init {
        val passphrase = TextBox(TerminalSize(40, 1)).setMask('*')
        component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(Label("Passphrase (leave empty for none).\nA different passphrase opens a different vault."))
            addComponent(passphrase)
            addComponent(buttons(
                Button("OK") { finish(Answer.Typed(passphrase.text)) },
                Button("Enter on Trezor") { finish(Answer.OnDevice) },
                cancelButton(),
            ))
        }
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

internal class EntryDialog(existing: Entry?) : ResultDialog<EntryForm>(if (existing == null) "New entry" else "Edit entry") {
    init {
        val width = 50
        val title = TextBox(TerminalSize(width, 1), existing?.title ?: "")
        val username = TextBox(TerminalSize(width, 1), existing?.username ?: "")
        val url = TextBox(TerminalSize(width, 1), existing?.url ?: "")
        val publicNote = TextBox(TerminalSize(width, 1), existing?.publicNote ?: "")
        val password = TextBox(TerminalSize(width, 1)).setMask('*')
        val repeat = TextBox(TerminalSize(width, 1)).setMask('*')
        val secretNote = TextBox(TerminalSize(width, 4), TextBox.Style.MULTI_LINE)
        val replaceNote = CheckBox("Replace the secret note")
        val error = Label("").setForegroundColor(TextColor.ANSI.RED)

        if (existing != null) {
            secretNote.isEnabled = false
            replaceNote.addListener { secretNote.isEnabled = it }
        }

        val form = Panel(GridLayout(2).setHorizontalSpacing(1)).apply {
            fun row(label: String, component: Component) {
                addComponent(Label(label))
                addComponent(component)
            }
            row("Title", title)
            row("Username", username)
            row("URL", url)
            row("Public note", publicNote)
            row("", Label("Not secret: readable once the vault is open, and searchable.").setForegroundColor(TextColor.ANSI.CYAN))
            row("Password", password)
            row("Repeat", repeat)
            if (existing != null) row("", Label("Leave empty to keep the current password.").setForegroundColor(TextColor.ANSI.CYAN))
            if (existing != null) row("", replaceNote)
            row("Secret note", secretNote)
        }

        component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(form)
            addComponent(error)
            addComponent(buttons(Button("Save") {
                error.text = when {
                    title.text.isBlank() -> "The title must not be empty."
                    existing == null && password.text.isEmpty() -> "Enter a password."
                    password.text != repeat.text -> "The passwords don't match."
                    else -> {
                        finish(EntryForm(
                            title = title.text.trim(),
                            username = username.text.trim(),
                            url = url.text.trim(),
                            publicNote = publicNote.text.trim(),
                            password = password.text.ifEmpty { null },
                            secretNote = if (existing == null || replaceNote.isChecked) secretNote.text else null,
                        ))
                        ""
                    }
                }
            }, cancelButton()))
        }
    }
}

internal class RevealDialog(entry: Entry, secret: Secret, clipboard: Clipboard) : ResultDialog<Unit>(entry.title) {
    init {
        val mask = "•".repeat(12)
        val password = Label(mask).addStyle(SGR.BOLD)
        val status = Label("").setForegroundColor(TextColor.ANSI.CYAN)
        lateinit var show: Button
        show = Button("Show") {
            val hidden = password.text == mask
            password.text = if (hidden) secret.password else mask
            show.label = if (hidden) "Hide" else "Show"
        }
        val details = Panel(GridLayout(2).setHorizontalSpacing(1)).apply {
            addComponent(Label("Username"))
            addComponent(Label(entry.username))
            addComponent(Label("URL"))
            addComponent(Label(entry.url))
            addComponent(Label("Password"))
            addComponent(password)
            if (secret.note.isNotEmpty()) {
                addComponent(Label("Secret note"))
                addComponent(TextBox(TerminalSize(50, minOf(8, secret.note.lines().size)), secret.note, TextBox.Style.MULTI_LINE).setReadOnly(true))
            }
        }
        component = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(details)
            addComponent(status)
            addComponent(buttons(
                show,
                Button("Copy password") { status.text = clipboard.copySecret(secret.password) },
                Button("Copy username") { status.text = clipboard.copy(entry.username) },
                Button("Close") { close() },
            ))
        }
    }
}

internal fun showHelp(gui: WindowBasedTextGUI) {
    MessageDialog.showMessageDialog(
        gui, "Help",
        """
        Enter, F2   reveal the entry (confirm on the Trezor)
        F3          copy the password (confirm on the Trezor)
        F5          copy the username
        F4          edit          F7, Ins   new entry
        F8, Del     delete        F10, ^Q   quit
        /           search        Esc       clear the search
        Typing in the list starts a search.

        Search: every word must match a whole word in the title,
        username, URL or public note, ignoring case. Limit a word to
        one field with title:, user:, url: or note:, for example
            github pavel
            username:pavel url:github
            note:"work account"

        Copied passwords are cleared from the clipboard after
        ${Clipboard.CLEAR_AFTER_SECONDS} seconds and when you quit.
        """.trimIndent(),
        MessageDialogButton.Close,
    )
}

internal fun confirm(gui: WindowBasedTextGUI, title: String, text: String): Boolean =
    MessageDialog.showMessageDialog(gui, title, text, MessageDialogButton.Yes, MessageDialogButton.No) ==
        MessageDialogButton.Yes

internal fun showError(gui: WindowBasedTextGUI, e: Throwable) {
    val text = when (e) {
        is tpm2.trezor.TrezorCancelledException -> "Cancelled."
        is tpm2.trezor.TrezorException, is tpm2.vault.VaultException, is IllegalArgumentException ->
            e.message ?: e.toString()
        else -> e.toString()
    }
    MessageDialog.showMessageDialog(gui, "Error", wrap(text, 60), MessageDialogButton.OK)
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
