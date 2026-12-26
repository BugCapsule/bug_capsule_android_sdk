package dev.bugcapsule.android.experience

import android.app.Activity
import android.graphics.Color
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * EA-20 overhead measurements on the JVM (host CPU, Robolectric native
 * graphics): orders of magnitude for review, not device numbers. Results go
 * to build/ea-perf.txt; the bounds asserted are deliberately loose.
 */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExperiencePerfTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // java.lang.management is not on the Android compile classpath; the host JVM has it.
    private val threads: Any = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)!!
    private val allocMethod = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    private val cpuMethod = Class.forName("java.lang.management.ThreadMXBean").getMethod("getCurrentThreadCpuTime")

    @Suppress("DEPRECATION")
    private fun allocated() = allocMethod.invoke(threads, Thread.currentThread().id) as Long
    private fun cpuNs() = cpuMethod.invoke(threads) as Long

    private fun report(line: String) {
        println(line)
        File("build").mkdirs()
        File("build/ea-perf.txt").appendText(line + "\n")
    }

    @Test
    fun thousandEventsCostAndPayloadSize() {
        val r = EngineRig(tmp.newFolder())
        r.start()
        r.screen("feed")
        // Warm up the JIT.
        repeat(200) { r.tap("id/item_like") }
        r.flush()
        val sentBefore = r.transport.batches.sumOf { it.length }
        val a0 = allocated()
        val c0 = cpuNs()
        val t0 = System.nanoTime()
        repeat(1000) { i ->
            r.clock.advance(50)
            when (i % 4) {
                0 -> r.tap("id/item_like")
                1 -> r.engine.scroll(0.4, r.host.view(), r.m(), r.w())
                2 -> r.engine.track("item_viewed", mapOf("plan" to "pro"), r.m(), r.w())
                else -> r.engine.swipe(0.5, 0.5, "left", 0.3, r.m(), r.w())
            }
        }
        val recordNs = System.nanoTime() - t0
        val recordCpu = cpuNs() - c0
        val recordAlloc = allocated() - a0
        val a1 = allocated()
        val t1 = System.nanoTime()
        r.flush()
        val flushNs = System.nanoTime() - t1
        val flushAlloc = allocated() - a1
        val bytes = r.transport.batches.sumOf { it.length } - sentBefore
        val gz = r.transport.batches.drop(1).sumOf { Gzip.compress(it.toByteArray()).size }
        report(
            "EA-20 perf: 1000 events record ${recordNs / 1_000_000.0} ms wall, ${recordCpu / 1_000_000.0} ms CPU, ${recordAlloc / 1024} KiB allocated " +
                "(${recordAlloc / 1000} B/event); seal+upload ${flushNs / 1_000_000.0} ms, ${flushAlloc / 1024} KiB allocated; " +
                "JSON ${bytes / 1024} KiB (${bytes / 1000} B/event), gzip ~${gz / 1024} KiB",
        )
        assertTrue("record cost per event stays well under 1 ms", recordNs / 1000 < 1_000_000)
    }

    @Test
    fun frameRenderAndEncodeTime() {
        val c = Robolectric.buildActivity(Activity::class.java).setup()
        val a = c.get()
        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        repeat(6) { i ->
            col.addView(TextView(a).apply { text = "Row $i synthetic text" }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40))
            col.addView(Button(a).apply { text = "Action $i" }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40))
        }
        col.addView(EditText(a), ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40))
        a.setContentView(col)
        c.visible()
        shadowOf(Looper.getMainLooper()).idle()
        val decor = a.window.decorView
        repeat(5) { FrameRecorder.render(decor, true)!!.recycle() }
        var renderNs = 0L
        var encodeNs = 0L
        var bytes = 0L
        val n = 20
        repeat(n) {
            val t0 = System.nanoTime()
            val bmp = FrameRecorder.render(decor, true)!!
            val t1 = System.nanoTime()
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, out)
            val t2 = System.nanoTime()
            renderNs += t1 - t0
            encodeNs += t2 - t1
            bytes += out.size()
            bmp.recycle()
        }
        report(
            "EA-20 perf: frame ${decor.width}x${decor.height} px -> ≤${FrameRecorder.MAX_WIDTH.toInt()} px wide: render+mask ${renderNs / n / 1_000_000.0} ms, " +
                "JPEG q60 encode ${encodeNs / n / 1_000_000.0} ms, ${bytes / n / 1024} KiB/frame (Robolectric native graphics on the host JVM)",
        )
        assertTrue(bytes / n < Ea.MAX_FRAME_BYTES)
    }
}
