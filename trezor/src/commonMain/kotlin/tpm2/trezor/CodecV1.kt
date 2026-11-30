package tpm2.trezor

/**
 * The original (unencrypted) Trezor wire protocol.
 *
 * First packet:        '?' '#' '#' | type: u16 BE | length: u32 BE | payload…
 * Continuation packet: '?' | payload…
 * Packets are zero-padded to the link's packet size.
 */
class CodecV1(private val link: TrezorLink) {

    fun write(type: Int, payload: ByteArray) {
        for (packet in encode(type, payload, link.packetSize)) link.write(packet)
    }

    fun read(): Pair<Int, ByteArray> {
        var first = link.read()
        while (!isFirstPacket(first)) first = link.read()
        val type = first.u16(3)
        val length = first.u32(5)
        if (length < 0 || length > MAX_MESSAGE_SIZE) throw TrezorException("Invalid message length $length")

        val payload = ByteArray(length)
        var filled = copyChunk(first, HEADER_SIZE, payload, 0)
        while (filled < length) {
            val packet = link.read()
            if (packet.isEmpty() || packet[0] != MAGIC) throw TrezorException("Unexpected packet in message")
            filled += copyChunk(packet, 1, payload, filled)
        }
        return type to payload
    }

    companion object {
        private const val MAGIC = '?'.code.toByte()
        private const val HASH = '#'.code.toByte()
        private const val HEADER_SIZE = 9
        private const val MAX_MESSAGE_SIZE = 1 shl 20

        fun encode(type: Int, payload: ByteArray, packetSize: Int): List<ByteArray> {
            val header = byteArrayOf(
                MAGIC, HASH, HASH,
                (type shr 8).toByte(), type.toByte(),
                (payload.size shr 24).toByte(), (payload.size shr 16).toByte(),
                (payload.size shr 8).toByte(), payload.size.toByte(),
            )
            val packets = mutableListOf<ByteArray>()
            var offset = 0
            var packet = ByteArray(packetSize).also { header.copyInto(it) }
            var pos = HEADER_SIZE
            while (true) {
                val n = minOf(packetSize - pos, payload.size - offset)
                payload.copyInto(packet, pos, offset, offset + n)
                offset += n
                packets += packet
                if (offset >= payload.size) return packets
                packet = ByteArray(packetSize).also { it[0] = MAGIC }
                pos = 1
            }
        }

        private fun isFirstPacket(p: ByteArray) =
            p.size >= HEADER_SIZE && p[0] == MAGIC && p[1] == HASH && p[2] == HASH

        private fun copyChunk(packet: ByteArray, from: Int, target: ByteArray, at: Int): Int {
            val n = minOf(packet.size - from, target.size - at)
            packet.copyInto(target, at, from, from + n)
            return n
        }

        private fun ByteArray.u16(i: Int) = ((this[i].toInt() and 0xff) shl 8) or (this[i + 1].toInt() and 0xff)
        private fun ByteArray.u32(i: Int) = (u16(i) shl 16) or u16(i + 2)
    }
}
