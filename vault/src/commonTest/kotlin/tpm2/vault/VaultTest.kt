package tpm2.vault

import kotlin.test.*

class VaultTest {
    /**
     * Stands in for a Trezor: an invertible, deterministic transform keyed by "seed", path, label
     * and ask flags, like CipherKeyValue. Counts the operations that would need a confirmation.
     */
    private class FakeDevice(private val seed: Int = 1) : DeviceCipher {
        var confirmations = 0

        override fun cipherKeyValue(
            path: String, label: String, value: ByteArray,
            encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
        ): ByteArray {
            if (if (encrypt) askOnEncrypt else askOnDecrypt) confirmations++
            val pad = "$seed|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
            return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
        }
    }

    private class MemoryStorage(var data: ByteArray? = null) : VaultStorage {
        override fun read() = data
        override fun write(data: ByteArray) { this.data = data }
    }

    private val storage = MemoryStorage()
    private val device = FakeDevice()

    private fun reopen(device: DeviceCipher = this.device) = Vault.open(storage, device)

    @Test
    fun createAddRevealAcrossSessions() {
        Vault.create(storage, device).use { it.add("GitHub", "pavel", "https://github.com", Secret("s3cret", "2fa codes")) }
        assertEquals(1, device.confirmations, "creating confirms once, adding needs none")

        reopen().use { vault ->
            val entry = vault.entries.single()
            assertEquals("GitHub", entry.title)
            assertEquals("pavel", entry.username)
            assertEquals(2, device.confirmations, "opening confirms once")
            assertEquals(Secret("s3cret", "2fa codes"), vault.reveal(entry.id))
            assertEquals(3, device.confirmations, "each reveal confirms once")
        }
    }

    @Test
    fun fileContainsNoPlaintext() {
        Vault.create(storage, device).use { it.add("GitHub", "pavel", "https://github.com", Secret("s3cret")) }
        val text = storage.data!!.decodeToString()
        for (word in listOf("GitHub", "pavel", "github.com", "s3cret")) assertFalse(word in text, word)
    }

    @Test
    fun editTitleReSealsSecret() {
        val id = Vault.create(storage, device).use { it.add("Old", "user", "", Secret("pw", "n")).id }
        reopen().use { vault ->
            val before = device.confirmations
            vault.edit(id, title = "New")
            assertEquals(before + 1, device.confirmations, "re-sealing needs the old secret")
        }
        reopen().use { vault ->
            assertEquals("New", vault.entry(id).title)
            assertEquals(Secret("pw", "n"), vault.reveal(id))
        }
    }

    @Test
    fun editMetadataOrFullSecretNeedsNoReveal() {
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw")).id }
        reopen().use { vault ->
            val before = device.confirmations
            vault.edit(id, url = "https://example.com")
            vault.edit(id, password = "new", note = "")
            assertEquals(before, device.confirmations)
            assertEquals(Secret("new"), vault.reveal(id))
        }
    }

    @Test
    fun editPasswordKeepsNote() {
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw", "note")).id }
        reopen().use { vault ->
            vault.edit(id, password = "new")
            assertEquals(Secret("new", "note"), vault.reveal(id))
        }
    }

    @Test
    fun publicNoteIsStoredEditedAndSearchable() {
        val id = Vault.create(storage, device).use {
            it.add("GitHub", "pavel", "https://github.com", Secret("pw"), publicNote = "work account").id
        }
        reopen().use { vault ->
            val before = device.confirmations
            assertEquals("work account", vault.entry(id).publicNote)
            vault.edit(id, publicNote = "personal")
            assertEquals(before, device.confirmations, "the public note isn't part of the secret")
        }
        reopen().use { vault ->
            assertEquals(listOf(id), vault.search(EntryQuery.parse("note:personal username:pavel")).map { it.id })
            assertEquals(emptyList(), vault.search(EntryQuery.parse("note:work")))
        }
        assertFalse("personal" in storage.data!!.decodeToString())
    }

    @Test
    fun remove() {
        Vault.create(storage, device).use { vault ->
            val a = vault.add("A", "", "", Secret("1"))
            vault.add("B", "", "", Secret("2"))
            vault.remove(a.id)
        }
        assertEquals(listOf("B"), reopen().use { v -> v.entries.map { it.title } })
        assertFailsWith<EntryNotFoundException> { reopen().use { it.remove("nope") } }
    }

    @Test
    fun otherDeviceCannotOpen() {
        Vault.create(storage, device).close()
        assertFailsWith<VaultCryptoException> { reopen(FakeDevice(seed = 2)) }
    }

    @Test
    fun tamperedHeaderIsRejected() {
        Vault.create(storage, device).close()
        val text = storage.data!!.decodeToString()
        storage.data = text.replace("\"version\": 1", "\"version\": 2").encodeToByteArray()
        assertFailsWith<VaultException> { reopen() }
    }

    @Test
    fun swappedSecretsAreRejected() {
        // Same title and username, so both entry keys unwrap fine; the entry ID bound into each
        // secret must still catch an attacker who holds the vault key and swaps the sealed secrets.
        val (a, b) = Vault.create(storage, device).use {
            it.add("Same", "user", "", Secret("1")).id to it.add("Same", "user", "", Secret("2")).id
        }
        rewriteContent { content ->
            val (x, y) = content.entries
            VaultContent(listOf(x.copy(secret = y.secret), y.copy(secret = x.secret)))
        }
        reopen().use { vault ->
            assertFailsWith<VaultCryptoException> { vault.reveal(a) }
            assertFailsWith<VaultCryptoException> { vault.reveal(b) }
        }
    }

    /** Decrypts the vault's first layer, transforms it and encrypts it back, as an attacker with the vault key could. */
    private fun rewriteContent(transform: (VaultContent) -> VaultContent) {
        val json = kotlinx.serialization.json.Json
        val file = json.decodeFromString(VaultFile.serializer(), storage.data!!.decodeToString())
        val nonce = file.nonce.hexToByteArray()
        val key = device.cipherKeyValue(Vault.KEY_PATH, Vault.VAULT_LABEL, nonce, true, true, true)
        val aad = "${Vault.FORMAT}:${Vault.VERSION}:${file.nonce}".encodeToByteArray()
        val b64 = kotlin.io.encoding.Base64
        val content = json.decodeFromString(
            VaultContent.serializer(),
            aesGcmDecrypt(key, b64.decode(file.iv), b64.decode(file.data), aad).decodeToString(),
        )
        val iv = secureRandomBytes(IV_SIZE)
        val data = aesGcmEncrypt(key, iv, json.encodeToString(VaultContent.serializer(), transform(content)).encodeToByteArray(), aad)
        storage.data = json.encodeToString(VaultFile.serializer(), file.copy(iv = b64.encode(iv), data = b64.encode(data))).encodeToByteArray()
    }

    @Test
    fun createRefusesToOverwrite() {
        Vault.create(storage, device).close()
        assertFailsWith<VaultExistsException> { Vault.create(storage, device) }
    }

    @Test
    fun openMissingVault() {
        assertFailsWith<VaultNotFoundException> { reopen() }
    }
}
