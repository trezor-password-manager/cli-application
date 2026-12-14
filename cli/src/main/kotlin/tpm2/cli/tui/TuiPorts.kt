package tpm2.cli.tui

import com.googlecode.lanterna.gui2.WindowBasedTextGUI
import tpm2.app.DevicePrompts
import tpm2.app.FilePicker
import tpm2.app.Notices
import tpm2.app.PassphraseAnswer
import tpm2.app.PinKind
import tpm2.app.Progress
import tpm2.app.Questions
import tpm2.app.Tasks
import kotlin.io.path.Path

/*
 * The core's ports, as the TUI provides them: its dialogs, the busy window, the fading messages.
 */

/** The Trezor's questions in dialogs, and how it goes in the busy window; asked from the [worker]'s thread. */
internal class TuiPrompts(private val worker: Worker) : DevicePrompts, Progress {
    override fun pin(kind: PinKind): String? = worker.ask { PinDialog(kind).showDialog(worker.gui) }

    override fun passphrase(): PassphraseAnswer? = when (val answer = worker.ask { PassphraseDialog().showDialog(worker.gui) }) {
        is PassphraseDialog.Answer.Typed -> PassphraseAnswer.Typed(answer.passphrase)
        PassphraseDialog.Answer.OnDevice -> PassphraseAnswer.OnDevice
        null -> null
    }

    override fun status(text: String, cancellable: Boolean, onCancel: (() -> Unit)?) = worker.status(text, cancellable, onCancel)

    override val isCancelled: Boolean get() = worker.isCancelled
}

/** The file and folder selectors. */
internal class TuiFilePicker(private val gui: WindowBasedTextGUI) : FilePicker {
    override fun openFile(title: String, start: String, hint: String): String? =
        FileChooserDialog(title, Path(start), hintText = hint).showDialog(gui)?.toString()

    override fun saveFile(title: String, start: String, suggestedName: String): String? =
        FileChooserDialog(title, Path(start), save = true, suggestedName = suggestedName).showDialog(gui)?.toString()

    override fun folder(title: String, start: String): String? = FolderChooserDialog(title, Path(start)).showDialog(gui)?.toString()
}

/** Messages on the frame's bottom line, fading; problems in an error dialog. */
internal class TuiNotices(private val gui: WindowBasedTextGUI) : Notices {
    override fun info(text: String) = Toast.show(gui, text)
    override fun error(text: String) = Toast.show(gui, text, error = true)
    override fun problem(error: Throwable) = showError(gui, error as? Exception ?: Exception(error))
}

/** Blocking work on the [worker]'s thread, the busy window showing meanwhile (the GUI thread keeps drawing). */
internal class TuiTasks(private val worker: Worker) : Tasks {
    override suspend fun <T> run(message: String, task: () -> T): T = worker.run(message, task)
}

/** Yes or no, in a dialog. */
internal class TuiQuestions(private val gui: WindowBasedTextGUI) : Questions {
    override fun confirm(title: String, text: String) = tpm2.cli.tui.confirm(gui, title, text)
}
