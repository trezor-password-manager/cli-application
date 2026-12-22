package tpm2.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * A text to read (Tools › Show the log; what a merge would do, item by item): shown in a fixed-width
 * font, read-only, with Find (F7, Ctrl+F) as a file's screen has. [title] names it; [info] says what
 * it is beside it.
 */
class TextViewModel(val title: String, val text: String, val info: String = "", /** Shown from its end (a log's latest lines). */ val fromEnd: Boolean = false) {
    enum class Action { FIND, CLOSE }

    data class State(
        val findOpen: Boolean = false,
        val findQuery: String = "",
        val matches: List<Int> = emptyList(),
        val findAt: Int = -1,
        val done: Boolean = false,
    ) {
        /** The match shown: where it starts and ends; `null`: none. */
        val found: IntRange? get() = matches.getOrNull(findAt)?.let { it until it + findQuery.length }

        /** Beside the find field: "3 of 12", "not found", or nothing. */
        val findText: String get() = when {
            findQuery.isEmpty() -> ""
            matches.isEmpty() -> "not found"
            else -> "${findAt + 1} of ${matches.size}"
        }
    }

    private val stateFlow = MutableStateFlow(State())
    val state: StateFlow<State> = stateFlow.asStateFlow()
    private val now get() = stateFlow.value

    val keys: List<FormKey<Action>> = listOf(FormKey(Action.FIND, 7, "Find"), FormKey(Action.CLOSE, 10, "Close"))

    fun openFind() {
        stateFlow.value = now.copy(findOpen = true)
    }

    /** Looks for [query], ignoring case: the first match shown. */
    fun find(query: String) {
        val matches = findAll(text, query)
        stateFlow.value = now.copy(findQuery = query, matches = matches, findAt = if (matches.isEmpty()) -1 else 0)
    }

    fun findNext(step: Int) {
        val count = now.matches.size
        if (count > 0) stateFlow.value = now.copy(findAt = ((now.findAt + step) % count + count) % count)
    }

    fun closeFind() {
        stateFlow.value = now.copy(findOpen = false)
    }

    fun close() {
        stateFlow.value = now.copy(done = true)
    }

    companion object {
        /** The log's last [max] characters at most (from a line's start), as read from [read]; [path] names it. */
        fun ofLog(path: String, read: () -> String, max: Int = 1_000_000): TextViewModel {
            val all = runCatching(read).getOrElse { "Can't read the log: ${it.message}" }
            val text = if (all.length <= max) all else all.takeLast(max).substringAfter('\n')
            return TextViewModel("Log", text, path + if (text.length < all.length) " · its end" else "", fromEnd = true)
        }
    }
}

/** Where [query] is in [text] (ignoring case), one after another. */
internal fun findAll(text: String, query: String): List<Int> = if (query.isEmpty()) emptyList() else buildList {
    var at = text.indexOf(query, ignoreCase = true)
    while (at >= 0) {
        add(at)
        at = text.indexOf(query, at + query.length, ignoreCase = true)
    }
}
