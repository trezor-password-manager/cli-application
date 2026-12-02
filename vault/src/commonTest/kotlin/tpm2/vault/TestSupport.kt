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

internal class MemoryStorage(var data: ByteArray? = null) : VaultStorage {
    override fun read() = data
    override fun write(data: ByteArray) { this.data = data }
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

