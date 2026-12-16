package tpm2.app

internal actual fun publicSuffixList(): String =
    PublicSuffixes::class.java.getResourceAsStream("/tpm2/app/public_suffix_list.dat")?.use { it.readBytes().decodeToString() }
        ?: error("public_suffix_list.dat is missing from the build")
