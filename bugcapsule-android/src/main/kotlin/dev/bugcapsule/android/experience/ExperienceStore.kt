package dev.bugcapsule.android.experience

import dev.bugcapsule.android.internal.Files
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/** Bounds of one persisted queue; whichever is hit first evicts the oldest records. */
internal data class QueueLimits(val maxCount: Int, val maxBytes: Long, val maxAgeMs: Long)

internal enum class QueueKind(val ext: String) { BATCH("batch"), CHUNK("chunk") }

/**
 * One queued upload. Batches carry the number of [events] they hold and the
 * device-dropped count they report ([carried]), so an evicted batch's loss
 * is counted again in the next batch (`dropped`).
 */
internal class QueueRecord(
    val file: File,
    val kind: QueueKind,
    val createdAt: Long,
    val sessionId: String,
    val events: Int,
    val carried: Int,
    val size: Long,
) {
    fun read(): ByteArray = file.readBytes()
}

/** What a write evicted ([events]/[carried] of evicted batches); [kept] is false when the new record itself was dropped. */
internal class EvictResult(val events: Int, val carried: Int, val records: Int, val kept: Boolean = true)

/**
 * Experience Analytics storage under `<sdk root>/experience/`, separate from
 * capsules and monitoring envelopes: two bounded queues (`batches/`,
 * `chunks/`) of files named `<createdAt>_<counter>_<session>_<events>_<carried>.<kind>`,
 * oldest first, and small state files (`state/`: session, device id,
 * consent, daily recording slots). Every write is atomic; temporary files
 * left by a crash are removed on open. Thread-safe.
 */
internal class ExperienceStore(val root: File, private val now: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private val counter = AtomicLong()
    private val stateDir = File(root, "state")
    private val dirs = mapOf(QueueKind.BATCH to File(root, "batches"), QueueKind.CHUNK to File(root, "chunks"))
    private val name = Regex("^(\\d{13})_(\\d{6,})_([0-9a-f-]{36})_(\\d+)_(\\d+)\\.(batch|chunk)$")

    init {
        for (d in dirs.values + stateDir) {
            d.mkdirs()
            if (d == stateDir) synchronized(ConsentStorage) { Files.removeTemporaryFiles(d) }
            else Files.removeTemporaryFiles(d)
        }
    }

    // ---------------------------------------------------------------- state

    fun get(key: String): String? = try {
        File(stateDir, key).takeIf { it.isFile }?.readText()
    } catch (_: IOException) {
        null
    }

    fun put(key: String, value: String) {
        try {
            stateDir.mkdirs()
            Files.writeAtomically(File(stateDir, key), value.toByteArray(Charsets.UTF_8))
        } catch (_: IOException) {
            // disk full: the value lasts for this process
        }
    }

    fun remove(key: String) {
        Files.deleteQuietly(File(stateDir, key))
    }

    // --------------------------------------------------------------- queues

    /**
     * Queues [bytes]; returns what had to be evicted to stay within [limits]
     * (the new record included when it alone is over the byte limit).
     */
    fun enqueue(kind: QueueKind, sessionId: String, bytes: ByteArray, limits: QueueLimits, events: Int = 0, carried: Int = 0): EvictResult = synchronized(lock) {
        if (bytes.size > limits.maxBytes) return EvictResult(0, 0, 0, kept = false)
        val dir = dirs.getValue(kind).also { it.mkdirs() }
        val ts = now().coerceIn(0, 9_999_999_999_999)
        val n = counter.incrementAndGet() % 1_000_000
        val file = File(dir, "%013d_%06d_%s_%d_%d.%s".format(ts, n, sessionId, events, carried, kind.ext))
        try {
            Files.writeAtomically(file, bytes)
        } catch (_: IOException) {
            return EvictResult(0, 0, 0, kept = false)
        }
        val r = enforce(kind, limits)
        if (file.exists()) r else EvictResult(r.events - events, r.carried - carried, r.records - 1, kept = false)
    }

    fun list(kind: QueueKind): List<QueueRecord> = synchronized(lock) { listLocked(kind) }

    private fun listLocked(kind: QueueKind): List<QueueRecord> {
        val out = ArrayList<QueueRecord>()
        for (f in dirs.getValue(kind).listFiles() ?: emptyArray()) {
            val m = name.matchEntire(f.name) ?: continue
            if (m.groupValues[6] != kind.ext) continue
            out.add(
                QueueRecord(
                    f, kind, m.groupValues[1].toLong(), m.groupValues[3],
                    m.groupValues[4].toIntOrNull() ?: 0, m.groupValues[5].toIntOrNull() ?: 0, f.length(),
                ),
            )
        }
        out.sortWith(compareBy({ it.createdAt }, { it.file.name }))
        return out
    }

    private fun enforce(kind: QueueKind, limits: QueueLimits): EvictResult {
        val all = listLocked(kind)
        var events = 0
        var carried = 0
        var removed = 0
        val cutoff = now() - limits.maxAgeMs
        var total = all.sumOf { it.size }
        var count = all.size
        for (r in all) {
            val tooOld = r.createdAt < cutoff
            if (!tooOld && count <= limits.maxCount && total <= limits.maxBytes) break
            Files.deleteQuietly(r.file)
            events += r.events
            carried += r.carried
            removed++
            total -= r.size
            count--
        }
        return EvictResult(events, carried, removed)
    }

    /** Drops records past their age limit (on open and before uploads). */
    fun expire(kind: QueueKind, limits: QueueLimits): EvictResult = synchronized(lock) { enforce(kind, limits) }

    fun delete(record: QueueRecord) {
        Files.deleteQuietly(record.file)
    }

    /** Deletes a queue ([kind]) or both. */
    fun purge(kind: QueueKind? = null) = synchronized(lock) {
        for ((k, d) in dirs) if (kind == null || k == kind) d.listFiles()?.forEach { Files.deleteQuietly(it) }
    }

    /** Everything: queues and state (consent and the device id are removed too unless kept). */
    fun clear(keep: Set<String> = emptySet()) = synchronized(lock) {
        purge(null)
        stateDir.listFiles()?.forEach { if (it.name !in keep) Files.deleteQuietly(it) }
    }

    /** Unlike ordinary best-effort cleanup, a withdrawal must prove no stale files remain. */
    fun purgeWithdrawn(all: Boolean, keep: Set<String>): Boolean = synchronized(lock) {
        if (all) clear(keep) else purge(QueueKind.CHUNK)
        dirs.all { (kind, dir) -> (!all && kind == QueueKind.BATCH) || dir.listFiles()?.isEmpty() == true } &&
            (!all || stateDir.listFiles()?.all { it.name in keep } == true)
    }

    /** An app adopting a bridge must never send frames recorded by the old host.
     * Commit the owner last. A failed cleanup or write keeps frame delivery closed.
     * A missing marker belongs to the legacy standalone native SDK.
     */
    fun prepareFrameDelivery(bridge: Boolean): Boolean = synchronized(lock) {
        val key = "bridge_frames_v1"
        val marker = File(stateDir, key)
        try {
            if (bridge && get(key) == "1") return@synchronized true
            if (!bridge && !marker.exists()) return@synchronized true
            if (!purgeWithdrawn(false, emptySet())) return@synchronized false
            remove(ExperienceEngine.ACKED_KEY)
            if (File(stateDir, ExperienceEngine.ACKED_KEY).exists()) return@synchronized false
            if (bridge) {
                put(key, "1")
                get(key) == "1"
            } else {
                remove(key)
                !marker.exists()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun queuedBytes(kind: QueueKind): Long = list(kind).sumOf { it.size }
}
