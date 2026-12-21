package tpm2.vault

import kotlin.test.*

class EntryQueryTest {
    private val github = Entry("1", "GitHub", "pavel", "https://github.com/login", "work account, 2fa on phone", 0, 0)
    private val gitlab = Entry("2", "GitLab", "pavel.n@example.com", "https://gitlab.com", "", 0, 0)
    private val bank = Entry("3", "My Bank", "p123", "https://bank.example", "savings and github sponsor card", 0, 0)
    private val all = listOf(github, gitlab, bank)

    private fun search(query: String) = all.filter(EntryQuery.parse(query)::matches).map { it.id }

    @Test
    fun wordsMatchAnyFieldAndAllMustMatch() {
        assertEquals(listOf("1", "3"), search("github"))
        assertEquals(listOf("1"), search("github pavel"))
        assertEquals(listOf("1", "2"), search("PAVEL"))
    }

    @Test
    fun onlyWholeWordsMatch() {
        assertEquals(emptyList(), search("git"))
        assertEquals(emptyList(), search("pav"))
        assertEquals(listOf("2"), search("example.com"), "consecutive words")
        assertEquals(emptyList(), search("com.example"))
    }

    @Test
    fun partsOfWordsMatchWithoutWholeWords() {
        fun parts(query: String) = all.filter { EntryQuery.parse(query, wholeWords = false).matches(it) }.map { it.id }
        assertEquals(listOf("1", "2", "3"), parts("git"))
        assertEquals(listOf("1", "2"), parts("pav"))
        assertEquals(listOf("1"), parts("hub.co"), "the first word's end, the last's start")
        assertEquals(emptyList(), parts("hub.om"))
        assertEquals(listOf("1"), parts("url:hub user:av"))
    }

    @Test
    fun olderVersionsMatchWhenGiven() {
        val renamed = Entry("4", "Codeberg", "pavel", "https://codeberg.org", "", 0, 0)
        val before = listOf(Version("Gitea", "pn", "https://old.example/git", "moved", 0, Secret("")))
        val query = EntryQuery.parse("gitea")
        assertFalse(query.matches(renamed))
        assertTrue(query.matches(renamed, before))
        assertTrue(EntryQuery.parse("url:old").matches(renamed, before))
        assertTrue(EntryQuery.parse("pn").matches(renamed, before))
        assertFalse(EntryQuery.parse("title:moved").matches(renamed, before))
    }

    @Test
    fun fieldTerms() {
        assertEquals(listOf("1"), search("username:pavel url:github"))
        assertEquals(listOf("1"), search("url:github"))
        assertEquals(listOf("3"), search("note:github"))
        assertEquals(listOf("1", "2"), search("user:pavel"))
        assertEquals(listOf("1"), search("url:https://github.com"))
    }

    @Test
    fun quotedPhrase() {
        assertEquals(listOf("1"), search("note:\"work account\""))
        assertEquals(emptyList(), search("note:\"account work\""))
        assertEquals(listOf("3"), search("\"my bank\""))
    }

    @Test
    fun emptyQueryMatchesAll() {
        assertTrue(EntryQuery.parse("  ").isEmpty)
        assertEquals(listOf("1", "2", "3"), search(""))
    }

    @Test
    fun unusedMatchesEntriesNeitherReadNorChangedForThatManyDays() {
        val day = 24 * 60 * 60 * 1000L
        val now = 1000 * day
        val entries = listOf(
            Entry("old", "Old", "", "", "", 0, now - 200 * day),
            Entry("read", "Read", "", "", "", 0, now - 200 * day, readAt = now - 10 * day),
            Entry("changed", "Changed", "", "", "", 0, now - 50 * day),
            Entry("stale", "Stale", "", "", "", 0, now - 300 * day, readAt = now - 150 * day),
        )
        fun unused(query: String) = entries.filter(EntryQuery.parse(query, now)::matches).map { it.id }
        assertEquals(listOf("old", "stale"), unused("unused:100"))
        assertEquals(listOf("old"), unused("unused:180"))
        assertEquals(listOf("old", "changed", "stale"), unused("UNUSED:30"))
        assertEquals(listOf("stale"), unused("unused:100 stale"), "with other terms")
        assertEquals(emptyList(), unused("unused"), "without a colon it's a word")
    }

    @Test
    fun typeAndPublicFields() {
        val card = Entry("c", "Bank card", "", "", "", 0, 0, kind = ItemKind.CARD,
            fields = mapOf(ItemFields.BRAND to "VISA", ItemFields.HOLDER to "Pavel N", ItemFields.LAST4 to "4242"))
        val seed = Entry("s", "Black belt", "", "", "", 0, 0, kind = ItemKind.SEED)
        val items = all + card + seed
        fun find(query: String) = items.filter(EntryQuery.parse(query)::matches).map { it.id }
        assertEquals(listOf("c"), find("type:card"))
        assertEquals(listOf("s"), find("TYPE:seed"))
        assertEquals(listOf("1", "2", "3"), find("type:password"))
        assertEquals(listOf("1", "2", "3"), find("type:login"))
        assertEquals(listOf("c"), find("4242"))
        assertEquals(listOf("c"), find("visa pavel"))
        assertEquals(emptyList(), find("user:4242"), "fields only for plain words")
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("type:host") }
    }

    @Test
    fun malformedQueries() {
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("unused:") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("unused:100d") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("unused:0") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("usrname:pavel") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("url:") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("note:\"open") }
    }
}
