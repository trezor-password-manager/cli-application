package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.*
import com.squareup.wire.Message
import okio.ByteString.Companion.toByteString

/**
 * Talks to a Trezor over the Codec v1 protocol. Handles the button, PIN and passphrase requests the
 * device may interject into any call. Not thread-safe: callers must serialize access.
 */
class TrezorClient(private val link: TrezorLink, private val ui: TrezorUi) : AutoCloseable {
    private val codec = CodecV1(link)

    lateinit var features: Features
        private set

    /** Starts a new session. Must be called before anything else. */
    fun initialize(): Features {
        features = call<Features>(Initialize())
        return features
    }

    /**
     * SLIP-0011 symmetric encryption with a key derived from the device seed, [path] and [key].
     * The result is deterministic; the ask flags are part of the key derivation, so decryption must
     * use the same flags as encryption. [value] length must be a multiple of 16 bytes.
     */
    fun cipherKeyValue(
        path: List<Int>,
        key: String,
        value: ByteArray,
        encrypt: Boolean,
        askOnEncrypt: Boolean,
        askOnDecrypt: Boolean,
    ): ByteArray {
        require(value.isNotEmpty() && value.size % 16 == 0) { "Value length must be a multiple of 16" }
        val response = call<CipheredKeyValue>(
            CipherKeyValue(
                address_n = path,
                key = key,
                value_ = value.toByteString(),
                encrypt = encrypt,
                ask_on_encrypt = askOnEncrypt,
                ask_on_decrypt = askOnDecrypt,
            )
        )
        return response.value_.toByteArray()
    }

    inline fun <reified T : Message<*, *>> call(request: Message<*, *>): T {
        val response = callRaw(request)
        return response as? T
            ?: throw TrezorException("Expected ${T::class.simpleName}, got ${response::class.simpleName}")
    }

    fun callRaw(request: Message<*, *>): Message<*, *> {
        var response = exchange(request)
        while (true) {
            response = when (response) {
                is ButtonRequest -> {
                    ui.onButtonRequest(response.code)
                    exchange(ButtonAck())
                }
                is PinMatrixRequest -> {
                    val type = response.type
                    val pin = askOrCancel { ui.requestPin(type) }
                    exchange(PinMatrixAck(pin = pin))
                }
                is PassphraseRequest -> {
                    val passphrase = askOrCancel { ui.requestPassphrase() }
                    exchange(
                        if (passphrase == null) PassphraseAck(on_device = true)
                        else PassphraseAck(passphrase = passphrase)
                    )
                }
                is Failure -> throw when (response.code) {
                    Failure.FailureType.Failure_ActionCancelled,
                    Failure.FailureType.Failure_PinCancelled -> TrezorCancelledException()
                    else -> TrezorFailureException(response.code, response.message)
                }
                else -> return response
            }
        }
    }

    private fun <T> askOrCancel(ask: () -> T): T =
        try {
            ask()
        } catch (e: TrezorCancelledException) {
            exchange(Cancel()) // The device answers with Failure_ActionCancelled.
            throw e
        }

    /**
     * Asks the device to stop waiting (for a confirmation on its screen): the call waiting for it
     * then fails with [TrezorCancelledException]. Callable from another thread.
     */
    fun cancel() = send(Cancel())

    private val writeLock = Any()

    private fun send(request: Message<*, *>) {
        val (type, payload) = Messages.encode(request)
        synchronized(writeLock) { codec.write(type, payload) }
    }

    private fun exchange(request: Message<*, *>): Message<*, *> {
        send(request)
        val (responseType, responsePayload) = codec.read()
        return Messages.decode(responseType, responsePayload)
    }

    override fun close() = link.close()
}
