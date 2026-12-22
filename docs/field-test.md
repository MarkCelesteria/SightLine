# SightLine Field Test Guide (Round 2)

Optional, offline diagnostic mode for Milestone 1 player modes (**Casual**, **Standard**, **Competitive**). Printed **Markers** stay untouched.

---

## Quick Smoke Test (< 5 minutes)

1. Install the debug APK (`app/build/outputs/apk/debug/app-debug.apk`) on a test device or emulator. A debug build cannot update a release-signed installation. Uninstalling clears app settings.
2. Grant camera permission and confirm normal scanning still works with **no** Field Test panel open.
3. Select **Competitive**, tap **Field Test**, choose **One player** (`RED`), **30 s**, warm-up **3 s**, and tap **Start test**.
4. Wait through the 3 s warm-up countdown, wear a red headband with the upper body in view for ~15 s, briefly cover it, then let the timer finish.
5. Check the results screen (analyzed/published FPS, latency, copy mix, thermal state, caveats), tap **Export JSON**, save to Downloads, then confirm **Cancel** on a second export attempt keeps results visible.
6. Run the offline CLI on the exported file:
   ```powershell
   python tools/fieldtest/analyze.py path\to\sightline-fieldtest-r1-competitive-complete.json --html report.html
   ```

---

## Build & Verification Commands

Requires **JDK 17**, **Android SDK 37.1** (`ANDROID_HOME` set), and **Python 3** (standard library only).

Windows:
```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat -PbuildNumber=4 testDebugUnitTest assembleDebug
python -m unittest discover -s tools/fieldtest -p "test_*.py"
```

Linux / macOS:
```sh
sh ./gradlew -PbuildNumber=4 testDebugUnitTest assembleDebug
python3 -m unittest discover -s tools/fieldtest -p "test_*.py"
```

---

## Architecture & Thread Ownership

- **Pure Kotlin engine** (`app/src/main/java/dev/sightline/fieldtest/`):
  - `FieldTestModels.kt`: versioned schema constants (`1.0`), enums, config normalization, immutable report structs.
  - `BoundedHistogram.kt`: bounded histograms with 316 bins for frame latency. Exact 1-unit resolution for `0..49`, 2-unit `50..199`, 5-unit `200..499`, 10-unit `500..999`, 50-unit `1000..4999`, and overflow at 5000 ms. Microsecond stage histograms add 1 ms bins from 5 ms to 5000 ms. The exact maximum is tracked separately. Percentiles are linearly interpolated within bins and flagged `approximate = true` when values `>= 50` or overflow occurs.
  - `RecognitionScorer.kt`: compares published confirmed ID bitmasks against manual expectations (`PERF_ONLY`, `EMPTY_SCENE`, `SINGLE_EXPECTED`, `NO_CONFIRMATION`, `TWO_PLAYER`). Rates return `null` when `scoredFrames == 0`. Casual IDs format as `P1..P8`; Standard/Competitive use `Band.entries[id].name`.
  - `FieldTestEngine.kt`: deterministic state machine (`IDLE`, `SETUP`, `WARM_UP`, `ACTIVE`, `COMPLETE`, `INTERRUPTED`) driven by injected monotonic timestamps. Run generation `runId` isolates sessions and discards late callbacks. Memory is bounded by fixed histograms and at most `360` 5-second buckets (30 min max), including partial final buckets.
  - `FieldTestJson.kt`: pure-Kotlin, locale-independent UTF-8 JSON serializer (`Locale.US`). Rejects `NaN`/`Infinity` as `null` and escapes control chars, quotes, backslashes, and `U+2028`/`U+2029`.
  - `FieldTestComparison.kt`: signed deltas, percentage-point diffs for rates, zero-baseline handling, and incompatibility warnings.
- **Live pipeline bridge** (`FieldTestController.kt`, `vision/PlayerTracker.kt`, `MainActivity.kt`):
  - Disabled path is a single `@Volatile` null check (`fieldTestRecorder`) — zero extra allocations or timestamps when off.
  - `PlayerTracker` emits compact immutable `FieldTestEvent`s strictly from its owning single-thread `worker` executor into a fixed-capacity `ArrayBlockingQueue(512)` (non-blocking `offer()`; overflow increments `droppedTelemetryEvents` while cumulative `FrameCounters` stay intact).
  - No `Bitmap`, `ImageProxy`, `Candidate` list, landmark array, face data, or `Context` is retained by the engine or `FieldTestStore` (bounded to the 8 most recent summaries in memory).
  - `FieldTestController` drains the queue on the main thread coroutine (~200 ms internal deadline tick, ~1 Hz UI snapshot emission to limit recomposition) and writes JSON **only** on explicit user export via `ACTION_CREATE_DOCUMENT` on `Dispatchers.IO`.

### Races & Lifecycle Handling

- **Old frame arriving after a new run starts**: each frame captures `val recorder = fieldTestRecorder` once; swapping runs creates a new `FieldTestRecorder(newRunId)` and `FieldTestEngine` drops any event with `event.runId != activeRunId`.
- **Warm-up / active / end boundaries**: frames starting before `activeStartMs` and finishing inside `ACTIVE` increment `warmUpInFlightExcluded` and are excluded from active stats. Frames finishing after `activeTargetEndMs` increment `inFlightAtEnd` and are excluded.
- **Stalled camera**: the timer runs independently on the coroutine ticker using `SystemClock.elapsedRealtime()`; completion still fires cleanly and emits `emptyRun = true` with `null` latency/recognition rates.
- **Mode or gallery change during a test**: immediately interrupts with `MODE_CHANGED` or `GALLERY_CHANGED` so runs never mix modes or enrolled outfits.
- **Backgrounding & rotation**: `ON_PAUSE`/`ON_STOP` interrupts with `APP_BACKGROUNDED`. Because `MainActivity` recreates on rotation, `onDispose` interrupts an active run with `CONFIG_CHANGED` (or `ACTIVITY_DESTROYED` on finish), leaving no running timers or references. Recent completed/interrupted reports survive rotation in bounded memory (`FieldTestStore`).
- **Counter resets**: if any cumulative counter decreases between snapshots, `counterResets` increments and the baseline resets without producing negative deltas.

---

## Stage Timing Boundaries (when active)

Measured on the `PlayerTracker` worker using `SystemClock.elapsedRealtimeNanos()` and exported in milliseconds:

| Field | Measured block |
| --- | --- |
| `convertMs` | `image.toBitmap()` YUV-to-Bitmap conversion |
| `rotateMs` | Upright `Bitmap.createBitmap(...)` rotation (`0` when `rotationDegrees == 0`) |
| `inferenceMs` | `engine.detectForVideo(...)`, landmark filtering, and `PoseRoiPlanner.plan(...)` |
| `copyMs` | `framePixels.load(...)` ROI or full-frame pixel copy |
| `matchMs` | `Pose.bands(...)` / `Outfit.read(...)` + `IdentityGate.accept(...)` (matches `PlayerFrame.sampleUs`) |
| `mapMs` | `toViewMatrix` coordinate mapping of observations |

---

## Report Schema v1.0 & Compatibility Rules

Each exported file is one UTF-8 JSON object with:
- `metadata`: `schemaVersion` (`"1.0"`), `runId`, `appVersionName`, `appVersionCode`, `androidApiLevel`, `deviceModel`, `manufacturer`, `isEmulator`, `createdEpochMs`, `thermalApiAvailable`, `targetAnalysisSize`.
- `config`: `mode`, `preset`, `durationMs`, `warmUpMs`, `bucketMs` (`5000`), `expectedIds`, `expectedLabels`, `enrolledOutfitCount`, `manualContext` (`distance`, `lighting`, `visibleBands`).
- `status` (`COMPLETE` | `INTERRUPTED`), `interruptReason` (null iff `COMPLETE`), `analyzerAvailable`, `emptyRun`, `activeDurationMs`, `warmUpDurationMs`, `analyzedFps`, `publishedFps`.
- `counters`: `delivered`, `analyzed`, `published`, `skippedNotReady`, `skippedNonMonotonic`, `skippedThermal`, `skippedFallback`, `skippedInvalidTransform`, `unclassified`, `counterResets`, `droppedTelemetryEvents`, `warmUpInFlightExcluded`, `inFlightAtEnd`.
- `latencyMs` & optional `stageStats` (`DurationStats`: `count`, `meanMs`, `medianMs`, `p95Ms`, `maxMs`, `minMs`, `overflowCount`, `approximate`).
- `gapsOver600Ms`, `maxInterResultGapMs`, `timeToFirstConfirmedMs`, `geometry`, `copyStats`.
- `thermal`: `normalMs`, `moderateMs`, `severeMs`, `criticalMs`, `unavailableMs` (sum equals `activeDurationMs`), `fallbackThrottledMs`, `measuredAvailable`, `transitions`.
- `heap`: managed JVM heap only (`startUsedBytes`, `endUsedBytes`, `peakUsedBytes`, `maxHeapBytes`, `sampleCount`).
- `recognition`: `preset`, `expectedLabels`, frame counts, `unconfirmedDurationMs`, and nullable rates (`null` when `scoredFrames == 0`).
- `buckets`: ordered contiguous 5 s intervals covering `[0, activeDurationMs]`; final bucket has `isPartial = true` when shorter than `bucketMs`.
- `caveats`: explicit list of measurement limitations.

Comparison warns when `mode`, `preset`, `expectedIds`, `durationMs`, `warmUpMs`, `targetAnalysisSize`, observed frame dimensions, `thermal.measuredAvailable`, `analyzerAvailable`, `status`, or `emptyRun` differ.

---

## Privacy Guarantees & Tradeoffs

- **Not collected or stored**: images, video, frame dumps, pose landmarks, outfit histograms, face templates, names, device IDs, location, sensor fingerprints, network telemetry, or background services.
- **Explicit export only**: nothing is written to disk unless the user completes `ACTION_CREATE_DOCUMENT`.
- **Tradeoff**: keeping only per-frame bitmasks and bounded histograms means post-hoc inspection cannot replay exact frames or verify why a specific frame misidentified a band.

---

## What Results Can and Cannot Establish

- **Can establish**: analyzer throughput (`analyzed/published FPS`), processing latency distribution, pixel-copy mix, gaps `> 600 ms`, OS thermal transitions (API 29+), fallback cooldown activity, managed JVM heap trends, and mismatches against operator-declared expectations.
- **Cannot establish**: camera sensor FPS (CameraX `KEEP_ONLY_LATEST` drops frames before `analyze()`), verified ground-truth accuracy, native/MediaPipe memory usage (JVM heap excludes native memory), or thermal behavior on API 26–28 devices.

---

## Physical Phone Test Checklist

Keep the device safe: **stop any run immediately** if it feels hot or thermal status reaches `SEVERE`/`CRITICAL`. Never deliberately heat a phone.

1. **Baseline & Repeat (Standard, 30 s)**: fixed distance (2–4 m), bright indoor light, one visible headband. Run twice back-to-back under matched conditions; compare via CLI.
2. **Competitive Checks (30 s each)**:
   - Headband + matching wrists (`SINGLE_EXPECTED`).
   - Covered headband, both wrists visible (`SINGLE_EXPECTED` with matching wristbands).
   - Covered headband, single wrist only (left, then right).
   - Conflicting head/wrist colors (`NO_CONFIRMATION`).
   - Duplicate color worn by two people (`NO_CONFIRMATION`).
   - Two distinct colors (`TWO_PLAYER`).
3. **Casual Mode (30 s)**: enroll 2 outfits (4 views each), verify `P1`/`P2` labeling, then test re-entry and occlusion.
4. **Empty Scene (30 s)**: point at blank background; verify zero false confirmations and non-null `analyzedEmptySceneFrames`.
5. **Lighting & Distance**: repeat Standard `SINGLE_EXPECTED` in dim indoor light and at 4–6 m.
6. **Rotations**: test 0°, 90°, 180°, 270° starts; confirm rotating mid-run interrupts the run on pause or recreation and retains the prior summary.
7. **Lifecycle & Errors**: background the app mid-run (`APP_BACKGROUNDED`), revoke camera permission (recovery prompt), and switch to **Markers** mid-run (`MODE_CHANGED`).
8. **Export Flow**: export a completed run, cancel an export (results stay visible), and test interrupted-run export (marked `INTERRUPTED`).
9. **Legacy API 26–28 (if device available)**: confirm thermal reports `UNAVAILABLE` (not `NORMAL`), fallback cooldown tracks independently, and app remains usable.
10. **Optional Sustained Run (2 min or 30 min)**: monitor thermal banner and stop early if `SEVERE`/`CRITICAL`.

### Phone Results Log

| Run # | Phone / API | Mode / Preset | Duration | Light / Dist | Analyzed FPS | Mean / p95 ms | Gaps > 600 ms | Full-copy % | Thermal peak | Match / False % | Notes |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| | | | | | | | | | | | |
| | | | | | | | | | | | |
| | | | | | | | | | | | |
| | | | | | | | | | | | |
