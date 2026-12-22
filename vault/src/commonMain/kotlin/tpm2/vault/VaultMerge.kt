package tpm2.vault

/*
 * Merging another vault into this one (Vault › Merge with vault): a copy of it, made with Save as
 * (or a copy of one), changed separately since. It shares the vault key, so it opens without the
 * Trezor and its items carry over as they are: an entry's key and sealed secrets, a file's key.
 * Items match by ID. What the other one has that this one doesn't falls in three groups, each
 * merged or not as the user chooses:
 *
 * - new: items only there (not in its trash);
 * - updated: items changed there later than here (a newer version; restored from its trash); the
 *   versions are merged, so nothing made here is lost: the later one is the current one;
 * - deleted: items there in the trash, or deleted for good, after they last changed here; here
 *   they go to the trash (restored from there, or deleted for good).
 *
 * Items changed here later than there stay as they are ([MergePlan.kept]).
 */

/** The groups of a [MergePlan], each merged or not. */
enum class MergeGroup(val title: String) {
    NEW("New"),
    UPDATED("Updated"),
    DELETED("Deleted"),
}

/** An item of a [MergePlan]: an entry or a file, as named there (or here, if deleted there). */
data class MergeItem(val id: String, val title: String, val kind: ItemKind)

/**
 * What merging the vault [fromLabel] (ID [fromId]) into this one would do, by [MergeGroup]; see
 * [Vault.planMerge] and [Vault.applyMerge].
 */
class MergePlan internal constructor(
    val fromId: String,
    val fromLabel: String,
    val items: Map<MergeGroup, List<MergeItem>>,
    /** Items both changed, here later: kept as they are here. */
    val kept: Int,
    internal val entries: Map<MergeGroup, List<StoredEntry>>,
    internal val files: Map<MergeGroup, List<StoredFile>>,
    /** The latest time anything there was changed: changes made here go after it. */
    internal val latest: Long,
    /** Another vault of the same seed's new items already here (by title, username and kind): left out. */
    val alreadyHere: Int = 0,
) {
    fun count(group: MergeGroup): Int = items[group].orEmpty().size

    /** Whether there's nothing to merge. */
    val empty: Boolean get() = MergeGroup.entries.all { count(it) == 0 }

    /** The new files (of [groups]) whose encrypted content is to be copied here before [Vault.applyMerge]. */
    fun filesToCopy(groups: Set<MergeGroup>): List<String> =
        if (MergeGroup.NEW in groups) files[MergeGroup.NEW].orEmpty().map { it.id } else emptyList()
}

/** Works out [MergePlan] for [here] (this vault's content) and [there] (the other's). */
internal fun planMerge(here: VaultContent, there: VaultContent, fromId: String, fromLabel: String, byName: Boolean = false): MergePlan {
    val entries = MergeGroup.entries.associateWith { mutableListOf<StoredEntry>() }
    val files = MergeGroup.entries.associateWith { mutableListOf<StoredFile>() }
    var kept = 0
    var alreadyHere = 0
    val ours = here.entries.associateBy { it.id }
    // Another vault ([byName]): a new item already here by its name is left out; its files go to the one here.
    fun nameOf(e: StoredEntry) = Triple(e.current.title.trim().lowercase(), e.current.username, e.kind)
    val ourNames = if (!byName) emptyMap() else here.entries.filter { it.visible && !it.trashed }.associateBy(::nameOf)
    val sameAs = mutableMapOf<String, String>()
    for (b in there.entries) {
        val a = ours[b.id]
        if (a == null) {
            if (!b.visible || b.trashed) continue
            val named = if (byName) ourNames[nameOf(b)] else null
            if (named != null) {
                sameAs[b.id] = named.id
                alreadyHere++
            } else {
                entries.getValue(MergeGroup.NEW) += b
            }
            continue
        }
        val ourVersions = a.versions.map { it.id }.toSet()
        val newer = b.versions.filter { it.id !in ourVersions && it.id !in a.removed }
        val ourLatest = maxOf(a.versions.maxOfOrNull { it.modified } ?: 0, a.trashedAt)
        // Gone there: deleted for good after seeing every version here, or trashed after the last change here.
        val deletedThere = a.visible && !a.trashed && (
            (!b.visible && a.versions.all { it.id in b.removed }) ||
                (b.visible && b.trashed && b.trashedAt > a.trashedAt && b.trashedAt > ourLatest)
            )
        val restoredThere = a.visible && a.trashed && b.visible && !b.trashed && b.trashedAt > a.trashedAt
        val changedThere = b.visible && newer.isNotEmpty()
        when {
            deletedThere -> entries.getValue(MergeGroup.DELETED) += a
            changedThere && (!a.visible || b.current.modified > a.current.modified) || restoredThere -> {
                // Its trash state only if it was restored there: a later edit here isn't trashed by a merge.
                entries.getValue(MergeGroup.UPDATED) += if (restoredThere) b else b.copy(trashed = a.trashed, trashedAt = a.trashedAt)
            }
            changedThere -> kept++
        }
    }
    val ourFiles = here.files.associateBy { it.id }
    val newIds = entries.getValue(MergeGroup.NEW).map { it.id }.toSet()
    for (b0 in there.files) {
        val a = ourFiles[b0.id]
        // Another vault's file: attached to the item here it's the same as, or to none if that isn't here.
        val b = if (!byName || a != null || b0.entryId == null) b0 else when (val owner = b0.entryId) {
            in sameAs -> b0.copy(entryId = sameAs.getValue(owner))
            in newIds, in ours -> b0
            else -> b0.copy(entryId = null)
        }
        val duplicate = byName && a == null && here.files.any { f ->
            !f.removed && f.entryId == b.entryId && (if (f.sha256 != null && b.sha256 != null) f.sha256 == b.sha256 else f.name == b.name && f.size == b.size)
        }
        when {
            duplicate -> if (!b.removed && !b.trashed) alreadyHere++
            a == null -> if (!b.removed && !b.trashed) files.getValue(MergeGroup.NEW) += b
            a.removed || b.at <= a.at -> {} // as it was, or changed here later
            !a.trashed && (b.removed || b.trashed) -> files.getValue(MergeGroup.DELETED) += a
            !b.removed && b.differs(a) -> files.getValue(MergeGroup.UPDATED) += b
        }
    }
    fun StoredEntry.item() = MergeItem(id, current.title, ItemKind.of(kind))
    fun StoredFile.item() = MergeItem(id, name, ItemKind.FILE)
    val items = MergeGroup.entries.associateWith { g ->
        (entries.getValue(g).map { it.item() } + files.getValue(g).map { it.item() }).sortedBy { it.title.lowercase() }
    }
    vaultLog.debug {
        "merge plan from ${fromId.take(8)}: " + items.entries.joinToString { (g, i) -> "${i.size} ${g.name.lowercase()}" } + ", $kept kept" +
            if (byName) ", $alreadyHere already here" else ""
    }
    return MergePlan(fromId, fromLabel, items, kept, entries, files, there.latest(), alreadyHere)
}

/** Whether a file's record says something else than [other]'s (its name, note, entry, trash, origin). */
private fun StoredFile.differs(other: StoredFile) =
    name != other.name || publicNote != other.publicNote || entryId != other.entryId || trashed != other.trashed ||
        path != other.path
