package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import dev.bugcapsule.android.core.Redactor
import java.io.File
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream

/** Synthetic data only. Strings that must never reach a payload. */
internal object Canaries {
    const val SECRET = "CANARY-SECRET-7f3a"
    const val PASSWORD = "hunter2-Pa55word!"
    const val OTP = "482913"
    const val CARD = "4111 1111 1111 1111"
    val ALL = listOf(SECRET, PASSWORD, OTP, CARD, CARD.replace(" ", ""), CARD.replace(" ", "-"))

    fun assertAbsent(where: String, text: String) {
        for (c in ALL) check(!text.contains(c)) { "canary \"$c\" leaked into $where" }
    }
}

internal class FakeClock(var wallMs: Long = 1_766_100_000_000L, var monoMs: Long = 5_000_000L) : Clock {
    override fun wall() = wallMs
    override fun mono() = monoMs
    fun advance(ms: Long) {
        wallMs += ms
        monoMs += ms
    }
}

/** EA thread stand-in: posted tasks run on [drain]; scheduled ones when the clock reaches them. */
internal class TaskScheduler(private val clock: FakeClock) : EaScheduler {
    private val posted = ArrayDeque<Runnable>()
    private class Timed(val at: Long, val task: Runnable) {
        var cancelled = false
    }
    private val timed = ArrayList<Timed>()

    override fun post(task: Runnable) {
        synchronized(this) { posted.addLast(task) }
    }

    override fun schedule(delayMs: Long, task: Runnable): () -> Unit {
        val t = Timed(clock.monoMs + delayMs, task)
        synchronized(this) { timed.add(t) }
        return { t.cancelled = true }
    }

    fun drain() {
        var n = 0
        while (true) {
            val t = synchronized(this) { posted.removeFirstOrNull() } ?: return
            t.run()
            check(++n < 10_000) { "runaway tasks" }
        }
    }

    /** Advances the clock, running timers that come due (and what they post). */
    fun advance(ms: Long) {
        val end = clock.monoMs + ms
        while (true) {
            drain()
            val next = synchronized(this) { timed.filter { !it.cancelled && it.at <= end }.minByOrNull { it.at } } ?: break
            synchronized(this) { timed.remove(next) }
            clock.advance((next.at - clock.monoMs).coerceAtLeast(0))
            next.task.run()
        }
        clock.advance((end - clock.monoMs).coerceAtLeast(0))
        drain()
    }
}

internal class FakeEaHost : ExperienceHost {
    override val sdkName = "bugcapsule-android"
    override val sdkVersion = "0.0.0-test"
    override val release: String? = "dev.bugcapsule.sample@2.4.0+240"
    override val environment = "production"
    var collecting = true
    var remoteView: RemoteView? = null
    var refreshes = 0
    var monitoringSid: String? = "0f8fad5b-d9cb-469f-a165-70867728950e"
    var trace: String? = null
    var decision = "not_recording"
    var unmetered: Boolean? = true
    var viewW = 411
    var viewH = 891
    val logs = CopyOnWriteArrayList<String>()
    private val redactor = Redactor()

    fun remote(block: Map<String, Any?>?, enabled: Boolean = true, fresh: Boolean = true, rejected: Boolean = false) {
        remoteView = RemoteView(fresh, fresh, enabled, rejected, block)
    }

    override fun collecting() = collecting
    override fun remote() = remoteView
    override fun refreshRemote() {
        refreshes++
    }
    override fun monitoringSid() = monitoringSid
    override fun traceId() = trace
    override fun captureDecision() = decision
    override fun device(): Map<String, Any?> = linkedMapOf(
        "os" to "Android", "osVersion" to "15", "deviceClass" to "mobile", "model" to "sdk_gphone64_arm64",
        "locale" to "ar-EG", "timezone" to "Africa/Cairo", "appVersion" to "2.4.0", "appBuild" to "240", "direction" to "ltr",
    )
    override fun view(): Map<String, Any?> = linkedMapOf("w" to viewW, "h" to viewH, "dpr" to 2.625, "orientation" to if (viewH >= viewW) "portrait" else "landscape")
    override fun direction() = "ltr"
    override fun scrub(text: String) = redactor.scrubTextAfterShared(text)
    override fun isSensitiveKey(key: String) = redactor.isSensitiveKey(key)
    override fun unmetered() = unmetered
    override fun log(message: String) {
        logs.add(message)
    }
}

internal class FakeEaTransport : ExperienceTransport {
    val batches = CopyOnWriteArrayList<String>()
    val chunks = CopyOnWriteArrayList<String>()
    val batchAnswers = ArrayDeque<EaSendResult>()
    val chunkAnswers = ArrayDeque<EaSendResult>()
    var defaultBatch: (String) -> EaSendResult = { body ->
        val recording = J.str(J.obj(J.obj(J.obj(J.obj(Json.parse(body))?.get("session"))?.get("sampling"))?.get("recording"))?.get("state"))
        EaSendResult.Ok(mapOf("accepted" to 1, "duplicates" to 0, "rejected" to emptyList<Any>(), "session" to mapOf("recording" to if (recording == "recording") "continue" else "stop"), "configVersion" to 7L))
    }
    var defaultChunk: EaSendResult = EaSendResult.Ok(mapOf("stored" to true, "duplicate" to false, "recording" to "continue"))

    override fun sendBatch(json: ByteArray): EaSendResult {
        val s = String(json, Charsets.UTF_8)
        batches.add(s)
        return synchronized(batchAnswers) { batchAnswers.removeFirstOrNull() } ?: defaultBatch(s)
    }

    override fun sendChunk(gzipped: ByteArray): EaSendResult {
        chunks.add(String(GZIPInputStream(gzipped.inputStream()).readBytes(), Charsets.UTF_8))
        return synchronized(chunkAnswers) { chunkAnswers.removeFirstOrNull() } ?: defaultChunk
    }

    fun docs(): List<Map<String, Any?>> = batches.map { J.obj(Json.parse(it))!! }
    fun events(): List<Map<String, Any?>> = docs().flatMap { d -> J.list(d["events"])!!.map { J.obj(it)!! } }
    fun types(): List<String> = events().map { it["type"] as String }
}

/** Random with scripted nextDouble() values (then 0.5). */
internal class ScriptedRandom(vararg values: Double) : Random(1) {
    private val q = ArrayDeque(values.toList())
    override fun nextDouble(): Double = q.removeFirstOrNull() ?: 0.5
}

/** A recorder that stores one synthetic masked frame chunk per checkpoint (engine tests; real frames are in FrameRecorderTest). */
internal class FakeRecorder(private val h: RecorderHost) : Recorder {
    var started: Boolean? = null
    var stopped = false
    var promoted = false
    var visits = 0

    override fun start(live: Boolean) {
        started = live
    }

    override fun promote() {
        promoted = true
    }

    override fun newVisit() {
        visits++
    }

    override fun checkpoint() {
        if (stopped || started != true && !promoted) return
        emit()
    }

    fun emit(): Boolean {
        val idx = h.nextChunkIndex()
        val frames = listOf(EncodedFrame(h.t(0).coerceAtLeast(0), 360, 780, 60, TINY_JPEG))
        val json = FrameChunks.chunkJson(h.sessionId, idx, 0, 0, h.screenVisitId(), frames)
        return h.store(Gzip.compress(json.toByteArray()), idx)
    }

    override fun stop() {
        stopped = true
    }

    companion object {
        /** A valid 1×1 grey JPEG (synthetic). */
        const val TINY_JPEG = "/9j/4AAQSkZJRgABAQEASABIAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////wgALCAABAAEBAREA/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPxA="
    }
}

/** Writes payloads for the backend contract check (qa/ea20-contract/validate.mts). */
internal object ContractFixtures {
    val dir: File = File(System.getProperty("ea.contract.dir") ?: "build/ea-contract")

    fun write(name: String, body: String) {
        dir.mkdirs()
        File(dir, name).writeText(body)
    }
}

/** The backend's `experience` projection (captured from bug_capsule_backend sdkExperienceConfig). */
internal object BackendConfig {
    private val doc: Map<String, Any?> by lazy {
        val text = BackendConfig::class.java.getResourceAsStream("/experience/backend-sdk-config.json")!!.readBytes().toString(Charsets.UTF_8)
        J.obj(Json.parse(text))!!
    }

    fun enabled(patch: (MutableMap<String, Any?>) -> Unit = {}): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val copy = deepCopy(doc["experience"]) as MutableMap<String, Any?>
        patch(copy)
        return copy
    }

    fun killed(): Map<String, Any?> = J.obj(doc["killed"])!!
    fun projectOff(): Map<String, Any?> = J.obj(doc["projectOff"])!!

    @Suppress("UNCHECKED_CAST")
    fun deepCopy(v: Any?): Any? = when (v) {
        is Map<*, *> -> LinkedHashMap<String, Any?>().also { m -> v.forEach { (k, x) -> m[k.toString()] = deepCopy(x) } }
        is List<*> -> v.map { deepCopy(it) }.toMutableList()
        else -> v
    }

    @Suppress("UNCHECKED_CAST")
    fun MutableMap<String, Any?>.sub(key: String) = this[key] as MutableMap<String, Any?>
}

/** An engine wired to fakes. */
internal class EngineRig(
    val root: File,
    val options: ExperienceOptions = ExperienceOptions.defaults(),
    random: Random = ScriptedRandom(),
    recorder: Boolean = false,
    val clock: FakeClock = FakeClock(),
    val host: FakeEaHost = FakeEaHost(),
    val transport: FakeEaTransport = FakeEaTransport(),
) {
    val scheduler = TaskScheduler(clock)
    var analytics = true
    var recording = false
    var recordingAnswered = false
    val recorders = ArrayList<FakeRecorder>()
    val store = ExperienceStore(root, clock::wall)
    val engine = ExperienceEngine(
        host, options, store, transport, scheduler, clock,
        { Consent(analytics, analytics && recording, recordingAnswered) },
        random,
        if (recorder) RecorderFactory { h -> FakeRecorder(h).also { recorders.add(it) } } else null,
    )

    init {
        host.remote(BackendConfig.enabled())
    }

    fun start() = apply {
        engine.start()
        scheduler.drain()
    }

    fun flush() {
        engine.flushNow()
        scheduler.drain()
    }

    fun m() = clock.monoMs
    fun w() = clock.wallMs

    fun screen(name: String, kind: String? = "push") {
        engine.newVisit(name, if (engine.screen == null) "initial" else "navigation", if (engine.screen == null) null else kind, m(), w())
    }

    fun tap(key: String = "id/pay_button", x: Double = 0.5, y: Double = 0.8, label: String? = null) {
        val el = linkedMapOf<String, Any?>("key" to key, "tag" to "Button", "role" to "button")
        if (label != null) el["label"] = label
        el["box"] = linkedMapOf("x" to 0.1, "y" to 0.75, "w" to 0.8, "h" to 0.08)
        el["interactive"] = true
        engine.interaction("ui.tap", EaTarget(el, x, y, 0.5, 0.5), mapOf("gesture" to "tap"), m(), w())
    }
}
