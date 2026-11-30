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
    fun malformedQueries() {
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("usrname:pavel") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("url:") }
        assertFailsWith<IllegalArgumentException> { EntryQuery.parse("note:\"open") }
    }
}
