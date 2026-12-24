package wasm2kt.bench

import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import kotlin.io.path.name

/**
 * Builds async and WASI 0.3 benchmark components (`async-stream`, `async-pipeline`, `wasi-03`)
 * on the AOT backend and records build-time output size/time stats.
 */
fun main(args: Array<String>) {
    val fixtures = Paths.get(args[0])
    val out = Paths.get(args[1])
    val kotlinOut = out.resolve("kotlin")
    val wasiLibrary = resolveWasiLibraryPath()

    val aotStats = StringBuilder("component\tcomponent_bytes\tcore_modules\tcore_bytes\tfunctions\tsplit_functions\tgenerated_helpers\tclass_files\tclass_bytes\tdata_bytes\tmax_method_bytes\tbuild_ms\n")

    for (name in args.drop(2)) {
        val basePkg = "bench.async." + name.replace('-', '_')
        val aotPkg = "${basePkg}_aot"
        val libs = if (name == "wasi-03") listOf(wasiLibrary) else emptyList()
        val wasm = fixtures.resolve("$name.wasm")

        val aotWork = out.resolve("work/$name-aot")
        aotWork.toFile().deleteRecursively()
        val decomposed = aotWork.resolve("decomposed")
        Decomposer.decompose(wasm, decomposed)
        val coreFiles = Files.list(decomposed).use { s -> s.filter { it.name.matches(Regex("core\\d+\\.wasm")) }.toList() }
        val functions = coreFiles.sumOf { f -> com.dylibso.chicory.wasm.Parser.parse(f).functionSection().functionCount() }

        val aotClasses = aotWork.resolve("classes")
        val aotResources = aotWork.resolve("resources")
        val aotKotlin = aotWork.resolve("kotlin")
        val aotInternalPkg = "$aotPkg.wasm2kt"
        val aStart = System.nanoTime()
        val aotCompiled = AotComponentCompiler.compile(decomposed, aotClasses, aotResources, aotInternalPkg)
        AotComponentCodegen.generate(
            decomposedDir = decomposed,
            outputDir = aotKotlin,
            componentName = "$name-aot",
            packageName = aotPkg,
            compiled = aotCompiled,
            internalPackage = aotInternalPkg,
            libraryClasspath = libs,
        )
        val aBuildMs = (System.nanoTime() - aStart) / 1_000_000
        copyTree(aotKotlin, kotlinOut)
        copyTree(aotClasses, out.resolve("classes"))
        copyTree(aotResources, out.resolve("resources"))

        val aClassFiles = Files.walk(aotClasses).use { s -> s.filter { it.toString().endsWith(".class") }.toList() }
        val aDataBytes = if (Files.exists(aotResources)) {
            Files.walk(aotResources).use { s -> s.filter { it.toString().endsWith(".data") }.mapToLong { Files.size(it) }.sum() }
        } else 0L
        val splitFns = aotCompiled.modules.values.sumOf { it.stats.splitFunctions }
        val genHelpers = aotCompiled.modules.values.sumOf { it.stats.generatedSplitHelpers }
        val maxMethodBytes = aotCompiled.modules.values.maxOfOrNull { it.stats.maxMethodCodeBytes } ?: 0
        aotStats.append(
            listOf(
                name, Files.size(wasm), coreFiles.size, coreFiles.sumOf { Files.size(it) }, functions,
                splitFns, genHelpers, aClassFiles.size, aClassFiles.sumOf { Files.size(it) },
                aDataBytes, maxMethodBytes, aBuildMs,
            ).joinToString("\t"),
        ).append('\n')

        println("prepared async $name: aot=${aBuildMs}ms (classes=${aClassFiles.sumOf { Files.size(it) }}B, data=${aDataBytes}B)")
    }
    Files.writeString(out.resolve("async-aot-build-stats.tsv"), aotStats)
    print(aotStats)
}

private fun resolveWasiLibraryPath(): Path {
    val url = requireNotNull(object {}.javaClass.getResource("/META-INF/wasm2kt/interfaces/wasm2kt.wasi.json"))
    return when (url.protocol) {
        "jar" -> Paths.get(java.net.URI(url.path.substringBefore("!")))
        "file" -> Paths.get(url.toURI()).parent.parent.parent.parent
        else -> error("Unsupported manifest URI: $url")
    }
}

private fun copyTree(from: Path, to: Path) {
    if (!Files.exists(from)) return
    Files.walk(from).use { s ->
        s.forEach { p ->
            val t = to.resolve(from.relativize(p).toString())
            if (Files.isDirectory(p)) Files.createDirectories(t)
            else Files.copy(p, t, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
