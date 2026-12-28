package wasm2kt

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.WitHostImportDispatcher
import wasm2kt.testing.JsonBackend
import wasm2kt.testing.JsonHostImports
import wasm2kt.testing.PlanTypes
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals

/**
 * Shared test helper that compiles pre-decomposed fixtures under `fixtures/decomposed/<name>`
 * into cached AOT [ComponentBackendFactory] instances (with zero Chicory or Wasmtime dependency).
 */
internal typealias JsonImports = (key: String, args: JsonArray) -> JsonElement

internal object AotTestComponents {
    private val workRoot: Path = Paths.get("integration-tests/build/aot-test-components").toAbsolutePath()
    private val factoryCache = ConcurrentHashMap<String, ComponentBackendFactory>()

    fun decomposedDir(name: String): Path =
        Paths.get("fixtures/decomposed/$name").toAbsolutePath()

    fun types(name: String): PlanTypes = PlanTypes.fromDirectory(decomposedDir(name))

    fun factory(name: String): ComponentBackendFactory =
        factoryCache.computeIfAbsent(name) { compileFactory(name, decomposedDir(name)) }

    fun openBackend(name: String, imports: WitHostImportDispatcher? = null): ComponentBackend =
        factory(name).instantiate(imports)

    fun openJson(name: String, imports: JsonImports? = null): JsonBackend {
        val types = types(name)
        return JsonBackend(factory(name).instantiate(imports?.let { JsonHostImports(types, it) }), types)
    }

    private fun compileFactory(name: String, decomposedDir: Path): ComponentBackendFactory {
        val base = workRoot.resolve(name)
        val classesDir = base.resolve("classes")
        val resourcesDir = base.resolve("resources")
        val kotlinDir = base.resolve("kotlin")
        val compiledKtDir = base.resolve("compiled-kotlin")
        base.toFile().deleteRecursively()

        val pkg = "wasm2kt.aot.test." + name.lowercase().replace(Regex("[^a-z0-9]+"), "_")
        val internalPkg = "$pkg.wasm2kt"
        val compiled = AotComponentCompiler.compile(decomposedDir, classesDir, resourcesDir, internalPkg)
        AotComponentCodegen.generateComponentOnly(kotlinDir, name, pkg, compiled, internalPkg)

        val sources = Files.walk(kotlinDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".kt") }.map { it.toString() }.toList()
        }
        Files.createDirectories(compiledKtDir)
        val cp = listOf(System.getProperty("java.class.path"), classesDir.toString()).joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", cp, "-d", compiledKtDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Generated AOT test component '$name' must compile")

        val urls = arrayOf(
            compiledKtDir.toUri().toURL(),
            classesDir.toUri().toURL(),
            resourcesDir.toUri().toURL(),
        )
        val loader = URLClassLoader(urls, AotTestComponents::class.java.classLoader)
        val factoryClassName = "$pkg.${AotComponentCodegen.componentObjectName(name)}"
        return loader.loadClass(factoryClassName).getField("INSTANCE").get(null) as ComponentBackendFactory
    }
}
