# BugCapsule Android SDK

BugCapsule records what led up to a bug in your Android app and saves it as a
portable `.bugcapsule` file. A developer can **replay** that file on an
emulator against the real app code, **verify** a fix against it, and keep it
as a **regression test**. The same SDK also reports errors (including ANRs and
native crashes), release health, performance traces and user feedback, and
links each error to the capsule that replays it.

```
QA hits a bug      ─► capsule captured, redacted on the device, uploaded
bugcapsule run     ─► REPRODUCED 3/3   (instrumentation test on an emulator)
fix the code
bugcapsule verify  ─► FIXED 8/8   (after the capsule's build reproduced 3/3)
bugcapsule regress ─► runs in CI from now on
```

Kotlin-first, with a Java-friendly API.

📖 Full documentation: **[docs.bugcapsule.com/android](https://docs.bugcapsule.com/android.html)**

## Contents

- [Artifacts](#artifacts)
- [Requirements](#requirements)
- [Install](#install)
- [Connect your app](#connect-your-app)
- [Make bugs replayable](#make-bugs-replayable)
- [Replay, verify and keep a regression test](#replay-verify-and-keep-a-regression-test)
- [Monitoring](#monitoring)
- [Privacy](#privacy)
- [Experience Analytics (opt-in)](#experience-analytics-opt-in)
- [Emergency recovery (feature guards)](#emergency-recovery-feature-guards)
- [Going to production](#going-to-production)
- [Limitations](#limitations)
- [Demo app](#demo-app)
- [More documentation](#more-documentation)
- [Support and license](#support-and-license)

## Artifacts

All artifacts are on Maven Central under the group `io.github.bugcapsule`.
Keep them on the same version.

| Artifact | What it is |
|---|---|
| `bugcapsule-android` | The SDK: capture, upload, replay engine, monitoring, Views helpers, SharedPreferences / DataStore checkpoints, ViewModel state |
| `bugcapsule-okhttp` | OkHttp (and Retrofit) capture and replay, OkHttp WebSockets, HTTP spans and trace propagation |
| `bugcapsule-navigation` | Jetpack Navigation routes, back-stack restore, navigation transactions |
| `bugcapsule-compose` | Compose helpers: actions, tracked text, navigation, screen tracing, feedback sheet |
| `bugcapsule-ndk` | Native (NDK) crash reporting (optional) |
| `bugcapsule-sqlite` | SQLite / Room query spans (optional) |
| `bugcapsule-android-play` | Google Play In-App Updates for emergency `REQUIRE_UPDATE` decisions (optional, Play-distributed apps only; see [its README](bugcapsule-android-play/README.md)) |
| `bugcapsule-android-replay` | **Test only**: the replay runner the CLI uses (androidTest), and `NativeAdapterConformance` for your adapters' unit tests |
| Gradle plugin `io.github.bugcapsule.gradle` | Uploads R8/ProGuard mappings so stack traces from minified builds are readable (optional) |

## Requirements

- A BugCapsule project. Sign in at [app.bugcapsule.com](https://app.bugcapsule.com).
- minSdk 23, compileSdk 34+, JDK 17.
- An emulator for replay (API 35 is the tested level).
- Preferences DataStore checkpoints need `androidx.datastore:datastore-preferences` 1.1+.

## Install

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("io.github.bugcapsule:bugcapsule-android:0.6.1")
    implementation("io.github.bugcapsule:bugcapsule-okhttp:0.6.1")
    implementation("io.github.bugcapsule:bugcapsule-navigation:0.6.1")
    implementation("io.github.bugcapsule:bugcapsule-compose:0.6.1")   // if you use Compose
    implementation("io.github.bugcapsule:bugcapsule-ndk:0.6.1")       // optional: native crashes
    implementation("io.github.bugcapsule:bugcapsule-sqlite:0.6.1")    // optional: SQLite / Room spans
    implementation("io.github.bugcapsule:bugcapsule-android-play:0.6.1") // optional: Play in-app updates for REQUIRE_UPDATE
    implementation("io.github.bugcapsule:bugcapsule-patch:0.6.1") // optional: registered logic patches
    implementation("io.github.bugcapsule:bugcapsule-patch-compose:0.6.1") // optional: registered surfaces
    androidTestImplementation("io.github.bugcapsule:bugcapsule-android-replay:0.6.1")
}
```

Make sure `mavenCentral()` is in your repositories. Java and Kotlin packages
are `dev.bugcapsule.*`.

> **Versions.** SDK tokens and connection status are available starting with `0.4.1-beta.2`.
> Existing explicit backend configuration remains supported.

## Connect your app

### 1. Get an SDK token

In the dashboard, open **Project settings → Keys → SDK tokens** and generate a
token. It looks like `bcsdk.v1.…` and is shown once, so copy it right away.

The SDK token is the only value your app needs. It holds your BugCapsule
address and a send-only credential: it can upload capsules and events and read
capture settings, nothing else. That makes it safe to ship in the APK. You can
rotate or revoke it in the dashboard at any time.

Pass it in as a `BuildConfig` field, so it comes from the environment or CI
secrets rather than your sources:

```kotlin
// app/build.gradle.kts
android {
    defaultConfig {
        buildConfigField("String", "BUGCAPSULE_TOKEN",
            "\"${providers.environmentVariable("BUGCAPSULE_SDK_TOKEN").getOrElse("")}\"")
    }
    buildFeatures.buildConfig = true
}
```

### 2. Initialize first in `Application.onCreate`

```kotlin
class ShopApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BugCapsule.init(this, BuildConfig.BUGCAPSULE_TOKEN)
    }
}
```

```java
BugCapsule.init(this, BuildConfig.BUGCAPSULE_TOKEN);   // Java
```

That is a complete connection. Capture and monitoring (errors, ANRs,
sessions, screen tracing) start automatically, and the app version and build
come from the package info.

- **Call it first in `Application.onCreate`**, not from a ContentProvider or an
  App Startup initializer: replay restores storage right before
  `Application.onCreate`.
- **It never breaks your app.** `init` never throws and never blocks on the
  network. A token that can't be used logs one line under the `BugCapsule` tag
  saying what to fix, and the app runs without uploads.
- **It does no disk I/O on the calling thread.** The SDK's files (cached
  project settings, crash journals, the launch snapshot of allowlisted
  storage) are read on its own thread, so `init` returns right away and
  `BugCapsule.isRecording` turns true shortly after. Events, logs and scope
  changes made in between are kept in memory (up to 256 of each) and applied
  once it is ready; `captureException` returns `null` then, and its event is
  sent once ready.

### 3. Check the connection

```kotlin
val status = BugCapsule.status()
Log.i("Shop", "BugCapsule ${status.connection.state.code}: ${status.connection.message ?: "ok"}, " +
    "missing ${status.instrumentation.missing}")
```

`status.connection` has two separate confirmations: `configFetchedAt` (the app
reached BugCapsule with a valid token) and `firstEventAcceptedAt` /
`firstCapsuleAcceptedAt` (captured data arrived).

| `state` | Meaning | What to do |
|---|---|---|
| `not_configured` | No token and no backend: capsules stay on the device. | Pass a token. |
| `invalid_token` / `unsupported_token_version` | The token can't be used; `message` says why. | Paste the full `bcsdk.v1.…` token, or update the SDK. |
| `connecting` | The configuration hasn't arrived yet. | Wait a moment. |
| `connected` | BugCapsule answered the configuration request. | Nothing. |
| `offline` | No network, a timeout or a server error. Data waits in the outbox and is retried. | Check the device's network. |
| `rejected` | The token was refused (`reason`: `token_revoked`, `token_expired`, `token_unknown`, …). Capture and uploads stop for this app session. | Generate a new token. |
| `disabled` | `enabled(false)`, the project's kill switch, or a replay run. | — |

### Connect with an address and ingest key

For self-hosted setups, older SDK versions, or apps that already pass an
address explicitly:

```kotlin
BugCapsuleConfig.builder()
    .backend("https://api.bugcapsule.com", BuildConfig.BUGCAPSULE_INGEST_KEY)   // bct_… or bci_…
    .build()
```

The explicit backend wins when both are set (the SDK logs that the token was
ignored). The ingest key is public like the token. **Never put a `bcs_…` secret
key in an app.** The SDK refuses a `bcs_` key, and plain `http://` to anything
but `localhost`, `127.x.x.x`, `[::1]` or `10.0.2.2`; a refused backend leaves
the app running without uploads.

On an emulator, a BugCapsule server running on your own computer is
`10.0.2.2`, not `127.0.0.1`.

## Make bugs replayable

Being connected is not the same as faithful replay. Replay also needs your
app's network, navigation and state. Add the adapters that match your app;
`BugCapsule.status().instrumentation.missing` tells you what is left.

| Adapter | Gives replay |
|---|---|
| `BugCapsuleOkHttp` (`bugcapsule-okhttp`) | Network: OkHttp and Retrofit |
| `BugCapsuleWebSockets` (`bugcapsule-okhttp`) | OkHttp WebSockets opened through its factory |
| `NativeInteractions` + your `NativeAdapter` | A third-party SDK (location, auth, database, payments) |
| `BugCapsuleNavigation` (`bugcapsule-navigation`) | Routes and back-stack restore |
| `BugCapsuleSharedPreferences`, `BugCapsuleDataStore`, `registerState`, `registerViewModel` | App state in checkpoints |
| `bugcapsule-compose` helpers | Actions, tracked text, screens in Compose |

```kotlin
// app/build.gradle.kts: the replay runner and the build's commit
android {
    defaultConfig {
        testInstrumentationRunner = "dev.bugcapsule.android.replay.BugCapsuleReplayRunner"
        // The CLI passes -PbugcapsuleGitSha=<sha> so capsules and replays carry the build's commit.
        buildConfigField("String", "BUGCAPSULE_GIT_SHA",
            "\"${providers.gradleProperty("bugcapsuleGitSha").getOrElse("")}\"")
    }
}
```

```kotlin
class ShopApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BugCapsule.init(
            this,
            BugCapsuleConfig.builder()
                .token(BuildConfig.BUGCAPSULE_TOKEN)
                .mode(CaptureMode.QA)                     // default: DEBUG if debuggable, else PRODUCTION
                .gitSha(BuildConfig.BUGCAPSULE_GIT_SHA)
                .redactKeys("loyaltyId")
                .build(),
            listOf(
                okHttp,
                navigation,
                BugCapsuleSharedPreferences.builder().allowFile("shop_prefs").build(),
                BugCapsuleDataStore.builder().allow("settings").build(),
            ),
        )
    }

    companion object {
        val okHttp = BugCapsuleOkHttp(rules = listOf(
            // Fields that change on every run must not affect request matching.
            EndpointRule("POST", "/api/checkout", ignoreBodyFields = setOf("timestamp", "nonce"))))
        val navigation = BugCapsuleNavigation()
    }
}

val client = OkHttpClient.Builder()
    .addInterceptor(AuthInterceptor())          // your interceptors first: they still run in replay
    .addInterceptor(ShopApp.okHttp.interceptor) // BugCapsule last: the innermost application interceptor
    .build()
```

### WebSockets and native SDKs

OkHttp WebSockets are captured when the app opens them through
`BugCapsuleWebSockets`. Replay never connects: recorded messages, closes and
failures reach your `WebSocketListener` at their recorded latency, and a
connection that was not recorded fails through `onFailure`.

```kotlin
val webSockets = BugCapsuleWebSockets()        // add it to BugCapsule.init's integrations
val sockets: WebSocket.Factory = webSockets.factory(client)
val ws = sockets.newWebSocket(Request.Builder().url("wss://quotes.example.com/v1/stream").build(), listener)
```

Binary frames are recorded as size only unless you pass
`BugCapsuleWebSockets(captureBinary = true)`; replay cannot serve them
otherwise. In replay, listener callbacks run on one background thread
(`BugCapsule-WebSocket`), in recorded order across all sockets.

Other SDKs need an adapter: implement `NativeAdapter` (identity, operations,
payload policy) and route the SDK's calls and subscriptions through
`NativeInteractions.call` / `subscribe` in a small wrapper. Capture records
them with the session's redaction and limits; replay answers from the
capsule without calling the SDK.

```kotlin
val location = NativeInteractions(LocationAdapter())   // add it to BugCapsule.init's integrations
val provider: LocationProvider = BugCapsuleLocationProvider(realProvider, location)

// In the wrapper:
bridge.call("location.last", null, callback) { cb -> real.lastLocation(cb) }
bridge.subscribe("location.updates", mapOf("intervalMs" to 1000), subscriber) { s -> real.requestUpdates(s) }
```

Check your adapter in a plain unit test with `NativeAdapterConformance`
(`testImplementation("io.github.bugcapsule:bugcapsule-android-replay:…")`): it
records a scripted session, replays it offline and fails on any divergence,
on SDK use during replay, and when an unsupported operation does not produce
an explicit gap. A complete example adapter and its test:
[`LocationAdapter.kt`](bugcapsule-android-replay/src/test/kotlin/dev/bugcapsule/android/replay/example/LocationAdapter.kt),
[`LocationAdapterConformanceTest.kt`](bugcapsule-android-replay/src/test/kotlin/dev/bugcapsule/android/replay/example/LocationAdapterConformanceTest.kt).

Capsules with WebSocket or adapter traffic use capsule format v2. Replaying
one needs the same adapter installed; otherwise the attempt ends
`incompatible` (`dependency.unsupported`). Your project's capture settings
can turn off a single adapter (for example `bugcapsule-okhttp.websocket`)
without affecting HTTP capture.

### Actions, text, assertions and state

```kotlin
// Views (password input types are always redacted)
BugCapsuleViews.onClick(checkoutButton, "cart.checkout") { viewModel.checkout() }
BugCapsuleViews.trackText(couponField, "cart.coupon")

// Compose
val coupon = rememberTrackedText("cart.coupon")
TextField(value = coupon.value, onValueChange = coupon::onValueChange)
val password = rememberTrackedText("login.password", sensitive = true)
Button(onClick = rememberBugCapsuleAction("cart.checkout") { viewModel.checkout() }) { Text("Checkout") }
BugCapsuleNavigationEffect(navController, ShopApp.navigation)

// Jetpack Navigation with Fragments: after the graph is set
ShopApp.navigation.attach(navHostFragment.navController)

// Say what "broken" means
BugCapsule.check("cart_total_non_negative", total >= 0, "total $total")
BugCapsule.fail("checkout_stuck", "spinner for 30 s")
try { … } catch (e: IllegalStateException) { BugCapsule.reportError(e) }

// State saved in checkpoints and restored in replay
BugCapsule.registerViewModel(this, "cart", { state.toJson() }) { value -> state = CartState.fromJson(value) }
BugCapsule.registerState("session", { sessionStore.snapshot() }) { sessionStore.restore(it) }

// Deterministic values: replay returns the recorded ones
val nonce = BugCapsule.random().nextInt()
val now = BugCapsule.currentTimeMillis()

// Manual capture, e.g. from a QA button
BugCapsule.capture(note = "QA: total looks wrong")
```

Java:

```java
BugCapsuleConfig config = BugCapsuleConfig.builder().token(BuildConfig.BUGCAPSULE_TOKEN).mode(CaptureMode.QA).build();
BugCapsule.init(app, config, Arrays.asList(okHttp, navigation));
BugCapsuleViews.onClick(button, "cart.checkout", v -> viewModel.checkout());
BugCapsule.check("cart_total_non_negative", total >= 0, "total " + total);
```

### What is captured

| Area | Captured |
|---|---|
| Lifecycle | Process-level resume, pause and stop (configuration changes ignored) |
| Touches | Every Activity's touch events, in dp. No accessibility service, no screen recording. |
| Back key | The system Back key |
| Actions and text | Only through the helpers above |
| Navigation | Jetpack Navigation destinations |
| Network | OkHttp exchanges, with a bounded body prefix (256 KiB text, 64 KiB binary) |
| WebSockets | OkHttp sockets opened through `BugCapsuleWebSockets`: connects, sends, messages, closes and failures (64 KiB per frame, binary as size only by default) |
| Native SDKs | Calls and subscriptions of SDKs you route through a `NativeAdapter` |
| Storage | Allowlisted SharedPreferences files/keys and DataStore stores |
| Failures | `check` / `fail`, `reportError`, and uncaught JVM exceptions on any thread |

Uncaught exceptions get a capsule written synchronously and uploaded on the
next launch; your previous crash handler always still runs. Native crashes,
ANRs and OOM kills get **no capsule**, but they are still reported by
[monitoring](#monitoring). Exact boundaries:
[docs/how-it-works.md](docs/how-it-works.md#failure-capture-boundaries).

## Replay, verify and keep a regression test

### Install the CLI

The standalone `bugcapsule` CLI replays capsules from every BugCapsule SDK.
Install it with Node.js 20 or newer; Dart and Flutter are not required.

```bash
npm install -g @bugcapsule/cli@0.4.0
bugcapsule --version
```

Direct executables are also available from the [CLI release](https://github.com/BugCapsule/bug_capsule_flutter_sdk/releases/tag/v0.4.1).

Log in with a personal token from **Project settings → Keys & CLI access**.
In CI, use a service token in `BUGCAPSULE_TOKEN` instead.

```bash
bugcapsule login --url https://api.bugcapsule.com --token bcp_…
```

### Configure replay

Add a `bugcapsule.json` at the project root:

```json
{
  "runtime": "android",
  "android": {
    "module": "app",
    "variant": "debug",
    "applicationId": "com.example.shop",
    "avd": "Pixel_6_2"
  }
}
```

Only `applicationId` is required. All keys:
[docs/how-it-works.md](docs/how-it-works.md#bugcapsulejson).

### Run it

```bash
bugcapsule list                      # capsules in your project
bugcapsule inspect <id>              # failure, eligibility, network, timeline
bugcapsule run <id> -n 3             # builds the capsule's commit and replays it on the emulator
bugcapsule verify <id> -n 8          # builds your working tree; FIXED when the bug is gone
bugcapsule regress add <id>          # keep it as a regression test
bugcapsule regress run               # in CI: exit 1 when a regression fails
```

The CLI builds the app and its androidTest APK, clears the app's data before
each attempt and drives it through an instrumentation test. If no device is
running it boots the `avd` headless. Unlock the device once after boot.

**Replay is off in production.** It can only be started from the
instrumentation runner, which ships in the androidTest APK only, and only for
a debuggable build. There is no intent, deep link, URL or push into replay.

**What FIXED means (verdict v2).** A run where the failure simply did not
happen is not enough:

- the capsule's own build (the baseline) must reproduce the failure in every
  one of at least 3 attempts; a baseline that reproduces only sometimes is
  FLAKY, and no baseline is INCONCLUSIVE;
- the fixed build needs enough clean attempts for that baseline (3/3 → 8,
  5/5 → 6, 10/10 → 5);
- every clean attempt needs positive evidence that the failing path ran:
  `BugCapsule.check(id, condition)` passed for the capsule's assertion, or
  the postconditions you register with `BugCapsule.expect(name) { … }` held
  (evaluated after replay settles; no-op outside replay). If replay only got
  past the recorded failure point, the result is FIXED_QUALIFIED (exit 4); a
  postcondition that fails is STILL_FAILING;
- a partial capsule is at most FIXED_QUALIFIED, an ineligible one
  INCONCLUSIVE, and a replay that let live traffic through is UNSAFE (exit 5).

```kotlin
BugCapsule.check("cart.total", cart.total >= 0)          // the capsule's assertion
BugCapsule.expect("cart.total_positive") { cart.total > 0 }
```

See the [CLI reference](https://docs.bugcapsule.com/cli.html) and
[how verdicts work](https://docs.bugcapsule.com/verdicts.html).

## Monitoring

Monitoring runs in every session, whether or not it records a capsule:

| Signal | What you get |
|---|---|
| Errors | Uncaught exceptions, `reportError` / `check` / `fail`, `captureException` / `captureMessage`, **ANRs** (main thread blocked 5 s), **native crashes** with `bugcapsule-ndk` |
| How the last run ended (Android 11+) | ANRs the system killed the app for, native crashes (every thread from the tombstone, Android 12+), low-memory kills in the foreground: reported on the next launch from `ApplicationExitInfo` |
| Release health | One session per foreground run; `crashed` and `abnormal` (killed in the foreground) sessions, counted against the release that ran them |
| Performance | Activity and Fragment loads (TTID / TTFD), cold and warm start, Navigation and Compose screens, slow and frozen frames, OkHttp and SQLite spans |
| User feedback | `captureFeedback`, a Views dialog, a Compose sheet, shake to report |

When a capsule is written for an error, the error links to it, so each issue
lists the capsules that replay it.

**Crashes that kill the process are replayable too.** A recording session
keeps a crash journal on disk (written off the main thread, at most
`2 × maxCapsuleBytes`). When the process dies of a native crash, an ANR kill
or a foreground low-memory kill, the next launch builds a crash capsule from
that journal and links it to the crash's event. Replay reports `reproduced`
when the app dies the same way again. Details:
[docs/how-it-works.md](docs/how-it-works.md#crash-capsules).

Crashes and ANRs list every thread, main thread first. A crash reported on the
next launch (native crash, ANR kill) carries the breadcrumbs, user, tags and
release of the process that crashed, not of the launch that reports it.
`enableExitInfoTracking(false)` turns the exit records off.

```kotlin
BugCapsuleConfig.builder()
    .token(BuildConfig.BUGCAPSULE_TOKEN)
    .tracesSampleRate(0.2)
    .tracePropagationTargets("api.shop.com")       // none by default
    .beforeSend { event, hint -> if (hint.throwable is CancellationException) null else event }
    .enableShakeToReport(true)
    .build()

BugCapsule.setUser(User(id = "u_123"))
BugCapsule.captureException(e)
BugCapsuleFeedbackDialog.show(activity)
```

`monitoring(false)` turns monitoring off; capsules keep working. All options
and the full API: [docs/how-it-works.md](docs/how-it-works.md#monitoring).

### Readable stack traces from minified builds

The Gradle plugin embeds an id in every minified build and uploads its
`mapping.txt`:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}

// app/build.gradle.kts
plugins { id("io.github.bugcapsule.gradle") version "0.6.1" }

bugcapsule {
    url.set("https://api.bugcapsule.com")   // or -PbugcapsuleUrl / BUGCAPSULE_URL
    uploadProguardMapping.set(true)
    failOnUploadError.set(true)
}
```

Set `BUGCAPSULE_SECRET_KEY` (a `bcs_…` key) in your CI secrets, never in the
app. Without a URL or key the id is still embedded and the upload is skipped;
`./gradlew uploadBugCapsuleProguardMapping<Variant>` uploads by hand.

The plugin also uploads the unstripped native libraries (`.so` files with a
build id and symbols, your own and those of your dependencies) of every
release (non-debuggable) variant, so native crash frames resolve to functions
and lines.
`uploadNativeSymbols.set(false)` turns it off;
`./gradlew uploadBugCapsuleNativeSymbols<Variant>` uploads by hand. More in
[Release symbols](https://docs.bugcapsule.com/symbols.html).

## Privacy

Redaction runs on the device before anything is written: sensitive keys in
bodies, storage, state and payloads; sensitive headers; credentials in URLs;
and tokens, JWTs, API keys and card numbers in free text.

What is captured by default:

| | Production mode | Debug / QA mode |
|---|---|---|
| HTTP request/response bodies | off | on (redacted) |
| Binary or non-UTF-8 bodies | size and content type only | size and content type only |
| SQL in `db.sql.query` spans | literals replaced by `?` | literals replaced by `?` |

`captureNetworkBodies(true|false)` overrides the mode default either way;
remote config can only turn bodies off. `BugCapsuleOkHttp(captureBinaryBodies
= true)` records binary bodies up to `maxBinaryBytes` as base64. A capsule
without bodies still replays: responses come back empty with a
`network.noBody` divergence, and eligibility lists `network.bodies`.

Tighten it with `redactKeys`, `redactHeaders`, `redactPattern(...)`,
`beforeRecord` / `beforeCheckpoint` and `BugCapsuleOkHttp(exclude = …)`.
Storage is captured only when you allowlist it, and password input types are
always redacted. Your project settings can also add redaction keys, turn off
body capture, lower sampling or switch capture off remotely.

Redaction is best effort. It does **not** find secrets in URL path segments,
personal data that isn't a credential, or secrets in binary bodies. Inspect
real capsules with `bugcapsule inspect` before a wider rollout. More:
[Privacy and redaction](https://docs.bugcapsule.com/privacy.html).

### Consent and local data

```kotlin
// Collect nothing until the user agrees (the default is true).
BugCapsule.init(this, BugCapsuleConfig.builder().token(token).collectionEnabled(false).build())

// Later, from your consent screen. The choice is saved and wins over the default.
BugCapsule.setCollectionEnabled(true)

// "Delete my data": what BugCapsule stored on this device.
BugCapsule.clearLocalData()
```

- `setCollectionEnabled(false)` stops capture and monitoring at once,
  uploads nothing more and deletes what was queued or saved. Turning it back
  on starts collection at the next launch. It can be called before `init`.
- `clearLocalData()` deletes, in the background, queued and saved capsules,
  queued monitoring events, crash journals and native crash records of
  earlier launches, the cached project settings and the monitoring scope,
  session and install id. It keeps the emergency policy cache, so feature
  guards keep working offline, and the consent choice. The running session's
  recording stays in memory: call `setCollectionEnabled(false)` first to drop
  it too.
- Saved capsules are deleted after 7 days (`savedCaptureMaxAgeMs`), and
  queued ones after 7 days too (`OutboxLimits.maxAgeMs`).
- Everything is stored under `noBackupFilesDir/bugcapsule`, which is never
  backed up.

## Experience Analytics (opt-in)

Session analytics (screens, taps, gestures, scrolls, navigation, errors,
freezes, custom events, outcomes) and, sampled separately, masked visual
session recording, for product journeys: funnels, friction, heatmaps and
playback in the dashboard. It is **off by default** and independent of
capsules: capsule capture, monitoring and their defaults do not change, and
apps that never call `BugCapsuleExperience.start()` behave exactly as before.

```kotlin
BugCapsule.init(this, BuildConfig.BUGCAPSULE_TOKEN)
BugCapsuleExperience.start()                     // after init; captures nothing yet

// From your consent screen. Each purpose is off until granted and saved on the device.
BugCapsuleExperience.setConsent(analytics = true, recording = false)

BugCapsuleExperience.identify(accountId)         // after login (only sent if the project enables identity)
BugCapsuleExperience.track("checkout_started", mapOf("plan" to "pro"))
BugCapsuleExperience.outcome("checkout", OutcomeStatus.SUCCESS)
BugCapsuleExperience.reset()                     // on logout
```

Nothing is captured until **all** of these hold: `start()` ran after
`BugCapsule.init`, the user granted `analytics`, `setCollectionEnabled` is on,
and the project's Experience Analytics settings are on (the backend sends an
`experience` block in `/v1/sdk/config`; without it, from an older backend
for example, the feature stays off). Recording additionally needs the
`recording` purpose, `ExperienceOptions.recordingEnabled(true)`, recording on
in the project and the session to be sampled for recording.

| API | What it does |
|---|---|
| `start(options)` / `stop()` | Start; stop and delete what is queued |
| `setConsent(analytics, recording)` / `consent()` | Per purpose, persisted, callable before `start`. Withdrawing stops at once and deletes that purpose's queue; withdrawing `analytics` also deletes the device id. After `BugCapsule.init`, explicit changes synchronously write small consent files before returning, even before `start`. Queue cleanup runs on a worker and resumes before collection on restart. A choice made before `init` is saved at `init` |
| `identify(id)` / `reset()` | Links the session from now on (never earlier events, also while the project config is still loading); an `identity.identify` event marks the point. A different id or `reset()` ends the session and rotates the device id: accounts never share a session |
| `setScreenName(name)` | Overrides the automatic screen (a pattern like `checkout/payment`, never an id) |
| `track(name, props)` | Custom event; String/Number/Boolean/null values; keys must be on the project's property allowlist (and yours, if set), others are dropped |
| `outcome(name, status, props)` | Business outcome seen by the app; stored as **untrusted**. Send trusted outcomes from your server |
| `setLayoutVersion(v)` | Layout revision for heatmaps |
| `mask(view)` / `Modifier.bugCapsuleMask()` | Masks a view or composable in recordings and never reports its text |
| `markRepeatable(view)` / `Modifier.bugCapsuleRepeatable()` | Repeated taps expected (steppers): never a rage tap |
| `flush()` / `status()` | Upload now; state, session, recording state, counters and queue sizes |

**What is captured automatically**

| | Android Views | Jetpack Compose (`bugcapsule-compose`) | Not supported |
|---|---|---|---|
| Screen visits | One visit per screen: the Jetpack Navigation route via `BugCapsuleNavigation` when attached (its Fragments are then not counted again), else top-level Fragments (with `androidx.fragment`), else the resumed Activity. Returning to an Activity restores its last screen | `BugCapsuleScreen(name)`; Navigation Compose via `BugCapsuleNavigationEffect` | Screens inside a single Activity without Fragments, Navigation or `setScreenName` are one screen |
| Taps, double taps, long presses | Element key from the resource id name (`id/pay_button`), else a structural path; role from the widget; no text | Test tag (`tag/pay`), else a semantics path; role from semantics | Views without ids in lists get structural keys (less stable across layout changes) |
| Swipes and scroll depth | `ScrollView`, `HorizontalScrollView`, `RecyclerView`/`NestedScrollView` (`ScrollingView`), `AbsListView` | `verticalScroll`/`horizontalScroll`, lazy lists (estimated depth) | WebView content, custom scrollers report only "reached the end" |
| Back, navigation, lifecycle | Back key, `nav.change` push/pop/back, foreground/background | Same | Predictive back gestures that do not send a Back key count as `pop` |
| Errors and freezes | Handled exceptions, crashes (session ends `crashed`), ANRs (`freeze`, kind `anr`), linked to the monitoring event, trace and capsule | Same | Native (NDK) crashes end the session at the next launch as `abnormal` |
| Text inputs | Never captured (no `ui.input` events, no values) | Same | |

**Screen names.** Keys follow the backend's canonical form and are sent with
`routeMode: "native"`. Names keep their case and spaces (`Step 2: Payment`,
`Sign in with Google`); whitespace runs become one space, never `-`;
percent-encoded text is decoded (`/ar/الدفع`). Every `/` segment is checked:
route arguments (`{id}`) and id-like segments (numbers, UUIDs, hex ids, dates,
opaque tokens) become `:id`, and segments that carry a secret become
`:redacted` before anything is stored: card numbers with any separator or
in any script's digits (`٤١١١…`, also double percent-encoded),
named one-time codes (`Code 482913`), emails, phone numbers, JWTs, API keys,
decorated passwords (`Pa55word`) and password-like tokens (8+ characters
mixing letters, digits and symbols). Plain words such as `Reset password` are
kept. Query strings and fragments are dropped only from URL-shaped routes
(starting with `/` or a scheme); in plain names `#` and `?` are text
(`Order #A12 Summary`). Property values and element labels get the same rules
with `[REDACTED]` in place (checked whole, then cut to 256), integer
property values that are card numbers become `[REDACTED]`, element keys get `:redacted`, and an event or
outcome name that carries a secret is not sent. The value of a secret-named
`name=value` pair is redacted by position in keys and values, whatever the
separator (`=`, `==`, `＝`, `:`, `=>`, `->`) or spelling (`name[password]=…`,
quoted or escaped values, `csrf`, `refresh`, `key`, …). `Bearer`, `Basic`,
`Token`, `Digest` and `ApiKey` (any case) are redacted before a token-shaped
value, and after an `Authorization` name before any value; `Token balance` is
kept. Invisible format characters (RLM, ZWSP, …), encoded separators
(`&#61;`, `\u003d`, `&colon;`), triple percent-encoding, `name:/value` and
digits glued to a name (`pin1234=`) do not hide a value. An element label that
carries a secret is not sent. Card numbers mixing digit scripts or separated
by whitespace escapes (`&nbsp;`, `\u0020`) are caught. An unquoted value ends
before the next secret pair inside it, so `password=x/token="v"` becomes
`password=[REDACTED]/token="[REDACTED]"`; a redaction marker is never
followed by the value it hid. A scheme word inside a value (`mode=Bearer …`)
never hides its token, punctuation or a string prefix before a quoted value
(`password=("…")`, `@"…"`, `r'…'`) does not hide it, and `| + # ?`, tab and
invisible characters also separate a value from the next secret pair. A
property value or label longer than 1,024 UTF-16 units is sent as
`[REDACTED]`, and keys are cut to 1,024 units before they are normalized; if
normalization ever fails, the value or the event is dropped instead of
sending it or crashing. The main thread only copies and caps what it captures
(screen names, tap keys and labels, event properties); every redaction rule
runs on the SDK's background thread, where each event has a 250 ms scrub
budget: properties still waiting when it runs out are dropped, and a screen or
element key that goes over it drops the event. Ordinary events, even with 50
properties of 256 characters in any script, stay well inside it; drops are
counted locally (`ea_props_dropped_budget`, never sent) with a one-time Logcat
warning. A `screenNameMapper` is called on that background thread too. Your `redactKeys` and `redactPatterns` still apply to
Experience values; crash capsules keep their own, stricter rules. Screen and element keys are at most 200
UTF-16 units and values 256, cut without splitting an emoji or a redaction
marker; sending a value the SDK already normalized gives the same value.

**Sessions.** A session ends after `backgroundTimeoutSeconds` (project
setting, 30 s by default) in the background, so returning from a payment app
or browser keeps the session; the next one records `continuationOf`. A
process killed in the background resumes the same session if it comes back
within the timeout; otherwise the old session is closed with `session.end`.
Sampled-out sessions send nothing; the sample rate travels with every
session as the denominator.

**Recording and masking.** Frames are drawn from your own window at most
2 per second (project `fps`) and only when it drew something new, scaled to
at most 480 px wide. Mask regions are painted over the frame before it is
JPEG-encoded, so unmasked pixels are never encoded, stored or sent: all text
(TextView, Button, EditText), password and other inputs, images (ImageView),
WebView, SurfaceView, TextureView, VideoView, custom leaf views that may draw
text, anything under `mask(view)`, and the keyboard area. `FLAG_SECURE`
windows are never recorded. If mask regions can't be determined the frame is
dropped. Dialogs, popups, toasts and system UI are separate windows and are
not recorded. Custom view groups are masked in full unless a toolkit resolver supplies explicit regions. Compose content is masked from its semantics tree (text, text
fields, passwords, images with semantics, `bugCapsuleMask()`); without
`bugcapsule-compose` on the classpath, Compose content is masked as a whole.
Compose images without semantics and text drawn on a Canvas are **not**
detected: mask them with `Modifier.bugCapsuleMask()`.

**Uploads and limits.** Events are batched (≤ 500 per batch, ≤ 8 KiB per
event) to `POST /v1/experience/batch` and recordings (gzip, ≤ 1 MiB, ≤ 20
frames per chunk, ≤ 200 KiB per frame) to `POST /v1/experience/recording`,
from a background thread with exponential back-off (2 s to 5 min, ±20 %
jitter, `Retry-After` honored in seconds or as an HTTP date, at most one day) on network errors, 401, 408, 429, 5xx and
`409 session_unknown`; 400, 413 and 422 drop that batch; 507 ends the
session's recording. Offline queues live under
`noBackupFilesDir/bugcapsule/experience` and are bounded (200 batches / 5 MiB
/ 3 days and 20 chunks / 10 MiB / 1 day by default, `queueLimits` /
`chunkQueueLimits`; the project's `offlineQueueMb` can only lower them). The
oldest data goes first and its count is reported as `dropped`. Recording
uploads respect the project's daily device budget and `uploadOn: wifi`
(needs `ACCESS_NETWORK_STATE`; without it Wi-Fi-only recordings are held).

**Kill switch and rollback.** The project setting, the backend's global
switch or `{ "experience": { "enabled": false } }` stop capture at the next
config fetch and delete queued data on the device; a `403 capture_disabled`
from the ingest endpoints does the same at once, a `404` (backend without the
feature) stops it for the process and keeps the queue. The server can stop a
session's recording (`session.recording: "stop"`). `setCollectionEnabled(false)`
and `clearLocalData()` cover Experience Analytics too; the consent choice is
kept by `clearLocalData()`.

**Overhead (host JVM measurements, not device numbers).** 1000 events: about
15–25 µs CPU and ~16 KiB of short-lived allocations per event, ~300 bytes of
JSON each (~45 bytes gzip). One 320×470 frame: ~1.6 ms draw + mask and ~0.4 ms JPEG encode
on the host under Robolectric; expect more on low-end devices. Drawing runs
on the main thread at ≤ 2 fps; encoding, storage and uploads run on a
dedicated background thread. Device measurements are pending.

## Emergency recovery (feature guards)

Emergency policies let you switch a named feature off, or into a safe mode,
from the dashboard without a release: `BLOCK`, `READ_ONLY`, `REQUIRE_UPDATE`,
`SHOW_MAINTENANCE`, `DISABLE_FEATURE` or `USE_SAFE_FALLBACK`. The backend
signs one document of policies per environment (ECDSA P-256). The SDK
verifies it against a trust anchor compiled into your app, caches it, and
evaluates it on the device. Nothing executable is downloaded: a policy only
says whether a feature may run and what to show instead.

```kotlin
// Application.onCreate, after BugCapsule.init (whose connection it reuses)
BugCapsule.emergency.initialize(this, EmergencyConfig.builder()
    .trustAnchor(BuildConfig.BUGCAPSULE_EMERGENCY_ANCHOR)       // bcek.v1.… from the dashboard
    .environment("production")                                  // default
    .failureMode("checkout.*", EmergencyFailureMode.FAIL_CLOSED) // everything else: FAIL_OPEN
    .build())

// Anywhere, any thread: synchronous, in memory, never throws
val decision = BugCapsule.emergency.evaluate("checkout.confirm_order")
if (!decision.allowed) {
    showBlocked(decision.action, decision.publicUserMessage)
    return
}
```

- `evaluate(key, EmergencyContext(subject))` uses your own stable,
  pseudonymous user id for partial rollouts. The default subject is a random
  installation id. Never pass an email address or other personal data.
- `isFeatureAllowed(key)`, `getPolicy(key)`, `refreshPolicies()` (a
  `Future<EmergencyStatus>`), `status()`, and
  `addListener(EmergencyListener { snapshot -> … })` (called on the main thread).
- The document is fetched at startup, every 60 s while the app is in the
  foreground (`refreshIntervalMs`, at least 15 s) and when the app returns to
  the foreground. No timers run in the background. Startup never waits for the
  network: a cached document is verified again and used straight away.
- With no usable document (never fetched, or expired more than 5 minutes ago),
  each key gets its failure mode: `FAIL_OPEN` (the default, allow),
  `FAIL_CLOSED` (block; use it for actions that move money) or
  `USE_LAST_VALID_POLICY` (keep using the expired document). `decision.source`
  says which one applied (`POLICY`, `STALE_POLICY`, `FAILURE_MODE`, `REPLAY`).
- Emergency policies don't depend on capture. They work when capture is
  disabled or sampled out, and the capture kill switch doesn't turn them off.
  Pass `.token(…)` or `.backend(url, ingestKey)` to use them without
  `BugCapsule.init`.
- While a session records, each decision goes into the capsule as an
  `emergency.decision` event when it changes, so a replay sees what the user
  saw. A subject is never written, only a short hash of it. The events follow
  your capture rules, including `beforeRecord`. Dropping one, changing its
  `key` or `action` (for example with `key` in your redaction keys), or going
  past 256 feature key and subject pairs marks the capsule `partial` in
  `manifest.capabilities["emergency.decisions"]`.
- During replay `evaluate` returns the recorded decision with source `REPLAY`,
  and ALLOW for a key the capsule doesn't have. `getPolicy` returns null,
  nothing is fetched or reported, and update providers aren't called. A
  candidate built with an SDK older than this replays with every key allowed.
- An invalid trust anchor turns emergency policies off: every key uses its
  failure mode and `status().trustAnchorValid` is false.

**A client guard is UX only.** A modified or offline app can skip it. Your
server must enforce the same restriction for anything that moves money or data.

### Store updates for `REQUIRE_UPDATE`

`BugCapsule.emergency.updates` takes the user to the build a `REQUIRE_UPDATE`
decision asks for, through an `EmergencyUpdateProvider`:

```kotlin
BugCapsule.emergency.initialize(this, EmergencyConfig.builder()
    .trustAnchor(BuildConfig.BUGCAPSULE_EMERGENCY_ANCHOR)
    .updateProvider(PlayEmergencyUpdateProvider.builder(this).build())   // bugcapsule-android-play
    .build())

if (decision.action == EmergencyAction.REQUIRE_UPDATE) {
    BugCapsule.emergency.updates.startUpdate(activity, decision)
}
```

- `checkForUpdate(decision, callback)`, `startUpdate(activity, decision)`,
  `resumeUpdate(activity)` (from `onResume`), `completeUpdate()`, `status()`
  and `addListener(EmergencyUpdateListener { status -> … })`. Callbacks and
  listeners run on the main thread.
- `bugcapsule-android-play` uses Google Play In-App Updates: the flexible
  flow by default, the immediate flow only when you opt in with
  `allowImmediateUpdates(true)`, the decision has severity `P0` or `P1` and
  Play allows it. A downloaded flexible update is installed only when you call
  `completeUpdate()`. Details: [its README](bugcapsule-android-play/README.md).
- Apps distributed outside Google Play implement `EmergencyUpdateProvider`
  themselves (for example, open the store page and report `OPENED_STORE`).
  The SDK never installs a package.
- Each status change is sent to the backend as a runtime report (provider,
  flow, state, available and required version): never the same one twice in
  a row, at most one every 60 s, nothing while a capsule is replayed.
  `APPLIED` and `FAILED` receipts carry the latest one too.

Platform limits in this release:

- No code push. A policy can only gate code that already ships in the app.
- Guard decisions are not recorded into capsules yet. While a capsule is
  replayed, every key is allowed (`source = REPLAY`) and nothing is fetched.
- Store updates need a provider: `bugcapsule-android-play` for Google Play,
  your own `EmergencyUpdateProvider` otherwise. Without one, `REQUIRE_UPDATE`
  only tells the app which version to require.

## Going to production

- Production sessions record a sample of sessions: `productionSampleRate`
  (default `0.1`), capped by your project's rate. Monitoring is not sampled.
- Learn the kill switch before you need it: `bugcapsule capture --on` stops
  capture for every device and deletes queued capsules; `--off` resumes it.
- Upload the R8 mapping for every minified release.
- Allow cleartext traffic only for local hosts.
- Read the [production checklist](https://docs.bugcapsule.com/production.html).

Data waits in a bounded outbox (10 capsules / 10 MiB / 7 days) and is retried
with backoff. In memory, the recorder keeps at most `maxRetainedBytes` of
events (default 8 MiB): over it the oldest HTTP bodies and interaction
payloads are dropped first, then the oldest events, and capsules list
`capture.truncated` in their eligibility. Storage and network errors never reach your app. Details:
[docs/how-it-works.md](docs/how-it-works.md#storage-and-uploads).

## Limitations

- Replay runs through the instrumentation runner on an emulator or device with
  a debuggable build. Pointer replay works best on the same screen size
  (otherwise coordinates are scaled).
- Only the Back key is recorded among hardware keys; keyboard text arrives
  through tracked fields only.
- OkHttp replay answers inside the interceptor: interceptors added after it,
  network interceptors, caching and cookies are not exercised in replay.
- Time and randomness are deterministic only through
  `BugCapsule.currentTimeMillis()` and `BugCapsule.random()`. WorkManager,
  alarms and Bluetooth are not captured. Other network stacks
  (HttpURLConnection, Ktor, Cronet, WebSockets not opened through
  `BugCapsuleWebSockets`) and SDKs such as location, maps or Firebase need an
  adapter (`NativeAdapter`); without one they are not captured.
- WebSocket and adapter replay cannot restore connections or subscriptions
  that were open at a periodic checkpoint; such capsules are marked
  ineligible and replay reports `incompatible`.
- The NDK crash handler is not yet verified on physical devices.
- Crash capsules miss at most the last 250 ms before a native crash, and replay
  judges native and low-memory deaths on Android 11+ only.

Full list: [docs/how-it-works.md#limitations](docs/how-it-works.md#limitations).

## Demo app

[`examples/demo`](examples/demo) is a Views + Compose shop with three planted
"can't reproduce" bugs: bad server data, a network race and a stale cache
after an upgrade. Build it with your SDK token:

```bash
BUGCAPSULE_SDK_TOKEN=bcsdk.v1.… ./gradlew :demo:assembleDebug
```

Walkthrough and fix toggles: [docs/how-it-works.md](docs/how-it-works.md#demo-app).

## More documentation

| Topic | Where |
|---|---|
| Android SDK guide | [docs.bugcapsule.com/android](https://docs.bugcapsule.com/android.html) |
| Quickstart (30 minutes, capture to verified fix) | [docs.bugcapsule.com/quickstart](https://docs.bugcapsule.com/quickstart.html) |
| CLI reference | [docs.bugcapsule.com/cli](https://docs.bugcapsule.com/cli.html) |
| How capture, monitoring, uploads and replay work | [docs/how-it-works.md](docs/how-it-works.md) |
| Release symbols | [docs.bugcapsule.com/symbols](https://docs.bugcapsule.com/symbols.html) |
| Troubleshooting | [docs.bugcapsule.com/troubleshooting](https://docs.bugcapsule.com/troubleshooting.html) |
| Working on this repository | [docs/development.md](docs/development.md) |

## Support and license

Questions or access requests: [contact@bugcapsule.com](mailto:contact@bugcapsule.com).

This SDK is proprietary software of Bug Capsule. Use, copying, modification
and distribution require prior written permission. See [LICENSE](LICENSE).

### Keyboard state during pointer replay

Version 0.4.1-beta.6 records soft-keyboard visibility with pointer input and restores it before each gesture. Existing capsules without this field keep their original replay behavior; recapture with this SDK to include keyboard state. The runner does not bypass Android input permissions or ignore failed input.

## Optional capsule screenshots (unreleased)

Opt-in PNG frames are stored inside capsules and displayed against event time.
See [capture, privacy, limits and platform examples](docs/screenshots-v1.md).
