package tpm2.cli

import tpm2.app.Workspace
import tpm2.app.ItemText
import com.github.ajalt.clikt.core.*
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.*
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import tpm2.cli.tui.runTui
import tpm2.trezor.TrezorException
import com.github.ajalt.clikt.parameters.arguments.optional
import tpm2.trezor.UsbLink
import tpm2.vault.AppDirs
import tpm2.vault.AppFolder
import tpm2.vault.VaultLocation
import tpm2.vault.Entry
import tpm2.vault.ItemFields
import tpm2.vault.ItemKind
import tpm2.vault.EntryQuery
import tpm2.vault.PasswordGenerator
import tpm2.vault.Settings
import tpm2.vault.SettingsException
import tpm2.vault.Vault
import tpm2.vault.VaultException
import tpm2.vault.importer.BitwardenImport
import tpm2.vault.importer.ImportResult
import java.nio.file.Path
import java.time.Instant
import java.util.logging.Level
import java.util.logging.Logger
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.system.exitProcess

class Tpm2 : CliktCommand(name = "tpm2") {
    private val dir by option(
        "--dir", "-d", envvar = "TPM2_DIR",
        help = "Folder with the vaults; created when needed. Default: the one used last, else ${AppDirs.data()}",
    ).path(canBeFile = false)
    private val vault by option(
        "--vault", "-V", envvar = "TPM2_VAULT",
        help = "Which vault to use, by its label or the start of its ID (see: tpm2 vaults). Default: the one opened last, or the only one",
    )

    override val invokeWithoutSubcommand = true

    override fun help(context: Context) =
        "Password manager secured by a Trezor. Without a command, opens the full-screen interface."

    override fun run() {
        val workspace = Workspace()
        val target = Target(workspace.folder(dir), vault, workspace)
        currentContext.obj = target
        if (currentContext.invokedSubcommand == null) runTui(target)
    }
}

private class TuiCommand : VaultCommand("tui") {
    override fun help(context: Context) = "Open the full-screen interface (the default without a command)."

    override fun run() = runTui(target)
}

private abstract class VaultCommand(name: String) : CliktCommand(name) {
    protected val target by requireObject<Target>()
    protected val folder: AppFolder get() = target.folder

    protected val settings: Settings by lazy {
        target.workspace.error?.let { throw CliktError(it) }
        target.workspace.settings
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
                throw CliktError("Password generator: ${e.message} Fix it in the full-screen interface (F9).")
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
    override fun help(context: Context) = "Show the connected Trezors."

    override fun run() {
        val ids = UsbLink.connectedIds()
        if (ids.size <= 1) return withTrezor { show(it) }
        ids.forEachIndexed { i, id ->
            if (i > 0) echo()
            withTrezor(listOf(id)) { show(it) }
        }
    }

    private fun show(client: tpm2.trezor.TrezorClient) {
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
    private val another by option("--another", help = "Create one more vault next to the existing one(s)").flag()
    private val label by option("--label", "-l", help = "A name for the vault, shown when choosing between vaults").default("")
    private val trezor by option("--trezor", "-T", help = "With several Trezors connected, the device ID of the one to use (see: tpm2 device)")

    override fun help(context: Context) = "Create a new, empty vault."

    override fun run() {
        val existing = folder.vaults()
        if (existing.isNotEmpty() && !another) {
            throw UsageError("$folder already has a vault. To create one more, use: tpm2 init --another")
        }
        val connected = UsbLink.connectedIds()
        val chosen = trezor?.let { wanted ->
            connected.firstOrNull { it.equals(wanted, ignoreCase = true) } ?: throw UsageError("No connected Trezor has the device ID $wanted.")
        }
        if (chosen == null && connected.size > 1) {
            throw UsageError("Several Trezors are connected; choose one with --trezor (device IDs: ${connected.joinToString(", ")}).")
        }
        val id = withTrezor(listOfNotNull(chosen)) { client -> folder.createVault(TrezorDeviceCipher(client), label).use { it.id } }
        target.workspace.opened(folder, id)
        echo("Created vault ${label.ifEmpty { id.take(ID_LENGTH) }} in ${folder.vault(id).path}")
        if (existing.isNotEmpty()) echo("There are several vaults now; it's used until you choose another with --vault.")
    }
}

private class LabelCommand : VaultCommand("label") {
    private val label by argument("label", help = "The new name; without it, the current one is shown").optional()

    override fun help(context: Context) = "Show or change the vault's name (changing it opens the vault)."

    override fun run() {
        val location = target.requireVault()
        if (label == null) {
            val info = (location as? VaultLocation.Found)?.folder?.info()
            echo(info?.label?.ifEmpty { "(no name)" } ?: "(no name)")
            return
        }
        target.withVault { vault ->
            vault.rename(label!!)
            echo("The vault is now called “${vault.label}”.")
        }
    }
}

private class VaultsCommand : VaultCommand("vaults") {
    override fun help(context: Context) =
        "List the vaults in the data folder and the Trezors that open them; * marks a connected one (no Trezor needed)."

    override fun run() {
        val vaults = folder.vaults()
        echo("Vaults in $folder:")
        if (vaults.isEmpty()) {
            echo("  none yet. Create one with: tpm2 init")
            return
        }
        val connected = runCatching { UsbLink.connectedIds() }.getOrDefault(emptyList())
        val current = target.vault?.let { sel -> runCatching { (folder.locate(sel) as? VaultLocation.Found)?.folder?.id }.getOrNull() }
        for (v in vaults) {
            val info = runCatching { v.info() }.getOrNull()
            val devices = when {
                info == null -> "unreadable"
                info.devices.isEmpty() -> ""
                else -> "opens with " + info.devices.joinToString(", ") { d ->
                    "Trezor “${d.label.ifEmpty { d.id }}”" + if (d.id in connected) "*" else ""
                }
            }
            val marker = if (v.id == current) ">" else " "
            echo("$marker ${v.id.take(ID_LENGTH)}  ${(info?.label ?: "").ifEmpty { "(no name)" }.padEnd(20)}  $devices".trimEnd())
        }
    }
}

private class ListCommand : VaultCommand("list") {
    private val queryWords by argument("query", help = "Search terms, e.g. github pavel, username:pavel url:github or unused:100")
        .multiple()

    override fun help(context: Context) = """
        List entries, optionally only those matching a search.

        Every term must match a whole word (case-insensitive) in the title, username, URL or public
        note. Limit a term to one field with title:, username: (user:), url: or note:. Quote a
        phrase inside the query: tpm2 list 'note:"work account"'.

        unused:N lists the entries not used for N days: not read (shown or copied) and not changed,
        e.g. tpm2 list unused:100. Entries not read since tpm2 started recording it count from
        their last change.
    """.trimIndent()

    override fun run() {
        val query = try {
            EntryQuery.parse(queryWords.joinToString(" "))
        } catch (e: IllegalArgumentException) {
            throw UsageError(e.message ?: "Invalid search")
        }
        target.withVault { vault ->
            if (vault.entries.isEmpty()) {
                echo("The vault is empty. Add an entry with: tpm2 add --title <title>")
                return@withVault
            }
            val entries = vault.search(query).sortedWith(NEWEST_FIRST)
            if (entries.isEmpty()) {
                echo("No entry matches the search.")
                return@withVault
            }
            val rows = listOf(listOf("ID", "TYPE", "TITLE", "USERNAME", "URL, DETAILS", "NOTE")) + entries.map {
                listOf(it.id.take(ID_LENGTH), ItemText.type(it.kind), it.title, ItemText.who(it), ItemText.detail(it), it.publicNote.oneLine())
            }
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
    private val history by option("--history", "-H", help = "Show every version, oldest first").flag()

    override fun help(context: Context) =
        "Reveal an item: a password, card or seed, with its note (confirm on the Trezor, unless it's unprotected). Every change is kept as a version."

    override fun run() = target.withVault { vault ->
        val entry = vault.find(query)
        printEntry(entry)
        // An unprotected entry needs no confirmation, unless its history has protected versions.
        if (entry.protected || history) echo("Confirm on the Trezor to reveal the secret, if it asks…")
        vault.reveal(entry.id, all = history).use { revealed ->
            val versions = if (history) revealed.versions else listOf(revealed.latest)
            versions.forEachIndexed { i, v ->
                if (history) {
                    echo()
                    echo("Version ${i + 1} of ${revealed.versions.size}, ${formatTime(v.modified)}")
                    echo("Title:     ${v.title}")
                    when (entry.kind) {
                        ItemKind.CARD -> v.fields[ItemFields.HOLDER]?.let { echo("Holder:    $it") }
                        ItemKind.SEED -> v.fields[ItemFields.WALLET]?.let { echo("Wallet:    $it") }
                        else -> {
                            echo("Username:  ${v.username}")
                            tpm2.vault.Urls.of(v.url).forEach { echo("URL:       $it") }
                        }
                    }
                    if (v.publicNote.isNotEmpty()) echo("Info:      ${v.publicNote}")
                }
                val s = v.secret.fields
                when (entry.kind) {
                    ItemKind.CARD -> {
                        echo("Number:    ${tpm2.vault.PaymentCard.grouped(s[ItemFields.NUMBER].orEmpty())}")
                        v.fields[ItemFields.EXPIRY]?.let { echo("Expires:   $it") }
                        s[ItemFields.CVV]?.let { echo("CVC:       $it") }
                        s[ItemFields.PIN]?.let { echo("PIN:       $it") }
                    }
                    ItemKind.SEED -> {
                        echo("Words:")
                        echo(ItemText.wordGrid(s[ItemFields.MNEMONIC].orEmpty()).prependIndent("  "))
                        s[ItemFields.PASSPHRASE]?.let { echo("Passphrase: $it") }
                    }
                    else -> {
                        echo("Password:  ${v.secret.password}")
                        tpm2.vault.Totp.parse(v.secret.totp)?.let { totp ->
                            echo("2FA code:  ${tpm2.cli.tui.TotpCode.group(totp.code())} (${totp.remaining()} s more)")
                            if (history) echo("2FA key:   ${v.secret.totp}")
                        }
                    }
                }
                if (v.secret.note.isNotEmpty()) echo("Note:      ${v.secret.note}")
            }
            if (entry.kind == ItemKind.SEED) {
                echo()
                tpm2.cli.tui.BACKUP_ADVICE.forEach { echo(it) }
            }
        }
    }
}

private class AddCommand : VaultCommand("add") {
    private val title by option("--title", "-t", help = "Title, e.g. the site name").required()
    private val username by option("--username", "-u").default("")
    private val urls by option("--url", help = "Its site's address; again for more sites").multiple()
    private val publicNote by option("--public-note", "-N", help = "Note that isn't secret; searchable").default("")
    private val generate by option("--generate", "-g", help = "Generate the password instead of asking for it").flag()
    private val totp by option("--totp", help = "Ask for a 2FA key (TOTP: the otpauth:// address or the secret a site shows)").flag()
    private val protect by option(help = "Seal the secrets so that revealing them asks the Trezor (default: the vault's setting)")
        .switch("--protect" to true, "--no-protect" to false)

    override fun help(context: Context) = "Add an entry."

    override fun run() {
        target.requireVault()
        val password = newPassword(generate)
        val note = Console.readLine("Secret note (optional): ")
        val key = if (totp) readTotp("2FA key: ") else ""
        target.withVault { vault ->
            val entry = vault.add(title, username, urls.joinToString("\n"), tpm2.vault.Secret(password, note, key), publicNote, protect ?: vault.protectNew)
            echo("Added ${entry.title} (${entry.id.take(ID_LENGTH)})")
        }
    }
}

private class EditCommand : VaultCommand("edit") {
    private val query by argument("entry", help = "ID prefix or title")
    private val title by option("--title", "-t")
    private val username by option("--username", "-u")
    private val urlList by option("--url", help = "Its site's address; again for more sites (replaces them all)").multiple()
    private val url get() = urlList.takeIf { it.isNotEmpty() }?.joinToString("\n")
    private val password by option("--password", "-p", help = "Ask for a new password").flag()
    private val generate by option("--generate", "-g", help = "Generate a new password").flag()
    private val note by option("--note", "-n", help = "Ask for a new secret note").flag()
    private val publicNote by option("--public-note", "-N", help = "New note that isn't secret; searchable")
    private val totp by option("--totp", help = "Ask for a new 2FA key (TOTP); empty removes it").flag()
    private val protect by option(help = "Seal the secrets so that revealing them asks the Trezor, or not (--no-protect: confirm once on the Trezor)")
        .switch("--protect" to true, "--no-protect" to false)

    override fun help(context: Context) =
        "Change an entry. Needs no confirmation on the Trezor (a new title or username shows on it from the next reveal), except --no-protect on a protected entry."

    override fun run() {
        if (listOf(title, username, url, publicNote, protect).all { it == null } && !password && !generate && !note && !totp) {
            throw UsageError("Nothing to change. Use --title, --username, --url, --public-note, --password, --generate, --note, --totp or --(no-)protect.")
        }
        if (password && generate) throw UsageError("Use either --password or --generate, not both.")
        target.requireVault()
        val changedPassword = if (password || generate) newPassword(generate) else null
        val newNote = if (note) Console.readLine("New secret note: ") else null
        val newTotp = if (totp) readTotp("New 2FA key (empty: none): ") else null
        target.withVault { vault ->
            val entry = vault.find(query)
            // Unprotecting needs the secrets as they are.
            val revealed = if (protect == false && entry.protected) {
                echo("Confirm on the Trezor to unprotect the entry…")
                vault.reveal(entry.id)
            } else {
                null
            }
            val updated = revealed.use {
                vault.edit(entry.id, title, username, url, changedPassword, newNote, publicNote, revealed = it, totp = newTotp, protected = protect)
            }
            echo("Updated ${updated.title} (${updated.id.take(ID_LENGTH)})")
        }
    }
}

/** Reads a TOTP key without echoing it; asks again until it's one (or empty). */
private fun readTotp(prompt: String): String {
    while (true) {
        val key = Console.readSecret(prompt).trim()
        if (tpm2.vault.Totp.isValid(key)) return key
        System.err.println("That's not a 2FA key: paste the otpauth:// address or the secret the site shows.")
    }
}

private class ImportCommand : VaultCommand("import") {
    private val file by argument("file", help = "The exported file").path(mustExist = true, canBeDir = false, mustBeReadable = true)
    private val format by option("--format", "-f", help = "File format; by default guessed from the file")
        .choice("bitwarden-json", "bitwarden-csv", "firefox", "chrome")
    private val dryRun by option("--dry-run", "-n", help = "Only show what would be imported; no Trezor needed").flag()

    override fun help(context: Context) = """
        Import entries from another password manager. Needs one confirmation on the Trezor in total
        (to open the vault), not one per entry.

        Supported: Bitwarden's unencrypted .json export (all item types) and its .csv export (logins
        and secure notes); the passwords .csv Firefox exports (about:logins › ⋯ › Export passwords)
        and Chrome's (and Edge's, Brave's: Google Password Manager › Settings › Export passwords).
        Entries the vault already has (same Bitwarden item or Firefox login, or same title and
        username) are updated: if anything changed, they get a new version; the old one stays in the
        history. Running the same import twice changes nothing.
    """.trimIndent()

    override fun run() {
        val text = file.readText()
        val result: ImportResult = try {
            when (format) {
                "bitwarden-json" -> BitwardenImport.parseJson(text)
                "bitwarden-csv" -> BitwardenImport.parseCsv(text)
                "firefox" -> tpm2.vault.importer.BrowserImport.parseFirefox(text)
                "chrome" -> tpm2.vault.importer.BrowserImport.parseChrome(text)
                else -> tpm2.vault.importer.Imports.parse(text, file.fileName.toString())
            }
        } catch (e: IllegalArgumentException) {
            throw CliktError(e.message ?: "Can't read $file")
        }
        result.skipped.forEach { echo("Skipped $it", err = true) }
        if (result.entries.isEmpty()) {
            echo("Nothing to import.")
            return
        }
        if (dryRun) {
            for (e in result.entries) {
                echo(listOf(e.title, e.username, tpm2.vault.Urls.of(e.url).joinToString(" "), e.publicNote).filter { it.isNotEmpty() }.joinToString("  "))
            }
            echo("Would import ${result.entries.size} entries.")
            return
        }
        target.requireVault()
        target.withVault { vault ->
            val plan = vault.planImport(result.entries)
            echo("New: ${plan.added}, changed: ${plan.updated}, unchanged: ${plan.unchanged}")
            if (plan.added + plan.updated == 0) return@withVault
            echo("Encrypting on the Trezor (no confirmation needed)…")
            vault.applyImport(plan) { done -> print("\r  $done / ${plan.items.size}") }
            println()
            echo("Imported: ${plan.added} new entries, ${plan.updated} updated with a new version.")
        }
        echo("Delete the export now, it holds your passwords unencrypted: $file")
    }
}

private class RemoveCommand : VaultCommand("remove") {
    private val query by argument("entry", help = "ID prefix or title")
    private val yes by option("--yes", "-y", help = "Don't ask for confirmation").flag()

    override fun help(context: Context) = "Delete an entry."

    override fun run() = target.withVault { vault ->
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
    when (entry.kind) {
        ItemKind.CARD -> {
            echo("Card:      ${ItemText.card(entry.fields)}")
            entry.fields[ItemFields.HOLDER]?.let { echo("Holder:    $it") }
        }
        ItemKind.SEED -> {
            echo("Seed:      ${ItemText.seed(entry.fields)}")
            entry.fields[ItemFields.WALLET]?.let { echo("Wallet:    $it") }
        }
        else -> {
            echo("Username:  ${entry.username}")
            entry.urls.forEach { echo("URL:       $it") }
        }
    }
    if (entry.publicNote.isNotEmpty()) echo("Info:      ${entry.publicNote}")
    if (!entry.protected) echo("Protected: no (shown without the Trezor)")
    echo("Modified:  ${time.format(Instant.ofEpochMilli(entry.modified))}")
    echo("Last read: ${if (entry.readAt == 0L) "not recorded" else time.format(Instant.ofEpochMilli(entry.readAt))}")
    if (entry.versions > 1) echo("Versions:  ${entry.versions} (see them with --history)")
}

private fun formatTime(millis: Long): String =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

private fun String.oneLine() = lineSequence().joinToString(" ").let { if (it.length > 60) it.take(59) + "…" else it }

// Held in a field: java.util.logging only keeps weak references to configured loggers.
private val usbLogger = Logger.getLogger("net.codecrete.usb").apply { level = Level.WARNING }

fun main(args: Array<String>) {
    tpm2.app.AppLog.init()
    val command = Tpm2().subcommands(
        TuiCommand(), DeviceCommand(), InitCommand(), VaultsCommand(), LabelCommand(), ListCommand(), ShowCommand(), AddCommand(), EditCommand(), RemoveCommand(),
        ImportCommand(),
        SyncCommand().subcommands(SyncAddCommand(), SyncSwitchCommand(true), SyncSwitchCommand(false), SyncListCommand(), SyncRemoveCommand(), SyncVaultsCommand(), SyncCloneCommand()),
        BrowserCommand().subcommands(BrowserInstallCommand()), BrowserHostCommand(),
    )
    // The command only, not its arguments (one may be a title or a search).
    val name = args.firstOrNull { it in command.registeredSubcommandNames() } ?: "tui"
    appLog.info {
        "tpm2 started: $name; Java ${System.getProperty("java.version")}, ${System.getProperty("os.name")} ${System.getProperty("os.version")}; " +
            "config ${AppDirs.config()}"
    }
    Runtime.getRuntime().addShutdownHook(Thread { appLog.info { "tpm2 ended: $name" } })
    try {
        command.main(args)
    } catch (e: TrezorException) {
        appLog.warn(e) { "$name failed: ${e.message}" }
        System.err.println("Trezor: ${e.message}")
        exitProcess(1)
    } catch (e: VaultException) {
        appLog.warn(e) { "$name failed: ${e.message}" }
        System.err.println("Vault: ${e.message}")
        exitProcess(1)
    }
}
