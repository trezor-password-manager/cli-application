package tpm2.app

/**
 * The Public Suffix List (publicsuffix.org): where on a host the part anyone can register ends.
 * github.io, co.uk and com are public suffixes, so example.github.io and example.co.uk are each
 * someone's own site, while accounts.facebook.com and www.facebook.com are both facebook.com's.
 * The list ships with tpm2 ([publicSuffixList]); update it from
 * https://publicsuffix.org/list/public_suffix_list.dat now and then.
 */
class PublicSuffixes(list: String) {
    private val rules = HashSet<String>()
    private val wildcards = HashSet<String>() // "*.ck" as "ck"
    private val exceptions = HashSet<String>() // "!www.ck" as "www.ck"

    init {
        for (raw in list.lineSequence()) {
            val line = raw.substringBefore("//").trim().substringBefore(' ').lowercase()
            when {
                line.isEmpty() -> {}
                line.startsWith("!") -> exceptions += line.substring(1)
                line.startsWith("*.") -> wildcards += line.substring(2)
                else -> rules += line
            }
        }
    }

    /**
     * The registrable domain of [host] (lower case, no "www." needed): its public suffix and one
     * label more, e.g. facebook.com for accountscenter.facebook.com. `null` for a public suffix
     * itself, an IP address or a host without a dot.
     */
    fun registrable(host: String): String? {
        val h = host.lowercase().trimEnd('.')
        if (h.isEmpty() || '.' !in h || ':' in h || h.startsWith("[") || h.all { it.isDigit() || it == '.' }) return null
        val labels = h.split('.')
        if (labels.any { it.isEmpty() }) return null
        // The longest rule that matches gives the suffix; an exception rule wins and ends one label shorter.
        var suffixStart = labels.size - 1 // the default rule "*": the last label
        for (i in labels.indices) {
            val candidate = labels.subList(i, labels.size).joinToString(".")
            if (candidate in exceptions) { suffixStart = i + 1; break }
            val parent = if (i + 1 < labels.size) labels.subList(i + 1, labels.size).joinToString(".") else null
            if (candidate in rules || (parent != null && parent in wildcards)) { suffixStart = i; break }
        }
        if (suffixStart == 0) return null // the host is a public suffix
        return labels.subList(suffixStart - 1, labels.size).joinToString(".")
    }

    companion object {
        /** The list that ships with tpm2, read once. */
        val shipped: PublicSuffixes by lazy { PublicSuffixes(publicSuffixList()) }
    }
}

/** The Public Suffix List's text (shipped with tpm2). */
internal expect fun publicSuffixList(): String
