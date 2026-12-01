package tpm2.vault

/** Random passwords from a cryptographically secure source. */
object PasswordGenerator {
    /**
     * A password of `settings.length` characters with at least one character of each enabled class.
     *
     * @throws IllegalArgumentException if [settings] are invalid
     */
    fun generate(settings: GeneratorSettings): String = generate(settings, ::secureRandomInt)

    internal fun generate(settings: GeneratorSettings, randomInt: (bound: Int) -> Int): String {
        settings.validate()
        val classes = settings.classes
        val all = classes.joinToString("")
        val chars = CharArray(settings.length) { all[randomInt(all.length)] }
        // Make sure every class is present: put one of each at distinct random positions.
        val positions = chars.indices.toMutableList()
        for (set in classes) {
            val position = positions.removeAt(randomInt(positions.size))
            chars[position] = set[randomInt(set.length)]
        }
        return chars.concatToString().also { chars.fill(' ') }
    }
}

/** A uniformly distributed random number in `0 until bound`. */
internal fun secureRandomInt(bound: Int): Int {
    require(bound > 0)
    // Rejection sampling avoids the modulo bias.
    val limit = (1L shl 32) - (1L shl 32) % bound
    while (true) {
        val bytes = secureRandomBytes(4)
        val value = bytes.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFF) }
        if (value < limit) return (value % bound).toInt()
    }
}
