@file:OptIn(wasm2kt.runtime.canonical.InternalWasm2KtApi::class)

package wasm2kt.bench

import wasm2kt.tooling.aot.AotCoreCompiler
import wasm2kt.tooling.aot.CompiledAotModule
import wasm2kt.tooling.ir.CoreWasmParser
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Host JVM steady-state benchmark comparing scalar Core Wasm loops against Fixed-Width SIMD128
 * loops compiled through [AotCoreCompiler] (Issue #353).
 *
 * Run via: `./gradlew -Pwasm2kt.bench :benchmarks:benchSimd`
 */
private val SIMD_BENCH_WAT = """
(module
  ;; 3 pages = 192 KiB: A = [0..32768), B = [32768..65536), C = [65536..98304)
  (memory (export "mem") 3 3)

  (func (export "init")
    (local ${'$'}i i32)
    (loop ${'$'}L
      (i32.store8 (local.get ${'$'}i) (i32.and (i32.add (local.get ${'$'}i) (i32.const 17)) (i32.const 255)))
      (i32.store8 (i32.add (local.get ${'$'}i) (i32.const 32768)) (i32.and (i32.mul (local.get ${'$'}i) (i32.const 31)) (i32.const 255)))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 1)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    ;; Populate 8192 finite f32 pairs at [98304..131072) and [131072..163840)
    (local.set ${'$'}i (i32.const 0))
    (loop ${'$'}F
      (f32.store (i32.add (i32.const 98304) (i32.shl (local.get ${'$'}i) (i32.const 2)))
        (f32.mul (f32.convert_i32_s (i32.and (local.get ${'$'}i) (i32.const 255))) (f32.const 0.25)))
      (f32.store (i32.add (i32.const 131072) (i32.shl (local.get ${'$'}i) (i32.const 2)))
        (f32.mul (f32.convert_i32_s (i32.and (i32.add (local.get ${'$'}i) (i32.const 7)) (i32.const 255))) (f32.const 0.5)))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 1)))
      (br_if ${'$'}F (i32.lt_u (local.get ${'$'}i) (i32.const 8192)))
    )
  )

  ;; Zero destination buffer C = [65536..98304) between parity runs
  (func (export "clear_c")
    (memory.fill (i32.const 65536) (i32.const 0) (i32.const 32768))
  )

  ;; Checksum helper over C = [65536..98304)
  (func (export "checksum_c") (result i32)
    (local ${'$'}i i32)
    (local ${'$'}acc i32)
    (loop ${'$'}L
      (local.set ${'$'}acc (i32.add (local.get ${'$'}acc) (i32.load (i32.add (i32.const 65536) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 4)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (local.get ${'$'}acc)
  )

  ;; 1. 32 KiB byte XOR: scalar byte loop, scalar i64 loop, and SIMD v128.xor loop
  (func (export "xor_scalar") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (i32.store8 (i32.add (i32.const 65536) (local.get ${'$'}i))
        (i32.xor
          (i32.load8_u (local.get ${'$'}i))
          (i32.load8_u (i32.add (i32.const 32768) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 1)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  (func (export "xor_scalar64") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (i64.store (i32.add (i32.const 65536) (local.get ${'$'}i))
        (i64.xor
          (i64.load (local.get ${'$'}i))
          (i64.load (i32.add (i32.const 32768) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 8)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  (func (export "xor_simd") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (v128.store (i32.add (i32.const 65536) (local.get ${'$'}i))
        (v128.xor
          (v128.load (local.get ${'$'}i))
          (v128.load (i32.add (i32.const 32768) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 16)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  ;; 2. 32 KiB wrapping i8 add: scalar vs SWAR i8x16.add
  (func (export "i8_add_scalar") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (i32.store8 (i32.add (i32.const 65536) (local.get ${'$'}i))
        (i32.add
          (i32.load8_u (local.get ${'$'}i))
          (i32.load8_u (i32.add (i32.const 32768) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 1)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  (func (export "i8_add_simd") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (v128.store (i32.add (i32.const 65536) (local.get ${'$'}i))
        (i8x16.add
          (v128.load (local.get ${'$'}i))
          (v128.load (i32.add (i32.const 32768) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 16)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  ;; 3. 16384-element signed i16 dot product: scalar vs i32x4.dot_i16x8_s
  (func (export "i16_dot_scalar") (result i32)
    (local ${'$'}i i32)
    (local ${'$'}acc i32)
    (loop ${'$'}L
      (local.set ${'$'}acc
        (i32.add (local.get ${'$'}acc)
          (i32.mul
            (i32.load16_s (local.get ${'$'}i))
            (i32.load16_s (i32.add (i32.const 32768) (local.get ${'$'}i))))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 2)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (local.get ${'$'}acc)
  )

  (func (export "i16_dot_simd") (result i32)
    (local ${'$'}i i32)
    (local ${'$'}acc v128)
    (loop ${'$'}L
      (local.set ${'$'}acc
        (i32x4.add (local.get ${'$'}acc)
          (i32x4.dot_i16x8_s
            (v128.load (local.get ${'$'}i))
            (v128.load (i32.add (i32.const 32768) (local.get ${'$'}i))))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 16)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.add
      (i32.add (i32x4.extract_lane 0 (local.get ${'$'}acc)) (i32x4.extract_lane 1 (local.get ${'$'}acc)))
      (i32.add (i32x4.extract_lane 2 (local.get ${'$'}acc)) (i32x4.extract_lane 3 (local.get ${'$'}acc))))
  )

  ;; 4. 8192-element f32 vector add: scalar vs f32x4.add
  (func (export "f32_add_scalar") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (f32.store (i32.add (i32.const 65536) (local.get ${'$'}i))
        (f32.add
          (f32.load (i32.add (i32.const 98304) (local.get ${'$'}i)))
          (f32.load (i32.add (i32.const 131072) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 4)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )

  (func (export "f32_add_simd") (result i32)
    (local ${'$'}i i32)
    (loop ${'$'}L
      (v128.store (i32.add (i32.const 65536) (local.get ${'$'}i))
        (f32x4.add
          (v128.load (i32.add (i32.const 98304) (local.get ${'$'}i)))
          (v128.load (i32.add (i32.const 131072) (local.get ${'$'}i)))))
      (local.set ${'$'}i (i32.add (local.get ${'$'}i) (i32.const 16)))
      (br_if ${'$'}L (i32.lt_u (local.get ${'$'}i) (i32.const 32768)))
    )
    (i32.load (i32.const 65536))
  )
)
""".trimIndent()

private class InMemoryAotClassLoader(
    private val compiled: CompiledAotModule,
) : ClassLoader(AotCoreCompiler::class.java.classLoader) {
    override fun findClass(name: String): Class<*> {
        val bytes = compiled.classes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }
}

private fun parseWat(wat: String): ByteArray {
    val wasmTools = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
        ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
        ?: "wasm-tools"
    val p = ProcessBuilder(wasmTools, "parse", "-").redirectError(ProcessBuilder.Redirect.PIPE).start()
    p.outputStream.use { it.write(wat.toByteArray()) }
    val out = p.inputStream.readAllBytes()
    val err = p.errorStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "wasm-tools parse failed:\n$err" }
    return out
}

fun main() {
    println("SimdBench on ${environment()}")
    val wasmBytes = parseWat(SIMD_BENCH_WAT)
    val ir = CoreWasmParser.parse(wasmBytes, moduleIndex = 0)
    val compiled = AotCoreCompiler.compile(ir, "wasm2kt.bench.simd", "SimdBenchCore")
    AotCoreCompiler.verifyAll(compiled)

    val loader = InMemoryAotClassLoader(compiled)
    val instClass = loader.loadClass(compiled.instanceBinaryName)
    val inst = instClass.getDeclaredConstructor().newInstance()

    val exportFuncs = compiled.exports.filterIsInstance<wasm2kt.tooling.aot.CompiledExport.Function>()
        .associate { exp ->
            val cls = loader.loadClass(exp.target.ownerInternalName.replace('/', '.'))
            val m = cls.getMethod(exp.target.methodName, instClass)
            exp.name to m
        }

    fun callVoid(name: String) {
        exportFuncs.getValue(name).invoke(null, inst)
    }

    fun callI32(name: String): Int = exportFuncs.getValue(name).invoke(null, inst) as Int

    callVoid("init")

    // Verify exact output parity between scalar and SIMD128 before timing.
    callVoid("clear_c")
    callI32("xor_scalar")
    val xorScalarSum = callI32("checksum_c")
    callVoid("clear_c")
    callI32("xor_scalar64")
    val xorScalar64Sum = callI32("checksum_c")
    callVoid("clear_c")
    callI32("xor_simd")
    val xorSimdSum = callI32("checksum_c")
    check(xorScalarSum == xorScalar64Sum && xorScalarSum == xorSimdSum) {
        "xor parity mismatch: scalar=$xorScalarSum scalar64=$xorScalar64Sum simd=$xorSimdSum"
    }

    callVoid("clear_c")
    callI32("i8_add_scalar")
    val addScalarSum = callI32("checksum_c")
    callVoid("clear_c")
    callI32("i8_add_simd")
    val addSimdSum = callI32("checksum_c")
    check(addScalarSum == addSimdSum) { "i8_add parity mismatch: scalar=$addScalarSum simd=$addSimdSum" }

    val dotScalar = callI32("i16_dot_scalar")
    val dotSimd = callI32("i16_dot_simd")
    check(dotScalar == dotSimd) { "i16_dot parity mismatch: scalar=$dotScalar simd=$dotSimd" }

    callVoid("clear_c")
    callI32("f32_add_scalar")
    val f32ScalarSum = callI32("checksum_c")
    callVoid("clear_c")
    callI32("f32_add_simd")
    val f32SimdSum = callI32("checksum_c")
    check(f32ScalarSum == f32SimdSum) { "f32_add parity mismatch: scalar=$f32ScalarSum simd=$f32SimdSum" }

    // Bind direct MethodHandles to avoid reflection overhead in the timed loop.
    val lookup = java.lang.invoke.MethodHandles.publicLookup()
    fun bindI32(name: String): java.lang.invoke.MethodHandle =
        lookup.unreflect(exportFuncs.getValue(name)).bindTo(inst)

    val xorScalar = bindI32("xor_scalar")
    val xorScalar64 = bindI32("xor_scalar64")
    val xorSimd = bindI32("xor_simd")
    val i8AddScalar = bindI32("i8_add_scalar")
    val i8AddSimd = bindI32("i8_add_simd")
    val i16DotScalar = bindI32("i16_dot_scalar")
    val i16DotSimd = bindI32("i16_dot_simd")
    val f32AddScalar = bindI32("f32_add_scalar")
    val f32AddSimd = bindI32("f32_add_simd")

    val h = Harness()
    h.run("simd", "xor-32k", "scalar-i8") { xorScalar.invokeExact() as Int }
    h.run("simd", "xor-32k", "scalar-i64") { xorScalar64.invokeExact() as Int }
    h.run("simd", "xor-32k", "simd128-v128.xor") { xorSimd.invokeExact() as Int }

    h.run("simd", "i8-add-32k", "scalar-i8") { i8AddScalar.invokeExact() as Int }
    h.run("simd", "i8-add-32k", "simd128-i8x16.add") { i8AddSimd.invokeExact() as Int }

    h.run("simd", "i16-dot-16k", "scalar-i16") { i16DotScalar.invokeExact() as Int }
    h.run("simd", "i16-dot-16k", "simd128-dot_i16x8_s") { i16DotSimd.invokeExact() as Int }

    h.run("simd", "f32-add-8k", "scalar-f32") { f32AddScalar.invokeExact() as Int }
    h.run("simd", "f32-add-8k", "simd128-f32x4.add") { f32AddSimd.invokeExact() as Int }

    h.write("simd-bench.tsv")
}
