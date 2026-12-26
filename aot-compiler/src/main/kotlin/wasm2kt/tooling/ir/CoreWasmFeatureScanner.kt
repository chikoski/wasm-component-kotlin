package wasm2kt.tooling.ir

import java.nio.file.Files
import java.nio.file.Path

/**
 * Core WebAssembly vector feature flags detected by scanning decomposed `core*.wasm` binaries
 * without running the full IR compiler (ADR-0028).
 */
data class CoreWasmFeatures(
    val usesSimd128: Boolean,
    val usesRelaxedSimd: Boolean,
) {
    /** Deterministic, timestamp-free key=value representation for Gradle cacheable task outputs. */
    fun toPropertiesText(): String =
        "usesSimd128=$usesSimd128\nusesRelaxedSimd=$usesRelaxedSimd\n"

    companion object {
        val NONE = CoreWasmFeatures(usesSimd128 = false, usesRelaxedSimd = false)

        fun parsePropertiesText(text: String): CoreWasmFeatures {
            var usesSimd128 = false
            var usesRelaxedSimd = false
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim().toBooleanStrictOrNull() ?: continue
                when (key) {
                    "usesSimd128" -> usesSimd128 = value
                    "usesRelaxedSimd" -> usesRelaxedSimd = value
                }
            }
            return CoreWasmFeatures(usesSimd128 = usesSimd128, usesRelaxedSimd = usesRelaxedSimd)
        }
    }
}

/**
 * Lightweight best-effort Core Wasm binary instruction scanner used by `Wasm2KtCheckTask` to
 * detect Fixed-Width SIMD128 (`0xFD`) and Relaxed SIMD (`0xFD 0x100..0x113`) usage across all
 * defined functions (including unreachable functions) without polluting `Wasm2KtCompileTask` or
 * `Wasm2KtGenerateTask` build caches (ADR-0028, ADR-0030).
 *
 * Shares low-level cursor and `0xFD` immediate decoding with [CoreWasmParser] via
 * [WasmBinaryReader], while intentionally keeping best-effort error recovery so unknown trailing
 * encodings never fail `Wasm2KtCheckTask`.
 *
 * Invariant: whenever `decomposer/src/lib.rs` enables additional Core Wasm proposals with new
 * instruction encodings (such as `0xFB` GC or `0xFE` threads), update this scanner in lockstep so
 * unknown opcodes cannot terminate a function scan before a trailing `0xFD 0x100..0x113`.
 */
object CoreWasmFeatureScanner {
    private val CORE_WASM_NAME = Regex("""^core\d+\.wasm$""")
    private const val SECTION_CODE = 10

    fun scanDecomposedDir(decomposedDir: Path): CoreWasmFeatures {
        if (!Files.isDirectory(decomposedDir)) return CoreWasmFeatures.NONE
        val coreFiles = Files.list(decomposedDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && CORE_WASM_NAME.matches(it.fileName.toString()) }
                .sorted(Comparator.comparing { it.fileName.toString() })
                .toList()
        }
        var usesSimd128 = false
        var usesRelaxedSimd = false
        for (file in coreFiles) {
            val f = scanCoreModule(Files.readAllBytes(file))
            usesSimd128 = usesSimd128 || f.usesSimd128
            usesRelaxedSimd = usesRelaxedSimd || f.usesRelaxedSimd
            if (usesSimd128 && usesRelaxedSimd) break
        }
        return CoreWasmFeatures(usesSimd128 = usesSimd128, usesRelaxedSimd = usesRelaxedSimd)
    }

    fun scanCoreModule(bytes: ByteArray): CoreWasmFeatures {
        if (!WasmBinaryReader.hasValidHeader(bytes)) return CoreWasmFeatures.NONE

        var usesSimd128 = false
        var usesRelaxedSimd = false
        val c = WasmByteCursor(bytes, WasmBinaryReader.WASM_HEADER.size)
        try {
            while (c.hasRemaining()) {
                val sectionId = c.readByte()
                val sectionSize = c.readUleb32()
                val sectionStart = c.pos
                val sectionEnd = if (sectionSize > bytes.size - sectionStart) bytes.size else sectionStart + sectionSize
                if (sectionId == SECTION_CODE) {
                    val codeCursor = WasmByteCursor(bytes, sectionStart, sectionEnd)
                    val funcCount = codeCursor.readUleb32()
                    repeat(funcCount) {
                        val bodySize = codeCursor.readUleb32()
                        val bodyStart = codeCursor.pos
                        val bodyEnd = if (bodySize > sectionEnd - bodyStart) sectionEnd else bodyStart + bodySize
                        val bodyCursor = WasmByteCursor(bytes, bodyStart, bodyEnd)
                        try {
                            val localDeclCount = bodyCursor.readUleb32()
                            repeat(localDeclCount) {
                                bodyCursor.readUleb32()
                                val vt = bodyCursor.readValTypeFirstByte()
                                if (vt == WasmBinaryReader.VALTYPE_V128) usesSimd128 = true
                            }
                            while (bodyCursor.hasRemaining()) {
                                val op = bodyCursor.readByte()
                                when (op) {
                                    0xFD -> {
                                        usesSimd128 = true
                                        val subOp = bodyCursor.readUleb32()
                                        if (WasmBinaryReader.isRelaxedSimdSubOp(subOp)) {
                                            usesRelaxedSimd = true
                                        }
                                        bodyCursor.skipSimdImmediate(subOp)
                                    }
                                    0x00, 0x01, 0x05, 0x0A, 0x0B, 0x0F, 0x19, 0x1A, 0x1B, 0xD1, 0xD3, 0xD4 -> Unit
                                    0x02, 0x03, 0x04, 0x06 -> {
                                        if (bodyCursor.skipBlockType() == WasmBinaryReader.VALTYPE_V128) usesSimd128 = true
                                    }
                                    0x07, 0x08, 0x09, 0x0C, 0x0D, 0x10, 0x12, 0x14, 0x15, 0x18,
                                    0x20, 0x21, 0x22, 0x23, 0x24, 0x25, 0x26,
                                    0xD2, 0xD5, 0xD6,
                                    -> bodyCursor.readUleb32()
                                    0x11, 0x13 -> {
                                        bodyCursor.readUleb32()
                                        bodyCursor.readUleb32()
                                    }
                                    0x0E -> {
                                        val count = bodyCursor.readUleb32()
                                        repeat(count) { bodyCursor.readUleb32() }
                                        bodyCursor.readUleb32()
                                    }
                                    0x1C -> {
                                        val count = bodyCursor.readUleb32()
                                        repeat(count) {
                                            if (bodyCursor.readValTypeFirstByte() == WasmBinaryReader.VALTYPE_V128) usesSimd128 = true
                                        }
                                    }
                                    0x1F -> {
                                        if (bodyCursor.skipBlockType() == WasmBinaryReader.VALTYPE_V128) usesSimd128 = true
                                        val catchCount = bodyCursor.readUleb32()
                                        repeat(catchCount) {
                                            when (bodyCursor.readByte()) {
                                                0x00, 0x01 -> {
                                                    bodyCursor.readUleb32()
                                                    bodyCursor.readUleb32()
                                                }
                                                else -> bodyCursor.readUleb32()
                                            }
                                        }
                                    }
                                    in 0x28..0x3E -> bodyCursor.skipMemArg()
                                    0x3F, 0x40 -> bodyCursor.readUleb32()
                                    0x41, 0x42, 0xD0 -> bodyCursor.skipSleb()
                                    0x43 -> bodyCursor.skipBytes(4)
                                    0x44 -> bodyCursor.skipBytes(8)
                                    in 0x45..0xC4 -> Unit
                                    0xFC -> {
                                        when (bodyCursor.readUleb32()) {
                                            in 0..7 -> Unit
                                            8, 10, 12, 14 -> {
                                                bodyCursor.readUleb32()
                                                bodyCursor.readUleb32()
                                            }
                                            9, 11, 13, 15, 16, 17 -> bodyCursor.readUleb32()
                                            else -> break
                                        }
                                    }
                                    else -> break
                                }
                            }
                        } catch (_: RuntimeException) {
                            // Best-effort scan for malformed/unknown trailing encodings; proceed to next function.
                        }
                        codeCursor.pos = bodyEnd
                    }
                }
                c.pos = sectionEnd
            }
        } catch (_: RuntimeException) {
            // Best-effort scan; return flags observed so far.
        }
        return CoreWasmFeatures(usesSimd128 = usesSimd128, usesRelaxedSimd = usesRelaxedSimd)
    }
}
