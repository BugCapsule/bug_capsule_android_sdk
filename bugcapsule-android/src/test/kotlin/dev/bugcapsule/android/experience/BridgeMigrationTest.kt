package dev.bugcapsule.android.experience

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BridgeMigrationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val id = "0b6f3c1e-4d2a-4f7e-9c1d-2a3b4c5d6e7f"

    private fun seed(store: ExperienceStore) {
        store.put(ExperienceEngine.ACKED_KEY, id)
        store.put(ExperienceEngine.CONSENT_ANALYTICS, "1")
        for (kind in QueueKind.values()) {
            store.enqueue(kind, id, byteArrayOf(1), QueueLimits(10, 1_000_000, 86_400_000))
        }
    }

    @Test fun migrationIsSelectiveAndSurvivesRestart() {
        val store = ExperienceStore(tmp.newFolder())
        seed(store)
        assertTrue(store.prepareFrameDelivery(false))
        assertEquals(1, store.list(QueueKind.CHUNK).size)
        assertTrue(store.prepareFrameDelivery(true))
        assertTrue(store.list(QueueKind.CHUNK).isEmpty())
        assertEquals(null, store.get(ExperienceEngine.ACKED_KEY))
        assertEquals("1", store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals(1, store.list(QueueKind.BATCH).size)
        seed(store)
        val reopened = ExperienceStore(store.root)
        assertTrue(reopened.prepareFrameDelivery(true))
        assertEquals(1, reopened.list(QueueKind.CHUNK).size)
        assertEquals(id, reopened.get(ExperienceEngine.ACKED_KEY))
        assertTrue(reopened.prepareFrameDelivery(false))
        assertTrue(reopened.list(QueueKind.CHUNK).isEmpty())
        assertEquals(null, reopened.get(ExperienceEngine.ACKED_KEY))
    }

    @Test fun failedMarkerCannotAuthorizeRecording() {
        val store = ExperienceStore(tmp.newFolder())
        seed(store)
        val marker = File(store.root, "state/bridge_frames_v1")
        assertTrue(marker.mkdir())
        File(marker, "child").writeText("occupied")
        assertFalse(store.prepareFrameDelivery(true))
        assertTrue(marker.deleteRecursively())
        assertTrue(store.prepareFrameDelivery(true))
    }
}
