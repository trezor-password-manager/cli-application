package tpm2.vault

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Streaming encryption of file contents with AES-256-GCM in 64 KiB chunks (the STREAM construction):
 * every chunk has its own nonce made of a random prefix, the chunk number and a "last chunk" flag, so
 * chunks can't be reordered, dropped or truncated without detection. The file ID is passed as
 * associated data, so encrypted contents can't be swapped between files.
 *
 * Layout: `"TPM2F001"` (8 bytes), nonce prefix (7 bytes), then the chunks, each ciphertext + 16-byte tag.
 */
object FileCipher {
    private val MAGIC = "TPM2F001".encodeToByteArray()
    private const val PREFIX_SIZE = 7
    internal const val CHUNK_SIZE = 64 * 1024
    private const val TAG_SIZE = 16

    /** Encrypts [input] to [output]; [progress] gets the number of plaintext bytes done so far. */
    fun encrypt(input: InputStream, output: OutputStream, key: ByteArray, id: String, progress: (Long) -> Unit = {}) {
        val prefix = secureRandomBytes(PREFIX_SIZE)
        output.write(MAGIC)
        output.write(prefix)
        val aad = aad(id)
        var current = input.readNBytes(CHUNK_SIZE)
        var index = 0
        var done = 0L
        while (true) {
            val next = if (current.size < CHUNK_SIZE) ByteArray(0) else input.readNBytes(CHUNK_SIZE)
            val last = next.isEmpty()
            output.write(aesGcmEncrypt(key, nonce(prefix, index, last), current, aad))
            done += current.size
            progress(done)
            current.fill(0)
            if (last) break
            current = next
            index++
        }
    }

    /**
     * Decrypts [input] to [output]; [progress] gets the number of plaintext bytes done so far.
     *
     * @throws VaultCryptoException if the key or ID is wrong, or the content was modified or cut short
     */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray, id: String, progress: (Long) -> Unit = {}) {
        val header = input.readNBytes(MAGIC.size + PREFIX_SIZE)
        if (header.size < MAGIC.size + PREFIX_SIZE || !header.copyOf(MAGIC.size).contentEquals(MAGIC)) {
            throw VaultCryptoException("Not an encrypted tpm2 file")
        }
        val prefix = header.copyOfRange(MAGIC.size, header.size)
        val aad = aad(id)
        var current = input.readNBytes(CHUNK_SIZE + TAG_SIZE)
        var index = 0
        var done = 0L
        while (true) {
            if (current.size < TAG_SIZE) throw VaultCryptoException("The encrypted file is cut short", EOFException())
            val next = if (current.size < CHUNK_SIZE + TAG_SIZE) ByteArray(0) else input.readNBytes(CHUNK_SIZE + TAG_SIZE)
            val last = next.isEmpty()
            val plain = aesGcmDecrypt(key, nonce(prefix, index, last), current, aad)
            output.write(plain)
            done += plain.size
            progress(done)
            plain.fill(0)
            if (last) break
            current = next
            index++
        }
    }

    private fun nonce(prefix: ByteArray, index: Int, last: Boolean) = ByteArray(IV_SIZE).also {
        prefix.copyInto(it)
        it[7] = (index ushr 24).toByte()
        it[8] = (index ushr 16).toByte()
        it[9] = (index ushr 8).toByte()
        it[10] = index.toByte()
        it[11] = if (last) 1 else 0
    }

    private fun aad(id: String) = "tpm2-file:$id".encodeToByteArray()
}
