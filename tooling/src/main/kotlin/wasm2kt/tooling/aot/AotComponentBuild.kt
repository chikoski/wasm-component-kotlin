package wasm2kt.tooling.aot

import wasm2kt.tooling.Decomposer
import java.nio.file.Path

/**
 * Complete build-time pipeline for a single component using the custom AOT backend
 * (`wasm` -> decompose -> AOT core `.class` + `.data` -> static Kotlin `<Name>Component`),
 * emitting Phase 2 direct static wiring for unmapped synchronous components and Phase 3 async
 * or mapped compatibility wiring where needed.
 *
 * Nothing in [Output.resourcesDir] contains `plan.json` or `.meta` files, and the generated Kotlin
 * has zero Chicory or `kotlinx.serialization` dependencies.
 */
object AotComponentBuild {
    class Output(val kotlinDir: Path, val classesDir: Path, val resourcesDir: Path)

    /** Package holding a component's compiled core modules, kept apart per component. */
    fun internalPackage(packageName: String, componentName: String): String =
        "$packageName.wasm2kt." + componentName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

    fun run(
        component: Path,
        componentName: String,
        packageName: String,
        workDir: Path,
        worldName: String? = null,
        interfaceMappings: Map<String, String> = emptyMap(),
        libraryClasspath: List<Path> = emptyList(),
        options: AotCompileOptions = AotCompileOptions(),
    ): Output {
        val decomposed = workDir.resolve("decomposed")
        Decomposer.decompose(component, decomposed)
        return runFromDecomposed(
            decomposedDir = decomposed,
            componentName = componentName,
            packageName = packageName,
            workDir = workDir,
            worldName = worldName,
            interfaceMappings = interfaceMappings,
            libraryClasspath = libraryClasspath,
            options = options,
        )
    }

    fun runFromDecomposed(
        decomposedDir: Path,
        componentName: String,
        packageName: String,
        workDir: Path,
        worldName: String? = null,
        interfaceMappings: Map<String, String> = emptyMap(),
        libraryClasspath: List<Path> = emptyList(),
        options: AotCompileOptions = AotCompileOptions(),
    ): Output {
        val classes = workDir.resolve("classes")
        val resources = workDir.resolve("resources")
        val kotlin = workDir.resolve("kotlin")
        val internalPackage = internalPackage(packageName, componentName)
        val compiled = AotComponentCompiler.compile(
            decomposedDir = decomposedDir,
            classesDir = classes,
            resourcesDir = resources,
            packageName = internalPackage,
            options = options,
        )
        AotComponentCodegen.generate(
            decomposedDir = decomposedDir,
            outputDir = kotlin,
            componentName = componentName,
            packageName = packageName,
            compiled = compiled,
            internalPackage = internalPackage,
            worldName = worldName,
            interfaceMappings = interfaceMappings,
            libraryClasspath = libraryClasspath,
        )
        return Output(kotlin, classes, resources)
    }
}
