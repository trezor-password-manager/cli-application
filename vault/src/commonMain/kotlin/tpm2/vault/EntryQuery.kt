package tpm2.vault

/**
 * A search over the public fields of entries (title, username, URL, public note), and the secret
 * note of unprotected entries.
 *
 * The query is a list of terms separated by spaces; an entry matches when **every** term matches.
 * A term is either `word`, which may match any field, or `field:word`, which must match that field:
 *
 *     github pavel
 *     username:pavel url:github
 *     note:"two words"
 *
 * Fields: `title`, `username` (or `user`), `url`, `note` (the public note, and an unprotected entry's
 * secret note).
 *
 * `type:card` matches one kind of item: `password` (or `login`), `card`, `seed` or `file`. Plain
 * words also match a card's or seed's public fields (the holder, the brand, the last four digits…).
 *
 * `unused:N` matches entries not used for N days: not read (see [Entry.readAt]) and not changed in
 * that time. Entries never read since read times were recorded count from when they last changed.
 *
 * Matching is by whole words and ignores case. Text is split into words at every character that
 * isn't a letter or a digit, so `https://github.com/pavel` has the words `https`, `github`, `com`
 * and `pavel`; `git` doesn't match it. A term of several words (such as `github.com` or a quoted
 * phrase) must appear as consecutive words in one field. Without whole words ([parse]'s
 * `wholeWords` off) a word matches inside one too (`git` matches `github`); in a term of several
 * words, the first may end a word and the last begin one (`hub.co` matches `github.com`).
 *
 * The words can match an entry's older versions too ([matches] with its `older` versions): their
 * title, username, URLs, public note and public fields.
 */
class EntryQuery private constructor(private val terms: List<Term>) {

    val isEmpty: Boolean get() = terms.isEmpty()

    /** Whether [entry] matches; with [older] (its earlier versions), the words may match one of those instead. */
    fun matches(entry: Entry, older: List<Version> = emptyList()): Boolean = terms.all { it.matches(entry, older) }

    enum class Field(vararg val names: String) {
        TITLE("title"), USERNAME("username", "user"), URL("url"), NOTE("note");

        fun of(entry: Entry): List<String> = when (this) {
            TITLE -> listOf(entry.title)
            USERNAME -> listOf(entry.username)
            URL -> entry.urls
            NOTE -> listOf(entry.publicNote, entry.openNote)
        }

        /** An older version's (its public fields only: no secret note). */
        fun of(version: Version): List<String> = when (this) {
            TITLE -> listOf(version.title)
            USERNAME -> listOf(version.username)
            URL -> Urls.of(version.url)
            NOTE -> listOf(version.publicNote)
        }
    }

    private interface Term {
        fun matches(entry: Entry, older: List<Version>): Boolean
    }

    private class TypeTerm(val kind: ItemKind) : Term {
        override fun matches(entry: Entry, older: List<Version>) = entry.kind == kind
    }

    /** Neither read nor changed since [cutoff]. */
    private class UnusedTerm(val cutoff: Long) : Term {
        override fun matches(entry: Entry, older: List<Version>) = maxOf(entry.readAt, entry.modified) < cutoff
    }

    private class WordTerm(val field: Field?, val words: List<String>, val wholeWords: Boolean) : Term {
        override fun matches(entry: Entry, older: List<Version>): Boolean {
            val fields = field?.let { listOf(it) } ?: Field.entries
            fun has(text: String) = containsSequence(words(text), words, wholeWords)
            return fields.any { f -> f.of(entry).any(::has) } ||
                (field == null && entry.fields.values.any(::has)) ||
                older.any { v -> fields.any { f -> f.of(v).any(::has) } || (field == null && v.fields.values.any(::has)) }
        }
    }

    companion object {
        private const val UNUSED = "unused"
        private const val TYPE = "type"
        private const val DAY = 24 * 60 * 60 * 1000L

        /**
         * Parses [query] (`unused:` counts back from [now]); throws [IllegalArgumentException] with a
         * readable message if it's malformed.
         */
        fun parse(query: String, now: Long = currentTimeMillis(), wholeWords: Boolean = true): EntryQuery =
            EntryQuery(tokenize(query).map { parseTerm(it, now, wholeWords) })

        private fun parseTerm(token: String, now: Long, wholeWords: Boolean): Term {
            val colon = token.indexOf(':')
            val prefix = if (colon > 0) token.substring(0, colon) else null
            if (prefix?.lowercase() == UNUSED) {
                val days = token.substring(colon + 1).toIntOrNull()
                require(days != null && days > 0) { "unused: takes a number of days, e.g. unused:100" }
                return UnusedTerm(now - days * DAY)
            }
            if (prefix?.lowercase() == TYPE) {
                val name = token.substring(colon + 1).lowercase()
                val kind = ItemKind.entries.find { name in it.names }
                    ?: throw IllegalArgumentException("type: takes ${ItemKind.entries.joinToString(", ") { it.names.first() }}")
                return TypeTerm(kind)
            }
            val field = prefix?.let { name -> Field.entries.find { name.lowercase() in it.names } }
            // An unknown `name:` is an error (likely a typo), except for things like `https://…`.
            if (prefix != null && field == null && prefix.all { it.isLetter() } && !token.startsWith("$prefix:/")) {
                val known = (Field.entries.map { it.names.first() } + TYPE + UNUSED).joinToString(", ")
                throw IllegalArgumentException("Unknown search field \"$prefix\" (known: $known)")
            }
            val value = if (field != null) token.substring(colon + 1) else token
            val words = words(value)
            require(words.isNotEmpty()) { "Search term \"$token\" has no letters or digits" }
            return WordTerm(field, words, wholeWords)
        }

        /** Splits at whitespace outside double quotes; the quotes themselves are dropped. */
        private fun tokenize(query: String): List<String> {
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var quoted = false
            var inToken = false
            for (c in query) {
                when {
                    c == '"' -> { quoted = !quoted; inToken = true }
                    c.isWhitespace() && !quoted -> {
                        if (inToken) tokens += current.toString()
                        current.clear()
                        inToken = false
                    }
                    else -> { current.append(c); inToken = true }
                }
            }
            require(!quoted) { "Unclosed quote in search" }
            if (inToken) tokens += current.toString()
            return tokens
        }

        internal fun words(text: String): List<String> {
            val words = mutableListOf<String>()
            val current = StringBuilder()
            for (c in text) {
                if (c.isLetterOrDigit()) {
                    current.append(c.lowercaseChar())
                } else if (current.isNotEmpty()) {
                    words += current.toString()
                    current.clear()
                }
            }
            if (current.isNotEmpty()) words += current.toString()
            return words
        }

        /**
         * Whether [needle]'s words are in [haystack] one after another; not [whole]: the first may
         * end a word and the last begin one (a single word: anywhere in one).
         */
        private fun containsSequence(haystack: List<String>, needle: List<String>, whole: Boolean = true): Boolean {
            if (!whole && needle.size == 1) return haystack.any { needle[0] in it }
            return (0..haystack.size - needle.size).any { start ->
                needle.indices.all { i ->
                    val word = haystack[start + i]
                    when {
                        whole -> word == needle[i]
                        i == 0 -> word.endsWith(needle[i])
                        i == needle.lastIndex -> word.startsWith(needle[i])
                        else -> word == needle[i]
                    }
                }
            }
        }
    }
}
