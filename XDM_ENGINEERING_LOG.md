# xDM Engineering Log

## 2026-12-21 — Continuation audit and Milestones 1–3 hardening

### Starting state

- Branch: `main`
- HEAD: `c6a997e` (`Merge pull request #3 from Geeko001/fix/jvm-target-17`)
- Remote: `origin` → `https://github.com/Geeko001/XtremeDownloadManager-Xdm-.git`
- Existing unstaged changes: `rust/src/lib.rs`, `rust/Cargo.toml`, `rust/Cargo.lock`, and `app/src/main/java/com/dm/app/DownloadService.kt`.
- Existing untracked file: `XDM_CODEX_HANDOFF.md`.
- The prior asynchronous transfer implementation and Android service/publication edits are present. No changes were staged, committed, pushed, reset, or discarded.
- Toolchain: Rust/Cargo, rustfmt, Java 17, and the `aarch64-linux-android` Rust target are available. Android SDK/NDK variables, standard SDK locations, `adb`, `sdkmanager`, and `ndk-build` were not found. Android compilation and device checks are blocked locally; the repository has an Android APK GitHub Actions workflow.

### Initial implementation map

- `rust/src/lib.rs`: JNI exports, Rust transfer state/checkpoint loading, HTTP probing, byte-range validation, async body reads, worker/chunk scheduling, pause/resume/cancel and host tests.
- `rust/Cargo.toml` / `rust/Cargo.lock`: Rust HTTP/JNI/Tokio dependencies.
- `app/src/main/java/com/dm/app/NativeEngine.kt`: JNI API boundary.
- `app/src/main/java/com/dm/app/DownloadService.kt`: foreground service, native commands, periodic transfer polling, notifications, and MediaStore copy/finalization/retry metadata.
- `app/src/main/java/com/dm/app/MainActivity.kt`: Compose UI and Activity startup recovery trigger.
- `app/src/main/AndroidManifest.xml`, Gradle files, and `.github/workflows/android-apk.yml`: Android configuration and CI APK build.

### Issue: Unknown-length completed transfers were discarded during recovery

**Milestone:** 1

**Severity:** High

**File and function:** `rust/src/lib.rs`, `validate_saved_transfer`

**Problem:** Recovery compared every completed file's physical length to `total`. An unknown-length stream uses `total == 0`, so any nonempty completed file was reset on process restart, even when its persisted EOF and byte count proved completion.

**Root cause:** The known-size integrity check was applied unconditionally to unknown-size streams.

**Impact:** A completed chunked/unknown-length transfer could lose its completed state and payload after restart, blocking publication and causing unnecessary redownload.

**Fix implemented:** Completed known-size records still require exact `file_len == total`. Unknown-size completed records now require persisted EOF and exact `file_len == downloaded`.

**Regression test:** Added `recovery_preserves_completed_unknown_length_stream`.

**Verification:** `cargo check --manifest-path rust/Cargo.toml`, `cargo test --manifest-path rust/Cargo.toml` (18/18), and `cargo fmt --manifest-path rust/Cargo.toml --check` passed after the fix.

**Remaining limitation:** Android process/service recovery and actual publication still need GitHub Actions build plus device testing.

### Android source review findings

- Previous state: publication failures were stored with a retry deadline, but the service idle check stopped when no transfer or command was active. Fix: refresh now keeps the foreground service active while publication is executing or a persisted retry key exists.
- Previous state: add requests spawned an untracked thread, and lifecycle teardown synchronously called native shutdown after executor shutdown. Fix: add, pause, resume, cancel and clear commands use one managed executor; shutdown is queued after accepted commands to avoid blocking the Android lifecycle thread.
- Previous state: completed items could be cancelled or cleared while publication was still active, deleting the only source payload or racing the copy. Fix: completed cancellation is rejected, publication and cancellation share an ID-scoped lock, and Clear refuses to remove completed items until their published marker is saved. Successful clear removes associated publication metadata.
- API compatibility: the configured minSdk is 26, while `MediaStore.Downloads` pending-row APIs are API 29+. Fix: publication is guarded by SDK level; API 29+ sets `RELATIVE_PATH` to Downloads, while API 26–28 use a permission-gated legacy Downloads file path, a temporary copy, size checks, rename, and media scan. The manifest requests `WRITE_EXTERNAL_STORAGE` only through API 28 and Activity requests it on API 23–28.
- Retry lifetime: automatic publication retries now use 30/60/120/240-second backoff and stop after five attempts; a user Resume command clears the per-transfer retry state to request another attempt. This prevents an unrecoverable publication error from keeping a foreground service alive indefinitely. Publication errors are copied to the existing app event error channel.
- Startup threading: native initialization previously scanned/recovered persisted Rust state synchronously from Activity and Service `onCreate()`. Activity startup now initializes on IO; Service queues initialization before transfer commands. A Rust initialization mutex prevents duplicate concurrent recovery scans if both callers race.
- Android source fixes are not compiled or device-tested. Thread ordering, MediaStore behavior, pre-29 permission behavior, service recreation, and retry durability remain unverified on Android.

### Issue: Foreground service abandoned pending publication retries

**Milestone:** 2 / 3

**Severity:** High

**File and function:** `app/src/main/java/com/dm/app/DownloadService.kt`, `refresh`, `publish`

**Problem:** The service stopped when no transfer or command was active, even when a publication failure had a saved retry deadline.

**Root cause:** The idle condition ignored the publication executor and persisted retry keys.

**Impact:** A failed completed-file copy could remain unpublished indefinitely after the service exited.

**Fix implemented:** Refresh keeps the service active while publication is running or has a retry deadline. Retry delays back off and stop after five automatic attempts; a later Resume action requests another attempt.

**Regression test:** No Android service test could run because the Android SDK is missing.

**Verification:** Source review only; the attempted Gradle compile stopped before Kotlin compilation due to missing SDK location.

**Remaining limitation:** Retry durability, timeout behavior, and service recreation require Android build/device verification.

### Issue: Publication and transfer controls could race or use unsupported APIs

**Milestone:** 2 / 3

**Severity:** High

**File and function:** `DownloadService.kt`, `cancelTransfer`, `clearFinishedSafely`, `publishCompleted`, `publishLegacy`; `AndroidManifest.xml`

**Problem:** Cancel/clear could remove a completed source during publication, and the implementation used API 29 `MediaStore.Downloads` calls even though minSdk is 26.

**Root cause:** Publication and transfer controls had no shared per-transfer serialization; no pre-29 publication implementation existed.

**Impact:** A file could be lost mid-copy or publication could fail to load/run on Android 8/9.

**Fix implemented:** Publication and cancel share an ID lock; completed transfers cannot be cancelled; Clear waits until a completed item is marked published. API 29+ uses pending MediaStore files in Downloads. API 26–28 use permission-gated temporary files, verified copy, rename, and media scan.

**Regression test:** No Android provider or filesystem instrumentation test could run locally.

**Verification:** Manifest/source inspection; Gradle compile blocked before Kotlin compilation by absent SDK.

**Remaining limitation:** Both API paths, collision/recovery behavior, permission denial, and scanner visibility need device tests.

### Issue: Native recovery initialization ran on the main thread and could race

**Milestone:** 2

**Severity:** Medium

**File and function:** `MainActivity.onCreate`, `DownloadService.onCreate`, JNI `NativeEngine_init`

**Problem:** Startup synchronously scanned and recovered all Rust state from Activity/Service lifecycle callbacks; Activity and Service could initialize at the same time.

**Root cause:** Both Android entry points called a synchronous JNI initializer without serialized ownership.

**Impact:** Startup could block UI/service lifecycle work and concurrent initialization could scan/load records twice.

**Fix implemented:** Activity initialization runs on IO. Service initialization is queued before service commands. Rust serializes initialization using a static mutex.

**Regression test:** No Android startup instrumentation test could run. Host Rust compilation validates the mutex code, but no test invokes it through JNI.

**Verification:** `cargo check` and Rust test suite pass; Android build blocked before Kotlin compilation.

**Remaining limitation:** Startup behavior under process death and simultaneous Activity/service creation requires Android testing.

### Milestone 1 resource metadata

- `ProbeInfo` now carries the remote `Content-Type` from the verified ranged GET response, falling back to HEAD metadata when needed, and the JNI probe JSON exposes it. The existing HEAD-fallback/ranged-probe test now asserts this field.
- This is host-tested as part of the Rust suite; the current Compose probe summary still does not display content type, which is left to the URL-intake milestone.

### Android execution model decision

- Official Android documentation identifies user-initiated data transfer jobs as intended for long user-started transfers (API 34+) and requires a `JobService`, notification, and scheduling while the app is visible or otherwise eligible. The current `dataSync` foreground service remains in place to avoid adding a second execution architecture before current service behavior is built/tested.
- Target API 35 `dataSync` services have a cumulative six-hour limit in 24 hours; the existing `onTimeout` path must be exercised on Android 15. References: <https://developer.android.com/develop/background-work/background-tasks/uidt> and <https://developer.android.com/develop/background-work/services/fgs/timeout>.

### Commands and results

- `cargo fmt --manifest-path rust/Cargo.toml` — passed; formatted Rust changes.
- `cargo check --manifest-path rust/Cargo.toml` — passed after the Rust recovery fix.
- `cargo test --manifest-path rust/Cargo.toml` — **18 passed, 0 failed** after the recovery fix.
- `cargo fmt --manifest-path rust/Cargo.toml --check` — passed after formatting.
- `git diff --check` — passed in the final verification pass after Kotlin and documentation changes.
- Android SDK/NDK native build and APK generation — not run; SDK/NDK are not installed in the current environment.
- `.\gradlew.bat :app:compileDebugKotlin` — attempted using the repository-local Gradle cache; failed during task dependency setup because Android SDK location is unavailable (`ANDROID_HOME` unset and no `local.properties`). No Kotlin compiler task ran.
- `rustup target list --installed` — `aarch64-linux-android` and `x86_64-pc-windows-msvc` are installed; Android native linking still cannot run without the NDK toolchain.

### Deferred / blocked

- Build and package ARM64 native library and APK in GitHub Actions; inspect the actual CI result before claiming Android compilation.
- Test service lifecycle, notification and MediaStore behavior on a device/emulator.
- Add Android-level tests for retry idempotency, interrupted publication, cancellation/publication ordering, legacy permission and service teardown.
- Verify the API 26–28 legacy path and API 29+ MediaStore path against real Android providers; the current environment cannot execute either path.
- Kotlin-owned persistent queue/history and global scheduler remain Milestone 4 and are out of scope here.
