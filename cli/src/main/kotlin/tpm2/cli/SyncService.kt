package tpm2.cli

import tpm2.sync.SyncProvider
import tpm2.sync.SyncTargets
import tpm2.sync.TargetResult
import tpm2.sync.syncVault
import tpm2.vault.SyncTarget
import tpm2.vault.VaultFolder
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Keeps an open vault's folder synced in the background: right after every change ([request]), and
 * every [interval] to pick up changes made elsewhere. [onResult] is called on the sync thread after
 * each sync. While a sync runs it holds [lock]; whoever rewrites the folder otherwise (squashing)
 * should hold it too.
 */
class SyncService(
    private val folder: VaultFolder,
    private val targets: () -> List<SyncTarget>,
    private val interval: Duration = Duration.ofSeconds(60),
    private val newProvider: (SyncTarget) -> SyncProvider = { SyncTargets.provider(it) },
    /** Called on the sync thread when a sync starts. */
    private val onStart: () -> Unit = {},
    private val onResult: (List<TargetResult>) -> Unit,
) : AutoCloseable {
    val lock = ReentrantLock()
    private val pending = AtomicBoolean(false)
    private val providers = mutableMapOf<String, SyncProvider>()
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "tpm2-sync").apply { isDaemon = true }
    }

    fun start(): SyncService {
        executor.scheduleWithFixedDelay(::runOnce, 0, interval.toMillis(), TimeUnit.MILLISECONDS)
        return this
    }

    /** Syncs soon; several requests in a row make one sync. */
    fun request() {
        if (pending.compareAndSet(false, true)) {
            runCatching { executor.schedule({ pending.set(false); runOnce() }, DEBOUNCE_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private fun runOnce() {
        val current = targets()
        if (current.isEmpty()) return
        runCatching(onStart)
        val results = lock.withLockCatching {
            syncVault(folder, current) { target -> providers.getOrPut(target.id + target.hashCode()) { newProvider(target) } }
        }
        runCatching { onResult(results) }
    }

    private inline fun <T> ReentrantLock.withLockCatching(block: () -> T): T {
        lock()
        try {
            return block()
        } finally {
            unlock()
        }
    }

    /** Stops, after finishing a sync that's running or requested (waiting a few seconds at most). */
    override fun close() {
        executor.shutdown()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }

    private companion object {
        const val DEBOUNCE_MS = 300L
    }
}
