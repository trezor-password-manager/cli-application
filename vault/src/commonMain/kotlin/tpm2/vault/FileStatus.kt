package tpm2.vault

/** How the file where it was imported from compares with the vault's content. */
enum class FileStatus(val text: String) {
    /** Where it came from (or its checksum) isn't known: imported before they were kept. */
    UNKNOWN("not known"),
    SAME("same as in the vault"),
    /** It changed there since imported, or the vault's was edited since. */
    CHANGED("differs from the vault"),
    MISSING("missing"),
}
