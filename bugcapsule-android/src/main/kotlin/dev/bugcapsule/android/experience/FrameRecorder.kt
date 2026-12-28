package dev.bugcapsule.android.experience

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.bugcapsule.android.core.Json
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor

/** One masked, encoded frame of a `mobile.frames` chunk (contract §8.2). */
internal class EncodedFrame(val t: Long, val w: Int, val h: Int, val quality: Int, val base64: String)

/**
 * `mobile.frames` chunk encoding. `sha256` is the SHA-256 of the exact
 * `data` JSON text; the backend recomputes it as
 * `JSON.stringify(JSON.parse(data))`, which yields the same text because the
 * data holds only integers, ASCII strings (base64) and booleans, in this key
 * order.
 */
internal object FrameChunks {
    fun dataJson(frames: List<EncodedFrame>): String = Json.stringify(
        linkedMapOf(
            "frames" to frames.map {
                linkedMapOf<String, Any?>(
                    "t" to it.t, "w" to it.w, "h" to it.h, "format" to "jpeg",
                    "quality" to it.quality, "base64" to it.base64, "masked" to true,
                )
            },
        ),
    )

    fun chunkJson(sessionId: String, chunkIndex: Int, tStart: Long, tEnd: Long, screenVisitId: String?, frames: List<EncodedFrame>): String {
        val data = dataJson(frames)
        val head = LinkedHashMap<String, Any?>()
        head["schema"] = 1
        head["sessionId"] = sessionId
        head["chunkIndex"] = chunkIndex
        head["kind"] = "mobile.frames"
        head["tStart"] = tStart
        head["tEnd"] = maxOf(tStart, tEnd)
        if (screenVisitId != null) head["screenVisitId"] = screenVisitId
        head["sha256"] = EaNormalize.sha256Hex(data)
        val h = Json.stringify(head)
        return h.substring(0, h.length - 1) + ",\"data\":" + data + "}"
    }
}

/**
 * Visual session recording on Android: masked JPEG frames of the app's
 * current window at most [RecorderHost.fps] per second, and only when the
 * window drew something new (a draw listener marks it dirty; identical
 * masked frames are skipped). Each frame is drawn into a downscaled bitmap
 * on the main thread, the mask regions are painted over it right away, and
 * only then is it JPEG-encoded (on the EA thread): unmasked pixels are never
 * encoded or stored. `FLAG_SECURE` windows are skipped. Any error while
 * finding mask regions drops the frame (fail closed). Dialogs, popups, the
 * keyboard and system UI are other windows and are never captured.
 */
internal class FrameRecorder(
    private val h: RecorderHost,
    private val ea: EaScheduler,
    private val window: () -> Window?,
    private val foreground: () -> Boolean,
    private val mono: () -> Long,
    private val postMain: (Long, Runnable) -> Unit,
    private val removeMain: (Runnable) -> Unit,
) : Recorder {
    @Volatile
    private var running = false

    @Volatile
    private var live = false

    @Volatile
    private var forceKey = true

    @Volatile
    private var dirty = true
    private var lastHash = 0L
    private var decorRef: WeakReference<View>? = null
    private val drawListener = ViewTreeObserver.OnDrawListener { dirty = true }

    // EA thread only.
    private val chunk = ArrayList<EncodedFrame>()
    private var chunkChars = 0
    private var tStart = 0L
    private var visitId: String? = null
    private val ring = ArrayDeque<EncodedFrame>()

    /** Frames captured / skipped as unchanged / dropped (secure, mask failure, too large); for status and tests. */
    @Volatile
    var captured = 0
        private set

    @Volatile
    var skippedSecure = 0
        private set

    @Volatile
    var droppedUnsafe = 0
        private set

    private val intervalMs: Long get() = (1000.0 / h.fps.coerceIn(0.2, 2.0)).toLong()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                if (foreground()) captureNow(false)
            } catch (e: Throwable) {
                droppedUnsafe++
                h.log("recording frame dropped: $e")
            }
            if (running) postMain(intervalMs, this)
        }
    }

    override fun start(live: Boolean) {
        this.live = live
        running = true
        forceKey = true
        postMain(0, tick)
    }

    override fun promote() {
        ea.post {
            live = true
            while (ring.isNotEmpty()) add(ring.removeFirst())
            close()
        }
    }

    override fun newVisit() {
        forceKey = true
        ea.post { close() }
    }

    override fun checkpoint() {
        ea.post { close() }
    }

    override fun stop() {
        running = false
        removeMain(tick)
        val d = decorRef?.get()
        decorRef = null
        if (d != null) postMain(0, Runnable { removeListener(d) })
        ea.post {
            close()
            ring.clear()
        }
    }

    private fun removeListener(d: View) {
        try {
            if (d.viewTreeObserver.isAlive) d.viewTreeObserver.removeOnDrawListener(drawListener)
        } catch (_: Throwable) {
        }
    }

    /** Main thread: draws, masks and hands one frame to the encoder. Returns true when a frame was taken. */
    fun captureNow(force: Boolean): Boolean {
        val win = window() ?: return false
        if ((win.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            skippedSecure++
            return false
        }
        val decor = win.peekDecorView() ?: return false
        if (decorRef?.get() !== decor) {
            decorRef?.get()?.let(::removeListener)
            decorRef = WeakReference(decor)
            try {
                decor.viewTreeObserver.addOnDrawListener(drawListener)
            } catch (_: Throwable) {
            }
            dirty = true
        }
        val key = force || forceKey
        if (!dirty && !key) return false
        val bmp = render(decor, h.maskAllText) ?: run {
            droppedUnsafe++
            return false
        }
        val hash = sample(bmp)
        if (!key && hash == lastHash) {
            bmp.recycle()
            dirty = false
            return false
        }
        lastHash = hash
        dirty = false
        forceKey = false
        val t = h.t(mono())
        captured++
        ea.post { encode(bmp, t) }
        return true
    }

    private fun encode(bmp: Bitmap, t: Long) {
        try {
            var q = h.quality.coerceIn(30, 80)
            var bytes = jpeg(bmp, q)
            while (bytes != null && bytes.size > Ea.MAX_FRAME_BYTES && q > 30) {
                q = (q - 15).coerceAtLeast(30)
                bytes = jpeg(bmp, q)
            }
            if (bytes == null || bytes.size > Ea.MAX_FRAME_BYTES) {
                droppedUnsafe++
                return
            }
            val frame = EncodedFrame(t, bmp.width, bmp.height, q, Base64.encodeToString(bytes, Base64.NO_WRAP))
            if (live) {
                add(frame)
            } else {
                ring.addLast(frame)
                while (ring.isNotEmpty() && (t - ring.first().t > h.bufferMs || ring.size > 4 * Ea.MAX_FRAMES_PER_CHUNK)) ring.removeFirst()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun add(frame: EncodedFrame) {
        if (chunk.isEmpty()) {
            tStart = frame.t
            visitId = h.screenVisitId()
        }
        chunk.add(frame)
        chunkChars += frame.base64.length
        if (chunk.size >= Ea.MAX_FRAMES_PER_CHUNK || chunkChars >= MAX_CHUNK_CHARS || frame.t - tStart >= CHUNK_MS) close()
    }

    private fun close() {
        if (chunk.isEmpty() || !live) return
        val frames = ArrayList(chunk)
        chunk.clear()
        chunkChars = 0
        if (!h.active()) return
        val index = h.nextChunkIndex()
        val json = FrameChunks.chunkJson(h.sessionId, index, tStart, frames.last().t, visitId, frames)
        val ok = h.store(Gzip.compress(json.toByteArray(Charsets.UTF_8)), index)
        if (!ok) {
            running = false
            removeMain(tick)
        }
    }

    companion object {
        /** Frames are downscaled to at most this width (px). */
        const val MAX_WIDTH = 480f

        /** Chunk cadence: close at 10 s, 20 frames or ~700 KB of base64 (≤ 1 MiB gzip on the wire). */
        const val CHUNK_MS = 10_000L
        const val MAX_CHUNK_CHARS = 700_000

        private val textPaint = Paint().apply { color = Color.rgb(0x9e, 0x9e, 0x9e); style = Paint.Style.FILL }

        private fun jpeg(bmp: Bitmap, q: Int): ByteArray? {
            val out = ByteArrayOutputStream(32 * 1024)
            return if (bmp.compress(Bitmap.CompressFormat.JPEG, q, out)) out.toByteArray() else null
        }

        /**
         * Draws [decor] into a downscaled bitmap and paints the mask regions
         * over it; null when they can't be determined (the frame is dropped).
         */
        fun render(decor: View, maskAllText: Boolean): Bitmap? {
            val w = decor.width
            val hgt = decor.height
            if (w <= 0 || hgt <= 0) return null
            val rects = ArrayList<RectF>()
            if (!ViewInspector.maskRects(decor, maskAllText, rects)) return null
            // The keyboard is another window; mask where it sits anyway (some devices draw it into insets).
            try {
                ViewCompat.getRootWindowInsets(decor)?.let { ins ->
                    if (ins.isVisible(WindowInsetsCompat.Type.ime())) {
                        val ime = ins.getInsets(WindowInsetsCompat.Type.ime())
                        if (ime.bottom > 0) rects.add(RectF(0f, (hgt - ime.bottom).toFloat(), w.toFloat(), hgt.toFloat()))
                    }
                }
            } catch (_: Throwable) {
            }
            val scale = minOf(1f, MAX_WIDTH / w)
            val bw = maxOf(1, (w * scale).toInt())
            val bh = maxOf(1, minOf(20_000, (hgt * scale).toInt()))
            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            try {
                val c = Canvas(bmp)
                c.scale(scale, scale)
                decor.draw(c)
                // Mask in output pixels on a fresh canvas. A scaled rectangle rounds
                // to the nearest pixel and can leave a one-pixel strip of private data.
                // Expand beyond every touched pixel for fractional window positions.
                val masks = Canvas(bmp)
                for (r in rects) {
                    require(r.left.isFinite() && r.top.isFinite() && r.right.isFinite() && r.bottom.isFinite())
                    masks.drawRect(
                        floor(r.left * scale) - 1f, floor(r.top * scale) - 1f,
                        ceil(r.right * scale) + 1f, ceil(r.bottom * scale) + 1f, textPaint,
                    )
                }
            } catch (e: Throwable) {
                bmp.recycle()
                return null
            }
            return bmp
        }

        /** A cheap fingerprint of the masked frame (24×24 samples) to skip identical frames. */
        fun sample(bmp: Bitmap): Long {
            var hsh = 1125899906842597L
            val sx = maxOf(1, bmp.width / 24)
            val sy = maxOf(1, bmp.height / 24)
            var y = 0
            while (y < bmp.height) {
                var x = 0
                while (x < bmp.width) {
                    hsh = 31 * hsh + bmp.getPixel(x, y)
                    x += sx
                }
                y += sy
            }
            return hsh
        }
    }
}
