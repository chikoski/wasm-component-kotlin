package wasm2kt.tooling.ir

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreWasmFeatureScannerTest {
    @Test
    fun `plain scalar module reports no SIMD features`() {
        // (func (result i32) i32.const 42)
        val wasm = buildCoreModule(
            funcBody(byteArrayOf(0x41, 0x2A, 0x0B)),
        )
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(wasm))
    }

    @Test
    fun `immediate payloads containing 0xFD 0x80 0x02 bytes do not trigger false positives`() {
        // f64.const with 8 payload bytes containing `0xFD, 0x80, 0x02` (encoding of relaxed_swizzle)
        // followed by drop and v128.const with 16 payload bytes also containing `0xFD, 0x80, 0x02`, drop.
        val scalarWithFakeRelaxedBytes = buildCoreModule(
            funcBody(
                byteArrayOf(
                    0x44, // f64.const
                    0xFD.toByte(), 0x80.toByte(), 0x02, 0xFD.toByte(), 0x85.toByte(), 0x02, 0x00, 0x00,
                    0x1A, // drop
                    0x0B, // end
                ),
            ),
        )
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(scalarWithFakeRelaxedBytes))

        val simd128WithFakeRelaxedPayload = buildCoreModule(
            funcBody(
                byteArrayOf(
                    0xFD.toByte(), 0x0C, // v128.const (16-byte immediate)
                    0xFD.toByte(), 0x80.toByte(), 0x02, 0xFD.toByte(), 0x85.toByte(), 0x02, 0xFD.toByte(), 0x93.toByte(),
                    0x02, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                    0x1A, // drop
                    0x0B, // end
                ),
            ),
        )
        val features = CoreWasmFeatureScanner.scanCoreModule(simd128WithFakeRelaxedPayload)
        assertTrue(features.usesSimd128)
        assertFalse(features.usesRelaxedSimd)
    }

    @Test
    fun `detects all 20 Relaxed SIMD opcodes 0xFD 0x100 through 0x113`() {
        for (subOp in 0x100..0x113) {
            val body = ByteArrayOutputStream().apply {
                // Prefix with v128.const (16 bytes) and i8x16.shuffle (16 bytes) to verify immediate skipping.
                write(0xFD)
                write(12)
                write(ByteArray(16))
                write(0xFD)
                write(13)
                write(ByteArray(16))
                write(0xFD)
                writeUleb32(subOp)
                write(0x1A)
                write(0x0B)
            }.toByteArray()
            val wasm = buildCoreModule(funcBody(body))
            val features = CoreWasmFeatureScanner.scanCoreModule(wasm)
            assertTrue(features.usesSimd128, "subOp 0x${subOp.toString(16)} should mark usesSimd128")
            assertTrue(features.usesRelaxedSimd, "subOp 0x${subOp.toString(16)} should mark usesRelaxedSimd")
        }
    }

    @Test
    fun `detects Relaxed SIMD even when present only in a non-exported unreachable function`() {
        val scalarFunc = funcBody(byteArrayOf(0x0B))
        val unreachableRelaxedFunc = funcBody(
            ByteArrayOutputStream().apply {
                write(0x00) // unreachable
                write(0xFD)
                writeUleb32(0x105) // f32x4.relaxed_madd
                write(0x0B)
            }.toByteArray(),
        )
        val wasm = buildCoreModule(scalarFunc, unreachableRelaxedFunc)
        val features = CoreWasmFeatureScanner.scanCoreModule(wasm)
        assertTrue(features.usesSimd128)
        assertTrue(features.usesRelaxedSimd)
    }

    @Test
    fun `scanDecomposedDir aggregates across multiple core modules and round-trips properties text`(@TempDir dir: Path) {
        Files.write(dir.resolve("core0.wasm"), buildCoreModule(funcBody(byteArrayOf(0x0B))))
        Files.write(
            dir.resolve("core1.wasm"),
            buildCoreModule(
                funcBody(
                    ByteArrayOutputStream().apply {
                        write(0xFD)
                        writeUleb32(0x106) // f32x4.relaxed_nmadd
                        write(0x0B)
                    }.toByteArray(),
                ),
            ),
        )
        Files.writeString(dir.resolve("plan.json"), "{}")

        val features = CoreWasmFeatureScanner.scanDecomposedDir(dir)
        assertEquals(CoreWasmFeatures(usesSimd128 = true, usesRelaxedSimd = true), features)
        assertEquals(features, CoreWasmFeatures.parsePropertiesText(features.toPropertiesText()))
    }

    @Test
    fun `scans past multi-memory memargs, SIMD memargs and lane indices, br_table, select, try_table, 0xFC, and multibyte blocktypes`() {
        val body = ByteArrayOutputStream().apply {
            // multi-memory load: flags=0x42 (align=2 + multi-memory bit 0x40), memidx=3, large offset=100000
            write(0x28)
            writeUleb32(0x42)
            writeUleb32(3)
            writeUleb32(100_000)
            // SIMD memarg load (v128.load = subOp 0) and load32_zero (subOp 92)
            write(0xFD); writeUleb32(0); writeUleb32(0x44); writeUleb32(2); writeUleb32(4096)
            write(0xFD); writeUleb32(92); writeUleb32(2); writeUleb32(16)
            // SIMD lane index (i32x4.extract_lane = subOp 27)
            write(0xFD); writeUleb32(27); write(3)
            // SIMD memarg + lane index (v128.load32_lane = subOp 86)
            write(0xFD); writeUleb32(86); writeUleb32(0x42); writeUleb32(1); writeUleb32(64); write(2)
            // br_table with 2 targets + 1 default
            write(0x0E); writeUleb32(2); writeUleb32(0); writeUleb32(1); writeUleb32(0)
            // select t* with typed ref (0x63 + sleb) and v128 (0x7B)
            write(0x1C); writeUleb32(2); write(0x63); write(0x00); write(0x7B)
            // try_table with multibyte blocktype (typeidx = 128 -> 0x80 0x01) and 2 catches (kind 0 and kind 2)
            write(0x1F); write(0x80); write(0x01); writeUleb32(2)
            write(0x00); writeUleb32(0); writeUleb32(0)
            write(0x02); writeUleb32(0)
            // 0xFC 0-imm (i32.trunc_sat_f32_s=0), 1-imm (memory.fill=11), 2-imm (memory.copy=10)
            write(0xFC); writeUleb32(0)
            write(0xFC); writeUleb32(11); writeUleb32(0)
            write(0xFC); writeUleb32(10); writeUleb32(0); writeUleb32(1)
            // block with typed ref blocktype (0x64 + sleb) and end
            write(0x02); write(0x64); write(0x00); write(0x0B)
            // return_call (0x12, 1 uleb) and return_call_indirect (0x13, 2 ulebs) with multibyte immediates
            write(0x12); writeUleb32(300)
            write(0x13); writeUleb32(150); writeUleb32(2)
            // function-references opcodes: call_ref (0x14), return_call_ref (0x15), ref.as_non_null (0xD4),
            // br_on_null (0xD5), br_on_non_null (0xD6) with multibyte immediates
            write(0x14); writeUleb32(200)
            write(0x15); writeUleb32(201)
            write(0xD4)
            write(0xD5); writeUleb32(130)
            write(0xD6); writeUleb32(131)
            // Trailing Relaxed SIMD opcode: must be reached without cursor drift
            write(0xFD); writeUleb32(0x105)
            write(0x0B)
        }.toByteArray()
        // Include typed reference local declarations (0x63 / 0x64 with multibyte heap type) before body
        val bodyWithTypedLocals = ByteArrayOutputStream().apply {
            writeUleb32(2) // 2 local decls
            writeUleb32(1); write(0x63); write(0x80); write(0x01) // (ref null 128)
            writeUleb32(1); write(0x64); write(0x70) // (ref func)
            write(body)
        }.toByteArray()
        val wasm = buildCoreModule(bodyWithTypedLocals)
        val features = CoreWasmFeatureScanner.scanCoreModule(wasm)
        assertTrue(features.usesSimd128)
        assertTrue(features.usesRelaxedSimd)
    }

    @Test
    fun `detects v128 in local declarations and v128 blocktype without flagging Relaxed SIMD`() {
        val localV128Body = ByteArrayOutputStream().apply {
            write(0x01) // 1 local decl
            write(0x01) // count = 1
            write(0x7B) // v128
            write(0x0B) // end
        }.toByteArray()
        assertEquals(
            CoreWasmFeatures(usesSimd128 = true, usesRelaxedSimd = false),
            CoreWasmFeatureScanner.scanCoreModule(buildCoreModule(localV128Body)),
        )

        val blockV128Body = funcBody(byteArrayOf(0x02, 0x7B, 0x00, 0x0B, 0x0B))
        assertEquals(
            CoreWasmFeatures(usesSimd128 = true, usesRelaxedSimd = false),
            CoreWasmFeatureScanner.scanCoreModule(buildCoreModule(blockV128Body)),
        )
    }

    @Test
    fun `malformed and truncated binaries including br_table Int MAX_VALUE fail safely without hanging`() {
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(byteArrayOf()))
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        // Truncated code section
        val truncated = byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x0A, 0x7F, 0x01)
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(truncated))
        // Malformed LEB128 (too long)
        val badLeb = buildCoreModule(funcBody(byteArrayOf(0x20, 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x00)))
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(badLeb))
        // br_table with count == Int.MAX_VALUE (0x7FFFFFFF = FF FF FF FF 07) must not overflow count + 1
        val hugeBrTable = buildCoreModule(
            funcBody(
                byteArrayOf(
                    0x0E,
                    0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07,
                    0xFD.toByte(), 0x85.toByte(), 0x02, // must not be falsely executed after overflowed repeat
                    0x0B,
                ),
            ),
        )
        assertEquals(CoreWasmFeatures.NONE, CoreWasmFeatureScanner.scanCoreModule(hugeBrTable))
    }

    private fun buildCoreModule(vararg bodies: ByteArray): ByteArray {
        val codeSectionPayload = ByteArrayOutputStream().apply {
            writeUleb32(bodies.size)
            for (body in bodies) {
                writeUleb32(body.size)
                write(body)
            }
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
            write(10) // code section
            writeUleb32(codeSectionPayload.size)
            write(codeSectionPayload)
        }.toByteArray()
    }

    private fun funcBody(insns: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(0x00) // 0 local decls
            write(insns)
        }.toByteArray()

    private fun ByteArrayOutputStream.writeUleb32(value: Int) {
        var v = value
        while (true) {
            val b = v and 0x7F
            v = v ushr 7
            if (v == 0) {
                write(b)
                return
            }
            write(b or 0x80)
        }
    }
}
