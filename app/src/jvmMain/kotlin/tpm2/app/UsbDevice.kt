package tpm2.app

import com.satoshilabs.trezor.lib.protobuf.ButtonRequest
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.trezor.*
import tpm2.vault.DeviceHint

/**
 * A Trezor over USB, on the desktop: connects on first use, keeps the session (and so the
 * passphrase) for the whole run, and reconnects on the next call if the device was unplugged. The
 * front end answers its questions ([prompts]) and shows how it goes ([progress]); calls happen off
 * the front end's UI thread.
 */
class UsbDevice(private val prompts: DevicePrompts, private val progress: Progress) : SessionDevice, TrezorUi {
    private var client: TrezorClient? = null
    @Volatile private var preferred: Collection<String> = emptyList()

    /** Switches to a connected Trezor with an ID in [ids] (from the next call on) if the one in use isn't one. */
    override fun prefer(ids: Collection<String>) {
        preferred = ids
        val current = client?.features?.device_id
        if (current != null && ids.isNotEmpty() && current !in ids) disconnect()
    }

    override fun deviceHint() = (client ?: connect()).features.hint()

    override fun current(): DeviceHint? = client?.features?.hint()

    override fun connectedIds(): List<String> = runCatching { UsbLink.connectedIds() }.getOrDefault(emptyList())

    /**
     * The connected Trezors with their labels. Reading a label needs no PIN; the Trezor in use keeps
     * its session, the others are opened briefly.
     */
    override fun connectedDevices(): List<DeviceHint> = connectedTrezors().map { it.hint }

    /** Also whether each is unlocked: the Trezor tells it without a PIN, with its label. */
    override fun connectedTrezors(): List<ConnectedTrezor> {
        val started = System.currentTimeMillis()
        val found = connectedIds().map { id ->
            var problem: Throwable? = null
            // One that was just plugged in may still be starting: a second try a moment later.
            val features = client?.features?.takeIf { it.device_id == id } ?: (1..2).firstNotNullOfOrNull { attempt ->
                if (attempt > 1) Thread.sleep(400)
                runCatching { TrezorClient(open(listOf(id)), this).use { it.initialize() } }
                    .onFailure { e -> problem = e; appLog.warn { "can't read Trezor $id (attempt $attempt): ${e.message ?: e.javaClass.simpleName}" } }
                    .getOrNull()
            }
            if (features == null) ConnectedTrezor(DeviceHint(id), problem = problem?.message ?: problem?.javaClass?.simpleName ?: "no answer")
            else ConnectedTrezor(features.hint() ?: DeviceHint(id), if (features.pin_protection == false) true else features.unlocked)
        }
        appLog.info {
            "connected Trezors: " + found.joinToString { t -> "${t.hint.label.ifEmpty { t.hint.id }} (${t.problem ?: when (t.unlocked) { true -> "unlocked"; false -> "locked"; null -> "?" }})" }
                .ifEmpty { "none" } + " (${System.currentTimeMillis() - started} ms)"
        }
        return found
    }

    override fun cipherKeyValue(
        path: String, label: String, value: ByteArray,
        encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
    ): ByteArray {
        val client = client ?: connect()
        try {
            return client.cipherKeyValue(parseBip32Path(path), label, value, encrypt, askOnEncrypt, askOnDecrypt)
        } catch (e: TrezorCancelledException) {
            throw CancelledException(e.message ?: "Cancelled", e)
        } catch (e: TrezorFailureException) {
            throw e
        } catch (e: Exception) {
            disconnect()
            throw TrezorException("Lost the connection to the Trezor (${e.message}). Try again to reconnect.", e)
        } finally {
            progress.status("")
        }
    }

    private fun connect(): TrezorClient {
        val deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS
        while (true) {
            try {
                val link = open(preferred)
                progress.status("")
                val client = TrezorClient(link, this)
                try {
                    client.initialize()
                } catch (e: Exception) {
                    client.close()
                    throw e
                }
                this.client = client
                appLog.info { "Trezor connected: ${(client.features.hint()?.let { tpm2.vault.Vault.describe(it) } ?: "Trezor")} (model ${client.features.model ?: "?"}, firmware ${client.features.major_version}.${client.features.minor_version}.${client.features.patch_version})" }
                return client
            } catch (e: TrezorNotFoundException) {
                if (progress.isCancelled) throw CancelledException()
                if (System.currentTimeMillis() > deadline) throw e
                progress.status("${e.message} Waiting for a Trezor…", cancellable = true)
                Thread.sleep(500)
            }
        }
    }

    /** Opens a Trezor; one held by another tpm2: says so ([TrezorInUseException]). */
    private fun open(ids: Collection<String>): UsbLink = try {
        UsbLink.open(ids)
    } catch (e: TrezorNotFoundException) {
        throw e
    } catch (e: TrezorException) {
        throw inUseOr(e)
    }

    /** Ends the session; the next call reconnects (and the device may ask for the passphrase again). */
    override fun disconnect() {
        client?.let {
            appLog.info { "Trezor session ended" }
            runCatching { it.close() }
        }
        client = null
    }

    override fun close() = disconnect()

    override fun onButtonRequest(code: ButtonRequest.ButtonRequestType?) {
        appLog.debug { "Trezor asks to confirm on its screen" }
        progress.status("Confirm on your Trezor…", cancellable = true) {
            appLog.info { "confirmation on the Trezor cancelled from tpm2" }
            client?.cancel()
        }
    }

    override fun requestPin(type: PinMatrixRequest.PinMatrixRequestType?): String {
        appLog.info { "Trezor asks for the PIN" }
        val kind = when (type) {
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewFirst -> PinKind.NEW
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewSecond -> PinKind.NEW_AGAIN
            else -> PinKind.CURRENT
        }
        return prompts.pin(kind) ?: throw TrezorCancelledException()
    }

    override fun requestPassphrase(): String? {
        appLog.info { "Trezor asks for the passphrase" }
        return when (val answer = prompts.passphrase()) {
            is PassphraseAnswer.Typed -> answer.passphrase
            PassphraseAnswer.OnDevice -> null
            null -> throw TrezorCancelledException()
        }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 120_000L
    }
}

/** The connected Trezor's ID and label, as recorded in vaults. */
fun com.satoshilabs.trezor.lib.protobuf.Features.hint(): DeviceHint? = device_id?.let { DeviceHint(it, label ?: "") }
