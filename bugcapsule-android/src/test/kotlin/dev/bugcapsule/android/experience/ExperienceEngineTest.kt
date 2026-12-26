package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.experience.BackendConfig.sub
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** EA-20: Experience Analytics engine rules on the JVM (consent, identity, sessions, kill switch, transport, recording). */
class ExperienceEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun rig(
        options: ExperienceOptions = ExperienceOptions.defaults(),
        recorder: Boolean = false,
        random: java.util.Random = ScriptedRandom(),
        root: java.io.File = tmp.newFolder(),
        clock: FakeClock = FakeClock(),
    ) = EngineRig(root, options, random, recorder, clock)

    private fun session(doc: Map<String, Any?>) = J.obj(doc["session"])!!

    // ------------------------------------------------------------ consent / defaults

    @Test
    fun nothingIsCapturedWithoutAnalyticsConsent() {
        val r = rig()
        r.analytics = false
        r.start()
        assertEquals(ExperienceState.CONSENT_REQUIRED, r.engine.state)
        r.screen("checkout")
        r.tap()
        r.engine.track("checkout_started", null, r.m(), r.w())
        r.flush()
        assertTrue(r.transport.batches.isEmpty())
        assertEquals(0 to 0, r.engine.queued())
        assertNull("no device id before consent", r.store.get(ExperienceEngine.ANON_KEY))
    }

    @Test
    fun withoutProjectConfigNothingIsCaptured() {
        val r = rig()
        r.host.remoteView = null // no backend
        r.start()
        assertEquals(ExperienceState.NOT_CONFIGURED, r.engine.state)
        r.host.remote(null) // older backend: no experience key = off
        r.engine.evaluate()
        assertEquals(ExperienceState.DISABLED, r.engine.state)
        r.screen("home")
        r.flush()
        assertTrue(r.transport.batches.isEmpty())
    }

    @Test
    fun capturesAValidSessionAndWritesContractFixtures() {
        val r = rig(ExperienceOptions.builder().layoutVersion("checkout-v3").build())
        r.host.trace = "4bf92f3577b34da6a3ce929d0e0e4736"
        r.start()
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
        r.screen("product/{id}")
        r.clock.advance(1200)
        r.tap("id/add_to_cart")
        r.clock.advance(300)
        r.screen("cart") // the tap led here: ui.response navigation
        r.engine.interaction("ui.long_press", EaTarget(linkedMapOf("key" to "id/cart_item", "tag" to "LinearLayout", "box" to linkedMapOf("x" to 0.0, "y" to 0.2, "w" to 1.0, "h" to 0.1), "interactive" to true), 0.4, 0.25), mapOf("durationMs" to 650L), r.m(), r.w())
        r.engine.interaction("ui.double_tap", EaTarget(linkedMapOf("key" to "id/product_image", "tag" to "ImageView", "interactive" to false), 0.5, 0.3), null, r.m(), r.w())
        r.engine.swipe(0.5, 0.5, "left", 0.42, r.m(), r.w())
        r.engine.scroll(0.73, linkedMapOf("w" to 411, "h" to 891, "dpr" to 2.625, "orientation" to "portrait", "scrollY" to 640, "docH" to 2400), r.m(), r.w())
        r.engine.track("checkout_started", mapOf("plan" to "pro", "step" to 2, "coupon_applied" to true), r.m(), r.w())
        r.engine.error("6fa459ea-ee8a-3ca4-894e-db77e160355e", "4bf92f3577b34da6a3ce929d0e0e4736", "cap_01HZY", true, "exception", r.m(), r.w())
        r.engine.freeze(5200, "anr", r.m(), r.w())
        r.engine.outcome("checkout", OutcomeStatus.SUCCESS, mapOf("amount" to 49.5), r.m(), r.w())
        r.engine.onBackground(r.m(), r.w())
        r.clock.advance(5_000)
        r.engine.onForeground(r.m(), r.w())
        r.engine.setScreenName("checkout/payment", r.m(), r.w())
        r.flush()

        val docs = r.transport.docs()
        assertTrue(docs.isNotEmpty())
        docs.forEachIndexed { i, d ->
            assertEquals(1L, d["schema"])
            assertEquals("android", d["platform"])
            assertTrue((d["sentAt"] as Long) > 0)
            val s = session(d)
            assertEquals("granted", J.obj(s["consent"])!!["analytics"])
            assertEquals("unknown", J.obj(s["consent"])!!["recording"])
            assertEquals("0f8fad5b-d9cb-469f-a165-70867728950e", s["monitoringSid"])
            assertEquals(7L, s["configVersion"])
            assertNull("identity not used", s["userId"])
            ContractFixtures.write("batch-engine-session-$i.json", r.transport.batches[i])
            if (i == docs.size - 1) {
                ContractFixtures.write("reject-batch-platform.json", r.transport.batches[i].replace("\"platform\":\"android\"", "\"platform\":\"windows\""))
                ContractFixtures.write("reject-batch-tap-without-element.json", r.transport.batches[i].replaceFirst(Regex("\"element\":\\{[^}]*\"box\":\\{[^}]*\\}[^}]*\\},"), ""))
            }
        }
        val events = r.transport.events()
        val types = events.map { it["type"] }
        for (t in listOf("session.start", "screen.view", "ui.tap", "ui.response", "nav.change", "screen.leave", "ui.long_press", "ui.double_tap", "ui.swipe", "ui.scroll", "custom", "error", "freeze", "outcome", "app.lifecycle")) {
            assertTrue("$t in $types", t in types)
        }
        // seq strictly increasing from 0 without gaps; t monotonic.
        assertEquals((0 until events.size).map { it.toLong() }, events.map { it["seq"] })
        val response = events.first { it["type"] == "ui.response" }
        val tap = events.first { it["type"] == "ui.tap" }
        assertEquals(tap["seq"], J.obj(response["props"])!!["forSeq"])
        assertEquals("navigation", J.obj(response["props"])!!["kind"])
        // Route normalization: patterns, never ids.
        assertTrue(events.filter { it["type"] == "screen.view" }.map { it["screenKey"] }.containsAll(listOf("product/:id", "cart", "checkout/payment")))
        assertEquals("checkout-v3:ltr:portrait:<480", tap["layoutRev"])
        val err = events.first { it["type"] == "error" }
        assertEquals("6fa459ea-ee8a-3ca4-894e-db77e160355e", err["errorEventId"])
        assertEquals("cap_01HZY", err["capsuleId"])
        // Same session through a short background (external app return).
        assertEquals(1, docs.map { session(it)["id"] }.toSet().size)
        assertFalse("session continues", "session.end" in types)
    }

    @Test
    fun withdrawingAnalyticsConsentPurgesQueuedDataAndStops() {
        val r = rig()
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("checkout")
        r.tap()
        r.flush()
        assertTrue(r.engine.queued().first > 0)
        val sent = r.transport.batches.size
        r.analytics = false
        r.engine.onAnalyticsConsentWithdrawn()
        assertEquals(ExperienceState.CONSENT_REQUIRED, r.engine.state)
        assertEquals(0 to 0, r.engine.queued())
        assertNull(r.store.get(ExperienceEngine.SESSION_KEY))
        r.tap()
        r.engine.track("after_withdrawal", null, r.m(), r.w())
        r.scheduler.advance(10 * 60_000)
        r.flush()
        assertEquals("no upload after withdrawal (retry timers are void)", sent, r.transport.batches.size)
        assertEquals(0 to 0, r.engine.queued())
    }

    @Test
    fun collectionDisabledPurgesAndStops() {
        val r = rig()
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("home")
        r.flush()
        r.host.collecting = false
        r.engine.onCollectionDisabled()
        assertEquals(ExperienceState.COLLECTION_DISABLED, r.engine.state)
        assertEquals(0 to 0, r.engine.queued())
        r.engine.evaluate()
        assertEquals(ExperienceState.COLLECTION_DISABLED, r.engine.state)
    }

    @Test
    fun localDataClearKeepsConsentButRotatesEverythingElse() {
        val r = rig()
        r.start()
        r.store.put(ExperienceEngine.CONSENT_ANALYTICS, "1")
        val anon = r.store.get(ExperienceEngine.ANON_KEY)
        val sid = r.engine.session!!.id
        r.engine.onLocalDataCleared()
        assertEquals("1", r.store.get(ExperienceEngine.CONSENT_ANALYTICS))
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
        assertNotEquals(anon, r.store.get(ExperienceEngine.ANON_KEY))
        assertNotEquals(sid, r.engine.session!!.id)
    }

    // ------------------------------------------------------------ kill switch / server refusals

    @Test
    fun killSwitchInTheConfigStopsAndPurges() {
        val r = rig()
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("home")
        r.flush()
        assertTrue(r.engine.queued().first > 0)
        r.host.remote(BackendConfig.killed())
        r.engine.evaluate()
        assertEquals(ExperienceState.DISABLED, r.engine.state)
        assertEquals(0 to 0, r.engine.queued())
        // Global capture switch off (enabled=false) has the same effect.
        val r2 = rig()
        r2.start()
        r2.host.remote(BackendConfig.enabled(), enabled = false)
        r2.engine.evaluate()
        assertEquals(ExperienceState.DISABLED, r2.engine.state)
        // And it comes back on with the config.
        r2.host.remote(BackendConfig.enabled())
        r2.engine.evaluate()
        assertEquals(ExperienceState.ACTIVE, r2.engine.state)
    }

    @Test
    fun forbiddenFromTheServerStopsPurgesAndRefreshesConfig() {
        val r = rig()
        r.start()
        r.transport.batchAnswers.addLast(EaSendResult.classify(403, mapOf("code" to "capture_disabled"), null))
        r.screen("home")
        r.flush()
        assertEquals(ExperienceState.DISABLED, r.engine.state)
        assertEquals(0 to 0, r.engine.queued())
        assertEquals(1, r.host.refreshes)
        r.engine.evaluate()
        assertEquals("a refusal holds for the process", ExperienceState.DISABLED, r.engine.state)
    }

    @Test
    fun notFoundMeansUnsupportedBackendAndKeepsTheQueue() {
        val r = rig()
        r.start()
        r.transport.defaultBatch = { EaSendResult.classify(404, null, null) }
        r.screen("home")
        r.flush()
        assertEquals(ExperienceState.UNSUPPORTED, r.engine.state)
        assertTrue("queued data kept for a backend upgrade", r.engine.queued().first > 0)
    }

    @Test
    fun retriesBackOffExponentiallyWithJitterAndHonorRetryAfter() {
        val r = rig(random = ScriptedRandom(0.5, 0.5, 0.5, 0.5, 0.5, 0.5))
        r.start()
        r.transport.defaultBatch = { EaSendResult.Retry("HTTP 503") }
        r.screen("home")
        r.flush()
        val first = r.engine.backoffMs(QueueKind.BATCH)
        assertTrue("2 s ±20% (was $first)", first in 1_600..2_400)
        r.scheduler.advance(first)
        val second = r.engine.backoffMs(QueueKind.BATCH)
        assertTrue("4 s ±20% (was $second)", second in 3_200..4_800)
        r.transport.defaultBatch = { EaSendResult.classify(429, null, 120_000) }
        r.scheduler.advance(second)
        assertTrue(r.engine.backoffMs(QueueKind.BATCH) >= 119_000)
        val attempts = r.transport.batches.size
        r.flush() // within the back-off: nothing is sent
        assertEquals(attempts, r.transport.batches.size)
        r.transport.defaultBatch = { EaSendResult.Ok(mapOf("accepted" to 1)) }
        r.scheduler.advance(121_000)
        assertEquals(0, r.engine.queued().first)
    }

    @Test
    fun finalRejectionsAreNotRetried() {
        val r = rig()
        r.start()
        r.transport.batchAnswers.addLast(EaSendResult.classify(400, mapOf("code" to "bad_request"), null))
        r.screen("home")
        r.flush()
        assertEquals(0, r.engine.queued().first)
        assertEquals(1, r.engine.stats.rejected)
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
    }

    // ------------------------------------------------------------ queue bounds

    @Test
    fun offlineQueueIsBoundedAndCountsWhatItDropped() {
        val r = rig(ExperienceOptions.builder().queueLimits(2, 5L * 1024 * 1024, 3L * 86_400_000).build())
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        for (i in 0 until 4) {
            r.screen("screen$i")
            r.engine.sealSync()
        }
        assertEquals(2, r.engine.queued().first)
        assertTrue(r.engine.stats.dropped > 0)
        r.transport.defaultBatch = { b -> EaSendResult.Ok(mapOf("accepted" to 1)) }
        r.scheduler.advance(10 * 60_000)
        r.flush()
        val dropped = r.transport.docs().sumOf { (it["dropped"] as? Long ?: 0L) }
        assertTrue("dropped count travels with the next batch ($dropped)", dropped > 0)
    }

    @Test
    fun queuedBatchesExpireAfterTheirTtl() {
        val r = rig(ExperienceOptions.builder().queueLimits(200, 5L * 1024 * 1024, 60_000).build())
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("home")
        r.engine.sealSync()
        val queued = r.engine.queued().first
        assertTrue(queued > 0)
        r.clock.advance(120_000)
        val sent = r.transport.batches.size
        r.transport.defaultBatch = { EaSendResult.Ok(mapOf("accepted" to 1)) }
        r.scheduler.advance(10 * 60_000)
        assertEquals(0, r.engine.queued().first)
        val delivered = r.transport.batches.drop(sent)
        assertTrue("expired batches are never sent", delivered.none { it.contains("\"type\":\"session.start\"") })
        assertTrue("their events are reported as dropped", r.engine.session!!.dropped > 0 || delivered.any { it.contains("\"dropped\":") })
    }

    @Test
    fun maxEventsPerSessionCapsNonControlEvents() {
        val r = rig()
        r.host.remote(BackendConfig.enabled { it.sub("analytics")["maxEventsPerSession"] = 10L })
        r.start()
        r.screen("home")
        repeat(30) { r.engine.track("tick", null, r.m(), r.w()) }
        r.engine.reset(r.m(), r.w())
        r.flush()
        val first = r.transport.events().filter { it["type"] != "session.start" || true }
        val sid = session(r.transport.docs().first())["id"]
        val inFirst = r.transport.docs().filter { session(it)["id"] == sid }.flatMap { J.list(it["events"])!! }
        assertTrue(inFirst.size <= 13) // 10 + session.end + identity.reset (control events) + screen.leave
        assertTrue(first.isNotEmpty())
        assertTrue(r.transport.docs().any { (it["dropped"] as? Long ?: 0) > 0 })
    }

    // ------------------------------------------------------------ identity

    @Test
    fun identifyLinksForwardOnlyAndOnlyWhenTheProjectEnablesIdentity() {
        val r = rig()
        r.start()
        r.screen("login")
        r.tap("id/sign_in")
        r.engine.identify("user-1001", r.m(), r.w())
        r.engine.track("checkout_started", null, r.m(), r.w())
        r.flush()
        val docs = r.transport.docs()
        val before = docs.filter { d -> J.list(d["events"])!!.any { J.obj(it)!!["type"] == "ui.tap" } }
        assertTrue(before.isNotEmpty())
        before.forEach { assertNull("events before identify carry no user", session(it)["userId"]) }
        val after = docs.filter { d -> J.list(d["events"])!!.any { J.obj(it)!!["type"] == "custom" } }
        assertEquals("user-1001", session(after.single())["userId"])
        assertEquals(1, docs.map { session(it)["id"] }.toSet().size)

        val off = rig()
        off.host.remote(BackendConfig.enabled { it.sub("identity")["enabled"] = false })
        off.start()
        off.screen("home")
        off.engine.identify("user-1001", off.m(), off.w())
        off.engine.track("x", null, off.m(), off.w())
        off.flush()
        assertTrue(off.transport.batches.none { it.contains("user-1001") })
    }

    @Test
    fun accountSwitchStartsAnIsolatedSessionWithANewDeviceId() {
        val r = rig()
        r.start()
        r.screen("home")
        r.engine.identify("alice-1", r.m(), r.w())
        r.engine.track("a_event", null, r.m(), r.w())
        val anonA = r.store.get(ExperienceEngine.ANON_KEY)
        val sidA = r.engine.session!!.id
        r.engine.identify("bob-2", r.m(), r.w())
        r.engine.track("b_event", null, r.m(), r.w())
        r.flush()
        val sidB = r.engine.session!!.id
        assertNotEquals(sidA, sidB)
        assertNotEquals(anonA, r.store.get(ExperienceEngine.ANON_KEY))
        for (d in r.transport.docs()) {
            val s = session(d)
            val types = J.list(d["events"])!!.map { J.obj(it)!!["type"] }
            if (s["id"] == sidA) {
                assertNotEquals("bob-2", s["userId"])
                assertFalse(d.toString().contains("b_event"))
            } else {
                assertEquals(sidB, s["id"])
                assertNotEquals(anonA, s["anonymousId"])
                assertNotEquals("alice-1", s["userId"])
                assertFalse(d.toString().contains("a_event"))
                assertNull("an account switch is not a continuation", s["continuationOf"])
            }
            if ("session.end" in types) {
                val end = J.list(d["events"])!!.map { J.obj(it)!! }.first { it["type"] == "session.end" }
                assertEquals("reset", J.obj(end["props"])!!["reason"])
            }
        }
    }

    @Test
    fun resetEndsTheSessionAndRotatesTheDeviceId() {
        val r = rig()
        r.start()
        r.screen("account")
        r.engine.identify("user-1", r.m(), r.w())
        val anon = r.store.get(ExperienceEngine.ANON_KEY)
        val sid = r.engine.session!!.id
        r.engine.reset(r.m(), r.w())
        r.engine.track("after_logout", null, r.m(), r.w())
        r.flush()
        assertNotEquals(anon, r.store.get(ExperienceEngine.ANON_KEY))
        assertNotEquals(sid, r.engine.session!!.id)
        val after = r.transport.docs().filter { session(it)["id"] == r.engine.session!!.id }
        assertTrue(after.isNotEmpty())
        after.forEach { assertNull(session(it)["userId"]) }
    }

    // ------------------------------------------------------------ session rules

    @Test
    fun longBackgroundStartsAContinuationSession() {
        val r = rig()
        r.start()
        r.screen("cart")
        val first = r.engine.session!!.id
        r.engine.onBackground(r.m(), r.w())
        r.clock.advance(31_000)
        r.engine.onForeground(r.m(), r.w())
        r.flush()
        val second = r.engine.session!!
        assertNotEquals(first, second.id)
        assertEquals(first, second.continuationOf)
        val end = r.transport.events().first { it["type"] == "session.end" }
        assertEquals("background", J.obj(end["props"])!!["reason"])
        assertEquals("cart", r.engine.screen!!.key)
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-engine-continuation-$i.json", b) }
    }

    @Test
    fun processRestartWithinTheTimeoutResumesTheSession() {
        val root = tmp.newFolder()
        val clock = FakeClock()
        val a = rig(root = root, clock = clock)
        a.start()
        a.screen("checkout/payment")
        a.engine.onBackground(a.m(), a.w())
        a.engine.dispose() // the process dies while the payment app is open
        clock.advance(12_000)
        val b = rig(root = root, clock = clock)
        b.start()
        assertEquals(a.engine.session!!.id, b.engine.session!!.id)
        b.screen("checkout/payment")
        b.engine.track("payment_returned", null, b.m(), b.w())
        b.flush()
        val seqs = (a.transport.events() + b.transport.events()).map { it["seq"] as Long }
        assertEquals("no duplicate seq across processes", seqs.size, seqs.toSet().size)
        assertFalse(b.transport.types().contains("session.start"))
    }

    @Test
    fun processRestartAfterTheTimeoutClosesTheOrphanSession() {
        val root = tmp.newFolder()
        val clock = FakeClock()
        val a = rig(root = root, clock = clock)
        a.start()
        a.screen("home")
        a.engine.onBackground(a.m(), a.w())
        a.engine.dispose()
        clock.advance(10 * 60_000)
        val b = rig(root = root, clock = clock)
        b.start()
        b.flush()
        assertNotEquals(a.engine.session!!.id, b.engine.session!!.id)
        assertEquals(a.engine.session!!.id, b.engine.session!!.continuationOf)
        val ends = b.transport.events().filter { it["type"] == "session.end" }
        assertEquals("background", J.obj(ends.single()["props"])!!["reason"])
    }

    @Test
    fun crashSealsErrorAndSessionEndSynchronously() {
        val root = tmp.newFolder()
        val clock = FakeClock()
        val a = rig(root = root, clock = clock)
        a.transport.defaultBatch = { EaSendResult.Retry("offline") }
        a.start()
        a.screen("checkout")
        a.engine.crash("6fa459ea-ee8a-3ca4-894e-db77e160355e", null, null, a.m(), a.w())
        val b = rig(root = root, clock = clock)
        b.start()
        b.flush()
        val types = b.transport.types()
        assertTrue(types.containsAll(listOf("error", "screen.leave", "session.end")))
        val end = b.transport.events().first { it["type"] == "session.end" }
        assertEquals("crashed", J.obj(end["props"])!!["reason"])
    }

    @Test
    fun sampledOutSessionsSendNothingAndReRollPerSession() {
        val r = rig(random = ScriptedRandom(0.9, 0.1))
        r.host.remote(BackendConfig.enabled { it.sub("analytics")["sampleRate"] = 0.5 })
        r.start()
        assertEquals(ExperienceState.SAMPLED_OUT, r.engine.state)
        r.screen("home")
        r.flush()
        assertTrue(r.transport.batches.isEmpty())
        r.engine.onBackgroundSampledOut(r.w())
        r.clock.advance(60_000)
        r.engine.onForeground(r.m(), r.w())
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
        r.flush()
        val rate = J.obj(J.obj(session(r.transport.docs().first())["sampling"])!!["analytics"])!!["rate"]
        assertEquals("the sample rate is the denominator, never derived from media", 0.5, rate)
    }

    @Test
    fun staleCachedConfigHoldsEventsUntilAFreshOne() {
        val r = rig()
        r.host.remote(BackendConfig.enabled(), fresh = false)
        r.start()
        assertEquals(ExperienceState.PENDING, r.engine.state)
        r.engine.newVisit("home", "initial", null, r.m(), r.w())
        r.flush()
        assertTrue(r.transport.batches.isEmpty())
        r.host.remote(BackendConfig.enabled())
        r.engine.evaluate()
        r.flush()
        assertTrue(r.transport.types().containsAll(listOf("session.start", "screen.view")))
    }

    @Test
    fun propertiesAreAllowlistedAndScrubbedAndCanariesNeverLeave() {
        val r = rig()
        r.start()
        r.screen("checkout")
        r.engine.track(
            "checkout_started",
            linkedMapOf(
                "plan" to "card ${Canaries.CARD}", // allowlisted, scrubbed by the SDK redactor
                "password" to Canaries.PASSWORD, // sensitive key
                "otp" to Canaries.OTP, // sensitive key
                "note" to Canaries.SECRET, // not allowlisted
                "coupon_applied" to true,
            ),
            r.m(), r.w(),
        )
        r.engine.outcome("checkout", OutcomeStatus.FAILURE, mapOf("amount" to 10, "cvv" to "123"), r.m(), r.w())
        r.flush()
        for (b in r.transport.batches) Canaries.assertAbsent("batch", b)
        val custom = r.transport.events().first { it["type"] == "custom" }
        val props = J.obj(custom["props"])!!
        assertEquals(setOf("plan", "coupon_applied", "name"), props.keys)
        assertFalse(r.transport.batches.any { it.contains("\"cvv\"") })
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-engine-props-$i.json", b) }
        // Invalid names are refused locally.
        r.engine.track("bad\nname", null, r.m(), r.w())
        r.engine.outcome("bad name", OutcomeStatus.SUCCESS, null, r.m(), r.w())
        assertTrue(r.host.logs.any { it.startsWith("track ignored") })
        assertTrue(r.host.logs.any { it.startsWith("outcome ignored") })
    }

    @Test
    fun appAutocaptureSwitchesAndRemoteSwitchesBothApply() {
        val r = rig(ExperienceOptions.builder().autocaptureTaps(false).build())
        r.host.remote(BackendConfig.enabled { it.sub("analytics").sub("autocapture")["scroll"] = false })
        r.start()
        r.screen("feed")
        r.tap()
        r.engine.scroll(0.5, r.host.view(), r.m(), r.w())
        r.engine.swipe(0.5, 0.5, "up", 0.3, r.m(), r.w())
        r.flush()
        val types = r.transport.types()
        assertFalse("ui.tap" in types)
        assertFalse("ui.scroll" in types)
        assertTrue("ui.swipe" in types)
    }

    // ------------------------------------------------------------ recording orchestration

    private fun recRig(random: java.util.Random = ScriptedRandom(), configure: (MutableMap<String, Any?>) -> Unit = {}) =
        rig(ExperienceOptions.builder().recordingEnabled(true).build(), recorder = true, random = random).also {
            it.recording = true
            it.recordingAnswered = true
            it.host.remote(BackendConfig.enabled(configure))
        }

    @Test
    fun chunksUploadOnlyAfterTheServerAcknowledgedTheRecordingSession() {
        val r = recRig()
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("checkout")
        assertEquals(RecordingState.RECORDING, r.engine.session!!.recState)
        assertTrue(r.recorders.single().emit())
        r.flush()
        assertTrue("no chunk before the batch is accepted", r.transport.chunks.isEmpty())
        r.transport.defaultBatch = FakeEaTransport().defaultBatch
        r.scheduler.advance(10 * 60_000)
        r.flush()
        assertTrue(r.transport.chunks.isNotEmpty())
        val chunk = J.obj(dev.bugcapsule.android.core.Json.parse(r.transport.chunks.first()))!!
        assertEquals(r.engine.session!!.id, chunk["sessionId"])
        assertEquals("mobile.frames", chunk["kind"])
        r.transport.chunks.take(3).forEachIndexed { i, c -> ContractFixtures.write("chunk-engine-$i.json", c) }
        r.transport.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-engine-recording-$i.json", b) }
    }

    @Test
    fun recordingConsentWithdrawalPurgesChunksButKeepsAnalytics() {
        val r = recRig()
        r.transport.defaultChunk = EaSendResult.Retry("offline")
        r.start()
        r.screen("checkout")
        r.flush()
        r.recorders.single().emit()
        assertTrue(r.engine.queued().second > 0)
        r.recording = false
        r.engine.onRecordingConsentWithdrawn()
        assertEquals(0, r.engine.queued().second)
        assertTrue(r.recorders.single().stopped)
        assertEquals(RecordingState.CONSENT_DENIED, r.engine.session!!.recState)
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
        r.engine.track("still_counted", null, r.m(), r.w())
        r.flush()
        assertTrue("still_counted" in r.transport.batches.joinToString())
        val last = session(r.transport.docs().last())
        assertEquals("consent_denied", J.obj(J.obj(last["sampling"])!!["recording"])!!["state"])
    }

    @Test
    fun serverStopDirectiveEndsRecordingAndDropsChunks() {
        val r = recRig()
        r.start()
        r.screen("checkout")
        r.flush()
        r.recorders.single().emit()
        r.transport.defaultBatch = { EaSendResult.Ok(mapOf("accepted" to 1, "session" to mapOf("recording" to "stop"))) }
        r.engine.track("x", null, r.m(), r.w())
        r.flush()
        assertTrue(r.recorders.single().stopped)
        assertEquals(0, r.engine.queued().second)
        assertNotEquals(RecordingState.RECORDING, r.engine.session!!.recState)
    }

    @Test
    fun recordingIsSampledIndependentlyOfAnalytics() {
        val r = recRig(ScriptedRandom(0.1, 0.9)) { it.sub("recording")["sampleRate"] = 0.25 }
        r.start()
        assertEquals(ExperienceState.ACTIVE, r.engine.state)
        assertEquals(RecordingState.NOT_SAMPLED, r.engine.session!!.recState)
        assertTrue(r.recorders.isEmpty())
        r.screen("home")
        r.flush()
        val rec = J.obj(J.obj(session(r.transport.docs().first())["sampling"])!!["recording"])!!
        assertEquals("not_sampled", rec["state"])
        assertEquals(0.25, rec["rate"])
    }

    @Test
    fun wifiOnlyHoldsChunksOnMeteredOrUnknownNetworks() {
        val r = recRig { it.sub("recording")["uploadOn"] = "wifi" }
        r.host.unmetered = null
        r.start()
        r.screen("home")
        r.flush()
        r.recorders.single().emit()
        r.flush()
        assertTrue(r.transport.chunks.isEmpty())
        r.host.unmetered = true
        r.flush()
        assertTrue(r.transport.chunks.isNotEmpty())
    }

    @Test
    fun projectRecordingOffOrAppOptOutMeansDisabled() {
        val r = recRig { it.sub("recording")["enabled"] = false }
        r.start()
        assertEquals(RecordingState.DISABLED, r.engine.session!!.recState)
        assertTrue(r.recorders.isEmpty())
        val app = rig(recorder = true) // app did not opt in to recording
        app.recording = true
        app.start()
        assertEquals(RecordingState.DISABLED, app.engine.session!!.recState)
        assertTrue(app.recorders.isEmpty())
    }

    @Test
    fun dailySessionBudgetIsEnforced() {
        val r = recRig { it.sub("recording")["maxSessionsPerDevicePerDay"] = 1L }
        r.start()
        assertEquals(RecordingState.RECORDING, r.engine.session!!.recState)
        r.screen("home")
        r.engine.reset(r.m(), r.w())
        assertEquals(RecordingState.BUDGET_EXCEEDED, r.engine.session!!.recState)
        r.flush()
        val states = r.transport.docs().map { J.obj(J.obj(session(it)["sampling"])!!["recording"])!!["state"] }
        assertFalse("budget_exceeded is server-only on the wire", "budget_exceeded" in states)
    }

    @Test
    fun stopDeletesQueuedData() {
        val r = rig()
        r.transport.defaultBatch = { EaSendResult.Retry("offline") }
        r.start()
        r.screen("home")
        r.flush()
        r.engine.stop()
        assertEquals(ExperienceState.OFF, r.engine.state)
        assertEquals(0 to 0, r.engine.queued())
        assertNotNull(r.store.get(ExperienceEngine.ANON_KEY))
    }
}
