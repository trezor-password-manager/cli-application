package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.*
import com.squareup.wire.Message
import com.squareup.wire.ProtoAdapter

/** Maps protobuf messages to and from their wire type identifiers. */
internal object Messages {
    private val adapters: Map<MessageType, ProtoAdapter<out Message<*, *>>> = mapOf(
        MessageType.MessageType_Initialize to Initialize.ADAPTER,
        MessageType.MessageType_GetFeatures to GetFeatures.ADAPTER,
        MessageType.MessageType_Features to Features.ADAPTER,
        MessageType.MessageType_Success to Success.ADAPTER,
        MessageType.MessageType_Failure to Failure.ADAPTER,
        MessageType.MessageType_Cancel to Cancel.ADAPTER,
        MessageType.MessageType_ButtonRequest to ButtonRequest.ADAPTER,
        MessageType.MessageType_ButtonAck to ButtonAck.ADAPTER,
        MessageType.MessageType_PinMatrixRequest to PinMatrixRequest.ADAPTER,
        MessageType.MessageType_PinMatrixAck to PinMatrixAck.ADAPTER,
        MessageType.MessageType_PassphraseRequest to PassphraseRequest.ADAPTER,
        MessageType.MessageType_PassphraseAck to PassphraseAck.ADAPTER,
        MessageType.MessageType_CipherKeyValue to CipherKeyValue.ADAPTER,
        MessageType.MessageType_CipheredKeyValue to CipheredKeyValue.ADAPTER,
    )
    private val typesByAdapter = adapters.entries.associate { (type, adapter) -> adapter to type }

    fun encode(message: Message<*, *>): Pair<Int, ByteArray> {
        val type = typesByAdapter[message.adapter]
            ?: throw IllegalArgumentException("Unsupported message ${message::class.simpleName}")
        return type.value to message.encode()
    }

    fun decode(type: Int, payload: ByteArray): Message<*, *> {
        val messageType = MessageType.fromValue(type) ?: throw TrezorException("Unknown message type $type")
        val adapter = adapters[messageType] ?: throw TrezorException("Unexpected message $messageType")
        return adapter.decode(payload)
    }
}
