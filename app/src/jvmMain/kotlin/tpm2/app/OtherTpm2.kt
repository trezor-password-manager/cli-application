package tpm2.app

import tpm2.trezor.TrezorException
import java.util.concurrent.TimeUnit

/**
 * Another tpm2 running on this computer (this user's): only one program can hold the Trezor at a
 * time, so one left running (a window hidden, or one that hangs) keeps it from this one. Found by
 * its command line: java running tpm2's JAR or main class, or tpm2's own launcher. The browser
 * extension's host (`browser-host`) doesn't hold the Trezor and isn't counted.
 */
object OtherTpm2 {
    /** A running tpm2: its process, and whether it's the GUI (else the terminal's). */
    data class Running(val pid: Long, val gui: Boolean) {
        val what: String get() = if (gui) "the tpm2 window" else "tpm2 in a terminal"
    }

    fun find(): List<Running> = runCatching {
        val self = ProcessHandle.current()
        val user = self.info().user().orElse(null)
        ProcessHandle.allProcesses()
            .filter { it.pid() != self.pid() && it.isAlive && (user == null || it.info().user().orElse(null) == user) }
            .toList()
            .mapNotNull { p -> running(p.pid(), p.info().command().orElse(""), p.info().arguments().orElse(emptyArray()).toList()) }
    }.getOrElse { e ->
        appLog.warn { "can't list the running programs: ${e.message}" }
        emptyList()
    }

    /** Whether the command line [command] [args] is a tpm2 (and which); `null` if not. */
    internal fun running(pid: Long, command: String, args: List<String>): Running? {
        if ("browser-host" in args) return null
        val name = command.substringAfterLast('/').substringAfterLast('\\')
        val launcher = name.startsWith("tpm2")
        val java = name == "java" || name == "java.exe" || name == "javaw.exe"
        val tpm2 = launcher || java && args.any { a ->
            a == "tpm2.cli.MainKt" || a == "tpm2.gui.MainKt" ||
                a.substringAfterLast('/').substringAfterLast('\\').let { it.startsWith("tpm2") && it.endsWith(".jar") }
        }
        if (!tpm2) return null
        val gui = (listOf(name) + args).any { "tpm2-gui" in it || it == "tpm2.gui.MainKt" }
        return Running(pid, gui)
    }

    /**
     * Stops [others]: asked to end first (as closing it would), made to after a few seconds if it
     * doesn't. Whether they all ended.
     */
    fun stop(others: List<Running>): Boolean = others.all { r ->
        val p = ProcessHandle.of(r.pid).orElse(null) ?: return@all true
        appLog.info { "stopping ${r.what} (process ${r.pid})" }
        p.destroy()
        val ended = runCatching { p.onExit().get(4, TimeUnit.SECONDS); true }.getOrDefault(false)
        if (ended) return@all true
        appLog.warn { "${r.what} (process ${r.pid}) didn't end: made to" }
        p.destroyForcibly()
        runCatching { p.onExit().get(3, TimeUnit.SECONDS); true }.getOrDefault(false)
    }
}

/**
 * The Trezor is held by another tpm2 ([others]): it says which; the front end offers to stop it
 * ([OtherTpm2.stop]).
 */
class TrezorInUseException(val others: List<OtherTpm2.Running>, cause: Throwable? = null) : TrezorException(
    "The Trezor is in use by ${others.first().what} (process ${others.first().pid})" +
        (if (others.size > 1) " and ${others.size - 1} more" else "") +
        ": only one program can use it at a time. Close it, or stop it from here.",
    cause,
)

/** [e], or a [TrezorInUseException] if the Trezor couldn't be opened while another tpm2 runs. */
internal fun inUseOr(e: TrezorException): TrezorException {
    if (e is TrezorInUseException || e.message?.startsWith("Cannot open the Trezor") != true) return e
    val others = OtherTpm2.find()
    return if (others.isEmpty()) e else TrezorInUseException(others, e)
}
