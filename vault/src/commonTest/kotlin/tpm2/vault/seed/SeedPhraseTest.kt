package tpm2.vault.seed

import kotlin.test.*

class SeedPhraseTest {
    @Test
    fun wordlists() {
        assertEquals(2048, BIP39_WORDS.size)
        assertEquals(1024, SLIP39_WORDS.size)
        assertEquals("abandon", BIP39_WORDS.first())
        assertEquals("zoo", BIP39_WORDS.last())
        assertEquals("academic", SLIP39_WORDS.first())
        assertEquals("zero", SLIP39_WORDS.last())
    }

    @Test
    fun validBip39Seeds() {
        for (seed in listOf(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about",
            "legal winner thank year wave sausage worth useful legal winner thank yellow",
            "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong",
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon " +
                "abandon abandon abandon abandon abandon agent",
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon " +
                "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon art",
            "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo vote",
        )) {
            val parsed = SeedPhrase.parse(seed)
            assertEquals(SeedScheme.BIP39, parsed.scheme, seed)
            assertEquals(seed, parsed.text)
        }
        assertEquals("BIP39 · 12 words", SeedPhrase.parse("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong").summary)
    }

    @Test
    fun fourLettersAreEnoughAndCaseAndSpacingDontMatter() {
        val parsed = SeedPhrase.parse("  LEGA winn than year\nwave saus wort usef  lega winner thank yell ")
        assertEquals("legal winner thank year wave sausage worth useful legal winner thank yellow", parsed.text)
    }

    @Test
    fun candidatesFollowTheWordsSoFar() {
        assertEquals(listOf("zone", "zoo"), SeedWords.candidates("zo", listOf("legal", "winner")), "BIP39 after BIP39 words")
        assertEquals(listOf("academic"), SeedWords.candidates("acad", listOf("duckling", "enlarge")), "SLIP39 after SLIP39 words")
        assertTrue("duck" in SeedWords.candidates("du") && "duckling" in SeedWords.candidates("du"), "both lists at the first word")
        assertEquals(listOf("abandon"), SeedWords.candidates("ABAN"))
        assertEquals(emptyList(), SeedWords.candidates("xyzzy"))
        assertEquals(emptyList(), SeedWords.candidates(""))
    }

    @Test
    fun commonPrefix() {
        assertEquals("ab", SeedWords.commonPrefix(listOf("abandon", "ability", "able")))
        assertEquals("zo", SeedWords.commonPrefix(listOf("zone", "zoo")))
        assertEquals("legal", SeedWords.commonPrefix(listOf("legal")))
        assertEquals("", SeedWords.commonPrefix(emptyList()))
    }

    @Test
    fun aSeedThatDoesntCheckOutIsKeptAsTyped() {
        val seed = SeedPhrase.unchecked("lega winn thnk year\nwave saus wort usef lega winn than yell")
        assertEquals(SeedScheme.BIP39, seed.scheme)
        assertEquals(12, seed.words)
        assertEquals("legal winner thnk year\nwave sausage worth useful legal winner thank yellow", seed.text, "known words written out, the typo kept")
        assertNull(SeedPhrase.unchecked("qqqq xxxx").scheme)
        assertEquals(SeedScheme.SLIP39, SeedPhrase.unchecked("duckling enlarge academic").scheme)
    }

    @Test
    fun mistakesAreNamed() {
        fun error(seed: String) = assertFailsWith<IllegalArgumentException> { SeedPhrase.parse(seed) }.message!!
        assertTrue("checksum" in error("abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"))
        assertTrue("12, 18 or 24" in error("abandon abandon abandon"))
        assertTrue("Word 3" in error("legal winner thnk year wave sausage worth useful legal winner thank yellow"))
        assertTrue("Enter" in error("   "))
    }
}
