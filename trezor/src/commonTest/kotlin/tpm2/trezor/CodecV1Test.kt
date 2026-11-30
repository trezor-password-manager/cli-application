package tpm2.trezor

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CodecV1Test {
    private class LoopbackLink : TrezorLink {
        val packets = ArrayDeque<ByteArray>()
        override val packetSize = 64
        override fun write(packet: ByteArray) { packets.addLast(packet) }
        override fun read() = packets.removeFirst()
        override fun close() {}
    }

    @Test
    fun headerLayout() {
        val packets = CodecV1.encode(23, byteArrayOf(1, 2, 3), 64)
        assertEquals(1, packets.size)
        assertContentEquals(
            byteArrayOf(0x3f, 0x23, 0x23, 0, 23, 0, 0, 0, 3, 1, 2, 3),
            packets[0].copyOf(12),
        )
        assertEquals(64, packets[0].size)
    }

    @Test
    fun roundTripAcrossPackets() {
        for (size in listOf(0, 1, 55, 56, 118, 119, 500)) {
            val link = LoopbackLink()
            val payload = ByteArray(size) { it.toByte() }
            CodecV1(link).write(48, payload)
            assertEquals(if (size <= 55) 1 else 1 + (size - 55 + 62) / 63, link.packets.size, "size $size")
            val (type, decoded) = CodecV1(link).read()
            assertEquals(48, type)
            assertContentEquals(payload, decoded)
        }
    }
}
