# Contributing to `wasm2kt`

> [日本語](CONTRIBUTING.ja.md)

This document summarizes the development environment, build and test commands, and implementation invariants for `wasm2kt`.
External pull requests are not accepted; this file is maintained as a development note for collaborators.
For current project status and priorities see [docs/STATUS.md](docs/STATUS.md) (Japanese), for design rationale see [docs/adr/](docs/adr/README.md) (Japanese), and for the overall structure see [docs/en/explanation/architecture.md](docs/en/explanation/architecture.md).

## 1. Required Tools

* JDK 21: The Gradle daemon launches on JDK 21 via `gradle/gradle-daemon-jvm.properties`. If Gradle cannot locate JDK 21, add `org.gradle.java.installations.paths=<path to JDK 21>` to `~/.gradle/gradle.properties`.
* Rust toolchain (`1.97.0`): Pinned in `decomposer/rust-toolchain.toml` and `oracle/rust-toolchain.toml`. Needed only when updating `decomposer/`, `oracle/`, or `fixtures/`.
* `wasm-tools` (`1.258.0`): Required to run `integration-tests` (searched in `WASM_TOOLS_BIN`, `~/.cargo/bin`, or `PATH`).
  ```bash
  cargo install wasm-tools --version 1.258.0 --locked
  ```
* Android SDK

`./gradlew check` (which includes `gradle-plugin`'s `functionalTest`) and building `samples/android` require Android SDK Platform 35 and the `ANDROID_HOME` environment variable. Building `samples/android` standalone also supports `sdk.dir` in `local.properties`.

## 2. Common Commands

```bash
# Run tests
./gradlew test                                  # Unit tests across all modules + integration-tests
./gradlew check -x :integration-tests:test      # All checks except integration-tests (includes animalsniffer and functionalTest)
./gradlew :integration-tests:prTest             # Full AOT integration suite, recorded Wasmtime oracle comparison, and conformance
./gradlew :runtime-aot:test                     # AOT runtime unit tests
./gradlew :integration-tests:test --tests 'wasm2kt.RecordedWasmtimeOracleTest'

# Test and build the Android sample
./gradlew -p samples/android :app:testDebugUnitTest :app:assembleRelease
# See samples/android/README.md for running connectedAndroidTest on an emulator (ART)

# After modifying decomposer (run both and commit the outputs)
decomposer/build-wasm.sh                        # Rebuilds self-hosted dist/ artifacts (reproducible build)
decomposer/regenerate-fixtures.sh               # Regenerates decomposed test fixtures under fixtures/decomposed/

# Rust checks
cargo clippy --manifest-path decomposer/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path decomposer/Cargo.toml
cargo clippy --manifest-path oracle/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path oracle/Cargo.toml
cargo run --locked --manifest-path oracle/Cargo.toml  # Regenerate oracle/golden/*.json when scenarios/fixtures/Wasmtime change

# Benchmarks (see docs/en/explanation/performance.md)
./gradlew -Pwasm2kt.bench :benchmarks:bench

# Experimental Pitest run for Kotlin modules (#167 Phase 1)
./gradlew :runtime-api:pitest
```

`decomposer` includes a `.cargo/mutants.toml` for differential mutation testing with `cargo-mutants`. If `cargo-mutants` is not installed, differential mutation testing is skipped and normal verification proceeds.

On the Kotlin side, Pitest is piloted on the pure synchronous classes in `:runtime-api`. Running `./gradlew :runtime-api:pitest` writes HTML and XML reports to `runtime-api/build/reports/pitest/`. It is not wired into `:runtime-api:check` and has no score threshold gate. Measurements and equivalent-mutant analysis are recorded in [docs/notes/kotlin-pitest-phase1-evaluation.md](docs/notes/kotlin-pitest-phase1-evaluation.md) (Japanese).

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) consists of 6 jobs: `jvm`, `decomposer`, `oracle`, `native`, `android`, and `emulator`. The `decomposer` job fails if `decomposer/dist/` (`plan.json`, `wit.json`, `core0.wasm`, `THIRD_PARTY_LICENSES.txt`) or decomposed test fixtures are stale, and checks that `decomposer/dist/plan.json` has zero imports. The `oracle` job re-runs the Rust oracle on PRs touching `oracle/` or `fixtures/` (and on scheduled runs) and verifies zero diff on `oracle/golden/`.

## 3. Invariants (Design and Implementation Rules)

* Maintain JVM 17 and Android API compatibility: Do not introduce APIs newer than JVM 17 or `java.lang.foreign` into `runtime-api`, `runtime-canonical`, `runtime-aot`, `runtime-aot-relaxed-simd`, or `runtime-wasi`. Base runtime modules (`runtime-api`, `runtime-canonical`, `runtime-aot`, `runtime-wasi`) must remain Android API 26 compatible, while `runtime-aot-relaxed-simd` is checked against classifier-free Android API 33 signatures for `Math.fma` ([ADR-0028](docs/adr/0028-relaxed-simd-android-api-33-requirement.md), Japanese). Both are enforced by `animalsnifferMain` during `./gradlew check`.
* `plan.json` versioning: When changing the `plan.json` schema, bump `PLAN_VERSION` in `decomposer/src/main.rs` and `PlanSchema.SUPPORTED_VERSION` in `:runtime-canonical` together, then run `decomposer/build-wasm.sh` and `decomposer/regenerate-fixtures.sh`. `BuildPlan.SUPPORTED_VERSION` delegates to `PlanSchema.SUPPORTED_VERSION`.
* Pinned Wasmtime LTS: Keep `wasmtime-environ` in `decomposer` and `wasmtime` in `oracle` pinned to the exact same LTS patch release (currently `=48.0.12`; [ADR-0010](docs/adr/0010-wasmtime-lts.md), [ADR-0027](docs/adr/0027-aot-only-recorded-oracle-and-self-hosted-decomposer.md), Japanese).
* Recorded oracle change control: Never hand-edit `oracle/golden/**`. Regenerate it strictly by running the Rust oracle binary when scenarios, fixtures, or Wasmtime LTS change. The oracle engine enables `Config::relaxed_simd_deterministic(true)`; because Wasmtime's deterministic profile uses double-rounded `a * b + c` for `relaxed_madd`/`relaxed_nmadd` whereas the AOT runtime uses single-rounding `Math.fma` (ADR-0028), any Relaxed SIMD oracle scenario must use inputs where fused and unfused rounding agree.
* Gradle plugin classloader isolation: In `gradle-plugin`, do not reference `tooling` classes or Kotlin Gradle Plugin types directly at configuration time ([ADR-0004](docs/adr/0004-isolated-tooling-classloader.md), Japanese).
* AOT-only runtime consistency: For synchronous components on the AOT backend ([ADR-0023](docs/adr/0023-custom-wasm-compiler-and-static-jvm-backend.md), Japanese), exports and world-local host imports use `DirectCanonicalAbi` with static direct binding; only external library interfaces mapped with `with` go through `AotMappedImportBridge` to `Linker`. Async components and WASI 0.3 use `AotComponentBackend` and the shared `AsyncAbi` in `:runtime-canonical`. Every path preserves the key rules from ADR-0011, trap and poison semantics from ADR-0007, and resource lifetime rules from ADR-0008.
* Canonical ABI validation follows `trap_if` in the spec. Guest-caused violations throw `ComponentTrapException` (and poison the instance). Host argument errors throw `IllegalArgumentException` / `IllegalStateException` (without poisoning). Wrap guest execution in `guest { }` ([ADR-0007](docs/adr/0007-canonical-abi-validation.md), Japanese).

## 4. Commits, PRs, and Documentation Updates

* Write commit messages using Conventional Commits (`feat(scope): ...`, `fix(scope): ...`, add `!` for breaking changes) and explain context and reasoning in the body.
* Track work with GitHub Issues (priority labels `P0` / `P1` / `P2`, area labels `area:*`). Reference related issues with `#number` in commits and PRs.
* Update [docs/STATUS.md](docs/STATUS.md) (Japanese) when project status changes, [CHANGELOG.md](CHANGELOG.md) for breaking or major changes, and add a new ADR under [docs/adr/](docs/adr/README.md) (Japanese) for significant design decisions.

Use [.github/pull_request_template.md](.github/pull_request_template.md) when opening PRs. Verify related issue numbers and documentation updates against the template checklist, and run the tests corresponding to your changes.
