@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import wasm2kt.runtime.HostFunction
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.StringEncoding
import wasm2kt.runtime.canonical.WitType
import kotlin.test.assertEquals

/**
 * AOT backend tests ported from `runtime-chicory`'s `VariantAndCachingTest`:
 * zero-arg/zero-result exports, mixed flat variant lowering/lifting (`FlatReader.skip`),
 * LATIN1_UTF16 `UTF16_TAG` handling, tuple-spilled params/results over `MAX_FLAT_PARAMS`,
 * and lazy `WitType.Unsupported` / missing `post_return` handling.
 */
class AotVariantAndCachingTest {
    private class Harness(
        val backend: AotComponentBackend,
    )

    private fun buildHarness(dispatcher: WitHostImportDispatcher? = null): Harness {
        val mixedVariant = WitType.Variant(
            WitType.VariantKind.VARIANT,
            listOf(
                "num" to WitType.F32,
                "wide" to WitType.S64,
                "empty" to null,
            ),
        )
        val mixedRecord = WitType.Record(
            listOf(
                "v" to mixedVariant,
                "tail" to WitType.S32,
            ),
        )
        val latin1Record = WitType.Record(
            listOf(
                "tag" to WitType.U32,
                "text" to WitType.Str,
            ),
        )

        val mem = LinearMemory(initialPages = 1, maxPages = 1)
        var bump = 4096
        val realloc = AotRealloc { _, _, align, newSize ->
            val aligned = (bump + (align - 1)) and -align
            bump = aligned + newSize
            aligned
        }
        val retPtr = 1024
        val postReturn = AotPostReturn {}

        val optUtf8 = AotCanonOptions(StringEncoding.UTF8, memoryIndex = 0).apply {
            memory = mem
            this.realloc = realloc
            this.postReturn = postReturn
        }
        val optLatin1 = AotCanonOptions(StringEncoding.LATIN1_UTF16, memoryIndex = 0).apply {
            memory = mem
            this.realloc = realloc
            this.postReturn = postReturn
        }
        val optNoPostReturn = AotCanonOptions(StringEncoding.UTF8, memoryIndex = 0).apply {
            memory = mem
            this.realloc = realloc
        }

        val checkType = FuncType(listOf("x" to mixedVariant, "tail" to WitType.S32), listOf(WitType.S32))
        val rt = AotComponentBackend(
            imports = dispatcher,
            resourceTables = emptyArray(),
            importDescs = arrayOf(AotImportDesc(0, "check-variant")),
        )
        rt.registerMemory(0, mem)
        rt.registerOptions(0, optUtf8)
        rt.registerOptions(1, optLatin1)
        rt.registerOptions(3, optNoPostReturn)

        rt.setExports(
            arrayOf(
                AotExportDesc(
                    null, "void-fn",
                    FuncType(emptyList(), emptyList()),
                    optNoPostReturn,
                    AotCoreFunction { null },
                    optionsIndex = 3,
                ),
                AotExportDesc(
                    null, "echo-mixed",
                    FuncType(listOf("x" to mixedVariant, "tail" to WitType.S32), listOf(mixedRecord)),
                    optUtf8,
                    AotCoreFunction { a ->
                        mem.writeByte(retPtr, a[0].toByte())
                        mem.writeLong(retPtr + 8, a[1])
                        mem.writeInt(retPtr + 16, a[2].toInt())
                        longArrayOf(retPtr.toLong())
                    },
                    optionsIndex = 0,
                ),
                AotExportDesc(
                    null, "bounce",
                    FuncType(listOf("x" to mixedVariant, "tail" to WitType.S32), listOf(WitType.S32)),
                    optUtf8,
                    AotCoreFunction { a -> rt.callHost("check-variant", checkType, optUtf8, a) },
                    optionsIndex = 0,
                ),
                AotExportDesc(
                    null, "echo-latin1-utf16",
                    FuncType(listOf("s" to WitType.Str), listOf(latin1Record)),
                    optLatin1,
                    AotCoreFunction { a ->
                        mem.writeInt(retPtr, a[1].toInt())
                        mem.writeInt(retPtr + 4, a[0].toInt())
                        mem.writeInt(retPtr + 8, a[1].toInt())
                        longArrayOf(retPtr.toLong())
                    },
                    optionsIndex = 1,
                ),
                AotExportDesc(
                    null, "sum-17-and-pair",
                    FuncType((0 until 17).map { "p$it" to WitType.U32 }, listOf(WitType.U32, WitType.U32)),
                    optUtf8,
                    AotCoreFunction { a ->
                        val ptr = a[0].toInt()
                        val p0 = mem.readInt(ptr)
                        val p16 = mem.readInt(ptr + 64)
                        mem.writeInt(retPtr, p0 + p16)
                        mem.writeInt(retPtr + 4, p16)
                        longArrayOf(retPtr.toLong())
                    },
                    optionsIndex = 0,
                ),
                AotExportDesc(
                    null, "ok",
                    FuncType(emptyList(), listOf(WitType.S32)),
                    optUtf8,
                    AotCoreFunction { longArrayOf(7L) },
                    optionsIndex = 0,
                ),
                AotExportDesc(
                    null, "bad-unsupported",
                    FuncType(listOf("u" to WitType.Unsupported("res")), emptyList()),
                    optUtf8,
                    AotCoreFunction { null },
                    optionsIndex = 0,
                ),
            ),
        )
        return Harness(rt)
    }

    @Test
    fun `zero arg and zero result sync export succeeds`() {
        buildHarness().backend.use { backend ->
            val fn = backend.resolve("void-fn")
            val result = backend.invoke(fn, WitWriter().toReader())
            assertEquals(0, result.remaining)
        }
    }

    @Test
    fun `mixed flat variant roundtrips and preserves trailing s32 across lowerFlat and liftFlat`() {
        val seen = ArrayList<String>()
        val dispatcher = object : WitHostImportDispatcher {
            override fun hostFunction(key: String): HostFunction? = if (key == "check-variant") {
                HostFunction { args, results ->
                    val tag = args.byte().toInt()
                    val payloadDesc = when (tag) {
                        0 -> "num:${args.float()}"
                        1 -> "wide:${args.long()}"
                        2 -> "empty"
                        else -> error("unexpected tag $tag")
                    }
                    val tail = args.int()
                    seen += "$payloadDesc|tail=$tail"
                    results.int(tail + 1000)
                }
            } else {
                null
            }
        }

        buildHarness(dispatcher).backend.use { backend ->
            val echo = backend.resolve("echo-mixed")
            val bounce = backend.resolve("bounce")

            val r0 = backend.invoke(echo, WitWriter().apply { byte(0); float(-12.5f); int(77) }.toReader())
            assertEquals(0, r0.byte().toInt())
            assertEquals(-12.5f, r0.float())
            assertEquals(77, r0.int())
            assertEquals(0, r0.remaining)

            val r1 = backend.invoke(echo, WitWriter().apply { byte(1); long(0x0102_0304_0506_0708L); int(-99) }.toReader())
            assertEquals(1, r1.byte().toInt())
            assertEquals(0x0102_0304_0506_0708L, r1.long())
            assertEquals(-99, r1.int())

            val b0 = backend.invoke(bounce, WitWriter().apply { byte(0); float(-12.5f); int(77) }.toReader()).int()
            val b1 = backend.invoke(bounce, WitWriter().apply { byte(1); long(0x0102_0304_0506_0708L); int(-99) }.toReader()).int()
            val b2 = backend.invoke(bounce, WitWriter().apply { byte(2); int(42) }.toReader()).int()
            assertEquals(1077, b0)
            assertEquals(901, b1)
            assertEquals(1042, b2)
            assertEquals(
                listOf(
                    "num:-12.5|tail=77",
                    "wide:72623859790382856|tail=-99",
                    "empty|tail=42",
                ),
                seen,
            )
        }
    }

    @Test
    fun `latin1 plus utf16 sets UTF16_TAG only when non-Latin1 code units are present`() {
        buildHarness().backend.use { backend ->
            val fn = backend.resolve("echo-latin1-utf16")

            val latin = backend.invoke(fn, WitWriter().apply { string("hello-\u00e9") }.toReader())
            val latinTag = latin.int()
            assertEquals(7, latinTag)
            assertEquals("hello-\u00e9", latin.string())

            val utf16 = backend.invoke(fn, WitWriter().apply { string("あ🎉") }.toReader())
            val utf16Tag = utf16.int()
            assertEquals(Int.MIN_VALUE or 3, utf16Tag)
            assertEquals("あ🎉", utf16.string())
        }
    }

    @Test
    fun `params over MAX_FLAT_PARAMS spill to tuple pointer and lift multi-result tuple`() {
        buildHarness().backend.use { backend ->
            val fn = backend.resolve("sum-17-and-pair")
            val w = WitWriter()
            for (i in 0 until 17) w.int(i + 10)
            val r = backend.invoke(fn, w.toReader())
            assertEquals(10 + 26, r.int())
            assertEquals(26, r.int())
            assertEquals(0, r.remaining)
        }
    }

    @Test
    fun `unsupported type fails on invocation without poisoning`() {
        buildHarness().backend.use { backend ->
            val ok = backend.resolve("ok")
            assertEquals(7, backend.invoke(ok, WitWriter().toReader()).int())

            // Unsupported type raises a host error without poisoning the instance (ADR-0007).
            val bad = backend.resolve("bad-unsupported")
            assertThrows<UnsupportedOperationException> { backend.invoke(bad, WitWriter().toReader()) }
            assertEquals(7, backend.invoke(ok, WitWriter().toReader()).int())
        }
    }
}
