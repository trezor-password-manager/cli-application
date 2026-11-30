package tpm2.trezor

/** Raw packet connection to a Trezor (USB, later BLE). Packets have a fixed size. */
interface TrezorLink : AutoCloseable {
    val packetSize: Int

    fun write(packet: ByteArray)

    /** Blocks until a packet arrives; the user may take a while to confirm on the device. */
    fun read(): ByteArray
}
