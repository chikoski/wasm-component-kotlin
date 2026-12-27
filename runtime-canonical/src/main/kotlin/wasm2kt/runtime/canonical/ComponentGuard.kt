@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import wasm2kt.runtime.ComponentExitException
import wasm2kt.runtime.ComponentTrapException

/** Wraps an error in the host's own values found while running on a guest thread (ADR-0007). */
@InternalWasm2KtApi
class HostValueException(cause: Throwable, val handled: Boolean = false) : RuntimeException(cause)

/**
 * Wraps an exception thrown by a host import during guest execution so [ComponentGuard.guest] can
 * poison the instance and rethrow the original exception type unchanged (ADR-0007).
 */
@InternalWasm2KtApi
class HostImportException(cause: Throwable) : RuntimeException(cause)

/** Records why a component instance is poisoned and whether it came from an intentional exit. */
@InternalWasm2KtApi
class PoisonState(val message: String, val isExit: Boolean)

/**
 * Tracks component instance usability, reentrancy (`may_enter`), leaving (`may_leave`), and trap
 * poisoning per ADR-0007.
 */
@InternalWasm2KtApi
class ComponentGuard {
    @JvmField
    var stateFlags: Int = 0

    @PublishedApi
    internal var poisonState: PoisonState? = null

    var closed: Boolean
        get() = (stateFlags and FLAG_CLOSED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_CLOSED else stateFlags and FLAG_CLOSED.inv()
        }

    var poisoned: PoisonState?
        get() = poisonState
        set(value) {
            poisonState = value
            stateFlags = if (value != null) stateFlags or FLAG_POISONED else stateFlags and FLAG_POISONED.inv()
        }

    var entered: Boolean
        get() = (stateFlags and FLAG_ENTERED) != 0
        set(value) {
            stateFlags = if (value) stateFlags or FLAG_ENTERED else stateFlags and FLAG_ENTERED.inv()
        }

    var mayLeave: Boolean = true

    fun checkUsable() {
        if ((stateFlags and (FLAG_CLOSED or FLAG_POISONED)) != 0) {
            throwUnusable()
        }
    }

    @PublishedApi
    internal fun throwUnusable(): Nothing {
        if ((stateFlags and FLAG_CLOSED) != 0) {
            throw IllegalStateException("Component instance is already closed")
        }
        val state = poisonState
        if (state != null) {
            if (state.isExit) {
                throw ComponentTrapException("Component instance has already exited (${state.message}); open a new session")
            } else {
                throw ComponentTrapException("Component instance is unusable after an earlier trap (${state.message}); open a new session")
            }
        }
        throw ComponentTrapException("Component instance is unusable after an earlier trap; open a new session")
    }

    /** Marks the instance poisoned if not already poisoned; returns true when newly poisoned. */
    fun markPoisoned(message: String, isExit: Boolean = false): Boolean {
        if ((stateFlags and FLAG_POISONED) != 0) return false
        poisonState = PoisonState(message, isExit)
        stateFlags = stateFlags or FLAG_POISONED
        return true
    }

    fun clearEntered() {
        stateFlags = stateFlags and FLAG_ENTERED.inv()
    }

    /** Traps and poisons the instance. */
    inline fun poison(message: String, onPoison: () -> Unit = {}): Nothing {
        if (markPoisoned(message)) onPoison()
        throw ComponentTrapException(message)
    }

    inline fun checkMayLeave(what: String, onPoison: () -> Unit = {}) {
        if (!mayLeave) poison("Cannot leave component instance: $what was called during cabi_realloc or post-return", onPoison)
    }

    inline fun <T> withoutLeaving(block: () -> T): T {
        val previous = mayLeave
        mayLeave = false
        try {
            return block()
        } finally {
            mayLeave = previous
        }
    }

    @PublishedApi
    internal fun startReenterPoison(functionName: String?): Boolean {
        if ((stateFlags and (FLAG_CLOSED or FLAG_POISONED)) != 0) {
            throwUnusable()
        }
        return markPoisoned(reenterMessage(functionName))
    }

    @PublishedApi
    internal fun throwReenter(functionName: String?): Nothing {
        throw ComponentTrapException(reenterMessage(functionName))
    }

    private fun reenterMessage(functionName: String?): String =
        if (functionName != null) {
            "Cannot reenter component instance: '$functionName' was called while another call into it is in progress"
        } else {
            "Cannot reenter component instance: called while another call into it is in progress"
        }

    fun failEnter(functionName: String? = null, onPoison: (() -> Unit)? = null): Nothing {
        if (startReenterPoison(functionName)) {
            onPoison?.invoke()
        }
        throwReenter(functionName)
    }

    /**
     * Guards entry into a component export: verifies the instance is usable, rejects reentrant
     * calls (`may_enter`), and clears [entered] when [block] completes or throws.
     */
    inline fun <T> enter(
        functionName: String,
        onPoison: () -> Unit = {},
        block: () -> T,
    ): T {
        if (stateFlags != 0) {
            if (startReenterPoison(functionName)) onPoison()
            throwReenter(functionName)
        }
        stateFlags = FLAG_ENTERED
        return try {
            block()
        } finally {
            clearEntered()
        }
    }

    /**
     * Wraps a host import invocation so non-trap exceptions thrown by host code preserve their
     * original type when rethrown by [guest] while still poisoning the instance.
     * [VirtualMachineError]s (such as [StackOverflowError]) are not wrapped so [guest] can map
     * them per ADR-0007.
     */
    inline fun <T> hostImport(block: () -> T): T = try {
        block()
    } catch (e: HostValueException) {
        throw e
    } catch (e: HostImportException) {
        throw e
    } catch (e: ComponentTrapException) {
        throw e
    } catch (e: VirtualMachineError) {
        throw e
    } catch (e: Throwable) {
        throw HostImportException(e)
    }

    @PublishedApi
    internal fun classifyAndPoisonGuestFailure(e: Throwable, mappedExternalTrap: Throwable?): Throwable = when (e) {
        is HostValueException -> e.cause!!
        is HostImportException -> {
            val original = e.cause!!
            markPoisoned(original.message ?: original.javaClass.name, original is ComponentExitException)
            original
        }
        else -> {
            val surfaced = mapTrapCold(e, mappedExternalTrap)
            markPoisoned(surfaced.message ?: surfaced.javaClass.name, surfaced is ComponentExitException)
            surfaced
        }
    }

    fun failGuest(e: Throwable, onPoison: (() -> Unit)? = null): Nothing {
        val wasPoisoned = (stateFlags and FLAG_POISONED) != 0
        val surfaced = classifyAndPoisonGuestFailure(e, null)
        if (!wasPoisoned && (stateFlags and FLAG_POISONED) != 0) {
            onPoison?.invoke()
        }
        throw surfaced
    }

    /**
     * Runs guest code (or validates guest-produced values). Anything thrown poisons the instance,
     * mapping core traps, division-by-zero [ArithmeticException], and [StackOverflowError] to
     * [ComponentTrapException] while preserving host import exception types.
     */
    inline fun <T> guest(
        mapExternalTrap: (Throwable) -> Throwable? = { null },
        onPoison: () -> Unit = {},
        block: () -> T,
    ): T = try {
        block()
    } catch (e: Throwable) {
        val wasPoisoned = (stateFlags and FLAG_POISONED) != 0
        val preMapped = if (e is HostValueException || e is HostImportException) null else mapExternalTrap(e)
        val surfaced = classifyAndPoisonGuestFailure(e, preMapped)
        if (!wasPoisoned && (stateFlags and FLAG_POISONED) != 0) {
            onPoison()
        }
        throw surfaced
    }

    @PublishedApi
    internal fun mapTrapCold(e: Throwable, mappedExternalTrap: Throwable?): Throwable =
        findComponentTrapOrNull(e) ?: mappedExternalTrap ?: mapBuiltinTrap(e)

    inline fun mapTrap(e: Throwable, mapExternalTrap: (Throwable) -> Throwable? = { null }): Throwable =
        findComponentTrapOrNull(e) ?: mapExternalTrap(e) ?: mapBuiltinTrap(e)

    @PublishedApi
    internal fun findComponentTrapOrNull(e: Throwable): ComponentTrapException? {
        var c: Throwable? = e
        while (c != null) {
            if (c is ComponentTrapException) return c
            c = c.cause
        }
        return null
    }

    @PublishedApi
    internal fun mapBuiltinTrap(e: Throwable): Throwable = when (e) {
        is ArithmeticException -> ComponentTrapException("wasm trap: ${e.message ?: "integer arithmetic trap"}", e)
        is StackOverflowError -> ComponentTrapException("wasm trap: call stack exhausted", e)
        is WasmCoreException -> ComponentTrapException("wasm trap: uncaught exception", e)
        else -> e
    }

    companion object {
        const val FLAG_ENTERED: Int = 1 shl 0
        const val FLAG_POISONED: Int = 1 shl 1
        const val FLAG_CLOSED: Int = 1 shl 2
    }
}
