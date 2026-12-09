package tpm2.cli.tui

import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.input.KeyType
import tpm2.sync.GoogleAuth
import tpm2.sync.SyncCancelledException
import tpm2.sync.SyncException
import kotlin.concurrent.thread

/**
 * Signs in to Google: opens the browser (and puts the address in the clipboard, for a browser
 * elsewhere), then waits for Google's answer. If the browser runs on another computer, its last
 * page doesn't load; its address can be pasted here instead. Returns what [after] returns (run on
 * a background thread once signed in, e.g. to ask who signed in), or `null` if cancelled or failed.
 */
internal class SignInDialog<T : Any>(
    private val auth: GoogleAuth,
    private val openBrowser: (String) -> Boolean,
    /** The account expected (signing in again): Google suggests it. */
    loginHint: String? = null,
    private val after: () -> T,
) : ResultDialog<T>("Sign in to Google") {
    private val session = auth.startSignIn(loginHint)
    private val address = EditField(TerminalSize(50, 1), session.url).apply { isReadOnly = true }
    private val pasted = EditField(TerminalSize(50, 1))
    private val status = hint("Opening the browser…")
    private val error = ErrorLabel()
    @Volatile private var done = false

    init {
        val copy = { error.text = ""; toast(EditField.clipboard?.copy(session.url)?.let { if (it == "Copied.") "Address copied." else it } ?: "No clipboard here.") }
        layout(
            Panel(LinearLayout(Direction.VERTICAL)).apply {
                addComponent(Label("Sign in in the browser and allow tpm2 to use its own files in your Google Drive\n(it can't see anything else there)."))
                addComponent(EmptySpace())
                addComponent(Label("If no browser opened, open this address (F3 copies it):"))
                addComponent(address, FILL)
                addComponent(EmptySpace())
                addComponent(Label("If the browser runs on another computer, its last page won't load:\npaste that page's address here, then F2:"))
                addComponent(pasted, FILL)
                addComponent(EmptySpace())
                addComponent(status)
                addComponent(error)
            },
            Key(KeyType.F2, "Continue") { submit() },
            Key(KeyType.F3, "Copy address", copy),
            cancelKey(),
        )
        defaultAction = { submit() }
        pasted.takeFocus()
    }

    override fun showDialog(textGUI: WindowBasedTextGUI): T? {
        thread(isDaemon = true, name = "tpm2-browser") {
            val copied = EditField.clipboard?.copy(session.url) == "Copied."
            val opened = openBrowser(session.url)
            textGUI.guiThread.invokeLater {
                status.text = when {
                    opened && copied -> "Waiting for Google… (the address is in the clipboard too)"
                    opened -> "Waiting for Google…"
                    copied -> "No browser here: the address is in the clipboard. Waiting for Google…"
                    else -> "No browser here: open the address above elsewhere. Waiting for Google…"
                }
            }
        }
        thread(isDaemon = true, name = "tpm2-sign-in") {
            val outcome = runCatching {
                session.await(java.time.Duration.ofMinutes(15))
                after()
            }
            session.close()
            done = true
            textGUI.guiThread.invokeLater {
                outcome.fold(
                    onSuccess = { finish(it) },
                    onFailure = { e ->
                        if (e is SyncCancelledException) return@fold
                        close()
                        showError(textGUI, e)
                    },
                )
            }
        }
        val result = super.showDialog(textGUI)
        if (!done) session.cancel() // cancelled: stop waiting
        return result
    }

    private fun submit() {
        val text = pasted.text.trim()
        if (text.isEmpty()) {
            error.text = "Paste the address the browser ended on, or finish signing in in the browser."
            return
        }
        try {
            session.complete(text)
            error.text = ""
            status.text = "Signing in…"
        } catch (e: SyncException) {
            error.text = e.message ?: "Not the right address"
        }
    }
}
