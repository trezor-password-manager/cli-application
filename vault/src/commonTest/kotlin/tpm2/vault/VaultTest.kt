package tpm2.vault

import kotlin.test.*

class VaultTest {
    private val json = kotlinx.serialization.json.Json { prettyPrint = true }
    private val storage = MemoryStorage()
    private val device = FakeDevice()

    private fun reopen(device: DeviceCipher = this.device) = Vault.open(storage, device)

    @Test
    fun addAllNeedsNoConfirmationAndWritesOnce() {
        Vault.create(storage, device).close()
        val before = device.confirmations
        val progress = mutableListOf<Int>()
        Vault.open(storage, device).use { vault ->
            val writes = storage.writes
            vault.addAll((1..50).map { NewEntry("Site $it", "user$it", "", Secret("pw$it")) }, progress::add)
            assertEquals(1, storage.writes - writes, "one change record")
        }
        assertEquals(1, device.confirmations - before, "only opening the vault confirms")
        assertEquals((1..50).toList(), progress)
        reopen().use { vault ->
            assertEquals(50, vault.entries.size)
            assertEquals("pw7", vault.reveal(vault.entries.single { it.title == "Site 7" }.id).latest.secret.password)
        }
    }

    @Test
    fun createAddRevealAcrossSessions() {
        Vault.create(storage, device).use { it.add("GitHub", "pavel", "https://github.com", Secret("s3cret", "2fa codes")) }
        assertEquals(0, device.confirmations, "creating and adding need no confirmation")

        reopen().use { vault ->
            val entry = vault.entries.single()
            assertEquals("GitHub", entry.title)
            assertEquals("pavel", entry.username)
            assertEquals(1, device.confirmations, "opening confirms once")
            assertEquals(Vault.VAULT_LABEL, device.asked.last())
            assertEquals(Secret("s3cret", "2fa codes"), vault.reveal(entry.id).latest.secret)
            assertEquals(2, device.confirmations, "each reveal confirms once")
            assertEquals("Unlock GitHub for pavel?", device.asked.last())
        }
    }

    @Test
    fun aLoginHasSeveralUrlsOnePerLineAndSearchFindsEach() {
        Vault.create(storage, device).use { vault ->
            val id = vault.add("Google", "pavel", " https://accounts.google.com \n\nyoutube.com\nhttps://accounts.google.com", Secret("pw")).id
            assertEquals("https://accounts.google.com\nyoutube.com", vault.entry(id).url, "trimmed, blank lines and repeats dropped")
            assertEquals(listOf("https://accounts.google.com", "youtube.com"), vault.entry(id).urls)
            assertEquals(listOf(id), vault.search(EntryQuery.parse("url:youtube")).map { it.id })
            vault.edit(id, url = "gmail.com\n")
            assertEquals(listOf("gmail.com"), vault.entry(id).urls)
        }
    }

    @Test
    fun anImportKeepsItsDatesButNoneLaterThanNow() {
        Vault.create(storage, device).use { vault ->
            val (old, future, none) = vault.addAll(listOf(
                NewEntry("Old", "", "", Secret("a"), created = 1_000_000, modified = 2_000_000),
                NewEntry("Future", "", "", Secret("b"), created = Long.MAX_VALUE, modified = Long.MAX_VALUE),
                NewEntry("None", "", "", Secret("c")),
            ))
            assertEquals(1_000_000L to 2_000_000L, old.created to old.modified)
            assertTrue(future.modified <= none.modified && future.created <= future.modified, "never later than now")
            assertEquals("Old", vault.entries.minBy { it.modified }.title, "listed by its own date: the oldest")
        }
    }

    @Test
    fun fileContainsNoPlaintext() {
        Vault.create(storage, device).use { it.add("GitHub", "pavel", "https://github.com", Secret("s3cret")) }
        val text = storage.blobs.values.joinToString { it.decodeToString() }
        for (word in listOf("GitHub", "pavel", "github.com", "s3cret")) assertFalse(word in text, word)
    }

    @Test
    fun renameNeedsNoConfirmationAndTheNextRevealRelabelsTheKey() {
        val id = Vault.create(storage, device).use { it.add("Old", "user", "", Secret("pw", "n")).id }
        reopen().use { vault ->
            val before = device.confirmations
            vault.edit(id, title = "New")
            assertEquals(before, device.confirmations, "the secrets stay sealed as they are")
        }
        reopen().use { vault ->
            assertEquals("New", vault.entry(id).title)
            val before = device.confirmations
            assertEquals(Secret("pw", "n"), vault.reveal(id).latest.secret)
            assertEquals("Unlock Old for user?", device.asked.last(), "the key was still wrapped under the old name")
            assertEquals(before + 1, device.confirmations, "re-wrapping took no second confirmation")
        }
        reopen().use { vault ->
            assertEquals(Secret("pw", "n"), vault.reveal(id).latest.secret)
            assertEquals("Unlock New for user?", device.asked.last())
        }
    }

    @Test
    fun renameAfterRevealNeedsNoSecondConfirmation() {
        val id = Vault.create(storage, device).use { it.add("Old", "user", "", Secret("pw")).id }
        reopen().use { vault ->
            vault.reveal(id).use { revealed ->
                val before = device.confirmations
                vault.edit(id, title = "New", revealed = revealed)
                assertEquals(before, device.confirmations)
            }
        }
        reopen().use { vault -> assertEquals("pw", vault.reveal(id).latest.secret.password) }
        assertEquals("Unlock New for user?", device.asked.last())
    }

    @Test
    fun editsNeedNoConfirmation() {
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw", "note")).id }
        reopen().use { vault ->
            val before = device.confirmations
            vault.edit(id, url = "https://example.com")
            vault.edit(id, password = "new")
            vault.edit(id, note = "new note")
            assertEquals(before, device.confirmations)
            assertEquals(Secret("new", "new note"), vault.reveal(id).latest.secret)
        }
    }

    @Test
    fun everyChangeIsAVersionAndUnchangedEditsAddNone() {
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw1", "note")).id }
        reopen().use { vault ->
            vault.edit(id, password = "pw2")
            vault.edit(id, password = "pw2", note = "note", title = "Site")
            assertEquals(2, vault.entry(id).versions, "the second edit changed nothing")
            vault.edit(id, url = "https://example.com")
            val history = vault.reveal(id).versions
            assertEquals(listOf("pw1", "pw2", "pw2"), history.map { it.secret.password })
            assertEquals(listOf("", "", "https://example.com"), history.map { it.url })
            assertEquals(listOf("note", "note", "note"), history.map { it.secret.note })
        }
    }

    @Test
    fun importAddsUpdatesAndSkipsUnchanged() {
        Vault.create(storage, device).use { vault ->
            vault.addAll(listOf(
                NewEntry("GitHub", "pavel", "https://github.com", Secret("old"), importId = "bitwarden:1"),
                NewEntry("Bank", "p123", "https://bank.example", Secret("same")),
            ))
        }
        reopen().use { vault ->
            val before = device.confirmations
            val incoming = listOf(
                NewEntry("GitHub renamed", "pavel", "https://github.com", Secret("new"), importId = "bitwarden:1"),
                NewEntry("bank", "p123", "https://bank.example", Secret("same"), importId = "bitwarden:2"),
                NewEntry("Mail", "me", "", Secret("x"), importId = "bitwarden:3"),
            )
            val plan = vault.planImport(incoming)
            assertEquals(listOf(ImportAction.UPDATE, ImportAction.UPDATE, ImportAction.ADD), plan.items.map { it.action })

            vault.applyImport(plan)
            assertEquals(before, device.confirmations, "importing needs no confirmation")
            assertEquals(3, vault.entries.size)
            val github = vault.entries.single { it.importId == "bitwarden:1" }
            assertEquals(2, github.versions)
            assertEquals(listOf("old", "new"), vault.reveal(github.id).versions.map { it.secret.password })

            val again = vault.planImport(incoming)
            assertEquals(listOf(ImportAction.UNCHANGED, ImportAction.UNCHANGED, ImportAction.UNCHANGED), again.items.map { it.action })
            assertEquals("bitwarden:2", vault.entries.single { it.title == "bank" }.importId, "matched by name, then remembered")
        }
    }

    @Test
    fun importDoesNotMatchAmbiguousNames() {
        Vault.create(storage, device).use { vault ->
            vault.add("Same", "user", "", Secret("1"))
            vault.add("Same", "user", "", Secret("2"))
            val plan = vault.planImport(listOf(NewEntry("Same", "user", "", Secret("1"))))
            assertEquals(ImportAction.ADD, plan.items.single().action)
        }
    }

    @Test
    fun tellsWhetherThereIsASecretNoteWithoutConfirmation() {
        val (a, b) = Vault.create(storage, device).use {
            it.add("A", "", "", Secret("1", "note")).id to it.add("B", "", "", Secret("2")).id
        }
        reopen().use { vault ->
            val before = device.confirmations
            assertTrue(vault.hasSecretNote(a))
            assertFalse(vault.hasSecretNote(b))
            vault.edit(a, note = "")
            assertFalse(vault.hasSecretNote(a))
            assertEquals(before, device.confirmations)
        }
    }

    @Test
    fun editPasswordKeepsNote() {
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw", "note")).id }
        reopen().use { vault ->
            vault.edit(id, password = "new")
            assertEquals(Secret("new", "note"), vault.reveal(id).latest.secret)
        }
    }

    @Test
    fun aTotpKeyIsKeptSecretAndCanBeChangedOrRemoved() {
        val key = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        val id = Vault.create(storage, device).use { it.add("Site", "user", "", Secret("pw", "", key)).id }
        assertFalse(key in storage.blobs.values.joinToString { it.decodeToString() }, "sealed, not in the file")
        reopen().use { vault ->
            val before = device.confirmations
            assertTrue(vault.hasTotp(id))
            assertEquals(before, device.confirmations, "told without revealing")
            assertEquals(key, vault.reveal(id).latest.secret.totp)
            // Unchanged: no version. Other edits keep it.
            vault.edit(id, totp = " $key ")
            vault.edit(id, password = "new")
            assertEquals(2, vault.reveal(id).versions.size)
            assertEquals(Secret("new", "", key), vault.reveal(id).latest.secret)
            vault.edit(id, totp = "")
            assertFalse(vault.hasTotp(id))
            assertEquals("", vault.reveal(id).latest.secret.totp)
            assertEquals(key, vault.reveal(id).versions.first().secret.totp, "older versions keep theirs")
            assertFailsWith<IllegalArgumentException> { vault.edit(id, totp = "not a key") }
        }
        // An entry made without one.
        reopen().use { vault -> assertFalse(vault.hasTotp(vault.add("Other", "", "", Secret("pw")).id)) }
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
        assertFalse(storage.blobs.values.any { "personal" in it.decodeToString() })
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
    fun otherSeedIsRejectedWithoutConfirmation() {
        Vault.create(storage, device).close()
        val other = FakeDevice(seed = 2)
        val e = assertFailsWith<WrongDeviceException> { reopen(other) }
        assertEquals(0, other.confirmations, "the seed ID tells without asking")
        assertTrue("Trezor “Trezor 2”" in e.message!! && "Trezor “Trezor 1”" in e.message!!, e.message)
        assertEquals(listOf(DeviceHint("dev1", "Trezor 1")), e.known)
    }

    @Test
    fun seedIdDependsOnlyOnTheSeed() {
        assertEquals(Vault.seedId(FakeDevice(seed = 1)), Vault.seedId(FakeDevice(seed = 1, hint = DeviceHint("x", "Other"))))
        assertNotEquals(Vault.seedId(FakeDevice(seed = 1)), Vault.seedId(FakeDevice(seed = 2)))
        assertEquals(32, Vault.seedId(device).length)
        assertEquals(0, device.confirmations)
    }

    @Test
    fun olderVaultWithoutSeedIdLearnsIt() {
        Vault.create(storage, device).close()
        val file = json.decodeFromString(VaultHeader.serializer(), storage.header!!.decodeToString())
        val old = file.copy(slots = file.slots.map { it.copy(seed = null, devices = emptyList(), device = DeviceHint("dev1", "Trezor 1")) })
        storage.blobs[Vault.HEADER] = json.encodeToString(VaultHeader.serializer(), old).encodeToByteArray()
        assertEquals(emptyList(), Vault.info(storage).seeds)
        assertEquals(listOf(DeviceHint("dev1", "Trezor 1")), Vault.info(storage).devices, "the old single device is read")

        // Without a seed ID, a wrong Trezor can only be told by trying (one confirmation).
        val other = FakeDevice(seed = 2)
        assertFailsWith<VaultCryptoException> { reopen(other) }
        assertEquals(1, other.confirmations)

        reopen().close()
        assertEquals(listOf(Vault.seedId(device)), Vault.info(storage).seeds, "learned and written on open")
        assertFailsWith<WrongDeviceException> { reopen(other) }
        assertEquals(1, other.confirmations, "now told without asking")
    }

    @Test
    fun tamperedIdIsRejected() {
        Vault.create(storage, device).close()
        val file = json.decodeFromString(VaultHeader.serializer(), storage.header!!.decodeToString())
        storage.blobs[Vault.HEADER] = json.encodeToString(VaultHeader.serializer(), file.copy(id = "00" + file.id.drop(2))).encodeToByteArray()
        assertFailsWith<VaultCryptoException> { reopen() }
    }

    @Test
    fun headerTellsIdAndDeviceWithoutUnlocking() {
        val id = Vault.create(storage, device).use { it.id }
        assertEquals(32, id.length)
        assertEquals(
            VaultInfo(id, Vault.VERSION, listOf(DeviceHint("dev1", "Trezor 1")), seeds = listOf(Vault.seedId(device))),
            Vault.info(storage),
        )
        assertEquals(0, device.confirmations)
        assertEquals(id, reopen().use { it.id }, "the ID is permanent")
    }

    @Test
    fun anotherTrezorWithTheSameSeedOpensTheVaultAndIsRemembered() {
        // Same seed on another Trezor (a restored backup) with its own label.
        val other = FakeDevice(seed = 1, hint = DeviceHint("dev9", "Backup"))
        Vault.create(storage, device).use { it.add("A", "", "", Secret("1")) }
        reopen(other).use { vault ->
            assertEquals(listOf(DeviceHint("dev1", "Trezor 1"), DeviceHint("dev9", "Backup")), vault.devices)
            vault.add("B", "", "", Secret("2"))
        }
        assertEquals(listOf(DeviceHint("dev1", "Trezor 1"), DeviceHint("dev9", "Backup")), Vault.info(storage).devices)

        // A renamed Trezor updates its label; the most recent one is listed last.
        reopen(FakeDevice(seed = 1, hint = DeviceHint("dev1", "Renamed"))).close()
        assertEquals(listOf(DeviceHint("dev9", "Backup"), DeviceHint("dev1", "Renamed")), Vault.info(storage).devices)
        rewriteContent { content ->
            assertEquals(listOf("dev1", "dev9"), content.entries.map { it.current.author })
            content
        }
    }

    @Test
    fun labelIsReadableBeforeUnlockingAndCanBeChanged() {
        Vault.create(storage, device, label = " Personal ").use { assertEquals("Personal", it.label) }
        assertEquals("Personal", Vault.info(storage).label)
        val before = device.confirmations
        reopen().use { vault ->
            vault.add("A", "", "", Secret("1"))
            vault.rename("Family")
            assertEquals(before + 1, device.confirmations, "renaming needs no confirmation")
        }
        assertEquals("Family", Vault.info(storage).label)
        reopen().use { assertEquals(listOf("A"), it.entries.map { e -> e.title }) }
    }

    @Test
    fun unknownKeyTypesAreRefused() {
        val id = Vault.create(storage, device).use { it.add("A", "", "", Secret("1")).id }
        rewriteContent { c -> c.copy(entries = c.entries.map { it.copy(key = it.key.copy(type = "future")) }) }
        reopen().use { vault ->
            val e = assertFailsWith<VaultException> { vault.reveal(id) }
            assertTrue("future" in e.message!!)
        }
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
            VaultContent(listOf(x.copy(versions = y.versions), y.copy(versions = x.versions)), label = content.label, labelAt = content.labelAt)
        }
        reopen().use { vault ->
            assertFailsWith<VaultCryptoException> { vault.reveal(a) }
            assertFailsWith<VaultCryptoException> { vault.reveal(b) }
        }
    }

    @Test
    fun swappedKeysAreRejected() {
        val (a, _) = Vault.create(storage, device).use {
            it.add("Same", "user", "", Secret("1")).id to it.add("Same", "user", "", Secret("2")).id
        }
        rewriteContent { content ->
            val (x, y) = content.entries
            VaultContent(listOf(x.copy(key = y.key), y), label = content.label, labelAt = content.labelAt)
        }
        reopen().use { vault -> assertFailsWith<VaultCryptoException> { vault.reveal(a) } }
    }

    @Test
    fun earlierFormatsAreRefusedWithAnExplanation() {
        Vault.create(storage, device).close()
        val current = storage.header!!.decodeToString()
        for (old in 1..3) {
            storage.blobs[Vault.HEADER] = current.replace("\"version\": 4", "\"version\": $old").encodeToByteArray()
            val e = assertFailsWith<VaultException> { reopen() }
            assertTrue("format $old" in e.message!! && "Create a new vault" in e.message!!, e.message)
        }
    }

    /**
     * Decrypts every record, merges them, transforms the result and writes it back as the only
     * snapshot, as an attacker with the vault key could.
     */
    private fun rewriteContent(transform: (VaultContent) -> VaultContent) {
        val header = json.decodeFromString(VaultHeader.serializer(), storage.header!!.decodeToString())
        val slot = header.slots.single().key
        val key = device.cipherKeyValue(Vault.KEY_PATH, slot.label, slot.value.hexToByteArray(), false, false, true)
        val records = storage.blobs.keys.filter { it != Vault.HEADER }
        val content = records.map { readRecord(key, header.id, it, storage.blobs.getValue(it)) }.reduce { a, b -> a.merge(b) }
        records.forEach { storage.blobs.remove(it) }
        val name = "${Vault.SNAPSHOTS}/000000000000-forged${Vault.SNAPSHOT_SUFFIX}"
        storage.blobs[name] = writeRecord(key, header.id, name, transform(content))
    }

    @Test
    fun filesAreListedRenamedAndRemoved() {
        val key = ByteArray(32)
        val id = Vault.create(storage, device).use { vault ->
            val before = device.confirmations
            val file = vault.addFile("passport.pdf", 1234, "scan") { _, k -> k.copyInto(key) }
            assertEquals(before, device.confirmations, "adding a file needs no confirmation")
            file.id
        }
        reopen().use { vault ->
            assertEquals(listOf(FileEntry(id, "passport.pdf", 1234, "scan", vault.file(id).added)), vault.files)
            val before = device.confirmations
            assertContentEquals(key, vault.openFile(id) { it.copyOf() }, "the same key comes back")
            assertEquals(before + 1, device.confirmations)
            assertEquals("Decrypt passport.pdf?", device.asked.last())

            vault.editFile(id, publicNote = "new note")
            assertEquals(before + 1, device.confirmations, "a note change needs no confirmation")
            vault.editFile(id, name = "id.pdf")
            assertEquals(before + 2, device.confirmations, "renaming re-wraps the key")
        }
        reopen().use { vault ->
            assertEquals("id.pdf", vault.file(id).name)
            assertContentEquals(key, vault.openFile(id) { it.copyOf() })
            assertEquals("Decrypt id.pdf?", device.asked.last())
            vault.removeFile(id)
            assertTrue(vault.files.isEmpty())
        }
        assertFalse(storage.blobs.values.any { "passport" in it.decodeToString() }, "file names are encrypted too")
    }

    @Test
    fun filesCanBeAttachedToAnEntry() {
        val (entryId, fileId) = Vault.create(storage, device).use { vault ->
            val entry = vault.add("Prod API", "svc", "", Secret("pw"))
            vault.addFile("loose.txt", 1) { _, _ -> }
            val before = device.confirmations
            val file = vault.addFile("api.key", 10, entryId = entry.id) { _, _ -> }
            assertEquals(before, device.confirmations, "attaching needs no confirmation")
            val touched = vault.entry(entry.id)
            assertTrue(touched.modified > entry.modified, "attaching changes the entry")
            assertEquals(1, touched.versions, "without a new version")
            assertEquals(touched.modified, vault.entries.single { it.id == entry.id }.modified)
            assertFailsWith<EntryNotFoundException> { vault.addFile("x", 1, entryId = "nope") { _, _ -> } }
            entry.id to file.id
        }
        reopen().use { vault ->
            assertEquals(listOf(fileId), vault.attachedFiles(entryId).map { it.id })
            assertEquals(2, vault.files.size, "an attached file is a file like the others")
            val was = vault.entry(entryId).modified
            vault.editFile(fileId, publicNote = "prod")
            assertEquals(entryId, vault.file(fileId).entryId, "editing keeps the link")
            assertTrue(vault.entry(entryId).modified > was, "so does editing its file")
        }
    }

    @Test
    fun failedFileEncryptionLeavesTheVaultUnchanged() {
        Vault.create(storage, device).use { vault ->
            assertFailsWith<IllegalStateException> { vault.addFile("a", 1) { _, _ -> error("disk full") } }
            assertTrue(vault.files.isEmpty())
        }
        reopen().use { assertTrue(it.files.isEmpty()) }
    }

    @Test
    fun unprotectedEntriesRevealWithoutConfirmationAndTheirNoteIsSearchable() {
        val id = Vault.create(storage, device).use {
            it.add("Forum", "pavel", "", Secret("pw", "recovery words", "JBSWY3DPEHPK3PXP"), protected = false).id
        }
        assertFalse(storage.blobs.values.any { "recovery" in it.decodeToString() || "pw" == it.decodeToString() }, "still encrypted by the vault")
        reopen().use { vault ->
            val before = device.confirmations
            val entry = vault.entry(id)
            assertFalse(entry.protected)
            assertEquals("recovery words", entry.openNote)
            assertEquals(listOf(id), vault.search(EntryQuery.parse("note:recovery")).map { it.id })
            assertEquals(listOf(id), vault.search(EntryQuery.parse("words")).map { it.id })
            vault.reveal(id).use { r ->
                assertEquals(Secret("pw", "recovery words", "JBSWY3DPEHPK3PXP"), r.latest.secret)
                assertFalse(r.latest.protected)
                assertEquals(0, r.protectedLeftOut)
            }
            assertTrue(vault.hasSecretNote(id))
            assertTrue(vault.hasTotp(id))
            assertEquals(before, device.confirmations, "nothing to confirm")
        }
    }

    @Test
    fun protectedEntriesKeepTheirNoteOutOfTheSearch() {
        Vault.create(storage, device).use { vault ->
            val entry = vault.add("Bank", "pavel", "", Secret("pw", "recovery words"))
            assertTrue(entry.protected)
            assertEquals("", entry.openNote)
            assertTrue(vault.search(EntryQuery.parse("recovery")).isEmpty())
        }
    }

    @Test
    fun theDefaultProtectionIsAVaultSetting() {
        Vault.create(storage, device).use { vault ->
            assertTrue(vault.protectNew, "protected unless set otherwise")
            vault.setProtectNew(false)
            assertFalse(vault.add("A", "", "", Secret("pw")).protected)
            assertTrue(vault.add("B", "", "", Secret("pw"), protected = true).protected)
        }
        val other = storage.copy()
        reopen().use { vault ->
            assertFalse(vault.protectNew, "kept in the vault")
            val plan = vault.planImport(listOf(NewEntry("Imported", "", "", Secret("pw"))))
            vault.applyImport(plan)
            assertFalse(vault.entries.single { it.title == "Imported" }.protected, "imports follow the setting")
        }
        // Set on two computers: the later wins on both.
        Vault.open(other, device).use { it.setProtectNew(true) }
        storage.exchange(other)
        reopen().use { assertTrue(it.protectNew) }
        Vault.open(other, device).use { assertTrue(it.protectNew) }
    }

    @Test
    fun unprotectingNeedsTheRevealAndKeepsOlderVersionsSealed() {
        val id = Vault.create(storage, device).use { it.add("Shop", "pavel", "", Secret("old", "n")).id }
        reopen().use { vault ->
            assertFailsWith<IllegalStateException> { vault.edit(id, protected = false) }
            vault.reveal(id).use { revealed -> vault.edit(id, password = "new", protected = false, revealed = revealed) }
            val entry = vault.entry(id)
            assertFalse(entry.protected)
            assertEquals("n", entry.openNote, "the secrets not changed came from the reveal")

            val before = device.confirmations
            vault.reveal(id, all = false).use { r ->
                assertEquals(listOf("new"), r.versions.map { it.secret.password })
                assertEquals(1, r.protectedLeftOut)
            }
            assertEquals(before, device.confirmations, "only the unprotected version: no confirmation")
            vault.reveal(id).use { r -> assertEquals(listOf("old", "new"), r.versions.map { it.secret.password }) }
            assertEquals(before + 1, device.confirmations, "the whole history confirms once")
        }
    }

    @Test
    fun protectingNeedsNoConfirmationAndThenRevealingDoes() {
        val id = Vault.create(storage, device).use { it.add("Shop", "pavel", "", Secret("pw", "n", "JBSWY3DPEHPK3PXP"), protected = false).id }
        reopen().use { vault ->
            val before = device.confirmations
            vault.edit(id, protected = true)
            assertEquals(before, device.confirmations, "sealing needs only the public key")
            assertTrue(vault.entry(id).protected)
            assertEquals("", vault.entry(id).openNote)
            vault.reveal(id).use { r -> assertEquals(Secret("pw", "n", "JBSWY3DPEHPK3PXP"), r.latest.secret) }
            assertEquals(before + 1, device.confirmations)
            assertEquals(vault.entry(id).versions, vault.edit(id, protected = true).versions, "no change, no version")
        }
    }

    @Test
    fun editingAnUnprotectedEntryKeepsItUnprotected() {
        val id = Vault.create(storage, device).use { it.add("Shop", "pavel", "", Secret("pw", "n"), protected = false).id }
        reopen().use { vault ->
            vault.edit(id, note = "changed")
            vault.edit(id, title = "Shop 2")
            val entry = vault.entry(id)
            assertFalse(entry.protected)
            assertEquals(3, entry.versions)
            assertEquals("changed", entry.openNote)
            vault.edit(id, password = "pw")
            assertEquals(3, vault.entry(id).versions, "the same password: nothing changed")
        }
    }

    @Test
    fun revealingRecordsTheReadTimeOncePerInterval() {
        val (protectedId, openId) = Vault.create(storage, device).use {
            it.add("Bank", "pavel", "", Secret("pw")).id to it.add("Forum", "pavel", "", Secret("pw"), protected = false).id
        }
        reopen().use { vault ->
            assertEquals(0, vault.entry(protectedId).readAt, "not read yet")
            val writes = storage.writes
            val start = currentTimeMillis()
            vault.reveal(protectedId).close()
            vault.reveal(openId).close()
            assertTrue(vault.entry(protectedId).readAt >= start)
            assertTrue(vault.entry(openId).readAt >= start, "unprotected entries too")
            assertEquals(writes + 2, storage.writes, "one record per read")
            vault.reveal(protectedId).close()
            vault.reveal(openId).close()
            assertEquals(writes + 2, storage.writes, "read again soon after: nothing more written")
        }
        reopen().use { assertTrue(it.entry(protectedId).readAt > 0, "kept in the vault") }
    }

    @Test
    fun theLatestReadWinsAcrossCopies() {
        val id = Vault.create(storage, device).use { it.add("Bank", "pavel", "", Secret("pw")).id }
        val other = storage.copy()
        val first = reopen().use { vault -> vault.reveal(id).close(); vault.entry(id).readAt }
        val second = Vault.open(other, device).use { vault -> vault.reveal(id).close(); vault.entry(id).readAt }
        storage.exchange(other)
        reopen().use { assertEquals(maxOf(first, second), it.entry(id).readAt) }
        Vault.open(other, device).use { assertEquals(maxOf(first, second), it.entry(id).readAt) }
    }

    @Test
    fun aRenamedEntrysRevealRewrapsTheKeyAndRecordsTheReadInOneRecord() {
        val id = Vault.create(storage, device).use { it.add("Old", "user", "", Secret("pw")).id }
        reopen().use { vault ->
            vault.edit(id, title = "New")
            val writes = storage.writes
            vault.reveal(id).close()
            assertEquals(writes + 1, storage.writes)
            assertTrue(vault.entry(id).readAt > 0)
        }
        reopen().use { vault ->
            vault.reveal(id).close()
            assertEquals("Unlock New for user?", device.asked.last(), "re-wrapped under the new name")
        }
    }

    private val cardFields = mapOf(ItemFields.BRAND to "VISA", ItemFields.HOLDER to "PAVEL N", ItemFields.EXPIRY to "08/29", ItemFields.LAST4 to "1111")
    private val cardSecrets = mapOf(ItemFields.NUMBER to "4111111111111111", ItemFields.CVV to "123", ItemFields.PIN to "0000")

    @Test
    fun cardsKeepTheirFieldsPublicOrSealed() {
        val id = Vault.create(storage, device).use {
            it.add("Bank card", "", "", Secret("", "call 0800", fields = cardSecrets), kind = ItemKind.CARD, fields = cardFields).id
        }
        assertFalse(storage.blobs.values.any { "4111111111111111" in it.decodeToString() }, "encrypted")
        reopen().use { vault ->
            val entry = vault.entry(id)
            assertEquals(ItemKind.CARD, entry.kind)
            assertEquals(cardFields, entry.fields, "readable once the vault is open")
            val before = device.confirmations
            vault.reveal(id).use { r ->
                assertEquals(cardSecrets, r.latest.secret.fields)
                assertEquals("call 0800", r.latest.secret.note)
                assertEquals(cardFields, r.latest.fields)
            }
            assertEquals(before + 1, device.confirmations, "sealed like a password")
        }
        // The sealed fields themselves aren't in the records' clear JSON either.
        reopen().use { vault -> assertTrue(vault.currentContent.entries.single().current.secretFields != null) }
    }

    @Test
    fun editingFieldsAddsAVersionOnlyWhenTheyChange() {
        val id = Vault.create(storage, device).use {
            it.add("Bank card", "", "", Secret("", fields = cardSecrets), kind = ItemKind.CARD, fields = cardFields).id
        }
        reopen().use { vault ->
            vault.edit(id, fields = cardFields, secretFields = cardSecrets)
            assertEquals(1, vault.entry(id).versions, "the same fields: nothing changed")
            vault.edit(id, secretFields = cardSecrets + (ItemFields.PIN to "1234"))
            vault.edit(id, fields = cardFields + (ItemFields.EXPIRY to "09/31"))
            val entry = vault.entry(id)
            assertEquals(3, entry.versions)
            assertEquals("09/31", entry.fields[ItemFields.EXPIRY])
            vault.reveal(id).use { r ->
                assertEquals(listOf("0000", "1234", "1234"), r.versions.map { it.secret.fields[ItemFields.PIN] })
                assertEquals(ItemKind.CARD, vault.entry(id).kind, "the kind stays")
            }
        }
    }

    @Test
    fun unprotectedSeedsAndProtectingThemAgain() {
        val words = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        val fields = mapOf(ItemFields.SCHEME to "bip39", ItemFields.WORDS to "12")
        val id = Vault.create(storage, device).use {
            it.add("Backup Trezor", "", "", Secret("", fields = mapOf(ItemFields.MNEMONIC to words)), protected = false,
                kind = ItemKind.SEED, fields = fields).id
        }
        reopen().use { vault ->
            val before = device.confirmations
            assertEquals(words, vault.reveal(id).use { it.latest.secret.fields[ItemFields.MNEMONIC] })
            assertEquals(before, device.confirmations)
            vault.edit(id, protected = true)
            assertEquals(words, vault.reveal(id).use { it.latest.secret.fields[ItemFields.MNEMONIC] }, "the fields went along")
            assertEquals(before + 1, device.confirmations)
            assertEquals(fields, vault.entry(id).fields)
        }
    }

    @Test
    fun filesAreNotAddedAsEntries() {
        Vault.create(storage, device).use { vault ->
            assertFailsWith<IllegalArgumentException> { vault.add("x", "", "", Secret(""), kind = ItemKind.FILE) }
        }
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
