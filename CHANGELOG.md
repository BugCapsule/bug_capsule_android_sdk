## 0.6.5

Clear queued frames and recording acknowledgements when switching between the standalone SDK and a bridge. Preserve analytics and same-owner offline retries. If ownership cannot be saved, recording and frame uploads stay off.

## 0.6.4

Bridge integrations can declare the application metadata key `dev.bugcapsule.REQUIRE_BRIDGE_RECORDING_OWNER`. Its presence blocks native recording and queued frame uploads before bridge startup and on later native restarts. If application metadata cannot be read, native recording stays off. Standalone apps with readable metadata and no marker retain their existing behavior.

## 0.6.3

Allow toolkit bridges to check whether the active experience controller uses their own options instance. A later native session must not inherit recording authorization from an earlier bridge session.

## 0.6.2

Add a recording-only hook for toolkit integrations to identify reviewed structural containers. Touch traversal is unchanged. Unrecognized custom groups remain fully masked, and a failing resolver causes the frame to be dropped. This change alone does not enable recording in a wrapper.

## 0.6.1

- Save Experience consent independently of uploads so a quick restart or process exit cannot restore an earlier grant. Retry interrupted queue deletion before restoring collection.
- Round recording masks outward in output pixels and add a one-pixel margin around fractional edges.
- Allow a Compose host to declare its screen during the first layout before reporting the Activity class.

## 0.6.0

- Redact card numbers written with supplementary Unicode digits and preserve adjacent text across mixed digit scripts.

- Add opt-in Experience Analytics (`BugCapsuleExperience`): consent per purpose (`analytics`, `recording`), screens, taps, gestures, scrolls, navigation, errors, ANRs, custom events and untrusted outcomes, plus separately sampled masked frame recording. Off by default; capsule capture, monitoring, defaults and existing public APIs are unchanged. Needs a backend that sends the `experience` config block.
- Experience Analytics privacy and screen keys follow the backend's shared vectors: card numbers with any separator or in any script's digits (also double percent-encoded or sent as an integer), password-like property values and labels are redacted on the device, legitimate names like `Step 2: Payment` and `Reset password` are kept, screen keys keep spaces and case and are sent with `routeMode: "native"`, `Retry-After` HTTP dates are honored, and a consent choice saved earlier is reported by `consent()` before `start()`. Secret pairs with index, quoted, `==`, full-width `＝` or `:` spellings and auth schemes follow the backend's rules, normalized keys and values are stable when normalized again, and a literal redaction marker in an element label is kept as sent. Secret pairs are found by position with any separator, auth schemes in any case, card numbers mixing digit scripts, element labels carrying a secret are no longer sent, and app redaction rules on Experience values take a scheme with its token and never double a marker. Invisible format characters, encoded separators (`&#61;`, `\u003d`), triple percent-encoding, `name:/value`, digits glued to a name and whitespace escapes between card digits no longer hide a value, and app redaction rules never leave a redaction marker followed by the value it hid. An unquoted value ends before the next secret pair inside it (`password=x/token="v"` → `password=[REDACTED]/token="[REDACTED]"`), in the shared rules and in app redaction rules on Experience values. A scheme word inside a value never hides its token, a quote prefix (`("…")`, `@"…"`, `r'…'`) never hides a quoted value (app keys too), and `| + # ?`, tab and astral invisible characters end a value before the next secret pair. Property values and labels over 1,024 UTF-16 units are sent as `[REDACTED]` and keys are cut to 1,024 units first; card detection no longer overflows the stack on long digit runs, and a normalizer failure drops the value or event instead of crashing. The main thread only copies and caps captured values; every rule runs on the SDK's background thread with a 250 ms scrub budget per event (properties past it are dropped, a key over it drops the event, drops are counted locally as `ea_props_dropped_budget`), and `screenNameMapper` is called there, still with the same names (Activity and Fragment class names in their screen-key form). GitHub fine-grained tokens (`github_pat_…`) are redacted again in Experience values, and long runs of soft hyphens or `_ . -`, names longer than 64 characters before a separator, long space runs at the edges of a key, long space, quote or separator runs after a code word, an `Authorization` name or a secret pair name, and long dotted email-like values no longer slow redaction down. Crash capsule redaction is unchanged.
- Experience Analytics heatmaps on scrolling screens: taps, double taps and long presses inside a vertical scroll container (ScrollView, NestedScrollView, vertical RecyclerView, ListView/GridView, Compose `verticalScroll`) now send the window frame (`view.scrollY`, `view.docH`) and `pos.docY`, counted from the visual top on reversed lists; fixed chrome, horizontal carousels and lazy Compose lists send none. `ui.scroll` reports the container's height, sends `docH` only for vertical scrolls (a horizontal list no longer sets a document height), and the layout and direction of each tap and scroll are read when it happens. Only numbers are added; element keys are unchanged.
- Experience Analytics repeated rows: a tap inside a RecyclerView, ListView or GridView row (or a Compose `LazyColumn`, `LazyRow` or lazy grid item) now names the row, or the control inside it, with one template key for every row (`id/feed>LinearLayout[*]>Button[0]`) and `element.repeated: true`, so feeds give a heatmap instead of "layouts vary". An item-click ListView reports the tapped row instead of the list. Template keys contain no position, row id or text. ViewPager2 and pager pages, list headers and footers, and non-recycled containers such as a LinearLayout in a ScrollView keep their keys.
- Experience Analytics Compose keys: an untagged Compose control is keyed by its position among its siblings (`tag/form>0`, `tag/form>1`), so sibling controls no longer share one key. Tagged keys and View keys are unchanged.

## 0.5.1 — 2026-12-27

- Bound patch receipt diagnostics and repair queued reports from earlier app versions.
- Encode string and decimal module inputs as JSON strings.

## 0.5.0 — 2026-12-18

- Distinguish failure scenarios within a session. Check coverage before sending queued recordings. Older servers continue to receive uploads.

# 0.4.1-beta.8 — 2026-11-09

- Recover previous-session crashes before exposing monitoring; wait for preparation during flush and preserve close requests even when the startup queue is full. Closed sessions cannot reopen.
- Harden signed patch delivery, revoked-key recovery and rollback receipts; embed engine 84e0431 with durable activation failure handling.
- Verified real SDK crash-triggered server rollback on Android emulator; physical-device durability and performance remain separate gates.

# 0.4.1-beta.7 — 2026-11-03

- Ship signed emergency guards, update providers and the registered patch runtime.
- Add Verdict v2 evidence, production privacy defaults, credential redaction and app-enforced storage/configuration policy.
- Add persisted consent, local data deletion and saved-capture expiry.
- Prepare captures off the main thread and bound recorder memory.

# Changelog

## 0.4.1 — 2026-11-19

- Stable release of the Android SDK based on 0.4.1-beta.8.

## 0.4.1-beta.7 — 2026-11-01

- Publish `bugcapsule-patch` and `bugcapsule-patch-compose` with signed module execution, registered Compose surfaces, HTTP delivery, health receipts and signed rollback. The runtime AAR includes arm64-v8a, armeabi-v7a and x86_64 JNI libraries. Patches only replace registered logic and surfaces.
- Validate the runtime ABI inventory and hashes before assembling a Central bundle; record its original engine build provenance.

- Capsules with screenshots are no longer rejected: `capturedAtT` now moves with the event time when a capsule is rebased to its anchor. In release builds with a first frame over 1 s the backend answered `invalid_capsule` and dropped the whole capsule.
- Release-health sessions report `patchBaseBuildId` and `patchSetDigest`, so patch rollouts can be judged from real sessions. A session recovered on the next launch reports the patch it ran, not the current one.
- Emergency recovery (feature guards): `BugCapsule.emergency` fetches the project's signed policy document (ECDSA P-256, verified against the `bcek.v1.…` trust anchor in `EmergencyConfig`), caches it under the SDK's storage and evaluates `evaluate("checkout.confirm_order")` synchronously on the device: `ALLOW`, `BLOCK`, `READ_ONLY`, `REQUIRE_UPDATE`, `SHOW_MAINTENANCE`, `DISABLE_FEATURE` or `USE_SAFE_FALLBACK`, with the decision's `source`. Per-key failure modes (`FAIL_OPEN` by default, `FAIL_CLOSED`, `USE_LAST_VALID_POLICY`), anti-replay of older revisions, refresh every 60 s in the foreground with backoff and `Retry-After`, `If-None-Match`, receipts, listeners on the main thread and `status()`. It works without capture, and nothing is fetched while a capsule is replayed. A client guard is UX only: the server must enforce the same restriction. Implements emergency-client-v1 (`docs/emergency-client-v1.md`, vectors in `spec-fixtures/emergency-v1`).
- Guard decisions in capsules (emergency-client-v1 §7.8): decisions are recorded as `emergency.decision` events when they change, at most 256 feature key and subject pairs. Subjects are written only as a tag (first 16 hex characters of a SHA-256). Events go through redaction, `beforeRecord`, sampling and the kill switch. Decisions made before recording starts are written when it starts, and every tracked decision is written again after each periodic checkpoint. Idle compression ignores these events. `manifest.capabilities["emergency.decisions"]` is `supported`, or `partial` once the capture rules dropped a decision or changed its `key` or `action`, or the limit was reached; the crash journal header is refreshed when it turns partial. During replay, including crash capsules, `evaluate` returns the recorded decision with source `REPLAY`, or ALLOW when the capsule has none for the key; update providers are not called. Vectors in `spec-fixtures/emergency-v1/replay-decisions.json`.
- Emergency store updates: `BugCapsule.emergency.updates` (`checkForUpdate`, `startUpdate`, `resumeUpdate`, `completeUpdate`, `status`, listeners on the main thread) drives an `EmergencyUpdateProvider` set with `EmergencyConfig.updateProvider(…)`, for `REQUIRE_UPDATE` decisions (`EmergencyUpdateRequest.from(decision)`; decisions now carry the deciding policy's `severity`). New value types `EmergencyUpdateAvailability`, `EmergencyUpdateStatus`, `EmergencyUpdateFlow` and `EmergencyUpdateState`. Apps distributed outside Google Play implement the provider themselves; the SDK never installs a package.
- Runtime reports (emergency-client-v1 §7.6): each update status change is sent as a `RUNTIME` receipt with the highest accepted revision and a validated `runtime.update` object, never the same object twice in a row, at most one every 60 s (coalesced to the latest), fire-and-forget, nothing in replay mode. `APPLIED` and `FAILED` receipts carry the latest runtime.
- New artifact `bugcapsule-android-play`: `PlayEmergencyUpdateProvider` on Google Play In-App Updates (`com.google.android.play:app-update` 2.1.0). Flexible flow by default; immediate only when the app opts in (`allowImmediateUpdates(true)`), the decision is `REQUIRE_UPDATE` with severity `P0`/`P1` and Play allows it. `required_version` becomes a version code through `versionCode(name, code)` or its build number (`2.4.2+57` → 57); without either any newer Play update counts. Activity results and install states map to `in_progress`, `downloaded`, `declined` and `failed`; a downloaded update is installed only on `completeUpdate()`; `resumeUpdate` restarts an interrupted immediate update.

## 0.4.1-beta.6 — 2026-10-28

- Apply the project's `maxInteractionPayloadBytes` capture setting to every interaction adapter (`RemoteCaptureConfig.maxInteractionPayloadBytes`).
- Crash capsules keep at most 98 app labels, so the two crash labels fit and an app with 99 or more labels no longer loses its crash capsule to validation.

## 0.4.1-beta.5 — 2026-10-27

- Crash capsules: a recording session keeps a crash journal (`journal/<pid>/` in the SDK's storage: header, checkpoints, events; one background writer, flushed every 250 ms, at most `2 × maxCapsuleBytes`). The next launch builds a capsule (format v2, failure kind `crash`, gap `crash.native`, `labels.source = crash_journal`, `stats.journalGapMs`) for a native crash, an ANR kill or a foreground low-memory kill of that process, queues it and links it to the crash's event (`capsuleId`, `manifest.monitoring`). Crash capsules do not count against `maxCapsulesPerSession`. An ANR the watchdog already reported gets a capsule linked to that event.
- Capsule reader and validator accept failure kind `crash` (v2) with `failure.crash` and `stats.journalGapMs`.
- Replay of crash capsules: the attempt is `reproduced` when the app dies the same way (same signal, ANR, low-memory kill), `inconclusive` with `reasonCode: failure.different` when it dies another way, `not_reproduced` when it lives to the end of the window. Reports gain the outcome `inconclusive`, `reasonCode` and `death`. A post-mortem step (`-e bugcapsuleReplayPostMortem true`, `BugCapsuleReplayTest#judgeProcessDeath`) reports an attempt whose process died before it could, from the system's exit record.
- `CrashBridge` events of earlier processes carry `contexts.process.pid`.

- Crash reporting: recovered `crashed` / `abnormal` sessions keep the release and environment they ran with, so crash-free rates no longer blame the next release after an update.
- Native crashes reported on the next launch carry the crashed process's breadcrumbs, user, tags and contexts (`bugcapsule-ndk` writes a mirrored copy of the scope into its crash record).
- Android 11+: report how the previous process ended from `ApplicationExitInfo`: ANRs the system killed the app for (with the full thread dump), native crashes (every thread and build id from the tombstone on Android 12+, merged with the NDK record when there is one) and foreground low-memory kills. `enableExitInfoTracking(false)` turns it off.
- JVM crashes and watchdog ANRs list every thread, main thread first.
- Gradle plugin: `uploadBugCapsuleNativeSymbols<Variant>` uploads unstripped `.so` files (`kind=elf`) after `assemble`/`bundle`; `bugcapsule.uploadNativeSymbols` turns it off.
- Add `dev.bugcapsule.android.embedding.CrashBridge`: native crash, ANR and exit-record capture for SDKs that send events themselves (the Flutter SDK).

- Read capsule format v2 (interaction dependencies) as well as v1; write v2 only when a capsule has WebSocket or adapter traffic. Readers reject versions newer than 2.
- Add OkHttp WebSocket capture and offline replay (`BugCapsuleWebSockets`, adapter `bugcapsule-okhttp.websocket`).
- Add the native SDK adapter API (`NativeAdapter`, `NativeInteractions`) and `NativeAdapterConformance` in `bugcapsule-android-replay` to test adapters in unit tests.
- Replay ends `incompatible` (`dependency.unsupported`) when a required adapter is missing; interaction divergences (`ws.*`, `native.*`, `dependency.live`) keep `verify` from reporting a fix.
- The project's capture settings can turn off a single adapter without affecting HTTP capture.
- Replay fails every WebSocket and native adapter operation without a recording, including when the capsule has no recording for that adapter and for diagnostic adapters; it never falls back to the real dependency.
- Native operation keys are scoped by SDK instance (`<operation>@<instance>`) when the wrapper names one.

## 0.4.1-beta.4 — 2026-10-25

- Record soft-keyboard visibility with pointer input and restore it before injection. This prevents touches hitting the IME window on older Android versions; synchronization failures remain replay divergences.
- Register first-draw callbacks after the window attaches on older Android versions. This restores the replay session time origin and initial-display measurements on Android 6.
- Add first-draw lifecycle regression coverage for API 23 and API 28.

## 0.4.1-beta.3 — 2026-10-25

- Start JankStats frame tracking after Activity creation has completed, when the window has a DecorView. This restores frame measurements on activity and navigation transactions.
- Add a lifecycle regression test that verifies frame measurements reach the uploaded transaction envelope.

## 0.4.1-beta.2 — 2026-10-25

- Add single SDK token setup and connection status diagnostics.
- Report missing replay instrumentation and stop uploads when credentials are rejected.
- Update developer setup and integration documentation.
