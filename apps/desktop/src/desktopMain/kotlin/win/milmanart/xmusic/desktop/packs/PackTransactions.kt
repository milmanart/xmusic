package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import win.milmanart.xmusic.ml.Sha256
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/** Deterministic suspendable barriers around the pack publication/activation commit points. */
interface PackTransactionBarriers {
    suspend fun beforePublish(packId: String, version: String) {}
    suspend fun beforeActivation(packId: String, version: String) {}
    suspend fun afterActivation(packId: String, version: String) {}
}

object NoPackTransactionBarriers : PackTransactionBarriers

/**
 * Root-scoped transaction coordinator shared by every installer instance in this process and,
 * through a root lock file, across processes touching the same pack root.
 */
internal class PackRootCoordinator(val root: Path) {
    private val mutex = Mutex()
    private val locksDir: Path = root.resolve(".locks")
    private val activeTransactions = ConcurrentHashMap.newKeySet<String>()
    private val leaseLock = Any()

    private data class LeaseKey(val packId: String, val version: String)

    private class LeaseEntry(
        var count: Int,
        var channel: FileChannel? = null,
        var fileLock: FileLock? = null,
    )

    private val localLeases = HashMap<LeaseKey, LeaseEntry>()

    suspend fun <T> withExclusive(block: suspend () -> T): T {
        return mutex.withLock {
            Files.createDirectories(locksDir)
            if (PackFiles.isLinkOrReparsePoint(locksDir)) throw IOException("pack lock directory is a link or reparse point")
            val channel = FileChannel.open(
                locksDir.resolve("root.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            var lock: FileLock? = null
            try {
                while (lock == null) {
                    lock = try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    } catch (_: IOException) {
                        null
                    }
                    if (lock == null) delay(LOCK_POLL_MS)
                }
                block()
            } finally {
                runCatching { lock?.release() }
                runCatching { channel.close() }
            }
        }
    }

    fun registerTransaction(txId: String) {
        activeTransactions.add(txId)
    }

    fun unregisterTransaction(txId: String) {
        activeTransactions.remove(txId)
    }

    fun isTransactionLive(txId: String): Boolean = txId in activeTransactions

    fun acquireLease(packId: String, version: String, onDrained: () -> Unit = {}): PackLease {
        val key = LeaseKey(packId, version)
        runCatching { Files.createDirectories(locksDir) }
        synchronized(leaseLock) {
            val existing = localLeases[key]
            if (existing != null) {
                existing.count++
                return PackLease(packId, version) { releaseLease(key, onDrained) }
            }
            val entry = LeaseEntry(count = 1)
            try {
                val channel = FileChannel.open(
                    leaseFile(packId, version),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE,
                )
                val lock = try {
                    channel.tryLock(0L, Long.MAX_VALUE, true)
                } catch (_: Exception) {
                    null
                }
                if (lock != null) {
                    entry.channel = channel
                    entry.fileLock = lock
                } else {
                    runCatching { channel.close() }
                }
            } catch (_: IOException) {
                // In-process accounting still pins the version; cross-process detection degrades
                // only when the filesystem refuses lease lock files.
            }
            localLeases[key] = entry
        }
        return PackLease(packId, version) { releaseLease(key, onDrained) }
    }

    private fun releaseLease(key: LeaseKey, onDrained: () -> Unit) {
        synchronized(leaseLock) {
            val entry = localLeases[key] ?: return
            entry.count--
            if (entry.count > 0) return
            localLeases.remove(key)
            runCatching { entry.fileLock?.release() }
            runCatching { entry.channel?.close() }
        }
        onDrained()
    }

    fun activeLeaseCount(packId: String, version: String? = null): Int = synchronized(leaseLock) {
        if (version != null) return localLeases[LeaseKey(packId, version)]?.count ?: 0
        localLeases.entries.sumOf { if (it.key.packId == packId) it.value.count else 0 }
    }

    fun hasLease(packId: String, version: String): Boolean {
        synchronized(leaseLock) {
            if ((localLeases[LeaseKey(packId, version)]?.count ?: 0) > 0) return true
        }
        val file = leaseFile(packId, version)
        if (!Files.exists(file)) return false
        return try {
            FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                val probe = try {
                    channel.tryLock()
                } catch (_: Exception) {
                    return true
                }
                if (probe == null) {
                    true
                } else {
                    runCatching { probe.release() }
                    false
                }
            }
        } catch (_: IOException) {
            true
        }
    }

    fun hasAnyLease(packId: String, versions: Collection<String>): Boolean {
        if (activeLeaseCount(packId) > 0) return true
        return versions.any { hasLease(packId, it) }
    }

    private fun leaseFile(packId: String, version: String): Path {
        val digest = Sha256.hex("$packId@$version".toByteArray(StandardCharsets.UTF_8))
        return locksDir.resolve("lease-$digest.lock")
    }

    internal fun simulateProcessExitForTests() {
        synchronized(leaseLock) {
            for (entry in localLeases.values) {
                runCatching { entry.fileLock?.release() }
                runCatching { entry.channel?.close() }
            }
            localLeases.clear()
        }
        activeTransactions.clear()
    }

    companion object {
        private const val LOCK_POLL_MS = 5L
    }
}

internal object PackProcessRegistry {
    private val coordinators = ConcurrentHashMap<String, PackRootCoordinator>()

    fun coordinator(root: Path): PackRootCoordinator {
        val normalized = root.toAbsolutePath().normalize()
        return coordinators.computeIfAbsent(PackFiles.pathKey(normalized)) { PackRootCoordinator(normalized) }
    }

    /** Test-only simulation of a process boundary: clears in-memory leases and coordinators. */
    fun simulateProcessExitForTests(root: Path? = null) {
        if (root == null) {
            for (coordinator in coordinators.values) coordinator.simulateProcessExitForTests()
            coordinators.clear()
            return
        }
        val normalized = root.toAbsolutePath().normalize()
        val key = PackFiles.pathKey(normalized)
        coordinators[key]?.simulateProcessExitForTests()
        coordinators.remove(key)
    }
}

/**
 * Root-scoped transaction lock compatible with suspending validator/coordinator work. The lock
 * ownership is coroutine-owned (kotlinx.coroutines Mutex) and the cross-process guard is a file
 * lock; no thread-owned Java lock is held across suspension.
 */
class PackTransactionLock(root: Path) {
    private val coordinator = PackProcessRegistry.coordinator(root)

    suspend fun <T> withExclusiveLocks(ids: Collection<String>, block: suspend () -> T): T? {
        val sorted = ids.distinct().sorted()
        if (sorted.isEmpty()) return null
        if (sorted.any { !PackPathRules.validatePackId(it).ok }) return null
        return withRootLock(block)
    }

    internal suspend fun <T> withRootLock(block: suspend () -> T): T = coordinator.withExclusive(block)
}

class PackLease internal constructor(
    val packId: String,
    val version: String,
    private val onRelease: () -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        onRelease()
    }
}
