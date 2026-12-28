@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.HostFunction as WitHostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.AbiContext
import wasm2kt.runtime.canonical.AsyncTrampolineSpec
import wasm2kt.runtime.canonical.CanonicalAbi
import wasm2kt.runtime.canonical.CanonicalMemory
import wasm2kt.runtime.canonical.ComponentGuard
import wasm2kt.runtime.canonical.DirectCanonicalAbi
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.Lifter
import wasm2kt.runtime.canonical.Lowerer
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.WitType
import java.io.ByteArrayOutputStream
import java.lang.reflect.Modifier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuntimeAotTest {
    private fun packSegments(vararg segments: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        writeIntLE(segments.size)
        for (s in segments) {
            writeIntLE(s.size)
            out.write(s)
        }
        return out.toByteArray()
    }

    @Test
    fun `LinearMemory is final, performs little-endian loads and stores with sign extension and NaN preservation`() {
        assertTrue(Modifier.isFinal(LinearMemory::class.java.modifiers))
        val mem = LinearMemory(1, 2)

        mem.storeI32(0, 4, 0x1234_5678)
        assertEquals(0x1234_5678, mem.loadI32(0, 4))
        assertEquals(0x78.toByte(), mem.readByte(4))
        assertEquals(0x56.toByte(), mem.readByte(5))
        assertEquals(0x34.toByte(), mem.readByte(6))
        assertEquals(0x12.toByte(), mem.readByte(7))

        mem.storeI32_8(16, 0, 0x80)
        assertEquals(-128, mem.loadI32_8s(16))
        assertEquals(0x80, mem.loadI32_8u(16))
        assertEquals(-128L, mem.loadI64_8s(16))
        assertEquals(0x80L, mem.loadI64_8u(16))

        mem.storeI32_16(20, 0, 0x8001)
        assertEquals(-32767, mem.loadI32_16s(20))
        assertEquals(0x8001, mem.loadI32_16u(20))
        assertEquals(-32767L, mem.loadI64_16s(20))
        assertEquals(0x8001L, mem.loadI64_16u(20))

        mem.storeI64(32, 0, 0x8000_0000_0000_0001uL.toLong())
        assertEquals(0x8000_0000_0000_0001uL.toLong(), mem.loadI64(32))
        assertEquals(1, mem.loadI32(32))
        assertEquals(1L, mem.loadI64_32s(32))
        mem.storeI32(40, 0, -1)
        assertEquals(-1L, mem.loadI64_32s(40))
        assertEquals(0xFFFF_FFFFL, mem.loadI64_32u(40))

        // NaN payload preservation
        val f32NaNBits = 0x7fc0_1234
        val f32NaN = java.lang.Float.intBitsToFloat(f32NaNBits)
        mem.storeF32(48, 0, f32NaN)
        assertEquals(f32NaNBits, mem.loadI32(48))
        assertEquals(f32NaNBits, java.lang.Float.floatToRawIntBits(mem.loadF32(48)))

        val f64NaNBits = 0x7ff8_1234_5678_9ABCL
        val f64NaN = java.lang.Double.longBitsToDouble(f64NaNBits)
        mem.storeF64(56, 0, f64NaN)
        assertEquals(f64NaNBits, mem.loadI64(56))
        assertEquals(f64NaNBits, java.lang.Double.doubleToRawLongBits(mem.loadF64(56)))
    }

    @Test
    fun `LinearMemory enforces unsigned 64-bit effective address bounds and non-trapping grow`() {
        val mem = LinearMemory(1, 2)
        // Unsigned addr + offset must NOT wrap around 32-bit int!
        assertThrows<ComponentTrapException> { mem.loadI32(0xFFFF_FFF0.toInt(), 0x20) }
        assertThrows<ComponentTrapException> { mem.loadI32(0x8000_0000.toInt(), 0) }
        assertThrows<ComponentTrapException> { mem.loadI32(LinearMemory.PAGE_SIZE - 3, 0) }
        assertThrows<ComponentTrapException> { mem.storeI64(LinearMemory.PAGE_SIZE - 7, 0, 1L) }

        // Boundary access succeeds
        mem.storeI32(LinearMemory.PAGE_SIZE - 4, 0, 0xCAFE_BABE.toInt())
        assertEquals(0xCAFE_BABE.toInt(), mem.loadI32(LinearMemory.PAGE_SIZE - 4, 0))

        // grow within maxPages succeeds and preserves existing data
        assertEquals(1, mem.grow(0))
        assertEquals(1, mem.grow(1))
        assertEquals(2, mem.pages())
        assertEquals(0xCAFE_BABE.toInt(), mem.loadI32(LinearMemory.PAGE_SIZE - 4, 0))
        assertEquals(0, mem.loadI32(LinearMemory.PAGE_SIZE, 0))

        // grow beyond maxPages or MAX_PAGES returns -1 without trapping
        assertEquals(-1, mem.grow(1))
        assertEquals(-1, mem.grow(-1)) // unsigned 0xFFFF_FFFFL
        assertEquals(2, mem.pages())

        // Unbounded memory is capped at MAX_PAGES (32767)
        val capped = LinearMemory(0, 65536)
        assertEquals(LinearMemory.MAX_PAGES, capped.maxPages)
        assertEquals(-1, capped.grow(LinearMemory.MAX_PAGES + 1))
    }

    @Test
    fun `LinearMemory supports copy, fill, init, dataDrop, and packed resource initialization`() {
        val seg0 = byteArrayOf(1, 2, 3, 4, 5)
        val seg1 = "hello-aot".encodeToByteArray()
        val packed = packSegments(seg0, seg1)
        val decoded = LinearMemory.decodeDataSegments(packed)
        val mem = LinearMemory(1, 1, decoded)

        mem.initActiveSegment(0, 100)
        assertArrayEquals(seg0, mem.readBytes(100, 5))
        // Dropped active segment allows 0-len init and traps on >0-len init
        mem.init(0, 0, 0, 0)
        assertThrows<ComponentTrapException> { mem.init(0, 0, 0, 1) }

        mem.init(1, 200, 6, 3) // "aot"
        assertEquals("aot", mem.readBytes(200, 3).decodeToString())
        mem.dataDrop(1)
        mem.dataDrop(1) // idempotent
        assertThrows<ComponentTrapException> { mem.init(1, 0, 0, 1) }

        // Overlapping memory.copy and fill
        mem.fill(300, 0xAA, 6)
        assertArrayEquals(ByteArray(6) { 0xAA.toByte() }, mem.readBytes(300, 6))
        mem.initBytes(10, byteArrayOf(10, 20, 30, 40, 50))
        mem.copy(12, 10, 4)
        assertArrayEquals(byteArrayOf(10, 20, 10, 20, 30, 40), mem.readBytes(10, 6))

        // Zero-length copy/fill at out-of-bounds offset still traps per Wasm spec
        mem.copy(LinearMemory.PAGE_SIZE, LinearMemory.PAGE_SIZE, 0)
        assertThrows<ComponentTrapException> { mem.copy(LinearMemory.PAGE_SIZE + 1, 0, 0) }
        assertThrows<ComponentTrapException> { mem.fill(LinearMemory.PAGE_SIZE + 1, 0, 0) }

        // Resource loading from fixed classpath path without reflection
        val resourceBytes = packSegments("WASM".encodeToByteArray())
        val customLoader = object : ClassLoader(javaClass.classLoader) {
            override fun getResourceAsStream(name: String): java.io.InputStream? =
                if (name == "wasm2kt/aot/test-segments.bin") resourceBytes.inputStream() else null
        }
        assertArrayEquals(resourceBytes, LinearMemory.loadResource(customLoader, "/wasm2kt/aot/test-segments.bin"))
        val loaded = LinearMemory.fromResource(1, 1, customLoader, "wasm2kt/aot/test-segments.bin")
        loaded.init(0, 0, 0, 4)
        assertEquals("WASM", loaded.readBytes(0, 4).decodeToString())
        assertThrows<IllegalStateException> { LinearMemory.fromResource(1, 1, customLoader, "wasm2kt/aot/missing.bin") }

        // Interoperates directly as CanonicalMemory
        val cx = object : AbiContext {
            private var bump = 4096
            override val memory: CanonicalMemory = mem
            override val encoding: StringEncoding = StringEncoding.UTF8
            override fun realloc(align: Int, size: Int): Int {
                val aligned = (bump + align - 1) / align * align
                bump = aligned + size
                return aligned
            }
            override fun lowerOwn(table: Int, id: Int): Int = id
            override fun lowerBorrow(table: Int, id: Int): Int = id
            override fun liftOwn(table: Int, handle: Int): Int = handle
            override fun liftBorrow(table: Int, handle: Int): Int = handle
        }
        val ptr = Lowerer(cx, WitWriter().apply { string("canonical-aot") }.toReader())
            .storeTuple(WitType.Tuple(listOf(WitType.Str)))
        val out = WitWriter()
        Lifter(cx, out).loadTuple(ptr, WitType.Tuple(listOf(WitType.Str)))
        assertEquals("canonical-aot", out.toReader().string())
    }

    @Test
    fun `FuncRef and shared FuncTable check identity, host trampolines, structural types, and grow limits`() {
        val sigAdd = WasmTypeSignatures.canonical(listOf(WasmValKind.I32, WasmValKind.I32), listOf(WasmValKind.I32))
        val sigVoid = WasmTypeSignatures.canonical(emptyList(), emptyList())
        assertEquals("(II)I", sigAdd)
        assertEquals("()V", sigVoid)
        assertTrue(WasmTypeSignatures.areEquivalent(sigAdd, "(II)I"))
        assertFalse(WasmTypeSignatures.areEquivalent(sigAdd, "(IJ)I"))

        val ownerA = Any()
        val ownerB = Any()
        val refA0 = FuncRef.core(ownerA, 0, sigAdd)
        val refA0Dup = FuncRef.core(ownerA, 0, sigAdd)
        val refB0 = FuncRef.core(ownerB, 0, sigAdd)
        assertEquals(refA0, refA0Dup)
        assertEquals(refA0.hashCode(), refA0Dup.hashCode())
        assertNotEquals(refA0, refB0)

        // Shared table between module A and module B with delayed elem patching and host trampoline
        val table = FuncTable(initialSize = 4, maxSize = 6)
        assertNull(table.get(0))
        table.patch(1, arrayOf(refA0, refB0))
        val hostRef = table.registerHostTrampoline(3, sigAdd, HostTrampoline { args -> longArrayOf(args[0] + args[1]) })

        assertSame(refA0, table.getChecked(1, "(II)I"))
        assertSame(refB0, table.getChecked(2, "(II)I"))
        val lookedUpHost = table.getChecked(3, "(II)I") as FuncRef.Host
        assertSame(hostRef, lookedUpHost)
        assertEquals(42L, lookedUpHost.trampoline.call(longArrayOf(19, 23))!![0])

        // Type mismatch, null entry, and OOB trap
        assertThrows<ComponentTrapException> { table.getChecked(0, sigAdd) }
        assertThrows<ComponentTrapException> { table.getChecked(1, sigVoid) }
        assertThrows<ComponentTrapException> { table.getChecked(4, sigAdd) }

        // table.grow returns previous size on success, -1 on limit exceeded
        assertEquals(4, table.grow(2, refA0))
        assertEquals(6, table.size())
        assertSame(refA0, table.get(5))
        assertEquals(-1, table.grow(1, null))
        assertEquals(-1, table.grow(-1, null))
        assertEquals(6, table.size())

        // table.init and elem.drop
        val segs = ElemSegmentStore(arrayOf(arrayOf<FuncRef?>(refA0, refB0)))
        segs.init(table, 0, 0, 1, 1)
        assertSame(refB0, table.get(0))
        segs.drop(0)
        segs.init(table, 0, 0, 0, 0)
        assertThrows<ComponentTrapException> { segs.init(table, 0, 0, 0, 1) }

        // ExternTable
        val ext = ExternTable(2)
        ext.set(0, "hello")
        assertEquals("hello", ext.get(0))
        assertNull(ext.get(1))
    }

    @Test
    fun `WasmNumerics implements division traps, trunc bounds, saturating trunc, and NaN reinterpret`() {
        // Division and remainder
        assertThrows<ComponentTrapException> { WasmNumerics.i32DivS(1, 0) }
        assertThrows<ComponentTrapException> { WasmNumerics.i32DivS(Int.MIN_VALUE, -1) }
        assertEquals(0, WasmNumerics.i32RemS(Int.MIN_VALUE, -1))
        assertThrows<ComponentTrapException> { WasmNumerics.i32DivU(1, 0) }
        assertEquals(0x4000_0000, WasmNumerics.i32DivU(Int.MIN_VALUE, 2))
        assertEquals(1, WasmNumerics.i32RemU(-1, 2))

        assertThrows<ComponentTrapException> { WasmNumerics.i64DivS(1L, 0L) }
        assertThrows<ComponentTrapException> { WasmNumerics.i64DivS(Long.MIN_VALUE, -1L) }
        assertEquals(0L, WasmNumerics.i64RemS(Long.MIN_VALUE, -1L))
        assertThrows<ComponentTrapException> { WasmNumerics.i64DivU(1L, 0L) }
        assertEquals(0x4000_0000_0000_0000L, WasmNumerics.i64DivU(Long.MIN_VALUE, 2L))

        // Trapping truncations and exact boundary checks
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF32S(Float.NaN) }
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF32S(2147483648.0f) }
        assertEquals(Int.MIN_VALUE, WasmNumerics.i32TruncF32S(-2147483648.0f))

        assertEquals(0, WasmNumerics.i32TruncF32U(-0.9f))
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF32U(-1.0f) }
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF32U(4294967296.0f) }

        assertEquals(Int.MIN_VALUE, WasmNumerics.i32TruncF64S(-2147483648.5))
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF64S(-2147483649.0) }
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF64S(2147483648.0) }
        assertEquals(Int.MAX_VALUE, WasmNumerics.i32TruncF64S(2147483647.9))

        assertEquals(0, WasmNumerics.i32TruncF64U(-0.999999))
        assertEquals(-1, WasmNumerics.i32TruncF64U(4294967295.9))
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF64U(-1.0) }
        assertThrows<ComponentTrapException> { WasmNumerics.i32TruncF64U(4294967296.0) }

        assertEquals(Long.MIN_VALUE, WasmNumerics.i64TruncF64S(-9223372036854775808.0))
        assertThrows<ComponentTrapException> { WasmNumerics.i64TruncF64S(9223372036854775808.0) }
        assertEquals(-1L shl 11, WasmNumerics.i64TruncF64U(18446744073709551616.0 - 2048.0))
        assertThrows<ComponentTrapException> { WasmNumerics.i64TruncF64U(18446744073709551616.0) }
        assertThrows<ComponentTrapException> { WasmNumerics.i64TruncF32U(18446744073709551616.0f) }

        // Saturating truncations never trap
        assertEquals(0, WasmNumerics.i32TruncSatF32S(Float.NaN))
        assertEquals(0, WasmNumerics.i32TruncSatF64U(-100.0))
        assertEquals(-1, WasmNumerics.i32TruncSatF64U(1e20))
        assertEquals(0L, WasmNumerics.i64TruncSatF64U(Double.NaN))
        assertEquals(-1L, WasmNumerics.i64TruncSatF64U(1e30))

        // Reinterpret NaN preservation & unsigned conversions & min/max/nearest
        val snan32 = 0x7f80_0001
        assertEquals(snan32, WasmNumerics.i32ReinterpretF32(WasmNumerics.f32ReinterpretI32(snan32)))
        val snan64 = 0x7ff0_0000_0000_0001L
        assertEquals(snan64, WasmNumerics.i64ReinterpretF64(WasmNumerics.f64ReinterpretI64(snan64)))

        assertEquals(java.lang.Float.floatToRawIntBits(-0.0f), java.lang.Float.floatToRawIntBits(WasmNumerics.f32Min(-0.0f, +0.0f)))
        assertEquals(java.lang.Double.doubleToRawLongBits(+0.0), java.lang.Double.doubleToRawLongBits(WasmNumerics.f64Max(-0.0, +0.0)))
        assertTrue(WasmNumerics.f32Min(Float.NaN, 1.0f).isNaN())
        assertEquals(2.0, WasmNumerics.f64Nearest(2.5))
        assertEquals(18446744073709551616.0, WasmNumerics.f64ConvertI64U(-1L))
    }

    @Test
    fun `AotTrapSupport checks usability, enforces may_enter, maps Wasm traps, and preserves host import exceptions`() {
        val g1 = ComponentGuard()
        assertThrows<ComponentTrapException> {
            AotTrapSupport.enterGuestCall(g1, "trapFn") { AotTrapSupport.unreachable() }
        }
        assertFalse(g1.entered)
        assertThrows<ComponentTrapException> { AotTrapSupport.enterGuestCall(g1, "after") { error("unreachable") } }

        val g2 = ComponentGuard()
        class AppHostError(msg: String) : IllegalStateException(msg)
        val err = assertThrows<AppHostError> {
            AotTrapSupport.enterGuestCall(g2, "hostErr") {
                AotTrapSupport.hostImportCall(g2) { throw AppHostError("host failed") }
            }
        }
        assertEquals("host failed", err.message)
        assertFalse(g2.entered)
        assertThrows<ComponentTrapException> { AotTrapSupport.enterGuestCall(g2, "after") { error("unreachable") } }

        // StackOverflowError inside host import maps to ComponentTrapException and poisons.
        val g3 = ComponentGuard()
        assertThrows<ComponentTrapException> {
            AotTrapSupport.enterGuestCall(g3, "stackErr") {
                AotTrapSupport.hostImportCall(g3) { throw StackOverflowError("deep") }
            }
        }
        assertThrows<ComponentTrapException> { g3.checkUsable() }

        // Reentry via enterGuestCall inside hostImportCall traps with may_enter and poisons.
        val g4 = ComponentGuard()
        var innerError: Throwable? = null
        AotTrapSupport.enterGuestCall(g4, "outer") {
            AotTrapSupport.hostImportCall(g4) {
                innerError = runCatching { AotTrapSupport.enterGuestCall(g4, "inner") { 42 } }.exceptionOrNull()
            }
        }
        val trapped = assertIs<ComponentTrapException>(innerError)
        assertTrue("reenter" in trapped.message!!)
        assertFalse(g4.entered)
        assertThrows<ComponentTrapException> { AotTrapSupport.enterGuestCall(g4, "after") { error("unreachable") } }

        // Closed instance rejects entry with IllegalStateException.
        val g5 = ComponentGuard()
        g5.closed = true
        assertThrows<IllegalStateException> { AotTrapSupport.enterGuestCall(g5, "closed") { error("unreachable") } }

        // runtime-aot classpath has no Chicory or kotlinx.serialization.
        val loader = LinearMemory::class.java.classLoader
        assertThrows<ClassNotFoundException> { Class.forName("com.dylibso.chicory.runtime.Memory", false, loader) }
        assertThrows<ClassNotFoundException> { Class.forName("kotlinx.serialization.json.Json", false, loader) }
    }

    @Test
    fun `DataSegmentStore, WasmGlobals, AotSpillFrame, AotDispatchSupport, and AotOps work without reflection`() {
        val seg0 = "alpha".encodeToByteArray()
        val seg1 = "beta".encodeToByteArray()
        val packed = packSegments(seg0, seg1)
        val resourceLoader = object : ClassLoader(javaClass.classLoader) {
            override fun getResourceAsStream(name: String): java.io.InputStream? =
                if (name == "wasm2kt/aot/test-store.data") packed.inputStream() else null
        }
        val store = DataSegmentStore.load(resourceLoader, "wasm2kt/aot/test-store.data")
        val mem0 = LinearMemory(1, 2)
        val mem1 = LinearMemory(1, 1)
        store.initActive(mem0, 0, 16)
        assertEquals("alpha", mem0.readBytes(16, 5).decodeToString())
        assertThrows<ComponentTrapException> { store.init(mem0, 0, 0, 0, 1) }

        AotOps.memoryInit(32, 1, 3, store, 1, mem1) // "eta"
        assertEquals("eta", mem1.readBytes(32, 3).decodeToString())
        store.drop(1)
        assertThrows<ComponentTrapException> { AotOps.memoryInit(0, 0, 1, store, 1, mem1) }

        // Cross-memory copy via AotOps sees grown array without stale caching
        assertEquals(1, AotOps.memoryGrow(1, mem0))
        AotOps.storeI32(LinearMemory.PAGE_SIZE, 0xCAFE_1234.toInt(), mem0, 4)
        assertEquals(0xCAFE_1234.toInt(), AotOps.loadI32(LinearMemory.PAGE_SIZE, mem0, 4))
        AotOps.memoryCopy(64, LinearMemory.PAGE_SIZE + 4, 4, mem1, mem0)
        assertEquals(0xCAFE_1234.toInt(), AotOps.loadI32(64, mem1))
        AotOps.memoryFill(80, 0x5A, 4, mem1)
        assertArrayEquals(ByteArray(4) { 0x5A }, mem1.readBytes(80, 4))

        // Table ops in Wasm operand stack order
        val ftab = FuncTable(1, 4)
        val hostRef = FuncRef.host("(IFJD)FD", HostTrampoline { args ->
            val i = args[0].toInt()
            val f = java.lang.Float.intBitsToFloat(args[1].toInt())
            val j = args[2]
            val d = java.lang.Double.longBitsToDouble(args[3])
            longArrayOf(
                java.lang.Float.floatToRawIntBits(f + i).toLong(),
                java.lang.Double.doubleToRawLongBits(d + j),
            )
        })
        assertEquals(1, AotOps.tableGrow(hostRef, 2, ftab))
        assertSame(hostRef, AotOps.tableGetFuncRef(1, ftab))
        val called = AotDispatchSupport.invokeExternal(
            AotOps.callIndirectLookup(1, "(IFJD)FD", ftab),
            arrayOf(3, 1.5f, 10L, 2.25),
        )!!
        assertEquals(4.5f, called[0])
        assertEquals(12.25, called[1])

        val coreInstance = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? =
                if (funcIndex == 7) arrayOf((args[0] as Int) * 2) else null
        }
        val coreRef = FuncRef.core(coreInstance, 7, "(I)I")
        val extRes = AotDispatchSupport.invokeExternal(coreRef, arrayOf(21))!!
        assertEquals(42, extRes[0])

        // Globals & SpillFrame
        val ig = I32Global(1)
        val jg = I64Global(2L)
        val fg = F32Global(3.0f)
        val dg = F64Global(4.0)
        val rg = FuncRefGlobal(null)
        val eg = ExternRefGlobal(null)
        AotOps.setI32Global(10, ig)
        AotOps.setI64Global(20L, jg)
        AotOps.setF32Global(30.0f, fg)
        AotOps.setF64Global(40.0, dg)
        AotOps.setFuncRefGlobal(coreRef, rg)
        AotOps.setExternRefGlobal("ok", eg)
        assertEquals(10, ig.value)
        assertEquals(20L, jg.value)
        assertEquals(30.0f, fg.value)
        assertEquals(40.0, dg.value)
        assertSame(coreRef, rg.value)
        assertEquals("ok", eg.value)

        val spill = AotSpillFrame(2, 1, 0, 0, 1)
        assertEquals(2, spill.i32.size)
        assertEquals(1, spill.i64.size)
        assertEquals(0, spill.f32.size)
        assertEquals(0, spill.f64.size)
        assertEquals(1, spill.refs.size)
        assertEquals(0, spill.v128.size)

        val spillWithV128 = AotSpillFrame(0, 0, 0, 0, 0, 3)
        assertEquals(6, spillWithV128.v128.size)

        val v128Global = V128Global(1L, 2L)
        AotOps.setV128Global(0x1122_3344_5566_7788L, -1L, v128Global)
        assertEquals(0x1122_3344_5566_7788L, v128Global.lo)
        assertEquals(-1L, v128Global.hi)
        assertEquals("(XX)X", WasmTypeSignatures.canonical(listOf(WasmValKind.V128, WasmValKind.V128), listOf(WasmValKind.V128)))

        // Atomic 16-byte SIMD store traps without partial write when crossing page end
        val simdMem = LinearMemory(1, 1)
        val endAddr = LinearMemory.PAGE_SIZE - 8
        simdMem.storeI64(endAddr, 0xCAFE_BABE_1234_5678uL.toLong())
        assertThrows<ComponentTrapException> {
            storeV128(endAddr, 0x1111_1111_1111_1111L, 0x2222_2222_2222_2222L, simdMem)
        }
        assertEquals(0xCAFE_BABE_1234_5678uL.toLong(), simdMem.loadI64(endAddr))
        assertThrows<ComponentTrapException> {
            storeV128(endAddr, 0x1111L, 0x2222L, simdMem.fixedBackingArray())
        }
        assertEquals(0xCAFE_BABE_1234_5678uL.toLong(), simdMem.loadI64(endAddr))
        storeV128(LinearMemory.PAGE_SIZE - 16, 0x0102_0304_0506_0708L, 0x1112_1314_1516_1718L, simdMem)
        val ea = checkV128Bounds(LinearMemory.PAGE_SIZE - 16, simdMem)
        assertEquals(0x0102_0304_0506_0708L, LinearMemory.readI64Verified(simdMem.backingArray(), ea))
        assertEquals(0x1112_1314_1516_1718L, LinearMemory.readI64Verified(simdMem.backingArray(), ea + 8))

        // Widening load expansion helpers (sign- and zero-extension across negative bytes/shorts)
        assertEquals(0xFFFF_007F_FF80_0001uL.toLong(), extendI8x4ToI16x4S(0xFF_7F_80_01u.toInt()))
        assertEquals(0x00FF_007F_0080_0001L, extendI8x4ToI16x4U(0xFF_7F_80_01u.toInt()))
        assertEquals(0xFFFF_8000_0000_7FFFuL.toLong(), extendI16x2ToI32x2S(0x8000_7FFFu.toInt()))
        assertEquals(0x0000_8000_0000_7FFFL, extendI16x2ToI32x2U(0x8000_7FFFu.toInt()))

        // Bit-exact float abs/neg/copysign/trunc/ceil/floor/sqrt with sNaN and -0.0 preservation
        val snan32 = java.lang.Float.intBitsToFloat(0x7F80_0123)
        val negSnan32 = WasmNumerics.f32Neg(snan32)
        assertEquals(0xFF80_0123.toInt(), java.lang.Float.floatToRawIntBits(negSnan32))
        assertEquals(0x7F80_0123, java.lang.Float.floatToRawIntBits(WasmNumerics.f32Abs(negSnan32)))
        assertEquals(0xFF80_0123.toInt(), java.lang.Float.floatToRawIntBits(WasmNumerics.f32Copysign(snan32, -1.0f)))
        assertEquals(java.lang.Float.floatToRawIntBits(-0.0f), java.lang.Float.floatToRawIntBits(WasmNumerics.f32Trunc(-0.5f)))
        assertEquals(java.lang.Float.floatToRawIntBits(-0.0f), java.lang.Float.floatToRawIntBits(WasmNumerics.f32Ceil(-0.5f)))
        assertEquals(-1.0f, WasmNumerics.f32Floor(-0.5f))
        assertEquals(java.lang.Float.floatToRawIntBits(-0.0f), java.lang.Float.floatToRawIntBits(WasmNumerics.f32Sqrt(-0.0f)))

        val snan64 = java.lang.Double.longBitsToDouble(0x7FF0_0000_0000_0456L)
        val negSnan64 = WasmNumerics.f64Neg(snan64)
        assertEquals(0xFFF0_0000_0000_0456uL.toLong(), java.lang.Double.doubleToRawLongBits(negSnan64))
        assertEquals(0x7FF0_0000_0000_0456L, java.lang.Double.doubleToRawLongBits(WasmNumerics.f64Abs(negSnan64)))
        assertEquals(0xFFF0_0000_0000_0456uL.toLong(), java.lang.Double.doubleToRawLongBits(WasmNumerics.f64Copysign(snan64, -1.0)))
        assertEquals(java.lang.Double.doubleToRawLongBits(-0.0), java.lang.Double.doubleToRawLongBits(WasmNumerics.f64Trunc(-0.5)))
        assertEquals(java.lang.Double.doubleToRawLongBits(-0.0), java.lang.Double.doubleToRawLongBits(WasmNumerics.f64Sqrt(-0.0)))
    }

    @Test
    fun `AotComponentBackend handles exports, sync resource transfers, traps, and host errors`() {
        val droppedReps = mutableListOf<Int>()
        val hostSeen = mutableListOf<String>()
        val tables = arrayOf(
            AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0),
            AotResourceTableDesc(index = 1, resource = 0, imported = false, instance = 1, definedInInstance = 0),
            AotResourceTableDesc(index = 2, resource = -1, imported = true, instance = 0, definedInInstance = -1, dropKey = "env#[resource-drop]h"),
        )
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): WitHostFunction = WitHostFunction { args, results ->
                when (key) {
                    "env#echo" -> {
                        val s = args.string()
                        hostSeen += s
                        results.string("$s!")
                    }
                    "env#[resource-drop]h" -> {
                        droppedReps += args.int()
                    }
                    "env#boom" -> throw UnsupportedOperationException("host boom")
                    else -> error("Unknown $key")
                }
            }
        }
        val mem = LinearMemory(1, 2)
        var bump = 64
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0).apply {
            memory = mem
            realloc = AotRealloc { _, _, align, size ->
                bump = ((bump + align - 1) / align) * align
                val p = bump
                bump += size
                p
            }
        }

        lateinit var rt: AotComponentBackend
        val exports = arrayOf(
            AotExportDesc(
                instance = "pkg:ns/api@1.0",
                name = "round-str",
                type = FuncType(listOf("s" to WitType.Str), listOf(WitType.Str)),
                options = opts,
                func = AotCoreFunction { coreArgs ->
                    val ptr = coreArgs[0].toInt()
                    val len = coreArgs[1].toInt()
                    assertEquals("hi", mem.readBytes(ptr, len).decodeToString())
                    val retPtr = 128
                    rt.callHost("env#echo", FuncType(listOf("x" to WitType.Str), listOf(WitType.Str)), opts, longArrayOf(ptr.toLong(), len.toLong(), retPtr.toLong()))
                    val resPtr = mem.readInt(retPtr)
                    val resLen = mem.readInt(retPtr + 4)
                    assertEquals("hi!", mem.readBytes(resPtr, resLen).decodeToString())
                    longArrayOf(retPtr.toLong())
                },
            ),
            AotExportDesc(
                instance = null,
                name = "make-res",
                type = FuncType(emptyList(), listOf(WitType.Own(0))),
                options = opts,
                func = AotCoreFunction { longArrayOf(rt.resourceNew(0, 77).toLong()) },
            ),
            AotExportDesc(
                instance = null,
                name = "sync-borrow-rep",
                type = FuncType(listOf("r" to WitType.Borrow(0)), listOf(WitType.S32)),
                options = opts,
                func = AotCoreFunction { args ->
                    // Borrow the caller's rep inside a nested owning handle for a sync call; verify dropping the
                    // owning handle while lent traps, and that exitSyncCall releases the lend cleanly afterward.
                    rt.enterSyncCall()
                    val h0 = rt.resourceNew(0, args[0].toInt())
                    val h1 = rt.resourceTransferBorrow(h0, 0, 1)
                    val rep = rt.resourceRep(1, h1)
                    val lentDropTrap = assertThrows<ComponentTrapException> { rt.resourceDrop(0, h0) }
                    assertTrue("lent" in lentDropTrap.message!!)
                    rt.resourceDrop(1, h1)
                    rt.exitSyncCall()
                    rt.resourceDrop(0, h0)
                    longArrayOf(rep.toLong())
                },
            ),
            AotExportDesc(
                instance = null,
                name = "trap-while-borrowing",
                type = FuncType(emptyList(), emptyList()),
                options = opts,
                func = AotCoreFunction {
                    rt.enterSyncCall()
                    val h0 = rt.resourceNew(0, 55)
                    rt.resourceTransferBorrow(h0, 0, 1)
                    // Trap mid-sync-call before dropping borrow h1 or calling exitSyncCall; invoke's finally unwinds syncCallStack.
                    rt.adapterTrap(0, arrayOf("mid-sync trap"))
                },
            ),
            AotExportDesc(
                instance = null,
                name = "unreleased-borrow",
                type = FuncType(emptyList(), listOf(WitType.S32)),
                options = opts,
                func = AotCoreFunction {
                    rt.enterSyncCall()
                    val h0 = rt.resourceNew(0, 99)
                    rt.resourceTransferBorrow(h0, 0, 1)
                    rt.exitSyncCall()
                    longArrayOf(1)
                },
            ),
            AotExportDesc(
                instance = null,
                name = "call-boom",
                type = FuncType(emptyList(), emptyList()),
                options = opts,
                func = AotCoreFunction {
                    rt.callHost("env#boom", FuncType(emptyList(), emptyList()), opts, LongArray(0))
                },
            ),
        )
        rt = AotComponentBackend(dispatcher, tables).apply {
            registerResourceDtor(0, AotResourceDtor { rep -> droppedReps += rep })
            setExports(exports)
        }

        // ADR-0011 short & unversioned resolution
        val fnIdx = rt.resolve("api#round-str")
        assertEquals(fnIdx, rt.resolve("pkg:ns/api#round-str"))
        assertEquals(fnIdx, rt.resolve("round-str"))
        val out = rt.invoke(fnIdx, WitWriter().apply { string("hi") }.toReader()).string()
        assertEquals("hi!", out)
        assertEquals(listOf("hi"), hostSeen)

        // Own + Borrow lifecycle & host error on invalid unread bytes without poisoning
        val ownHandle = rt.invoke(rt.resolve("make-res"), WitWriter().toReader()).int()
        assertThrows<IllegalArgumentException> {
            rt.invoke(rt.resolve("sync-borrow-rep"), WitWriter().apply { int(ownHandle); int(123) }.toReader())
        }
        assertEquals(77, rt.invoke(rt.resolve("sync-borrow-rep"), WitWriter().apply { int(ownHandle) }.toReader()).int())
        // sync-borrow-rep destroyed its inner owning handle h0 for rep 77; the caller's ownHandle still owns rep 77 until dropped.
        assertEquals(listOf(77), droppedReps)
        rt.dropResource(ownHandle)
        assertEquals(listOf(77, 77), droppedReps)

        // Trap mid-sync-call unwinds syncCallStack and poisons the instance
        val rtMid = AotComponentBackend(dispatcher, tables).apply { setExports(exports) }
        val midTrap = assertThrows<ComponentTrapException> {
            rtMid.invoke(rtMid.resolve("trap-while-borrowing"), WitWriter().toReader())
        }
        assertTrue("mid-sync trap" in midTrap.message!!)
        assertThrows<ComponentTrapException> { rtMid.resolve("make-res") }
        rtMid.close()

        // Unreleased borrow traps and poisons
        val borrowTrap = assertThrows<ComponentTrapException> {
            rt.invoke(rt.resolve("unreleased-borrow"), WitWriter().toReader())
        }
        assertTrue("borrow handles still remain" in borrowTrap.message!!)
        assertThrows<ComponentTrapException> { rt.resolve("make-res") }
        rt.close()

        // Host exception preserves original type and poisons instance
        val rt2 = AotComponentBackend(dispatcher, tables).apply { setExports(exports) }
        assertThrows<UnsupportedOperationException> {
            rt2.invoke(rt2.resolve("call-boom"), WitWriter().toReader())
        }
        assertThrows<ComponentTrapException> { rt2.resolve("make-res") }
        rt2.close()
        assertThrows<IllegalStateException> { rt2.resolve("make-res") }
    }

    @Test
    fun `DirectResourceContext rollbackLowering restores host resources without losing usability`() {
        val tables = arrayOf(AotResourceTableDesc(index = 0, resource = -1, imported = true, instance = 0, definedInInstance = -1))
        val rt = AotComponentRuntime(tables, hasHostResources = true)
        val closed = mutableListOf<String>()
        val hostTable = requireNotNull(rt.hostResources)
        val res = object : wasm2kt.runtime.WitHostResource {
            override fun close() {
                closed += "closed"
            }
        }
        rt.withHostResources {
            val cx = rt.newResourceContext(AbiDirection.HOST_TO_GUEST)
            val coreHandle = cx.lowerHostOwn(0, res)
            assertEquals(1, hostTable.size)
            cx.rollbackLowering()
            assertEquals(0, hostTable.size)
            assertTrue(closed.isEmpty(), "Rollback must not close the host resource")
            // Host resource can still be re-lowered into a fresh call cleanly.
            val cx2 = rt.newResourceContext(AbiDirection.HOST_TO_GUEST)
            val handle2 = cx2.lowerHostOwn(0, res)
            assertNotEquals(0, handle2)
            assertNotEquals(0, coreHandle)
            cx2.commitMoves()
            hostTable.close()
        }
        assertEquals(listOf("closed"), closed)
    }

    @Test
    fun `AOT async backend enforces trap poison, leaves instance usable on host errors, and preserves host UOE`() {
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = null, async = false)
        lateinit var rt: AotComponentBackend
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(name: String): WitHostFunction? = when (name) {
                "env#uoe" -> WitHostFunction { _, _ -> throw UnsupportedOperationException("custom host UOE") }
                else -> null
            }
        }
        rt = AotComponentBackend(
            imports = dispatcher,
            resourceTables = emptyArray(),
            usesAsync = true,
            importDescs = arrayOf(AotImportDesc(0, "env#uoe")),
        ).apply {
            registerOptions(0, opts)
            registerAsyncTrampoline(0, AsyncTrampolineSpec(kind = "task-return", instance = 0, options = 0, results = listOf(WitType.S32), resultsIndex = 0))
            registerAsyncTrampoline(1, AsyncTrampolineSpec(kind = "unknown-future-intrinsic"))
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "echo-u32",
                        type = FuncType(listOf("x" to WitType.U32), listOf(WitType.U32)),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { a -> longArrayOf(a[0]) },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "call-host-uoe",
                        type = FuncType(emptyList(), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction {
                            rt.callHostAsyncAware(0, FuncType(emptyList(), emptyList()), 0, CanonicalAbi.EMPTY_LONG_ARRAY)
                        },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "call-unsupported-intrinsic",
                        type = FuncType(emptyList(), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction {
                            rt.callAsyncTrampoline(1, CanonicalAbi.EMPTY_LONG_ARRAY)
                        },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "trap-guest",
                        type = FuncType(emptyList(), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { AotTrapSupport.unreachable() },
                    ),
                ),
            )
        }

        // Host error (trailing unread bytes) does NOT poison the async instance (ADR-0007).
        assertThrows<IllegalArgumentException> {
            rt.invoke(rt.resolve("echo-u32"), WitWriter().apply { int(11); int(22) }.toReader())
        }
        assertEquals(42, rt.invoke(rt.resolve("echo-u32"), WitWriter().apply { int(42) }.toReader()).int())

        // Guest trap invokes onPoison -> async.abandon() and poisons subsequent calls.
        assertThrows<ComponentTrapException> {
            rt.invoke(rt.resolve("trap-guest"), WitWriter().toReader())
        }
        assertThrows<ComponentTrapException> { rt.resolve("echo-u32") }
        rt.close()

        // Host UOE inside an async-aware import keeps its original message (not relabeled as unsupported intrinsic).
        val rtUoe = AotComponentBackend(
            imports = dispatcher,
            resourceTables = emptyArray(),
            usesAsync = true,
            importDescs = arrayOf(AotImportDesc(0, "env#uoe")),
        ).apply {
            registerOptions(0, opts)
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "call-host-uoe",
                        type = FuncType(emptyList(), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction {
                            callHostAsyncAware(0, FuncType(emptyList(), emptyList()), 0, CanonicalAbi.EMPTY_LONG_ARRAY)
                        },
                    ),
                ),
            )
        }
        val hostUoe = assertThrows<UnsupportedOperationException> {
            rtUoe.invoke(rtUoe.resolve("call-host-uoe"), WitWriter().toReader())
        }
        assertEquals("custom host UOE", hostUoe.message)
        rtUoe.close()

        // Unsupported async intrinsic still produces an UnsupportedOperationException naming the intrinsic.
        val rtBadIntrinsic = AotComponentBackend(imports = null, resourceTables = emptyArray(), usesAsync = true).apply {
            registerOptions(0, opts)
            registerAsyncTrampoline(1, AsyncTrampolineSpec(kind = "unknown-future-intrinsic"))
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "call-unsupported-intrinsic",
                        type = FuncType(emptyList(), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { callAsyncTrampoline(1, CanonicalAbi.EMPTY_LONG_ARRAY) },
                    ),
                ),
            )
        }
        val badMsg = assertThrows<UnsupportedOperationException> {
            rtBadIntrinsic.invoke(rtBadIntrinsic.resolve("call-unsupported-intrinsic"), WitWriter().toReader())
        }.message!!
        assertTrue("unknown-future-intrinsic" in badMsg, badMsg)
        rtBadIntrinsic.close()
    }

    @Test
    fun `packFuncRef encodes null as 0L and dispatches Host, RawCallableCoreModule, and CoreModuleInstance refs`() {
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = null, async = false)
        lateinit var rt: AotComponentBackend
        val rawModule = object : RawCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
            override fun invokeRaw(funcIndex: Int, args: LongArray): LongArray? = when (funcIndex) {
                10 -> longArrayOf(args[0] + 5L)
                11 -> longArrayOf(args[0] * 2L)
                else -> null
            }
        }
        val indirectModule = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = when (funcIndex) {
                20 -> {
                    rt.callAsyncTrampoline(2, longArrayOf((args[0] as Int).toLong() + 100L))
                    null
                }
                else -> null
            }
        }

        val startRef = FuncRef.core(rawModule, 10, "(I)I")
        val returnRef = FuncRef.core(rawModule, 11, "(I)I")
        val calleeIndirectRef = FuncRef.core(indirectModule, 20, "(I)V")
        val hostCalleeRef = FuncRef.host("(I)V", HostTrampoline { a ->
            rt.callAsyncTrampoline(2, longArrayOf(a[0] + 1000L))
            null
        })

        rt = AotComponentBackend(imports = null, resourceTables = emptyArray(), usesAsync = true).apply {
            registerOptions(0, opts)
            registerAsyncTrampoline(0, AsyncTrampolineSpec(kind = "prepare-call"))
            registerAsyncTrampoline(1, AsyncTrampolineSpec(kind = "sync-start-call"))
            registerAsyncTrampoline(2, AsyncTrampolineSpec(kind = "task-return", instance = 1, options = 0, results = listOf(WitType.S32), resultsIndex = 0))
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "fused-via-core-indirect",
                        type = FuncType(listOf("x" to WitType.S32), listOf(WitType.S32)),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { a ->
                            assertEquals(0L, rt.packFuncRef(null))
                            val startId = rt.packFuncRef(startRef)
                            val returnId = rt.packFuncRef(returnRef)
                            val calleeId = rt.packFuncRef(calleeIndirectRef)
                            assertTrue(startId > 0L && returnId > startId && calleeId > returnId)
                            rt.callAsyncTrampoline(0, longArrayOf(startId, returnId, 0L, 1L, 0L, 0L, 0L, 1L, a[0]))
                            rt.callAsyncTrampoline(1, longArrayOf(calleeId, 1L))
                        },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "fused-via-host-ref",
                        type = FuncType(listOf("x" to WitType.S32), listOf(WitType.S32)),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { a ->
                            val startId = rt.packFuncRef(startRef)
                            val returnId = rt.packFuncRef(returnRef)
                            val calleeId = rt.packFuncRef(hostCalleeRef)
                            rt.callAsyncTrampoline(0, longArrayOf(startId, returnId, 0L, 1L, 0L, 0L, 0L, 1L, a[0]))
                            rt.callAsyncTrampoline(1, longArrayOf(calleeId, 1L))
                        },
                    ),
                ),
            )
        }

        // ((7 + 5) + 100) * 2 = 224
        assertEquals(224, rt.invoke(rt.resolve("fused-via-core-indirect"), WitWriter().apply { int(7) }.toReader()).int())
        // ((7 + 5) + 1000) * 2 = 2024
        assertEquals(2024, rt.invoke(rt.resolve("fused-via-host-ref"), WitWriter().apply { int(7) }.toReader()).int())
        rt.close()
    }

    @Test
    fun `32-bit bounds check catches negative, high-bit, and wrap-around addresses and matches offset-0 and nonzero paths`() {
        // initialPages = 0 rejects every width even at addr = 0, offset = 0
        val empty = LinearMemory(0, 2)
        assertEquals(0L, empty.byteSize)
        assertThrows<ComponentTrapException> { empty.loadI32_8u(0) }
        assertThrows<ComponentTrapException> { empty.loadI32_8u(0, 0) }
        assertThrows<ComponentTrapException> { empty.loadI32_16u(0) }
        assertThrows<ComponentTrapException> { empty.loadI32(0) }
        assertThrows<ComponentTrapException> { empty.loadI64(0) }
        assertThrows<ComponentTrapException> { empty.storeI32_8(0, 1) }
        assertThrows<ComponentTrapException> { empty.storeI32(0, 1) }
        assertThrows<ComponentTrapException> { empty.storeI64(0, 1L) }

        val mem = LinearMemory(1, 2)
        val size = LinearMemory.PAGE_SIZE

        // Unsigned 32-bit addresses >= 2 GiB (negative signed Int) and wrap-around sums must trap
        assertThrows<ComponentTrapException> { mem.loadI32(-1) }
        assertThrows<ComponentTrapException> { mem.loadI32(Int.MIN_VALUE) }
        assertThrows<ComponentTrapException> { mem.loadI32(-1, 0) }
        assertThrows<ComponentTrapException> { mem.loadI32(0, -1) }
        assertThrows<ComponentTrapException> { mem.loadI32(Int.MIN_VALUE, 4) }
        assertThrows<ComponentTrapException> { mem.loadI32(0x7000_0000, 0x7000_0000) }
        assertThrows<ComponentTrapException> { mem.storeI64(0x7FFF_FFF8, 8, 1L) }

        // Exact boundary succeeds for width = 1, 2, 4, 8 and traps at +1 (both offset-0 and explicit-offset)
        mem.storeI32_8(size - 1, 0xAB)
        assertEquals(0xAB, mem.loadI32_8u(size - 1))
        assertEquals(-85, mem.loadI32_8s(size - 1))
        assertThrows<ComponentTrapException> { mem.loadI32_8u(size) }

        mem.storeI32_16(size - 2, 0xBEEF)
        assertEquals(0xBEEF, mem.loadI32_16u(size - 2))
        assertEquals(0xBEEF.toShort().toInt(), mem.loadI32_16s(size - 2))
        assertThrows<ComponentTrapException> { mem.loadI32_16u(size - 1) }

        mem.storeI32(size - 4, 0xDEAD_BEEF.toInt())
        assertEquals(0xDEAD_BEEF.toInt(), mem.loadI32(size - 4))
        assertEquals(0xDEAD_BEEF.toInt(), mem.loadI32(size - 8, 4))
        assertThrows<ComponentTrapException> { mem.loadI32(size - 3) }
        assertThrows<ComponentTrapException> { mem.loadI32(size - 8, 5) }

        mem.storeI64(size - 8, 0x0123_4567_89AB_CDEFL)
        assertEquals(0x0123_4567_89AB_CDEFL, mem.loadI64(size - 8))
        assertThrows<ComponentTrapException> { mem.loadI64(size - 7) }

        // Verify all 14 load and 9 store overloads agree between offset-0 and explicit-offset paths
        mem.storeI32_8(90, 10, 0xFE)
        assertEquals(mem.loadI32_8s(100), mem.loadI32_8s(90, 10))
        assertEquals(mem.loadI32_8u(100), mem.loadI32_8u(90, 10))
        assertEquals(mem.loadI64_8s(100), mem.loadI64_8s(90, 10))
        assertEquals(mem.loadI64_8u(100), mem.loadI64_8u(90, 10))

        mem.storeI32_16(100, 4, 0x8002)
        assertEquals(mem.loadI32_16s(104), mem.loadI32_16s(100, 4))
        assertEquals(mem.loadI32_16u(104), mem.loadI32_16u(100, 4))
        assertEquals(mem.loadI64_16s(104), mem.loadI64_16s(100, 4))
        assertEquals(mem.loadI64_16u(104), mem.loadI64_16u(100, 4))

        mem.storeI32(100, 12, -123456)
        assertEquals(mem.loadI32(112), mem.loadI32(100, 12))
        assertEquals(mem.loadI64_32s(112), mem.loadI64_32s(100, 12))
        assertEquals(mem.loadI64_32u(112), mem.loadI64_32u(100, 12))

        mem.storeI64_8(116, 4, 0x7FL)
        assertEquals(0x7FL, mem.loadI64_8u(120))
        mem.storeI64_16(118, 4, 0x1234L)
        assertEquals(0x1234L, mem.loadI64_16u(122))
        mem.storeI64_32(120, 4, 0x89AB_CDEFL)
        assertEquals(0x89AB_CDEFL, mem.loadI64_32u(124))

        val f32NaN = java.lang.Float.intBitsToFloat(0x7fc0_4321)
        mem.storeF32(120, 8, f32NaN)
        assertEquals(0x7fc0_4321, java.lang.Float.floatToRawIntBits(mem.loadF32(128)))
        assertEquals(0x7fc0_4321, java.lang.Float.floatToRawIntBits(mem.loadF32(120, 8)))

        val f64NaN = java.lang.Double.longBitsToDouble(0x7ff8_1122_3344_5566L)
        mem.storeF64(128, 8, f64NaN)
        assertEquals(0x7ff8_1122_3344_5566L, java.lang.Double.doubleToRawLongBits(mem.loadF64(136)))
        assertEquals(0x7ff8_1122_3344_5566L, java.lang.Double.doubleToRawLongBits(mem.loadF64(128, 8)))
    }

    @Test
    fun `AotOps ByteArray direct overloads match LinearMemory semantics and bounds traps`() {
        val emptyArr = ByteArray(0)
        assertThrows<ComponentTrapException> { AotOps.loadI32(0, emptyArr) }
        assertThrows<ComponentTrapException> { AotOps.loadI32(0, emptyArr, 0) }
        assertThrows<ComponentTrapException> { AotOps.storeI32_8(0, 1, emptyArr) }

        val arr = ByteArray(LinearMemory.PAGE_SIZE)
        AotOps.storeI32_8(0, 0x80, arr)
        assertEquals(-128, AotOps.loadI32_8s(0, arr))
        assertEquals(0x80, AotOps.loadI32_8u(0, arr))
        assertEquals(-128L, AotOps.loadI64_8s(0, arr))
        assertEquals(0x80L, AotOps.loadI64_8u(0, arr))

        AotOps.storeI32_16(2, 0x8005, arr)
        assertEquals(-32763, AotOps.loadI32_16s(2, arr))
        assertEquals(0x8005, AotOps.loadI32_16u(2, arr))
        assertEquals(-32763L, AotOps.loadI64_16s(2, arr))
        assertEquals(0x8005L, AotOps.loadI64_16u(2, arr))

        AotOps.storeI32(8, -1, arr)
        assertEquals(-1, AotOps.loadI32(8, arr))
        assertEquals(-1L, AotOps.loadI64_32s(8, arr))
        assertEquals(0xFFFF_FFFFL, AotOps.loadI64_32u(8, arr))

        val f32NaN = java.lang.Float.intBitsToFloat(0x7fc0_9999)
        AotOps.storeF32(12, f32NaN, arr, 4)
        assertEquals(0x7fc0_9999, java.lang.Float.floatToRawIntBits(AotOps.loadF32(16, arr)))

        val f64NaN = java.lang.Double.longBitsToDouble(0x7ff8_0011_2233_4455L)
        AotOps.storeF64(24, f64NaN, arr)
        assertEquals(0x7ff8_0011_2233_4455L, java.lang.Double.doubleToRawLongBits(AotOps.loadF64(20, arr, 4)))

        // Exact-end access succeeds on fixed array for both offset-0 and nonzero offset
        AotOps.storeI32(arr.size - 4, 0x1122_3344, arr)
        assertEquals(0x1122_3344, AotOps.loadI32(arr.size - 4, arr))
        assertEquals(0x1122_3344, AotOps.loadI32(arr.size - 8, arr, 4))

        assertThrows<ComponentTrapException> { AotOps.loadI32(-1, arr) }
        assertThrows<ComponentTrapException> { AotOps.loadI32(Int.MIN_VALUE, arr) }
        assertThrows<ComponentTrapException> { AotOps.loadI32(0x7000_0000, arr, 0x7000_0000) }
        assertThrows<ComponentTrapException> { AotOps.storeI32(0x7000_0000, 1, arr, 0x7000_0000) }
        assertThrows<ComponentTrapException> { AotOps.storeI64(arr.size - 7, 1L, arr) }
    }

    @Test
    fun `LinearMemory geometric growth minimizes reallocations and enforces logical byteLength bounds`() {
        // Target computation boundary checks (including MAX_GEOMETRIC_EXTRA_PAGES cap)
        assertEquals(1, LinearMemory.computeGrowthTargetPages(0, 1, 100))
        assertEquals(4, LinearMemory.computeGrowthTargetPages(2, 3, 100))
        assertEquals(10, LinearMemory.computeGrowthTargetPages(8, 9, 10))
        assertEquals(15, LinearMemory.computeGrowthTargetPages(2, 15, 100))
        assertEquals(80, LinearMemory.computeGrowthTargetPages(64, 65, 80))
        assertEquals(
            20_000 + LinearMemory.MAX_GEOMETRIC_EXTRA_PAGES,
            LinearMemory.computeGrowthTargetPages(20_000, 20_001, LinearMemory.MAX_PAGES),
        )
        assertEquals(LinearMemory.MAX_PAGES, LinearMemory.computeGrowthTargetPages(32_000, 32_001, LinearMemory.MAX_PAGES))

        // Start from 0 pages and grow 1 page at a time up to 64 pages
        val mem = LinearMemory(0, 80, arrayOf(byteArrayOf(1, 2, 3, 4)))
        val other = LinearMemory(1, 1)
        var reallocCount = 0
        var prevArr = mem.backingArray()
        for (p in 0 until 64) {
            assertEquals(p, mem.grow(1))
            val curArr = mem.backingArray()
            if (curArr !== prevArr) {
                reallocCount++
                prevArr = curArr
            }
            val expectedLogicalSize = (p + 1) * LinearMemory.PAGE_SIZE
            assertEquals(expectedLogicalSize.toLong(), mem.byteSize)
            assertTrue(mem.capacityBytes >= expectedLogicalSize)

            // Newly exposed logical page is zero-initialized
            assertEquals(0, mem.loadI32(p * LinearMemory.PAGE_SIZE))
            mem.storeI32(p * LinearMemory.PAGE_SIZE, p + 1234)

            // Logical bounds trap across all bulk and direct operations when physical capacityBytes > byteLength
            if (mem.capacityBytes > expectedLogicalSize) {
                assertThrows<ComponentTrapException> { mem.loadI32(expectedLogicalSize) }
                assertThrows<ComponentTrapException> { mem.storeI32_8(expectedLogicalSize, 1) }
                assertThrows<ComponentTrapException> { mem.readBytes(expectedLogicalSize, 1) }
                assertThrows<ComponentTrapException> { mem.readBytesInto(expectedLogicalSize, ByteArray(1), 0, 1) }
                assertThrows<ComponentTrapException> { mem.writeBytes(expectedLogicalSize, byteArrayOf(1)) }
                assertThrows<ComponentTrapException> { mem.fill(expectedLogicalSize, 0, 1) }
                assertThrows<ComponentTrapException> { mem.copy(expectedLogicalSize, 0, 1) }
                assertThrows<ComponentTrapException> { mem.copy(0, expectedLogicalSize, 1) }
                assertThrows<ComponentTrapException> { mem.copyFrom(other, expectedLogicalSize, 0, 1) }
                assertThrows<ComponentTrapException> { other.copyFrom(mem, 0, expectedLogicalSize, 1) }
                assertThrows<ComponentTrapException> { mem.init(0, expectedLogicalSize, 0, 1) }
                assertThrows<ComponentTrapException> { mem.initFrom(byteArrayOf(1), expectedLogicalSize, 0, 1) }
                assertThrows<ComponentTrapException> { mem.initBytes(expectedLogicalSize, byteArrayOf(1)) }
                assertThrows<IllegalStateException> { mem.fixedBackingArray() }
            }
        }
        // Geometric doubling across 64 pages needs exactly 7 reallocations (1, 2, 4, 8, 16, 32, 64)
        assertEquals(7, reallocCount, "Expected exactly 7 reallocations, got $reallocCount")
        // Verify earlier writes survived reallocations
        for (p in 0 until 64) {
            assertEquals(p + 1234, mem.loadI32(p * LinearMemory.PAGE_SIZE))
        }
        // Grow from 64 -> 65 clamps physical capacity to maxPages (80), not 128
        assertEquals(64, mem.grow(1))
        assertEquals(80 * LinearMemory.PAGE_SIZE, mem.capacityBytes)
        // Growing to exact maxPages (65 + 15 = 80) succeeds; 80 + 1 fails cleanly
        assertEquals(-1, mem.grow(16))
        assertEquals(65, mem.grow(15))
        assertEquals(80, mem.pages())
        assertEquals(-1, mem.grow(1))
        assertEquals(80, mem.pages())

        // OutOfMemoryError during geometric over-allocation falls back to exact requested pages
        val oomFallbackMem = LinearMemory(1, 10)
        val exactFallbackBytes = 2 * LinearMemory.PAGE_SIZE
        val fallbackRes = oomFallbackMem.growWith(1) { cap ->
            if (cap > exactFallbackBytes) throw OutOfMemoryError("simulated OOM on headroom")
            ByteArray(cap)
        }
        assertEquals(1, fallbackRes)
        assertEquals(2, oomFallbackMem.pages())
        assertEquals(exactFallbackBytes, oomFallbackMem.capacityBytes)

        // OutOfMemoryError even on exact allocation returns -1 without changing memory state
        val oomFailRes = oomFallbackMem.growWith(1) { _ ->
            throw OutOfMemoryError("simulated hard OOM")
        }
        assertEquals(-1, oomFailRes)
        assertEquals(2, oomFallbackMem.pages())
        assertEquals(exactFallbackBytes.toLong(), oomFallbackMem.byteSize)
    }

    @Test
    fun `AotComponentRuntime direct lowerString and lowerByteArray observe post-realloc memory growth and preserve error order`() {
        val rt = AotComponentRuntime(emptyArray())
        val mem = LinearMemory(0, 4)

        // Lone surrogates must throw IllegalArgumentException BEFORE invoking cabi_realloc
        var reallocCalls = 0
        val countingRealloc = AotRealloc { _, _, _, _ ->
            reallocCalls++
            0
        }
        val dummyMem = LinearMemory(1, 2)
        for (enc in listOf(StringEncoding.UTF8, StringEncoding.UTF16, StringEncoding.LATIN1_UTF16)) {
            for (bad in listOf("\uD800", "\uDC00", "a\uD800b", "abc\uD800")) {
                assertThrows<IllegalArgumentException> { rt.lowerString(dummyMem, countingRealloc, enc, bad) }
            }
        }
        assertEquals(0, reallocCalls)

        // Each path must re-read mem.backingArray() AFTER alloc(), tested by growing 1 -> 2 pages
        // inside every realloc call and returning ptr = PAGE_SIZE (unallocated in pre-realloc array).
        fun verifySwapOnRealloc(block: (LinearMemory, AotRealloc) -> Unit) {
            val mem = LinearMemory(1, 4)
            val preArr = mem.backingArray()
            val swapRealloc = AotRealloc { _, _, align, size ->
                assertEquals(0, mem.grow(1).let { prev -> if (prev == 1) 0 else -1 })
                val postArr = mem.backingArray()
                assertNotSame(preArr, postArr)
                assertTrue(size <= LinearMemory.PAGE_SIZE)
                val ptr = LinearMemory.PAGE_SIZE
                assertEquals(0, ptr and (align - 1))
                ptr
            }
            block(mem, swapRealloc)
        }

        val sample = "direct-\u00e9-\uD83D\uDE80"
        verifySwapOnRealloc { mem, swapRealloc ->
            val p = rt.lowerString(mem, swapRealloc, StringEncoding.UTF8, sample)
            assertEquals(sample, DirectCanonicalAbi.liftString(mem, DirectCanonicalAbi.unpackPtr(p), DirectCanonicalAbi.unpackLen(p), StringEncoding.UTF8))
        }
        verifySwapOnRealloc { mem, swapRealloc ->
            val p = rt.lowerString(mem, swapRealloc, StringEncoding.UTF16, sample)
            assertEquals(sample, DirectCanonicalAbi.liftString(mem, DirectCanonicalAbi.unpackPtr(p), DirectCanonicalAbi.unpackLen(p), StringEncoding.UTF16))
        }
        val latinOnly = "ascii-\u00ff"
        verifySwapOnRealloc { mem, swapRealloc ->
            val p = rt.lowerString(mem, swapRealloc, StringEncoding.LATIN1_UTF16, latinOnly)
            assertEquals(latinOnly, DirectCanonicalAbi.liftString(mem, DirectCanonicalAbi.unpackPtr(p), DirectCanonicalAbi.unpackLen(p), StringEncoding.LATIN1_UTF16))
        }
        verifySwapOnRealloc { mem, swapRealloc ->
            val p = rt.lowerString(mem, swapRealloc, StringEncoding.LATIN1_UTF16, sample)
            assertEquals(sample, DirectCanonicalAbi.liftString(mem, DirectCanonicalAbi.unpackPtr(p), DirectCanonicalAbi.unpackLen(p), StringEncoding.LATIN1_UTF16))
        }
        val rawBytes = byteArrayOf(0x01, 0x7F, 0x80.toByte(), 0xFF.toByte())
        verifySwapOnRealloc { mem, swapRealloc ->
            val p = rt.lowerByteArray(mem, swapRealloc, rawBytes)
            assertArrayEquals(rawBytes, DirectCanonicalAbi.liftByteArray(mem, DirectCanonicalAbi.unpackPtr(p), DirectCanonicalAbi.unpackLen(p)))
        }

        // Empty string & bytes
        val emptyMem = LinearMemory(1, 2)
        val noopRealloc = AotRealloc { _, _, _, _ -> 0 }
        val emptyUtf8 = rt.lowerString(emptyMem, noopRealloc, StringEncoding.UTF8, "")
        assertEquals("", DirectCanonicalAbi.liftString(emptyMem, DirectCanonicalAbi.unpackPtr(emptyUtf8), DirectCanonicalAbi.unpackLen(emptyUtf8), StringEncoding.UTF8))
        val emptyBytes = rt.lowerByteArray(emptyMem, noopRealloc, ByteArray(0))
        assertArrayEquals(ByteArray(0), DirectCanonicalAbi.liftByteArray(emptyMem, DirectCanonicalAbi.unpackPtr(emptyBytes), DirectCanonicalAbi.unpackLen(emptyBytes)))

        // Direct encoding-specialized lowering pattern (used by DirectAotComponentEmitter):
        // fetching mem.backingArray() / LinearMemory.writeBytesVerified AFTER mem.grow() sees the new array.
        run {
            val growMem = LinearMemory(1, 4)
            val preArr = growMem.backingArray()
            assertEquals(1, growMem.grow(1))
            val postArr = growMem.backingArray()
            assertNotSame(preArr, postArr)
            val ptr = LinearMemory.PAGE_SIZE

            val utf8Len = DirectCanonicalAbi.measureUtf8(sample)
            DirectCanonicalAbi.encodeUtf8Into(sample, growMem.backingArray(), ptr)
            assertEquals(sample, DirectCanonicalAbi.liftString(growMem, ptr, utf8Len, StringEncoding.UTF8))

            val utf16ByteLen = DirectCanonicalAbi.measureUtf16(sample)
            DirectCanonicalAbi.encodeUtf16LeInto(sample, growMem.backingArray(), ptr + 64)
            assertEquals(sample, DirectCanonicalAbi.liftString(growMem, ptr + 64, sample.length, StringEncoding.UTF16))
            assertTrue(utf16ByteLen == 2 * sample.length)

            assertTrue(DirectCanonicalAbi.isLatin1AndValidate(latinOnly))
            DirectCanonicalAbi.encodeLatin1Into(latinOnly, growMem.backingArray(), ptr + 128)
            assertEquals(latinOnly, DirectCanonicalAbi.liftString(growMem, ptr + 128, latinOnly.length, StringEncoding.LATIN1_UTF16))

            val checkedLen = DirectCanonicalAbi.checkLowerListLength(rawBytes.size, 1)
            growMem.writeBytesVerified(ptr + 256, rawBytes, 0, checkedLen)
            assertArrayEquals(rawBytes, DirectCanonicalAbi.liftByteArray(growMem, ptr + 256, checkedLen))
        }
    }

    @Test
    fun `AotOps Bounded overloads enforce logical byteLength below physical array length`() {
        val physical = ByteArray(2 * LinearMemory.PAGE_SIZE)
        val logicalLen = 64
        // Poison bytes beyond logical length to confirm they cannot be accessed
        for (i in logicalLen until physical.size) physical[i] = 0x5A

        AotOps.storeI32_8Bounded(0, 0x81, physical, logicalLen)
        assertEquals(-127, AotOps.loadI32_8sBounded(0, physical, logicalLen))
        assertEquals(0x81, AotOps.loadI32_8uBounded(0, physical, logicalLen))
        AotOps.storeI32_8Bounded(1, 0x7E, physical, 1, logicalLen)
        assertEquals(0x7E, AotOps.loadI32_8uBounded(1, physical, 1, logicalLen))

        AotOps.storeI32_16Bounded(4, 0x8002, physical, logicalLen)
        assertEquals(-32766, AotOps.loadI32_16sBounded(4, physical, logicalLen))
        assertEquals(0x8002, AotOps.loadI32_16uBounded(4, physical, logicalLen))
        AotOps.storeI32_16Bounded(4, 0x1234, physical, 2, logicalLen)
        assertEquals(0x1234, AotOps.loadI32_16uBounded(4, physical, 2, logicalLen))

        AotOps.storeI32Bounded(8, -0x123456, physical, logicalLen)
        assertEquals(-0x123456, AotOps.loadI32Bounded(8, physical, logicalLen))
        AotOps.storeI32Bounded(8, 0xCAFE_BABE.toInt(), physical, 4, logicalLen)
        assertEquals(0xCAFE_BABE.toInt(), AotOps.loadI32Bounded(8, physical, 4, logicalLen))

        AotOps.storeI64_8Bounded(16, 0xFE, physical, logicalLen)
        assertEquals(-2L, AotOps.loadI64_8sBounded(16, physical, logicalLen))
        assertEquals(0xFEL, AotOps.loadI64_8uBounded(16, physical, logicalLen))
        AotOps.storeI64_16Bounded(18, 0x9001, physical, logicalLen)
        assertEquals(-28671L, AotOps.loadI64_16sBounded(18, physical, logicalLen))
        assertEquals(0x9001L, AotOps.loadI64_16uBounded(18, physical, logicalLen))
        AotOps.storeI64_32Bounded(24, 0x89AB_CDEFL, physical, logicalLen)
        assertEquals(0xFFFF_FFFF_89AB_CDEFuL.toLong(), AotOps.loadI64_32sBounded(24, physical, logicalLen))
        assertEquals(0x89AB_CDEFL, AotOps.loadI64_32uBounded(24, physical, logicalLen))

        val f32NaN = java.lang.Float.intBitsToFloat(0x7fc0_1111)
        AotOps.storeF32Bounded(32, f32NaN, physical, logicalLen)
        assertEquals(0x7fc0_1111, java.lang.Float.floatToRawIntBits(AotOps.loadF32Bounded(28, physical, 4, logicalLen)))

        val f64NaN = java.lang.Double.longBitsToDouble(0x7ff8_2222_3333_4444L)
        AotOps.storeF64Bounded(logicalLen - 8, f64NaN, physical, logicalLen)
        assertEquals(0x7ff8_2222_3333_4444L, java.lang.Double.doubleToRawLongBits(AotOps.loadF64Bounded(logicalLen - 16, physical, 8, logicalLen)))

        AotOps.storeI64Bounded(logicalLen - 16, 0x1122_3344_5566_7788L, physical, 8, logicalLen)
        assertEquals(0x1122_3344_5566_7788L, AotOps.loadI64Bounded(logicalLen - 8, physical, logicalLen))

        // Out-of-bounds right at logicalLen must trap despite physical array having 128 KiB
        assertThrows<ComponentTrapException> { AotOps.loadI32_8uBounded(logicalLen, physical, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.loadI32Bounded(logicalLen - 3, physical, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.loadI32Bounded(logicalLen - 8, physical, 5, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.storeI64Bounded(logicalLen - 7, 1L, physical, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.loadI32Bounded(-1, physical, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.loadI32Bounded(Int.MIN_VALUE, physical, logicalLen) }
        assertThrows<ComponentTrapException> { AotOps.storeI32Bounded(0x7000_0000, 1, physical, 0x7000_0000, logicalLen) }
    }

    @Test
    fun `AotComponentRuntime enterDirectNoSync and exitDirectNoSync enforce reentrancy, trap poison, close, and single onPoison`() {
        var poisonNotifications = 0
        val rt = object : AotComponentRuntime(emptyArray()) {
            override fun onPoison() {
                poisonNotifications++
            }
        }

        // Normal call cycle leaves guard clean.
        rt.enterDirectNoSync()
        assertTrue(rt.guard.entered)
        val value = rt.guardGuest { 40 + 2 }
        assertEquals(42, value)
        rt.exitDirectNoSync()
        assertEquals(0, rt.guard.stateFlags)
        assertEquals(0, poisonNotifications)

        // Reentry via enterDirectNoSync traps, poisons, and calls onPoison once.
        rt.enterDirectNoSync()
        val reentryTrap = assertThrows<ComponentTrapException> {
            try {
                rt.enterDirectNoSync()
            } finally {
                rt.exitDirectNoSync()
            }
        }
        assertTrue("reenter" in (reentryTrap.message ?: ""))
        assertFalse(rt.guard.entered)
        assertTrue(rt.guard.poisoned != null)
        assertEquals(1, poisonNotifications)
        assertThrows<ComponentTrapException> { rt.enterDirectNoSync() }
        assertEquals(1, poisonNotifications)

        // Trap via guardGuest poisons and calls onPoison once, preserved across exitDirectNoSync.
        var trapPoisonCount = 0
        val rtTrap = object : AotComponentRuntime(emptyArray()) {
            override fun onPoison() {
                trapPoisonCount++
            }
        }
        rtTrap.enterDirectNoSync()
        assertThrows<ComponentTrapException> {
            try {
                rtTrap.guardGuest {
                    @Suppress("DIVISION_BY_ZERO")
                    1 / 0
                }
            } finally {
                rtTrap.exitDirectNoSync()
            }
        }
        assertFalse(rtTrap.guard.entered)
        assertTrue(rtTrap.guard.poisoned != null)
        assertEquals(1, trapPoisonCount)
        assertThrows<ComponentTrapException> { rtTrap.enterDirectNoSync() }
        assertEquals(1, trapPoisonCount)

        // Closing during an active call preserves closed across exitDirectNoSync and rejects subsequent entry.
        var closePoisonCount = 0
        val rtClose = object : AotComponentRuntime(emptyArray()) {
            override fun onPoison() {
                closePoisonCount++
            }
        }
        rtClose.enterDirectNoSync()
        try {
            rtClose.close()
            assertTrue(rtClose.guard.closed)
            assertTrue(rtClose.guard.entered)
        } finally {
            rtClose.exitDirectNoSync()
        }
        assertFalse(rtClose.guard.entered)
        assertTrue(rtClose.guard.closed)
        assertEquals(0, closePoisonCount)
        val closedErr = assertThrows<IllegalStateException> { rtClose.enterDirectNoSync() }
        assertFalse(closedErr is ComponentTrapException)
        assertEquals(0, closePoisonCount)

        // enterDirect / exitDirect unwinds syncCallStack and preserves FLAG_POISONED across exitDirect.
        var syncPoisonCount = 0
        val rtSync = object : AotComponentRuntime(emptyArray()) {
            override fun onPoison() {
                syncPoisonCount++
            }
        }
        val depth = rtSync.enterDirect()
        assertEquals(0, depth)
        rtSync.enterSyncCall()
        assertThrows<ComponentTrapException> {
            try {
                rtSync.guardGuest {
                    @Suppress("DIVISION_BY_ZERO")
                    1 / 0
                }
            } finally {
                rtSync.exitDirect(depth)
            }
        }
        assertFalse(rtSync.guard.entered)
        assertTrue(rtSync.guard.poisoned != null)
        assertEquals(1, syncPoisonCount)
        assertThrows<IllegalStateException> { rtSync.exitSyncCall() } // syncCallStack was unwound by exitDirect
        assertThrows<ComponentTrapException> { rtSync.enterDirect() }
    }

    @Test
    fun `LinearMemory verified direct helpers round-trip 16, 32, and 64 bit values`() {
        val mem = LinearMemory(1, 1)
        val data = mem.backingArray()
        LinearMemory.writeI16Verified(data, 0, -12345)
        LinearMemory.writeI16Verified(data, 2, 0xBEEF)
        LinearMemory.writeI32Verified(data, 4, Int.MIN_VALUE)
        LinearMemory.writeI32Verified(data, 8, 0x1234_5678)
        LinearMemory.writeI64Verified(data, 16, Long.MIN_VALUE + 0x0102_0304_0506_0708L)

        assertEquals(-12345, LinearMemory.readI16SVerified(data, 0))
        assertEquals((-12345) and 0xFFFF, LinearMemory.readI16UVerified(data, 0))
        assertEquals(0xBEEF, LinearMemory.readI16UVerified(data, 2))
        assertEquals(0xBEEF.toShort().toInt(), LinearMemory.readI16SVerified(data, 2))
        assertEquals(Int.MIN_VALUE, LinearMemory.readI32Verified(data, 4))
        assertEquals(0x1234_5678, LinearMemory.readI32Verified(data, 8))
        assertEquals(Long.MIN_VALUE + 0x0102_0304_0506_0708L, LinearMemory.readI64Verified(data, 16))
        // Matches checked LinearMemory reads on the same addresses.
        assertEquals(mem.loadI32(4), LinearMemory.readI32Verified(data, 4))
        assertEquals(mem.loadI64(16), LinearMemory.readI64Verified(data, 16))
    }

    @Test
    fun `AotDispatchSupport caches signatures and dispatches raw Host and RawCallableCoreModule calls`() {
        // 0-arg host trampoline reuses EMPTY_LONGS without allocating input arrays.
        var observedZeroArgArray: LongArray? = null
        val zeroHost = FuncRef.host("()V", HostTrampoline { args ->
            observedZeroArgArray = args
            null
        })
        assertNull(AotDispatchSupport.invokeExternal(zeroHost, emptyArray()))
        assertSame(AotDispatchSupport.EMPTY_LONGS, observedZeroArgArray)
        observedZeroArgArray = null
        assertNull(AotDispatchSupport.invokeExternalRaw(zeroHost, AotDispatchSupport.EMPTY_LONGS, 0))
        assertSame(AotDispatchSupport.EMPTY_LONGS, observedZeroArgArray)

        // Multi-type host trampoline via raw path preserves float/double raw bits and validates result count.
        val nanF32Bits = 0x7FC0_1234
        val nanF64Bits = 0x7FF8_0123_4567_89ABuL.toLong()
        val mixedHost = FuncRef.host("(IJFD)FD", HostTrampoline { args ->
            assertEquals(7L, args[0])
            assertEquals(-9L, args[1])
            assertEquals(nanF32Bits, args[2].toInt())
            assertEquals(nanF64Bits, args[3])
            longArrayOf(args[2], args[3])
        })
        val mixedRes = AotDispatchSupport.invokeExternalRaw(
            mixedHost,
            longArrayOf(7L, -9L, nanF32Bits.toLong(), nanF64Bits),
            2,
        )!!
        assertEquals(nanF32Bits, mixedRes[0].toInt())
        assertEquals(nanF64Bits, mixedRes[1])
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternalRaw(mixedHost, longArrayOf(7L, -9L, nanF32Bits.toLong(), nanF64Bits), 1)
        }

        // RawCallableCoreModule bypasses invokeIndirect completely.
        val rawCore = object : RawCallableCoreModule {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? =
                throw AssertionError("invokeIndirect must not be called for RawCallableCoreModule")

            override fun invokeRaw(funcIndex: Int, args: LongArray): LongArray? =
                longArrayOf(funcIndex.toLong() + args[0] + args[1])
        }
        val rawRef = FuncRef.core(rawCore, 3, "(II)I")
        assertEquals(13L, AotDispatchSupport.invokeExternalRaw(rawRef, longArrayOf(4L, 6L), 1)!!.single())

        // Non-raw CoreModuleInstance falls back via cached signature parsing.
        var indirectCalls = 0
        val plainCore = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? {
                indirectCalls++
                return arrayOf((args[0] as Int) * 3, (args[1] as Long) + 1L)
            }
        }
        val plainRef = FuncRef.core(plainCore, 2, "(IJ)IJ")
        val fallback1 = AotDispatchSupport.invokeExternalRaw(plainRef, longArrayOf(5L, 10L), 2)!!
        val fallback2 = AotDispatchSupport.invokeExternalRaw(plainRef, longArrayOf(7L, 20L), 2)!!
        assertEquals(2, indirectCalls)
        assertEquals(listOf(15L, 11L), fallback1.toList())
        assertEquals(listOf(21L, 21L), fallback2.toList())

        // Void CoreModuleInstance fallback and error cases for malformed/unsupported signatures.
        val voidCore = object : CoreModuleInstance {
            override fun invokeIndirect(funcIndex: Int, args: Array<Any?>): Array<Any?>? = null
        }
        assertNull(AotDispatchSupport.invokeExternalRaw(FuncRef.core(voidCore, 0, "()V"), AotDispatchSupport.EMPTY_LONGS, 0))
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternal(FuncRef.host("", HostTrampoline { null }), emptyArray())
        }
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternal(FuncRef.host("(X)I", HostTrampoline { null }), arrayOf(1))
        }
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternal(FuncRef.host("(I)VV", HostTrampoline { null }), arrayOf(1))
        }
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternal(FuncRef.host("(II)I", HostTrampoline { null }), arrayOf(1))
        }
        assertThrows<IllegalStateException> {
            AotDispatchSupport.invokeExternalRaw(FuncRef.core(voidCore, 0, "(R)V"), longArrayOf(1L), 0)
        }
    }

    @Test
    fun `async AotComponentBackend invokes onPoison and abandons store on may_leave violation in resourceNew and resourceDrop (#270)`() {
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = null, async = false)
        val tableDesc = AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0)
        for (op in listOf("new", "drop")) {
            val rt = AotComponentBackend(
                imports = null,
                resourceTables = arrayOf(tableDesc),
                usesAsync = true,
            ).apply {
                registerOptions(0, opts)
                setExports(
                    arrayOf(
                        AotExportDesc(
                            instance = null,
                            name = "violate",
                            type = FuncType(emptyList(), emptyList()),
                            options = opts,
                            optionsIndex = 0,
                            func = AotCoreFunction {
                                val h = if (op == "drop") resourceNew(0, 123) else 0
                                guard.withoutLeaving {
                                    if (op == "new") resourceNew(0, 1) else resourceDrop(0, h)
                                }
                                null
                            },
                        ),
                    ),
                )
            }
            assertThrows<ComponentTrapException>("may_leave violation in resource.$op must trap") {
                rt.invoke(rt.resolve("violate"), WitWriter().toReader())
            }
            assertTrue(rt.async!!.store.abandoned, "onPoison must call async.abandon() on resource.$op may_leave trap")
            assertThrows<ComponentTrapException> { rt.resolve("violate") }
            rt.close()
        }
    }

    @Test
    fun `AotComponentBackend rejects invalid retPtr before calling host import (#281) and detects async dropResource reentry (#279)`() {
        val mem = LinearMemory(1, 2)
        val opts = AotCanonOptions(StringEncoding.UTF8, instance = 0, memoryIndex = 0, async = false).apply {
            memory = mem
        }
        var hostCalls = 0
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(name: String): WitHostFunction? = WitHostFunction { _, r ->
                hostCalls++
                r.int(1); r.int(2)
            }
        }
        val rt = AotComponentBackend(
            imports = dispatcher,
            resourceTables = emptyArray(),
            usesAsync = false,
            importDescs = arrayOf(AotImportDesc(0, "env#pair")),
        ).apply {
            registerOptions(0, opts)
            registerMemory(0, mem)
        }
        val pairType = FuncType(emptyList(), listOf(WitType.S32, WitType.S32))
        assertThrows<ComponentTrapException> { rt.callHost("env#pair", pairType, opts, longArrayOf(2L)) } // misaligned
        assertThrows<ComponentTrapException> { rt.callHost("env#pair", pairType, opts, longArrayOf(65_536L)) } // OOB
        assertEquals(0, hostCalls)
        rt.close()

        // #279: dropResource from inside a guest thread on an async component with a destructor poisons and abandons.
        val resDesc = AotResourceTableDesc(index = 0, resource = 0, imported = false, instance = 0, definedInInstance = 0)
        var dtorCalls = 0
        lateinit var asyncRt: AotComponentBackend
        asyncRt = AotComponentBackend(
            imports = object : WitHostImportDispatcher {
                override fun hostFunction(name: String): WitHostFunction? = WitHostFunction { a, _ ->
                    asyncRt.dropResource(a.int())
                }
            },
            resourceTables = arrayOf(resDesc),
            usesAsync = true,
            importDescs = arrayOf(AotImportDesc(0, "env#drop-now")),
        ).apply {
            registerOptions(0, opts)
            registerMemory(0, mem)
            registerResourceDtor(0, AotResourceDtor { dtorCalls++ })
            setExports(
                arrayOf(
                    AotExportDesc(
                        instance = null,
                        name = "make",
                        type = FuncType(emptyList(), listOf(WitType.Own(0))),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { longArrayOf(resourceNew(0, 77).toLong()) },
                    ),
                    AotExportDesc(
                        instance = null,
                        name = "reenter-drop",
                        type = FuncType(listOf("h" to WitType.S32), emptyList()),
                        options = opts,
                        optionsIndex = 0,
                        func = AotCoreFunction { a ->
                            callHostAsyncAware(0, FuncType(listOf("h" to WitType.S32), emptyList()), 0, a)
                        },
                    ),
                ),
            )
        }
        val handle = asyncRt.invoke(asyncRt.resolve("make"), WitWriter().toReader()).int()
        assertThrows<ComponentTrapException> {
            asyncRt.invoke(asyncRt.resolve("reenter-drop"), WitWriter().apply { int(handle) }.toReader())
        }
        assertEquals(0, dtorCalls)
        assertTrue(asyncRt.async!!.store.abandoned)
        asyncRt.close()

        // #278: DirectResourceContext.liftBorrow tracks numLends, transfers to takeGuestLenders, and releases.
        val importedDesc = AotResourceTableDesc(index = 0, resource = 0, imported = true, instance = 0, definedInInstance = -1)
        val borrowRt = AotComponentBackend(imports = null, resourceTables = arrayOf(importedDesc), usesAsync = true)
        val h = borrowRt.resourceNew(0, 55)
        val rc = borrowRt.newResourceContext(AbiDirection.GUEST_TO_HOST)
        assertEquals(55, rc.liftBorrow(0, h))
        assertThrows<ComponentTrapException> { borrowRt.resourceDrop(0, h) }
        val transferred = ArrayList<wasm2kt.runtime.canonical.ResourceHandle>()
        rc.takeGuestLenders { transferred.add(it) }
        assertEquals(1, transferred.size)
        assertEquals(1, transferred[0].numLends)
        rc.releaseLends()
        assertEquals(1, transferred[0].numLends) // already moved to external scope
        transferred[0].numLends--
        borrowRt.resourceDrop(0, h)
        borrowRt.close()
    }
}
