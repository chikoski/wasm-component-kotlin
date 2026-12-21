# Android WASI 0.3 Filesystem Verification App

> [日本語](README.ja.md)

`samples/android-wasi-fs` is a composite-build sample verifying `wasi:filesystem@0.3.0` host integration on Android devices and emulators. Using the default `AOT` backend with `addWasiDependency`, it exercises custom `Descriptor` implementations inside the app.

## Verification Areas

This app exposes 3 categories of Android storage as preopened WASI mounts:

* App-private and MediaStore direct filesystem paths
* URI- and provider-backed custom `Descriptor`s
* App-bundled resources and virtual filesystems

Direct filesystem mounts wrap internal storage (`filesDir`, `cacheDir`, `noBackupFilesDir`, `codeCacheDir`), external storage (`getExternalFilesDir`, `externalCacheDir`, `externalMediaDirs`, `nativeLibraryDir`), and direct MediaStore paths using `WasiPathDescriptor`.

URI/provider mounts wrap Photo Picker, Storage Access Framework documents and directory trees, `MediaStore` collections, and a test `FileProvider` with custom `Descriptor`s. Bundled/virtual mounts cover uncompressed and compressed `AssetManager` assets, `res/raw`, ZIP archives, and an in-memory virtual filesystem.

## Building the WASI Guest Component

The probe guest lives in a Rust crate under `guest/`, generating bindings from `runtime-wasi/wit` via `wit-bindgen` and outputting `app/src/main/wasm/wasi-fs-probe.wasm`.

```bash
samples/android-wasi-fs/build-wasm.sh
```

Re-run this script after modifying guest source files or `guest/wit/world.wit`.

## Running Builds and Automated Tests

From the repository root:

```bash
./gradlew -p samples/android-wasi-fs :app:testDebugUnitTest :app:assembleRelease :app:assembleDebugAndroidTest
./gradlew -p samples/android-wasi-fs :app:connectedAndroidTest
```

Host JVM unit tests verify boundary conditions and error-code mapping across in-memory, ZIP archive, URI collection, SAF document tree, and MediaStore collection `Descriptor`s, and run the AOT-compiled guest on Host JVM to verify `wasi03Imports` composition with the generated `imports` `base` overload.

`connectedAndroidTest` checks deterministic non-interactive flows on ART (API 34 emulator): omitting unpermitted mounts in pre-gated mode, mapping to `ErrorCode.Access` and `ErrorCode.NotPermitted` in forced-mount mode, seeking differences between uncompressed and compressed assets, intent permission flags on self-issued `FileProvider` URIs, and `IS_PENDING` write/commit to `MediaStore.Downloads`. Because Android allows an app to access its own `FileProvider` UID, testing OS-level cross-app URI permission revocation requires a URI shared from a separate app.

## Manual Verification Checklist for System-UI Flows

Because system pickers and runtime permission dialogs require interactive UI, verify these flows on-device or on an emulator:

* Granting, denying, and Android 14 partial-access transitions for runtime media permissions
* Single selection, multi-selection, and cancellation in Photo Picker
* Reading, creating, and cancelling SAF documents
* Selecting a SAF directory tree, creating/renaming/deleting files, and revoking persisted permissions
* Receiving and revoking temporary permissions on a self-issued `FileProvider` intent

Start by tapping `Run Probe Suite` in pre-gated mode and confirming unpermitted areas such as `MediaStore` image collections are absent from mounts. Switch to forced-mount mode and re-run to confirm `ErrorCode.Access` is reported cleanly without crashing or trapping.

Next tap `Request Media Perm`; on Android 14+, choose limited access and allow a subset of photos. Re-run to confirm only the selected photos appear under `/mediastore/images`, then expand or grant full access in app info or the dialog and confirm the listing grows.

Walk through `Photo Picker (1)`, `Photo Picker (Multi)`, `SAF OpenDoc`, `SAF CreateDoc`, and `SAF Tree` in order. Verify cancelling preserves existing state and updates the status message. After picking a directory tree, run `Run Probe Suite` to confirm create/rename/delete succeed, then tap `Revoke SAF Tree` and re-run in forced-mount mode to confirm `ErrorCode.NotPermitted`.

Tap `Self FileProvider` to deliver an intent with `FLAG_GRANT_WRITE_URI_PERMISSION` to the app itself. Verify write denial on read-only URIs and read/write success on writable URIs via `Run Probe Suite`, then confirm `Revoke FileProvider` and `Reset All` restore initial state.
