package dev.bugcapsule.android.experience

import dev.bugcapsule.android.core.Ids
import dev.bugcapsule.android.core.J
import dev.bugcapsule.android.core.Json
import java.util.Random

/** The project config as the engine sees it (null host remote = no backend). */
internal class RemoteView(
    val fresh: Boolean,
    val fetchedThisSession: Boolean,
    /** The global capture switch (`enabled`); false = kill switch. */
    val enabled: Boolean,
    /** The backend refused the credential. */
    val rejected: Boolean,
    val block: Map<String, Any?>?,
)

/** What the engine needs from the SDK runtime and the platform (tests pass a fake). */
internal interface ExperienceHost {
    val sdkName: String
    val sdkVersion: String
    val release: String?
    val environment: String

    /** False when consent (`setCollectionEnabled`) is off, `enabled(false)`, or replaying. */
    fun collecting(): Boolean
    fun remote(): RemoteView?
    fun refreshRemote()
    fun monitoringSid(): String?
    fun traceId(): String?
    fun captureDecision(): String

    /** Safe device context (contract §2.1.2). */
    fun device(): Map<String, Any?>

    /** Window size in dp and orientation (`{w, h, dpr, orientation}`). */
    fun view(): Map<String, Any?>
    fun direction(): String
    fun scrub(text: String): String
    fun isSensitiveKey(key: String): Boolean

    /** True on an unmetered network, false on a metered one, null when unknown (no permission). */
    fun unmetered(): Boolean?
    fun log(message: String)
}

internal interface Clock {
    fun wall(): Long
    fun mono(): Long
}

/** Runs engine work off the main thread (the SDK's EA thread; tests run it inline or by hand). */
internal interface EaScheduler {
    fun post(task: Runnable)
    fun schedule(delayMs: Long, task: Runnable): () -> Unit
}

internal class Consent(val analytics: Boolean, val recording: Boolean, val recordingAnswered: Boolean)

/** The visual recorder (frames on Android); built by [RecorderFactory] when a session is recorded. */
internal interface Recorder {
    /** `live` stores chunks; `buffer` keeps the last `bufferMs` in memory until [promote]. */
    fun start(live: Boolean)
    fun promote()
    fun newVisit()

    /** Closes the open chunk now (flush, background). */
    fun checkpoint()
    fun stop()
}

internal interface RecorderHost {
    val maskAllText: Boolean
    val quality: Int
    val fps: Double
    val bufferMs: Long
    val sessionId: String
    fun t(mono: Long): Long
    fun screenVisitId(): String?
    fun nextChunkIndex(): Int

    /** Queues an encoded chunk (gzip JSON); false when recording must stop (budget, consent, session over). */
    fun store(gzipped: ByteArray, chunkIndex: Int): Boolean
    fun active(): Boolean
    fun log(message: String)
}

internal fun interface RecorderFactory {
    fun create(host: RecorderHost): Recorder?
}

/** Persisted session state (`state/session`). */
internal class EaSession(
    val id: String,
    val startedAt: Long,
    val startMono: Long,
    val anonymousId: String,
    var who: String?,
    val rate: Double,
    val sampled: Boolean,
    val continuationOf: String?,
) {
    var recState: RecordingState? = null
    var recRate: Double = 0.0
    var recReason: String? = null
    var lastScreen: String? = null
    var nextSeq = 0

    /** First seq not yet sealed into a persisted batch; restored after a process restart (unsealed events were never sent). */
    var sealedNext = 0
    var events = 0
    var dropped = 0
    var lastActivity: Long = startedAt
    var backgroundAt: Long? = null
    var backgroundAtMono: Long? = null
    var ended = false
    var nextChunk = 0
    var chunksSent = 0

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id, "startedAt" to startedAt, "startMono" to startMono, "anonymousId" to anonymousId, "who" to who,
        "rate" to rate, "sampled" to sampled, "continuationOf" to continuationOf, "recState" to recState?.wire,
        "recRate" to recRate, "recReason" to recReason, "lastScreen" to lastScreen, "sealedNext" to sealedNext,
        "events" to events, "dropped" to dropped, "lastActivity" to lastActivity, "backgroundAt" to backgroundAt,
        "backgroundAtMono" to backgroundAtMono, "ended" to ended, "nextChunk" to nextChunk, "chunksSent" to chunksSent,
    )

    companion object {
        fun fromJson(j: Map<String, Any?>): EaSession? = try {
            EaSession(
                id = j["id"] as String,
                startedAt = (j["startedAt"] as Number).toLong(),
                startMono = (j["startMono"] as Number).toLong(),
                anonymousId = j["anonymousId"] as String,
                who = j["who"] as? String,
                rate = (j["rate"] as Number).toDouble(),
                sampled = j["sampled"] as Boolean,
                continuationOf = j["continuationOf"] as? String,
            ).apply {
                recState = RecordingState.of(j["recState"] as? String)
                recRate = (j["recRate"] as? Number)?.toDouble() ?: 0.0
                recReason = j["recReason"] as? String
                lastScreen = j["lastScreen"] as? String
                sealedNext = (j["sealedNext"] as? Number)?.toInt() ?: 0
                nextSeq = sealedNext
                events = (j["events"] as? Number)?.toInt() ?: 0
                dropped = (j["dropped"] as? Number)?.toInt() ?: 0
                lastActivity = (j["lastActivity"] as? Number)?.toLong() ?: startedAt
                backgroundAt = (j["backgroundAt"] as? Number)?.toLong()
                backgroundAtMono = (j["backgroundAtMono"] as? Number)?.toLong()
                ended = j["ended"] == true
                nextChunk = (j["nextChunk"] as? Number)?.toInt() ?: 0
                chunksSent = (j["chunksSent"] as? Number)?.toInt() ?: 0
            }
        } catch (_: Exception) {
            null
        }
    }
}

internal class EaScreen(
    val key: String,
    val visitId: String,
    val source: String,
    val enteredMono: Long,
    var activeMs: Long,
    var lastMark: Long,
    var visible: Boolean,
    val override: Boolean,
)

/** Element of a ui.* event, resolved on the main thread (no text unless allowed). */
/**
 * A tap target. EA-59: [view] and [docY] are the tap's document frame (window `view` with `scrollY`/`docH`, and
 * `pos.docY` 0..1), sent only together; [layout] is the screen layout read on the main thread at the gesture.
 */
internal class EaTarget(
    val element: Map<String, Any?>,
    val x: Double,
    val y: Double,
    val relX: Double? = null,
    val relY: Double? = null,
    val view: Map<String, Any?>? = null,
    val docY: Double? = null,
    var layout: EaLayout? = null,
)

/** EA-59: window size (dp) and direction at a gesture, for its `layoutRev` (rotation and direction changes apply at once). */
internal class EaLayout(val w: Int, val h: Int, val direction: String)

internal class EngineStats {
    var recorded = 0
    var sealed = 0
    var dropped = 0
    var sent = 0
    var rejected = 0
    var purged = 0

    /** D66 b: properties, labels and events dropped by the per-event scrub budget (local `ea_props_dropped_budget`). */
    var propsDroppedBudget = 0
}

/**
 * The Experience Analytics engine: session rules, event pipeline, sampling,
 * consent, kill switch, batching, uploads and recording orchestration.
 * Platform hooks (touches, screens, frames) live in the Android glue; this
 * class is plain JVM so the rules are unit-tested without a device.
 * Every method is synchronized and does only memory work on the caller's
 * thread, except [flushNow] / [sealSync] (disk, network), which run on the
 * EA thread (or, for a crash, on the crashing thread).
 */
internal class ExperienceEngine(
    private val host: ExperienceHost,
    val options: ExperienceOptions,
    val store: ExperienceStore,
    private val transport: ExperienceTransport?,
    private val scheduler: EaScheduler,
    private val clock: Clock,
    private val consent: () -> Consent,
    private val random: Random = Random(),
    private val recorderFactory: RecorderFactory? = null,
    private val frameDeliveryAllowed: Boolean = true,
) {
    @Volatile
    var state: ExperienceState = ExperienceState.OFF
        private set
    var eff: EffectiveExperience? = null
        private set
    var session: EaSession? = null
        private set
    var screen: EaScreen? = null
        private set
    val stats = EngineStats()

    private var started = false
    private var pending = ArrayList<EaEvent>()
    private var buffer = ArrayList<EaEvent>()
    private var userId: String? = null
    private var layoutVersion = options.layoutVersion
    private var configVersion = 0
    private var serverRefused = false
    private var haltedPurged = false
    private var flushTimer: (() -> Unit)? = null
    private var lastSessionWrite = 0L

    // Uploads.
    private val failures = IntArray(2)
    private val retryAt = LongArray(2)
    private var epoch = 0
    private val acked = LinkedHashSet<String>()

    // Recording.
    @Volatile
    private var recorder: Recorder? = null
    private var recStartedAt = 0L
    private var chunkBytes = 0L
    private var finishing: Pair<String, Long>? = null

    /** The last tap (seq, mono, visit) for `ui.response` navigation signals. */
    private var lastTap: Triple<Int, Long, String?>? = null

    val capturing: Boolean get() = state == ExperienceState.ACTIVE || state == ExperienceState.PENDING
    val recorderRunning: Boolean get() = recorder != null

    private fun log(m: String) = host.log(m)

    // --------------------------------------------------------- lifecycle

    @Synchronized
    fun start() {
        if (started) return
        started = true
        userId = null // never persisted: identify() applies to this process and forward only (D6)
        evaluate()
    }

    /** Re-checks consent, collection, project config and kill switch. */
    @Synchronized
    fun evaluate() {
        if (!started) return
        val c = consent()
        if (!c.analytics) return halt(ExperienceState.CONSENT_REQUIRED, true)
        if (!host.collecting()) return halt(ExperienceState.COLLECTION_DISABLED, true)
        val r = host.remote() ?: return halt(ExperienceState.NOT_CONFIGURED, false)
        // A refusal by the Experience Analytics endpoints (403/404) holds for this process.
        if (state == ExperienceState.UNSUPPORTED || serverRefused) return
        if (r.rejected || !r.enabled) return halt(ExperienceState.DISABLED, true)
        // Fail closed: a config fetched in this process, or a cached one within its TTL.
        if (!r.fetchedThisSession && !r.fresh) return toPending()
        val remote = RemoteExperience.parse(r.block)
        if (remote == null || !remote.enabled) return halt(ExperienceState.DISABLED, true)
        eff = EffectiveExperience(remote, options)
        if (remote.version > configVersion) configVersion = remote.version
        when (state) {
            ExperienceState.ACTIVE -> applyRecordingDecision()
            ExperienceState.SAMPLED_OUT -> {}
            else -> activate()
        }
    }

    private fun toPending() {
        if (state == ExperienceState.ACTIVE || state == ExperienceState.PENDING) return
        state = ExperienceState.PENDING
        haltedPurged = false
    }

    private fun readSession(): EaSession? = store.get(SESSION_KEY)?.let {
        try {
            J.obj(Json.parse(it))?.let(EaSession::fromJson)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeSession(force: Boolean = true) {
        val s = session ?: return
        val now = clock.wall()
        if (!force && now - lastSessionWrite < 5_000) return
        lastSessionWrite = now
        store.put(SESSION_KEY, Json.stringify(s.toJson()))
    }

    fun anonymousId(): String {
        val id = store.get(ANON_KEY)?.trim()
        if (id != null && UUID.matches(id)) return id
        return Ids.uuidV4().also { store.put(ANON_KEY, it) }
    }

    private fun rotateAnonymousId(): String = Ids.uuidV4().also { store.put(ANON_KEY, it) }

    private fun activate() {
        val e = eff ?: return
        val timeout = e.backgroundTimeoutMs
        val now = clock.wall()
        val mono = clock.mono()
        val prior = readSession()
        val anon = anonymousId()
        val resumable = prior != null && !prior.ended && prior.anonymousId == anon && mono >= prior.startMono &&
            prior.backgroundAt != null && now - prior.backgroundAt!! in 0..timeout
        var s: EaSession
        var fresh = false
        if (resumable) {
            s = prior!!
            s.backgroundAt = null
            s.backgroundAtMono = null
            s.nextSeq = s.sealedNext
        } else {
            if (prior != null && !prior.ended && prior.sampled && prior.anonymousId == anon) closeOrphan(prior)
            fresh = true
            val first = pending.minOfOrNull { it.mono } ?: mono
            val firstWall = pending.minOfOrNull { it.ts } ?: now
            val split = prior != null && prior.anonymousId == anon && prior.backgroundAt != null
            s = EaSession(
                id = Ids.uuidV4(),
                startedAt = minOf(now, firstWall),
                startMono = minOf(mono, first),
                anonymousId = anon,
                who = null,
                rate = e.analyticsRate,
                sampled = e.analyticsRate > 0 && random.nextDouble() < e.analyticsRate,
                continuationOf = if (split) prior!!.id else null,
            )
        }
        session = s
        writeSession()
        if (!s.sampled) {
            state = ExperienceState.SAMPLED_OUT
            pending = ArrayList()
            return
        }
        state = ExperienceState.ACTIVE
        haltedPurged = false
        val queued = pending
        pending = ArrayList()
        if (fresh) {
            push(base("session.start", s.startMono, s.startedAt).also { it.view = host.view() })
        }
        // identify() called while nothing was captured: it applies from here on, and says so.
        userId?.let { u ->
            userId = null
            applyIdentify(s, u, mono, now, null)
        }
        for (ev in queued) {
            val u = ev.pendingUser
            if (ev.type == "identity.identify" && u != null) applyIdentify(session ?: s, u, ev.mono, ev.ts, ev) else push(ev)
        }
        applyRecordingDecision()
        scheduleFlushTimer()
        scheduler.post { flushNow() }
    }

    /**
     * A session the previous process left open (killed in the background
     * past the timeout, or killed in the foreground): its visit and session
     * end at its last known activity, so it is not left "in progress".
     */
    private fun closeOrphan(prior: EaSession) {
        val at = prior.backgroundAt ?: prior.lastActivity
        val atMono = prior.backgroundAtMono ?: (prior.startMono + (at - prior.startedAt))
        val reason = if (prior.backgroundAt != null) "background" else "abnormal"
        val end = base("session.end", atMono, at)
        end.props = linkedMapOf("reason" to reason)
        end.seq = prior.sealedNext
        end.t = (atMono - prior.startMono).coerceAtLeast(0)
        prior.ended = true
        sealEvents(prior, listOf(end), blockFor(prior))
        prior.sealedNext++
    }

    private fun scheduleFlushTimer() {
        flushTimer?.invoke()
        val every = (eff?.remote?.flushIntervalSeconds ?: 10) * 1000L
        val ep = epoch
        flushTimer = scheduler.schedule(every) {
            flushNow()
            synchronized(this) { if (ep == epoch && state == ExperienceState.ACTIVE) scheduleFlushTimer() }
        }
    }

    /** Stops capture. [purge] also deletes queued batches/chunks and the session. */
    @Synchronized
    fun halt(next: ExperienceState, purge: Boolean) {
        if (state == next && (!purge || haltedPurged)) return
        haltedPurged = purge
        state = next
        flushTimer?.invoke()
        flushTimer = null
        stopRecorder()
        pending = ArrayList()
        buffer = ArrayList()
        screen = null
        lastTap = null
        if (purge) {
            purgeLocal()
            session = null
            store.remove(SESSION_KEY)
            userId = null
        }
    }

    private fun purgeLocal() {
        stats.purged++
        epoch++
        failures.fill(0)
        retryAt.fill(0)
        acked.clear()
        finishing = null
        store.remove(ACKED_KEY)
        store.purge(null)
    }

    /** `stop()`: capture ends, queued data is deleted. */
    @Synchronized
    fun stop() {
        halt(ExperienceState.OFF, true)
        started = false
    }

    /** SDK shutdown: buffered events are sealed (kept for the next launch). */
    fun dispose() {
        synchronized(this) {
            flushTimer?.invoke()
            flushTimer = null
            stopRecorder()
        }
        sealSync()
        synchronized(this) {
            state = ExperienceState.OFF
            started = false
            epoch++
        }
    }

    /** Consent withdrawn for analytics: stop and delete everything queued. */
    @Synchronized
    fun onAnalyticsConsentWithdrawn() {
        haltedPurged = false
        halt(ExperienceState.CONSENT_REQUIRED, true)
        // A new consent must not link back to activity before the withdrawal.
        store.remove(ANON_KEY)
    }

    /** Consent withdrawn for recording: queued chunks go, analytics continue. */
    @Synchronized
    fun onRecordingConsentWithdrawn() {
        purgeChunks()
        applyRecordingDecision()
    }

    @Synchronized
    fun onCollectionDisabled() = halt(ExperienceState.COLLECTION_DISABLED, true)

    /** `BugCapsule.clearLocalData()`: queues, session and device id go; capture (if on) restarts fresh. */
    @Synchronized
    fun onLocalDataCleared() {
        if (capturing) {
            haltedPurged = false
            halt(ExperienceState.OFF, true)
            store.clear(keep = setOf(CONSENT_ANALYTICS, CONSENT_RECORDING))
            if (started) evaluate()
            return
        }
        // Not capturing (consent withdrawn, collection off, disabled): the files go, the state and its reason stay.
        purgeLocal()
        session = null
        userId = null
        store.clear(keep = setOf(CONSENT_ANALYTICS, CONSENT_RECORDING))
    }

    // ----------------------------------------------------------- events

    fun base(type: String, mono: Long, wall: Long): EaEvent = EaEvent(Ids.uuidV4(), type, mono, wall)

    /** Adds an event from autocapture or the API (null when not capturing). */
    @Synchronized
    fun add(e: EaEvent): EaEvent? {
        if (!capturing) return null
        val sc = screen
        if (sc != null && e.screenKey == null && e.type != "session.start" && e.type != "session.end") {
            e.screenKey = sc.key
            e.screenVisitId = sc.visitId
        }
        if (e.type.startsWith("ui.") && e.screenKey == null) return null // a ui event needs a screen (validator)
        if (e.type.startsWith("ui.") || e.type == "screen.view") e.layoutRev = e.layoutRev ?: layoutRev()
        if (e.traceId == null && e.type in TRACED) host.traceId()?.let { e.traceId = it }
        if (e.json().length > Ea.MAX_EVENT_BYTES - 200) {
            e.props = null
            e.element = e.element?.minus("label")
            if (e.json().length > Ea.MAX_EVENT_BYTES - 200) {
                stats.dropped++
                return null
            }
        }
        if (state == ExperienceState.PENDING) {
            if (pending.size < Ea.MAX_PENDING) pending.add(e) else stats.dropped++
            return e
        }
        push(e)
        return e
    }

    private fun push(e: EaEvent) {
        val s = session ?: return
        if (state != ExperienceState.ACTIVE) return
        val max = eff?.remote?.maxEventsPerSession ?: 5000
        if (s.events >= max && !Ea.isControl(e.type)) {
            s.dropped++
            stats.dropped++
            return
        }
        s.events++
        e.seq = s.nextSeq++
        e.t = (e.mono - s.startMono).coerceAtLeast(0)
        if (e.type != "app.lifecycle" && e.type != "session.end" && e.type != "freeze" && e.type != "error") {
            s.lastActivity = maxOf(s.lastActivity, e.ts)
            writeSession(force = false)
        }
        buffer.add(e)
        stats.recorded++
        if (buffer.size >= Ea.SEAL_AT) scheduler.post { flushNow() }
    }

    private fun layoutRev(l: EaLayout): String = EaNormalize.layoutRev(layoutVersion, l.direction, l.w, l.h)

    private fun layoutRev(): String {
        val v = host.view()
        val w = (v["w"] as? Number)?.toInt() ?: 0
        val h = (v["h"] as? Number)?.toInt() ?: 0
        return EaNormalize.layoutRev(layoutVersion, host.direction(), w, h)
    }

    @Synchronized
    fun setLayoutVersion(v: String?) {
        layoutVersion = EaNormalize.layoutVersion(v)
    }

    /** Session block of a batch (a snapshot: a later identify/reset never changes who earlier events belong to). */
    private fun blockFor(s: EaSession): Map<String, Any?> {
        val c = consent()
        val rec = s.recState
        val recording = LinkedHashMap<String, Any?>()
        recording["state"] = wireRecording(s, rec ?: RecordingState.DISABLED).wire
        recording["rate"] = s.recRate.coerceIn(0.0, 1.0)
        s.recReason?.let { recording["reason"] = it }
        val b = LinkedHashMap<String, Any?>()
        b["id"] = s.id
        b["startedAt"] = s.startedAt
        b["anonymousId"] = s.anonymousId
        // Linked to a person only when the project turned identity on (backend default off) and only forward (D6).
        if (userId != null && eff?.remote?.identityEnabled == true && session === s) b["userId"] = userId
        host.monitoringSid()?.let { b["monitoringSid"] = it }
        b["sampling"] = linkedMapOf(
            "analytics" to linkedMapOf("rate" to s.rate.coerceIn(0.000001, 1.0), "reason" to "sampled_in"),
            "recording" to recording,
            "capsule" to linkedMapOf("decision" to host.captureDecision()),
        )
        b["consent"] = linkedMapOf(
            "analytics" to "granted",
            "recording" to if (c.recording) "granted" else if (c.recordingAnswered) "denied" else "unknown",
        )
        b["device"] = host.device()
        if (configVersion > 0) b["configVersion"] = configVersion
        s.continuationOf?.let { b["continuationOf"] = it }
        return b
    }

    /** The server alone sets `budget_exceeded`: a device budget or server stop is `not_sampled` before any chunk, `partial` after. */
    private fun wireRecording(s: EaSession, st: RecordingState): RecordingState =
        if (st != RecordingState.BUDGET_EXCEEDED) st else if (s.chunksSent > 0) RecordingState.PARTIAL else RecordingState.NOT_SAMPLED

    private fun batchJson(block: Map<String, Any?>, events: List<EaEvent>, dropped: Int): ByteArray {
        val head = LinkedHashMap<String, Any?>()
        head["schema"] = Ea.SCHEMA
        head["sentAt"] = 0
        head["sdk"] = linkedMapOf("name" to host.sdkName.take(50), "version" to host.sdkVersion.take(50))
        head["platform"] = Ea.PLATFORM
        // D46: screen keys are native screen names (the backend never reads a `#` fragment as a route).
        head["routeMode"] = EaPrivacy.ROUTE_MODE_NATIVE
        host.release?.let { head["release"] = it.take(200) }
        head["environment"] = host.environment.take(64)
        if (dropped > 0) head["dropped"] = dropped
        head["session"] = block
        val json = Json.stringify(head)
        val sb = StringBuilder(json.length + events.size * 300)
        sb.append(json, 0, json.length - 1).append(",\"events\":[")
        events.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append(e.json())
        }
        sb.append("]}")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun batchLimits(): QueueLimits {
        val remoteBytes = eff?.remote?.offlineQueueBytes?.takeIf { it > 0 }
        return QueueLimits(
            options.queueMaxBatches,
            if (remoteBytes != null) minOf(options.queueMaxBytes, remoteBytes) else options.queueMaxBytes,
            options.queueMaxAgeMs,
        )
    }

    private fun chunkLimits() = QueueLimits(options.chunkQueueMaxCount, options.chunkQueueMaxBytes, options.chunkQueueMaxAgeMs)

    /** Writes [events] of [s] as persisted batches (≤ 500 events, ≤ 1 MiB each). Disk work. */
    private fun sealEvents(s: EaSession, events: List<EaEvent>, block: Map<String, Any?>) {
        var i = 0
        while (i < events.size) {
            var bytes = 0
            var n = 0
            while (i + n < events.size && n < Ea.MAX_EVENTS_PER_BATCH && bytes < Ea.MAX_BATCH_RAW_BYTES - Ea.MAX_EVENT_BYTES) {
                bytes += events[i + n].json().length + 1
                n++
            }
            val slice = events.subList(i, i + n)
            i += n
            val dropped = s.dropped
            s.dropped = 0
            val body = batchJson(block, slice, dropped)
            val r = store.enqueue(QueueKind.BATCH, s.id, body, batchLimits(), events = slice.size, carried = dropped)
            if (r.kept) stats.sealed += slice.size
            // Queue bounds hit (offline too long): the oldest went; their count travels in the next batch.
            val lost = r.events + if (r.kept) 0 else slice.size
            val carried = r.carried + if (r.kept) 0 else dropped
            if (lost + carried > 0) {
                stats.dropped += lost
                val cur = session ?: s
                cur.dropped += lost + carried
            }
            s.sealedNext = maxOf(s.sealedNext, (slice.lastOrNull()?.seq ?: -1) + 1)
        }
    }

    /** Seals the buffered events now on the calling thread (crash, dispose). */
    fun sealSync() {
        val (s, items, block) = synchronized(this) {
            val s = session ?: return
            if (buffer.isEmpty()) return
            val items = buffer
            buffer = ArrayList()
            Triple(s, items, blockFor(s))
        }
        synchronized(this) {
            sealEvents(s, items, block)
            if (session === s) writeSession()
        }
    }

    // ----------------------------------------------------------- uploads

    /** Seals and uploads both queues (EA thread). */
    fun flushNow() {
        if (state != ExperienceState.ACTIVE) return
        recorder?.checkpoint()
        sealSync()
        upload(QueueKind.BATCH)
        if (synchronized(this) { acked.isNotEmpty() }) upload(QueueKind.CHUNK)
    }

    private fun uploadAllowed(kind: QueueKind): Boolean {
        if (state != ExperienceState.ACTIVE) return false
        if (!consent().analytics || !host.collecting()) return false
        val r = host.remote() ?: return false
        if (r.rejected || !r.enabled) return false
        if (kind == QueueKind.CHUNK) {
            if (!frameDeliveryAllowed || acked.isEmpty() || !consent().recording) return false
            val e = eff ?: return false
            // Device budget (budgets.maxUploadBytesPerDevicePerDay) applies to recordings; analytics stay complete.
            if (uploadedToday() >= e.remote.maxUploadBytesPerDevicePerDay) return false
            if (e.wifiOnly && host.unmetered() != true) return false
        }
        return true
    }

    private fun upload(kind: QueueKind) {
        val t = transport ?: return
        val idx = kind.ordinal
        val ep: Int
        val records: List<QueueRecord>
        synchronized(this) {
            if (retryAt[idx] > clock.wall()) return
            ep = epoch
            val lost = store.expire(kind, if (kind == QueueKind.BATCH) batchLimits() else chunkLimits())
            if (lost.events > 0) session?.let { it.dropped += lost.events + lost.carried }
            records = store.list(kind)
        }
        for (rec in records) {
            val body: ByteArray = synchronized(this) {
                if (ep != epoch || !uploadAllowed(kind)) return
                if (kind == QueueKind.CHUNK && rec.sessionId !in acked) {
                    null
                } else {
                    try {
                        rec.read()
                    } catch (_: Exception) {
                        store.delete(rec)
                        null
                    }
                }
            } ?: continue
            val result = try {
                if (kind == QueueKind.BATCH) t.sendBatch(withSentAt(body, clock.wall())) else t.sendChunk(body)
            } catch (e: Exception) {
                EaSendResult.Retry(e.toString())
            }
            synchronized(this) {
                if (ep != epoch) return // purged while in flight: forget the result
                when (result) {
                    is EaSendResult.Retry -> {
                        failures[idx]++
                        val exp = minOf(BACKOFF_MAX_MS, BACKOFF_BASE_MS * (1L shl minOf(failures[idx] - 1, 16)))
                        var delay = Math.round(exp * (0.8 + random.nextDouble() * 0.4))
                        val ra = result.retryAfterMs
                        if (ra != null && ra > delay) delay = ra
                        retryAt[idx] = clock.wall() + delay
                        scheduler.schedule(delay) { upload(kind) }
                        return
                    }
                    is EaSendResult.Disabled, is EaSendResult.Unsupported -> {
                        onRefused(kind, result)
                        return
                    }
                    else -> {
                        failures[idx] = 0
                        retryAt[idx] = 0
                        store.delete(rec)
                        onResult(kind, rec, body, result)
                    }
                }
            }
        }
    }

    private fun onRefused(kind: QueueKind, result: EaSendResult) {
        val unsupported = result is EaSendResult.Unsupported
        if (kind == QueueKind.CHUNK) {
            // Recording refused (project recording off, session not recording): analytics continue.
            val s = session
            endRecording(if (unsupported) RecordingState.UNSUPPORTED_PLATFORM else if ((s?.chunksSent ?: 0) > 0) RecordingState.PARTIAL else RecordingState.DISABLED)
            purgeChunks()
            return
        }
        if (unsupported) {
            log("this backend has no Experience Analytics (404); off for this process, queued data kept")
            halt(ExperienceState.UNSUPPORTED, false)
            return
        }
        log("the backend refused Experience Analytics (403 capture_disabled); capture stopped and the queue deleted")
        serverRefused = true
        halt(ExperienceState.DISABLED, true)
        host.refreshRemote()
    }

    private fun onResult(kind: QueueKind, rec: QueueRecord, body: ByteArray, result: EaSendResult) {
        if (result is EaSendResult.Rejected) {
            stats.rejected++
            if (kind == QueueKind.CHUNK && result.code == "quota_exceeded") {
                endRecording(RecordingState.BUDGET_EXCEEDED)
                purgeChunks()
            }
            return
        }
        val json = (result as? EaSendResult.Ok)?.json ?: emptyMap()
        val directive = J.str(J.obj(json["session"])?.get("recording"))
        if (kind == QueueKind.CHUNK) {
            session?.let { if (it.id == rec.sessionId) it.chunksSent++ }
            addUploaded(rec.size)
            if (directive == "stop" && session?.recState == RecordingState.RECORDING) {
                endRecording(RecordingState.BUDGET_EXCEEDED)
                purgeChunks()
            }
            return
        }
        stats.sent++
        J.list(json["rejected"])?.let { stats.rejected += it.size }
        // The server accepts chunks once a batch told it this session is recording (contract §2.2).
        if (directive != "stop" && String(body, Charsets.UTF_8).contains(RECORDING_MARKER)) {
            acked.add(rec.sessionId)
            while (acked.size > 20) acked.remove(acked.first())
            store.put(ACKED_KEY, acked.joinToString(","))
        }
        if (directive == "stop" && session?.recState == RecordingState.RECORDING) {
            // Server directive (e.g. project recording budget used up): stop and drop unsent chunks.
            endRecording(if ((session?.chunksSent ?: 0) > 0) RecordingState.PARTIAL else RecordingState.BUDGET_EXCEEDED)
            purgeChunks()
        }
        val v = (json["configVersion"] as? Number)?.toInt()
        if (v != null && v > configVersion) {
            configVersion = v
            host.refreshRemote()
        }
    }

    /** Milliseconds until the next retry of [kind] (0 when not backing off). */
    @Synchronized
    fun backoffMs(kind: QueueKind): Long = maxOf(0, retryAt[kind.ordinal] - clock.wall())

    // ----------------------------------------------------------- screens

    private fun accrue(at: Long) {
        val sc = screen ?: return
        if (sc.visible) sc.activeMs += (at - sc.lastMark).coerceIn(0, Ea.IDLE_MS)
        sc.lastMark = at
    }

    /** Marks user activity for active dwell. */
    @Synchronized
    fun activity(mono: Long) = accrue(mono)

    /** Ends the current visit (screen.leave) and starts a new one (screen.view). */
    @Synchronized
    fun newVisit(rawKey: String, source: String, navKind: String?, mono: Long, wall: Long, override: Boolean = false) {
        if (!capturing) return
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val key = EaNormalize.screenKey(rawKey, budget)
        budgetDrops(budget)
        if (key == null) return
        val prev = screen
        if (prev != null && prev.key == key && !override) return
        if (prev != null) {
            val tap = lastTap
            if (tap != null && tap.third == prev.visitId && mono - tap.second in 0..(eff?.remote?.responseWindowMs ?: RESPONSE_WINDOW_MS)) {
                // The tap that led here got a response (input to dead-tap detection).
                add(base("ui.response", mono, wall).also {
                    it.props = linkedMapOf("forSeq" to tap.first, "kind" to "navigation", "afterMs" to (mono - tap.second))
                })
            }
            lastTap = null
            if (navKind != null) {
                add(base("nav.change", mono, wall).also { it.props = linkedMapOf("from" to prev.key, "to" to key, "kind" to navKind) })
            }
            leave(prev, false, mono, wall)
        } else if (source == "initial" && navKind != null) {
            session?.lastScreen?.let { last -> add(base("nav.change", mono, wall).also { it.props = linkedMapOf("from" to last, "to" to key, "kind" to navKind) }) }
        }
        screen = EaScreen(key, Ids.uuidV4(), source, mono, 0, mono, true, override)
        add(base("screen.view", mono, wall).also {
            it.view = host.view()
            it.props = linkedMapOf("source" to source)
        })
        session?.let {
            it.lastScreen = key
            writeSession()
        }
        recorder?.newVisit()
        recordingTrigger(screenKey = key)
    }

    private fun leave(sc: EaScreen, exit: Boolean, mono: Long, wall: Long) {
        accrue(mono)
        add(base("screen.leave", mono, wall).also {
            it.screenKey = sc.key
            it.screenVisitId = sc.visitId
            it.props = linkedMapOf("activeMs" to sc.activeMs, "exit" to exit)
        })
    }

    /** App override: a pattern like `checkout/payment` (never an id); starts a new visit. */
    @Synchronized
    fun setScreenName(name: String, mono: Long, wall: Long) {
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val key = EaNormalize.screenKey(name, budget)
        if (budgetDrops(budget)) return
        if (key == null) return log("setScreenName ignored: empty name")
        if (screen?.key == key) return
        newVisit(key, "override", if (screen != null) "push" else null, mono, wall, override = true)
    }

    // -------------------------------------------------------- interactions

    /** A logical tap / double tap / long press with its resolved element. */
    @Synchronized
    fun interaction(type: String, target: EaTarget, props: Map<String, Any?>?, mono: Long, wall: Long) {
        val e = eff ?: if (state == ExperienceState.PENDING) null else return
        if (e != null) {
            val ac = e.autocapture
            if (type == "ui.tap" && !ac.taps) return
            if ((type == "ui.double_tap" || type == "ui.long_press") && !ac.gestures) return
        }
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val element = safeElement(target.element, e, budget)
        budgetDrops(budget)
        // D62 g: an element key that could not be normalized drops the event.
        if (element?.get("key") == EaNormalize.DROPPED_KEY) return
        accrue(mono)
        val ev = base(type, mono, wall)
        ev.element = element
        val pos = linkedMapOf<String, Any?>("x" to EaNormalize.unit(target.x), "y" to EaNormalize.unit(target.y))
        target.relX?.let { pos["relX"] = EaNormalize.unit(it) }
        target.relY?.let { pos["relY"] = EaNormalize.unit(it) }
        val docY = target.docY
        if (docY != null && target.view?.get("docH") != null) {
            pos["docY"] = EaNormalize.unit(docY)
            ev.view = LinkedHashMap(target.view)
        }
        ev.pos = pos
        target.layout?.let { ev.layoutRev = layoutRev(it) }
        if (!props.isNullOrEmpty()) ev.props = LinkedHashMap(props)
        val added = add(ev)
        if (added != null && type == "ui.tap" && added.seq >= 0) lastTap = Triple(added.seq, mono, screen?.visitId)
    }

    @Synchronized
    fun swipe(x: Double, y: Double, direction: String, distance: Double, mono: Long, wall: Long) {
        if (eff?.autocapture?.gestures == false) return
        accrue(mono)
        add(base("ui.swipe", mono, wall).also {
            it.pos = linkedMapOf("x" to EaNormalize.unit(x), "y" to EaNormalize.unit(y))
            it.props = linkedMapOf("direction" to direction, "distance" to EaNormalize.unit(distance))
        })
    }

    @Synchronized
    fun scroll(maxDepth: Double, view: Map<String, Any?>, mono: Long, wall: Long, layout: EaLayout? = null) {
        if (eff?.autocapture?.scroll == false) return
        accrue(mono)
        add(base("ui.scroll", mono, wall).also {
            it.view = view
            layout?.let { l -> it.layoutRev = layoutRev(l) }
            it.props = linkedMapOf("maxDepth" to EaNormalize.unit(maxDepth))
        })
    }

    @Synchronized
    fun error(errorEventId: String?, traceId: String?, capsuleId: String?, handled: Boolean, kind: String, mono: Long, wall: Long) {
        if (eff?.autocapture?.errors == false) return
        val ev = base("error", mono, wall)
        ev.props = linkedMapOf("handled" to handled, "kind" to kind.take(40))
        errorEventId?.let(::eventUuid)?.let { ev.errorEventId = it }
        traceId?.takeIf { TRACE.matches(it) && !it.all { c -> c == '0' } }?.let { ev.traceId = it }
        capsuleId?.takeIf { CAPSULE.matches(it) }?.let { ev.capsuleId = it }
        add(ev)
        recordingTrigger(error = true)
    }

    @Synchronized
    fun freeze(durationMs: Long, kind: String, mono: Long, wall: Long) {
        if (eff?.autocapture?.freezes == false) return
        add(base("freeze", mono, wall).also { it.props = linkedMapOf("durationMs" to durationMs.coerceIn(0, 3_600_000), "kind" to kind) })
        recordingTrigger(freeze = true)
    }

    /**
     * The app is crashing: the error and the session end are sealed to disk
     * on this thread (uploaded at the next launch). The session ends `crashed`.
     */
    fun crash(errorEventId: String?, traceId: String?, capsuleId: String?, mono: Long, wall: Long) {
        synchronized(this) {
            if (state != ExperienceState.ACTIVE) return
            error(errorEventId, traceId, capsuleId, false, "crash", mono, wall)
            screen?.let { leave(it, true, mono, wall) }
            screen = null
            add(base("session.end", mono, wall).also { it.props = linkedMapOf("reason" to "crashed") })
            session?.ended = true
            stopRecorder()
        }
        sealSync()
    }

    // ----------------------------------------------------------- lifecycle

    @Synchronized
    fun onBackground(mono: Long, wall: Long) {
        if (state != ExperienceState.ACTIVE) return
        add(base("app.lifecycle", mono, wall).also { it.props = linkedMapOf("state" to "background") })
        accrue(mono)
        screen?.visible = false
        session?.let {
            it.backgroundAt = wall
            it.backgroundAtMono = mono
        }
        writeSession()
        recorder?.checkpoint()
        scheduler.post { flushNow() }
    }

    /** Back in the foreground: the same session within the background timeout (an external payment app returns here), else a new one. */
    @Synchronized
    fun onForeground(mono: Long, wall: Long) {
        val s = session
        when (state) {
            ExperienceState.ACTIVE -> {
                val bg = s?.backgroundAt
                if (s != null && bg != null && wall - bg > (eff?.backgroundTimeoutMs ?: 30_000)) {
                    rollover("background", false, mono, wall)
                    return
                }
                s?.backgroundAt = null
                s?.backgroundAtMono = null
                screen?.let {
                    it.visible = true
                    it.lastMark = mono
                }
                add(base("app.lifecycle", mono, wall).also { it.props = linkedMapOf("state" to "foreground") })
                writeSession()
            }
            ExperienceState.SAMPLED_OUT -> {
                val bg = s?.backgroundAt
                if (s != null && bg != null && wall - bg > (eff?.backgroundTimeoutMs ?: 30_000)) {
                    // A new session gets a new sampling decision.
                    session = null
                    store.remove(SESSION_KEY)
                    state = ExperienceState.PENDING
                    evaluate()
                }
            }
            else -> evaluate()
        }
    }

    /** Sampled-out sessions still track background time, so the next session starts on time. */
    @Synchronized
    fun onBackgroundSampledOut(wall: Long) {
        if (state != ExperienceState.SAMPLED_OUT) return
        session?.backgroundAt = wall
        writeSession()
    }

    /** Ends the current session (screen.leave + session.end), seals it and starts a new one. */
    private fun rollover(reason: String, newIdentity: Boolean, mono: Long, wall: Long) {
        val old = session ?: return
        val e = eff ?: return
        val sc = screen
        val endMono = if (reason == "background") old.backgroundAtMono ?: mono else mono
        val endWall = if (reason == "background") old.backgroundAt ?: wall else wall
        if (sc != null) {
            val leave = base("screen.leave", endMono, endWall)
            leave.screenKey = sc.key
            leave.screenVisitId = sc.visitId
            leave.props = linkedMapOf("activeMs" to sc.activeMs, "exit" to true)
            bufferDirect(old, leave)
        }
        bufferDirect(old, base("session.end", endMono, endWall).also { it.props = linkedMapOf("reason" to reason) })
        old.ended = true
        val items = buffer
        buffer = ArrayList()
        val block = blockFor(old)
        sealEvents(old, items, block)
        store.put(SESSION_KEY, Json.stringify(old.toJson()))
        if (newIdentity) {
            userId = null
            rotateAnonymousId()
        }
        finishRecording()
        chunkBytes = 0
        lastTap = null
        val s = EaSession(
            id = Ids.uuidV4(),
            startedAt = wall,
            startMono = mono,
            anonymousId = anonymousId(),
            who = null,
            rate = e.analyticsRate,
            sampled = e.analyticsRate > 0 && random.nextDouble() < e.analyticsRate,
            continuationOf = if (reason == "background") old.id else null,
        )
        session = s
        screen = null
        writeSession()
        if (!s.sampled) {
            state = ExperienceState.SAMPLED_OUT
            return
        }
        push(base("session.start", mono, wall).also { it.view = host.view() })
        if (sc != null) newVisit(sc.key, "initial", null, mono, wall)
        applyRecordingDecision()
    }

    private fun bufferDirect(s: EaSession, e: EaEvent) {
        e.seq = s.nextSeq++
        e.t = (e.mono - s.startMono).coerceAtLeast(0)
        buffer.add(e)
        stats.recorded++
    }

    // ------------------------------------------------------------ identity

    /** Links this session (from now on) to [id]; a different user than the current one starts a new session. */
    @Synchronized
    fun identify(id: String, mono: Long, wall: Long) {
        if (id.isEmpty() || id.length > 200) return log("identify ignored: userId must be 1-200 characters")
        if (state == ExperienceState.PENDING) {
            // Buffered at its position (D39): events before it stay without the user id.
            if (pending.size < Ea.MAX_PENDING) {
                pending.add(base("identity.identify", mono, wall).also { it.pendingUser = id })
            } else {
                stats.dropped++
            }
            return
        }
        val s = session
        if (s == null || !capturing) {
            // Not capturing: nothing is recorded before it, so it applies from the next session on.
            userId = id
            return
        }
        applyIdentify(s, id, mono, wall, null)
    }

    private fun applyIdentify(s: EaSession, id: String, mono: Long, wall: Long, event: EaEvent?) {
        val who = EaNormalize.identityHash(id, s.anonymousId)
        if (s.who == who && userId == id) return
        if (s.who != null && s.who != who) {
            // Account switch: the previous user's session ends; nothing carries over.
            rollover("reset", true, mono, wall)
        } else {
            // Linked forward only (D6): events before this call are sealed now, without the user id.
            val items = buffer
            buffer = ArrayList()
            if (items.isNotEmpty()) {
                val block = blockFor(s)
                sealEvents(s, items, block)
            }
        }
        userId = id
        val cur = session ?: return
        cur.who = EaNormalize.identityHash(id, cur.anonymousId)
        writeSession()
        val ev = event ?: base("identity.identify", mono, wall)
        ev.pendingUser = null
        push(ev)
    }

    /** Logout / account switch: ends the session and rotates the device id; nothing carries over. */
    @Synchronized
    fun reset(mono: Long, wall: Long) {
        if (!capturing || session == null || state == ExperienceState.PENDING) {
            pending = ArrayList() // what the previous user did before the config arrived is not linked to the next one
            userId = null
            store.remove(SESSION_KEY)
            session = null
            rotateAnonymousId()
            return
        }
        add(base("identity.reset", mono, wall))
        rollover("reset", true, mono, wall)
    }

    /**
     * Defense in depth for elements from any source (views, Compose, tests):
     * the key in canonical form, and a label only when element text is on
     * (D27), scrubbed like free text (D44, D45). While the config is pending
     * nothing says element text is allowed, so no label.
     */
    private val WHITESPACE_RUN = Regex("\\s+")

    private fun safeElement(element: Map<String, Any?>?, e: EffectiveExperience?, budget: EaNormalize.ScrubBudget? = null): Map<String, Any?>? {
        if (element == null) return null
        val out = LinkedHashMap(element)
        // D68 c: the main thread captured raw values (copied, capped); every rule runs here, on the EA executor.
        val fallback = out.remove(EaNormalize.FALLBACK_KEY_FIELD) as? String
        (out["key"] as? String)?.let { k ->
            var key = EaNormalize.elementKey(k, budget)
            if (key == null && fallback != null) key = EaNormalize.elementKey(fallback, budget)
            out["key"] = key ?: "view"
        }
        if (out["key"] == EaNormalize.DROPPED_KEY) return out
        if (out.containsKey("tag")) EaNormalize.tag(out["tag"] as? String)?.let { out["tag"] = it } ?: out.remove("tag")
        if (out.containsKey("role")) EaNormalize.role(out["role"] as? String)?.let { out["role"] = it } ?: out.remove("role")
        val label = (out["label"] as? String)?.trim()?.replace(WHITESPACE_RUN, " ")
        if (label != null) {
            val clean = if (e?.elementText == true && label.isNotEmpty()) EaNormalize.label(label, host::scrub, budget) else null
            if (clean.isNullOrBlank()) out.remove("label") else out["label"] = clean
        }
        return out
    }

    // ---------------------------------------------------------- custom API

    @Synchronized
    fun track(name: String, props: Map<String, Any?>?, mono: Long, wall: Long) {
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        if (!EaNormalize.isEventName(name)) return log("track ignored: invalid event name \"${name.take(40)}\"")
        // D44/D45: the backend rejects the whole batch for a name carrying a secret; never send it.
        if (EaNormalize.looksSensitive(name)) return log("track ignored: the event name looks like it carries a secret")
        if (!capturing) return
        val clean = clean(props, "track($name)", budget)
        clean["name"] = name
        add(base("custom", mono, wall).also { it.props = clean })
        recordingTrigger(event = name)
    }

    /** A business outcome seen by the app: always stored untrusted (trusted ones come from the server API). */
    @Synchronized
    fun outcome(name: String, status: OutcomeStatus, props: Map<String, Any?>?, mono: Long, wall: Long) {
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        if (!EaNormalize.isOutcomeName(name)) return log("outcome ignored: invalid name \"${name.take(40)}\"")
        if (EaNormalize.looksSensitive(name)) return log("outcome ignored: the name looks like it carries a secret")
        if (!capturing) return
        val clean = clean(props, "outcome($name)", budget)
        clean["name"] = name
        clean["status"] = status.wire
        add(base("outcome", mono, wall).also { it.props = clean })
        recordingTrigger(outcome = name to status.wire)
    }

    /** D66 b: counts what the per-event budget dropped; true when it dropped anything. */
    private fun budgetDrops(budget: EaNormalize.ScrubBudget): Boolean {
        if (budget.dropped == 0) return false
        stats.propsDroppedBudget += budget.dropped
        // A constant message: the host logs each distinct message once, so counts stay in [EngineStats].
        log("${EaNormalize.BUDGET_DIAGNOSTIC}: values or events went over the per-event scrub budget and were dropped")
        return true
    }

    private fun clean(props: Map<String, Any?>?, where: String, budget: EaNormalize.ScrubBudget? = null): LinkedHashMap<String, Any?> {
        val (out, dropped) = EaNormalize.cleanProps(props, eff?.propertyAllowlist ?: emptySet(), host::scrub, host::isSensitiveKey, budget)
        budget?.let { budgetDrops(it) }
        if (dropped.isNotEmpty()) log("$where: dropped properties not on the allowlist or invalid: ${dropped.take(10).joinToString()}")
        out.remove("name")
        out.remove("status")
        out.remove("outcomeKey")
        out.remove("interactive")
        return out
    }

    // ----------------------------------------------------------- recording

    /** Decides (once per session) whether it is recorded, then starts/stops the recorder. */
    @Synchronized
    fun applyRecordingDecision() {
        val s = session ?: return
        val e = eff ?: return
        if (state != ExperienceState.ACTIVE) return
        fun set(st: RecordingState, rate: Double, reason: String? = null) {
            s.recState = st
            s.recRate = rate
            s.recReason = reason
            writeSession()
        }
        if (!frameDeliveryAllowed || !e.recordingAllowed) {
            stopRecorder()
            return set(RecordingState.DISABLED, e.recordingRate)
        }
        if (!consent().recording) {
            if (s.recState == RecordingState.RECORDING) purgeChunks()
            stopRecorder()
            return set(RecordingState.CONSENT_DENIED, e.recordingRate)
        }
        if (recorderFactory == null) return set(RecordingState.UNSUPPORTED_PLATFORM, e.recordingRate)
        val prev = s.recState
        if (prev != null && prev != RecordingState.DISABLED && prev != RecordingState.CONSENT_DENIED && prev != RecordingState.UNSUPPORTED_PLATFORM) {
            if (prev == RecordingState.RECORDING) startRecorder(true)
            else if (prev == RecordingState.NOT_SAMPLED && triggerRules().isNotEmpty()) startRecorder(false)
            return
        }
        val rule = matchStaticRule()
        if (rule?.action == "skip") return set(RecordingState.RULE_SKIPPED, 0.0, "rule:${rule.id}")
        val rate = rule?.sampleRate ?: e.recordingRate
        val sampled = rate > 0 && random.nextDouble() < rate
        val reason = if (rule != null) "rule:${rule.id}" else "random"
        if (sampled && !takeDailySlot(e.remote.recording.maxSessionsPerDevicePerDay)) return set(RecordingState.BUDGET_EXCEEDED, rate, reason)
        set(if (sampled) RecordingState.RECORDING else RecordingState.NOT_SAMPLED, rate, reason)
        if (sampled) startRecorder(true) else if (triggerRules().isNotEmpty()) startRecorder(false)
    }

    private fun rules() = eff?.remote?.recording?.rules ?: emptyList()

    private fun triggerRules() = rules().filter { it.action == "record" && it.isTrigger }

    private fun matchStaticRule(): RecordingRule? {
        for (r in rules()) {
            if (r.isTrigger) continue
            if (r.platform != null && r.platform != Ea.PLATFORM) continue
            if (r.release != null && r.release != host.release) continue
            if (r.screenKey != null && r.screenKey != screen?.key) continue
            return r
        }
        return null
    }

    /** A later event may promote a buffered (not sampled) session to recorded. */
    private fun recordingTrigger(event: String? = null, outcome: Pair<String, String>? = null, error: Boolean = false, freeze: Boolean = false, screenKey: String? = null) {
        val s = session ?: return
        if (s.recState != RecordingState.NOT_SAMPLED || recorder == null) return
        for (r in triggerRules()) {
            val hit = (r.event != null && r.event == event) ||
                (r.outcomeName != null && outcome != null && r.outcomeName == outcome.first && (r.outcomeStatus == null || r.outcomeStatus == outcome.second)) ||
                (r.error == true && error) || (r.freeze == true && freeze)
            if (!hit) continue
            if (random.nextDouble() >= r.sampleRate) continue
            if (!takeDailySlot(eff!!.remote.recording.maxSessionsPerDevicePerDay)) return
            s.recState = RecordingState.RECORDING
            s.recRate = r.sampleRate
            s.recReason = if (r.error == true) "error_trigger" else "rule:${r.id}"
            writeSession()
            recorder?.promote()
            scheduler.post { flushNow() }
            return
        }
    }

    private fun dayOf(ms: Long): String {
        val f = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return f.format(java.util.Date(ms))
    }

    private fun counter(key: String): Pair<String, Long>? = store.get(key)?.let {
        val p = it.split('|')
        if (p.size == 2) p[0] to (p[1].toLongOrNull() ?: 0) else null
    }

    /** One recorded session per slot, `max` per device and day. */
    private fun takeDailySlot(max: Int): Boolean {
        val day = dayOf(clock.wall())
        val n = counter(REC_DAY_KEY)?.takeIf { it.first == day }?.second ?: 0
        if (n >= max) return false
        store.put(REC_DAY_KEY, "$day|${n + 1}")
        return true
    }

    private fun uploadedToday(): Long = counter(UP_DAY_KEY)?.takeIf { it.first == dayOf(clock.wall()) }?.second ?: 0

    private fun addUploaded(bytes: Long) {
        store.put(UP_DAY_KEY, "${dayOf(clock.wall())}|${uploadedToday() + bytes}")
    }

    private fun startRecorder(live: Boolean) {
        if (recorder != null) return
        val factory = recorderFactory ?: return
        val s = session ?: return
        recStartedAt = clock.wall()
        val rec = try {
            factory.create(recorderHost(s))
        } catch (e: Throwable) {
            log("recording could not start: $e")
            null
        }
        if (rec == null) {
            if (s.recState == RecordingState.RECORDING) s.recState = RecordingState.UNSUPPORTED_PLATFORM
            return
        }
        recorder = rec
        rec.start(live)
    }

    private fun recorderHost(s: EaSession): RecorderHost {
        val e = eff!!
        val engine = this
        return object : RecorderHost {
            override val maskAllText = e.maskAllText
            override val quality = if (e.remote.recording.quality == "low") 40 else 60
            override val fps = e.remote.recording.fps
            override val bufferMs = e.remote.recording.bufferSeconds * 1000L
            override val sessionId = s.id
            override fun t(mono: Long) = (mono - s.startMono).coerceAtLeast(0)
            override fun screenVisitId() = synchronized(engine) { if (session === s) screen?.visitId else null }
            override fun nextChunkIndex(): Int = synchronized(engine) { s.nextChunk++.also { writeSession() } }
            override fun store(gzipped: ByteArray, chunkIndex: Int): Boolean = engine.storeChunk(s, gzipped)
            override fun active(): Boolean = synchronized(engine) { recordingOpen(s.id) }
            override fun log(message: String) = engine.log(message)
        }
    }

    private fun recordingOpen(sessionId: String): Boolean {
        val live = session?.id == sessionId && session?.recState == RecordingState.RECORDING
        val f = finishing
        val ending = f != null && f.first == sessionId && clock.wall() < f.second
        return frameDeliveryAllowed && state == ExperienceState.ACTIVE && (live || ending) && consent().recording
    }

    private fun storeChunk(s: EaSession, body: ByteArray): Boolean {
        synchronized(this) {
            if (!recordingOpen(s.id)) return false
            if (body.size > Ea.MAX_CHUNK_WIRE_BYTES) {
                log("a recording chunk was over 1 MiB compressed and was dropped")
                return true
            }
            chunkBytes += body.size
            val e = eff ?: return false
            if (chunkBytes > e.remote.recording.maxBytesPerSession || clock.wall() - recStartedAt > e.remote.recording.maxDurationMinutes * 60_000L) {
                endRecording(RecordingState.BUDGET_EXCEEDED)
                return false
            }
            store.enqueue(QueueKind.CHUNK, s.id, body, chunkLimits())
        }
        if (synchronized(this) { acked.contains(s.id) }) scheduler.post { upload(QueueKind.CHUNK) }
        return true
    }

    /** Stops the recorder and records why the session has no (more) media. */
    @Synchronized
    fun endRecording(st: RecordingState) {
        stopRecorder()
        session?.let {
            if (it.recState != null) {
                it.recState = st
                writeSession()
            }
        }
    }

    private fun finishRecording() {
        val s = session
        if (recorder != null && s?.recState == RecordingState.RECORDING) finishing = s.id to clock.wall() + 10_000
        stopRecorder()
    }

    private fun stopRecorder() {
        try {
            recorder?.stop()
        } catch (_: Throwable) {
        }
        recorder = null
    }

    /** Recording consent withdrawn / refused: queued chunks deleted, in-flight results ignored. */
    @Synchronized
    fun purgeChunks() {
        stopRecorder()
        epoch++
        store.purge(QueueKind.CHUNK)
        if (state == ExperienceState.ACTIVE) scheduleFlushTimer()
    }

    /** Restores the sessions the server acknowledged as recording (their chunks may upload). */
    @Synchronized
    fun restoreAcked() {
        store.get(ACKED_KEY)?.split(',')?.filter { UUID.matches(it) }?.let { acked.addAll(it) }
    }

    @Synchronized
    fun queued(): Pair<Int, Int> = store.list(QueueKind.BATCH).size to store.list(QueueKind.CHUNK).size

    @Synchronized
    fun buffered(): Int = buffer.size + pending.size

    companion object {
        const val SESSION_KEY = "session"
        const val ANON_KEY = "anonymous_id"
        const val ACKED_KEY = "acked"
        const val REC_DAY_KEY = "rec_day"
        const val UP_DAY_KEY = "up_day"
        const val USER_KEY = "user"
        const val CONSENT_ANALYTICS = "consent_analytics"
        const val CONSENT_RECORDING = "consent_recording"
        const val BACKOFF_BASE_MS = 2_000L
        const val BACKOFF_MAX_MS = 5 * 60_000L

        /** A tap followed by a screen change within this window got a response (the project's `friction.deadClick` wins). */
        const val RESPONSE_WINDOW_MS = 3_000L
        const val RECORDING_MARKER = "\"recording\":{\"state\":\"recording\""
        private val TRACED = setOf("error", "screen.view", "ui.tap", "custom", "outcome", "freeze")
        val UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val TRACE = Regex("^[0-9a-f]{32}$")
        private val CAPSULE = Regex("^[A-Za-z0-9_.:-]{1,100}$")

        /** A monitoring event id as a UUID (32-hex ids get their dashes). */
        fun eventUuid(id: String): String? {
            val v = id.lowercase()
            if (UUID.matches(v)) return v
            if (!Regex("^[0-9a-f]{32}$").matches(v)) return null
            return "${v.substring(0, 8)}-${v.substring(8, 12)}-${v.substring(12, 16)}-${v.substring(16, 20)}-${v.substring(20)}"
        }

        /** Batch bodies are stored with `"sentAt":0`; the send time is written in at upload (contract §3.3). */
        fun withSentAt(body: ByteArray, sentAt: Long): ByteArray {
            val s = String(body, Charsets.UTF_8)
            return s.replaceFirst("\"sentAt\":0,", "\"sentAt\":$sentAt,").toByteArray(Charsets.UTF_8)
        }
    }
}
