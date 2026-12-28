@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.canonical

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.ComponentExitException
import wasm2kt.runtime.ComponentTrapException
import wasm2kt.runtime.WitWriter
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CanonicalRuntimeTest {
    private class ArrayCanonicalMemory(pages: Int) : CanonicalMemory {
        private val data = ByteArray(pages * 65_536)
        override val byteSize: Long get() = data.size.toLong()

        override fun readByte(addr: Int): Byte = data[addr]
        override fun readShort(addr: Int): Short =
            ((data[addr].toInt() and 0xFF) or (data[addr + 1].toInt() shl 8)).toShort()

        override fun readInt(addr: Int): Int =
            (data[addr].toInt() and 0xFF) or
                ((data[addr + 1].toInt() and 0xFF) shl 8) or
                ((data[addr + 2].toInt() and 0xFF) shl 16) or
                (data[addr + 3].toInt() shl 24)

        override fun readLong(addr: Int): Long =
            (readInt(addr).toLong() and 0xFFFF_FFFFL) or (readInt(addr + 4).toLong() shl 32)

        override fun readBytes(addr: Int, len: Int): ByteArray =
            if (len == 0) ByteArray(0) else data.copyOfRange(addr, addr + len)

        override fun readBytesInto(addr: Int, dst: ByteArray, dstOffset: Int, len: Int) {
            if (len > 0) System.arraycopy(data, addr, dst, dstOffset, len)
        }

        override fun writeByte(addr: Int, value: Byte) {
            data[addr] = value
        }

        override fun writeShort(addr: Int, value: Short) {
            data[addr] = value.toByte()
            data[addr + 1] = (value.toInt() ushr 8).toByte()
        }

        override fun writeInt(addr: Int, value: Int) {
            data[addr] = value.toByte()
            data[addr + 1] = (value ushr 8).toByte()
            data[addr + 2] = (value ushr 16).toByte()
            data[addr + 3] = (value ushr 24).toByte()
        }

        override fun writeLong(addr: Int, value: Long) {
            writeInt(addr, value.toInt())
            writeInt(addr + 4, (value ushr 32).toInt())
        }

        override fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, len: Int) {
            if (len > 0) System.arraycopy(src, srcOffset, data, addr, len)
        }
    }

    private fun testContext(mem: CanonicalMemory, enc: StringEncoding = StringEncoding.UTF8): AbiContext =
        object : AbiContext {
            private var bump = 64
            override val memory: CanonicalMemory = mem
            override val encoding: StringEncoding = enc
            override fun realloc(align: Int, size: Int): Int {
                val aligned = (bump + align - 1) / align * align
                bump = aligned + size
                return aligned
            }

            override fun lowerOwn(table: Int, id: Int): Int = id + 100
            override fun lowerBorrow(table: Int, id: Int): Int = id + 200
            override fun liftOwn(table: Int, handle: Int): Int = handle - 100
            override fun liftBorrow(table: Int, handle: Int): Int = handle - 200
        }

    @Test
    fun `WitType layout and Unsupported semantics work without Chicory or serialization`() {
        val v = WitType.Variant(
            WitType.VariantKind.VARIANT,
            listOf("a" to WitType.F32, "b" to WitType.S64, "c" to null),
        )
        assertEquals(1, v.discSize)
        assertEquals(8, v.payloadOffset)
        assertEquals(16, v.size)
        assertEquals(8, v.align)
        assertEquals(listOf(CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I64), v.flat)

        val f33 = WitType.Flags((1..33).map { "f$it" })
        assertEquals(8, f33.size)
        assertEquals(4, f33.align)
        assertEquals(listOf(CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I32), f33.flat)

        val bad = WitType.Unsupported("map")
        assertThrows<UnsupportedWitTypeException> { bad.size }
        assertThrows<UnsupportedOperationException> { bad.flat }
    }

    @Test
    fun `Lowerer and Lifter roundtrip strings, records, lists, and canonicalize NaN`() {
        for (enc in listOf(StringEncoding.UTF8, StringEncoding.UTF16, StringEncoding.LATIN1_UTF16)) {
            val mem = ArrayCanonicalMemory(1)
            val cx = testContext(mem, enc)
            val rec = WitType.Record(
                listOf(
                    "s" to WitType.Str,
                    "f" to WitType.F32,
                    "d" to WitType.F64,
                    "xs" to WitType.ListOf(WitType.U16),
                ),
            )
            val writer = WitWriter().apply {
                string("hello-é-🎌")
                int(0x7fc0_1234) // non-canonical f32 NaN
                long(0x7ff8_0000_0000_5678L) // non-canonical f64 NaN
                length(3)
                short(10)
                short(20)
                short(30)
            }
            val ptr = Lowerer(cx, writer.toReader()).storeTuple(WitType.Tuple(listOf(rec)))
            val out = WitWriter()
            Lifter(cx, out).loadTuple(ptr, WitType.Tuple(listOf(rec)))
            val r = out.toReader()
            assertEquals("hello-é-🎌", r.string())
            assertEquals(CanonicalAbi.CANONICAL_FLOAT32_NAN, r.int())
            assertEquals(CanonicalAbi.CANONICAL_FLOAT64_NAN, r.long())
            assertEquals(3, r.length())
            assertEquals(10, r.short().toInt())
            assertEquals(20, r.short().toInt())
            assertEquals(30, r.short().toInt())
            assertEquals(0, r.remaining)
        }
    }

    @Test
    fun `Transcoder copies and validates strings via CanonicalMemory`() {
        val from = ArrayCanonicalMemory(1)
        val to = ArrayCanonicalMemory(1)
        val utf8 = "abc-日本語".encodeToByteArray()
        from.writeBytes(0, utf8)
        assertNull(Transcoder(TranscodeOp.UTF8_TO_UTF8, from, to).apply(longArrayOf(0, utf8.size.toLong(), 0)))
        assertArrayEquals(utf8, to.readBytes(0, utf8.size))

        from.writeBytes(0, byteArrayOf(0xFF.toByte()))
        assertThrows<ComponentTrapException> {
            Transcoder(TranscodeOp.UTF8_TO_UTF8, from, to).apply(longArrayOf(0, 1, 0))
        }
    }

    @Test
    fun `HandleTable, ResourceTable, and BorrowScope preserve single index space and reuse freed slots`() {
        val handles = HandleTable()
        val scope = object : BorrowScope {
            override var numBorrows: Int = 0
        }
        val t0 = ResourceTable(handles, 0)
        val t1 = ResourceTable(handles, 1)

        val h1 = t0.insert(42, own = true)
        val h2 = t1.insert(99, own = false, scope = scope)
        scope.numBorrows++
        assertEquals(1, h1)
        assertEquals(2, h2)
        assertEquals(42, t0.rep(h1))
        assertNull(t1.slotOrNull(h1))
        assertEquals(99, t1.rep(h2))
        assertSame(scope, t1.slotOrNull(h2)?.borrowScope)

        val removed = t1.remove(h2)
        removed.borrowScope?.let { it.numBorrows-- }
        assertEquals(0, scope.numBorrows)
        val h3 = t0.insert(77)
        assertEquals(h2, h3) // LIFO reuse
        assertThrows<ComponentTrapException> { handles.get(0) }
        assertThrows<ComponentTrapException> { t0.rep(999) }
    }

    @Test
    fun `ComponentGuard maps Wasm traps and preserves host import exception types`() {
        val g1 = ComponentGuard()
        var poisonedCount = 0
        assertThrows<ComponentTrapException> {
            g1.guest(onPoison = { poisonedCount++ }) {
                @Suppress("DIVISION_BY_ZERO")
                1 / 0
            }
        }
        assertEquals(1, poisonedCount)
        assertThrows<ComponentTrapException> { g1.checkUsable() }

        val g2 = ComponentGuard()
        assertThrows<ComponentTrapException> {
            g2.guest { throw StackOverflowError("deep") }
        }
        assertThrows<ComponentTrapException> { g2.checkUsable() }

        class CustomHostException(msg: String) : RuntimeException(msg)
        val g3 = ComponentGuard()
        val hostErr = assertThrows<CustomHostException> {
            g3.guest {
                g3.hostImport { throw CustomHostException("boom") }
            }
        }
        assertEquals("boom", hostErr.message)
        assertThrows<ComponentTrapException> { g3.checkUsable() }

        // Host ArithmeticException through hostImport keeps its ArithmeticException type (not ComponentTrapException).
        val g4 = ComponentGuard()
        val hostArith = assertThrows<ArithmeticException> {
            g4.guest {
                g4.hostImport { throw ArithmeticException("host divide") }
            }
        }
        assertEquals(ArithmeticException::class.java, hostArith.javaClass)
        assertThrows<ComponentTrapException> { g4.checkUsable() }

        // ComponentExitException sets isExit poison message.
        val g5 = ComponentGuard()
        val exit = assertThrows<ComponentExitException> {
            g5.guest { g5.hostImport { throw ComponentExitException(7) } }
        }
        assertEquals(7, exit.statusCode)
        val afterExit = assertThrows<ComponentTrapException> { g5.checkUsable() }
        assertTrue("already exited" in afterExit.message!!)

        // HostValueException does not poison.
        val g6 = ComponentGuard()
        assertThrows<IllegalArgumentException> {
            g6.guest { throw HostValueException(IllegalArgumentException("bad host arg")) }
        }
        g6.checkUsable()

        // StackOverflowError inside hostImport maps to ComponentTrapException and poisons.
        val g7 = ComponentGuard()
        assertThrows<ComponentTrapException> {
            g7.guest {
                g7.hostImport { throw StackOverflowError("deep host recursion") }
            }
        }
        assertThrows<ComponentTrapException> { g7.checkUsable() }

        // enter rejects closed/poisoned instances and enforces may_enter, resetting entered in finally.
        val g8 = ComponentGuard()
        g8.enter("ok") {
            assertTrue(g8.entered)
        }
        assertFalse(g8.entered)
        assertThrows<ComponentTrapException> {
            g8.enter("outer") {
                g8.enter("inner") { }
            }
        }
        assertFalse(g8.entered)
        assertThrows<ComponentTrapException> { g8.enter("after") { } }
    }

    @Test
    fun `ComponentGuard stateFlags preserves poisoned and closed across clearEntered and classifies cold failures`() {
        val g = ComponentGuard()
        assertEquals(0, g.stateFlags)
        assertFalse(g.closed)
        assertNull(g.poisoned)
        assertFalse(g.entered)

        g.entered = true
        assertEquals(ComponentGuard.FLAG_ENTERED, g.stateFlags)
        assertTrue(g.entered)
        g.entered = false
        assertEquals(0, g.stateFlags)

        // Trap + poison while entered: clearEntered() must preserve FLAG_POISONED.
        var poisonCalls = 0
        assertThrows<ComponentTrapException> {
            g.enter("trapDuringEnter", onPoison = { poisonCalls++ }) {
                assertTrue(g.entered)
                g.guest(onPoison = { poisonCalls++ }) {
                    @Suppress("DIVISION_BY_ZERO")
                    1 / 0
                }
            }
        }
        assertEquals(1, poisonCalls)
        assertFalse(g.entered)
        assertTrue(g.poisoned != null)
        assertEquals(ComponentGuard.FLAG_POISONED, g.stateFlags)
        assertThrows<ComponentTrapException> { g.checkUsable() }

        // Close while entered: clearEntered() must preserve FLAG_CLOSED.
        val gClose = ComponentGuard()
        gClose.enter("closeDuringEnter") {
            gClose.closed = true
            assertTrue(gClose.entered)
            assertTrue(gClose.closed)
            assertEquals(ComponentGuard.FLAG_ENTERED or ComponentGuard.FLAG_CLOSED, gClose.stateFlags)
        }
        assertFalse(gClose.entered)
        assertTrue(gClose.closed)
        assertEquals(ComponentGuard.FLAG_CLOSED, gClose.stateFlags)
        assertThrows<IllegalStateException> { gClose.checkUsable() }
        assertThrows<IllegalStateException> { gClose.enter("afterClose") { } }

        // failGuest cold path exception classification and single onPoison notification.
        class HostBoom(msg: String) : IllegalArgumentException(msg)
        val gHost = ComponentGuard()
        var hostPoison = 0
        val thrownHost = assertThrows<HostBoom> {
            gHost.failGuest(HostImportException(HostBoom("host boom")), onPoison = { hostPoison++ })
        }
        assertEquals("host boom", thrownHost.message)
        assertEquals(1, hostPoison)
        assertThrows<ComponentTrapException> { gHost.checkUsable() }
        // Already poisoned: second failGuest does not fire onPoison again.
        assertThrows<ComponentTrapException> {
            gHost.failGuest(ArithmeticException("/ by zero"), onPoison = { hostPoison++ })
        }
        assertEquals(1, hostPoison)

        // HostValueException does not poison and does not call onPoison.
        val gVal = ComponentGuard()
        var valPoison = 0
        val badArg = assertThrows<IllegalStateException> {
            gVal.failGuest(HostValueException(IllegalStateException("bad val")), onPoison = { valPoison++ })
        }
        assertEquals("bad val", badArg.message)
        assertEquals(0, valPoison)
        assertEquals(0, gVal.stateFlags)
        gVal.checkUsable()

        // StackOverflowError and ComponentExitException through failGuest.
        val gStack = ComponentGuard()
        assertThrows<ComponentTrapException> { gStack.failGuest(StackOverflowError("stack")) }
        assertTrue(gStack.poisoned?.isExit == false)

        val gTrap = ComponentGuard()
        val trap = ComponentTrapException("explicit trap")
        assertSame(trap, assertThrows<ComponentTrapException> { gTrap.failGuest(trap) })
        assertTrue(gTrap.poisoned?.isExit == false)

        val gExit = ComponentGuard()
        val exitEx = assertThrows<ComponentExitException> { gExit.failGuest(ComponentExitException(9)) }
        assertEquals(9, exitEx.statusCode)
        assertTrue(gExit.poisoned?.isExit == true)
        assertTrue("already exited" in assertThrows<ComponentTrapException> { gExit.checkUsable() }.message!!)
    }

    @Test
    fun `PlanAsyncRules classifies sync adapter kinds and async indicators consistently`() {
        assertTrue(PlanAsyncRules.SYNC_ADAPTER_KINDS.containsAll(
            listOf("resource-transfer-own", "resource-transfer-borrow", "enter-sync-call", "exit-sync-call"),
        ))
        assertFalse(PlanAsyncRules.isAsyncTrampolineKind("lower-import"))
        assertFalse(PlanAsyncRules.isAsyncTrampolineKind("enter-sync-call"))
        assertTrue(PlanAsyncRules.isAsyncTrampolineKind("task-return"))

        assertFalse(
            PlanAsyncRules.usesAsync(
                trampolineKinds = listOf("lower-import", "resource-transfer-own", "transcode"),
                hasAsyncOptionOrCallback = false,
                hasAsyncExport = false,
                hasExtractCallback = false,
            ),
        )
        assertTrue(
            PlanAsyncRules.usesAsync(
                trampolineKinds = listOf("task-return"),
                hasAsyncOptionOrCallback = false,
                hasAsyncExport = false,
                hasExtractCallback = false,
            ),
        )
        assertTrue(
            PlanAsyncRules.usesAsync(
                trampolineKinds = emptyList(),
                hasAsyncOptionOrCallback = true,
                hasAsyncExport = false,
                hasExtractCallback = false,
            ),
        )
        assertTrue(
            PlanAsyncRules.usesAsync(
                trampolineKinds = emptyList(),
                hasAsyncOptionOrCallback = false,
                hasAsyncExport = false,
                hasExtractCallback = false,
                hasStreamTables = true,
            ),
        )
        assertTrue(
            PlanAsyncRules.usesAsync(
                trampolineKinds = emptyList(),
                hasAsyncOptionOrCallback = false,
                hasAsyncExport = false,
                hasExtractCallback = false,
                hasFutureTables = true,
            ),
        )
        assertTrue(
            PlanAsyncRules.usesAsync(
                trampolineKinds = emptyList(),
                hasAsyncOptionOrCallback = false,
                hasAsyncExport = false,
                hasExtractCallback = false,
                hasErrorContextTables = true,
            ),
        )
    }

    @Test
    fun `runtime-canonical loads without Chicory or kotlinx serialization on the classpath`() {
        val loader = CanonicalMemory::class.java.classLoader
        assertThrows<ClassNotFoundException> { Class.forName("com.dylibso.chicory.runtime.Memory", false, loader) }
        assertThrows<ClassNotFoundException> { Class.forName("kotlinx.serialization.json.Json", false, loader) }
    }

    @Test
    fun `Lowerer and Lifter enforce UTF-16 string byte limit and zero-sized list limits (#280)`() {
        val mem = ArrayCanonicalMemory(1)
        val cx = testContext(mem, StringEncoding.UTF16)
        val unitsOver = (CanonicalAbi.MAX_STRING_BYTE_LENGTH / 2 + 1).toInt()
        val buf = ByteArray(4 + unitsOver)
        buf[0] = unitsOver.toByte()
        buf[1] = (unitsOver ushr 8).toByte()
        buf[2] = (unitsOver ushr 16).toByte()
        buf[3] = (unitsOver ushr 24).toByte()
        buf.fill('a'.code.toByte(), 4, buf.size)
        // UTF16 path rejects byteLen = 2 * unitsOver > MAX_STRING_BYTE_LENGTH before realloc.
        assertThrows<IllegalArgumentException> {
            Lowerer(cx, wasm2kt.runtime.WitReader(buf)).lowerFlat(WitType.Str, LongArray(2), 0)
        }
        // LATIN1_UTF16 path rejects non-Latin-1 string whose UTF-16 byteLen exceeds MAX_STRING_BYTE_LENGTH.
        val cxCompact = testContext(mem, StringEncoding.LATIN1_UTF16)
        val nonLatinBuf = ByteArray(4 + unitsOver + 2)
        val nonLatinLen = unitsOver + 2
        nonLatinBuf[0] = nonLatinLen.toByte()
        nonLatinBuf[1] = (nonLatinLen ushr 8).toByte()
        nonLatinBuf[2] = (nonLatinLen ushr 16).toByte()
        nonLatinBuf[3] = (nonLatinLen ushr 24).toByte()
        nonLatinBuf.fill('a'.code.toByte(), 4, nonLatinBuf.size - 3)
        // U+3042 (HIRAGANA A) is 3 bytes in UTF-8: E3 81 82
        nonLatinBuf[nonLatinBuf.size - 3] = 0xE3.toByte()
        nonLatinBuf[nonLatinBuf.size - 2] = 0x81.toByte()
        nonLatinBuf[nonLatinBuf.size - 1] = 0x82.toByte()
        assertThrows<IllegalArgumentException> {
            Lowerer(cxCompact, wasm2kt.runtime.WitReader(nonLatinBuf)).lowerFlat(WitType.Str, LongArray(2), 0)
        }

        // LATIN1_UTF16 path accepts UTF16_TAG even when content fits in Latin-1 (PR #772 over-encoded UTF-16).
        mem.writeByte(100, 'A'.code.toByte())
        mem.writeByte(101, 0)
        mem.writeByte(102, 'B'.code.toByte())
        mem.writeByte(103, 0)
        val lifted = wasm2kt.runtime.WitWriter()
        Lifter(cxCompact, lifted).liftFlat(WitType.Str, Lifter.FlatReader(longArrayOf(100L, (2 or DirectCanonicalAbi.UTF16_TAG).toLong())))
        assertEquals("AB", wasm2kt.runtime.WitReader(lifted.toByteArray()).string())

        // Zero-sized element lists enforce element count limits on both DirectCanonicalAbi and Lowerer/Lifter.
        val over = (CanonicalAbi.MAX_LIST_BYTE_LENGTH + 1).toInt()
        assertEquals(0, DirectCanonicalAbi.checkLowerListLength(0, 0))
        assertEquals(0, DirectCanonicalAbi.checkLowerListLength(1, 0))
        assertThrows<IllegalArgumentException> { DirectCanonicalAbi.checkLowerListLength(over, 0) }
        assertThrows<IllegalArgumentException> { DirectCanonicalAbi.checkLowerListLength(Int.MAX_VALUE, 0) }
        assertThrows<IllegalArgumentException> { DirectCanonicalAbi.checkLowerListLength(-1, 0) }

        assertEquals(0, DirectCanonicalAbi.checkLiftList(mem, 0, 0, 0, 1))
        assertEquals(3, DirectCanonicalAbi.checkLiftList(mem, 0, 3, 0, 1))
        assertThrows<ComponentTrapException> { DirectCanonicalAbi.checkLiftList(mem, 0, over, 0, 1) }
        assertThrows<ComponentTrapException> { DirectCanonicalAbi.checkLiftList(mem, 0, Int.MAX_VALUE, 0, 1) }
        assertThrows<ComponentTrapException> { DirectCanonicalAbi.checkLiftList(mem, 0, -1, 0, 1) }

        val emptyTupleList = WitType.ListOf(WitType.Tuple(emptyList()))
        assertThrows<IllegalArgumentException> {
            Lowerer(cx, WitWriter().apply { int(over) }.toReader()).lowerFlat(emptyTupleList, LongArray(2), 0)
        }
        assertThrows<ComponentTrapException> {
            Lifter(cx, WitWriter()).liftFlat(emptyTupleList, Lifter.FlatReader(longArrayOf(0L, over.toLong())))
        }
        assertThrows<ComponentTrapException> {
            Lifter(cx, WitWriter()).liftFlat(emptyTupleList, Lifter.FlatReader(longArrayOf(0L, -1L)))
        }
        val emptyOut = LongArray(2)
        Lowerer(cx, WitWriter().apply { length(5) }.toReader()).lowerFlat(emptyTupleList, emptyOut, 0)
        val liftedEmpty = WitWriter()
        Lifter(cx, liftedEmpty).liftFlat(emptyTupleList, Lifter.FlatReader(emptyOut))
        assertEquals(5, liftedEmpty.toReader().length())
    }

    @Test
    fun `Transcoder and flags handle all encodings, partial passes, and bit widths (#282)`() {
        val backing = object : CanonicalMemory {
            val data = ByteArray(4096)
            override val byteSize: Long get() = data.size.toLong()
            override fun backingByteArrayOrNull(): ByteArray = data
            override fun readByte(addr: Int): Byte = data[addr]
            override fun readShort(addr: Int): Short = ((data[addr].toInt() and 0xFF) or (data[addr + 1].toInt() shl 8)).toShort()
            override fun readInt(addr: Int): Int =
                (data[addr].toInt() and 0xFF) or ((data[addr + 1].toInt() and 0xFF) shl 8) or
                    ((data[addr + 2].toInt() and 0xFF) shl 16) or (data[addr + 3].toInt() shl 24)
            override fun readLong(addr: Int): Long = (readInt(addr).toLong() and 0xFFFF_FFFFL) or (readInt(addr + 4).toLong() shl 32)
            override fun readBytes(addr: Int, len: Int): ByteArray = if (len == 0) ByteArray(0) else data.copyOfRange(addr, addr + len)
            override fun readBytesInto(addr: Int, dst: ByteArray, dstOffset: Int, len: Int) {
                if (len > 0) System.arraycopy(data, addr, dst, dstOffset, len)
            }
            override fun writeByte(addr: Int, value: Byte) { data[addr] = value }
            override fun writeShort(addr: Int, value: Short) { data[addr] = value.toByte(); data[addr + 1] = (value.toInt() ushr 8).toByte() }
            override fun writeInt(addr: Int, value: Int) {
                data[addr] = value.toByte(); data[addr + 1] = (value ushr 8).toByte()
                data[addr + 2] = (value ushr 16).toByte(); data[addr + 3] = (value ushr 24).toByte()
            }
            override fun writeLong(addr: Int, value: Long) { writeInt(addr, value.toInt()); writeInt(addr + 4, (value ushr 32).toInt()) }
            override fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, len: Int) {
                if (len > 0) System.arraycopy(src, srcOffset, data, addr, len)
            }
        }
        val toNonBacking = ArrayCanonicalMemory(1)

        // UTF8_TO_LATIN1 stops at first code point > U+00FF
        val srcUtf8 = "hi\u00e9\u3042x".encodeToByteArray()
        backing.writeBytes(0, srcUtf8)
        val r1 = Transcoder(TranscodeOp.UTF8_TO_LATIN1, backing, toNonBacking).apply(longArrayOf(0, srcUtf8.size.toLong(), 0))!!
        assertEquals(4L, r1[0]) // "hi" (2) + U+00E9 (2)
        assertEquals(3L, r1[1])
        assertEquals("hi\u00e9", String(toNonBacking.readBytes(0, 3), Charsets.ISO_8859_1))

        // UTF8_TO_COMPACT_UTF16 widens latin1 prefix and appends remaining units
        backing.writeBytes(100, "hi".toByteArray(Charsets.ISO_8859_1))
        val tail = "\u3042\uD83D\uDE00".encodeToByteArray()
        backing.writeBytes(200, tail)
        val r2 = Transcoder(TranscodeOp.UTF8_TO_COMPACT_UTF16, backing, backing).apply(longArrayOf(200, tail.size.toLong(), 100, 10, 2))!!
        assertEquals(5L, r2[0])
        assertEquals("hi\u3042\uD83D\uDE00", DirectCanonicalAbi.liftString(backing, 100, 5, StringEncoding.UTF16))

        // UTF16_TO_UTF16 validates surrogates and copies directly
        val sample16 = DirectCanonicalAbi.encodeUtf16Le("A\u00e9\u3042\uD83D\uDE00")
        backing.writeBytes(300, sample16)
        assertNull(Transcoder(TranscodeOp.UTF16_TO_UTF16, backing, toNonBacking).apply(longArrayOf(300, (sample16.size / 2).toLong(), 64)))
        assertArrayEquals(sample16, toNonBacking.readBytes(64, sample16.size))
        backing.writeShort(400, 0xD800.toShort())
        assertThrows<ComponentTrapException> {
            Transcoder(TranscodeOp.UTF16_TO_UTF16, backing, toNonBacking).apply(longArrayOf(400, 1, 64))
        }

        // UTF16_TO_UTF8 partial (firstPass = true stops at non-ASCII; firstPass = false stops when dst full)
        val r3 = Transcoder(TranscodeOp.UTF16_TO_UTF8, backing, toNonBacking).apply(longArrayOf(300, (sample16.size / 2).toLong(), 128, 32, 1))!!
        assertEquals(1L, r3[0])
        assertEquals(1L, r3[1])
        assertEquals("A", String(toNonBacking.readBytes(128, 1), Charsets.UTF_8))
        val r4 = Transcoder(TranscodeOp.UTF16_TO_UTF8, backing, toNonBacking).apply(longArrayOf(300, (sample16.size / 2).toLong(), 128, 5, 0))!!
        assertEquals(2L, r4[0]) // "A" (1) + U+00E9 (2) = 3 bytes; next is U+3042 (3 bytes) which doesn't fit in 5
        assertEquals(3L, r4[1])
        assertEquals("A\u00e9", String(toNonBacking.readBytes(128, 3), Charsets.UTF_8))

        // LATIN1_TO_UTF8 partial (firstPass = true/false)
        val l1 = byteArrayOf('a'.code.toByte(), 0xE9.toByte(), 'z'.code.toByte())
        backing.writeBytes(500, l1)
        val r5 = Transcoder(TranscodeOp.LATIN1_TO_UTF8, backing, toNonBacking).apply(longArrayOf(500, l1.size.toLong(), 256, 10, 1))!!
        assertEquals(1L, r5[0])
        assertEquals(1L, r5[1])
        val r6 = Transcoder(TranscodeOp.LATIN1_TO_UTF8, backing, toNonBacking).apply(longArrayOf(500, l1.size.toLong(), 256, 2, 0))!!
        assertEquals(1L, r6[0])
        assertEquals(1L, r6[1])
        val r7 = Transcoder(TranscodeOp.LATIN1_TO_UTF8, backing, toNonBacking).apply(longArrayOf(500, l1.size.toLong(), 256, 4, 0))!!
        assertEquals(3L, r7[0])
        assertEquals(4L, r7[1])
        assertEquals("a\u00e9z", String(toNonBacking.readBytes(256, 4), Charsets.UTF_8))

        // UTF16_TO_LATIN1 rejects high-bit unsigned 32-bit lengths with ComponentTrapException instead of wrapping negative.
        assertThrows<ComponentTrapException> {
            Transcoder(TranscodeOp.UTF16_TO_LATIN1, backing, toNonBacking).apply(longArrayOf(0L, 0x8000_0000L, 0L))
        }
        assertThrows<ComponentTrapException> {
            Transcoder(TranscodeOp.UTF16_TO_LATIN1, backing, toNonBacking).apply(longArrayOf(0L, 0xFFFF_FFFFL, 0L))
        }

        // UTF16_TO_UTF8 and LATIN1_TO_UTF8 handle large unsigned dstLen with firstPass safely.
        val r8 = Transcoder(TranscodeOp.UTF16_TO_UTF8, backing, toNonBacking).apply(longArrayOf(300, (sample16.size / 2).toLong(), 128, 0xFFFF_FFFFL, 1))!!
        assertEquals(1L, r8[0])
        assertEquals(1L, r8[1])
        val r9 = Transcoder(TranscodeOp.LATIN1_TO_UTF8, backing, toNonBacking).apply(longArrayOf(500, l1.size.toLong(), 256, 0xFFFF_FFFFL, 1))!!
        assertEquals(1L, r9[0])
        assertEquals(1L, r9[1])

        // Flags roundtrip across all word sizes (0, 1, 8, 9, 16, 17, 32, 33, 64) for both flat and memory paths
        val cx = testContext(backing, StringEncoding.UTF8)
        for (count in listOf(0, 1, 8, 9, 16, 17, 32, 33, 64)) {
            val ft = WitType.Flags((1..count).map { "f$it" })
            val wordsCount = (count + 31) / 32
            val w = WitWriter()
            when {
                count == 0 -> Unit
                count <= 8 -> w.byte((1 shl minOf(count, 3)) - 1)
                count <= 16 -> w.short(0x0101)
                count <= 32 -> w.int(if (count == 32) -1 else ((1 shl (count - 1)) or 1))
                else -> repeat(wordsCount) { idx -> w.int(if (idx == 0) 0x55 else 1) }
            }
            val expectedBytes = w.toByteArray()
            val flat = LongArray(wordsCount)
            Lowerer(cx, w.toReader()).lowerFlat(ft, flat, 0)
            val liftedFlat = WitWriter()
            Lifter(cx, liftedFlat).liftFlat(ft, Lifter.FlatReader(flat))
            assertArrayEquals(expectedBytes, liftedFlat.toByteArray(), "flat flags count=$count")

            val memPtr = Lowerer(cx, w.toReader()).storeTuple(WitType.Tuple(listOf(ft)))
            val liftedMem = WitWriter()
            Lifter(cx, liftedMem).loadTuple(memPtr, WitType.Tuple(listOf(ft)))
            assertArrayEquals(expectedBytes, liftedMem.toByteArray(), "memory flags count=$count")

            if (count in 1..31) {
                if (count != 8 && count != 16) {
                    val bad = WitWriter().apply {
                        when {
                            count < 8 -> byte(1 shl count)
                            count < 16 -> short(1 shl count)
                            else -> int(1 shl count)
                        }
                    }
                    assertThrows<IllegalArgumentException>("upper bit must fail for flags count=$count") {
                        Lowerer(cx, bad.toReader()).lowerFlat(ft, LongArray(1), 0)
                    }
                }
                val maskedOut = WitWriter()
                Lifter(cx, maskedOut).liftFlat(ft, Lifter.FlatReader(longArrayOf(-1L)))
                val expectedMask = (1 shl count) - 1
                val mr = maskedOut.toReader()
                val actual = when {
                    count <= 8 -> mr.byte().toInt() and 0xFF
                    count <= 16 -> mr.short().toInt() and 0xFFFF
                    else -> mr.int()
                }
                assertEquals(expectedMask, actual, "lift must mask upper bits for flags count=$count")
            }
        }
    }

    @Test
    fun `WitType MapOf layout, roundtrip, zero-sized values, and empty or misaligned pointer traps`() {
        val mapStrU32 = WitType.MapOf(WitType.Str, WitType.U32)
        assertEquals(4, mapStrU32.align)
        assertEquals(8, mapStrU32.size)
        assertEquals(listOf(CanonicalAbi.CoreType.I32, CanonicalAbi.CoreType.I32), mapStrU32.flat)
        assertEquals(4, mapStrU32.entryTuple.align)
        assertEquals(12, mapStrU32.entryTuple.size)

        // Roundtrip non-empty map (including duplicate keys preserved in raw ABI entries) across all string encodings.
        for (enc in listOf(StringEncoding.UTF8, StringEncoding.UTF16, StringEncoding.LATIN1_UTF16)) {
            val mem = ArrayCanonicalMemory(1)
            val cx = testContext(mem, enc)
            val w = WitWriter().apply {
                length(3)
                string("a"); int(1)
                string("日🎌"); int(2)
                string("a"); int(99)
            }
            val flat = LongArray(2)
            Lowerer(cx, w.toReader()).lowerFlat(mapStrU32, flat, 0)
            val out = WitWriter()
            Lifter(cx, out).liftFlat(mapStrU32, Lifter.FlatReader(flat))
            val r = out.toReader()
            assertEquals(3, r.length())
            assertEquals("a", r.string()); assertEquals(1, r.int())
            assertEquals("日🎌", r.string()); assertEquals(2, r.int())
            assertEquals("a", r.string()); assertEquals(99, r.int())
            assertEquals(0, r.remaining)

            // Memory store/load roundtrip with empty map
            val emptyW = WitWriter().apply { length(0) }
            val ptr = Lowerer(cx, emptyW.toReader()).storeTuple(WitType.Tuple(listOf(mapStrU32)))
            val emptyOut = WitWriter()
            Lifter(cx, emptyOut).loadTuple(ptr, WitType.Tuple(listOf(mapStrU32)))
            assertEquals(0, emptyOut.toReader().length())
        }

        // Zero-sized value type: map<u8, tuple<>>
        val mapZeroVal = WitType.MapOf(WitType.U8, WitType.Tuple(emptyList()))
        assertEquals(1, mapZeroVal.entryTuple.align)
        assertEquals(1, mapZeroVal.entryTuple.size)
        val memZ = ArrayCanonicalMemory(1)
        val cxZ = testContext(memZ, StringEncoding.UTF8)
        val wZ = WitWriter().apply { length(2); byte(7); byte(42) }
        val flatZ = LongArray(2)
        Lowerer(cxZ, wZ.toReader()).lowerFlat(mapZeroVal, flatZ, 0)
        val outZ = WitWriter()
        Lifter(cxZ, outZ).liftFlat(mapZeroVal, Lifter.FlatReader(flatZ))
        val rZ = outZ.toReader()
        assertEquals(2, rZ.length())
        assertEquals(7, rZ.byte().toInt())
        assertEquals(42, rZ.byte().toInt())
        assertEquals(0, rZ.remaining)

        // Empty map still checks entry alignment and memory bounds; non-empty OOB traps.
        val memErr = ArrayCanonicalMemory(1)
        val cxErr = testContext(memErr, StringEncoding.UTF8)
        assertThrows<ComponentTrapException>("misaligned empty map pointer must trap") {
            Lifter(cxErr, WitWriter()).liftFlat(mapStrU32, Lifter.FlatReader(longArrayOf(3L, 0L)))
        }
        assertThrows<ComponentTrapException>("OOB empty map pointer must trap") {
            Lifter(cxErr, WitWriter()).liftFlat(mapStrU32, Lifter.FlatReader(longArrayOf(memErr.byteSize + 4L, 0L)))
        }
        assertThrows<ComponentTrapException>("non-empty OOB map must trap") {
            Lifter(cxErr, WitWriter()).liftFlat(mapStrU32, Lifter.FlatReader(longArrayOf(memErr.byteSize - 4L, 1L)))
        }
    }
}
