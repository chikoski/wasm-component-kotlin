package wasm2kt.tooling.selfhost

import wasm2kt.tooling.aot.AotCompileOptions
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import wasm2kt.tooling.aot.AotCoreCompiler
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime

/**
 * Build-time driver that compiles `decomposer/dist/` (`plan.json`, `wit.json`, `core0.wasm`)
 * into JVM `.class` files, `.data` resources, and direct-wired Kotlin bindings bundled in `:tooling`.
 *
 * Uses `AotCompileOptions(emitLineNumbers = false)` for both core compilation and component
 * compilation per ADR-0027 Phase 0 PoC findings to avoid line-number table memory spikes and keep
 * the compressed `:tooling` JAR delta small.
 */
object SelfHostDecomposerDriver {
    private const val COMPONENT_NAME = "decomposer"
    private const val PACKAGE_NAME = "wasm2kt.tooling.decomposer"

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 4) {
            "usage: SelfHostDecomposerDriver <dist-dir> <kotlin-out> <classes-out> <resources-out>"
        }
        val distDir = Path.of(args[0])
        val kotlinOut = Path.of(args[1])
        val classesOut = Path.of(args[2])
        val resourcesOut = Path.of(args[3])

        cleanDir(kotlinOut)
        cleanDir(classesOut)
        cleanDir(resourcesOut)

        val internalPkg = AotComponentCodegen.internalPackage(PACKAGE_NAME, COMPONENT_NAME)
        val options = AotCompileOptions(emitLineNumbers = false)

        lateinit var compiled: wasm2kt.tooling.aot.CompiledAotComponent
        val compileNanos = measureNanoTime {
            compiled = AotComponentCompiler.compile(
                decomposedDir = distDir,
                classesDir = classesOut,
                resourcesDir = resourcesOut,
                packageName = internalPkg,
                options = options,
            )
        }

        val reports = mutableListOf<wasm2kt.tooling.aot.VerificationReport>()
        val verifyNanos = measureNanoTime {
            for (mod in compiled.modules.values) {
                reports += AotCoreCompiler.verifyAll(mod)
            }
        }

        val codegenNanos = measureNanoTime {
            AotComponentCodegen.generate(
                decomposedDir = distDir,
                outputDir = kotlinOut,
                componentName = COMPONENT_NAME,
                packageName = PACKAGE_NAME,
                compiled = compiled,
                internalPackage = internalPkg,
            )
        }

        val totalClasses = compiled.modules.values.sumOf { it.classes.size }
        val totalClassBytes = compiled.modules.values.sumOf { m -> m.classes.values.sumOf { it.size.toLong() } }
        val maxCp = compiled.modules.values.maxOfOrNull { it.stats.maxConstantPoolCount } ?: 0
        val maxMethod = compiled.modules.values.maxOfOrNull { it.stats.maxMethodCodeBytes } ?: 0
        val totalMethods = reports.sumOf { it.totalMethods }
        val hotspotOver = reports.sumOf { it.hotspotOversizedMethods }
        val artOver = reports.sumOf { it.artOversizedMethods }
        println(
            "Self-hosted decomposer compiled: " +
                "modules=${compiled.modules.size}, classes=$totalClasses, totalMethods=$totalMethods, " +
                "classBytes=$totalClassBytes, maxConstantPool=$maxCp, maxMethodBytes=$maxMethod, " +
                "hotspotOversized=$hotspotOver, artOversized=$artOver, " +
                "compileMs=${"%.1f".format(compileNanos / 1e6)}, " +
                "verifyMs=${"%.1f".format(verifyNanos / 1e6)}, " +
                "codegenMs=${"%.1f".format(codegenNanos / 1e6)}",
        )
    }

    private fun cleanDir(dir: Path) {
        if (Files.exists(dir)) {
            Files.walk(dir).sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
        Files.createDirectories(dir)
    }
}
