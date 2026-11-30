package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.CipherKeyValue
import okio.ByteString.Companion.toByteString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MessagesTest {
    @Test
    fun parsesPath() {
        assertEquals(listOf(0x80002720.toInt(), 0), parseBip32Path("m/10016'/0"))
    }

    @Test
    fun hardenedIndexEncodesAsUnsignedVarint() {
        val (type, payload) = Messages.encode(
            CipherKeyValue(address_n = parseBip32Path("m/10016'"), key = "k", value_ = ByteArray(0).toByteString())
        )
        assertEquals(23, type)
        // field 1 varint 0x80002720 (5 bytes), field 2 "k", field 3 empty bytes
        assertContentEquals(
            byteArrayOf(0x08, 0xa0.toByte(), 0xce.toByte(), 0x80.toByte(), 0x80.toByte(), 0x08, 0x12, 1, 'k'.code.toByte(), 0x1a, 0),
            payload,
        )
    }
}
