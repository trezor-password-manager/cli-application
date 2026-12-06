package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.ButtonAck
import com.satoshilabs.trezor.lib.protobuf.ButtonRequest
import com.satoshilabs.trezor.lib.protobuf.Cancel
import com.satoshilabs.trezor.lib.protobuf.CipherKeyValue
import com.satoshilabs.trezor.lib.protobuf.Failure
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Cancelling a request the device waits on: the host sends Cancel while the call waits for the answer. */
class CancelTest {
    /** Two queues of packets, one each way, as between the host and a device. */
    private class Pipe : TrezorLink {
        val toDevice = LinkedBlockingQueue<ByteArray>()
        val toHost = LinkedBlockingQueue<ByteArray>()
        override val packetSize = 64
        override fun write(packet: ByteArray) = toDevice.put(packet)
        override fun read(): ByteArray = toHost.poll(10, TimeUnit.SECONDS) ?: error("the device didn't answer")
        override fun close() {}

        /** The device's end. */
        val device = object : TrezorLink {
            override val packetSize = 64
            override fun write(packet: ByteArray) = toHost.put(packet)
            override fun read(): ByteArray = toDevice.poll(10, TimeUnit.SECONDS) ?: error("the host didn't send")
            override fun close() {}
        }
    }

    @Test
    fun cancelEndsTheWaitForAConfirmation() {
        val pipe = Pipe()
        val seen = mutableListOf<Any>()
        // The device: asks for a confirmation, then waits until the host cancels.
        val device = thread {
            val codec = CodecV1(pipe.device)
            fun receive() = codec.read().let { (type, payload) -> Messages.decode(type, payload) }.also { seen += it }
            fun send(message: com.squareup.wire.Message<*, *>) = Messages.encode(message).let { (t, p) -> codec.write(t, p) }
            assertIs<CipherKeyValue>(receive())
            send(ButtonRequest())
            while (receive() !is Cancel) Unit // the ButtonAck, then the Cancel
            send(Failure(code = Failure.FailureType.Failure_ActionCancelled))
        }
        lateinit var client: TrezorClient
        val ui = object : TrezorUi {
            override fun onButtonRequest(code: ButtonRequest.ButtonRequestType?) {
                // The user presses Cancel on the host a moment later.
                thread { Thread.sleep(200); client.cancel() }
            }
            override fun requestPin(type: PinMatrixRequest.PinMatrixRequestType?) = error("no PIN")
            override fun requestPassphrase(): String? = error("no passphrase")
        }
        client = TrezorClient(pipe, ui)
        assertFailsWith<TrezorCancelledException> {
            client.cipherKeyValue(parseBip32Path("m/10016'/0"), "Unlock?", ByteArray(32), false, false, true)
        }
        device.join(5000)
        assertTrue(seen.any { it is ButtonAck } && seen.last() is Cancel, seen.toString())
    }
}
