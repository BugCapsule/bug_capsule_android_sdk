package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.experience.BackendConfig.sub
import dev.bugcapsule.android.internal.RemoteCaptureConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** EA-20b: fixes for QA EA-15 / EA-16 findings and decisions D38–D41 (JVM). */
class ExperienceFixesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun session(doc: Map<String, Any?>) = J.obj(doc["session"])!!

    private fun eventsWithUser(r: EngineRig): List<Pair<String, Any?>> = r.transport.docs().flatMap { d ->
        val user = session(d)["userId"]
        J.list(d["events"])!!.map { (J.obj(it)!!["type"] as String) to user }
    }

    // ------------------------------------------------------------ D39

    @Test
    fun identifyWhileConfigPendingNeverStampsEarlierEventsAndIsEmitted() {
        val r = EngineRig(tmp.newFolder())
        r.host.remote(BackendConfig.enabled(), fresh = false)
        r.start()
        assertEquals(ExperienceState.PENDING, r.engine.state)
        r.engine.newVisit("login", "initial", null, r.m(), r.w())
        r.engine.track("pre_login_browse", null, r.m(), r.w())
        r.engine.identify("user-77", r.m(), r.w())
        r.engine.track("post_login", null, r.m(), r.w())
        r.host.remote(BackendConfig.enabled())
        r.engine.evaluate()
        r.flush()
        val tagged = eventsWithUser(r)
        val types = tagged.map { it.first }
        assertTrue(types.toString(), "identity.identify" in types)
        val pre = r.transport.docs().filter { d -> J.list(d["events"])!!.any { J.obj(it)!!["props"]?.let { p -> J.obj(p)!!["name"] } == "pre_login_browse" } }
        pre.forEach { assertNull("pre-identify events carry no user", session(it)["userId"]) }
        val post = r.transport.docs().filter { d -> J.list(d["events"])!!.any { J.obj(it)!!["props"]?.let { p -> J.obj(p)!!["name"] } == "post_login" } }
        assertEquals("user-77", session(post.single())["userId"])
        // The identify event is at its position: after pre_login_browse, before post_login.
        val names = r.transport.events().map { e -> (J.obj(e["props"])?.get("name") as? String) ?: e["type"] as String }
        assertTrue(names.indexOf("pre_login_browse") < names.indexOf("identity.identify"))
        assertTrue(names.indexOf("identity.identify") < names.indexOf("post_login"))
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-ea20b-identify-pending-$i.json", b) }
    }

    @Test
    fun identifyBeforeCaptureStartsAppliesFromTheSessionStartAndIsEmitted() {
        val r = EngineRig(tmp.newFolder())
        r.host.remoteView = null
        r.start()
        assertEquals(ExperienceState.NOT_CONFIGURED, r.engine.state)
        r.engine.identify("user-88", r.m(), r.w())
        r.host.remote(BackendConfig.enabled())
        r.engine.evaluate()
        r.screen("home")
        r.flush()
        val tagged = eventsWithUser(r)
        assertEquals("session.start" to null, tagged.first())
        assertTrue(tagged.any { it.first == "identity.identify" && it.second == "user-88" })
        assertTrue(tagged.filter { it.first == "screen.view" }.all { it.second == "user-88" })
    }

    @Test
    fun resetWhilePendingDropsThePreviousUsersBufferedEvents() {
        val r = EngineRig(tmp.newFolder())
        r.host.remote(BackendConfig.enabled(), fresh = false)
        r.start()
        r.engine.newVisit("account", "initial", null, r.m(), r.w())
        r.engine.identify("alice-1", r.m(), r.w())
        r.engine.track("alice_private", null, r.m(), r.w())
        r.engine.reset(r.m(), r.w())
        r.host.remote(BackendConfig.enabled())
        r.engine.evaluate()
        r.flush()
        assertFalse(r.transport.batches.any { it.contains("alice_private") || it.contains("alice-1") })
    }

    @Test
    fun identifyAgainAfterProcessRestartForTheSameUserKeepsTheSession() {
        val root = tmp.newFolder()
        val clock = FakeClock()
        val a = EngineRig(root, clock = clock)
        a.start()
        a.screen("home")
        a.engine.identify("user-5", a.m(), a.w())
        a.engine.onBackground(a.m(), a.w())
        a.engine.dispose()
        clock.advance(5_000)
        val b = EngineRig(root, clock = clock)
        b.start()
        val sid = b.engine.session!!.id
        b.engine.identify("user-5", b.m(), b.w())
        assertEquals("same user: no account switch", sid, b.engine.session!!.id)
        b.engine.track("after", null, b.m(), b.w())
        b.flush()
        assertTrue("identity.identify" in b.transport.types())
    }

    // ------------------------------------------------------------ X-2 / A-4

    @Test
    fun analyticsWithdrawalDeletesTheDeviceId() {
        val r = EngineRig(tmp.newFolder())
        r.start()
        val anon = r.store.get(ExperienceEngine.ANON_KEY)
        r.analytics = false
        r.engine.onAnalyticsConsentWithdrawn()
        assertNull(r.store.get(ExperienceEngine.ANON_KEY))
        r.analytics = true
        r.engine.evaluate()
        assertNotEquals(anon, r.store.get(ExperienceEngine.ANON_KEY))
    }

    @Test
    fun localDataClearAfterCollectionOffKeepsTheReasonInBothOrders() {
        for (clearFirst in listOf(false, true)) {
            val r = EngineRig(tmp.newFolder())
            r.transport.defaultBatch = { EaSendResult.Retry("offline") }
            r.start()
            r.screen("home")
            r.flush()
            r.host.collecting = false
            if (clearFirst) {
                r.engine.onLocalDataCleared()
                r.engine.onCollectionDisabled()
            } else {
                r.engine.onCollectionDisabled()
                r.engine.onLocalDataCleared()
            }
            assertEquals("clearFirst=$clearFirst", ExperienceState.COLLECTION_DISABLED, r.engine.state)
            assertEquals(0 to 0, r.engine.queued())
        }
    }

    // ------------------------------------------------------------ friction.deadClick

    @Test
    fun responseWindowFollowsTheProjectDeadClickThreshold() {
        fun run(slowMs: Long, after: Long): Boolean {
            val r = EngineRig(tmp.newFolder())
            r.host.remote(BackendConfig.enabled { m -> m.sub("friction").sub("deadClick").also { it["slowMs"] = slowMs; it["deadMs"] = slowMs } })
            r.start()
            r.screen("cart")
            r.tap("id/checkout")
            r.clock.advance(after)
            r.screen("checkout")
            r.flush()
            return "ui.response" in r.transport.types()
        }
        assertTrue("2.5 s after a tap is within the default 3 s", run(3000, 2500))
        assertFalse("beyond the project's 1 s threshold", run(1000, 2500))
        assertTrue(run(1000, 800))
    }

    // ------------------------------------------------------------ D41

    @Test
    fun httpStatusesFollowTheCrossSdkTable() {
        fun c(status: Int, body: Map<String, Any?>? = null, ra: Long? = null) = EaSendResult.classify(status, body, ra)
        assertTrue(c(200) is EaSendResult.Ok)
        assertTrue("401 retries (credential may rotate)", c(401) is EaSendResult.Retry)
        assertTrue("403 stops and purges", c(403, mapOf("code" to "capture_disabled")) is EaSendResult.Disabled)
        assertTrue("404 unsupported, queue kept", c(404) is EaSendResult.Unsupported)
        assertTrue("413 dropped", c(413) is EaSendResult.Rejected)
        assertTrue("422 dropped", c(422) is EaSendResult.Rejected)
        assertTrue("400 dropped", c(400) is EaSendResult.Rejected)
        assertEquals("507 ends recording", EaSendResult.Rejected("quota_exceeded"), c(507, null, 3_600_000))
        assertEquals(EaSendResult.Retry("HTTP 503", 9_000), c(503, null, 9_000))
        assertEquals(EaSendResult.Retry("HTTP 429", 1_000), c(429, null, 1_000))
        assertTrue(c(500) is EaSendResult.Retry)
        assertTrue(c(408) is EaSendResult.Retry)
        assertEquals(EaSendResult.Retry("session_unknown", 30_000), c(409, mapOf("reason" to "session_unknown"), null))
        assertTrue("409 chunk_conflict is final", c(409, mapOf("reason" to "chunk_conflict"), null) is EaSendResult.Rejected)
    }

    @Test
    fun recordingQuotaEndsRecordingForTheSession() {
        val r = EngineRig(tmp.newFolder(), ExperienceOptions.builder().recordingEnabled(true).build(), recorder = true)
        r.recording = true
        r.recordingAnswered = true
        r.start()
        r.screen("home")
        r.flush()
        r.transport.chunkAnswers.addLast(EaSendResult.classify(507, null, 3_600_000))
        r.recorders.single().emit()
        r.flush()
        assertTrue(r.recorders.single().stopped)
        assertEquals(0, r.engine.queued().second)
        assertNotEquals(RecordingState.RECORDING, r.engine.session!!.recState)
    }

    // ------------------------------------------------------------ D40

    @Test
    fun secretsInRouteSegmentsAreRedactedBeforeTheyLeaveTheDevice() {
        val cases = mapOf(
            "checkout/4111 1111 1111 1111" to "checkout/:redacted",
            "checkout/4111-1111-1111-1111" to "checkout/:redacted",
            "/pay/4111111111111111" to "/pay/:redacted", // Luhn-valid card
            "account/hunter2-Pa55word!" to "account/:redacted",
            "reset/s3cret!pw" to "reset/:redacted",
            "verify/otp-482913" to "verify/:redacted",
            "verify/482913" to "verify/:id",
            "users/jane.doe@example.com" to "users/:redacted",
            "share/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl" to "share/:redacted",
            "keys/sk_live_abcdefgh1234" to "keys/:redacted",
            "promo/CANARY-SECRET-7f3a" to "promo/:redacted",
            "call/+20 100 123 4567" to "call/:redacted",
            "pay/4111%201111%201111%201111" to "pay/:redacted",
            "spring-sale" to "spring-sale",
            "checkout/payment" to "checkout/payment",
            "product/{sku}" to "product/:id",
            "CheckoutActivity" to "CheckoutActivity",
            "id/home" to "id/home",
            "Order Details" to "Order Details", // D46: spaces kept, never -
        )
        for ((raw, want) in cases) assertEquals(raw, want, EaNormalize.screenKey(raw))
        // End to end: the engine never sends them.
        val r = EngineRig(tmp.newFolder())
        r.start()
        r.engine.setScreenName("checkout/${Canaries.CARD}", r.m(), r.w())
        r.engine.setScreenName("account/${Canaries.PASSWORD}", r.m(), r.w())
        r.engine.setScreenName("promo/${Canaries.SECRET}", r.m(), r.w())
        r.engine.setScreenName("verify/otp ${Canaries.OTP}", r.m(), r.w())
        r.flush()
        for (b in r.transport.batches) Canaries.assertAbsent("batch", b)
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-ea20b-routes-$i.json", b) }
    }

    // ------------------------------------------------------------ A-5

    @Test
    fun remoteCaptureConfigKeepsItsOldShapeAndCarriesExperience() {
        val old = RemoteCaptureConfig(true, 1.0, 5_000_000, true, emptyList(), 300, 1L)
        val withEa = old.withExperience(mapOf("enabled" to true))
        assertNull(old.experience)
        assertEquals(mapOf("enabled" to true), withEa.experience)
        assertNotEquals("a change of the experience block is a config change", old, withEa)
        assertEquals(old, old.copy())
        assertEquals(withEa, RemoteCaptureConfig.fromJson(withEa.toJson()))
        assertFalse(old.toJson().containsKey("experience"))
        val full = RemoteCaptureConfig(true, 1.0, 5_000_000, true, emptyList(), 300, 1L, experience = mapOf("enabled" to false))
        assertEquals(false, full.experience!!["enabled"])
    }
}
