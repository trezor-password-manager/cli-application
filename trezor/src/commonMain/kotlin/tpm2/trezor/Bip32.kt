package tpm2.trezor

private const val HARDENED = 0x80000000.toInt()

/** Parses a BIP-32 path like `m/10016'/0` into the device's uint32 representation. */
fun parseBip32Path(path: String): List<Int> {
    val parts = path.trim().split('/')
    require(parts.firstOrNull()?.lowercase() == "m") { "BIP-32 path must start with 'm': $path" }
    return parts.drop(1).map { part ->
        val hardened = part.endsWith("'") || part.endsWith("h", ignoreCase = true)
        val index = part.trimEnd('\'', 'h', 'H').toUIntOrNull()
            ?: throw IllegalArgumentException("Invalid BIP-32 path component '$part' in $path")
        require(index < 0x80000000u) { "BIP-32 index out of range in $path" }
        if (hardened) index.toInt() or HARDENED else index.toInt()
    }
}
