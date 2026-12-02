package tpm2.cli

import com.github.ajalt.clikt.core.CliktError
import tpm2.trezor.TrezorClient
import tpm2.trezor.TrezorNotFoundException
import tpm2.trezor.UsbLink
import tpm2.trezor.parseBip32Path
import tpm2.vault.AppFolder
import tpm2.vault.DeviceCipher
import tpm2.vault.DeviceHint
import tpm2.vault.Vault
import tpm2.vault.VaultException
import tpm2.vault.VaultLocation

private const val CONNECT_TIMEOUT_MS = 30_000L

/** The data folder, and which of its vaults to use (an ID prefix; `null` if there's only one). */
class Target(val folder: AppFolder, val vault: String?)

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

/** Opens the vault (one confirmation on the Trezor); a format 2 vault is converted first. */
fun <T> Target.withVault(block: (Vault) -> T): T {
    val location = requireVault()
    // The Trezor that opened the vault last, if several are connected.
    val preferred = (location as? VaultLocation.Found)
        ?.let { runCatching { it.folder.info().devices.map { d -> d.id } }.getOrNull() }
        .orEmpty()
    return withTrezor(preferred) { client ->
        when (location) {
            is VaultLocation.Found -> println("Unlocking vault ${location.folder.path.toAbsolutePath()}")
            else -> println("Converting the vault in ${folder.path.toAbsolutePath()} to the new format (the old file is kept as vault.tpm2.format2)")
        }
        folder.open(location, TrezorDeviceCipher(client)).use(block)
    }
}

/** The default order of entries: most recently modified first, then by title. */
val NEWEST_FIRST: Comparator<tpm2.vault.Entry> =
    compareByDescending<tpm2.vault.Entry> { it.modified }.thenBy { it.title.lowercase() }
