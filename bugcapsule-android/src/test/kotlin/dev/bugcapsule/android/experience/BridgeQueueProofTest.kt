package dev.bugcapsule.android.experience

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class BridgeQueueProofTest {
    @get:Rule val tmp = TemporaryFolder()
    @Test fun markedSession() = verify(false)
    @Test fun positiveControl() = verify(true)
    private fun verify(allowed: Boolean) {
        val r = EngineRig(tmp.newFolder())
        val e = ExperienceEngine(r.host, r.options, r.store, r.transport, r.scheduler, r.clock,
            { Consent(true, true, true) }, frameDeliveryAllowed = allowed)
        val id = "0b6f3c1e-4d2a-4f7e-9c1d-2a3b4c5d6e7f"
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write("queued".toByteArray()) }
        r.store.put(ExperienceEngine.ACKED_KEY, id)
        r.store.enqueue(QueueKind.CHUNK, id, out.toByteArray(), QueueLimits(10, 1_000_000, 86_400_000), events = 1)
        e.restoreAcked()
        e.start()
        r.scheduler.drain()
        e.flushNow()
        r.scheduler.drain()
        assertEquals(ExperienceState.ACTIVE, e.state)
        assertEquals(if (allowed) listOf("queued") else emptyList<String>(), r.transport.chunks.toList())
    }
}
