package dev.bugcapsule.android.experience

import dev.bugcapsule.android.internal.Files
import dev.bugcapsule.android.internal.SdkLog
import java.io.File

/**
 * Explicit choices must survive process exit without waiting behind an upload.
 * A small write-ahead record covers the interval before the worker deletes
 * previously collected data. Re-granting changes the choice, never the purge.
 */
internal object ConsentStorage {
    private const val PURGE = "consent_purge"
    private const val ALL = 1
    private const val DENY_ANALYTICS = 2
    private const val DENY_RECORDING = 4
    private const val DENY_BOTH = ALL or DENY_ANALYTICS or DENY_RECORDING

    private fun pending(file: File): Int? {
        if (!file.exists()) return null
        return try {
            file.readText().toIntOrNull()?.takeIf { it in 0..DENY_BOTH } ?: DENY_BOTH
        } catch (_: Exception) {
            DENY_BOTH
        }
    }

    @Synchronized
    fun save(root: File, analytics: Boolean?, recording: Boolean?) {
        if (analytics == null && recording == null) return
        val marker = File(root, PURGE)
        val previous = pending(marker)
        if (previous != null || analytics == false || recording == false) {
            var bits = previous ?: 0
            if (analytics == true) bits = bits and DENY_ANALYTICS.inv()
            if (recording == true) bits = bits and DENY_RECORDING.inv()
            if (recording == false) bits = bits or DENY_RECORDING
            if (analytics == false) bits = DENY_BOTH
            write(marker, bits.toString())
        }
        analytics?.let { choice(root, ExperienceEngine.CONSENT_ANALYTICS, it) }
        if (analytics == false) choice(root, ExperienceEngine.CONSENT_RECORDING, false)
        else recording?.let { choice(root, ExperienceEngine.CONSENT_RECORDING, it) }
    }

    private fun choice(root: File, key: String, granted: Boolean): Boolean {
        val file = File(root, "state/$key")
        if (write(file, if (granted) "1" else "0")) return true
        if (granted) return false
        // Disk full: removing a prior grant requires no new data blocks.
        Files.deleteQuietly(file)
        return !file.exists()
    }

    private fun write(file: File, value: String): Boolean = try {
        Files.writeAtomically(file, value.toByteArray())
        true
    } catch (_: Exception) {
        SdkLog.once("Experience consent could not be persisted")
        false
    }

    /** Only on a worker. A failed cleanup must block collection until a later retry succeeds. */
    @Synchronized
    fun purgePending(store: ExperienceStore): Boolean {
        val marker = File(store.root, PURGE)
        val bits = pending(marker) ?: return true
        if (bits and DENY_ANALYTICS != 0 && !choice(store.root, ExperienceEngine.CONSENT_ANALYTICS, false)) return false
        if (bits and DENY_RECORDING != 0 && !choice(store.root, ExperienceEngine.CONSENT_RECORDING, false)) return false
        if (!store.purgeWithdrawn(bits and ALL != 0, ExperienceController.KEEP_ON_PURGE)) return false
        return marker.delete()
    }
}
