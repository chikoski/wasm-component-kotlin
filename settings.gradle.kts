rootProject.name = "wasm-component-kotlin"

// Code generation (build time)
include(":ast")
include(":generator")
include(":cli")

// Runtimes used by generated bindings
include(":runtime-api")
include(":runtime-canonical")
include(":runtime-aot")
include(":runtime-aot-relaxed-simd")
include(":runtime-wasi")

// Pure-JVM build pipeline (AOT) and Gradle plugin
include(":aot-compiler")
include(":tooling")
include(":gradle-plugin")

// End-to-end tests across the generator, the CLI and the AOT runtime
include(":integration-tests")

// Test-only helpers shared by integration-tests (not published).
include(":test-support")

// Performance measurements (#19); kept out of the default build.
if (providers.gradleProperty("wasm2kt.bench").isPresent) include(":benchmarks")
