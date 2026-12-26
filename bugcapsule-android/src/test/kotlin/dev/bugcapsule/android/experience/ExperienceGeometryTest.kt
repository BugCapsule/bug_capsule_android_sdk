package dev.bugcapsule.android.experience

import android.app.Activity
import android.app.Application
import android.graphics.Color
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import dev.bugcapsule.android.BugCapsule
import dev.bugcapsule.android.BugCapsuleConfig
import dev.bugcapsule.android.core.CaptureMode
import dev.bugcapsule.android.core.J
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * EA-59 (r2-contract v0.13/v0.14, D133): mobile heatmap geometry on Android, through the real touch path
 * (`Window.Callback` → gestures → [ViewInspector] → engine → batch). A tap inside the innermost vertical scroll
 * container carries the window-frame `view {w, h, scrollY, docH}` and `pos.docY` (0..1); fixed chrome carries
 * neither; `ui.scroll` uses the container's frame and sends docH for vertical scrolls only. Synthetic views only:
 * every row shows a canary, which must never reach a key or a batch.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ExperienceGeometryTest {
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
        ViewInspector.resolver = null
    }

    // ------------------------------------------------------------------ harness

    private fun start() {
        transport.lastConfig = ConfigFetchResult.Fetched(
            RemoteCaptureConfig(true, 1.0, 5_000_000, true, emptyList(), 300, System.currentTimeMillis(), experience = BackendConfig.enabled()),
        )
        BugCapsule.testOverrides = BugCapsuleTestOverrides(root, transport)
        BugCapsule.init(
            app,
            BugCapsuleConfig.builder().mode(CaptureMode.QA).gitSha("abc123").backend("https://backend.test", "bci_test_key_000000000000000").build(),
        )
        awaitPrepared()
        BugCapsule.refreshRemoteConfig().get(5, TimeUnit.SECONDS)
        BugCapsuleExperience.testOverrides = ExperienceTestOverrides(transport = ea)
        BugCapsuleExperience.start(ExperienceOptions.defaults())
        flush()
        BugCapsuleExperience.setConsent(analytics = true)
        flush()
        check(BugCapsuleExperience.status().state == ExperienceState.ACTIVE) { "not active: ${BugCapsuleExperience.status()}" }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun flush() {
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
        idle()
        BugCapsuleExperience.flush().get(10, TimeUnit.SECONDS)
    }

    private fun activity(content: (Activity) -> View): ActivityController<Activity> {
        val c = Robolectric.buildActivity(Activity::class.java).setup()
        c.get().setContentView(content(c.get()))
        c.visible()
        idle()
        return c
    }

    private fun decor(a: Activity): View = a.window.decorView
    private fun density(a: Activity) = a.resources.displayMetrics.density

    private fun row(a: Activity, i: Int) = TextView(a).apply {
        text = "Row $i ${Canaries.SECRET}"
        setBackgroundColor(if (i % 2 == 0) Color.LTGRAY else Color.DKGRAY)
        isClickable = true
        setOnClickListener {}
    }

    private fun column(a: Activity, n: Int, rowPx: Int) = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        repeat(n) { i -> addView(row(a, i), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowPx)) }
    }

    private fun touch(a: Activity, action: Int, x: Float, y: Float, down: Long, at: Long) {
        val e = MotionEvent.obtain(down, at, action, x, y, 0)
        a.window.callback.dispatchTouchEvent(e)
        e.recycle()
    }

    /** A tap (or a long press with [holdMs] ≥ 500) at decor px (x, y). */
    private fun tapAt(a: Activity, x: Float, y: Float, holdMs: Long = 60) {
        val t = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, x, y, t, t)
        SystemClock.sleep(holdMs)
        touch(a, MotionEvent.ACTION_UP, x, y, t, t + holdMs)
        SystemClock.sleep(400)
    }

    private fun doubleTapAt(a: Activity, x: Float, y: Float) {
        var t = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, x, y, t, t)
        touch(a, MotionEvent.ACTION_UP, x, y, t, t + 40)
        SystemClock.sleep(120)
        t = SystemClock.uptimeMillis()
        touch(a, MotionEvent.ACTION_DOWN, x, y, t, t)
        touch(a, MotionEvent.ACTION_UP, x, y, t, t + 40)
        SystemClock.sleep(400)
    }

    private fun center(v: View, a: Activity): Pair<Float, Float> {
        val b = ViewInspector.bounds(v, decor(a))
        return b.centerX() to b.centerY()
    }

    private fun tapOn(a: Activity, v: View) {
        val (x, y) = center(v, a)
        tapAt(a, x, y)
    }

    /**
     * A drag along the axis at (x, y) seen by the SDK's touch hook only (the views get no events, so nothing
     * flings), then [scroll] sets the container's position exactly; reported once it settles.
     */
    private fun dragAt(a: Activity, x: Float, y: Float, vertical: Boolean, scroll: () -> Unit) {
        val hook = BugCapsule.runtimeOrNull()!!.experience!!
        val t = SystemClock.uptimeMillis()
        val (dx, dy) = if (vertical) 0f to 80f else 80f to 0f
        fun send(action: Int, px: Float, py: Float, at: Long) {
            val e = MotionEvent.obtain(t, at, action, px, py, 0)
            hook.onTouch(e, decor(a))
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, x + dx, y + dy, t)
        send(MotionEvent.ACTION_MOVE, x, y, t + 50)
        send(MotionEvent.ACTION_MOVE, x - dx, y - dy, t + 100)
        send(MotionEvent.ACTION_UP, x - dx, y - dy, t + 120)
        scroll()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(700, TimeUnit.MILLISECONDS)
    }

    private fun taps(type: String = "ui.tap") = ea.events().filter { it["type"] == type }
    private fun view(e: Map<String, Any?>) = J.obj(e["view"])
    private fun pos(e: Map<String, Any?>) = J.obj(e["pos"])!!
    private fun int(m: Map<String, Any?>, k: String) = (m[k] as Number).toInt()
    private fun docY(e: Map<String, Any?>) = (pos(e)["docY"] as Number).toDouble()

    /** Window frame of a tap: w and h of the decor (dp), the given scroll and docH, and docY of the touch. */
    private fun assertFrame(e: Map<String, Any?>, a: Activity, scrollPx: Float, docPx: Float, touchY: Float) {
        val d = density(a)
        val v = view(e) ?: error("no view on ${e["type"]}: $e")
        assertEquals((decor(a).width / d).toInt(), int(v, "w"))
        assertEquals((decor(a).height / d).toInt(), int(v, "h"))
        assertEquals((scrollPx / d).toInt(), int(v, "scrollY"))
        assertEquals((docPx / d).toInt(), int(v, "docH"))
        val expected = ((scrollPx + touchY) / docPx).toDouble()
        assertEquals("docY of ${e["type"]}", expected, docY(e), 1.5e-4)
        assertTrue(docY(e) in 0.0..1.0)
        for ((k, x) in v) assertTrue("view.$k is a number or the orientation", x is Number || k == "orientation")
    }

    private fun assertNoFrame(e: Map<String, Any?>) {
        assertNull("no view on fixed chrome: $e", e["view"])
        assertNull("no docY on fixed chrome: $e", pos(e)["docY"])
    }

    private fun assertNoText() {
        for (b in ea.batches) Canaries.assertAbsent("batch", b)
        for (t in ea.events().filter { (it["type"] as String).startsWith("ui.") }) {
            val key = J.obj(t["element"])?.get("key") as String?
            assertFalse("no row text in key $key", key?.contains("Row") == true)
        }
    }

    // ------------------------------------------------------------------ tests

    /** A ScrollView under a fixed header: taps, double taps and long presses carry the document frame. */
    @Test
    fun scrollViewTapsCarryTheWindowFrameAndChromeDoesNot() {
        start()
        lateinit var header: Button
        lateinit var scroll: ScrollView
        lateinit var content: LinearLayout
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                header = Button(a).apply { id = android.R.id.button1; text = "Back"; setOnClickListener {} }
                addView(header, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 80))
                content = column(a, 40, 60)
                scroll = ScrollView(a).apply { addView(content) }
                addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("feed")
        scroll.scrollTo(0, 900)
        idle()
        val docPx = (40 * 60 + decor(a).height - scroll.height).toFloat()
        val target = content.getChildAt(20)
        val (x, y) = center(target, a)
        tapAt(a, x, y)
        doubleTapAt(a, x, y)
        tapAt(a, x, y, holdMs = 700)
        tapOn(a, header)
        flush()

        val ts = taps()
        assertFrame(ts.first(), a, 900f, docPx, y)
        // The document y lands inside the tapped row (chrome above the list counts once).
        val top = ViewInspector.bounds(scroll, decor(a)).top
        val docRow = ((docY(ts.first()) * docPx - top) / 60).toInt()
        assertEquals(20, docRow)
        assertFrame(taps("ui.double_tap").single(), a, 900f, docPx, y)
        assertFrame(taps("ui.long_press").single(), a, 900f, docPx, y)
        assertNoFrame(ts.last())
        assertEquals("id/button1", J.obj(ts.last()["element"])!!["key"])
        assertNoText()
        ea.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-android-geometry-taps-$i.json", b) }
    }

    /** NestedScrollView with padding: the range includes the padding, so the end of the content is reach 1. */
    @Test
    fun nestedScrollViewCountsItsPadding() {
        start()
        lateinit var scroll: NestedScrollView
        lateinit var content: LinearLayout
        val c = activity { a ->
            content = column(a, 30, 50)
            scroll = NestedScrollView(a).apply { setPadding(0, 10, 0, 10); clipToPadding = false; addView(content) }
            scroll
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("list")
        val range = 30 * 50 + 20 - scroll.height
        scroll.scrollTo(0, range)
        idle()
        val (x, y) = center(content.getChildAt(29), a)
        tapAt(a, x, y)
        scroll.scrollTo(0, 300)
        idle()
        val (x2, y2) = center(content.getChildAt(10), a)
        tapAt(a, x2, y2)
        flush()
        val ts = taps()
        val docPx = (30 * 50 + 20 + decor(a).height - scroll.height).toFloat()
        assertFrame(ts[0], a, range.toFloat(), docPx, y)
        val t = view(ts[0])!!
        assertEquals(1.0, (int(t, "scrollY") + int(t, "h")).toDouble() / int(t, "docH"), 1.0 / int(t, "h"))
        assertFrame(ts[1], a, 300f, docPx, y2)
        assertNoText()
    }

    private class Rows(private val n: Int, private val rowPx: Int, private val horizontal: Boolean = false) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = n
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val tv = TextView(parent.context).apply { isClickable = true; setOnClickListener {} }
            tv.layoutParams = if (horizontal) RecyclerView.LayoutParams(rowPx, ViewGroup.LayoutParams.MATCH_PARENT) else RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowPx)
            return object : RecyclerView.ViewHolder(tv) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            (holder.itemView as TextView).text = "Row $position ${Canaries.SECRET}"
            holder.itemView.tag = position
        }
    }

    private fun recycler(a: Activity, n: Int, rowPx: Int, reverse: Boolean = false) = RecyclerView(a).apply {
        layoutManager = LinearLayoutManager(a, RecyclerView.VERTICAL, reverse)
        adapter = Rows(n, rowPx)
    }

    private fun childAtPosition(rv: RecyclerView, pos: Int): View = (0 until rv.childCount).map { rv.getChildAt(it) }.first { it.tag == pos }

    /** RecyclerView (vertical) with a horizontal carousel above it: the carousel is never a document. */
    @Test
    fun recyclerViewTapsUseTheVerticalListAndCarouselsAreNotDocuments() {
        start()
        lateinit var rv: RecyclerView
        lateinit var carousel: RecyclerView
        lateinit var outer: ScrollView
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                carousel = RecyclerView(a).apply { layoutManager = LinearLayoutManager(a, RecyclerView.HORIZONTAL, false); adapter = Rows(20, 120, horizontal = true) }
                // The carousel sits in a vertical page (outer) under the list.
                outer = ScrollView(a).apply { addView(LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; addView(carousel, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)); addView(View(a), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300)) }) }
                addView(outer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200))
                rv = recycler(a, 50, 60)
                addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("shop")
        rv.scrollBy(0, 900)
        outer.scrollTo(0, 40)
        idle()
        val row = childAtPosition(rv, 18)
        val (x, y) = center(row, a)
        tapAt(a, x, y)
        val (cx, cy) = center(childAtPosition(carousel, 0), a)
        tapAt(a, cx, cy)
        // A horizontal drag over the carousel: a scroll with the carousel's height and no docH.
        dragAt(a, ViewInspector.bounds(carousel, decor(a)).centerX(), cy, vertical = false) { carousel.scrollBy(240, 0) }
        flush()
        val ts = taps()
        val docPx = (50 * 60 + decor(a).height - rv.height).toFloat()
        assertFrame(ts[0], a, 900f, docPx, y)
        val top = ViewInspector.bounds(rv, decor(a)).top
        assertEquals(18, ((docY(ts[0]) * docPx - top) / 60).toInt())
        // Carousel tap: the outer vertical page is its document.
        val outerRange = 400 - outer.height
        assertFrame(ts[1], a, 40f, (outer.height + outerRange + decor(a).height - outer.height).toFloat(), cy)
        val scroll = ea.events().single { it["type"] == "ui.scroll" }
        val v = view(scroll)!!
        assertEquals((100 / density(a)).toInt(), int(v, "h"))
        assertNull(v["docH"])
        assertNull(v["scrollY"])
        assertNoText()
    }

    /** reverseLayout / stackFromEnd: scrollY, docY and maxDepth all count from the visual top. */
    @Test
    fun reversedRecyclerViewIsMeasuredFromTheVisualTop() {
        start()
        lateinit var rv: RecyclerView
        val c = activity { a -> recycler(a, 40, 50, reverse = true).also { rv = it } }
        val a = c.get()
        BugCapsuleExperience.setScreenName("chat")
        // Opens at item 0 (the visual bottom); scroll up by 600 px.
        val range = 40 * 50 - rv.height
        dragAt(a, ViewInspector.bounds(rv, decor(a)).centerX(), ViewInspector.bounds(rv, decor(a)).centerY(), vertical = true) { rv.scrollBy(0, -600) }
        val visualTop = range - 600
        val row = childAtPosition(rv, 12)
        val (x, y) = center(row, a)
        tapAt(a, x, y)
        flush()
        val tap = taps().single()
        val docPx = (40 * 50 + decor(a).height - rv.height).toFloat()
        assertFrame(tap, a, visualTop.toFloat(), docPx, y)
        // Position 12 is the 13th row from the bottom: visual row 40 - 1 - 12.
        assertEquals(27, ((docY(tap) * docPx - ViewInspector.bounds(rv, decor(a)).top) / 50).toInt())
        val scroll = ea.events().single { it["type"] == "ui.scroll" }
        val v = view(scroll)!!
        val d = density(a)
        assertEquals((rv.height / d).toInt(), int(v, "h"))
        assertEquals((visualTop / d).toInt(), int(v, "scrollY"))
        assertEquals((40 * 50 / d).toInt(), int(v, "docH"))
        val maxDepth = (J.obj(scroll["props"])!!["maxDepth"] as Number).toDouble()
        assertEquals((visualTop + rv.height).toDouble() / (40 * 50), maxDepth, 1e-3)
        assertEquals((int(v, "scrollY") + int(v, "h")).toDouble() / int(v, "docH"), maxDepth, 2.0 / int(v, "h"))
        ea.batches.forEachIndexed { i, b -> ContractFixtures.write("batch-android-geometry-reversed-$i.json", b) }
    }

    @Test
    fun stackFromEndRecyclerViewKeepsTheVisualFrame() {
        start()
        lateinit var rv: RecyclerView
        val c = activity { a ->
            RecyclerView(a).apply {
                layoutManager = LinearLayoutManager(a).apply { stackFromEnd = true }
                adapter = Rows(40, 50)
                rv = this
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("chat")
        idle()
        // stackFromEnd opens at the last item: the visual top offset is the whole range.
        val range = 40 * 50 - rv.height
        val row = childAtPosition(rv, 39)
        val (x, y) = center(row, a)
        tapAt(a, x, y)
        flush()
        val tap = taps().single()
        assertFrame(tap, a, range.toFloat(), (40 * 50 + decor(a).height - rv.height).toFloat(), y)
        assertEquals(1.0, (int(view(tap)!!, "scrollY") + int(view(tap)!!, "h")).toDouble() / int(view(tap)!!, "docH"), 1.0 / int(view(tap)!!, "h"))
    }

    private class Cells(private val n: Int, private val rowPx: Int) : BaseAdapter() {
        override fun getCount() = n
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? TextView ?: TextView(parent.context)).apply {
                text = "Row $position ${Canaries.SECRET}"
                layoutParams = android.widget.AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowPx)
            }
    }

    /** AbsListView (ListView, GridView): the frame is estimated from the visible rows, exact for equal rows. */
    @Test
    fun listAndGridViewsSendAnEstimatedDocument() {
        start()
        lateinit var list: ListView
        lateinit var grid: GridView
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                list = ListView(a).apply { divider = null; dividerHeight = 0; adapter = Cells(60, 40) }
                addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 210))
                grid = GridView(a).apply { numColumns = 2; adapter = Cells(31, 40) }
                addView(grid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 160))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("legacy")
        list.setSelectionFromTop(15, -20)
        grid.setSelection(10)
        idle()
        val listTop = ViewInspector.bounds(list, decor(a)).top
        tapAt(a, 20f, listTop + 100f)
        val gridTop = ViewInspector.bounds(grid, decor(a)).top
        tapAt(a, 20f, gridTop + 20f)
        dragAt(a, 20f, listTop + 100f, vertical = true) { list.setSelectionFromTop(30, 0); idle() }
        flush()
        val ts = taps()
        assertFrame(ts[0], a, (15 * 40 + 20).toFloat(), (60 * 40 + decor(a).height - list.height).toFloat(), listTop + 100f)
        val gridScroll = (grid.firstVisiblePosition / 2 * 40 - grid.getChildAt(0).top).toFloat()
        // 31 cells in 2 columns: 16 rows.
        assertFrame(ts[1], a, gridScroll, (16 * 40 + decor(a).height - grid.height).toFloat(), gridTop + 20f)
        val scroll = ea.events().single { it["type"] == "ui.scroll" }
        val v = view(scroll)!!
        assertEquals((210 / density(a)).toInt(), int(v, "h"))
        assertEquals((60 * 40 / density(a)).toInt(), int(v, "docH"))
        assertEquals(((30 * 40) / density(a)).toInt(), int(v, "scrollY"))
        // The visible end in px (a partly shown last row is not counted as a whole one).
        assertEquals((30 * 40 + 210).toDouble() / (60 * 40), (J.obj(scroll["props"])!!["maxDepth"] as Number).toDouble(), 1e-3)
        assertNoText()
    }

    /** Nested vertical containers: the innermost one that can scroll; a short inner one falls back to the outer. */
    @Test
    fun nestedVerticalContainersUseTheInnermostThatScrolls() {
        start()
        lateinit var outer: ScrollView
        lateinit var inner: ScrollView
        lateinit var short: ScrollView
        lateinit var innerContent: LinearLayout
        val c = activity { a ->
            outer = ScrollView(a).apply {
                addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    innerContent = column(a, 20, 50)
                    inner = ScrollView(a).apply { addView(innerContent) }
                    addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200))
                    short = ScrollView(a).apply { addView(column(a, 2, 40)) }
                    addView(short, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200))
                    addView(View(a), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1500))
                })
            }
            outer
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("nested")
        inner.scrollTo(0, 300)
        idle()
        val (x, y) = center(innerContent.getChildAt(8), a)
        tapAt(a, x, y)
        val sb = ViewInspector.bounds(short, decor(a))
        tapAt(a, sb.centerX(), sb.top + 20f)
        flush()
        val ts = taps()
        assertFrame(ts[0], a, 300f, (20 * 50 + decor(a).height - 200).toFloat(), y)
        val outerContent = 200 + 200 + 1500
        assertFrame(ts[1], a, 0f, (outerContent + decor(a).height - outer.height).toFloat(), sb.top + 20f)
    }

    /** At the end of the content, reach is 1 in both frames (tap: window, scroll: container). */
    @Test
    fun reachIsOneAtTheEndAndScrollUsesTheContainerFrame() {
        start()
        lateinit var scroll: ScrollView
        lateinit var content: LinearLayout
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                addView(Button(a).apply { text = "Top" }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100))
                content = column(a, 50, 45)
                scroll = ScrollView(a).apply { addView(content) }
                addView(scroll, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 300))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("end")
        val b = ViewInspector.bounds(scroll, decor(a))
        dragAt(a, b.centerX(), b.centerY(), vertical = true) { scroll.scrollTo(0, 50 * 45) }
        val (x, y) = center(content.getChildAt(49), a)
        tapAt(a, x, y)
        flush()
        val s = view(ea.events().single { it["type"] == "ui.scroll" })!!
        val d = density(a)
        assertEquals((300 / d).toInt(), int(s, "h"))
        assertEquals((50 * 45 / d).toInt(), int(s, "docH"))
        assertEquals(1.0, (int(s, "scrollY") + int(s, "h")).toDouble() / int(s, "docH"), 1.0 / int(s, "h"))
        assertEquals((decor(a).width / d).toInt(), int(s, "w"))
        val t = view(taps().single())!!
        assertEquals(1.0, (int(t, "scrollY") + int(t, "h")).toDouble() / int(t, "docH"), 1.0 / int(t, "h"))
    }

    /** Direction and rotation: the next tap and scroll carry the new layoutRev at once. */
    @Test
    fun rotationAndDirectionChangesApplyToTheNextInteraction() {
        // Views resolve RTL only in apps that declare RTL support.
        app.applicationInfo.flags = app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        start()
        lateinit var button: Button
        val build = { a: Activity ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                button = Button(a).apply { id = android.R.id.button1; text = "Pay"; setOnClickListener {} }
                addView(button, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 80))
            }
        }
        val c = activity(build)
        BugCapsuleExperience.setScreenName("checkout")
        tapOn(c.get(), button)
        decor(c.get()).layoutDirection = View.LAYOUT_DIRECTION_RTL
        idle() // the next frame resolves it
        tapOn(c.get(), button)
        decor(c.get()).layoutDirection = View.LAYOUT_DIRECTION_LTR
        idle() // the next frame resolves it
        tapOn(c.get(), button)
        RuntimeEnvironment.setQualifiers("w470dp-h320dp-land")
        // A rotation recreates the activity (no configChanges): the old one goes, a landscape one comes.
        c.pause().stop().destroy()
        val c2 = activity(build)
        BugCapsuleExperience.setScreenName("checkout")
        tapOn(c2.get(), button)
        flush()
        val revs = taps().map { it["layoutRev"] as String }
        assertEquals(4, revs.size)
        assertTrue("$revs", revs[0].contains(":ltr:portrait:"))
        assertTrue("$revs", revs[1].contains(":rtl:portrait:"))
        assertTrue("$revs", revs[2].contains(":ltr:portrait:"))
        assertTrue("$revs", revs[3].contains(":ltr:landscape:"))
        val d = decor(c2.get())
        assertTrue(d.width > d.height)
    }

    /**
     * D140 (r2-contract v0.15): layoutRev uses the screen's direction (the window decor), never the touched view's.
     * A forced-LTR phone or OTP field inside an RTL screen stays in the `rtl` layout, on taps and scrolls.
     */
    @Test
    fun aForcedLtrFieldInAnRtlScreenStaysInTheRtlLayout() {
        app.applicationInfo.flags = app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
        start()
        lateinit var otp: android.widget.EditText
        lateinit var ltrList: ScrollView
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                otp = android.widget.EditText(a).apply { setText(Canaries.OTP); layoutDirection = View.LAYOUT_DIRECTION_LTR; textDirection = View.TEXT_DIRECTION_LTR }
                addView(otp, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 80))
                ltrList = ScrollView(a).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; addView(column(a, 30, 50)) }
                addView(ltrList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        decor(a).layoutDirection = View.LAYOUT_DIRECTION_RTL
        idle()
        assertEquals(View.LAYOUT_DIRECTION_LTR, otp.layoutDirection)
        BugCapsuleExperience.setScreenName("verify")
        tapOn(a, otp)
        val b = ViewInspector.bounds(ltrList, decor(a))
        dragAt(a, b.centerX(), b.centerY(), vertical = true) { ltrList.scrollTo(0, 400) }
        val (x, y) = center((ltrList.getChildAt(0) as ViewGroup).getChildAt(12), a)
        tapAt(a, x, y)
        flush()
        val ui = ea.events().filter { (it["type"] as String).startsWith("ui.") }
        assertEquals(listOf("ui.tap", "ui.scroll", "ui.tap"), ui.map { it["type"] })
        for (e in ui) assertTrue("${e["type"]} ${e["layoutRev"]}", (e["layoutRev"] as String).contains(":rtl:"))
        assertTrue(ea.events().filter { it["type"] == "screen.view" }.last()["layoutRev"].toString().contains(":rtl:"))
        assertNoText()
    }

    private fun rtlApp() {
        app.applicationInfo.flags = app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL
    }

    private fun sendToHook(decorView: View, x: Float, y: Float) {
        val hook = BugCapsule.runtimeOrNull()!!.experience!!
        val t = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to t, MotionEvent.ACTION_UP to t + 50)) {
            val e = MotionEvent.obtain(t, at, action, x, y, 0)
            hook.onTouch(e, decorView)
            e.recycle()
        }
        SystemClock.sleep(400)
    }

    /**
     * D143: a dialog takes the direction of the screen under it, never its own decor's. Dialog windows are not
     * wrapped on Android (their taps are not captured, as before); a dialog decor reaching the touch hook still
     * gets the activity's direction.
     */
    @Test
    fun aDialogTapTakesTheDirectionOfTheScreenUnderIt() {
        rtlApp()
        start()
        lateinit var pay: Button
        val c = activity { a -> LinearLayout(a).apply { pay = Button(a).apply { id = android.R.id.button1; setOnClickListener {} }; addView(pay, ViewGroup.LayoutParams(-1, 80)) } }
        val a = c.get()
        decor(a).layoutDirection = View.LAYOUT_DIRECTION_RTL
        idle()
        BugCapsuleExperience.setScreenName("checkout")
        val dialog = android.app.Dialog(a)
        val ok = Button(a).apply { id = android.R.id.button2; setOnClickListener {} }
        dialog.setContentView(ok, ViewGroup.LayoutParams(300, 120))
        dialog.show()
        idle()
        val dd = dialog.window!!.decorView
        dd.layoutDirection = View.LAYOUT_DIRECTION_LTR
        idle()
        assertEquals(View.LAYOUT_DIRECTION_LTR, dd.layoutDirection)
        val ob = ViewInspector.bounds(ok, dd)
        // Through the dialog's own window: not captured.
        val t = SystemClock.uptimeMillis()
        for ((action, at) in listOf(MotionEvent.ACTION_DOWN to t, MotionEvent.ACTION_UP to t + 50)) {
            val e = MotionEvent.obtain(t, at, action, ob.centerX(), ob.centerY(), 0)
            dialog.window!!.callback.dispatchTouchEvent(e)
            e.recycle()
        }
        SystemClock.sleep(400)
        flush()
        assertTrue(taps().isEmpty())
        // A dialog decor at the hook: the screen's direction.
        sendToHook(dd, ob.centerX(), ob.centerY())
        flush()
        val tap = taps().single()
        assertEquals("id/button2", J.obj(tap["element"])!!["key"])
        assertTrue(tap["layoutRev"].toString(), tap["layoutRev"].toString().contains(":rtl:"))
        dialog.dismiss()
    }

    private fun fragmentActivity(): androidx.fragment.app.FragmentActivity {
        val c = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val a = c.get()
        a.setContentView(FrameLayout(a).apply { id = android.R.id.custom })
        c.visible()
        decor(a).layoutDirection = View.LAYOUT_DIRECTION_RTL
        idle()
        return a
    }

    private fun key(e: Map<String, Any?>) = e["screenKey"].toString()

    /** D143: nested hosts (a child fragment with a forced-LTR root, like a pager page): every event is the screen's, in rtl. */
    @Test
    fun nestedHostsTakeTheVisibleScreensDirectionOnEveryEvent() {
        rtlApp()
        start()
        val a = fragmentActivity()
        a.supportFragmentManager.beginTransaction().add(android.R.id.custom, Ea59HomeFragment()).commitNow()
        idle()
        val page = (a.supportFragmentManager.fragments.single() as Ea59HomeFragment).childFragmentManager.fragments.single() as Ea59PageFragment
        val root = page.requireView()
        assertEquals(View.LAYOUT_DIRECTION_LTR, root.layoutDirection)
        tapOn(a, root.findViewById(android.R.id.button2))
        val list = root.findViewById<ScrollView>(android.R.id.list)
        val b = ViewInspector.bounds(list, decor(a))
        dragAt(a, b.centerX(), b.centerY(), vertical = true) { list.scrollTo(0, 300) }
        flush()
        val evs = ea.events()
        val home = evs.last { it["type"] == "screen.view" }
        assertTrue(key(home), key(home).contains("Home"))
        val ui = evs.filter { (it["type"] as String).startsWith("ui.") }
        assertEquals(listOf("ui.tap", "ui.scroll"), ui.map { it["type"] })
        for (e in ui + home) {
            assertTrue("${e["type"]} ${e["layoutRev"]}", e["layoutRev"].toString().contains(":rtl:"))
            assertEquals(key(home), key(e))
        }
    }

    /** D143: hidden fragments and gone or invisible views never own taps or screen keys. */
    @Test
    fun hiddenFragmentsAndGoneViewsNeverOwnTapsOrScreens() {
        start()
        val a = fragmentActivity()
        val fm = a.supportFragmentManager
        val home = Ea59HomeFragment()
        fm.beginTransaction().add(android.R.id.custom, home).commitNow()
        val other = Ea59OtherFragment()
        fm.beginTransaction().add(android.R.id.custom, other).hide(home).commitNow()
        idle()
        tapOn(a, other.requireView().findViewById(android.R.id.button3))
        // hide()/show() resumes nothing: the tap still belongs to the shown fragment.
        fm.beginTransaction().hide(other).show(home).commitNow()
        idle()
        val homeButton = home.requireView().findViewById<View>(android.R.id.button1)
        tapOn(a, homeButton)
        // Added hidden: never a screen.
        val hidden = Ea59HiddenFragment()
        fm.beginTransaction().add(android.R.id.custom, hidden).hide(hidden).commitNow()
        // A gone and an invisible overlay over the home button: the button gets the taps.
        val container = a.findViewById<FrameLayout>(android.R.id.custom)
        for (vis in listOf(View.GONE, View.INVISIBLE)) {
            val overlay = Button(a).apply { id = android.R.id.button3; visibility = vis; setOnClickListener {} }
            container.addView(overlay, FrameLayout.LayoutParams(-1, -1))
            idle()
            tapOn(a, homeButton)
            container.removeView(overlay)
        }
        flush()
        val evs = ea.events()
        val screens = evs.filter { it["type"] == "screen.view" }.map { key(it) }
        assertFalse(screens.toString(), screens.any { it.contains("Hidden") })
        val ts = taps()
        assertEquals(4, ts.size)
        assertTrue(key(ts[0]), key(ts[0]).contains("Other"))
        assertEquals("id/button3", J.obj(ts[0]["element"])!!["key"])
        for (t in ts.drop(1)) {
            assertTrue(key(t), key(t).contains("Home"))
            assertEquals("id/button1", J.obj(t["element"])!!["key"])
        }
    }

    /**
     * EA-59b (QA EA-60b F-1): a resumed fragment in an INVISIBLE or GONE container never owns the screen key
     * (`Fragment.isVisible` and `getGlobalVisibleRect` stay true there); switching panes by visibility moves the
     * screen with the visible pane, and a fragment resumed inside an already GONE container is never a screen.
     */
    @Test
    fun fragmentsInInvisibleOrGoneContainersNeverOwnTheScreen() {
        start()
        val c = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val a = c.get()
        lateinit var pane1: FrameLayout
        lateinit var pane2: FrameLayout
        lateinit var pane3: FrameLayout
        a.setContentView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            pane1 = FrameLayout(a).apply { id = android.R.id.widget_frame }
            pane2 = FrameLayout(a).apply { id = android.R.id.custom }
            pane3 = FrameLayout(a).apply { id = android.R.id.tabcontent; visibility = View.GONE }
            addView(pane1, ViewGroup.LayoutParams(-1, 200))
            addView(pane2, ViewGroup.LayoutParams(-1, 200))
            addView(pane3, ViewGroup.LayoutParams(-1, 200))
        })
        c.visible()
        idle()
        val fm = a.supportFragmentManager
        val home = Ea59HomeFragment()
        fm.beginTransaction().add(android.R.id.widget_frame, home).commitNow()
        val other = Ea59OtherFragment()
        fm.beginTransaction().add(android.R.id.custom, other).commitNow()
        idle()
        val homeButton = home.requireView().findViewById<View>(android.R.id.button1)
        val otherButton = other.requireView().findViewById<View>(android.R.id.button3)
        // 1. Other's container INVISIBLE, then GONE: a tap on Home belongs to Home.
        pane2.visibility = View.INVISIBLE
        idle()
        assertTrue("stale: isVisible stays true", other.isVisible)
        tapOn(a, homeButton)
        pane2.visibility = View.GONE
        idle()
        tapOn(a, homeButton)
        // 2. Switch panes by visibility: Other shown, Home's container GONE.
        pane2.visibility = View.VISIBLE
        pane1.visibility = View.GONE
        idle()
        tapOn(a, otherButton)
        // 3. And back, with Other's container INVISIBLE.
        pane1.visibility = View.VISIBLE
        pane2.visibility = View.INVISIBLE
        idle()
        tapOn(a, homeButton)
        // 4. Resumed inside an already GONE container: never a screen.
        val hid = Ea59HiddenFragment()
        fm.beginTransaction().add(android.R.id.tabcontent, hid).commitNow()
        idle()
        assertFalse(hid.requireView().isShown)
        tapOn(a, homeButton)
        flush()
        val ts = taps()
        assertEquals(5, ts.size)
        val keys = ts.map { key(it) to J.obj(it["element"])!!["key"] }
        val expected = listOf("Home" to "id/button1", "Home" to "id/button1", "Other" to "id/button3", "Home" to "id/button1", "Home" to "id/button1")
        for ((i, e) in expected.withIndex()) {
            assertTrue("$keys", keys[i].first.contains(e.first))
            assertEquals("$keys", e.second, keys[i].second)
        }
        val screens = ea.events().filter { it["type"] == "screen.view" }.map { key(it) }
        assertFalse(screens.toString(), screens.any { it.contains("Hidden") })
    }

    // ------------------------------------------------------------- EA-59c: repeated rows (r2-contract v0.16)

    private fun el(e: Map<String, Any?>) = J.obj(e["element"])!!
    private fun elKey(e: Map<String, Any?>) = el(e)["key"] as String

    /** No index, adapter position, per-row id or text in a template key; only structural steps and `*`. */
    private fun assertTemplate(key: String) {
        assertTrue(key, key.contains("[*]"))
        for (bad in listOf("Row", "Buy", "title", "button1", "button2", "button3", "secret")) assertFalse("$bad in $key", key.contains(bad))
        assertFalse(key, Regex("\\[[1-9][0-9]+]").containsMatchIn(key))
    }

    /** A feed row: a LinearLayout with a title (shared id) and a Button whose id changes with the adapter row. */
    private class FeedRows(private val n: Int, private val rowPx: Int, private val clickableRows: Boolean = true) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val ids = intArrayOf(android.R.id.button1, android.R.id.button2, android.R.id.button3)
        override fun getItemCount() = n
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val c = parent.context
            val row = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL
                if (clickableRows) setOnClickListener {}
                addView(TextView(c).apply { id = android.R.id.title }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(FrameLayout(c).apply { addView(Button(c).apply { setOnClickListener {} }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) },
                    LinearLayout.LayoutParams(120, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowPx)
            return object : RecyclerView.ViewHolder(row) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = holder.itemView as ViewGroup
            row.tag = position
            (row.getChildAt(0) as TextView).text = "Row $position ${Canaries.SECRET}"
            ((row.getChildAt(1) as ViewGroup).getChildAt(0) as Button).apply { id = ids[position % 3]; text = "Buy $position" }
        }
    }

    private fun scrollTo(rv: RecyclerView, y: Int) {
        rv.scrollBy(0, y - rv.computeVerticalScrollOffset())
        idle()
    }

    private fun firstVisible(rv: RecyclerView) = (rv.layoutManager as LinearLayoutManager).findFirstCompletelyVisibleItemPosition()

    private fun buy(rv: RecyclerView, pos: Int) = ((childAtPosition(rv, pos) as ViewGroup).getChildAt(1) as ViewGroup).getChildAt(0)

    /**
     * QA EA-60b F-2: a 100-row RecyclerView tapped at four offsets (views recycled) gives one row template key,
     * `repeated`, and docY still on the tapped adapter row. A control inside the row has its own key below `*`;
     * a per-row id or text never reaches the key. The button outside the list is unchanged.
     */
    @Test
    fun recycledRowsShareOneTemplateKeyAcrossScrollAndRecycling() {
        start()
        lateinit var rv: RecyclerView
        lateinit var cta: Button
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                cta = Button(a).apply { id = android.R.id.button3; setOnClickListener {} }
                addView(cta, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 80))
                rv = RecyclerView(a).apply { id = android.R.id.list; layoutManager = LinearLayoutManager(a); adapter = FeedRows(100, 60) }
                addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("feed")
        val created = HashSet<View>()
        val tapped = ArrayList<Int>()
        for (s in listOf(0, 1200, 2400, 3600)) {
            scrollTo(rv, s)
            val p = firstVisible(rv) + 2
            val row = childAtPosition(rv, p) as ViewGroup
            created.add(row)
            tapOn(a, row.getChildAt(0))
            tapped.add(p)
        }
        assertTrue("rows were recycled: $created", created.size >= 2)
        val p1 = firstVisible(rv) + 1
        tapOn(a, buy(rv, p1))
        scrollTo(rv, 600)
        val p2 = firstVisible(rv).let { if (it % 3 == p1 % 3) it + 1 else it }
        tapOn(a, buy(rv, p2))
        tapOn(a, cta)
        flush()
        val ts = taps()
        assertEquals(7, ts.size)
        assertEquals(listOf("id/list>LinearLayout[*]"), ts.take(4).map(::elKey).distinct())
        assertEquals(listOf("id/list>LinearLayout[*]>FrameLayout[0]>Button[0]"), ts.subList(4, 6).map(::elKey).distinct())
        for (t in ts.take(6)) {
            assertEquals(true, el(t)["repeated"])
            assertEquals(true, el(t)["interactive"])
            assertTemplate(elKey(t))
        }
        val docPx = (100 * 60 + decor(a).height - rv.height).toFloat()
        val top = ViewInspector.bounds(rv, decor(a)).top
        ts.take(4).forEachIndexed { i, t -> assertEquals(tapped[i], ((docY(t) * docPx - top) / 60).toInt()) }
        assertEquals(4, ts.take(4).map(::docY).distinct().size)
        assertEquals("id/button3", elKey(ts[6]))
        assertNull(el(ts[6])["repeated"])
        assertNoText()
    }

    /**
     * Item-click lists (rows not clickable): a ListView and a GridView report the tapped row, not the list, and
     * mark it interactive. A ListView header is not a row; a RecyclerView whose rows handle no click gives the row.
     */
    @Test
    fun itemClickListsReportTheTappedRowNotTheList() {
        start()
        lateinit var list: ListView
        lateinit var grid: GridView
        lateinit var header: TextView
        lateinit var rv: RecyclerView
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                header = TextView(a).apply { text = "Header" }
                list = ListView(a).apply {
                    id = android.R.id.list
                    divider = null
                    dividerHeight = 0
                    addHeaderView(header, null, false)
                    adapter = Cells(60, 40)
                    setOnItemClickListener { _, _, _, _ -> }
                }
                addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 150))
                grid = GridView(a).apply { numColumns = 2; adapter = Cells(31, 40); setOnItemClickListener { _, _, _, _ -> } }
                addView(grid, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100))
                rv = RecyclerView(a).apply { id = android.R.id.list_container; layoutManager = LinearLayoutManager(a); adapter = FeedRows(40, 50, clickableRows = false) }
                addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("legacy")
        tapOn(a, header)
        tapOn(a, list.getChildAt(2))
        list.setSelectionFromTop(30, 0)
        grid.setSelection(10)
        idle()
        tapOn(a, list.getChildAt(1))
        val gb = ViewInspector.bounds(grid, decor(a))
        tapAt(a, gb.right - 20f, gb.top + 20f)
        tapAt(a, gb.left + 20f, gb.top + 60f)
        tapOn(a, (childAtPosition(rv, 1) as ViewGroup).getChildAt(0))
        scrollTo(rv, 900)
        tapOn(a, (childAtPosition(rv, firstVisible(rv)) as ViewGroup).getChildAt(0))
        flush()
        val ts = taps()
        assertEquals(ts.map(::elKey).toString(), 7, ts.size)
        // A header is not a row: unchanged (the clickable list, as before EA-59c).
        assertEquals("id/list", elKey(ts[0]))
        assertNull(el(ts[0])["repeated"])
        assertEquals(listOf("id/list>TextView[*]"), ts.subList(1, 3).map(::elKey).distinct())
        val gridKey = elKey(ts[3])
        assertTrue(gridKey, gridKey.endsWith(">GridView[0]>TextView[*]"))
        assertEquals(gridKey, elKey(ts[4]))
        for (t in ts.subList(1, 5)) {
            assertEquals(true, el(t)["repeated"])
            assertEquals("item click: the row is interactive", true, el(t)["interactive"])
            assertEquals("TextView", el(t)["tag"])
            assertTemplate(elKey(t))
        }
        assertEquals(listOf("id/list_container>LinearLayout[*]"), ts.subList(5, 7).map(::elKey).distinct())
        for (t in ts.subList(5, 7)) {
            assertEquals(true, el(t)["repeated"])
            assertEquals(false, el(t)["interactive"])
        }
        assertNoText()
    }

    /**
     * A carousel (RecyclerView) inside a feed row: its items get a template on both levels. A list inside a
     * ViewPager2 page holds pages, not rows; a LinearLayout in a ScrollView (D153 b) keeps its keys, unflagged.
     */
    @Test
    fun nestedListsAreTemplatesAndNonRecycledContainersKeepTheirKeys() {
        start()
        lateinit var feed: RecyclerView
        lateinit var pages: RecyclerView
        lateinit var column: LinearLayout
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                feed = RecyclerView(a).apply {
                    id = android.R.id.list
                    layoutManager = LinearLayoutManager(a)
                    adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                        override fun getItemCount() = 20
                        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                            val row = LinearLayout(parent.context).apply {
                                addView(RecyclerView(parent.context).apply { layoutManager = LinearLayoutManager(parent.context, RecyclerView.HORIZONTAL, false); adapter = Rows(10, 150, horizontal = true) },
                                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                            }
                            row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
                            return object : RecyclerView.ViewHolder(row) {}
                        }
                        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) { holder.itemView.tag = position }
                    }
                }
                addView(feed, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 200))
                val pager = androidx.viewpager2.widget.ViewPager2(a)
                pages = RecyclerView(a).apply { layoutManager = LinearLayoutManager(a, RecyclerView.HORIZONTAL, false); adapter = Rows(3, 200, horizontal = true) }
                pager.addView(pages, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                addView(pager, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100))
                column = column(a, 10, 40)
                addView(ScrollView(a).apply { addView(column) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("home")
        val carousel = { p: Int -> (childAtPosition(feed, p) as ViewGroup).getChildAt(0) as RecyclerView }
        tapOn(a, carousel(0).getChildAt(1))
        carousel(1).scrollBy(300, 0)
        idle()
        tapOn(a, carousel(1).getChildAt(0))
        tapOn(a, pages.getChildAt(0))
        tapOn(a, column.getChildAt(1))
        tapOn(a, column.getChildAt(2))
        flush()
        val ts = taps()
        assertEquals(ts.map(::elKey).toString(), 5, ts.size)
        assertEquals(listOf("id/list>LinearLayout[*]>ViewGroup[0]>TextView[*]"), ts.take(2).map(::elKey).distinct())
        for (t in ts.take(2)) assertEquals(true, el(t)["repeated"])
        val structural = listOf(pages.getChildAt(0), column.getChildAt(1), column.getChildAt(2)).map(ViewInspector::keyOf)
        assertEquals(structural, ts.drop(2).map(::elKey))
        assertTrue(structural[2], structural[2].endsWith("LinearLayout[0]>TextView[2]"))
        for (t in ts.drop(2)) assertNull("not a repeated row: $t", el(t)["repeated"])
        assertNoText()
    }

    /** A control deep inside a row keeps the 6 steps nearest it below `*` (the key stays short and text-free). */
    @Test
    fun aDeepControlInARowKeepsTheSixNearestSteps() {
        start()
        lateinit var rv: RecyclerView
        val c = activity { a ->
            RecyclerView(a).apply {
                id = android.R.id.list
                layoutManager = LinearLayoutManager(a)
                adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                    override fun getItemCount() = 20
                    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                        val row = LinearLayout(parent.context)
                        var cur: ViewGroup = row
                        repeat(7) { cur = FrameLayout(parent.context).also { f -> cur.addView(f, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) } }
                        cur.addView(Button(parent.context).apply { setOnClickListener {} }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        row.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 80)
                        return object : RecyclerView.ViewHolder(row) {}
                    }
                    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) { holder.itemView.tag = position }
                }
                rv = this
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("deep")
        tapOn(a, childAtPosition(rv, 1))
        flush()
        assertEquals("id/list>LinearLayout[*]" + ">FrameLayout[0]".repeat(5) + ">Button[0]", elKey(taps().single()))
    }

    /** A resolver element (Compose) keeps its `repeated` flag; a Compose host inside an adapter row is a row. */
    @Test
    fun resolverRowsAreFlaggedAndHostsInsideRowsUseTheTemplate() {
        start()
        lateinit var host: FrameLayout
        lateinit var rv: RecyclerView
        val hosts = HashSet<View>()
        var tagged = false
        ViewInspector.resolver = object : ExperienceViewResolver {
            override fun handles(view: View) = view === host || view in hosts
            override fun element(view: View, x: Float, y: Float) =
                if (view === host) ResolvedElement("tag/feed>*>1", "Compose", "button", 0f, 0f, 10f, 10f, true, repeatable = false, sensitive = false, repeated = true)
                else ResolvedElement(if (tagged) "tag/row-77" else "compose>0", "Compose", "button", 0f, 0f, 10f, 10f, true)
            override fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double? = null
            override fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>) = true
        }
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                host = FrameLayout(a)
                addView(host, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100))
                rv = RecyclerView(a).apply {
                    id = android.R.id.list
                    layoutManager = LinearLayoutManager(a)
                    adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                        override fun getItemCount() = 30
                        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                            val h = FrameLayout(parent.context).also { hosts.add(it) }
                            h.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 60)
                            return object : RecyclerView.ViewHolder(h) {}
                        }
                        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) { holder.itemView.tag = position }
                    }
                }
                addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("compose")
        tapOn(a, host)
        tapOn(a, childAtPosition(rv, 2))
        tagged = true
        scrollTo(rv, 600)
        tapOn(a, childAtPosition(rv, firstVisible(rv)))
        flush()
        val ts = taps()
        assertEquals(3, ts.size)
        assertEquals("tag/feed>*>1", elKey(ts[0]))
        assertEquals(true, el(ts[0])["repeated"])
        assertEquals("id/list>FrameLayout[*]>compose>0", elKey(ts[1]))
        assertEquals("a per-row tag inside a row is dropped", "id/list>FrameLayout[*]", elKey(ts[2]))
        for (t in ts.drop(1)) assertEquals(true, el(t)["repeated"])
    }

    /** EA-59b: an off-screen page (legacy pager style: resumed, shown, outside the window) never owns the screen. */
    @Test
    fun anOffscreenPageNeverOwnsTheScreen() {
        start()
        val c = Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).setup()
        val a = c.get()
        val w = a.resources.displayMetrics.widthPixels
        a.setContentView(android.widget.HorizontalScrollView(a).apply {
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(FrameLayout(a).apply { id = android.R.id.widget_frame }, ViewGroup.LayoutParams(w, 300))
                addView(FrameLayout(a).apply { id = android.R.id.custom }, ViewGroup.LayoutParams(w, 300))
            })
        })
        c.visible()
        idle()
        val fm = a.supportFragmentManager
        val home = Ea59HomeFragment()
        fm.beginTransaction().add(android.R.id.widget_frame, home).commitNow()
        val other = Ea59OtherFragment()
        fm.beginTransaction().add(android.R.id.custom, other).commitNow()
        idle()
        assertTrue(other.requireView().isShown)
        tapOn(a, home.requireView().findViewById(android.R.id.button1))
        flush()
        val t = taps().single()
        assertTrue(key(t), key(t).contains("Home"))
    }

    /** A resolver (Compose) frame is mapped into the window; no frame (lazy lists) or a throwing resolver: no docY. */
    @Test
    fun resolverFramesAreMappedAndFailClosed() {
        start()
        lateinit var host: FrameLayout
        lateinit var header: View
        var frame: ResolvedScrollFrame? = ResolvedScrollFrame(top = 40f, height = 300f, offset = 700f, range = 1200f)
        var boom = false
        ViewInspector.resolver = object : ExperienceViewResolver {
            override fun handles(view: View) = view === host
            override fun element(view: View, x: Float, y: Float) = ResolvedElement("tag/row", "Compose", "button", 0f, y - 10, view.width.toFloat(), y + 10, true)
            override fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double? = null
            override fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>) = true
            override fun docFrame(view: View, x: Float, y: Float): ResolvedScrollFrame? {
                if (boom) error("boom")
                return frame
            }
        }
        val c = activity { a ->
            LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                header = View(a)
                addView(header, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 60))
                host = FrameLayout(a)
                addView(host, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 400))
            }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("compose")
        val hb = ViewInspector.bounds(host, decor(a))
        tapAt(a, hb.centerX(), hb.top + 150f)
        frame = null
        tapAt(a, hb.centerX(), hb.top + 150f)
        boom = true
        tapAt(a, hb.centerX(), hb.top + 150f)
        boom = false
        // Overscroll positions (past either end) count as the edge.
        frame = ResolvedScrollFrame(top = 40f, height = 300f, offset = 1500f, range = 1200f)
        tapAt(a, hb.centerX(), hb.top + 150f)
        frame = ResolvedScrollFrame(top = 40f, height = 300f, offset = -80f, range = 1200f)
        tapAt(a, hb.centerX(), hb.top + 150f)
        flush()
        val ts = taps()
        assertEquals(5, ts.size)
        val docPx = (300 + 1200 + decor(a).height - 300).toFloat()
        assertFrame(ts[0], a, 700f, docPx, hb.top + 150f)
        assertEquals("tag/row", J.obj(ts[0]["element"])!!["key"])
        assertNoFrame(ts[1])
        assertNoFrame(ts[2])
        assertFrame(ts[3], a, 1200f, docPx, hb.top + 150f)
        assertFrame(ts[4], a, 0f, docPx, hb.top + 150f)
    }

    /** Short content: docH is the window and docY the viewport y (never a document shorter than the window). */
    @Test
    fun shortContentGivesTheWindowAsTheDocument() {
        start()
        lateinit var content: LinearLayout
        val c = activity { a ->
            content = column(a, 3, 50)
            ScrollView(a).apply { addView(content) }
        }
        val a = c.get()
        BugCapsuleExperience.setScreenName("short")
        val (x, y) = center(content.getChildAt(1), a)
        tapAt(a, x, y)
        flush()
        val t = taps().single()
        val v = view(t)
        assertNotNull(v)
        assertEquals(int(v!!, "h"), int(v, "docH"))
        assertEquals(0, int(v, "scrollY"))
        assertEquals((y / decor(a).height).toDouble(), docY(t), 1.5e-4)
        assertTrue(abs(docY(t) - (pos(t)["y"] as Number).toDouble()) < 2e-4)
    }
}

/** EA-59 engine rules (JVM): the tap's frame is sent whole or not at all, and the gesture-time layout wins. */
class ExperienceGeometryEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun el() = linkedMapOf<String, Any?>("key" to "id/row", "tag" to "TextView", "interactive" to true)
    private val frame = linkedMapOf<String, Any?>("w" to 411, "h" to 891, "dpr" to 2.625, "orientation" to "portrait", "scrollY" to 1200, "docH" to 4000)

    @Test
    fun viewAndDocYAreSentOnlyTogether() {
        val r = EngineRig(tmp.newFolder()).start()
        r.screen("feed")
        r.engine.interaction("ui.tap", EaTarget(el(), 0.5, 0.4, view = frame, docY = 0.3891), null, r.m(), r.w())
        r.engine.interaction("ui.tap", EaTarget(el(), 0.5, 0.4, view = frame, docY = null), null, r.m(), r.w())
        r.engine.interaction("ui.tap", EaTarget(el(), 0.5, 0.4, view = linkedMapOf("w" to 411, "h" to 891), docY = 0.4), null, r.m(), r.w())
        r.engine.interaction("ui.long_press", EaTarget(el(), 0.5, 0.4, view = frame, docY = 1.7), mapOf("durationMs" to 600L), r.m(), r.w())
        r.flush()
        val ts = r.transport.events().filter { (it["type"] as String).startsWith("ui.") }
        assertEquals(4, ts.size)
        assertEquals(frame.toString(), J.obj(ts[0]["view"]).toString())
        assertEquals(0.3891, (J.obj(ts[0]["pos"])!!["docY"] as Number).toDouble(), 0.0)
        for (t in ts.subList(1, 3)) {
            assertNull(t["view"])
            assertNull(J.obj(t["pos"])!!["docY"])
        }
        assertEquals("clamped to 0..1", 1.0, (J.obj(ts[3]["pos"])!!["docY"] as Number).toDouble(), 0.0)
    }

    @Test
    fun theGestureLayoutWinsOverALaterHostRead() {
        val r = EngineRig(tmp.newFolder(), ExperienceOptions.builder().layoutVersion("v2").build()).start()
        r.screen("checkout")
        // Read at the gesture: landscape RTL; the host (read later on the EA thread) still says portrait LTR.
        r.engine.interaction("ui.tap", EaTarget(el(), 0.5, 0.4, layout = EaLayout(891, 411, "rtl")), null, r.m(), r.w())
        r.engine.scroll(0.5, linkedMapOf("w" to 891, "h" to 300), r.m(), r.w(), EaLayout(891, 411, "rtl"))
        r.tap()
        r.flush()
        val ui = r.transport.events().filter { (it["type"] as String).startsWith("ui.") }
        assertEquals(listOf("v2:rtl:landscape:<1024", "v2:rtl:landscape:<1024", "v2:ltr:portrait:<480"), ui.map { it["layoutRev"] })
    }
}

/** EA-59 test screens (synthetic). */
class Ea59HomeFragment : androidx.fragment.app.Fragment() {
    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(Button(context).apply { id = android.R.id.button1; text = "Home"; setOnClickListener {} }, ViewGroup.LayoutParams(-1, 80))
            addView(FrameLayout(context).apply { id = android.R.id.list_container }, ViewGroup.LayoutParams(-1, 300))
        }

    override fun onViewCreated(view: View, state: android.os.Bundle?) {
        if (childFragmentManager.fragments.isEmpty()) childFragmentManager.beginTransaction().add(android.R.id.list_container, Ea59PageFragment()).commitNow()
    }
}

class Ea59PageFragment : androidx.fragment.app.Fragment() {
    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            addView(Button(context).apply { id = android.R.id.button2; text = "Page"; setOnClickListener {} }, ViewGroup.LayoutParams(-1, 60))
            addView(ScrollView(context).apply {
                id = android.R.id.list
                addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; repeat(20) { addView(View(context), ViewGroup.LayoutParams(-1, 50)) } })
            }, ViewGroup.LayoutParams(-1, 200))
        }
}

class Ea59OtherFragment : androidx.fragment.app.Fragment() {
    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        LinearLayout(requireContext()).apply {
            setBackgroundColor(Color.WHITE)
            addView(Button(context).apply { id = android.R.id.button3; text = "Other"; setOnClickListener {} }, ViewGroup.LayoutParams(-1, 80))
        }
}

class Ea59HiddenFragment : androidx.fragment.app.Fragment() {
    override fun onCreateView(inflater: android.view.LayoutInflater, container: ViewGroup?, state: android.os.Bundle?): View =
        LinearLayout(requireContext()).apply { addView(Button(context).apply { text = "Hidden"; setOnClickListener {} }, ViewGroup.LayoutParams(-1, 80)) }
}
