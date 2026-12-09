package tpm2.sync

import io.github.oshai.kotlinlogging.KotlinLogging

import java.nio.file.Path

/** The sync log: what's copied and deleted where, sign-ins, failures. Never tokens. */
internal val syncLog = KotlinLogging.logger("tpm2.sync")

/**
 * One vault's folder somewhere else: a set of blobs by name (`vault.tpm2`, `changes/<id>.tpm2c`,
 * `snapshots/<id>.tpm2s`, `files/<id>.tpm2f`). Only the header is ever overwritten; everything else
 * is written once and later maybe deleted, so any storage that can list, copy and delete files is
 * enough: a cloud drive, an S3 bucket, IPFS, a folder.
 */
interface RemoteStore {
    /** Every blob's name and size. */
    fun list(): Map<String, Long>

    /** Copies blob [name] to [target], replacing it. */
    fun download(name: String, target: Path)

    /** Copies [source] to blob [name], replacing it if it exists. */
    fun upload(name: String, source: Path)

    fun delete(name: String)
}

/** A place that holds the folders of vaults (see [RemoteStore]), e.g. one cloud account. */
interface SyncProvider {
    /** The IDs of the vaults it holds. */
    fun vaults(): List<String>

    /** The folder of vault [vaultId] (made when something is first uploaded). */
    fun store(vaultId: String): RemoteStore

    /** Deletes vault [vaultId]'s copy there, everything in its folder; for good. */
    fun remove(vaultId: String) {
        val store = store(vaultId)
        store.list().keys.forEach(store::delete)
    }
}

open class SyncException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Signing in is needed (again) before syncing with this target. */
class SignInRequiredException(message: String) : SyncException(message)

/** The user stopped signing in. */
class SyncCancelledException : SyncException("Cancelled")
