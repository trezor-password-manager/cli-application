package tpm2.vault

open class VaultException(message: String, cause: Throwable? = null) : Exception(message, cause)

class VaultNotFoundException : VaultException("The vault does not exist yet")

class VaultExistsException : VaultException("A vault already exists")

class EntryNotFoundException(id: String) : VaultException("No entry with ID $id")

/** Decryption failed: a different Trezor (seed or passphrase) or a corrupted or tampered file. */
open class VaultCryptoException(message: String, cause: Throwable? = null) : VaultException(message, cause)

/**
 * The connected Trezor (its seed, or the passphrase in use) doesn't open the vault; told without
 * asking for a confirmation. [known] are the Trezors that opened it before.
 */
class WrongDeviceException(message: String, val known: List<DeviceHint> = emptyList()) : VaultCryptoException(message)

/** A format 2 vault, which [Vault.migrate] converts; [Vault.open] doesn't open it as it is. */
class LegacyVaultException : VaultException("This vault uses the previous format (2) and has to be converted first")
