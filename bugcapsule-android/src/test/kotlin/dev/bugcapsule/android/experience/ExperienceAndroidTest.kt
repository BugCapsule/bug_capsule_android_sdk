package dev.bugcapsule.android.experience

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import dev.bugcapsule.android.BugCapsule
import dev.bugcapsule.android.BugCapsuleConfig
import dev.bugcapsule.android.core.CaptureMode
import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import dev.bugcapsule.android.internal.BugCapsuleTestOverrides
import dev.bugcapsule.android.internal.ConfigFetchResult
import dev.bugcapsule.android.internal.FakeTransport
import dev.bugcapsule.android.internal.RemoteCaptureConfig
import dev.bugcapsule.android.internal.awaitPrepared
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * EA-20 on Android (Robolectric, native graphics): the public API wired to
 * the SDK runtime, real views (element keys, masking, sensitive fields),
 * masked frames and the privacy canaries. Synthetic data only.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExperienceAndroidTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private lateinit var app: Application
    private lateinit var root: File
    private val transport = FakeTransport()
    private val ea = FakeEaTransport()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        root = tmp.newFolder("bugcapsule")
        BugCapsule.resetForTest()
        BugCapsuleExperience.resetForTest()
    }

    @After
    fun tearDown() {
        BugCapsuleExperience.resetForTest()
        BugCapsule.resetForTest()
        BugCapsule.testOverrides = null
    }

    private fun remote(experience: Map<String, Any?>?) =
        RemoteCaptureConfig(true, 1.0, 5_000_000, true, emptyList(), 300, System.currentTimeMillis(), experience = experience)

    private fun initSdk(experience: Map<String, Any?>? = BackendConfig.enabled()) {
        transport.lastConfig = ConfigFetchResult.Fetched(remote(experience))
        BugCapsule.testOverrides = BugCapsuleTestOverrides(root, transport)
        BugCapsule.init(
            app,
            BugCapsuleConfig.builder().mode(CaptureMode.QA).gitSha("abc123").backend("https://backend.test", "bci_test_key_000000000000000").build(),
        )
        awaitPrepared()
        BugCapsule.refreshRemoteConfig().get(5, TimeUnit.SECONDS)
    }

    private fun startEa(options: ExperienceOptions = ExperienceOptions.defaults(), recorder: RecorderFactory? = null) {
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea, recorderFactory = recorder)
        BugCapsuleExperience.start(options)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun flush() {
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
    }

    private lateinit var pay: Button
    private lateinit var secretField: EditText
    private lateinit var password: EditText
    private lateinit var otpLabel: TextView
    private lateinit var scroll: ScrollView

    private fun checkoutActivity(): ActivityController<Activity> {
        val c = Robolectric.buildActivity(Activity::class.java).setup()
        val a = c.get()
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        pay = Button(a).apply {
            id = android.R.id.button1
            text = "Pay ${Canaries.CARD}"
            setOnClickListener {}
        }
        secretField = EditText(a).apply { setText(Canaries.SECRET) }
        password = EditText(a).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(Canaries.PASSWORD)
        }
        otpLabel = TextView(a).apply { text = "Your code is ${Canaries.OTP}" }
        scroll = ScrollView(a).apply {
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                repeat(40) { i -> addView(View(a).apply { setBackgroundColor(if (i % 2 == 0) Color.LTGRAY else Color.DKGRAY) }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 60)) }
            })
        }
        col.addView(pay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64))
        col.addView(secretField, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64))
        col.addView(password, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 64))
        col.addView(otpLabel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40))
        col.addView(scroll, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200))
        a.setContentView(col)
        c.visible()
        idle()
        return c
    }

    private fun center(v: View, decor: View): Pair<Float, Float> {
        val b = ViewInspector.bounds(v, decor)
        return b.centerX() to b.centerY()
    }

    private fun touch(a: Activity, action: Int, x: Float, y: Float, down: Long, at: Long) {
        val e = MotionEvent.obtain(down, at, action, x, y, 0)
        a.window.callback.dispatchTouchEvent(e)
        e.recycle()
    }

    private fun tapOn(a: Activity, v: View) {
        val (x, y) = center(v, a.window.decorView)
        val t = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, x, y, t, t)
        touch(a, MotionEvent.ACTION_UP, x, y, t, t + 60)
        SystemClock.sleep(400) // no double tap
    }

    // ---------------------------------------------------------------------- tests

    @Test
    fun withoutStartNothingChangesForExistingApps() {
        initSdk()
        val c = checkoutActivity()
        tapOn(c.get(), pay)
        BugCapsule.flushUploads().get(10, TimeUnit.SECONDS)
        assertNull(BugCapsule.runtimeOrNull()!!.experience)
        assertFalse(File(root, "experience").exists())
        assertTrue(ea.batches.isEmpty())
        assertEquals(ExperienceState.OFF, BugCapsuleExperience.status().state)
        // The cached project config of apps without the feature is byte-identical (no experience key).
        assertFalse(Json.stringify(remote(null).toJson()).contains("experience"))
        assertTrue(BugCapsule.isRecording)
    }

    @Test
    fun startBeforeInitIsANoOp() {
        assertEquals(ExperienceState.OFF, BugCapsuleExperience.start().state)
        BugCapsuleExperience.track("x")
        assertEquals(ExperienceState.OFF, BugCapsuleExperience.status().state)
    }

    @Test
    fun withdrawalDuringStartupWinsOverStoredGrant() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true, recording = true)
        startEa()
        BugCapsuleExperience.setConsent(analytics = false)
        flush()
        assertFalse(BugCapsuleExperience.status().analyticsConsent)
        assertFalse(BugCapsuleExperience.status().recordingConsent)
    }

    @Test
    fun noConsentNoCaptureThenConsentCapturesScreensTapsAndScrolls() {
        initSdk()
        startEa()
        val c = checkoutActivity()
        tapOn(c.get(), pay)
        flush()
        assertEquals(ExperienceState.CONSENT_REQUIRED, BugCapsuleExperience.status().state)
        assertTrue(ea.batches.isEmpty())
        assertFalse(File(root, "experience/batches").listFiles()?.isNotEmpty() ?: false)

        BugCapsuleExperience.setConsent(analytics = true)
        flush()
        assertEquals(ExperienceState.ACTIVE, BugCapsuleExperience.status().state)
        BugCapsuleExperience.setScreenName("checkout/payment")
        idle()
        tapOn(c.get(), pay)
        tapOn(c.get(), secretField)
        // Drag inside the scroll view: a scroll, never a tap.
        val a = c.get()
        val (sx, sy) = center(scroll, a.window.decorView)
        val t = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, sx, sy + 60, t, t)
        touch(a, MotionEvent.ACTION_MOVE, sx, sy, t, t + 50)
        scroll.scrollTo(0, 900)
        touch(a, MotionEvent.ACTION_MOVE, sx, sy - 60, t, t + 100)
        touch(a, MotionEvent.ACTION_UP, sx, sy - 60, t, t + 120)
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        BugCapsuleExperience.track("checkout_started", mapOf("plan" to "pro", "note" to Canaries.SECRET))
        c.pause().stop()
        idle()
        flush()

        val events = ea.events()
        val types = events.map { it["type"] }
        assertTrue(types.toString(), types.containsAll(listOf("session.start", "screen.view", "ui.tap", "ui.scroll", "custom", "app.lifecycle")))
        val taps = events.filter { it["type"] == "ui.tap" }
        assertEquals(2, taps.size)
        val payEl = J.obj(taps[0]["element"])!!
        assertEquals("id/button1", payEl["key"])
        assertEquals("button", payEl["role"])
        assertEquals(true, payEl["interactive"])
        assertNull("element text is off by default", payEl["label"])
        assertEquals("checkout/payment", taps[0]["screenKey"])
        val field = J.obj(taps[1]["element"])!!
        assertEquals("textbox", field["role"])
        val scrollEv = events.first { it["type"] == "ui.scroll" }
        assertTrue((J.obj(scrollEv["props"])!!["maxDepth"] as Number).toDouble() > 0.3)
        assertTrue(events.filter { it["type"] == "screen.view" }.any { it["screenKey"] == "Activity" })
        val sessionBlock = J.obj(ea.docs().first()["session"])!!
        val device = J.obj(sessionBlock["device"])!!
        assertEquals("Android", device["os"])
        // QA mode records engineering capsules: the session says so (independent of analytics sampling).
        assertEquals("scheduled", J.obj(J.obj(sessionBlock["sampling"])!!["capsule"])!!["decision"])
        for (b in ea.batches) Canaries.assertAbsent("batch", b)
        ea.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-android-views-$i.json", b) }
    }

    /**
     * D68 c: the main thread only captures. Taps (key, label), screens and `track` reach every rule on the EA
     * executor; nothing is normalized or scrubbed on the main thread, and the label is still collapsed and scrubbed.
     */
    @Test
    fun noRuleRunsOnTheMainThreadD68c() {
        val calls = java.util.Collections.synchronizedList(ArrayList<Pair<String, Thread>>())
        EaNormalize.faultForTest = { calls.add(it to Thread.currentThread()) }
        try {
            initSdk(BackendConfig.enabled { (it["capture"] as MutableMap<String, Any?>)["elementText"] = true })
            BugCapsuleExperience.setConsent(analytics = true)
            startEa(ExperienceOptions.builder().captureElementText(true).propertyAllowlist("plan").build())
            val c = checkoutActivity()
            pay.text = "  Pay \n  now  "
            flush()
            tapOn(c.get(), pay)
            BugCapsuleExperience.track("checkout_started", mapOf("plan" to "pro"))
            BugCapsuleExperience.setScreenName("checkout/payment")
            flush()
            val tap = ea.events().last { it["type"] == "ui.tap" }
            assertEquals("Pay now", J.obj(tap["element"])!!["label"])
            assertEquals("id/button1", J.obj(tap["element"])!!["key"])
            val surfaces = calls.map { it.first }.toSet()
            assertTrue("covered: $surfaces", surfaces.containsAll(listOf("screen", "element", "label")))
            val main = Looper.getMainLooper().thread
            assertTrue("rules on the main thread: ${calls.filter { it.second === main }.map { it.first }}", calls.none { it.second === main })
        } finally {
            EaNormalize.faultForTest = null
        }
    }

    @Test
    fun elementTextNeedsBothAppAndProjectAndNeverCoversInputs() {
        initSdk(BackendConfig.enabled { (it["capture"] as MutableMap<String, Any?>)["elementText"] = true })
        BugCapsuleExperience.setConsent(analytics = true)
        startEa(ExperienceOptions.builder().captureElementText(true).build())
        val c = checkoutActivity()
        flush()
        tapOn(c.get(), pay)
        tapOn(c.get(), password)
        flush()
        val taps = ea.events().filter { it["type"] == "ui.tap" }
        // D56 d (v6): the Pay button's text carries a card number, so its label is dropped, not partly redacted.
        assertNull(J.obj(taps[0]["element"])!!["label"])
        assertNull(J.obj(taps[1]["element"])!!["label"])
        for (b in ea.batches) Canaries.assertAbsent("batch", b)
    }

    @Test
    fun turningCollectionOffPurgesExperienceDataToo() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true)
        ea.defaultBatch = { EaSendResult.Retry("offline") }
        startEa()
        checkoutActivity()
        flush()
        assertTrue(BugCapsuleExperience.status().queuedBatches > 0)
        BugCapsule.setCollectionEnabled(false)
        flush()
        assertEquals(ExperienceState.COLLECTION_DISABLED, BugCapsuleExperience.status().state)
        assertEquals(0, BugCapsuleExperience.status().queuedBatches)
    }

    @Test
    fun handledExceptionsLinkTheMonitoringEvent() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true)
        startEa()
        checkoutActivity()
        flush()
        val id = BugCapsule.captureException(IllegalStateException("synthetic failure"))
        flush()
        val err = ea.events().firstOrNull { it["type"] == "error" }
        assertNotNull(err)
        if (id != null) assertEquals(ExperienceEngine.eventUuid(id), err!!["errorEventId"])
        assertEquals(true, J.obj(err!!["props"])!!["handled"])
    }

    @Test
    fun consentWithdrawalAtRuntimeStopsAndPurges() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true, recording = false)
        ea.defaultBatch = { EaSendResult.Retry("offline") }
        startEa()
        checkoutActivity()
        flush()
        assertTrue(BugCapsuleExperience.status().queuedBatches > 0)
        BugCapsuleExperience.setConsent(analytics = false)
        flush()
        val st = BugCapsuleExperience.status()
        assertEquals(ExperienceState.CONSENT_REQUIRED, st.state)
        assertEquals(0, st.queuedBatches)
        assertEquals(false to false, BugCapsuleExperience.consent())
        // Persisted: a new start keeps the choice.
        BugCapsuleExperience.stop()
        startEa()
        flush()
        assertEquals(ExperienceState.CONSENT_REQUIRED, BugCapsuleExperience.status().state)
    }

    // ------------------------------------------------------------------ frames

    @Test
    fun fractionalDownscaleMasksEveryEdgePixelAndAdjacentRoundingFringe() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val group = android.widget.FrameLayout(activity)
        activity.setContentView(group)
        group.setBackgroundColor(Color.WHITE)
        val secret = TextView(activity)
        secret.setBackgroundColor(Color.MAGENTA)
        group.addView(secret)
        group.layout(0, 0, 1000, 500)
        secret.layout(16, 26, 211, 231)
        // Detached views have no window coordinates. Confirm the input before checking the mask.
        assertTrue(secret.isAttachedToWindow)
        assertEquals(RectF(16f, 26f, 211f, 231f), ViewInspector.bounds(secret, group))
        val raw = Bitmap.createBitmap(1000, 500, Bitmap.Config.ARGB_8888)
        group.draw(android.graphics.Canvas(raw))
        assertEquals(Color.MAGENTA, raw.getPixel(16, 26))
        assertEquals(Color.MAGENTA, raw.getPixel(210, 230))
        raw.recycle()
        val frame = FrameRecorder.render(group, true)!!
        try {
            // [16,211) x [26,231) becomes [7.68,101.28) x [12.48,110.88).
            for (y in 11..111) for (x in 6..102) {
                assertEquals("edge at $x,$y", Color.rgb(0x9e, 0x9e, 0x9e), frame.getPixel(x, y))
            }
            assertEquals(Color.WHITE, frame.getPixel(1, 1))
            assertEquals(Color.WHITE, frame.getPixel(110, 112))
        } finally {
            frame.recycle()
        }
    }

    @Test
    fun selfDrawingContainerPixelsAreMaskedEvenWithoutChildren() {
        val group = object : LinearLayout(ApplicationProvider.getApplicationContext<Application>()) {
            override fun dispatchDraw(canvas: android.graphics.Canvas) {
                canvas.drawColor(Color.MAGENTA)
                super.dispatchDraw(canvas)
            }
        }
        group.layout(0, 0, 120, 120)
        val raw = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        group.draw(android.graphics.Canvas(raw))
        assertEquals(Color.MAGENTA, raw.getPixel(60, 60))
        val frame = FrameRecorder.render(group, true)!!
        assertEquals(Color.rgb(0x9e, 0x9e, 0x9e), frame.getPixel(60, 60))
        raw.recycle()
        frame.recycle()
    }

    @Test
    fun framesAreMaskedBeforeEncodingAndSecureWindowsAreSkipped() {
        val c = checkoutActivity()
        val decor = c.get().window.decorView
        val bmp = FrameRecorder.render(decor, true)!!
        val scale = bmp.width.toFloat() / decor.width
        fun solid(v: View) {
            val b = ViewInspector.bounds(v, decor)
            val r = RectF(b.left * scale + 2, b.top * scale + 2, minOf(b.right * scale, bmp.width.toFloat()) - 2, minOf(b.bottom * scale, bmp.height.toFloat()) - 2)
            assertTrue("${v.javaClass.simpleName} is on screen", r.height() > 4 && r.width() > 4)
            val colors = HashSet<Int>()
            var y = r.top.toInt()
            while (y < r.bottom.toInt()) {
                var x = r.left.toInt()
                while (x < r.right.toInt()) {
                    colors.add(bmp.getPixel(x, y))
                    x += 3
                }
                y += 3
            }
            assertEquals("masked area of ${v.javaClass.simpleName} is one flat color", setOf(Color.rgb(0x9e, 0x9e, 0x9e)), colors)
        }
        solid(pay) // button text
        solid(secretField)
        solid(password)
        solid(otpLabel)
        // The scroll content (plain views) is not masked.
        val sb = ViewInspector.bounds(scroll, decor)
        assertTrue(bmp.getPixel((sb.centerX() * scale).toInt(), ((sb.top + 30) * scale).toInt()) != Color.rgb(0x9e, 0x9e, 0x9e))

        // A view the app masked.
        BugCapsuleExperience.mask(scroll)
        val masked = FrameRecorder.render(decor, true)!!
        assertEquals(Color.rgb(0x9e, 0x9e, 0x9e), masked.getPixel((sb.centerX() * scale).toInt(), ((sb.top + 30) * scale).toInt()))

        // The full recorder: one chunk, valid for the backend, no canaries.
        val stored = ArrayList<ByteArray>()
        val scheduler = TaskScheduler(FakeClock())
        val host = object : RecorderHost {
            override val maskAllText = true
            override val quality = 60
            override val fps = 2.0
            override val bufferMs = 30_000L
            override val sessionId = "6cd02d26-0077-4ecd-8d18-7b0b1e9511d1"
            override fun t(mono: Long) = 1234L
            override fun screenVisitId() = "2f1d0c3e-4b5a-4c6d-8e7f-90a1b2c3d4e5"
            private var idx = 0
            override fun nextChunkIndex() = idx++
            override fun store(gzipped: ByteArray, chunkIndex: Int): Boolean {
                stored.add(gzipped)
                return true
            }
            override fun active() = true
            override fun log(message: String) {}
        }
        val win = c.get().window
        val rec = FrameRecorder(host, scheduler, { win }, { true }, { 0L }, { _, _ -> }, { })
        rec.start(true)
        assertTrue(rec.captureNow(true))
        scheduler.drain()
        rec.checkpoint()
        scheduler.drain()
        val json = String(GZIPInputStream(stored.single().inputStream()).readBytes())
        Canaries.assertAbsent("chunk", json)
        val doc = J.obj(Json.parse(json))!!
        val data = J.obj(doc["data"])!!
        assertEquals(EaNormalize.sha256Hex(Json.stringify(data)), doc["sha256"])
        val frame = J.obj(J.list(data["frames"])!!.single())!!
        val jpeg = Base64.decode(frame["base64"] as String, Base64.DEFAULT)
        assertEquals(0xFF.toByte(), jpeg[0])
        assertEquals(0xD8.toByte(), jpeg[1])
        assertTrue(jpeg.size <= Ea.MAX_FRAME_BYTES)
        assertEquals(true, frame["masked"])
        ContractFixtures.write("chunk-android-frames-0.json", json)
        // Negative controls for the contract check: the backend must refuse these.
        ContractFixtures.write("reject-chunk-unmasked.json", json.replace("\"masked\":true", "\"masked\":false"))
        ContractFixtures.write("reject-chunk-not-jpeg.json", json.replace("\"base64\":\"/9j/", "\"base64\":\"iVBO"))

        // FLAG_SECURE: no frame at all.
        win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        assertFalse(rec.captureNow(true))
        assertEquals(1, rec.skippedSecure)
        rec.stop()
    }

    @Test
    fun missingPackageFailsClosed() {
        val missing = object : android.content.ContextWrapper(app) {
            override fun getPackageName() = "dev.bugcapsule.missing"
        }
        assertTrue(BugCapsuleExperience.requiresBridgeRecordingOwner(missing))
    }

    @Test
    fun markedHostCannotStartRecordingBeforeBridge() {
        initSdk()
        val pm = app.packageManager
        val pkg = pm.getPackageInfo(app.packageName, android.content.pm.PackageManager.GET_META_DATA)
        val info = requireNotNull(pkg.applicationInfo)
        val old = info.metaData
        try {
            info.metaData = android.os.Bundle().apply {
                putBoolean("dev.bugcapsule.REQUIRE_BRIDGE_RECORDING_OWNER", true)
            }
            shadowOf(pm).installPackage(pkg)
            val options = ExperienceOptions.builder().recordingEnabled(true).build()
            startEa(options)
            assertTrue(BugCapsuleExperience.recordingBlockedByBridge())
            assertFalse(BugCapsuleExperience.startedWith(options))
            BugCapsuleExperience.stop()
            BugCapsuleExperience.startFromBridge(options)
            assertFalse(BugCapsuleExperience.recordingBlockedByBridge())
            assertTrue(BugCapsuleExperience.startedWith(options))
        } finally {
            info.metaData = old
            shadowOf(pm).installPackage(pkg)
        }
    }

    @Test
    fun bridgeOwnershipTracksTheActualOptionsInstance() {
        initSdk()
        val bridge = ExperienceOptions.builder().recordingEnabled(true).build()
        val host = ExperienceOptions.builder().recordingEnabled(true).build()
        assertFalse(BugCapsuleExperience.startedWith(bridge))
        startEa(bridge)
        assertTrue(BugCapsuleExperience.startedWith(bridge))
        BugCapsuleExperience.start(host)
        assertFalse(BugCapsuleExperience.startedWith(host))
        assertTrue(BugCapsuleExperience.startedWith(bridge))
        BugCapsuleExperience.stop()
        assertFalse(BugCapsuleExperience.startedWith(bridge))
        startEa(host)
        assertFalse(BugCapsuleExperience.startedWith(bridge))
        assertTrue(BugCapsuleExperience.startedWith(host))
    }

    @Test
    fun structuralMasksKeepTouchTraversalAndFailClosed() {
        val activity = checkoutActivity().get()
        val container = object : LinearLayout(activity) {}
        val input = EditText(activity)
        container.addView(input)
        container.layout(0, 0, 300, 200)
        input.layout(0, 0, 80, 40)
        fun rects(): List<RectF> = mutableListOf<RectF>().also {
            assertTrue(ViewInspector.maskRects(container, true, it))
        }
        val full = RectF(0f, 0f, 300f, 200f)
        assertEquals(listOf(full), rects())
        var approved = false
        var throws = false
        ViewInspector.resolver = object : ExperienceViewResolver, ExperienceMaskContainerResolver {
            override fun handles(view: View) = false
            override fun element(view: View, x: Float, y: Float): ResolvedElement? = null
            override fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double? = null
            override fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>) = false
            override fun canInspectChildren(view: ViewGroup): Boolean {
                if (throws) error("unknown")
                return approved && view === container
            }
        }
        try {
            assertEquals(listOf(full), rects())
            approved = true
            assertEquals(listOf(RectF(0f, 0f, 80f, 40f)), rects())
            assertTrue(ViewInspector.hit(container, 5f, 5f) === input)
            throws = true
            assertFalse(ViewInspector.maskRects(container, true, mutableListOf()))
        } finally {
            ViewInspector.resolver = null
        }
    }

    @Test
    fun maskRegionsFailClosedWhenAResolverThrows() {
        val c = checkoutActivity()
        ViewInspector.resolver = object : ExperienceViewResolver {
            override fun handles(view: View) = view is ScrollView
            override fun element(view: View, x: Float, y: Float): ResolvedElement? = null
            override fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double? = null
            override fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>): Boolean = throw IllegalStateException("boom")
        }
        try {
            assertNull("no frame when masks are unknown", FrameRecorder.render(c.get().window.decorView, true))
        } finally {
            ViewInspector.resolver = null
        }
    }

    @Test
    fun recordingEndToEndThroughTheFacade() {
        initSdk()
        BugCapsuleExperience.setConsent(analytics = true, recording = true)
        startEa(ExperienceOptions.builder().recordingEnabled(true).build())
        val c = checkoutActivity()
        flush()
        assertEquals("recording", BugCapsuleExperience.status().recording)
        // Draw a change and let the recorder tick.
        pay.text = "Pay now"
        shadowOf(Looper.getMainLooper()).idleFor(1_200, TimeUnit.MILLISECONDS)
        c.pause().stop()
        idle()
        flush()
        Thread.sleep(200)
        flush()
        assertTrue("chunks uploaded after the batch", ea.chunks.isNotEmpty())
        for (ch in ea.chunks) Canaries.assertAbsent("chunk", ch)
        ea.chunks.take(2).forEachIndexed { i, ch -> ContractFixtures.write("chunk-android-facade-$i.json", ch) }
        ea.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-android-recording-$i.json", b) }
    }

    @Suppress("unused")
    private fun Bitmap.debug() = "${width}x$height"
}
