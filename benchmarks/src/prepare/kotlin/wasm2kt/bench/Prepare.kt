package wasm2kt.bench

import wasm2kt.ast.WitResolve
import wasm2kt.generator.WitToKotlinPoetConverter
import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.name

/**
 * Builds the benchmark components on the AOT backend and records build-time statistics.
 * Usage: `Prepare <fixturesDir> <outDir> <name>...`
 */
fun main(args: Array<String>) {
    val fixtures = Paths.get(args[0])
    val out = Paths.get(args[1])
    val kotlinOut = out.resolve("kotlin")
    val aotStats = StringBuilder("component\tcomponent_bytes\tcore_modules\tcore_bytes\tfunctions\tsplit_functions\tgenerated_helpers\tclass_files\tclass_bytes\tdata_bytes\tmax_method_bytes\tbuild_ms\n")
    for (name in args.drop(2)) {
        val pkg = "bench." + name.replace('-', '_')
        val aotWork = out.resolve("work/$name-aot")
        aotWork.toFile().deleteRecursively()
        val wasm = fixtures.resolve("$name.wasm")
        val decomposed = aotWork.resolve("decomposed")
        Decomposer.decompose(wasm, decomposed)

        val coreFiles = Files.list(decomposed).use { s -> s.filter { it.name.matches(Regex("core\\d+\\.wasm")) }.toList() }
        val functions: Int = coreFiles.sumOf { f -> com.dylibso.chicory.wasm.Parser.parse(f).functionSection().functionCount() }

        val aotClasses = aotWork.resolve("classes")
        val aotResources = aotWork.resolve("resources")
        val aotKotlin = aotWork.resolve("kotlin")
        val aotPkg = "$pkg.aot"
        val aotStarted = System.nanoTime()
        val aotCompiled = AotComponentCompiler.compile(decomposed, aotClasses, aotResources, aotPkg)
        // Phase 1 ComponentBackend compatibility bindings + wrapper (for side-by-side Phase 1 vs Phase 2 comparison).
        val resolve = WitResolve.parse(Files.readString(decomposed.resolve("wit.json")))
        WitToKotlinPoetConverter(resolve = resolve, targetPackage = pkg).generate().forEach { it.writeTo(aotKotlin) }
        AotComponentCodegen.generateComponentOnly(
            outputDir = aotKotlin,
            componentName = "$name-aot-p1",
            packageName = pkg,
            compiled = aotCompiled,
            internalPackage = aotPkg,
        )
        // Phase 2 direct-wired World DSL + <Name>AotComponent (ADR-0023).
        AotComponentCodegen.generate(
            decomposedDir = decomposed,
            outputDir = aotKotlin,
            componentName = "$name-aot",
            packageName = "${pkg}_aot",
            compiled = aotCompiled,
            internalPackage = aotPkg,
        )
        val aotBuildMs = (System.nanoTime() - aotStarted) / 1_000_000
        copyTree(aotKotlin, kotlinOut)
        copyTree(aotClasses, out.resolve("classes"))
        copyTree(aotResources, out.resolve("resources"))
        val aotClassFiles = Files.walk(aotClasses).use { s -> s.filter { it.toString().endsWith(".class") }.toList() }
        val aotDataBytes = if (Files.exists(aotResources)) {
            Files.walk(aotResources).use { s -> s.filter { it.toString().endsWith(".data") }.mapToLong { Files.size(it) }.sum() }
        } else 0L
        val splitFns = aotCompiled.modules.values.sumOf { it.stats.splitFunctions }
        val genHelpers = aotCompiled.modules.values.sumOf { it.stats.generatedSplitHelpers }
        val maxMethodBytes = aotCompiled.modules.values.maxOfOrNull { it.stats.maxMethodCodeBytes } ?: 0
        aotStats.append(
            listOf(
                name, Files.size(wasm), coreFiles.size, coreFiles.sumOf { Files.size(it) }, functions,
                splitFns, genHelpers, aotClassFiles.size, aotClassFiles.sumOf { Files.size(it) },
                aotDataBytes, maxMethodBytes, aotBuildMs,
            ).joinToString("\t"),
        ).append('\n')
        println("prepared $name (aot $aotBuildMs ms)")
    }
    Files.writeString(out.resolve("aot-build-stats.tsv"), aotStats)
    print(aotStats)
}

private fun copyTree(from: Path, to: Path) {
    Files.walk(from).use { s ->
        s.forEach { p ->
            val t = to.resolve(from.relativize(p).toString())
            if (Files.isDirectory(p)) Files.createDirectories(t)
            else Files.copy(p, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
