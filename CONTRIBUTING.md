# Contributing to `wasm2kt`

> [日本語](CONTRIBUTING.ja.md)

This document summarizes the development environment, build and test commands, and implementation invariants for `wasm2kt`.
External pull requests are not accepted; this file is maintained as a development note for collaborators.
For current project status and priorities see [docs/STATUS.md](docs/STATUS.md) (Japanese), for design rationale see [docs/adr/](docs/adr/README.md) (Japanese), and for the overall structure see [docs/en/explanation/architecture.md](docs/en/explanation/architecture.md).

## 1. Required Tools

* JDK 21: The Gradle daemon launches on JDK 21 via `gradle/gradle-daemon-jvm.properties`. If Gradle cannot locate JDK 21, add `org.gradle.java.installations.paths=<path to JDK 21>` to `~/.gradle/gradle.properties`.
* **Rust toolchain (`1.97.0`)**: Pinned to the same version in `rust-bridge/rust-toolchain.toml` and `decomposer/rust-toolchain.toml`.
* **`wasm-tools` (`1.258.0`)**: Required to run `integration-tests` (searched in `WASM_TOOLS_BIN`, `~/.cargo/bin`, or `PATH`).
  ```bash
  cargo install wasm-tools --version 1.258.0 --locked
  ```
* Android SDK

`./gradlew check` (which includes `gradle-plugin`'s `functionalTest`) and building `samples/android` require Android SDK Platform 35 and the `ANDROID_HOME` environment variable. Building `samples/android` standalone also supports `sdk.dir` in `local.properties`.

## 2. Common Commands

```bash
# Build the generic Rust Wasmtime bridge (required before integration-tests)
cargo build --release --manifest-path rust-bridge/Cargo.toml

# Run tests
./gradlew test                                  # Unit tests across all modules + integration-tests
./gradlew check -x :integration-tests:test      # All checks except integration-tests (includes animalsniffer and functionalTest)
./gradlew :integration-tests:prTest             # Default PR integration suite (full AOT + Chicory async/fromDirectory)
./gradlew :integration-tests:chicorySyncTest    # Chicory sync suite (ChicoryDifferential and Conformance sync)
./gradlew :runtime-aot:test                     # AOT runtime unit tests
./gradlew :runtime-chicory:test                 # Chicory backend unit tests
./gradlew :integration-tests:typedBridgeTest    # Differential tests using the typed bridge (builds via cargo, runs in separate JVM)

# Test and build the Android sample
./gradlew -p samples/android :app:testDebugUnitTest :app:assembleRelease
# See samples/android/README.md for running connectedAndroidTest on an emulator (ART)

# After modifying decomposer (run both and commit the outputs)
decomposer/build-wasm.sh                        # Rebuilds dist/wasm2kt-decompose.wasm (reproducible build)
decomposer/regenerate-fixtures.sh               # Regenerates decomposed test fixtures for runtime-chicory

# Rust checks
cargo clippy --manifest-path rust-bridge/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path rust-bridge/Cargo.toml
cargo clippy --manifest-path decomposer/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path decomposer/Cargo.toml

# Differential mutation testing with cargo-mutants
# If there are new files, mark them intent-to-add with `git add -N` first
mkdir -p .tmp
git diff --no-ext-diff --no-color --relative=rust-bridge "$(git merge-base origin/main HEAD)" > .tmp/mutants-rust-bridge.diff
cargo mutants --manifest-path rust-bridge/Cargo.toml --workspace --in-diff .tmp/mutants-rust-bridge.diff -o .tmp/mutants-rust-bridge
git diff --no-ext-diff --no-color --relative=decomposer "$(git merge-base origin/main HEAD)" > .tmp/mutants-decomposer.diff
WASM2KT_FIXTURES="$(pwd)/fixtures" cargo mutants --manifest-path decomposer/Cargo.toml --in-diff .tmp/mutants-decomposer.diff -o .tmp/mutants-decomposer

# Benchmarks (see docs/en/explanation/performance.md)
./gradlew -Pwasm2kt.bench :benchmarks:bench
./gradlew -Pwasm2kt.bench :benchmarks:benchTyped

# Experimental Pitest run for Kotlin modules (#167 Phase 1)
./gradlew :runtime-api:pitest
```

Both `rust-bridge` and `decomposer` include a `.cargo/mutants.toml` that excludes FFI/JNI entrypoints and `main` functions while checking boundary-condition test strength on changed lines. If `cargo-mutants` is not installed, differential mutation testing is skipped and normal verification proceeds. There is no fixed mutation score gate; surviving mutants are used during code review to decide where tests should be strengthened.

On the Kotlin side, Pitest is piloted on the pure synchronous classes in `:runtime-api`. Running `./gradlew :runtime-api:pitest` writes HTML and XML reports to `runtime-api/build/reports/pitest/`. It is not wired into `:runtime-api:check` and has no score threshold gate. Measurements and equivalent-mutant analysis are recorded in [docs/notes/kotlin-pitest-phase1-evaluation.md](docs/notes/kotlin-pitest-phase1-evaluation.md) (Japanese).

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) consists of 5 jobs: `jvm`, `decomposer`, `native`, `android`, and `emulator`. The `decomposer` job fails if the bundled `dist/wasm2kt-decompose.wasm` or decomposed test fixtures are stale.

### Chicory Suite Split in CI and Handling Weekly Failures

In the `native` job, every PR runs `:integration-tests:prTest` and `:integration-tests:typedBridgeTest`. `prTest` covers the full AOT backend suite plus minimal checks for `Chicory` async execution and `ChicoryComponent.fromDirectory`. Meanwhile, `ChicoryDifferentialTest`, `ChicoryDifferentialJniTest`, and the `values` and `resources` suites of `ConformanceTest` are split into `:integration-tests:chicorySyncTest`. These run only on PRs touching paths such as `runtime-chicory/`, `runtime-canonical/`, `decomposer/`, and `integration-tests/`, as well as on every push to `main` and on the weekly schedule.

If `chicorySyncTest` fails on a weekly scheduled run, inspect the diff of recent PRs merged to `main` to isolate whether the regression came from `runtime-canonical`, `decomposer`, `runtime-wasmtime`, or an update to the official conformance suite. Reproduce locally by building the generic bridge and running `./gradlew :integration-tests:chicorySyncTest`. Fix the root cause with a dedicated patch or revert PR; never relax `test` or `prTest` to work around a failure.

## 3. Invariants (Design and Implementation Rules)

* **Maintain JVM 17 and Android API 26 compatibility**: Do not introduce APIs newer than JVM 17 or `java.lang.foreign` into `runtime-api`, `runtime-canonical`, `runtime-aot`, `runtime-chicory`, or `runtime-wasi`. Do not use APIs absent from Android API 26 (checked by `animalsnifferMain` during `./gradlew check`).
* **`plan.json` versioning**: When changing the `plan.json` schema, bump `PLAN_VERSION` in `decomposer/src/main.rs` and `PlanSchema.SUPPORTED_VERSION` in `:runtime-canonical` together, then run `decomposer/build-wasm.sh` and `decomposer/regenerate-fixtures.sh`. `ComponentPlan.SUPPORTED_VERSION` and `BuildPlan.SUPPORTED_VERSION` delegate to `PlanSchema.SUPPORTED_VERSION`.
* **Pinned Wasmtime LTS**: Keep `wasmtime-environ` in `decomposer` and `wasmtime` in `rust-bridge` pinned to the exact same LTS patch release (currently `=48.0.12`; [ADR-0010](docs/adr/0010-wasmtime-lts.md), Japanese).
* **Gradle plugin classloader isolation**: In `gradle-plugin`, do not reference `tooling` classes or Kotlin Gradle Plugin types directly at configuration time ([ADR-0004](docs/adr/0004-isolated-tooling-classloader.md), Japanese).
* **Consistency across backends**:
  * Keep the binary value format (`WitWriter` / `WitReader`), function name resolution, and host import keys aligned across `AOT`, `CHICORY`, and `Wasmtime` ([ADR-0011](docs/adr/0011-qualified-interface-keys.md), [ADR-0015](docs/adr/0015-binary-value-boundary.md), Japanese). After changing Chicory behavior, run `chicorySyncTest` and `prTest`. For synchronous components on the default `AOT` backend ([ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md), Japanese), exports and world-local host imports use `DirectCanonicalAbi` with static direct binding; only external library interfaces mapped with `with` go through `AotMappedImportBridge` to `Linker`. Async components use `AotComponentBackend` and the shared `AsyncAbi` in `:runtime-canonical`. Every path preserves the key rules from ADR-0011, trap and poison semantics from ADR-0007, and resource lifetime rules from ADR-0008.
  * Both the generic bridge and typed bridges expose the same C ABI / JNI surface via `export_bridge!` in `rust-bridge/core`. Run `typedBridgeTest` after modifying `core` or `TypedBridge.kt` ([ADR-0016](docs/adr/0016-typed-bridge-from-wit-json.md), Japanese).
  * Canonical ABI validation follows `trap_if` in the spec. Guest-caused violations throw `ComponentTrapException` (and poison the instance). Host argument errors throw `IllegalArgumentException` / `IllegalStateException` (without poisoning). Wrap guest execution in `guest { }` ([ADR-0007](docs/adr/0007-canonical-abi-validation.md), Japanese).
  * Async and WASI 0.3 are supported on the default `AOT` backend and opt-out `CHICORY` backend, while the Wasmtime backend is maintained as the reference implementation for synchronous features ([ADR-0005](docs/adr/0005-async-and-wasi03-chicory-only.md), [ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md) Phase 3, [ADR-0024](docs/adr/0024-default-backend-and-chicory-role.md), Japanese).

## 4. Commits, PRs, and Documentation Updates

* Write commit messages using Conventional Commits (`feat(scope): ...`, `fix(scope): ...`, add `!` for breaking changes) and explain context and reasoning in the body.
* Track work with GitHub Issues (priority labels `P0` / `P1` / `P2`, area labels `area:*`). Reference related issues with `#number` in commits and PRs.
* Update [docs/STATUS.md](docs/STATUS.md) (Japanese) when project status changes, [CHANGELOG.md](CHANGELOG.md) for breaking or major changes, and add a new ADR under [docs/adr/](docs/adr/README.md) (Japanese) for significant design decisions.

Use [.github/pull_request_template.md](.github/pull_request_template.md) when opening PRs. Verify related issue numbers and documentation updates against the template checklist, and run the tests corresponding to your changes.
