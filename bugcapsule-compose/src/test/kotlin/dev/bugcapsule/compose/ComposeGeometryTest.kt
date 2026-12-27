package dev.bugcapsule.compose

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.unit.dp
import dev.bugcapsule.android.experience.ResolvedScrollFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * EA-59: the Compose resolver's document frame (`docFrame`) and scroll depth from the semantics tree, on real
 * composables: `verticalScroll` (normal and reversed), a horizontal row inside it, nested scrollers, and a
 * `LazyColumn`, whose semantics offset and size are estimates and so give no frame. Synthetic content only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ComposeGeometryTest {
    private lateinit var activity: ComponentActivity

    private fun show(content: @Composable () -> Unit): View {
        activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent { content() }
        idle()
        return find(activity.window.decorView) ?: error("no compose root")
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun find(v: View): View? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
        return null
    }

    private val density get() = activity.resources.displayMetrics.density

    @Composable
    private fun Rows(n: Int) = repeat(n) { i ->
        Box(Modifier.fillMaxWidth().height(50.dp).clickable {}) { BasicText("Row $i") }
    }

    @Test
    fun verticalScrollGivesItsMeasuredFrame() {
        val state = ScrollState(0)
        val view = show {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(60.dp))
                Column(Modifier.fillMaxWidth().height(300.dp).verticalScroll(state)) { Rows(40) }
            }
        }
        state.dispatchRawDelta(600f)
        idle()
        val f = ComposeExperienceResolver.docFrame(view, 10f, 60 * density + 100f)
        assertNotNull(f)
        f!!
        assertEquals(60 * density, f.top, 1f)
        assertEquals(300 * density, f.height, 1f)
        assertEquals(600f, f.offset, 0.5f)
        assertEquals(40 * 50 * density - 300 * density, f.range, 1f)
        assertEquals(state.maxValue.toFloat(), f.range, 0.5f)
        // Fixed chrome (the header) has no frame.
        assertNull(ComposeExperienceResolver.docFrame(view, 10f, 10f))
        val depth = ComposeExperienceResolver.scrollDepth(view, 10f, 60 * density + 100f, vertical = true)!!
        assertEquals((600 + f.height) / (f.range + f.height).toDouble(), depth, 1e-3)
    }

    @Test
    fun reversedScrollCountsFromTheVisualTop() {
        val state = ScrollState(0)
        val view = show {
            Column(Modifier.fillMaxWidth().height(300.dp).verticalScroll(state, reverseScrolling = true)) { Rows(40) }
        }
        state.dispatchRawDelta(500f)
        idle()
        val f = ComposeExperienceResolver.docFrame(view, 10f, 100f)!!
        assertEquals(state.maxValue - 500f, f.offset, 0.5f)
        val depth = ComposeExperienceResolver.scrollDepth(view, 10f, 100f, vertical = true)!!
        assertEquals((f.offset + f.height) / (f.range + f.height).toDouble(), depth, 1e-3)
    }

    @Test
    fun aHorizontalRowUsesTheVerticalPageAndNestedScrollersTheInnermostThatScrolls() {
        val outer = ScrollState(0)
        val inner = ScrollState(0)
        val view = show {
            Column(Modifier.fillMaxWidth().height(400.dp).verticalScroll(outer)) {
                Row(Modifier.fillMaxWidth().height(80.dp).horizontalScroll(ScrollState(0))) {
                    repeat(20) { Box(Modifier.width(120.dp).height(80.dp).clickable {}) }
                }
                Column(Modifier.fillMaxWidth().height(150.dp).verticalScroll(inner)) { Rows(10) }
                Column(Modifier.fillMaxWidth().height(150.dp).verticalScroll(ScrollState(0))) { Rows(2) }
                Box(Modifier.fillMaxWidth().height(900.dp))
            }
        }
        idle()
        val outerRange = outer.maxValue.toFloat()
        // Carousel row: the vertical page.
        val row = ComposeExperienceResolver.docFrame(view, 10f, 40 * density)!!
        assertEquals(outerRange, row.range, 0.5f)
        // Inner list that scrolls: its own frame.
        val innerF = ComposeExperienceResolver.docFrame(view, 10f, (80 + 50) * density)!!
        assertEquals(inner.maxValue.toFloat(), innerF.range, 0.5f)
        assertEquals(150 * density, innerF.height, 1f)
        // Short inner list (nothing to scroll): falls back to the page.
        val short = ComposeExperienceResolver.docFrame(view, 10f, (80 + 150 + 30) * density)!!
        assertEquals(outerRange, short.range, 0.5f)
        // Horizontal depth still comes from the row.
        assertNotNull(ComposeExperienceResolver.scrollDepth(view, 10f, 40 * density, vertical = false))
    }

    /** Nothing to scroll (short content): the vertical container still gives a frame, with range 0. */
    @Test
    fun aShortVerticalScrollGivesAFrameWithNoRange() {
        val view = show {
            Column(Modifier.fillMaxWidth().height(400.dp).verticalScroll(ScrollState(0))) { Rows(3) }
        }
        val f = ComposeExperienceResolver.docFrame(view, 10f, 20f)!!
        assertEquals(0f, f.range, 0f)
        assertEquals(0f, f.offset, 0f)
        assertEquals(400 * density, f.height, 1f)
    }

    @Test
    fun lazyListsGiveNoFrameBecauseTheirSizeIsEstimated() {
        val state = LazyListState()
        val view = show {
            LazyColumn(Modifier.fillMaxWidth().height(300.dp), state = state) {
                items(200) { i -> Box(Modifier.fillMaxWidth().height(50.dp).clickable {}) { BasicText("Row $i") } }
            }
        }
        state.dispatchRawDelta(900f)
        idle()
        val f: ResolvedScrollFrame? = ComposeExperienceResolver.docFrame(view, 10f, 100f)
        assertNull(f)
    }
}
