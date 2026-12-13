package tpm2.app

import tpm2.vault.Vault
import tpm2.vault.VaultFolder
import tpm2.vault.deleteFile

/** The open vault's encrypted files in its folder, on the desktop. */
class FolderFiles(private val vault: Vault, private val folder: VaultFolder) : ItemFiles {
    override fun delete(id: String) = vault.deleteFile(folder, id)
}
