package tpm2.vault

/**
 * The hardware key operation the vault is built on: Trezor's CipherKeyValue (SLIP-0011).
 * Deterministic AES with a key derived from the device seed, [path] and [label]; the ask flags are
 * part of the derivation. [value] length is a multiple of 16 and the result has the same length.
 */
interface DeviceCipher {
    fun cipherKeyValue(
        path: String,
        label: String,
        value: ByteArray,
        encrypt: Boolean,
        askOnEncrypt: Boolean,
        askOnDecrypt: Boolean,
    ): ByteArray

    /** The device in use, recorded as a hint in the vault and with changes; `null` if unknown. */
    fun deviceHint(): DeviceHint? = null
}
