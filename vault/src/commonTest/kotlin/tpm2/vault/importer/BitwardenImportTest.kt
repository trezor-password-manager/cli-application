package tpm2.vault.importer

import tpm2.vault.Secret
import kotlin.test.*

class BitwardenImportTest {
    private val json = """
        {
          "encrypted": false,
          "folders": [{"id": "f1", "name": "Work"}],
          "items": [
            {"id": "1", "folderId": "f1", "type": 1, "name": "GitHub", "notes": "recovery codes in safe",
             "creationDate": "2019-03-04T10:00:00.000Z", "revisionDate": "2023-11-20T08:30:00.000Z",
             "favorite": false,
             "fields": [{"name": "PIN", "value": "1234", "type": 1}],
             "login": {"uris": [{"match": null, "uri": "https://github.com/login"}, {"uri": "https://gist.github.com"}],
                       "username": "pavel", "password": "s3cret", "totp": "otpauth://totp/x"}},
            {"id": "2", "folderId": null, "type": 2, "name": "Wifi", "notes": "password: hunter2", "secureNote": {"type": 0}},
            {"id": "3", "folderId": null, "type": 3, "name": "Visa",
             "card": {"cardholderName": "P N", "brand": "Visa", "number": "4111", "expMonth": "1", "expYear": "2030", "code": "123"}},
            {"id": "4", "type": 99, "name": "Future"}
          ]
        }
    """.trimIndent()

    @Test
    fun cardsBecomeCards() {
        val export = """
            {"encrypted": false, "folders": [], "items": [
              {"id": "c1", "type": 3, "name": "Visa Fio", "notes": "branch 12",
               "card": {"cardholderName": "Pavel Novak", "brand": "Visa", "number": "4111 1111 1111 1111", "expMonth": "7", "expYear": "2029", "code": "123"}},
              {"id": "c2", "type": 3, "name": "Amex",
               "card": {"cardholderName": "P N", "brand": "Amex", "number": "378282246310005", "expMonth": "1", "expYear": "2030", "code": "1234"}}
            ]}
        """.trimIndent()
        val (visa, amex) = BitwardenImport.parseJson(export).entries
        assertEquals(tpm2.vault.ItemKind.CARD, visa.kind)
        assertEquals(
            mapOf("brand" to "VISA", "last4" to "1111", "holder" to "Pavel Novak", "expiry" to "07/29"),
            visa.fields,
        )
        assertEquals(mapOf("number" to "4111111111111111", "cvv" to "123"), visa.secret.fields)
        assertEquals("branch 12", visa.secret.note)
        assertEquals(tpm2.vault.ItemKind.CARD, amex.kind, "any brand")
        assertEquals("AMEX", amex.fields["brand"])
        assertEquals("1234", amex.secret.fields["cvv"], "4 digits: American Express")
    }

    @Test
    fun jsonLoginsNotesAndCards() {
        val result = BitwardenImport.parseJson(json)
        assertEquals(3, result.entries.size)
        assertEquals(listOf("Future: unknown item type 99"), result.skipped)

        val github = result.entries[0]
        assertEquals("GitHub", github.title)
        assertEquals("pavel", github.username)
        assertEquals("https://github.com/login\nhttps://gist.github.com", github.url, "every URI, one per line")
        assertEquals("Work", github.publicNote)
        assertEquals("bitwarden:1", github.importId)
        assertEquals(1551693600000, github.created, "Bitwarden's creation date")
        assertEquals(1700469000000, github.modified, "and its revision date")
        assertEquals(null, result.entries[1].created, "none given: now, when added")
        assertEquals("s3cret", github.secret.password)
        assertEquals(
            "recovery codes in safe\n\nTOTP: otpauth://totp/x\n\nPIN: 1234",
            github.secret.note,
        )

        val wifi = result.entries[1]
        assertEquals(Secret("", "password: hunter2"), wifi.secret)
        assertEquals("", wifi.publicNote)

        val card = result.entries[2].secret.note
        assertTrue("Card\nCardholder name: P N\n" in card, card)
        assertTrue("Code: 123" in card, card)
    }

    @Test
    fun encryptedJsonIsRejected() {
        val e = assertFailsWith<IllegalArgumentException> { BitwardenImport.parseJson("""{"encrypted": true, "items": []}""") }
        assertTrue("encrypted" in e.message!!)
        assertFailsWith<IllegalArgumentException> { BitwardenImport.parseJson("""{"something": 1}""") }
        assertFailsWith<IllegalArgumentException> { BitwardenImport.parseJson("not json") }
    }

    @Test
    fun csvLoginsAndNotes() {
        val csv = "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\r\n" +
            "Work,1,login,GitHub,\"two\nlines\",\"PIN: 1234\",0,\"https://github.com,https://gist.github.com\",pavel,\"pa,ss\"\"word\",\r\n" +
            ",,note,Wifi,hunter2,,0,,,,\r\n"
        val result = BitwardenImport.parseCsv(csv)
        assertEquals(2, result.entries.size)
        val github = result.entries[0]
        assertEquals("GitHub", github.title)
        assertEquals("https://github.com\nhttps://gist.github.com", github.url)
        assertEquals("Work", github.publicNote)
        assertEquals("pa,ss\"word", github.secret.password)
        assertEquals("two\nlines\n\nPIN: 1234", github.secret.note)
        assertEquals(Secret("", "hunter2"), result.entries[1].secret)
    }

    @Test
    fun csvWithOtherColumnsIsRejected() {
        assertFailsWith<IllegalArgumentException> { BitwardenImport.parseCsv("url,username,password\nx,y,z\n") }
    }

    @Test
    fun csvParser() {
        assertEquals(listOf(listOf("a", "b,c", "d\"e"), listOf("", "x", "")), Csv.parse("﻿a,\"b,c\",\"d\"\"e\"\n,x,\n"))
        assertEquals(listOf(listOf("last")), Csv.parse("last"))
        assertFailsWith<IllegalArgumentException> { Csv.parse("\"open") }
    }

    @Test
    fun aUsableTotpKeyBecomesTheTwoFactorKey() {
        val key = "otpauth://totp/Google:a%40b.c?secret=JBSWY3DPEHPK3PXP&issuer=Google"
        val json = """{"items": [{"id": "1", "type": 1, "name": "Google", "notes": "n",
            "login": {"username": "a", "password": "p", "totp": "$key"}}]}"""
        assertEquals(Secret("p", "n", key), BitwardenImport.parse(json, "export.json").entries.single().secret)
        val csv = "folder,favorite,type,name,notes,fields,reprompt,login_uri,login_username,login_password,login_totp\n" +
            ",,login,Google,n,,0,,a,p,JBSW Y3DP EHPK 3PXP\n"
        assertEquals(Secret("p", "n", "JBSW Y3DP EHPK 3PXP"), BitwardenImport.parse(csv, "export.csv").entries.single().secret)
    }
}
