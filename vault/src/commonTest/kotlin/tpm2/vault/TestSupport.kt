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

