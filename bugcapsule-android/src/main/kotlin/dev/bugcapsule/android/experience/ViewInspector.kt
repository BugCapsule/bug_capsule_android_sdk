package dev.bugcapsule.android.experience

import android.graphics.RectF
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Space
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.VideoView
import androidx.annotation.RestrictTo
import androidx.core.view.ScrollingView
import java.util.Collections
import java.util.WeakHashMap

/** An element found by an [ExperienceViewResolver] (coordinates in px, local to the resolver's view). */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class ResolvedElement(
    /** Stable key without text: a test tag, or a structural path. */
    val key: String,
    val tag: String?,
    val role: String?,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val interactive: Boolean,
    val repeatable: Boolean = false,
    /** Masked, password or text input: never a label. */
    val sensitive: Boolean = false,
) {
    /** EA-59c (r2-contract v0.16): a lazy or recycled row (or a control in one); [key] is then a template. */
    var repeated: Boolean = false
        private set

    /** EA-59c: a secondary constructor, so the existing constructors keep their JVM signatures. */
    constructor(
        key: String, tag: String?, role: String?, left: Float, top: Float, right: Float, bottom: Float,
        interactive: Boolean, repeatable: Boolean, sensitive: Boolean, repeated: Boolean,
    ) : this(key, tag, role, left, top, right, bottom, interactive, repeatable, sensitive) {
        this.repeated = repeated
    }
}

/**
 * EA-59: a vertical scroll container found by an [ExperienceViewResolver], in px local to the resolver's view:
 * its box ([top], [height]), the offset of its content from the visual top ([offset], so a reversed list counts
 * from its top edge too) and how far it can scroll ([range]). Only for containers whose size is measured, not estimated.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
class ResolvedScrollFrame(val top: Float, val height: Float, val offset: Float, val range: Float)

/**
 * Lets a UI toolkit that draws its own content inside one View (Jetpack
 * Compose: `bugcapsule-compose`) answer hit tests, scroll positions and
 * mask regions. Without one, such a view is masked as a whole and its
 * interactions use the host view's key (fail closed).
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface ExperienceViewResolver {
    fun handles(view: View): Boolean
    fun element(view: View, x: Float, y: Float): ResolvedElement?

    /** Scroll depth (0..1) of the scrollable container under (x, y) along the axis; null when there is none. */
    fun scrollDepth(view: View, x: Float, y: Float, vertical: Boolean): Double?

    /** EA-59: the vertical scroll container under (x, y) for document positions; null when there is none or it can't be measured. */
    fun docFrame(view: View, x: Float, y: Float): ResolvedScrollFrame? = null

    /** Adds the regions to mask (view-local px). False: they can't be determined, mask the whole view. */
    fun maskRects(view: View, maskAllText: Boolean, out: MutableList<RectF>): Boolean
}

/**
 * An optional recording-only capability for toolkit resolvers. An exact, reviewed
 * structural container may delegate masking to its children without changing
 * which view receives a touch. Unknown containers must return false. Exceptions
 * discard the frame through [ViewInspector.maskRects].
 */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
interface ExperienceMaskContainerResolver {
    fun canInspectChildren(view: ViewGroup): Boolean
}

/** Views the app marked for masking or as repeatable controls (weak keys: no leaks). */
internal object ExperienceMarks {
    val masked: MutableMap<View, Boolean> = Collections.synchronizedMap(WeakHashMap())
    val repeatable: MutableMap<View, Boolean> = Collections.synchronizedMap(WeakHashMap())

    fun isMasked(v: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (masked[cur] == true) return true
            cur = cur.parent as? View
        }
        return false
    }
}

/** A tap target: the element block of a ui.* event plus its position (window-normalized). */
internal class HitResult(val target: EaTarget, val sensitive: Boolean)

/**
 * Main-thread inspection of the view hierarchy for Experience Analytics:
 * the element under a touch (stable key from the resource id name or a
 * structural path; never text unless allowed), the scrollable container
 * under a drag, and the regions recordings mask.
 */
internal object ViewInspector {
    @Volatile
    var resolver: ExperienceViewResolver? = null

    private val loc = IntArray(2)

    /** Bounds of [v] relative to [root] (px). */
    fun bounds(v: View, root: View): RectF {
        root.getLocationInWindow(loc)
        val rx = loc[0]
        val ry = loc[1]
        v.getLocationInWindow(loc)
        val l = (loc[0] - rx).toFloat()
        val t = (loc[1] - ry).toFloat()
        return RectF(l, t, l + v.width, t + v.height)
    }

    private fun visible(v: View) = v.visibility == View.VISIBLE && v.width > 0 && v.height > 0 && v.alpha > 0f

    /** Deepest visible view containing (x, y) (px relative to [root]); topmost child first. */
    fun hit(root: View, x: Float, y: Float): View? {
        if (!visible(root) || !bounds(root, root).contains(x, y)) return null
        return deepest(root, root, x, y)
    }

    private fun deepest(v: View, root: View, x: Float, y: Float): View {
        if (v is ViewGroup && !(resolver?.handles(v) ?: false)) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i) ?: continue
                if (!visible(c)) continue
                if (bounds(c, root).contains(x, y)) return deepest(c, root, x, y)
            }
        }
        return v
    }

    private fun idName(v: View): String? {
        val id = v.id
        if (id == View.NO_ID || (id ushr 24) == 0) return null // generated ids are not stable
        return try {
            v.resources.getResourceEntryName(id)
        } catch (_: Exception) {
            null
        }
    }

    /** Framework base class name (`Button` for an app's `MaterialButton` subclass): stable across app refactors. */
    fun frameworkName(v: View): String {
        var c: Class<*>? = v.javaClass
        while (c != null) {
            val n = c.name
            if (n.startsWith("android.widget.") || n.startsWith("android.view.") || n.startsWith("android.webkit.")) return c.simpleName
            c = c.superclass
        }
        return v.javaClass.simpleName
    }

    fun role(v: View): String? = when (v) {
        is EditText -> "textbox"
        is Switch -> "switch"
        is RadioButton -> "radio"
        is CheckBox -> "checkbox"
        is CompoundButton -> if (v.javaClass.simpleName.contains("Switch")) "switch" else "checkbox"
        is SeekBar -> "slider"
        is Spinner -> "combobox"
        is Button, is ImageButton -> "button"
        else -> if (v.isClickable) "button" else null
    }

    /** `id/<name>`, else a structural path of ≤ 4 levels up to the nearest ancestor with an id. */
    fun keyOf(v: View): String {
        idName(v)?.let { return "id/$it" }
        val parts = ArrayList<String>()
        var cur: View = v
        var depth = 0
        while (depth < 4) {
            val p = cur.parent as? ViewGroup
            parts.add(step(cur, p))
            val pn = p?.let(::idName)
            if (pn != null) {
                parts.add("id/$pn")
                break
            }
            cur = p ?: break
            depth++
        }
        return parts.asReversed().joinToString(">")
    }

    /** `Class[index among same-class siblings]`. */
    private fun step(v: View, p: ViewGroup?): String {
        var idx = 0
        if (p != null) {
            for (i in 0 until p.childCount) {
                val c = p.getChildAt(i)
                if (c === v) break
                if (c.javaClass == v.javaClass) idx++
            }
        }
        return "${frameworkName(v)}[$idx]"
    }

    // ------------------------------------------------- EA-59c: repeated rows (r2-contract v0.16, D152)

    private fun extends(v: View, name: String): Boolean {
        var c: Class<*>? = v.javaClass
        while (c != null) {
            if (c.name == name) return true
            c = c.superclass
        }
        return false
    }

    /**
     * A recycled or adapter container whose children are rows: a RecyclerView (not the pages of a ViewPager2,
     * which are screens, like a Flutter PageView) or an AbsListView (ListView, GridView). Not a LinearLayout in a
     * ScrollView: its children are stable elements (D153 b).
     */
    private fun isRowContainer(p: ViewGroup): Boolean = when {
        p is AbsListView -> true
        extends(p, "androidx.recyclerview.widget.RecyclerView") -> (p.parent as? View)?.let { extends(it, "androidx.viewpager2.widget.ViewPager2") } != true
        else -> false
    }

    /** [child] of [list] is a ListView header or footer view, not an adapter row. */
    private fun isHeaderOrFooter(list: ViewGroup, child: View): Boolean {
        if (list !is ListView) return false
        val pos = list.firstVisiblePosition + list.indexOfChild(child)
        return pos < list.headerViewsCount || pos >= list.count - list.footerViewsCount
    }

    /** The innermost adapter row holding [v] ([v] itself or an ancestor), or null. */
    private fun rowOf(v: View): View? {
        var cur = v
        while (true) {
            val p = cur.parent as? ViewGroup ?: return null
            if (isRowContainer(p) && !isHeaderOrFooter(p, cur)) return cur
            cur = p
        }
    }

    private const val ROW_STEPS = 6

    /**
     * EA-59c: the template key of [v] in [row]: `<list key>><Row>[*]` and ≤ 6 structural steps below it.
     * The row's slot is `*`; there is no index, adapter position, view id from inside the row (shared or per
     * row) or text. A list inside another row (a carousel in a feed row) gets a template key too.
     */
    private fun rowKey(v: View, row: View): String {
        val below = ArrayList<String>()
        var cur = v
        while (cur !== row) {
            val p = cur.parent as ViewGroup
            below.add(step(cur, p))
            cur = p
        }
        val list = row.parent as ViewGroup
        val sb = StringBuilder(rowOf(list)?.let { rowKey(list, it) } ?: keyOf(list))
        sb.append('>').append(frameworkName(row)).append("[*]")
        for (i in minOf(below.size, ROW_STEPS) - 1 downTo 0) sb.append('>').append(below[i])
        return sb.toString()
    }

    fun isSensitive(v: View): Boolean {
        if (ExperienceMarks.isMasked(v)) return true
        if (v is EditText) return true
        if (v is TextView) {
            if (v.transformationMethod is PasswordTransformationMethod) return true
            val cls = v.inputType and InputType.TYPE_MASK_CLASS
            val variation = v.inputType and InputType.TYPE_MASK_VARIATION
            if (cls == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) return true
            if (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) return true
        }
        return false
    }

    /**
     * The element of a tap at (x, y) px relative to [root] (the decor view).
     * [label]: element text allowed (app and project, D27); only for
     * buttons, never inputs or masked views. Null when nothing is hit.
     */
    fun element(root: View, x: Float, y: Float, label: Boolean): HitResult? {
        val w = root.width.toFloat()
        val h = root.height.toFloat()
        if (w <= 0 || h <= 0) return null
        val leaf = hit(root, x, y) ?: return null
        // D68 c: this runs on the main thread, so it only captures: keys, tag, role and label are copied and capped
        // here, and normalized and scrubbed on the EA executor (ExperienceEngine.safeElement).
        val res = resolver
        if (res != null && res.handles(leaf)) {
            val b = bounds(leaf, root)
            val el = try {
                res.element(leaf, x - b.left, y - b.top)
            } catch (_: Throwable) {
                null
            }
            if (el != null) {
                val box = RectF(b.left + el.left, b.top + el.top, b.left + el.right, b.top + el.bottom)
                val m = LinkedHashMap<String, Any?>()
                // EA-59c: a Compose host inside an adapter row: the row template, plus the Compose path only when
                // it has no test tag (a tag inside a row may be per row).
                val hostRow = rowOf(leaf)
                if (hostRow != null) {
                    val t = rowKey(leaf, hostRow)
                    m["key"] = EaNormalize.capture(if (el.key.startsWith("compose")) "$t>${el.key}" else t)
                    m[EaNormalize.FALLBACK_KEY_FIELD] = EaNormalize.capture(t)
                } else {
                    m["key"] = EaNormalize.capture(el.key)
                    m[EaNormalize.FALLBACK_KEY_FIELD] = EaNormalize.capture(keyOf(leaf))
                }
                el.tag?.let { m["tag"] = EaNormalize.capture(it) }
                el.role?.let { m["role"] = EaNormalize.capture(it) }
                m["box"] = boxOf(box, w, h)
                if (el.repeatable) m["repeatable"] = true
                if (el.repeated || hostRow != null) m["repeated"] = true
                m["interactive"] = el.interactive
                return HitResult(target(m, box, x, y, w, h, document(root, leaf, x, y)), el.sensitive || ExperienceMarks.isMasked(leaf))
            }
        }
        // The control a tap is for: the nearest clickable ancestor, else what was hit.
        var clickable: View? = null
        var cur: View? = leaf
        while (cur != null && cur !== root.parent) {
            if (cur.isClickable || cur.isLongClickable) {
                clickable = cur
                break
            }
            cur = cur.parent as? View
        }
        var target: View = clickable ?: leaf
        var interactive = clickable != null
        // EA-59c: inside an adapter row the element is the row or a control inside it. With no control, the row.
        // When the clickable view is above the row (an item-click ListView), the row under the touch, not the list.
        val inner = rowOf(leaf)
        if (inner != null) {
            if (clickable == null) {
                target = inner
            } else {
                var below: View? = null
                var c: View? = leaf
                while (c != null && c !== clickable) {
                    val p = c.parent as? ViewGroup
                    if (p != null && isRowContainer(p) && !isHeaderOrFooter(p, c)) below = c
                    c = p
                }
                if (below != null) {
                    target = below
                    interactive = if (clickable is AdapterView<*>) clickable.onItemClickListener != null || clickable.onItemLongClickListener != null else true
                }
            }
        }
        val row = rowOf(target)
        val sensitive = isSensitive(target)
        val box = bounds(target, root)
        val m = LinkedHashMap<String, Any?>()
        m["key"] = EaNormalize.capture(if (row != null) rowKey(target, row) else keyOf(target))
        m["tag"] = EaNormalize.capture(frameworkName(target))
        role(target)?.let { m["role"] = it }
        if (label && !sensitive && target is Button && target !is CompoundButton) {
            // Raw and capped: whitespace is collapsed and the label scrubbed on the executor.
            target.text?.toString()?.let { m["label"] = EaNormalize.capture(it) }
        }
        m["box"] = boxOf(box, w, h)
        if (ExperienceMarks.repeatable[target] == true) m["repeatable"] = true
        if (row != null) m["repeated"] = true
        m["interactive"] = interactive || target.isClickable || target.isLongClickable
        return HitResult(target(m, box, x, y, w, h, document(root, leaf, x, y)), sensitive)
    }

    private fun target(m: Map<String, Any?>, box: RectF, x: Float, y: Float, w: Float, h: Float, doc: Pair<Map<String, Any?>, Double>?): EaTarget {
        val relX = if (box.width() > 0) ((x - box.left) / box.width()).toDouble() else null
        val relY = if (box.height() > 0) ((y - box.top) / box.height()).toDouble() else null
        return EaTarget(m, (x / w).toDouble(), (y / h).toDouble(), relX, relY, doc?.first, doc?.second)
    }

    /**
     * EA-59 (r2-contract v0.13/v0.14): the document a tap at (x, y) px of [root] falls in, as the window frame
     * `view {w, h, dpr, orientation, scrollY, docH}` (dp) and `docY` (0..1 of docH). The document is the innermost
     * vertical scroll container above the hit view that can scroll, else the innermost vertical one; horizontal
     * containers (carousels, pagers) are skipped. docH = content + (window − container), scrollY is clamped to
     * 0..range (overscroll counts as the edge). Null for fixed chrome (no vertical container): no view, no docY.
     */
    private fun document(root: View, leaf: View, x: Float, y: Float): Pair<Map<String, Any?>, Double>? {
        val frame = try {
            documentFrame(root, leaf, x, y)
        } catch (_: Throwable) {
            null
        } ?: return null
        val density = root.resources.displayMetrics.density.takeIf { it > 0 } ?: 1f
        val docPx = frame.height + frame.range + maxOf(0f, root.height - frame.height)
        if (docPx <= 0f) return null
        val view = LinkedHashMap(AndroidExperienceHost.viewOf(root))
        view["scrollY"] = (frame.offset / density).toInt()
        view["docH"] = (docPx / density).toInt().coerceAtLeast(view["h"] as Int)
        return view to ((frame.offset + y) / docPx).toDouble().coerceIn(0.0, 1.0)
    }

    /** The document container of [leaf] (px; offset clamped to 0..range). Only its height, offset and range are used. */
    private fun documentFrame(root: View, leaf: View, x: Float, y: Float): ResolvedScrollFrame? {
        var fallback: ResolvedScrollFrame? = null
        val res = resolver
        var cur: View? = leaf
        while (cur != null) {
            val f = if (res != null && res.handles(cur)) {
                val b = bounds(cur, root)
                res.docFrame(cur, x - b.left, y - b.top) // its top is not needed: the document frame is the window
            } else {
                verticalFrame(cur, root)
            }
            if (f != null && f.height > 0f && f.range >= 0f) {
                val clamped = ResolvedScrollFrame(f.top, f.height, f.offset.coerceIn(0f, f.range), f.range)
                if (f.range > 0f) return clamped
                if (fallback == null) fallback = clamped
            }
            if (cur === root) break
            cur = cur.parent as? View
        }
        return fallback
    }

    /**
     * A vertical scroll container's frame (px relative to [root]); null for any other view. [ScrollView] and
     * NestedScrollView from their child; other [ScrollingView]s (RecyclerView) from the scroll bar values, which
     * are in the visual frame (reverseLayout, stackFromEnd) and 0 for a horizontal layout manager; [AbsListView]
     * estimated from its visible rows.
     */
    private fun verticalFrame(v: View, root: View): ResolvedScrollFrame? {
        if (v is WebView || !visible(v)) return null
        val offsetRange: Pair<Float, Float> = when {
            v is FrameLayout && (v is ScrollView || v is ScrollingView) -> {
                val c = v.getChildAt(0) ?: return null
                val lp = c.layoutParams as? ViewGroup.MarginLayoutParams
                val content = c.height + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0) + v.paddingTop + v.paddingBottom
                v.scrollY.toFloat() to (content - v.height).coerceAtLeast(0).toFloat()
            }
            v is ScrollingView -> {
                val range = v.computeVerticalScrollRange()
                if (range <= 0) return null
                v.computeVerticalScrollOffset().toFloat() to (range - v.computeVerticalScrollExtent()).coerceAtLeast(0).toFloat()
            }
            v is AbsListView -> listFrame(v) ?: return null
            else -> return null
        }
        val b = bounds(v, root)
        return ResolvedScrollFrame(b.top, b.height(), offsetRange.first, offsetRange.second)
    }

    /** An [AbsListView]'s offset and range (px), estimated from the height of its visible rows. */
    private fun listFrame(v: AbsListView): Pair<Float, Float>? {
        val n = v.count
        val cc = v.childCount
        if (n <= 0 || cc <= 0) return null
        val cols = ((v as? GridView)?.numColumns ?: 1).coerceAtLeast(1)
        val first = v.getChildAt(0) ?: return null
        val last = v.getChildAt(cc - 1) ?: return null
        val firstRow = v.firstVisiblePosition / cols
        val visibleRows = (v.firstVisiblePosition + cc - 1) / cols - firstRow + 1
        val rowH = (last.bottom - first.top).toFloat() / visibleRows
        if (rowH <= 0f) return null
        val rows = (n + cols - 1) / cols
        val content = rows * rowH + v.paddingTop + v.paddingBottom
        val offset = firstRow * rowH + (v.paddingTop - first.top)
        return offset to maxOf(0f, content - v.height)
    }

    private fun boxOf(b: RectF, w: Float, h: Float): Map<String, Any?> {
        val l = (b.left / w).coerceIn(0f, 1f)
        val t = (b.top / h).coerceIn(0f, 1f)
        val r = (b.right / w).coerceIn(0f, 1f)
        val bo = (b.bottom / h).coerceIn(0f, 1f)
        return linkedMapOf(
            "x" to EaNormalize.unit(l.toDouble()),
            "y" to EaNormalize.unit(t.toDouble()),
            "w" to EaNormalize.unit((r - l).toDouble()),
            "h" to EaNormalize.unit((bo - t).toDouble()),
        )
    }

    /** A scrollable container under (x, y) along the axis, found from the hit view upwards. */
    class Scrollable(val view: View, val composeX: Float, val composeY: Float, val vertical: Boolean)

    fun scrollableAt(root: View, x: Float, y: Float, vertical: Boolean): Scrollable? {
        var cur: View? = hit(root, x, y)
        val res = resolver
        while (cur != null) {
            if (res != null && res.handles(cur)) {
                val b = bounds(cur, root)
                val d = try {
                    res.scrollDepth(cur, x - b.left, y - b.top, vertical)
                } catch (_: Throwable) {
                    null
                }
                if (d != null) return Scrollable(cur, x - b.left, y - b.top, vertical)
            } else if (cur !is WebView) {
                val can = if (vertical) cur.canScrollVertically(1) || cur.canScrollVertically(-1) else cur.canScrollHorizontally(1) || cur.canScrollHorizontally(-1)
                if (can) return Scrollable(cur, 0f, 0f, vertical)
            }
            if (cur === root) break
            cur = cur.parent as? View
        }
        return null
    }

    /** Depth reached (0..1): the visible end over the content length; null when the container can't tell. */
    fun depth(s: Scrollable): Double? {
        val v = s.view
        val res = resolver
        if (res != null && res.handles(v)) return res.scrollDepth(v, s.composeX, s.composeY, s.vertical)
        // EA-59: a vertical view container's depth is the visible end in the same frame as its scrollY and docH.
        if (s.vertical) verticalFrame(v, v)?.let { f -> return ((f.offset.coerceIn(0f, f.range) + f.height) / (f.height + f.range)).toDouble().coerceIn(0.0, 1.0) }
        val d: Double? = when {
            v is ScrollingView && s.vertical -> ratio(v.computeVerticalScrollOffset() + v.computeVerticalScrollExtent(), v.computeVerticalScrollRange())
            v is ScrollingView -> ratio(v.computeHorizontalScrollOffset() + v.computeHorizontalScrollExtent(), v.computeHorizontalScrollRange())
            v is ScrollView -> v.getChildAt(0)?.let { ratio(v.scrollY + v.height, it.height) }
            v is HorizontalScrollView -> v.getChildAt(0)?.let { ratio(v.scrollX + v.width, it.width) }
            v is AbsListView -> if (v.count > 0) ratio(v.lastVisiblePosition + 1, v.count) else null
            else -> null
        }
        if (d != null) return d
        // Unknown container: only "reached the end" is known.
        return if (s.vertical && !v.canScrollVertically(1)) 1.0 else if (!s.vertical && !v.canScrollHorizontally(1)) 1.0 else null
    }

    private fun ratio(a: Int, b: Int): Double? = if (b <= 0) null else (a.toDouble() / b).coerceIn(0.0, 1.0)

    /**
     * EA-59: the `view` of a `ui.scroll` (dp): the window's `w`, `dpr` and `orientation`, the container's own
     * height as `h`, and for a vertical scroll its `scrollY` (from the visual top, clamped) and `docH` (content),
     * so `(scrollY + h) / docH` is 1 at the end. A horizontal scroll sends no scrollY or docH.
     */
    fun scrollView(s: Scrollable, root: View): Map<String, Any?> {
        val density = root.resources.displayMetrics.density.takeIf { it > 0 } ?: 1f
        val view = LinkedHashMap(AndroidExperienceHost.viewOf(root))
        val v = s.view
        val res = resolver
        val frame = try {
            when {
                res != null && res.handles(v) -> if (s.vertical) res.docFrame(v, s.composeX, s.composeY) else null
                s.vertical -> verticalFrame(v, root)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
        val hPx = if (frame != null && frame.height > 0f && frame.range >= 0f) frame.height else bounds(v, root).height()
        view["h"] = (hPx / density).toInt().coerceIn(1, 20000)
        if (frame != null && frame.height > 0f && frame.range >= 0f) {
            view["scrollY"] = (frame.offset.coerceIn(0f, frame.range) / density).toInt()
            view["docH"] = ((frame.height + frame.range) / density).toInt().coerceAtLeast(view["h"] as Int)
        }
        return view
    }

    /**
     * Regions a recording frame masks, relative to [root] (px): masked views,
     * text inputs and password fields always; text, images, web, video and
     * surface content, and any leaf view that may draw text (custom views),
     * by default. False when the regions can't be determined (fail closed:
     * the frame is dropped).
     */
    fun maskRects(root: View, maskAllText: Boolean, out: MutableList<RectF>): Boolean = try {
        collect(root, root, maskAllText, out)
        true
    } catch (_: Throwable) {
        false
    }

    private fun collect(v: View, root: View, maskAllText: Boolean, out: MutableList<RectF>) {
        if (!visible(v)) return
        val b = bounds(v, root)
        if (ExperienceMarks.masked[v] == true || v is WebView || v is SurfaceView || v is TextureView || v is VideoView) {
            out.add(b)
            return
        }
        val res = resolver
        val resolved = res != null && res.handles(v)
        if (res != null && resolved) {
            val local = ArrayList<RectF>()
            if (res.maskRects(v, maskAllText, local)) {
                for (r in local) out.add(RectF(r.left + b.left, r.top + b.top, r.right + b.left, r.bottom + b.top))
            } else {
                out.add(b)
                return
            }
        } else if (res == null && isComposeHost(v)) {
            // Compose without the bugcapsule-compose resolver: its content can't be inspected.
            out.add(b)
            return
        }
        if (v is ViewGroup) {
            // A custom container can draw private content even when it has no
            // children or willNotDraw() is true (dispatchDraw). Mask its whole
            // bounds unless the toolkit provided explicit regions.
            val type = v.javaClass.name
            if (!resolved && !type.startsWith("android.widget.") && !type.startsWith("android.view.") &&
                !type.startsWith("com.android.internal.") &&
                (res as? ExperienceMaskContainerResolver)?.canInspectChildren(v) != true) {
                out.add(b)
                return
            }
            for (i in 0 until v.childCount) v.getChildAt(i)?.let { collect(it, root, maskAllText, out) }
            return
        }
        when {
            v is EditText || isSensitive(v) -> out.add(b)
            v is TextView -> if (maskAllText || !v.text.isNullOrEmpty()) out.add(b)
            v is ImageView -> out.add(b)
            v is ProgressBar || v is Space || v.javaClass == View::class.java -> {}
            // A custom leaf view may draw text itself.
            else -> out.add(b)
        }
    }

    fun isComposeHost(v: View): Boolean = v.javaClass.name.startsWith("androidx.compose.ui.platform.")
}
