package tpm2.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TotpTest {
    // RFC 6238, appendix B: the key is "12345678901234567890" (SHA1).
    private val rfcKey = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"

    @Test
    fun matchesTheRfcCodes() {
        val eight = Totp.parse("otpauth://totp/Test?secret=$rfcKey&digits=8")!!
        assertEquals("94287082", eight.code(59_000))
        assertEquals("07081804", eight.code(1_111_111_109_000))
        assertEquals("14050471", eight.code(1_111_111_111_000))
        assertEquals("65353130", eight.code(20_000_000_000_000))
        // SHA256: the key is "12345678901234567890123456789012".
        val sha256 = Totp.parse("otpauth://totp/Test?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA&digits=8&algorithm=SHA256")!!
        assertEquals("46119246", sha256.code(59_000))
    }

    @Test
    fun aBareSecretMakesSixDigitCodesEveryThirtySeconds() {
        val totp = Totp.parse(rfcKey.lowercase().chunked(4).joinToString(" "))!!
        assertEquals("287082", totp.code(59_000))
        assertEquals(1, totp.remaining(59_000))
        assertEquals(30, totp.remaining(60_000))
        assertEquals("Totp(***)", totp.toString())
    }

    @Test
    fun readsTheOtpauthAddressAQrCodeHolds() {
        val totp = Totp.parse("otpauth://totp/GitHub:alice%40example.com?secret=$rfcKey&issuer=GitHub&period=60")!!
        assertEquals(60, totp.period)
        assertEquals("SHA1", totp.algorithm)
    }

    @Test
    fun refusesWhatIsNoKey() {
        assertNull(Totp.parse(""))
        assertNull(Totp.parse("hunter2"))
        assertNull(Totp.parse("otpauth://hotp/Test?secret=$rfcKey&counter=1"))
        assertNull(Totp.parse("otpauth://totp/Test?secret=$rfcKey&digits=12"))
        assertNull(Totp.parse("steam://ABCDEFGHIJ"))
        assertTrue(Totp.isValid(" "))
        assertFalse(Totp.isValid("1234 5678"))
    }
}
