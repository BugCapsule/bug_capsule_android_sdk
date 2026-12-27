package dev.bugcapsule.compose

import android.graphics.RectF
import android.view.View
import androidx.annotation.RestrictTo
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import dev.bugcapsule.android.experience.ExperienceViewResolver
import dev.bugcapsule.android.experience.ResolvedElement
import dev.bugcapsule.android.experience.ResolvedScrollFrame

private val MaskKey = SemanticsPropertyKey<Boolean>("BugCapsuleMask") { parent, _ -> parent }
private val RepeatableKey = SemanticsPropertyKey<Boolean>("BugCapsuleRepeatable") { parent, _ -> parent }

/**
 * Masks this composable (and its content) in Experience Analytics
 * recordings and never reports its text. Text, text fields and password
 * fields are masked already; use this for other private content such as
 * images, avatars or values drawn on a Canvas.
 */
fun Modifier.bugCapsuleMask(): Modifier = this.semantics { this[MaskKey] = true }

/** Marks a control whose repeated taps are expected (steppers, carousels): never a rage tap. */
fun Modifier.bugCapsuleRepeatable(): Modifier = this.semantics { this[RepeatableKey] = true }

/**
 * Experience Analytics inside Jetpack Compose, from the semantics tree:
 * the tapped element (test tag or a structural path; never text unless
 * allowed), scroll depth of scrollable containers, and recording masks
 * (text, text fields, passwords, images with semantics, [bugCapsuleMask]).
 * Registered automatically when `BugCapsuleExperience.start()` runs and this
 * module is on the classpath.
 */
object ComposeExperienceResolver : ExperienceViewResolver {
    override fun handles(view: View): Boolean = view is ViewRootForTest

    private fun root(view: View): SemanticsNode? = (view as? ViewRootForTest)?.semanticsOwner?.unmergedRootSemanticsNode

    private fun Rect.contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom

    private fun SemanticsNode.has(key: SemanticsPropertyKey<*>) = config.contains(key)

    private fun clickable(n: SemanticsNode) = n.has(SemanticsActions.OnClick) || n.has(SemanticsActions.OnLongClick)

    private fun sensitive(n: SemanticsNode) =
        n.config.getOrNull(MaskKey) == true || n.has(SemanticsProperties.Password) || n.has(SemanticsProperties.EditableText)

    override fun element(view: View, x: Float, y: Float): ResolvedElement? {
        val root = root(view) ?: return null
        // Deepest node under (x, y); the tap target is its nearest clickable ancestor.
        val path = ArrayList<SemanticsNode>()
        var cur: SemanticsNode = root
        path.add(cur)
        while (true) {
            val next = cur.children.lastOrNull { it.boundsInRoot.contains(x, y) } ?: break
            path.add(next)
            cur = next
        }
        val clicked = path.lastOrNull(::clickable) ?: path.last()
        val clickAt = path.indexOf(clicked)
        val interactive = clickable(clicked)
        // EA-59c (r2-contract v0.16): lazy items. A clickable node above the list (item click): the outermost item
        // below it. No control at all: the innermost item under the touch. A control inside an item stays.
        val rows = BooleanArray(path.size) { i -> i > 0 && lazyItems(path[i - 1]) }
        val below = (clickAt + 1 until path.size).firstOrNull { rows[it] }
        val idx = below ?: if (!interactive) path.indices.lastOrNull { rows[it] } ?: clickAt else clickAt
        val target = path[idx]
        val repeated = (1..idx).any { rows[it] }
        var masked = false
        // Masks are checked down to the clicked node too, never fewer than before.
        for (i in 0..maxOf(idx, clickAt)) if (path[i].config.getOrNull(MaskKey) == true) masked = true
        val b = target.boundsInRoot
        return ResolvedElement(
            key = keyOf(path, idx, rows),
            tag = "Compose",
            role = roleOf(target),
            left = b.left, top = b.top, right = b.right, bottom = b.bottom,
            interactive = interactive,
            repeatable = target.config.getOrNull(RepeatableKey) == true,
            sensitive = masked || sensitive(target) || sensitive(clicked),
            repeated = repeated,
        )
    }

    /**
     * EA-59c: a lazy list or grid (`LazyColumn`, `LazyRow`, `LazyVertical/HorizontalGrid`, `LazyVerticalStaggeredGrid`):
     * its semantics children are its items. A pager also scrolls to an index, but its pages are screens.
     */
    private fun lazyItems(n: SemanticsNode) = n.has(SemanticsActions.ScrollToIndex) && !n.has(SemanticsActions.PageLeft) &&
        !n.has(SemanticsActions.PageRight) && !n.has(SemanticsActions.PageUp) && !n.has(SemanticsActions.PageDown)

    /**
     * `tag/<testTag>` of the target or its nearest tagged ancestor plus child indexes below it; never text.
     * EA-59c: a lazy item's index is `*`, and no tag at or below the outermost item counts (it may be per item).
     */
    private fun keyOf(path: List<SemanticsNode>, idx: Int, rows: BooleanArray): String {
        var anchor = 0
        var anchorKey = "compose"
        val top = (1..idx).firstOrNull { rows[it] }?.let { it - 1 } ?: idx
        for (i in top downTo 0) {
            val tag = path[i].config.getOrNull(SemanticsProperties.TestTag)
            if (!tag.isNullOrBlank()) {
                anchor = i
                anchorKey = "tag/${tag.take(80)}"
                break
            }
        }
        val sb = StringBuilder(anchorKey)
        for (i in anchor + 1..idx) {
            val parent = path[i - 1]
            // EA-59d (D159 b): the true index among the semantics siblings, matched by node id (`children` returns new
            // node objects, so `indexOf` was always -1 and sibling controls shared one key).
            if (rows[i]) sb.append(">*") else sb.append('>').append(parent.children.indexOfFirst { it.id == path[i].id })
        }
        return sb.toString()
    }

    private fun roleOf(n: SemanticsNode): String? {
        if (n.has(SemanticsProperties.EditableText)) return "textbox"
        return when (n.config.getOrNull(SemanticsProperties.Role)) {
            Role.Button -> "button"
            Role.Checkbox -> "checkbox"
            Role.Switch -> "switch"
            Role.RadioButton -> "radio"
            Role.Tab -> "tab"
            Role.Image -> "img"
            Role.DropdownList -> "combobox"
            else -> if (clickable(n)) "button" else null
        }
    }

    /**
     * The scroll container under (x, y) along the axis: the innermost one that can scroll, else the innermost
     * one (EA-59: the same container for scroll depth and for document positions).
     */
    private fun scrollNode(root: SemanticsNode, x: Float, y: Float, vertical: Boolean): SemanticsNode? {
        val key = if (vertical) SemanticsProperties.VerticalScrollAxisRange else SemanticsProperties.HorizontalScrollAxisRange
        var found: SemanticsNode? = null
        var scrolling: SemanticsNode? = null
        var cur: SemanticsNode = root
        while (true) {
            if (cur.has(key)) {
                found = cur
                if (cur.config[key].maxValue() > 0f) scrolling = cur
            }
            cur = cur.children.lastOrNull { it.boundsInRoot.contains(x, y) } ?: break
        }
        return scrolling ?: found
    }

    /** Offset from the visual top (a reversed container counts from its top edge too), 0..max. */
    private fun visualOffset(value: Float, max: Float, reverse: Boolean) = (if (reverse) max - value else value).coerceIn(0f, max)

    override fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double? {
        val root = root(view) ?: return null
        val key = if (vertical) SemanticsProperties.VerticalScrollAxisRange else SemanticsProperties.HorizontalScrollAxisRange
        val n = scrollNode(root, x, y, vertical) ?: return null
        val range = n.config[key]
        val value = range.value()
        val max = range.maxValue()
        if (!value.isFinite() || !max.isFinite() || max <= 0f) return if (max == 0f) 1.0 else null
        val viewport = if (vertical) n.boundsInRoot.height else n.boundsInRoot.width
        return ((visualOffset(value, max, range.reverseScrolling) + viewport) / (max + viewport)).toDouble().coerceIn(0.0, 1.0)
    }

    /**
     * EA-59: the measured vertical scroll container under (x, y), e.g. `Modifier.verticalScroll`. Lazy lists
     * (`LazyColumn`, lazy grids) report an estimated offset and size in their semantics, so they give none.
     */
    // EA-59b (F-4): an override, so it can't be internal; for the SDK's own modules only.
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    override fun docFrame(view: View, x: Float, y: Float): ResolvedScrollFrame? {
        val root = root(view) ?: return null
        val n = scrollNode(root, x, y, vertical = true) ?: return null
        if (lazy(n)) return null
        val range = n.config[SemanticsProperties.VerticalScrollAxisRange]
        val value = range.value()
        val max = range.maxValue()
        if (!value.isFinite() || !max.isFinite() || max < 0f) return null
        val b = n.boundsInRoot
        return ResolvedScrollFrame(b.top, b.height, visualOffset(value, max, range.reverseScrolling), max)
    }

    private fun lazy(n: SemanticsNode) =
        n.has(SemanticsActions.ScrollToIndex) || (n.config.getOrNull(SemanticsProperties.CollectionInfo)?.rowCount ?: 0) < 0

    override fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>): Boolean {
        val root = root(view) ?: return false
        collect(root, maskAllText, out)
        return true
    }

    private fun collect(n: SemanticsNode, maskAllText: Boolean, out: MutableList<RectF>) {
        val c = n.config
        val b = n.boundsInRoot
        val r = RectF(b.left, b.top, b.right, b.bottom)
        if (c.getOrNull(MaskKey) == true || sensitive(n)) {
            out.add(r)
            return
        }
        if (c.contains(SemanticsProperties.Text) && (maskAllText || !c[SemanticsProperties.Text].all { it.text.isEmpty() })) out.add(r)
        else if (c.getOrNull(SemanticsProperties.Role) == Role.Image || c.contains(SemanticsProperties.ContentDescription) && n.children.isEmpty()) out.add(r)
        for (child in n.children) collect(child, maskAllText, out)
    }
}
