package dev.bugcapsule.android.experience

/**
 * Maps an automatically derived screen name (Activity, Fragment, navigation route) to the name to report; null keeps it.
 * Called on the SDK's background thread, not the main thread.
 */
fun interface ScreenNameMapper {
    fun map(name: String): String?
}

/**
 * What the app allows Experience Analytics to do ([BugCapsuleExperience.start]).
 * Every value defaults to the strictest setting; the project settings
 * (`/v1/sdk/config` `experience`) can only narrow them: switches are
 * `app ∧ project`, rates `min(app, project)`.
 *
 * ```kotlin
 * BugCapsuleExperience.start(
 *     ExperienceOptions.builder()
 *         .recordingEnabled(true)          // still needs the project setting and recording consent
 *         .propertyAllowlist("plan", "step")
 *         .build(),
 * )
 * ```
 */
class ExperienceOptions private constructor(b: Builder) {
    /** Upper bound of the analytics sample rate (default 1: the project rate applies). */
    val analyticsSampleRate: Double = b.analyticsSampleRate

    val autocaptureScreens: Boolean = b.autocaptureScreens
    val autocaptureTaps: Boolean = b.autocaptureTaps

    /** Double taps, long presses and swipes. */
    val autocaptureGestures: Boolean = b.autocaptureGestures
    val autocaptureScroll: Boolean = b.autocaptureScroll

    /** Errors (linked to monitoring events) and ANR freezes. */
    val autocaptureErrors: Boolean = b.autocaptureErrors

    /** Visual session recording (masked frames): off unless true here, on in the project, and the user granted `recording` consent. */
    val recordingEnabled: Boolean = b.recordingEnabled

    /** Upper bound of the recording sample rate (default 1: the project rate applies). */
    val recordingSampleRate: Double = b.recordingSampleRate

    /** Upload recordings on unmetered networks only (the project can require it too). Needs ACCESS_NETWORK_STATE; without it recordings never upload. */
    val recordingWifiOnly: Boolean = b.recordingWifiOnly

    /** Custom event / outcome property keys the app is willing to send (they must be on the project allowlist too). Null: the project list. */
    val propertyAllowlist: Set<String>? = b.propertyAllowlist?.toSet()

    /**
     * Visible text of buttons (≤ 40 chars, scrubbed) as `element.label`. Off
     * by default (D27); needs the project setting `capture.elementText` too.
     * Never for text fields, password fields or masked views.
     */
    val captureElementText: Boolean = b.captureElementText

    val screenNameMapper: ScreenNameMapper? = b.screenNameMapper

    /** Layout version used in `layoutRev` (heatmaps never mix layout versions). */
    val layoutVersion: String = b.layoutVersion

    /** Persisted event queue bounds (defaults 200 batches / 5 MiB / 3 days; the project's offline budget can lower the bytes). */
    val queueMaxBatches: Int = b.queueMaxBatches
    val queueMaxBytes: Long = b.queueMaxBytes
    val queueMaxAgeMs: Long = b.queueMaxAgeMs

    /** Persisted recording queue bounds (defaults 20 chunks / 10 MiB / 1 day). */
    val chunkQueueMaxCount: Int = b.chunkQueueMaxCount
    val chunkQueueMaxBytes: Long = b.chunkQueueMaxBytes
    val chunkQueueMaxAgeMs: Long = b.chunkQueueMaxAgeMs

    fun toBuilder(): Builder = Builder(this)

    class Builder() {
        internal var analyticsSampleRate = 1.0
        internal var autocaptureScreens = true
        internal var autocaptureTaps = true
        internal var autocaptureGestures = true
        internal var autocaptureScroll = true
        internal var autocaptureErrors = true
        internal var recordingEnabled = false
        internal var recordingSampleRate = 1.0
        internal var recordingWifiOnly = false
        internal var propertyAllowlist: List<String>? = null
        internal var captureElementText = false
        internal var screenNameMapper: ScreenNameMapper? = null
        internal var layoutVersion = ""
        internal var queueMaxBatches = 200
        internal var queueMaxBytes = 5L * 1024 * 1024
        internal var queueMaxAgeMs = 3L * 24 * 60 * 60 * 1000
        internal var chunkQueueMaxCount = 20
        internal var chunkQueueMaxBytes = 10L * 1024 * 1024
        internal var chunkQueueMaxAgeMs = 24L * 60 * 60 * 1000

        internal constructor(o: ExperienceOptions) : this() {
            analyticsSampleRate = o.analyticsSampleRate; autocaptureScreens = o.autocaptureScreens
            autocaptureTaps = o.autocaptureTaps; autocaptureGestures = o.autocaptureGestures
            autocaptureScroll = o.autocaptureScroll; autocaptureErrors = o.autocaptureErrors
            recordingEnabled = o.recordingEnabled; recordingSampleRate = o.recordingSampleRate
            recordingWifiOnly = o.recordingWifiOnly; propertyAllowlist = o.propertyAllowlist?.toList()
            captureElementText = o.captureElementText; screenNameMapper = o.screenNameMapper
            layoutVersion = o.layoutVersion; queueMaxBatches = o.queueMaxBatches; queueMaxBytes = o.queueMaxBytes
            queueMaxAgeMs = o.queueMaxAgeMs; chunkQueueMaxCount = o.chunkQueueMaxCount
            chunkQueueMaxBytes = o.chunkQueueMaxBytes; chunkQueueMaxAgeMs = o.chunkQueueMaxAgeMs
        }

        fun analyticsSampleRate(v: Double) = apply { analyticsSampleRate = if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0) }
        fun autocaptureScreens(v: Boolean) = apply { autocaptureScreens = v }
        fun autocaptureTaps(v: Boolean) = apply { autocaptureTaps = v }
        fun autocaptureGestures(v: Boolean) = apply { autocaptureGestures = v }
        fun autocaptureScroll(v: Boolean) = apply { autocaptureScroll = v }
        fun autocaptureErrors(v: Boolean) = apply { autocaptureErrors = v }
        fun recordingEnabled(v: Boolean) = apply { recordingEnabled = v }
        fun recordingSampleRate(v: Double) = apply { recordingSampleRate = if (v.isNaN()) 0.0 else v.coerceIn(0.0, 1.0) }
        fun recordingWifiOnly(v: Boolean) = apply { recordingWifiOnly = v }
        fun propertyAllowlist(vararg keys: String) = apply { propertyAllowlist = keys.toList() }
        fun propertyAllowlist(keys: List<String>?) = apply { propertyAllowlist = keys?.toList() }
        fun captureElementText(v: Boolean) = apply { captureElementText = v }
        fun screenNameMapper(v: ScreenNameMapper?) = apply { screenNameMapper = v }
        fun layoutVersion(v: String?) = apply { layoutVersion = EaNormalize.layoutVersion(v) }
        fun queueLimits(maxBatches: Int, maxBytes: Long, maxAgeMs: Long) = apply {
            queueMaxBatches = maxBatches.coerceIn(1, 10_000); queueMaxBytes = maxBytes.coerceIn(64L * 1024, 100L * 1024 * 1024)
            queueMaxAgeMs = maxAgeMs.coerceIn(60_000, 30L * 24 * 60 * 60 * 1000)
        }
        fun chunkQueueLimits(maxCount: Int, maxBytes: Long, maxAgeMs: Long) = apply {
            chunkQueueMaxCount = maxCount.coerceIn(1, 1000); chunkQueueMaxBytes = maxBytes.coerceIn(256L * 1024, 200L * 1024 * 1024)
            chunkQueueMaxAgeMs = maxAgeMs.coerceIn(60_000, 7L * 24 * 60 * 60 * 1000)
        }
        fun build() = ExperienceOptions(this)
    }

    companion object {
        @JvmStatic
        fun builder() = Builder()

        @JvmStatic
        fun defaults() = Builder().build()
    }
}

/** Why Experience Analytics is (not) capturing. */
enum class ExperienceState {
    /** [BugCapsuleExperience.start] not called, or [BugCapsuleExperience.stop] called. */
    OFF,

    /** The user has not granted the `analytics` purpose ([BugCapsuleExperience.setConsent]). */
    CONSENT_REQUIRED,

    /** Waiting for the project config (nothing leaves the device until it arrives). */
    PENDING,
    ACTIVE,

    /** This session was not selected by the analytics sample rate. */
    SAMPLED_OUT,

    /** The project or server has Experience Analytics off, or a kill switch fired. */
    DISABLED,

    /** `BugCapsule.setCollectionEnabled(false)` or `BugCapsuleConfig.enabled(false)`. */
    COLLECTION_DISABLED,

    /** No backend configured (no token / backend). */
    NOT_CONFIGURED,

    /** The backend does not support Experience Analytics (404): off for this process. */
    UNSUPPORTED,
}

enum class OutcomeStatus(internal val wire: String) { SUCCESS("success"), FAILURE("failure"), ABANDONED("abandoned") }

/** Snapshot of Experience Analytics on this device. */
class ExperienceStatus internal constructor(
    val state: ExperienceState,
    /** The current session id (null when not capturing). */
    val sessionId: String?,
    /** Why this session has (no) recording, e.g. `recording`, `not_sampled`, `consent_denied`. */
    val recording: String?,
    val analyticsConsent: Boolean,
    val recordingConsent: Boolean,
    val recorded: Int,
    val sealed: Int,
    val dropped: Int,
    val sent: Int,
    val rejected: Int,
    val queuedBatches: Int,
    val queuedChunks: Int,
) {
    override fun toString() =
        "ExperienceStatus(state=$state, sessionId=$sessionId, recording=$recording, consent=($analyticsConsent,$recordingConsent), " +
            "recorded=$recorded, sealed=$sealed, dropped=$dropped, sent=$sent, rejected=$rejected, queued=($queuedBatches,$queuedChunks))"
}
