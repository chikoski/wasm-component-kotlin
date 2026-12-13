package wasm2kt.bench

import wasm2kt.tooling.aot.AotComponentBuild
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

/**
 * Builds the overhead comparison components (`overhead-wat`, `overhead-rust`, and optimized Rust
 * variants) using the default AOT backend for `:benchmarks:benchOverhead` (#233).
 */
fun main(args: Array<String>) {
    val fixtures = Paths.get(args[0])
    val out = Paths.get(args[1])
    val kotlinOut = out.resolve("kotlin")
    val classesOut = out.resolve("classes")
    val resourcesOut = out.resolve("resources")

    for (name in args.drop(2)) {
        val pkg = "bench.overhead." + name.replace('-', '_')
        val work = out.resolve("work/$name")
        work.toFile().deleteRecursively()
        val built = AotComponentBuild.run(fixtures.resolve("$name.wasm"), name, pkg, work)
        copyTree(built.kotlinDir, kotlinOut)
        copyTree(built.classesDir, classesOut)
        copyTree(built.resourcesDir, resourcesOut)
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
