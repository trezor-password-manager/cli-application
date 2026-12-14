package tpm2.vault

/*
 * Merging vault content. Every copy of a vault, and every change record, is a VaultContent; merging
 * is commutative, associative and idempotent, so copies that saw the same records end up the same
 * whatever the order, and nothing ever conflicts:
 *
 * - an entry's versions are a set (by version ID), ordered by time; edits made at the same time on
 *   two devices both become versions, the later one current;
 * - a removal hides the versions it saw: an edit made elsewhere meanwhile brings the entry back;
 * - when an entry was last revealed: the latest;
 * - whether an entry is in the trash: the latest move (into it or out), ties to the trash;
 * - the device label (wrapped key), the import ID, file details, the vault's name and whether new
 *   entries are protected are "last writer wins", by time, ties broken by value;
 * - a file removal is final.
 */

internal fun VaultContent.merge(other: VaultContent): VaultContent {
    val newerLabel = when {
        other.label == null -> this
        label == null -> other
        other.labelAt > labelAt || (other.labelAt == labelAt && other.label > label) -> other
        else -> this
    }
    val newerProtect = when {
        other.protectNew == null -> this
        protectNew == null -> other
        other.protectNewAt > protectNewAt || (other.protectNewAt == protectNewAt && other.protectNew > protectNew) -> other
        else -> this
    }
    return VaultContent(
        entries = mergeById(entries, other.entries, StoredEntry::id, StoredEntry::merge)
            .sortedWith(compareBy({ it.created }, { it.id })),
        files = mergeById(files, other.files, StoredFile::id, StoredFile::merge)
            .sortedWith(compareBy({ it.added }, { it.id })),
        label = newerLabel.label,
        labelAt = newerLabel.labelAt,
        protectNew = newerProtect.protectNew,
        protectNewAt = newerProtect.protectNewAt,
    )
}

/** The latest time anything in here was changed. */
internal fun VaultContent.latest(): Long = maxOf(
    maxOf(labelAt, protectNewAt),
    entries.maxOfOrNull { e -> maxOf(e.keyAt, e.importIdAt, e.readAt, e.trashedAt, e.versions.maxOfOrNull { it.modified } ?: 0) } ?: 0,
    files.maxOfOrNull { it.at } ?: 0,
)

internal fun StoredEntry.merge(other: StoredEntry): StoredEntry {
    val removed = removed + other.removed
    val versions = (versions + other.versions)
        .distinctBy { it.id }
        .filter { it.id !in removed }
        .sortedWith(compareBy({ it.modified }, { it.id }))
    val key = if (other.keyAt > keyAt || (other.keyAt == keyAt && other.key.value > key.value)) other else this
    val import = if (other.importIdAt > importIdAt || (other.importIdAt == importIdAt && (other.importId ?: "") > (importId ?: ""))) other else this
    val trash = if (other.trashedAt > trashedAt || (other.trashedAt == trashedAt && other.trashed && !trashed)) other else this
    return copy(
        created = minOf(created, other.created),
        key = key.key, keyAt = key.keyAt,
        importId = import.importId, importIdAt = import.importIdAt,
        versions = versions,
        removed = removed,
        readAt = maxOf(readAt, other.readAt),
        trashed = trash.trashed, trashedAt = trash.trashedAt,
    )
}

internal fun StoredFile.merge(other: StoredFile): StoredFile {
    val newer = if (other.at > at || (other.at == at && other.tieBreak() > tieBreak())) other else this
    return newer.copy(removed = removed || other.removed)
}

private fun StoredFile.tieBreak() = "${key.value}\u0000$name\u0000$publicNote\u0000$trashed"

/** Both lists' items, those with the same ID merged. */
private fun <T> mergeById(a: List<T>, b: List<T>, id: (T) -> String, merge: (T, T) -> T): List<T> {
    if (b.isEmpty()) return a
    if (a.isEmpty()) return b
    val result = LinkedHashMap<String, T>()
    for (item in a) result[id(item)] = item
    for (item in b) result[id(item)] = result[id(item)]?.let { merge(it, item) } ?: item
    return result.values.toList()
}
