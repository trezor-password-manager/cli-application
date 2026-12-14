package tpm2.app

import tpm2.vault.Entry
import tpm2.vault.ItemKind
import kotlin.test.Test
import kotlin.test.assertEquals

class ItemDetailsTest {
    private fun entry(kind: ItemKind, fields: Map<String, String> = emptyMap(), versions: Int = 1, readAt: Long = 0, protected: Boolean = true) =
        Entry("id1", "Title", "me", "https://example.com", "line one\nline two", 0, 0, versions, protected = protected, kind = kind, fields = fields, readAt = readAt)

    @Test
    fun eachKindHasItsRows() {
        val login = ItemDetails.of(entry(ItemKind.LOGIN, versions = 3, protected = false), "")
        assertEquals("Password", login.heading)
        assertEquals(listOf("Title", "Username", "URL", "Note"), login.left.map { it.first })
        assertEquals("line one line two", login.left[3].second, "the note on one line")
        assertEquals("https://example.com", login.left[2].second)
        assertEquals("a.com +2", ItemText.urls("a.com\nb.com\nc.com"), "more URLs: the first and how many others")
        assertEquals(listOf("Versions" to "3 (F2 shows them)", "Protected" to "no", "Last read" to "not recorded"), login.right.drop(1))
        assertEquals(listOf("Title", "Holder", "Card", "Note"), ItemDetails.of(entry(ItemKind.CARD), "").left.map { it.first })
        val file = ItemDetails.of(entry(ItemKind.FILE), "")
        assertEquals(listOf("Added", "", "", ""), file.right.map { it.first })

        val none = ItemDetails.of(null, "Nothing selected.")
        assertEquals("Item" to ("Title" to "Nothing selected."), none.heading to none.left.first())
        assertEquals(listOf("", "", "", ""), none.right.map { it.second })
    }
}
