package tpm2.cli

import com.github.ajalt.clikt.core.CliktError
import tpm2.trezor.TrezorClient
import tpm2.trezor.TrezorNotFoundException
import tpm2.trezor.UsbLink
import tpm2.trezor.parseBip32Path
import tpm2.vault.DeviceCipher
import tpm2.vault.FileVaultStorage
import tpm2.vault.Vault
import java.nio.file.Path
import kotlin.io.path.exists

private const val CONNECT_TIMEOUT_MS = 30_000L

/** Connects to the Trezor, waiting a while for it to be plugged in. */
fun <T> withTrezor(block: (TrezorClient) -> T): T {
    val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
    var waiting = false
    while (true) {
        try {
            val link = UsbLink.open()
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
}

/** Fails early, before asking the user for anything, if there is no vault at [path]. */
fun requireVault(path: Path) {
    if (!path.exists()) throw CliktError("$path does not exist. Create it with: tpm2 init")
}

fun <T> withVault(path: Path, block: (Vault) -> T): T {
    requireVault(path)
    return withTrezor { client -> openVault(client, path, block) }
}

private fun <T> openVault(client: TrezorClient, path: Path, block: (Vault) -> T): T {
    println("Unlocking vault ${path.toAbsolutePath()}")
    return Vault.open(FileVaultStorage(path), TrezorDeviceCipher(client)).use(block)
}

/** The default order of entries: most recently modified first, then by title. */
val NEWEST_FIRST: Comparator<tpm2.vault.Entry> =
    compareByDescending<tpm2.vault.Entry> { it.modified }.thenBy { it.title.lowercase() }
