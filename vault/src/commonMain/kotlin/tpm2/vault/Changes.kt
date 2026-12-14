package tpm2.vault

import io.github.oshai.kotlinlogging.KotlinLogging

/** The vault's log: what changes, merges and squashes. Never passwords, notes or keys. */
internal val vaultLog = KotlinLogging.logger("tpm2.vault")

/**
 * What a merge changed, from the content before to the content after: for the log. Entries and
 * files are named by a short ID; titles and names (which are encrypted in the vault) only at the
 * debug level.
 */
internal class Changes(before: VaultContent, after: VaultContent) {
    val lines: List<String>

    init {
        val out = mutableListOf<String>()
        val old = before.entries.associateBy { it.id }
        for (e in after.entries) {
            val was = old[e.id]
            when {
                was == null && e.visible -> out += "entry added ${ref(e.id, e.current.title)} (${plural(e.versions.size, "version")}" +
                    (if (e.current.open != null) ", unprotected)" else ")")
                was == null -> out += "entry ${ref(e.id, null)} seen removed already"
                was.visible && !e.visible -> out += "entry removed ${ref(e.id, was.current.title)} (marked removed: ${plural(e.removed.size, "version")})"
                else -> {
                    val known = was.versions.map { it.id }.toSet()
                    val added = e.versions.filter { it.id !in known }
                    val gone = e.removed - was.removed
                    if (added.isNotEmpty()) {
                        val current = if (e.current.id != was.versions.lastOrNull()?.id) ", now current: ${e.current.id.take(8)}" else ""
                        val protection = when {
                            was.versions.isEmpty() || (e.current.open == null) == (was.current.open == null) -> ""
                            e.current.open == null -> ", now protected"
                            else -> ", now unprotected"
                        }
                        out += "entry changed ${ref(e.id, e.current.title)}: +${plural(added.size, "version")} " +
                            added.joinToString(", ", "[", "]") { it.id.take(8) } + current + protection
                    }
                    if (gone.isNotEmpty() && e.visible) out += "entry ${ref(e.id, e.current.title)}: versions marked removed ${gone.joinToString(", ", "[", "]") { it.take(8) }}"
                    if (e.keyAt != was.keyAt) out += "entry ${ref(e.id, e.current.title)}: key re-wrapped"
                    if (e.readAt != was.readAt && e.visible) out += "entry ${ref(e.id, e.current.title)}: read"
                    if (e.trashed != was.trashed && e.visible) out += "entry ${ref(e.id, e.current.title)}: ${if (e.trashed) "moved to the trash" else "restored from the trash"}"
                }
            }
        }
        val oldFiles = before.files.associateBy { it.id }
        for (f in after.files) {
            val was = oldFiles[f.id]
            when {
                was == null && !f.removed -> out += "file added ${ref(f.id, f.name)} (${f.size} B)"
                was == null -> out += "file ${ref(f.id, null)} seen removed already"
                !was.removed && f.removed -> out += "file removed ${ref(f.id, was.name)} (its encrypted content can be deleted)"
                was.trashed != f.trashed -> out += "file ${ref(f.id, f.name)} ${if (f.trashed) "moved to the trash" else "restored from the trash"}"
                was.at != f.at -> out += "file details changed ${ref(f.id, f.name)}"
            }
        }
        if (before.protectNew != after.protectNew && after.protectNew != null) {
            out += "new entries ${if (after.protectNew) "protected" else "unprotected"}"
        }
        if (before.label != after.label) out += "vault renamed" + if (vaultLog.isDebugEnabled()) " to “${after.label}”" else ""
        lines = out
    }

    val isEmpty: Boolean get() = lines.isEmpty()

    override fun toString() = if (lines.isEmpty()) "nothing new" else lines.joinToString("; ")

    companion object {
        /** "a1b2c3d4", or at the debug level "a1b2c3d4 “GitHub”". */
        fun ref(id: String, title: String?): String =
            id.take(8) + if (title != null && vaultLog.isDebugEnabled()) " “$title”" else ""

        private fun plural(n: Int, word: String) = "$n $word${if (n == 1) "" else "s"}"
    }
}
