package tpm2.vault

import kotlin.test.*

class PaymentCardTest {
    @Test
    fun brandsByPrefix() {
        val brands = mapOf(
            "4111111111111111" to CardBrand.VISA,
            "5555555555554444" to CardBrand.MASTERCARD,
            "2223003122003222" to CardBrand.MASTERCARD,
            "378282246310005" to CardBrand.AMEX,
            "6011111111111117" to CardBrand.DISCOVER,
            "3530111333300000" to CardBrand.JCB,
            "30569309025904" to CardBrand.DINERS,
            "6200000000000005" to CardBrand.UNIONPAY,
            "6759649826438453" to CardBrand.MAESTRO,
        )
        for ((number, brand) in brands) assertEquals(brand, PaymentCard.brand(number), number)
        assertNull(PaymentCard.brand("9999999999999995"))
    }

    @Test
    fun goodNumbersHaveNoWarnings() {
        for (number in listOf("4111 1111 1111 1111", "4222222222222", "5555-5555-5555-4444", "378282246310005", "6011111111111117")) {
            val check = PaymentCard.check(number)
            assertEquals(emptyList(), check.warnings, number)
        }
        assertEquals("4111111111111111", PaymentCard.check("4111 1111 1111 1111").digits)
    }

    @Test
    fun anyNumberIsKeptWithWarnings() {
        assertTrue(PaymentCard.check("4111111111111112").warnings.single().contains("check digit"))
        assertTrue(PaymentCard.check("9999999999999995").warnings.single().contains("Unknown brand"))
        val short = PaymentCard.check("555555555555444")
        assertTrue(short.warnings.any { "16 digits" in it }, short.toString())
        assertTrue(PaymentCard.check("41111111111111").warnings.any { "13, 16 or 19" in it })
    }

    @Test
    fun notCardNumbersAtAll() {
        fun error(n: String) = assertFailsWith<IllegalArgumentException> { PaymentCard.check(n) }.message!!
        assertTrue("only digits" in error("4111x"))
        assertTrue("8 to 19" in error("4111"))
        assertTrue("Enter" in error(" "))
    }

    @Test
    fun expiry() {
        assertEquals("08/29", PaymentCard.expiry("8/29"))
        assertEquals("08/29", PaymentCard.expiry("08/2029"))
        assertEquals("12/30", PaymentCard.expiry("1230"))
        assertFailsWith<IllegalArgumentException> { PaymentCard.expiry("13/29") }
        assertFailsWith<IllegalArgumentException> { PaymentCard.expiry("tomorrow") }
        assertTrue(PaymentCard.expired("08/25", 2026, 12))
        assertFalse(PaymentCard.expired("12/26", 2026, 12))
    }

    @Test
    fun codes() {
        assertEquals("123", PaymentCard.cvv(" 123 "))
        assertEquals("1234", PaymentCard.cvv("1234"), "American Express")
        assertEquals("", PaymentCard.cvv(""))
        assertFailsWith<IllegalArgumentException> { PaymentCard.cvv("12") }
        assertEquals("0000", PaymentCard.pin("0000"))
        assertFailsWith<IllegalArgumentException> { PaymentCard.pin("12") }
        assertEquals("4111 1111 1111 1111", PaymentCard.grouped("4111111111111111"))
    }
}
