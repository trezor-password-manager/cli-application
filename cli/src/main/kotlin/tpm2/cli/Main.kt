package tpm2.cli

import com.github.ajalt.clikt.core.*
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.*
import com.github.ajalt.clikt.parameters.types.path
import tpm2.cli.tui.runTui
import tpm2.trezor.TrezorException
import tpm2.vault.AppFolder
import tpm2.vault.Entry
import tpm2.vault.EntryQuery
import tpm2.vault.PasswordGenerator
import tpm2.vault.Settings
import tpm2.vault.SettingsException
import tpm2.vault.Vault
import tpm2.vault.VaultException
import java.nio.file.Path
import java.time.Instant
import java.util.logging.Level
import java.util.logging.Logger
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.system.exitProcess

class Tpm2 : CliktCommand(name = "tpm2") {
    private val dir by option(
        "--dir", "-d", envvar = "TPM2_DIR",
        help = "Folder with the vault, the settings and (later) encrypted files; created when needed",
    ).path(canBeFile = false).default(defaultDir(), defaultForHelp = "platform data directory")

    override val invokeWithoutSubcommand = true

    override fun help(context: Context) =
        "Password manager secured by a Trezor. Without a command, opens the full-screen interface."

    override fun run() {
        val folder = AppFolder(dir)
        currentContext.obj = folder
        if (currentContext.invokedSubcommand == null) runTui(folder)
    }
}

private class TuiCommand : VaultCommand("tui") {
    override fun help(context: Context) = "Open the full-screen interface (the default without a command)."

    override fun run() = runTui(folder)
}

private abstract class VaultCommand(name: String) : CliktCommand(name) {
    protected val folder by requireObject<AppFolder>()
    protected val vaultPath: Path get() = folder.vaultFile

    protected val settings: Settings by lazy {
        try {
            folder.loadSettings()
        } catch (e: SettingsException) {
            throw CliktError("${folder.settingsFile}: ${e.message}")
        }
    }

    /**
     * Asks for a new password, or generates one if [generate]. In privacy mode it's typed twice
     * without echo; otherwise once, visibly.
     */
    protected fun newPassword(generate: Boolean): String {
        if (generate) {
            val password = try {
                PasswordGenerator.generate(settings.generator)
            } catch (e: IllegalArgumentException) {
                throw CliktError("Password generator: ${e.message} Fix it in ${folder.settingsFile} or in the full-screen interface (F9).")
            }
            if (settings.privacyMode) {
                echo("Generated a ${password.length}-character password (reveal it with: tpm2 show).")
            } else {
                echo("Generated password: $password")
            }
            return password
        }
        if (!settings.privacyMode) {
            return Console.readLine("Password: ").ifEmpty { throw CliktError("Password must not be empty") }
        }
        val password = Console.readSecret("Password: ")
        if (password.isEmpty()) throw CliktError("Password must not be empty")
        if (Console.readSecret("Repeat password: ") != password) throw CliktError("Passwords don't match")
        return password
    }
}

private class DeviceCommand : CliktCommand("device") {
    override fun help(context: Context) = "Show the connected Trezor."

    override fun run() = withTrezor { client ->
        val f = client.features
        echo("Model:       ${f.model ?: "1"}${f.internal_model?.let { " ($it)" } ?: ""}")
        echo("Label:       ${f.label ?: "-"}")
        echo("Firmware:    ${f.major_version}.${f.minor_version}.${f.patch_version}")
        echo("Device ID:   ${f.device_id ?: "-"}")
        echo("Initialized: ${f.initialized ?: false}")
        echo("PIN:         ${if (f.pin_protection == true) "on" else "off"}")
        echo("Passphrase:  ${if (f.passphrase_protection == true) "on" else "off"}")
    }
}

private class InitCommand : VaultCommand("init") {
    override fun help(context: Context) = "Create a new, empty vault."

    override fun run() {
        if (vaultPath.exists()) throw UsageError("$vaultPath already exists")
        withTrezor { client ->
            Vault.create(folder.vaultStorage(), TrezorDeviceCipher(client)).close()
        }
        echo("Created vault $vaultPath")
    }
}

private class ListCommand : VaultCommand("list") {
    private val queryWords by argument("query", help = "Search terms, e.g. github pavel or username:pavel url:github")
        .multiple()

    override fun help(context: Context) = """
        List entries, optionally only those matching a search.

        Every term must match a whole word (case-insensitive) in the title, username, URL or public
        note. Limit a term to one field with title:, username: (user:), url: or note:. Quote a
        phrase inside the query: tpm2 list 'note:"work account"'.
    """.trimIndent()

    override fun run() {
        val query = try {
            EntryQuery.parse(queryWords.joinToString(" "))
        } catch (e: IllegalArgumentException) {
            throw UsageError(e.message ?: "Invalid search")
        }
        withVault(vaultPath) { vault ->
            if (vault.entries.isEmpty()) {
                echo("The vault is empty. Add an entry with: tpm2 add --title <title>")
                return@withVault
            }
            val entries = vault.search(query).sortedBy { it.title.lowercase() }
            if (entries.isEmpty()) {
                echo("No entry matches the search.")
                return@withVault
            }
            val rows = listOf(listOf("ID", "TITLE", "USERNAME", "URL", "NOTE")) +
                entries.map { listOf(it.id.take(ID_LENGTH), it.title, it.username, it.url, it.publicNote.oneLine()) }
            val last = rows.first().lastIndex
            val widths = (0 until last).map { col -> rows.maxOf { it[col].length } }
            for (row in rows) {
                echo(row.mapIndexed { i, cell -> if (i < last) cell.padEnd(widths[i]) else cell }.joinToString("  ").trimEnd())
            }
        }
    }
}

private class ShowCommand : VaultCommand("show") {
    private val query by argument("entry", help = "ID prefix or title")

    override fun help(context: Context) = "Reveal an entry's password and note (confirm on the Trezor)."

    override fun run() = withVault(vaultPath) { vault ->
        val entry = vault.find(query)
        printEntry(entry)
        echo("Asking the Trezor to reveal the secret: \"${Vault.entryLabel(entry.title, entry.username)}\"")
        val secret = vault.reveal(entry.id)
        echo("Password:  ${secret.password}")
        if (secret.note.isNotEmpty()) echo("Note:      ${secret.note}")
    }
}

private class AddCommand : VaultCommand("add") {
    private val title by option("--title", "-t", help = "Title, e.g. the site name").required()
    private val username by option("--username", "-u").default("")
    private val url by option("--url").default("")
    private val publicNote by option("--public-note", "-N", help = "Note that isn't secret; searchable").default("")
    private val generate by option("--generate", "-g", help = "Generate the password instead of asking for it").flag()

    override fun help(context: Context) = "Add an entry."

    override fun run() {
        requireVault(vaultPath)
        val password = newPassword(generate)
        val note = Console.readLine("Secret note (optional): ")
        withVault(vaultPath) { vault ->
            val entry = vault.add(title, username, url, tpm2.vault.Secret(password, note), publicNote)
            echo("Added ${entry.title} (${entry.id.take(ID_LENGTH)})")
        }
    }
}

private class EditCommand : VaultCommand("edit") {
    private val query by argument("entry", help = "ID prefix or title")
    private val title by option("--title", "-t")
    private val username by option("--username", "-u")
    private val url by option("--url")
    private val password by option("--password", "-p", help = "Ask for a new password").flag()
    private val generate by option("--generate", "-g", help = "Generate a new password").flag()
    private val note by option("--note", "-n", help = "Ask for a new secret note").flag()
    private val publicNote by option("--public-note", "-N", help = "New note that isn't secret; searchable")

    override fun help(context: Context) =
        "Change an entry. Changing the title or username re-seals the secret (confirm on the Trezor)."

    override fun run() {
        if (listOf(title, username, url, publicNote).all { it == null } && !password && !generate && !note) {
            throw UsageError("Nothing to change. Use --title, --username, --url, --public-note, --password, --generate or --note.")
        }
        if (password && generate) throw UsageError("Use either --password or --generate, not both.")
        requireVault(vaultPath)
        val changedPassword = if (password || generate) newPassword(generate) else null
        val newNote = if (note) Console.readLine("New secret note: ") else null
        withVault(vaultPath) { vault ->
            val entry = vault.find(query)
            val updated = vault.edit(entry.id, title, username, url, changedPassword, newNote, publicNote)
            echo("Updated ${updated.title} (${updated.id.take(ID_LENGTH)})")
        }
    }
}

private class RemoveCommand : VaultCommand("remove") {
    private val query by argument("entry", help = "ID prefix or title")
    private val yes by option("--yes", "-y", help = "Don't ask for confirmation").flag()

    override fun help(context: Context) = "Delete an entry."

    override fun run() = withVault(vaultPath) { vault ->
        val entry = vault.find(query)
        if (!yes && !Console.confirm("Remove ${entry.title}${entry.username.let { if (it.isEmpty()) "" else " ($it)" }}?")) {
            echo("Nothing removed.")
            return@withVault
        }
        vault.remove(entry.id)
        echo("Removed ${entry.title}")
    }
}

private const val ID_LENGTH = 8

/** Finds an entry by ID prefix or exact (case-insensitive) title. */
private fun Vault.find(query: String): Entry {
    val all = entries
    val matches = all.filter { it.id.startsWith(query.lowercase()) }.ifEmpty {
        all.filter { it.title.equals(query, ignoreCase = true) }
    }
    return when (matches.size) {
        1 -> matches.single()
        0 -> throw CliktError("No entry matches \"$query\"")
        else -> throw CliktError(
            "\"$query\" matches several entries, use the ID:\n" +
                matches.joinToString("\n") { "  ${it.id.take(ID_LENGTH)}  ${it.title}  ${it.username}" }
        )
    }
}

private fun CliktCommand.printEntry(entry: Entry) {
    val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    echo("Title:     ${entry.title}")
    echo("Username:  ${entry.username}")
    echo("URL:       ${entry.url}")
    if (entry.publicNote.isNotEmpty()) echo("Info:      ${entry.publicNote}")
    echo("Modified:  ${time.format(Instant.ofEpochMilli(entry.modified))}")
}

private fun String.oneLine() = lineSequence().joinToString(" ").let { if (it.length > 60) it.take(59) + "…" else it }

private fun defaultDir(): Path {
    val os = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    val dir = when {
        os.contains("win") -> Path(System.getenv("APPDATA") ?: "$home\\AppData\\Roaming", "tpm2")
        os.contains("mac") -> Path(home, "Library", "Application Support", "tpm2")
        else -> Path(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotEmpty() } ?: "$home/.local/share", "tpm2")
    }
    return dir
}

// Held in a field: java.util.logging only keeps weak references to configured loggers.
private val usbLogger = Logger.getLogger("net.codecrete.usb").apply { level = Level.WARNING }

fun main(args: Array<String>) {
    val command = Tpm2().subcommands(
        TuiCommand(), DeviceCommand(), InitCommand(), ListCommand(), ShowCommand(), AddCommand(), EditCommand(), RemoveCommand(),
    )
    try {
        command.main(args)
    } catch (e: TrezorException) {
        System.err.println("Trezor: ${e.message}")
        exitProcess(1)
    } catch (e: VaultException) {
        System.err.println("Vault: ${e.message}")
        exitProcess(1)
    }
}
