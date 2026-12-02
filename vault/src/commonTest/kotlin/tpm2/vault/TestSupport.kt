package tpm2.vault

import kotlinx.serialization.json.Json

/**
 * Stands in for a Trezor: an invertible, deterministic transform keyed by "seed", path, label
 * and ask flags, like CipherKeyValue. Counts the operations that would need a confirmation.
 */
internal class FakeDevice(private val seed: Int = 1, private val hint: DeviceHint? = DeviceHint("dev$seed", "Trezor $seed")) : DeviceCipher {
    var confirmations = 0
    val asked = mutableListOf<String>()

    override fun cipherKeyValue(
        path: String, label: String, value: ByteArray,
        encrypt: Boolean, askOnEncrypt: Boolean, askOnDecrypt: Boolean,
    ): ByteArray {
        if (if (encrypt) askOnEncrypt else askOnDecrypt) {
            confirmations++
            asked += label
        }
        val pad = "$seed|$path|$label|$askOnEncrypt|$askOnDecrypt".hashCode()
        return ByteArray(value.size) { i -> (value[i].toInt() xor (pad shr (i % 4 * 8)) xor i * 31).toByte() }
    }

    override fun deviceHint() = hint
}

internal class MemoryStorage : VaultStorage {
    val blobs = linkedMapOf<String, ByteArray>()
    var writes = 0

    override fun read(name: String) = blobs[name]
    override fun write(name: String, data: ByteArray) {
        writes++
        blobs[name] = data
    }
    override fun delete(name: String) {
        blobs.remove(name)
    }
    override fun list(dir: String) =
        blobs.keys.filter { it.startsWith("$dir/") }.map { it.removePrefix("$dir/") }.filter { '/' !in it }.sorted()

    /** A copy, e.g. to stand for the vault on another computer. */
    fun copy() = MemoryStorage().also { it.blobs.putAll(blobs) }

    /** Copies over the blobs [other] has and this lacks (what syncing does), both ways. */
    fun exchange(other: MemoryStorage) {
        for ((name, data) in other.blobs) if (name !in blobs) blobs[name] = data
        for ((name, data) in blobs) if (name !in other.blobs) other.blobs[name] = data
    }

    val header: ByteArray? get() = blobs[Vault.HEADER]
}

/** A vault as format 2 wrote it, made by hand with the format 2 key derivations. */
internal fun formatTwoVault(device: DeviceCipher): ByteArray {
    val json = Json { prettyPrint = true }
    val nonce = ByteArray(32) { it.toByte() }
    val vaultKey = device.cipherKeyValue(Vault.KEY_PATH, Vault.VAULT_LABEL, nonce, true, true, true)
    val fpKey = device.cipherKeyValue(Vault.KEY_PATH, Vault.FINGERPRINT_LABEL, sha256(nonce + "fingerprint".encodeToByteArray()), true, false, true)
    fun fp(id: String, part: String, value: String) =
        hmacSha256(fpKey, "$id\u0000$part\u0000$value".encodeToByteArray()).copyOf(16).toHexString()
    val id = "ab".repeat(16)
    val privateKey = ByteArray(32) { (it + 7).toByte() }
    val publicKey = SealedBox.publicKey(privateKey)
    val label = "Unlock GitHub for pavel?"
    val wrapped = device.cipherKeyValue(Vault.KEY_PATH, label, privateKey, true, false, true).toHexString()
    fun seal(part: String, value: String) =
        json.encodeToString(SealedValue.serializer(), SealedBox.seal(publicKey, value.encodeToByteArray(), "tpm2-entry:$id:$part".encodeToByteArray()))
    val content = """{"entries":[{"id":"$id","created":1,"keyLabel":"$label","wrappedKey":"$wrapped",
        "publicKey":"${publicKey.toHexString()}","versions":[{"title":"GitHub","username":"pavel","modified":1,
        "password":${seal("password", "s3cret")},"note":${seal("note", "note")},
        "passwordFingerprint":"${fp(id, "password", "s3cret")}","noteFingerprint":"${fp(id, "note", "note")}"}]}],
        "files":[{"id":"cd","name":"old.pdf","size":3,"added":1,"keyLabel":"Decrypt old.pdf?","wrappedKey":"00"}]}"""
    val iv = secureRandomBytes(IV_SIZE)
    val b64 = kotlin.io.encoding.Base64
    val data = aesGcmEncrypt(vaultKey, iv, content.encodeToByteArray(), "${Vault.FORMAT}:2:${nonce.toHexString()}".encodeToByteArray())
    return json.encodeToString(LegacyVaultFile.serializer(), LegacyVaultFile(Vault.FORMAT, 2, nonce.toHexString(), b64.encode(iv), b64.encode(data)))
        .encodeToByteArray()
}


private val recordJson = Json { ignoreUnknownKeys = true }
private val RECORD_MAGIC = byteArrayOf('t'.code.toByte(), '2'.code.toByte(), 'r'.code.toByte(), 1)

/** Decrypts a record as the vault does. */
internal fun readRecord(key: ByteArray, vaultId: String, name: String, bytes: ByteArray): VaultContent {
    val iv = bytes.copyOfRange(4, 4 + IV_SIZE)
    val aad = "${Vault.FORMAT}:${Vault.VERSION}:$vaultId:$name".encodeToByteArray()
    return recordJson.decodeFromString(VaultContent.serializer(), aesGcmDecrypt(key, iv, bytes.copyOfRange(4 + IV_SIZE, bytes.size), aad).decodeToString())
}

/** Encrypts a record as the vault does. */
internal fun writeRecord(key: ByteArray, vaultId: String, name: String, content: VaultContent): ByteArray {
    val iv = secureRandomBytes(IV_SIZE)
    val aad = "${Vault.FORMAT}:${Vault.VERSION}:$vaultId:$name".encodeToByteArray()
    return RECORD_MAGIC + iv + aesGcmEncrypt(key, iv, recordJson.encodeToString(VaultContent.serializer(), content).encodeToByteArray(), aad)
}

/**
 * A vault as format 3 wrote it (one file, versions without IDs), made by hand with the format 3
 * key derivations: one entry with two versions and one file.
 */
internal fun formatThreeVault(device: DeviceCipher, label: String = "Old"): ByteArray {
    val json = Json { prettyPrint = true }
    val vaultKey = ByteArray(32) { (it * 3).toByte() }
    val fpKey = ByteArray(32) { (it * 5).toByte() }
    fun wrap(key: ByteArray, label: String, ask: Boolean) =
        WrappedKey(if (ask) "trezor-ckv" else "trezor-ckv-silent", label, device.cipherKeyValue(Vault.KEY_PATH, label, key, true, false, ask).toHexString())
    fun fp(id: String, part: String, value: String) =
        hmacSha256(fpKey, "$id\u0000$part\u0000$value".encodeToByteArray()).copyOf(16).toHexString()
    val id = "ab".repeat(16)
    val privateKey = ByteArray(32) { (it + 7).toByte() }
    val publicKey = SealedBox.publicKey(privateKey)
    fun seal(part: String, value: String) = SealedBox.seal(publicKey, value.encodeToByteArray(), "tpm2-entry:$id:$part".encodeToByteArray())
    fun version(title: String, password: String, modified: Long) = StoredVersion(
        title = title, username = "pavel", modified = modified,
        password = seal("password", password), note = seal("note", ""),
        passwordFingerprint = fp(id, "password", password), noteFingerprint = fp(id, "note", ""),
    )
    val content = VaultContent(
        entries = listOf(
            StoredEntry(
                id = id, created = 1, key = wrap(privateKey, "Unlock GitHub for pavel?", true), publicKey = publicKey.toHexString(),
                versions = listOf(version("GitHub", "old", 1), version("GitHub", "s3cret", 2)),
            ),
        ),
        files = listOf(StoredFile("cd", "old.pdf", 3, "", 1, wrap(ByteArray(32), "Decrypt old.pdf?", true))),
    )
    val vaultId = "12".repeat(16)
    val slot = KeySlot(wrap(vaultKey, Vault.VAULT_LABEL, true), wrap(fpKey, Vault.FINGERPRINT_LABEL, false), Vault.seedId(device), listOfNotNull(device.deviceHint()))
    val iv = secureRandomBytes(IV_SIZE)
    val b64 = kotlin.io.encoding.Base64
    val data = aesGcmEncrypt(vaultKey, iv, json.encodeToString(VaultContent.serializer(), content).encodeToByteArray(), "${Vault.FORMAT}:3:$vaultId".encodeToByteArray())
    return json.encodeToString(FormatThreeFile.serializer(), FormatThreeFile(Vault.FORMAT, 3, vaultId, label, listOf(slot), b64.encode(iv), b64.encode(data)))
        .encodeToByteArray()
}
