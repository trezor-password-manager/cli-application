package tpm2.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the log says about a merge: what came in, what was marked removed; never secrets. */
class ChangesTest {
    @Test
    fun describesAddsEditsAndRemovals() {
        val storage = MemoryStorage()
        val vault = Vault.create(storage, FakeDevice(), "Personal")
        val empty = vault.currentContent
        val github = vault.add("GitHub", "alice", "https://github.com", Secret("hunter2", "recovery codes"))
        val added = Changes(empty, vault.currentContent)
        assertEquals(listOf("entry added ${github.id.take(8)} (1 version)"), added.lines)

        val one = vault.currentContent
        vault.edit(github.id, password = "new-secret")
        val edited = Changes(one, vault.currentContent)
        assertTrue(edited.lines.single().startsWith("entry changed ${github.id.take(8)}: +1 version ["), edited.toString())

        val two = vault.currentContent
        vault.remove(github.id)
        val removed = Changes(two, vault.currentContent)
        assertEquals(listOf("entry removed ${github.id.take(8)} (marked removed: 2 versions)"), removed.lines)

        // Nothing secret, and at the info level no titles or usernames either.
        for (text in listOf(added, edited, removed).map { it.toString() }) {
            for (secret in listOf("hunter2", "new-secret", "recovery", "GitHub", "alice", "github.com")) assertTrue(secret !in text, text)
        }
        assertEquals("nothing new", Changes(vault.currentContent, vault.currentContent).toString())
    }

    @Test
    fun describesWhatAMergeFromAnotherCopyBrings() {
        val here = MemoryStorage()
        val device = FakeDevice()
        val vault = Vault.create(here, device, "Shared")
        vault.add("Kept", "u", "", Secret("p"))
        val there = here.copy()
        val other = Vault.open(there, device)
        val fromThere = other.add("Mail", "u", "", Secret("p"))
        other.rename("Family")
        here.exchange(there)
        val before = vault.currentContent
        vault.refresh()
        val changes = Changes(before, vault.currentContent)
        assertEquals(listOf("entry added ${fromThere.id.take(8)} (1 version)", "vault renamed"), changes.lines)
    }
}
