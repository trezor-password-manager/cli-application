package tpm2.vault.seed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.*

/** The official SLIP-39 test vectors (python-shamir-mnemonic's vectors.json, MIT license). */
class Slip39VectorsTest {
    private class Vector(val number: Int, val description: String, val shares: List<String>, val valid: Boolean)

    private val vectors = Json.parseToJsonElement(javaClass.getResource("/slip39-vectors.json")!!.readText()).jsonArray.map { v ->
        val a = v.jsonArray
        val description = a[0].jsonPrimitive.content
        Vector(description.substringBefore('.').toInt(), description, a[1].jsonArray.map { it.jsonPrimitive.content }, a[2].jsonPrimitive.content.isNotEmpty())
    }

    /** Invalid only for reasons that need recovering the secret: too few shares, or a wrong digest. */
    private val needRecovery = setOf(5, 13, 14, 15, 16, 24, 32, 33, 34, 35)

    @Test
    fun validVectorsPass() {
        for (v in vectors.filter { it.valid }) {
            val parsed = SeedPhrase.parse(v.shares.joinToString("\n"))
            assertEquals(SeedScheme.SLIP39, parsed.scheme, v.description)
            assertEquals(v.shares, parsed.shares.map { it.joinToString(" ") }, v.description)
        }
    }

    @Test
    fun invalidVectorsFail() {
        for (v in vectors.filter { !it.valid && it.number !in needRecovery }) {
            assertFailsWith<IllegalArgumentException>(v.description) { SeedPhrase.parse(v.shares.joinToString("\n")) }
        }
    }

    @Test
    fun partialSetsOfSharesAreKept() {
        for (v in vectors.filter { it.number in setOf(5, 14, 24, 33) }) SeedPhrase.parse(v.shares.joinToString("\n"))
    }

    @Test
    fun sharesWithoutLineBreaksAreSplit() {
        val v = vectors.single { it.number == 4 }
        assertEquals(2, SeedPhrase.parse(v.shares.joinToString(" ")).shares.size)
        assertEquals("SLIP39 (Shamir) · 2 shares of 20 words", SeedPhrase.parse(v.shares.joinToString(" ")).summary)
    }
}
