package dev.bugcapsule.compose

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.bugcapsule.android.experience.ResolvedElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * EA-59c (r2-contract v0.16): Compose lazy items (LazyColumn, LazyRow, LazyVerticalGrid) are repeated rows with
 * a template key: the item's index is `*`, and no test tag at or below the item (per-item tags) is used. A pager's
 * pages and non-lazy content keep their keys. Lazy lists still give no document frame (D147 d). Synthetic content.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposeRowsTest {
    private lateinit var activity: ComponentActivity

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun find(v: View): View? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
        return null
    }

    private val d get() = activity.resources.displayMetrics.density

    private fun at(view: View, xDp: Float, yDp: Float): ResolvedElement = ComposeExperienceResolver.element(view, xDp * d, yDp * d) ?: error("no element at $xDp,$yDp")

    private fun assertTemplate(e: ResolvedElement) {
        assertTrue(e.key, e.repeated)
        assertTrue(e.key, e.key.contains("*"))
        for (bad in listOf("row-", "fav-", "chip-", "Row", "Chip", "Cell", "Item")) assertFalse("$bad in ${e.key}", e.key.contains(bad))
    }

    @Test
    fun lazyItemsAreRepeatedRowsWithOneTemplateKey() {
        val feed = LazyListState()
        val chips = LazyListState()
        val grid = LazyGridState()
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(40.dp).testTag("cta").clickable {})
                LazyColumn(Modifier.fillMaxWidth().height(150.dp).testTag("feed"), state = feed) {
                    items(100) { i ->
                        Row(Modifier.fillMaxWidth().height(50.dp).testTag("row-$i").clickable {}) {
                            BasicText("Row $i", Modifier.width(200.dp))
                            Box(Modifier.width(40.dp).height(40.dp).testTag("fav-$i").clickable {})
                        }
                    }
                }
                LazyRow(Modifier.fillMaxWidth().height(40.dp), state = chips) {
                    items(30) { i -> Box(Modifier.width(80.dp).height(40.dp).testTag("chip-$i")) { Box(Modifier.fillMaxSize().bugCapsuleMask()) { BasicText("Chip $i", Modifier.fillMaxSize()) } } }
                }
                LazyVerticalGrid(GridCells.Fixed(2), Modifier.fillMaxWidth().height(80.dp), state = grid) {
                    items(40) { i -> Box(Modifier.height(40.dp).clickable {}) { BasicText("Cell $i") } }
                }
                HorizontalPager(rememberPagerState { 3 }, Modifier.fillMaxWidth().height(40.dp)) { Box(Modifier.fillMaxSize().testTag("page").clickable {}) }
                // Item click: the clickable node is above the list, the items are plain text.
                Box(Modifier.fillMaxWidth().clickable {}) { LazyColumn(Modifier.fillMaxWidth().height(80.dp)) { items(20) { i -> BasicText("Item $i", Modifier.fillMaxWidth().height(40.dp)) } } }
            }
        }
        idle()
        val view = find(activity.window.decorView)!!
        // y (dp): cta 0-40, feed 40-190, chips 190-230, grid 230-310, pager 310-350, item-click list 350-430.
        val rowKeys = ArrayList<ResolvedElement>()
        val favs = ArrayList<ResolvedElement>()
        for (delta in listOf(0f, 1200f, 2400f)) {
            feed.dispatchRawDelta(delta * d / 3)
            idle()
            rowKeys.add(at(view, 10f, 90f))
            favs.add(at(view, 220f, 90f))
        }
        assertTrue("the feed scrolled", feed.firstVisibleItemIndex > 10)
        assertEquals(listOf("tag/feed>*"), rowKeys.map { it.key }.distinct())
        assertEquals(listOf("tag/feed>*>1"), favs.map { it.key }.distinct())
        assertEquals("compose>2>*", at(view, 10f, 210f).key)
        for (e in rowKeys + favs) {
            assertTemplate(e)
            assertTrue(e.interactive)
        }
        val chip1 = at(view, 10f, 210f)
        chips.dispatchRawDelta(500 * d)
        idle()
        val chip2 = at(view, 10f, 210f)
        assertEquals(chip1.key, chip2.key)
        assertTemplate(chip1)
        assertFalse(chip1.interactive)
        assertTrue("a masked node between the item and the text still marks the tap sensitive", chip1.sensitive)
        val cells = listOf(at(view, 10f, 250f), at(view, 300f, 290f))
        assertEquals(1, cells.map { it.key }.distinct().size)
        cells.forEach(::assertTemplate)
        assertTrue(cells[0].key != chip1.key)
        val itemClick = listOf(at(view, 10f, 370f), at(view, 10f, 410f))
        assertEquals(1, itemClick.map { it.key }.distinct().size)
        assertTrue(itemClick[0].key, itemClick[0].key.endsWith(">*"))
        for (e in itemClick) {
            assertTemplate(e)
            assertTrue("item click: interactive", e.interactive)
            assertTrue("the item (≤ 40 dp, possibly clipped), not the list: ${e.top / d}", (e.bottom - e.top) / d <= 40.5f)
        }
        // Not rows: the pager page and the chrome keep their keys.
        val page = at(view, 10f, 330f)
        assertEquals("tag/page", page.key)
        assertFalse(page.repeated)
        val cta = at(view, 10f, 20f)
        assertEquals("tag/cta", cta.key)
        assertFalse(cta.repeated)
        // D147 d: still no document frame for a lazy list.
        assertNull(ComposeExperienceResolver.docFrame(view, 10f, 90f * d))
    }

    /**
     * EA-59d (D159 b): untagged controls are keyed by their true index among their semantics siblings: distinct,
     * stable across recomposition, and the same with or without the nodes after them. Tagged keys are unchanged.
     */
    @Test
    fun untaggedSiblingsGetDistinctStableIndexes() {
        val count = androidx.compose.runtime.mutableStateOf(0)
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxWidth().testTag("form")) {
                    repeat(4) { i -> Box(Modifier.fillMaxWidth().height(40.dp).clickable { count.value++ }) { BasicText("Field $i ${count.value}") } }
                }
                Box(Modifier.fillMaxWidth().height(40.dp).testTag("pay").clickable {})
                Column(Modifier.fillMaxWidth()) {
                    repeat(2) { i -> Box(Modifier.fillMaxWidth().height(40.dp).clickable {}) { BasicText("Plain $i") } }
                }
            }
        }
        idle()
        val view = find(activity.window.decorView)!!
        fun keys() = listOf(20f, 60f, 100f, 140f, 180f, 220f, 260f).map { at(view, 10f, it).key }
        val first = keys()
        // y (dp): form rows 0-160, pay 160-200, untagged rows 200-280 (direct children of the root).
        assertEquals(listOf("tag/form>0", "tag/form>1", "tag/form>2", "tag/form>3", "tag/pay", "compose>2", "compose>3"), first)
        for (k in first) assertFalse(k, k.contains("-1"))
        assertEquals(first.size, first.distinct().size)
        // Recomposition (text changes on every row): the same keys.
        repeat(3) {
            count.value++
            idle()
            assertEquals(first, keys())
        }
        for (k in keys()) assertFalse(k, k.contains("Field") || k.contains("Plain"))
    }
}
