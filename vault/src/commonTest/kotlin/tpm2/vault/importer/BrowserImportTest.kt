package tpm2.vault.importer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class BrowserImportTest {
    private val firefox = "\"url\",\"username\",\"password\",\"httpRealm\",\"formActionOrigin\",\"guid\",\"timeCreated\",\"timeLastUsed\",\"timePasswordChanged\"\r\n" +
        "\"https://www.github.com\",\"pavel\",\"gh, \"\"quoted\"\"\",,\"https://github.com\",\"{abc-1}\",\"1700000000000\",\"1700000500000\",\"1700000900000\"\r\n" +
        "\"https://accounts.google.com\",\"p@gmail.com\",\"g00gle\",,\"https://accounts.google.com\",\"{abc-2}\",\"1600000000000\",\"1600000000000\",\"1600000000000\"\r\n" +
        "\"https://example.com\",\"nobody\",\"\",,\"\",\"{abc-3}\",\"1\",\"1\",\"1\"\r\n"

    private val chrome = "name,url,username,password,note\n" +
        "github.com,https://github.com/login,pavel,gh-pw,2FA backup in the drawer\n" +
        ",https://www.bank.example:8443/login,me,b4nk,\n" +
        "com.example.app,android://abc==@com.example.app/,me,app-pw,\n"

    @Test
    fun firefoxsLoginsWithTheirDatesAndIds() {
        val result = Imports.parse(firefox, "logins.csv")
        assertEquals("Firefox", result.source)
        assertEquals(listOf("github.com", "accounts.google.com"), result.entries.map { it.title })
        val gh = result.entries.first()
        assertEquals("pavel" to "gh, \"quoted\"", gh.username to gh.secret.password)
        assertEquals("https://www.github.com", gh.url)
        assertEquals("firefox:{abc-1}", gh.importId, "importing it again updates it")
        assertEquals(1700000000000 to 1700000900000, gh.created to gh.modified)
        assertEquals(listOf("example.com (nobody): no password"), result.skipped)
    }

    @Test
    fun chromesLoginsWithTheirNotes() {
        val result = Imports.parse(chrome, "Chrome Passwords.csv")
        assertEquals("Chrome", result.source)
        assertEquals(listOf("github.com", "bank.example", "com.example.app"), result.entries.map { it.title })
        assertEquals("2FA backup in the drawer", result.entries.first().secret.note, "the note: secret")
        assertNull(result.entries.first().importId)
    }

    @Test
    fun bitwardenAndUnknownFilesAreToldApart() {
        assertEquals("Bitwarden", Imports.parse("name,login_uri,login_username,login_password\nGitHub,https://github.com,pavel,pw\n", "b.csv").source)
        assertEquals("Bitwarden", Imports.parse("""{"items": []}""", "export.json").source)
        assertFailsWith<IllegalArgumentException> { Imports.parse("a,b,c\n1,2,3\n", "other.csv") }
    }
}
