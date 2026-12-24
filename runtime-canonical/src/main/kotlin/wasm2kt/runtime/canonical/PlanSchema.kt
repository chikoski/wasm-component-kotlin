package wasm2kt.runtime.canonical

/**
 * Shared `plan.json` schema constants used across `:runtime-canonical` and `:tooling`.
 */
@InternalWasm2KtApi
object PlanSchema {
    /** Supported `plan.json` schema version matching `decomposer/src/main.rs` `PLAN_VERSION`. */
    const val SUPPORTED_VERSION = 6
}
