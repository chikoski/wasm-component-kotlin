# wasm2kt Android Sample

> [日本語](README.ja.md)

Calls build-time-compiled WebAssembly components (`roundtrip`, `counter`) from an Android Activity using the `io.github.wasm2kt` Gradle plugin. This composite build uses the plugin and runtime from this repository with the default `AOT` backend.

## Setup

Point Gradle to your Android SDK using either option:

* Add `sdk.dir=<path to SDK>` to `samples/android/local.properties` (auto-created when opening this directory in Android Studio; default on macOS is `/Users/<username>/Library/Android/sdk`). This file is machine-specific and git-ignored.
* Or set the `ANDROID_HOME` environment variable.

The Gradle daemon launches on JDK 21 via `gradle/gradle-daemon-jvm.properties` (JDK 21 must be installed).

## Running Tests

Run from the repository root:

```bash
./gradlew -p samples/android :app:testDebugUnitTest      # Run on host JVM
./gradlew -p samples/android :app:connectedAndroidTest   # Run on connected device / emulator (ART)
```

## Headless Emulator Verification (Android CLI)

With [Android CLI](https://developer.android.com/tools/agents/android-cli) (`android`), you can run checks on a headless emulator. The CLI handles AVD lifecycle and app launch while Gradle runs the tests.

### 1. Create and Start an Emulator

```bash
android emulator create                         # Create AVD with default medium_phone profile (first time only)
android emulator list                           # Check AVD name
android emulator start --headless medium_phone  # Start headless and wait until ready
adb devices                                     # Ready when emulator-5554 etc. shows as `device`
```

### 2. Instrumented Tests (debug build)

```bash
./gradlew -p samples/android :app:connectedAndroidTest
```

Reports are written to `samples/android/app/build/reports/androidTests/connected/`.

### 3. Run the R8-Shrunk Release Build

```bash
./gradlew -p samples/android :app:assembleRelease
android run samples/android/app/build/outputs/apk/release/app-release.apk   # Install and launch
adb emu screenrecord screenshot ./release.png                                # Capture screenshot
```

Success shows the following 7 lines plus `took N ms` in `release.png` (failures display `Failed: ...`):

```text
math-api.scale(7) = 42
describe-code("ERR", 404) = ERR#404
transform-summary(add-count 5).count = 15
check-even(84) = 42
nested-option(none) is none = true
echo-u64(max) = 18446744073709551615
counter merge(11, 31) = 42
```

### 4. Stop the Emulator

```bash
android emulator stop
```

## Generating Baseline Profiles

The `:baselineprofile` module generates a baseline profile covering app startup and WebAssembly component execution. With `automaticGenerationDuringBuild = true`, running `:app:assembleRelease` while an emulator or device is connected automatically generates and bundles the profile. To generate standalone:

```bash
./gradlew -p samples/android :app:generateBaselineProfile
```

Output is written to `app/src/release/generated/baselineProfiles/`. Pass `-PgenerateBaselineProfileOnBuild=false` when building a release APK without a connected emulator.

## Verification Log

| Date | Environment | Scope | Result |
| :--- | :--- | :--- | :--- |
| 2026-10-31 | Headless emulator (`medium_phone`) | `connectedAndroidTest` (debug) | Passed |
| 2026-10-31 | Headless emulator (`medium_phone`) | Release (R8) launched via `android run` | Passed (`took 2 ms`); fixed top line clipped behind title bar |
| 2026-12-18 | Headless emulator `Medium_Phone_API_36.1` | Baseline profile regeneration on default AOT backend, `connectedAndroidTest`, and R8 release build | Passed |
