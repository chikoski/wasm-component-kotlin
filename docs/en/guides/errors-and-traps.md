# Errors and Traps

> [日本語](../../guides/errors-and-traps.md)

This guide covers the exception types raised during component calls and the resulting state of the session (instance).
Design details are recorded in [ADR-0007](../../adr/0007-canonical-abi-validation.md) (Japanese).

## 1. Exception Categories and Session State

`wasm2kt` distinguishes **guest (component) failures** from **host (Kotlin) argument or state errors**.

| Situation | Exception Thrown | Session (Instance) State |
| :--- | :--- | :--- |
| **WIT `result<T, E>` returning `err`** | No exception (returns `WitResult.Err(error)`; calling `getOrThrow()` throws `WitResultException`) | Remains usable |
| **Host argument or state error**<br>• Passing a closed/moved resource or one from another session ([#76](https://github.com/chikoski/wasm-component-kotlin/issues/76))<br>• String containing unpaired surrogates or invalid `CodePoint`<br>• Required host import missing from `Linker`<br>• Non-existent export name | `IllegalArgumentException` / `IllegalStateException` | Remains usable (fails before entering the component; not poisoned) |
| **Guest trap or Canonical ABI violation**<br>• Core wasm `unreachable`, division by zero, stack overflow, out-of-bounds memory access<br>• Guest returns invalid `char`, discriminant, UTF-8 / UTF-16, or unaligned pointer<br>• Import called during `cabi_realloc` or `post-return` (`may_leave` violation)<br>• Re-entering the same session from inside a host import (`may_enter` violation) | **Chicory**: `ComponentTrapException` (subclass of `IllegalStateException`)<br>**Wasmtime**: `IllegalStateException` | **Unusable (poisoned)**. Subsequent calls also fail; close the session and open a new one |
| **Host import throws an exception while guest is executing** | **Chicory**: The original host exception<br>**Wasmtime**: `IllegalStateException` containing the message | **Unusable (poisoned)**. Close the session and open a new one |

## 2. Handling Traps

Per the Component Model specification, if a trap or uncaught exception occurs during guest execution, the component instance may be in an inconsistent state and becomes **poisoned (unusable)**.

Calling any exported function or `dropResource` on a poisoned session immediately throws. To recover, close the current session and open a new one.

```kotlin
fun runSafely(input: Int): Int? =
    try {
        // Open a fresh session per call with withSession,
        // or close() and reopen when using a long-lived openSession
        withSession(CalculatorComponent) {
            divide(100, input)
        }
    } catch (e: ComponentTrapException) {
        // A trap occurred inside the guest
        null
    }
```

## 3. Subtle Differences Between Chicory and Wasmtime

Under normal usage both backends fail under the same conditions, with two differences ([ADR-0007](../../adr/0007-canonical-abi-validation.md), Japanese):

1. **Exception type**: Chicory throws `wasm2kt.runtime.ComponentTrapException` (subclass of `IllegalStateException`). The Wasmtime bridge crosses the C ABI boundary with string errors, so it throws `IllegalStateException`. Catch `IllegalStateException` to handle both backends uniformly.
2. **Violations detected while lifting return values**: When the guest function body returns normally but lifting the return value encounters an invalid discriminant or malformed string, Chicory poisons the instance per spec, whereas Wasmtime 48 restores `may_enter` before lifting and does not poison it.
