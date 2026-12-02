package tpm2.cli

import com.github.ajalt.clikt.core.CliktError
import tpm2.sync.TargetResult
import tpm2.sync.syncVault
import tpm2.trezor.TrezorClient
import tpm2.trezor.TrezorNotFoundException
import tpm2.trezor.UsbLink
import tpm2.trezor.parseBip32Path
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.DeviceHint
import tpm2.vault.Vault
import tpm2.vault.VaultException
import tpm2.vault.VaultFolder
import tpm2.vault.VaultInfo
import tpm2.vault.VaultLocation
import tpm2.vault.WrongDeviceException

private const val CONNECT_TIMEOUT_MS = 30_000L

/**
 * The data folder, and which of its vaults to use: an ID prefix or label, or `null` for the one
 * opened last there (or the only one).
 */
class Target(val folder: AppFolder, vault: String?, val workspace: Workspace) {
    val vault: String? = vault ?: workspace.lastVault(folder)
}

/**
 * Connects to the Trezor, waiting a while for it to be plugged in. With several connected, one
 * whose device ID is in [preferred] is used.
 */
fun <T> withTrezor(preferred: Collection<String> = emptyList(), block: (TrezorClient) -> T): T {
    val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
    var waiting = false
    while (true) {
        try {
            val link = UsbLink.open(preferred)
            if (waiting) println()
            return TrezorClient(link, ConsoleTrezorUi()).use { client ->
                client.initialize()
                block(client)
            }
        } catch (e: TrezorNotFoundException) {
            if (System.currentTimeMillis() > deadline) throw e
            if (!waiting) print("${e.message} Waiting for a Trezor…")
            waiting = true
            Thread.sleep(700)
        }
    }
}

class TrezorDeviceCipher(private val client: TrezorClient) : DeviceCipher {
    override fun cipherKeyValue(
        path: String, label: String, value: ByteArray,
        encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
    ) = client.cipherKeyValue(parseBip32Path(path), label, value, encrypt, askOnEncrypt, askOnDecrypt)

    override fun deviceHint() = client.features.hint()
}

/** The connected Trezor's ID and label, as recorded in vaults. */
fun com.satoshilabs.trezor.lib.protobuf.Features.hint(): DeviceHint? = device_id?.let { DeviceHint(it, label ?: "") }

/** Finds the vault to open; fails early, before asking the user for anything, if there is none. */
fun Target.requireVault(): VaultLocation {
    val location = try {
        folder.locate(vault)
    } catch (e: VaultException) {
        throw CliktError(e.message)
    }
    if (location == VaultLocation.None) throw CliktError("There is no vault in $folder yet. Create one with: tpm2 init")
    return location
}

/**
 * Opens the vault (one confirmation on the Trezor); a format 2 vault is converted first. With several
 * Trezors connected, uses one known to open the vault, or else finds one by its seed.
 */
fun <T> Target.withVault(block: (Vault) -> T): T {
    val location = requireVault()
    val info = (location as? VaultLocation.Found)?.let { runCatching { it.folder.info() }.getOrNull() }
    return withVaultTrezor(info) { client ->
        when (location) {
            is VaultLocation.Found -> println("Unlocking vault ${describe(location.folder, info)}")
            else -> println("Converting the vault in ${folder.path.toAbsolutePath()} to the new format (the old file is kept as vault.tpm2.format2)")
        }
        val targets = (location as? VaultLocation.Found)?.let { workspace.syncTargets(it.folder.id) }.orEmpty()
        if (targets.isNotEmpty()) report(syncVault((location as VaultLocation.Found).folder, targets), quiet = true)
        folder.open(location, TrezorDeviceCipher(client)).use { vault ->
            workspace.opened(folder, vault.id)
            var changed = false
            vault.onCommit = { changed = true }
            val result = block(vault)
            if (targets.isNotEmpty() && (changed || vault.squashDue)) {
                if (vault.squashDue) vault.squash()
                report(syncVault(folder.vault(vault.id), targets), quiet = false)
            }
            result
        }
    }
}

/** Prints how syncing went: problems always, successes unless [quiet]. */
fun report(results: List<TargetResult>, quiet: Boolean) {
    for (r in results) {
        val error = r.error
        when {
            error != null -> System.err.println("Sync with ${r.target.title} failed: ${error.message ?: error.javaClass.simpleName}")
            !quiet -> println("Synced with ${r.target.title}: ${r.result}")
            r.result?.changedHere == true -> println("Synced with ${r.target.title}: ${r.result}")
        }
    }
}

private fun describe(folder: VaultFolder, info: VaultInfo?) =
    info?.label?.takeIf { it.isNotEmpty() }?.let { "“$it” (${folder.path.toAbsolutePath()})" } ?: folder.path.toAbsolutePath().toString()

/**
 * Connects to the Trezor for the vault described by [info]: one known to open it if connected; else,
 * with several connected, the first whose seed opens it (each may ask for its PIN and passphrase).
 */
private fun <T> withVaultTrezor(info: VaultInfo?, block: (TrezorClient) -> T): T {
    val known = info?.devices?.map { it.id }.orEmpty()
    val connected = UsbLink.connectedIds()
    if (info == null || info.seeds.isEmpty() || connected.size <= 1 || connected.any { it in known }) {
        return withTrezor(known, block)
    }
    for (id in connected) {
        println("Checking whether Trezor $id opens the vault…")
        val result = withTrezor(listOf(id)) { client ->
            if (Vault.seedId(TrezorDeviceCipher(client)) in info.seeds) Result.success(block(client)) else null
        }
        if (result != null) return result.getOrThrow()
    }
    throw WrongDeviceException("None of the connected Trezors opens this vault (a different seed or passphrase).", info.devices)
}

/** The default order of entries: most recently modified first, then by title. */
val NEWEST_FIRST: Comparator<tpm2.vault.Entry> =
    compareByDescending<tpm2.vault.Entry> { it.modified }.thenBy { it.title.lowercase() }
