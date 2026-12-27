@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WasmCoreExceptionTest {
    private class DummyCoreException : WasmCoreException()

    @Test
    fun `WasmCoreException is stackless and fillInStackTrace returns self`() {
        val ex = DummyCoreException()
        assertEquals(0, ex.stackTrace.size)
        assertSame(ex, ex.fillInStackTrace())
        assertEquals(0, ex.stackTrace.size)
    }

    @Test
    fun `ComponentGuard mapBuiltinTrap converts WasmCoreException into ComponentTrapException and poisons guard`() {
        val guard = ComponentGuard()
        val raw = DummyCoreException()
        val trap = assertThrows<ComponentTrapException> {
            guard.enter("run") {
                guard.guest {
                    throw raw
                }
            }
        }
        assertTrue(trap.message!!.contains("uncaught exception"), "Unexpected trap message: ${trap.message}")
        assertSame(raw, trap.cause)

        val poisoned = assertThrows<ComponentTrapException> {
            guard.enter("run") {}
        }
        assertTrue(poisoned.message!!.contains("unusable after an earlier trap"), "Expected poisoned message, got: ${poisoned.message}")
    }
}
