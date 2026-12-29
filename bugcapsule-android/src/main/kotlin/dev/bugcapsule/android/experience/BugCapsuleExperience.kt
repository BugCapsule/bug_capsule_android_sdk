package dev.bugcapsule.android.experience

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.OneShotPreDrawListener
import androidx.annotation.RestrictTo
import androidx.annotation.VisibleForTesting
import dev.bugcapsule.android.BugCapsule
import dev.bugcapsule.android.BuildConfig
import dev.bugcapsule.android.internal.Runtime
import dev.bugcapsule.android.internal.SDK_NAME
import dev.bugcapsule.android.internal.SdkLog
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.Random
import java.util.TimeZone
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** Runtime → Experience Analytics signals (all optional; a null hook changes nothing). */
internal interface ExperienceHooks {
    fun onActivityCreated(activity: Activity)
    fun onActivityResumed(activity: Activity)
    fun onLifecycle(state: String)
    fun onTouch(event: MotionEvent, decor: View?)
    fun onBackKey()
    fun onCollectionDisabled()
    fun onLocalDataCleared()
    fun onRemoteConfig()
    fun onFailure(eventId: String?, traceId: String?, capsuleId: String?, handled: Boolean, kind: String, fatal: Boolean)
    fun onAnr(blockedMs: Long)
    fun dispose()
}

/** Test hooks: transport, clock, randomness, storage, recorder, executor. */
@VisibleForTesting
internal class ExperienceTestOverrides(
    val transport: ExperienceTransport? = null,
    val clock: Clock? = null,
    val random: Random? = null,
    val storageDir: File? = null,
    val recorderFactory: RecorderFactory? = null,
    val scheduler: EaScheduler? = null,
    /** Skip waiting for the runtime's preparation (tests that drive it themselves). */
    val awaitPreparedMs: Long = 10_000,
)

/**
 * Experience Analytics for Android: session analytics (screens, taps,
 * gestures, scrolls, navigation, errors, freezes, custom events, outcomes)
 * and, separately sampled, masked visual session recording. Opt-in and off
 * by default; capsule capture, monitoring and their defaults are unchanged.
 *
 * ```kotlin
 * BugCapsule.init(this, BuildConfig.BUGCAPSULE_TOKEN)
 * BugCapsuleExperience.start()                                 // nothing is captured yet
 * BugCapsuleExperience.setConsent(analytics = true, recording = false)
 * BugCapsuleExperience.track("checkout_started", mapOf("step" to 1))
 * ```
 *
 * Nothing is captured until all of these hold: [start] was called after
 * `BugCapsule.init`, the user granted the `analytics` purpose
 * ([setConsent]), BugCapsule collection is on (`setCollectionEnabled`), and
 * the project config enables Experience Analytics. Recording additionally
 * needs the `recording` purpose, [ExperienceOptions.recordingEnabled], the
 * project's recording setting, and the session to be sampled.
 */
object BugCapsuleExperience {
    private val lock = Any()

    @Volatile
    private var controller: ExperienceController? = null

    /** Consent given before [start] (persisted once the SDK is initialized). */
    @Volatile
    private var pendingAnalytics: Boolean? = null

    @Volatile
    private var pendingRecording: Boolean? = null

    /** The choice saved on the device, read after `BugCapsule.init` (so [consent] is right before [start]). */
    @Volatile
    private var savedConsent: Pair<Boolean?, Boolean?>? = null

    @VisibleForTesting
    @Volatile
    internal var testOverrides: ExperienceTestOverrides? = null

    /**
     * Starts Experience Analytics (after `BugCapsule.init`). Safe to call
     * before consent: nothing is captured until `setConsent(analytics = true)`.
     * Calling it again while started returns the status.
     */
    @JvmStatic
    @JvmOverloads
    fun start(options: ExperienceOptions = ExperienceOptions.defaults()): ExperienceStatus =
        startInternal(options, false)

    @JvmStatic
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    fun startFromBridge(options: ExperienceOptions): ExperienceStatus = startInternal(options, true)

    @JvmStatic
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    fun recordingBlockedByBridge(): Boolean = controller?.recordingBlockedByBridge == true

    // A merged manifest marker applies even before the bridge has loaded.
    internal fun requiresBridgeRecordingOwner(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
        info.metaData?.containsKey("dev.bugcapsule.REQUIRE_BRIDGE_RECORDING_OWNER") == true
    } catch (_: Exception) {
        true
    }

    private fun startInternal(options: ExperienceOptions, fromBridge: Boolean): ExperienceStatus {
        synchronized(lock) {
            controller?.let { return it.status() }
            val rt = BugCapsule.runtimeOrNull()
            if (rt == null) {
                SdkLog.w("BugCapsuleExperience.start() needs BugCapsule.init() first; Experience Analytics is off")
                return offStatus()
            }
            if (rt.isReplaying) return offStatus()
            if (ViewInspector.resolver == null) ViewInspector.resolver = composeResolver()
            val restricted = !fromBridge && requiresBridgeRecordingOwner(rt.host.application)
            val blocked = restricted && options.recordingEnabled
            val effective = if (blocked) options.toBuilder().recordingEnabled(false).build() else options
            val c = ExperienceController(rt, effective, testOverrides, pendingAnalytics, pendingRecording,
                bridgeRequired = restricted, recordingBlockedByBridge = blocked, fromBridge = fromBridge)
            pendingAnalytics = null
            pendingRecording = null
            controller = c
            rt.experience = c
            c.start()
            return c.status()
        }
    }

    /** Stops capture and deletes queued (unsent) Experience Analytics data on this device. */
    @JvmStatic
    fun stop() {
        val c = synchronized(lock) { controller.also { controller = null } } ?: return
        c.stop()
    }

    /**
     * The user's choice for each purpose, persisted on the device. Both are
     * off until granted; `recording` needs `analytics`. Withdrawing a purpose
     * stops it at once and deletes what it had queued. Null leaves a purpose
     * unchanged. Callable before [start].
     */
    @JvmStatic
    @JvmOverloads
    fun setConsent(analytics: Boolean?, recording: Boolean? = null) {
        val rec = if (analytics == false) false else recording
        synchronized(lock) {
            savedConsent = null
            controller?.let {
                it.setConsent(analytics, rec)
                return
            }
            if (analytics != null) pendingAnalytics = analytics
            if (rec != null) pendingRecording = rec
            // Not started (D38): saved now and, when withdrawn, what was queued is deleted now.
            val rt = BugCapsule.runtimeOrNull()
            if (rt != null) {
                persistBeforeStart(rt, analytics, rec)
            } else {
                // Before init nothing can be deleted yet: remember the withdrawal so a later re-grant
                // (also before init) can't skip its purge (QA EA-24 A-P3-1).
                if (analytics == false) withdrawnBeforeInit = withdrawnBeforeInit or WITHDREW_ANALYTICS
                if (rec == false) withdrawnBeforeInit = withdrawnBeforeInit or WITHDREW_RECORDING
            }
        }
    }

    private const val WITHDREW_ANALYTICS = 1
    private const val WITHDREW_RECORDING = 2

    /** Purposes withdrawn before `BugCapsule.init` (purged at init even if granted again meanwhile). */
    @Volatile
    private var withdrawnBeforeInit = 0

    /** A consent choice made after `BugCapsule.init` but before [start] (waited for by [start]). */
    @Volatile
    internal var beforeStart: Future<*>? = null

    private fun persistBeforeStart(rt: Runtime, analytics: Boolean?, recording: Boolean?, always: Boolean = false) {
        if (analytics == null && recording == null && !always) return
        val overrideDir = testOverrides?.storageDir?.let { File(it, "experience") }
        if (analytics != null || recording != null) {
            ConsentStorage.save(overrideDir ?: rt.experienceDir(), analytics, recording)
        }
        val previous = beforeStart
        beforeStart = try {
            rt.submit(java.util.concurrent.Callable<Any?> {
                try {
                    previous?.get(5, TimeUnit.SECONDS)
                } catch (_: Exception) {
                }
                // A read-only request resolves the storage root on the worker.
                val dir = overrideDir ?: rt.experienceDir()
                // Only reading, and Experience Analytics never ran here: create nothing.
                if (analytics == null && recording == null && !dir.isDirectory) {
                    savedConsent = null to null
                    return@Callable null
                }
                val store = ExperienceStore(dir, System::currentTimeMillis)
                savedConsent = if (ConsentStorage.purgePending(store)) readConsent(store) else false to false
                null
            })
        } catch (e: Exception) {
            SdkLog.once("experience consent could not be saved: $e")
            null
        }
    }

    /** `BugCapsule.init` ran: a choice made before it is saved (and applied) now. */
    internal fun onInit(rt: Runtime) {
        synchronized(lock) {
            if (controller != null) return
            val a = pendingAnalytics
            val r = pendingRecording
            // D38/EA-18: a choice made before init is saved now (a withdrawal purges what an earlier launch queued).
            // A withdrawal followed by a re-grant still purges first (A-P3-1); the last choice is saved after it.
            val w = withdrawnBeforeInit
            withdrawnBeforeInit = 0
            if (w and WITHDREW_ANALYTICS != 0 && a != false) {
                persistBeforeStart(rt, false, null)
            } else if (w and WITHDREW_RECORDING != 0 && r != false && a != false) {
                persistBeforeStart(rt, null, false)
            }
            if (a != null || r != null) persistBeforeStart(rt, a, r)
        }
    }

    private fun readConsent(store: ExperienceStore): Pair<Boolean?, Boolean?> =
        store.get(ExperienceEngine.CONSENT_ANALYTICS)?.let { it == "1" } to store.get(ExperienceEngine.CONSENT_RECORDING)?.let { it == "1" }

    /** Current consent: (analytics, recording). */
    @JvmStatic
    fun consent(): Pair<Boolean, Boolean> {
        val c = controller ?: run {
            // Not started: this process's choice, else the one saved on the device (D38), read on the SDK thread.
            if (savedConsent == null && (pendingAnalytics == null || pendingRecording == null)) {
                val read = BugCapsule.runtimeOrNull()?.let { rt ->
                    synchronized(lock) {
                        persistBeforeStart(rt, null, null, always = true)
                        beforeStart
                    }
                }
                try {
                    read?.get(1, TimeUnit.SECONDS)
                } catch (_: Exception) {
                }
            }
            val a = pendingAnalytics ?: savedConsent?.first ?: false
            val r = pendingRecording ?: savedConsent?.second ?: false
            return a to (a && r)
        }
        return c.consentAnalytics to (c.consentAnalytics && c.consentRecording)
    }

    /** Links this session (from now on, D6) to a user id; a different id than the current one starts a new session. Hashed by the server; sent only when the project enables identity. */
    @JvmStatic
    fun identify(userId: String) {
        val (m, w) = now()
        controller?.post { it.identify(userId, m, w) }
    }

    /** Logout / account switch: ends the session and rotates the device id; nothing carries over. */
    @JvmStatic
    fun reset() {
        val (m, w) = now()
        controller?.post { it.reset(m, w) }
    }

    /** Names the current screen (a pattern like `checkout/payment`, never an id); starts a new screen visit. */
    @JvmStatic
    fun setScreenName(name: String) {
        val (m, w) = now()
        // D68 c: the caller's thread only copies and caps; the name is normalized on the EA executor.
        val n = EaNormalize.capture(name)
        controller?.post { it.setScreenName(n, m, w) }
    }

    /**
     * A custom event. [properties]: String, Number, Boolean or null values;
     * keys must be on the project's property allowlist (and the app's, if
     * set); others are dropped.
     */
    @JvmStatic
    @JvmOverloads
    fun track(name: String, properties: Map<String, Any?>? = null) {
        val (m, w) = now()
        // D68 c: copy and cap only; every rule runs on the EA executor. Raw values stay in memory until then.
        val n = EaNormalize.capture(name)
        val props = EaNormalize.captureProps(properties)
        controller?.post { it.track(n, props, m, w) }
    }

    /** A business outcome seen by the app. Always stored as untrusted: send trusted outcomes from your server. */
    @JvmStatic
    @JvmOverloads
    fun outcome(name: String, status: OutcomeStatus, properties: Map<String, Any?>? = null) {
        val (m, w) = now()
        val n = EaNormalize.capture(name)
        val props = EaNormalize.captureProps(properties)
        controller?.post { it.outcome(n, status, props, m, w) }
    }

    /** Layout version for heatmap compatibility (`layoutRev`). */
    @JvmStatic
    fun setLayoutVersion(version: String?) {
        controller?.post { it.setLayoutVersion(version) }
    }

    /**
     * Masks [view] (and everything inside it) in recordings and never
     * reports its text. There is no unmask: text, inputs and images are
     * masked by default.
     */
    @JvmStatic
    fun mask(view: View) {
        ExperienceMarks.masked[view] = true
    }

    /** Marks a control whose repeated taps are expected (steppers, carousels): never a rage tap. */
    @JvmStatic
    fun markRepeatable(view: View) {
        ExperienceMarks.repeatable[view] = true
    }

    /** Seals buffered events and uploads queued batches and recording chunks now. */
    @JvmStatic
    fun flush(): Future<*> {
        val c = controller ?: return FutureTask<Unit> {}.apply { run() }
        return c.submit { it.flushNow() }
    }

    @JvmStatic
    fun status(): ExperienceStatus = controller?.status() ?: offStatus()

    /** For toolkit bridges only. A later native start must never inherit a bridge's recording permission. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @JvmStatic
    fun startedWith(options: ExperienceOptions): Boolean = controller?.options === options

    // ------------------------------------------------------------ helpers

    /** The navigation integration reports a destination route pattern (`/product/{id}`). */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @JvmStatic
    @JvmOverloads
    fun onNavigationDestination(route: String, context: android.content.Context? = null) {
        // A destination pattern's `?arg={arg}` part names arguments, not the screen.
        controller?.screens?.declared(route.substringBefore('?'), "navigation", context)
    }

    /** A Compose screen declared with `BugCapsuleScreen(name)`. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @JvmStatic
    @JvmOverloads
    fun onScreenDeclared(name: String, context: android.content.Context? = null) {
        controller?.screens?.declared(name, "navigation", context)
    }

    /** Installed by `bugcapsule-compose`: hit tests, scroll depth and masks inside Compose content. */
    @RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
    @JvmStatic
    fun registerViewResolver(resolver: ExperienceViewResolver?) {
        ViewInspector.resolver = resolver
    }

    /** `bugcapsule-compose` on the classpath: its semantics resolver (else Compose content is masked whole). */
    private fun composeResolver(): ExperienceViewResolver? = try {
        Class.forName("dev.bugcapsule.compose.ComposeExperienceResolver").getField("INSTANCE").get(null) as? ExperienceViewResolver
    } catch (_: Throwable) {
        null
    }

    private fun offStatus() = ExperienceStatus(
        ExperienceState.OFF, null, null, pendingAnalytics == true, pendingAnalytics == true && pendingRecording == true,
        0, 0, 0, 0, 0, 0, 0,
    )

    private fun now() = SystemClock.elapsedRealtime() to System.currentTimeMillis()

    @VisibleForTesting
    internal fun controllerForTest(): ExperienceController? = controller

    @VisibleForTesting
    @JvmStatic
    fun resetForTest() {
        synchronized(lock) {
            controller?.dispose()
            controller = null
            pendingAnalytics = null
            pendingRecording = null
            savedConsent = null
            withdrawnBeforeInit = 0
            beforeStart = null
            testOverrides = null
            ExperienceMarks.masked.clear()
            ExperienceMarks.repeatable.clear()
        }
    }

    /** The controller was disposed with the runtime. */
    internal fun detached(c: ExperienceController) {
        synchronized(lock) { if (controller === c) controller = null }
    }
}

/** Binds the engine to the SDK runtime and to Android (threads, activities, touches, frames). */
internal class ExperienceController(
    val runtime: Runtime,
    val options: ExperienceOptions,
    private val overrides: ExperienceTestOverrides?,
    initialAnalytics: Boolean?,
    initialRecording: Boolean?,
    private val bridgeRequired: Boolean = false,
    val recordingBlockedByBridge: Boolean = false,
    private val fromBridge: Boolean = false,
) : ExperienceHooks {
    private val executor: ScheduledThreadPoolExecutor? = if (overrides?.scheduler != null) {
        null
    } else {
        ScheduledThreadPoolExecutor(1, ThreadFactory { r -> Thread(r, "BugCapsule-EA").apply { isDaemon = true } }).apply { removeOnCancelPolicy = true }
    }

    val scheduler: EaScheduler = overrides?.scheduler ?: object : EaScheduler {
        override fun post(task: Runnable) {
            try {
                executor!!.execute(guard(task))
            } catch (_: Exception) {
            }
        }

        override fun schedule(delayMs: Long, task: Runnable): () -> Unit {
            val f = try {
                executor!!.schedule(guard(task), delayMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                return {}
            }
            return { f.cancel(false) }
        }
    }

    private fun guard(task: Runnable) = Runnable {
        try {
            task.run()
        } catch (e: Throwable) {
            SdkLog.once("experience task failed: $e")
        }
    }

    private val clock: Clock = overrides?.clock ?: object : Clock {
        override fun wall() = System.currentTimeMillis()
        override fun mono() = SystemClock.elapsedRealtime()
    }

    @Volatile
    var engine: ExperienceEngine? = null
        private set

    @Volatile
    var consentAnalytics: Boolean = initialAnalytics == true
        private set

    @Volatile
    var consentRecording: Boolean = initialRecording == true
        private set

    @Volatile
    private var recordingAnswered = initialRecording != null
    // Restore only purposes the caller hasn't changed during asynchronous startup.
    @Volatile
    private var purgeBlocked = false
    private val consentLock = Any()
    private var analyticsChanged = initialAnalytics != null
    private var recordingChanged = initialRecording != null
    private val queue = ArrayList<(ExperienceEngine) -> Unit>()
    val screens = ScreenTracker(this)
    private val touches = TouchTracker(this)

    @Volatile
    private var disposed = false

    fun start() {
        scheduler.post { init() }
        // Started after an activity resumed: its screen is the first one.
        runtime.host.postToMain(Runnable { runtime.currentActivity()?.let { onActivityResumed(it) } })
    }

    private fun init() {
        if (disposed) return
        runtime.awaitPrepared(overrides?.awaitPreparedMs ?: 10_000)
        try {
            BugCapsuleExperience.beforeStart?.get(5, TimeUnit.SECONDS) // a consent purge made before start() finishes first
        } catch (_: Exception) {
        }
        val root = overrides?.storageDir?.let { File(it, "experience") } ?: runtime.experienceDir()
        val store = ExperienceStore(root, clock::wall)
        purgeBlocked = !ConsentStorage.purgePending(store)
        val savedAnalytics = store.get(ExperienceEngine.CONSENT_ANALYTICS) == "1"
        val rv = store.get(ExperienceEngine.CONSENT_RECORDING)
        synchronized(consentLock) {
            if (!analyticsChanged) consentAnalytics = !purgeBlocked && savedAnalytics
            if (!recordingChanged) {
                consentRecording = consentAnalytics && rv == "1"
                recordingAnswered = rv != null
            }
        }
        val backend = runtime.config.backend
        val transport = overrides?.transport ?: backend?.let { HttpExperienceTransport(it) }
        val host = AndroidExperienceHost(runtime)
        val e = ExperienceEngine(
            host = host,
            options = options,
            store = store,
            transport = transport,
            scheduler = scheduler,
            clock = clock,
            consent = { Consent(!purgeBlocked && consentAnalytics, !purgeBlocked && consentAnalytics && consentRecording, recordingAnswered) },
            random = overrides?.random ?: Random(),
            frameDeliveryAllowed = !bridgeRequired && (!fromBridge || options.recordingEnabled) &&
                store.prepareFrameDelivery(fromBridge),
            recorderFactory = overrides?.recorderFactory ?: RecorderFactory { h ->
                FrameRecorder(
                    h, scheduler,
                    window = { runtime.host.currentWindow?.get() },
                    foreground = { runtime.isForeground },
                    mono = clock::mono,
                    postMain = { d, r -> if (d <= 0) runtime.host.postToMain(r) else runtime.host.postToMainDelayed(d, r) },
                    removeMain = { r -> runtime.host.removeFromMain(r) },
                )
            },
        )
        e.restoreAcked()
        e.start()
        resumeScreen(e)
        val queued = synchronized(queue) {
            engine = e
            queue.toList().also { queue.clear() }
        }
        for (op in queued) op(e)
    }

    /** Runs [op] on the EA thread with the engine (queued until it exists). */
    fun post(op: (ExperienceEngine) -> Unit) {
        if (disposed) return
        scheduler.post { withEngine(op) }
    }

    /** Runs [task] on the EA thread, in order with [post] (D66 b: screen keys are normalized there). */
    fun onEaThread(task: () -> Unit) {
        if (disposed) return
        scheduler.post { task() }
    }

    /** On the EA thread: runs [op] with the engine now, or queues it until the engine exists. */
    fun withEngine(op: (ExperienceEngine) -> Unit) {
        val e = synchronized(queue) {
            engine ?: run {
                if (queue.size < Ea.MAX_PENDING) queue.add(op)
                null
            }
        } ?: return
        op(e)
    }

    fun submit(op: (ExperienceEngine) -> Unit): Future<*> {
        val task = FutureTask<Unit> { engine?.let(op) }
        if (executor != null) {
            try {
                executor.execute(task)
            } catch (_: Exception) {
                task.run()
            }
        } else {
            scheduler.post(task)
        }
        return task
    }

    val capturing: Boolean get() = engine?.capturing == true

    fun setConsent(analytics: Boolean?, recording: Boolean?) {
        synchronized(consentLock) {
            if (analytics != null) {
                analyticsChanged = true
                consentAnalytics = analytics
            }
            if (recording != null || analytics == false) {
                recordingChanged = true
                consentRecording = analytics != false && recording == true
                recordingAnswered = true
            }
        }
        val root = overrides?.storageDir?.let { File(it, "experience") } ?: runtime.experienceDir()
        ConsentStorage.save(root, analytics, recording)
        scheduler.post {
            val e = engine
            if (e == null) {
                if (disposed) ConsentStorage.purgePending(ExperienceStore(root, clock::wall))
                return@post
            }
            purgeBlocked = !ConsentStorage.purgePending(e.store)
            when {
                analytics == false -> e.onAnalyticsConsentWithdrawn()
                recording == false -> e.onRecordingConsentWithdrawn()
            }
            e.evaluate()
            resumeScreen(e)
        }
    }

    fun status(): ExperienceStatus {
        val e = engine
        val (b, c) = try {
            e?.queued() ?: (0 to 0)
        } catch (_: Exception) {
            0 to 0
        }
        val st = e?.state ?: ExperienceState.PENDING
        val s = e?.session
        return ExperienceStatus(
            st,
            if (st == ExperienceState.ACTIVE || st == ExperienceState.SAMPLED_OUT) s?.id else null,
            if (st == ExperienceState.ACTIVE) s?.recState?.wire else null,
            consentAnalytics,
            consentAnalytics && consentRecording,
            e?.stats?.recorded ?: 0, e?.stats?.sealed ?: 0, e?.stats?.dropped ?: 0, e?.stats?.sent ?: 0, e?.stats?.rejected ?: 0,
            b, c,
        )
    }

    fun mono() = clock.mono()
    fun wall() = clock.wall()

    fun stop() {
        disposed = true
        if (runtime.experience === this) runtime.experience = null
        val e = engine
        scheduler.post {
            (e ?: engine)?.stop()
            executor?.shutdown()
        }
    }

    // ------------------------------------------------------------- hooks

    override fun onActivityCreated(activity: Activity) {
        screens.onActivityCreated(activity)
    }

    override fun onActivityResumed(activity: Activity) {
        screens.onActivityResumed(activity)
    }

    override fun onLifecycle(state: String) {
        val m = mono()
        val w = wall()
        when (state) {
            "resumed" -> post {
                it.onForeground(m, w)
                resumeScreen(it)
            }
            "paused" -> post {
                it.onBackground(m, w)
                it.onBackgroundSampledOut(w)
            }
        }
    }

    override fun onTouch(event: MotionEvent, decor: View?) {
        if (decor == null || !capturing) return
        touches.onTouch(event, decor)
    }

    override fun onBackKey() {
        screens.backAt = mono()
    }

    override fun onCollectionDisabled() = post { it.onCollectionDisabled() }

    override fun onLocalDataCleared() = post { it.onLocalDataCleared() }

    override fun onRemoteConfig() = post {
        it.evaluate()
        resumeScreen(it)
    }

    /** Capture (re)started while a screen is on display (consent given on the first screen): its visit starts now. */
    private fun resumeScreen(e: ExperienceEngine) {
        val key = screens.current ?: return
        if (e.capturing && e.screen == null) e.newVisit(key, "initial", null, mono(), wall())
    }

    override fun onFailure(eventId: String?, traceId: String?, capsuleId: String?, handled: Boolean, kind: String, fatal: Boolean) {
        val m = mono()
        val w = wall()
        if (fatal) {
            // The process dies right after: sealed to disk on this thread, uploaded at the next launch.
            try {
                engine?.crash(eventId, traceId, capsuleId, m, w)
            } catch (_: Throwable) {
            }
            return
        }
        post { it.error(eventId, traceId, capsuleId, handled, kind, m, w) }
    }

    override fun onAnr(blockedMs: Long) {
        val m = mono()
        val w = wall()
        post { it.freeze(blockedMs, "anr", m, w) }
    }

    override fun dispose() {
        disposed = true
        BugCapsuleExperience.detached(this)
        try {
            engine?.dispose()
        } catch (_: Throwable) {
        }
        executor?.shutdownNow()
    }

    companion object {
        /** Keys kept when collected data is deleted: the choice itself and the device budgets (not identifying). */
        val KEEP_ON_PURGE = setOf(
            ExperienceEngine.CONSENT_ANALYTICS, ExperienceEngine.CONSENT_RECORDING, ExperienceEngine.REC_DAY_KEY, ExperienceEngine.UP_DAY_KEY,
        )
    }
}

/**
 * Screen visits on Android, by priority: the app's [BugCapsuleExperience.setScreenName]
 * override; a navigation destination (`bugcapsule-navigation`) or a Compose
 * `BugCapsuleScreen`; the resumed top-level Fragment; the resumed Activity.
 *
 * One visit per real screen: once an Activity has a navigation destination
 * or a declared screen, its Fragments no longer name screens (a NavHost's
 * Fragment is the destination already reported). The Activity's own name is
 * used only when nothing more specific named a screen in it. Each Activity
 * remembers its last screen, so coming back to it (from another Activity)
 * restores that screen instead of the Activity name. Main thread.
 */
internal class ScreenTracker(private val c: ExperienceController) {
    private var activity: WeakReference<Activity>? = null

    /** Activities whose screens come from navigation / declared names (their Fragments are ignored). */
    private val declaredIn = java.util.WeakHashMap<Activity, Boolean>()

    /** The last screen named in each Activity (raw name and source). */
    private val lastIn = java.util.WeakHashMap<Activity, Pair<String, String>>()

    /** The screen on display (normalized key), also while nothing is captured. */
    @Volatile
    var current: String? = null
        private set
    private val history = ArrayDeque<String>()

    @Volatile
    var backAt: Long = -1

    private val fallback = Runnable {
        val a = activity?.get() ?: return@Runnable
        // R-6: the mapper gets classScreen(simpleName), as before D66; it is computed on the EA executor (D68 c, e).
        if (lastIn[a] == null) emit(a.javaClass.simpleName ?: return@Runnable, "navigation", className = true)
    }

    fun onActivityCreated(activity: Activity) {
        if (c.options.autocaptureScreens) EaFragments.register(activity, this)
    }

    fun onActivityResumed(a: Activity) {
        if (!c.options.autocaptureScreens) return
        if (activity?.get() === a && current != null) return // back from the background: the visit continues
        activity = WeakReference(a)
        c.runtime.host.removeFromMain(fallback)
        val last = lastIn[a]
        if (last != null) {
            emit(last.first, last.second)
            return
        }
        // ComponentActivity.setContent may not run its first composition until
        // attachment or layout. Let that composition declare the destination
        // before falling back to the host Activity's class name.
        val content = a.window?.peekDecorView()?.findViewById<ViewGroup>(android.R.id.content)
        val compose = content?.getChildAt(0)
        if (compose != null && ViewInspector.isComposeHost(compose) && !compose.isLaidOut) {
            OneShotPreDrawListener.add(compose) {
                if (activity?.get() === a) c.runtime.host.postToMain(fallback)
            }
        } else {
            c.runtime.host.postToMain(fallback)
        }
    }

    /** A top-level fragment of [owner] resumed. */
    fun onFragmentResumed(owner: Activity, simpleName: String) {
        if (!c.options.autocaptureScreens) return
        if (declaredIn[owner] == true) return // the navigation destination already named this screen
        lastIn[owner] = simpleName to "navigation"
        if (activity?.get() === owner) emit(simpleName, "navigation", className = true)
    }

    /**
     * EA-59 (D143): before a tap or scroll, the visible fragment names the screen (a `hide()`/`show()` switch
     * resumes nothing). Only for an Activity whose screens come from its fragments.
     */
    fun refreshVisible() {
        if (!c.options.autocaptureScreens) return
        val a = activity?.get() ?: return
        if (declaredIn[a] == true) return
        val name = EaFragments.visibleScreen(a) ?: return
        if (lastIn[a]?.first != name) onFragmentResumed(a, name)
    }

    /** A navigation destination or a declared (Compose) screen name, from [context] (its Activity when known). */
    fun declared(name: String, source: String, context: android.content.Context?) {
        val run = Runnable {
            val owner = activityOf(context) ?: activity?.get()
            if (owner != null) {
                declaredIn[owner] = true
                lastIn[owner] = name to source
            }
            // Declared while its Activity is still being created: emitted when it resumes.
            if (owner == null || owner === activity?.get()) emit(name, source)
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) run.run() else c.runtime.host.postToMain(run)
    }

    private fun activityOf(context: android.content.Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur != null && depth++ < 10) {
            if (cur is Activity) return cur
            cur = (cur as? android.content.ContextWrapper)?.baseContext
        }
        return null
    }

    /**
     * The main thread only captures (D68 c): the name, the clock and [backAt] are queued in order with taps and events.
     * [className]: an Activity or Fragment class name, which the mapper receives as `classScreen(name)` (R-6, as
     * before D66); other names reach the mapper as given.
     */
    private fun emit(raw: String, source: String, className: Boolean = false) {
        if (!c.options.autocaptureScreens && source != "override") return
        val m = c.mono()
        val w = c.wall()
        val back = backAt
        c.onEaThread { apply(raw, className, source, m, w, back) }
    }

    /**
     * On the EA thread: the class name, the app's [ScreenNameMapper], the screen key (within the executor budget), the
     * history and the new visit. [current] and the history live on this thread.
     */
    private fun apply(raw: String, className: Boolean, source: String, m: Long, w: Long, backAt: Long) {
        val name = if (className) EaNormalize.classScreen(raw) ?: return else raw
        val mapped = try {
            c.options.screenNameMapper?.map(name) ?: name
        } catch (_: Throwable) {
            name
        }
        val budget = EaNormalize.ScrubBudget(EaNormalize.EXECUTOR_BUDGET_MS)
        val key = EaNormalize.screenKey(mapped, budget)
        if (budget.dropped > 0) SdkLog.once("${EaNormalize.BUDGET_DIAGNOSTIC}: a screen name went over the scrub budget and was dropped")
        if (key == null || key == current) return
        val prev = current
        val kind = when {
            prev == null -> null
            m - backAt in 0..1_000 -> "back"
            history.size >= 2 && history.elementAt(history.size - 2) == key -> "pop"
            else -> "push"
        }
        if (kind == "back" || kind == "pop") {
            if (history.isNotEmpty()) history.removeLast()
            if (history.lastOrNull() != key) history.addLast(key)
        } else {
            history.addLast(key)
            while (history.size > 20) history.removeFirst()
        }
        current = key
        c.withEngine { it.newVisit(key, if (it.screen == null) "initial" else source, if (it.screen == null) null else kind, m, w) }
    }
}

/** AndroidX fragment callbacks (only touched when androidx.fragment is on the classpath). */
internal object EaFragments {
    private val available: Boolean by lazy {
        try {
            Class.forName("androidx.fragment.app.FragmentActivity")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun register(activity: Activity, tracker: ScreenTracker) {
        if (!available) return
        try {
            Impl.register(activity, tracker)
        } catch (e: Throwable) {
            SdkLog.once("experience fragment tracking unavailable: $e")
        }
    }

    private object Impl {
        fun register(activity: Activity, tracker: ScreenTracker) {
            val fa = activity as? androidx.fragment.app.FragmentActivity ?: return
            fa.supportFragmentManager.registerFragmentLifecycleCallbacks(
                object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
                    override fun onFragmentResumed(fm: androidx.fragment.app.FragmentManager, f: androidx.fragment.app.Fragment) {
                        val name = f.javaClass.simpleName
                        // EA-59 (D143): a hidden fragment never names the screen. EA-59b: nor one whose view is attached
                        // under an INVISIBLE or GONE container (not attached yet: it is checked again at each tap).
                        val v = f.view
                        if (screenCandidate(f) && !(v != null && v.isAttachedToWindow && !v.isShown)) tracker.onFragmentResumed(activity, name)
                    }
                },
                true,
            )
        }

        /** Destinations of a NavHostFragment, or fragments hosted by the activity itself; never dialogs or hidden ones. */
        fun screenCandidate(f: androidx.fragment.app.Fragment): Boolean {
            val name = f.javaClass.simpleName
            if (f.view == null || f.isHidden || name.endsWith("NavHostFragment") || f is androidx.fragment.app.DialogFragment) return false
            val parent = f.parentFragment
            return parent == null || parent.javaClass.simpleName.endsWith("NavHostFragment")
        }

        fun visibleScreen(activity: Activity): String? {
            val fa = activity as? androidx.fragment.app.FragmentActivity ?: return null
            val rect = android.graphics.Rect()
            var found: String? = null
            fun visit(fm: androidx.fragment.app.FragmentManager, depth: Int) {
                for (f in fm.fragments) {
                    // EA-59b: isShown (every ancestor VISIBLE): isVisible and getGlobalVisibleRect stay true under a hidden container.
                    if (screenCandidate(f) && f.isResumed && f.isVisible && f.requireView().isShown && f.requireView().getGlobalVisibleRect(rect)) found = f.javaClass.simpleName
                    if (depth < 2 && !f.isHidden && f.javaClass.simpleName.endsWith("NavHostFragment")) visit(f.childFragmentManager, depth + 1)
                }
            }
            visit(fa.supportFragmentManager, 0)
            return found
        }
    }

    /**
     * EA-59 (D143): the top-level fragment on display now (resumed, not hidden, its view shown); null without
     * fragments. `hide()`/`show()` resume nothing, so taps and scrolls check it first.
     */
    fun visibleScreen(activity: Activity): String? {
        if (!available) return null
        return try {
            Impl.visibleScreen(activity)
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Touches of the app's windows (wrapped `Window.Callback`, main thread) →
 * logical gestures → events. Elements and scroll containers are resolved
 * here (views are main-thread only); the engine work is posted to the EA
 * thread. A scroll is reported once it settles (500 ms after the last drag).
 */
internal class TouchTracker(private val c: ExperienceController) {
    private val classifier = GestureClassifier()
    private var settle: Runnable? = null
    private var maxDepth = 0.0
    private var depthVisit: String? = null

    fun onTouch(event: MotionEvent, decor: View) {
        val density = decor.resources.displayMetrics.density.takeIf { it > 0 } ?: 1f
        val t = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                classifier.down(event.getPointerId(i), event.getX(i) / density, event.getY(i) / density, t)
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) classifier.move(event.getPointerId(i), event.getX(i) / density, event.getY(i) / density)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                val gestures = classifier.up(event.getPointerId(i), event.getX(i) / density, event.getY(i) / density, t)
                for (g in gestures) handle(g, decor, density)
            }
            MotionEvent.ACTION_CANCEL -> classifier.cancel()
        }
    }

    private fun handle(g: Gesture, decor: View, density: Float) {
        val m = c.mono()
        val w = c.wall()
        val e = c.engine
        val label = e?.eff?.elementText == true
        c.screens.refreshVisible()
        when (g) {
            is Gesture.Tap, is Gesture.DoubleTap, is Gesture.LongPress -> {
                val hit = ViewInspector.element(decor, g.x * density, g.y * density, label) ?: return
                hit.target.layout = layoutNow()
                val type = when (g) {
                    is Gesture.Tap -> "ui.tap"
                    is Gesture.DoubleTap -> "ui.double_tap"
                    else -> "ui.long_press"
                }
                val props = if (g is Gesture.LongPress) mapOf("durationMs" to g.durationMs) else null
                c.post { it.interaction(type, hit.target, props, m, w) }
            }
            is Gesture.Drag -> {
                val s = ViewInspector.scrollableAt(decor, g.x * density, g.y * density, g.vertical)
                if (s != null) {
                    settle?.let { c.runtime.host.removeFromMain(it) }
                    val r = Runnable { reportScroll(s, decor) }
                    settle = r
                    c.runtime.host.postToMainDelayed(SCROLL_SETTLE_MS, r)
                } else if (g.durationMs <= GestureClassifier.SWIPE_MAX_MS) {
                    val wdp = decor.width / density
                    val hdp = decor.height / density
                    if (wdp <= 0 || hdp <= 0) return
                    val dist = if (g.vertical) kotlin.math.abs(g.dy) / hdp else kotlin.math.abs(g.dx) / wdp
                    c.post { it.swipe((g.x / wdp).toDouble(), (g.y / hdp).toDouble(), g.direction, dist.toDouble(), m, w) }
                }
            }
        }
    }

    private fun reportScroll(s: ViewInspector.Scrollable, decor: View) {
        settle = null
        val depth = try {
            ViewInspector.depth(s)
        } catch (_: Throwable) {
            null
        } ?: return
        val visit = c.engine?.screen?.visitId
        if (visit != depthVisit) {
            depthVisit = visit
            maxDepth = 0.0
        }
        maxDepth = maxOf(maxDepth, depth)
        val view = ViewInspector.scrollView(s, decor)
        val layout = layoutNow()
        val m = c.mono()
        val w = c.wall()
        val d = maxDepth
        c.post { it.scroll(d, view, m, w, layout) }
    }

    /**
     * EA-59: the screen layout now, on the main thread (the app window, as [AndroidExperienceHost.view] and
     * `direction` read it), so a gesture's `layoutRev` follows a rotation or direction change at once.
     */
    private fun layoutNow(): EaLayout? {
        val d = c.runtime.host.currentWindow?.get()?.peekDecorView() ?: return null
        if (d.width <= 0 || d.height <= 0) return null
        val v = AndroidExperienceHost.viewOf(d)
        return EaLayout(v["w"] as Int, v["h"] as Int, if (d.layoutDirection == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr")
    }

    companion object {
        const val SCROLL_SETTLE_MS = 500L
    }
}

/** [ExperienceHost] backed by the SDK runtime and the Android device. */
internal class AndroidExperienceHost(private val rt: Runtime) : ExperienceHost {
    private val pkg by lazy { rt.host.packageInfo() }
    override val sdkName = SDK_NAME
    override val sdkVersion: String = BuildConfig.SDK_VERSION
    override val release: String? by lazy { rt.monitoring?.release ?: rt.config.release ?: "${pkg.id}@${rt.config.appVersion ?: pkg.version}+${rt.config.appBuild ?: pkg.build}" }
    override val environment: String by lazy {
        rt.monitoring?.environment ?: rt.config.environment ?: when (rt.mode) {
            dev.bugcapsule.android.core.CaptureMode.PRODUCTION -> "production"
            dev.bugcapsule.android.core.CaptureMode.QA -> "qa"
            else -> "development"
        }
    }

    override fun collecting(): Boolean = rt.experienceCollecting

    override fun remote(): RemoteView? {
        val r = rt.remote ?: return null
        val cur = r.current
        return RemoteView(r.isFresh, r.fetchedThisSession != null, cur?.enabled ?: true, r.keyRejected, cur?.experience)
    }

    override fun refreshRemote() {
        rt.submit { rt.remote?.refresh() }
    }

    override fun monitoringSid(): String? = rt.monitoring?.sessions?.currentSid
    override fun traceId(): String? = try {
        rt.monitoring?.activeSpan()?.traceId
    } catch (_: Throwable) {
        null
    }

    override fun captureDecision(): String = rt.experienceCaptureDecision()

    private val deviceBlock: Map<String, Any?> by lazy {
        val ctx = rt.host.context
        val cfg = ctx.resources.configuration
        val deviceClass = when {
            (cfg.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION -> "tv"
            cfg.smallestScreenWidthDp >= 600 -> "tablet"
            else -> "mobile"
        }
        val m = LinkedHashMap<String, Any?>()
        m["os"] = "Android"
        m["osVersion"] = (Build.VERSION.RELEASE ?: "unknown").take(50).ifBlank { "unknown" }
        m["deviceClass"] = deviceClass
        (Build.MODEL ?: "").trim().take(100).takeIf { it.isNotEmpty() }?.let { m["model"] = it }
        m["appVersion"] = (rt.config.appVersion ?: pkg.version).take(100)
        m["appBuild"] = (rt.config.appBuild ?: pkg.build).take(100)
        m
    }

    override fun device(): Map<String, Any?> {
        val m = LinkedHashMap(deviceBlock)
        Locale.getDefault().toLanguageTag().take(35).takeIf { LOCALE.matches(it) }?.let { m["locale"] = it }
        TimeZone.getDefault().id?.take(64)?.let { m["timezone"] = it }
        m["direction"] = direction()
        return m
    }

    override fun view(): Map<String, Any?> {
        val decor = rt.host.currentWindow?.get()?.peekDecorView()
        if (decor != null && decor.width > 0) return viewOf(decor)
        val s = rt.host.screen()
        val w = s.widthDp.toInt().coerceIn(1, 20000)
        val h = s.heightDp.toInt().coerceIn(1, 20000)
        return linkedMapOf("w" to w, "h" to h, "dpr" to s.density.coerceIn(0.5, 8.0), "orientation" to if (h >= w) "portrait" else "landscape")
    }

    override fun direction(): String {
        val decor = rt.host.currentWindow?.get()?.peekDecorView()
        val dir = decor?.layoutDirection ?: rt.host.context.resources.configuration.layoutDirection
        return if (dir == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"
    }

    /** App redaction rules only; the shared Experience rules already ran (D53 e). */
    override fun scrub(text: String): String = rt.redactor.scrubTextAfterShared(text)
    override fun isSensitiveKey(key: String): Boolean = rt.redactor.isSensitiveKey(key)

    // The permission is checked first: without it the network type is unknown and Wi-Fi-only uploads wait.
    @android.annotation.SuppressLint("MissingPermission")
    override fun unmetered(): Boolean? = try {
        val ctx = rt.host.context
        if (ctx.checkCallingOrSelfPermission(android.Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            null
        } else {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.let { !it.isActiveNetworkMetered }
        }
    } catch (_: Throwable) {
        null
    }

    override fun log(message: String) = SdkLog.once("experience: $message")

    companion object {
        private val LOCALE = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8}){0,3}$")

        fun viewOf(decor: View): Map<String, Any?> {
            val density = decor.resources.displayMetrics.density.takeIf { it > 0 } ?: 1f
            val w = (decor.width / density).toInt().coerceIn(1, 20000)
            val h = (decor.height / density).toInt().coerceIn(1, 20000)
            return linkedMapOf(
                "w" to w, "h" to h,
                "dpr" to (Math.round(density * 100) / 100.0).coerceIn(0.5, 8.0),
                "orientation" to if (h >= w) "portrait" else "landscape",
            )
        }
    }
}
