package wasm2kt.gradle

import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.DomainObjectSet
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.SourceSetContainer

/**
 * Kotlin/JVM: generated sources join `main`, the compiled-modules jar joins `implementation`.
 *
 * Only Gradle API types are used here: the Kotlin plugin's classes are not always visible to this
 * plugin's class loader (e.g. when the plugins are declared in different build scripts).
 */
internal object KotlinJvmWiring {
    fun wire(project: Project, extension: Wasm2KtExtension, components: DomainObjectSet<ComponentTasks>) {
        enableContextParameters(project)
        val main = project.extensions.getByType(SourceSetContainer::class.java).getByName("main")
        val kotlinSources = main.extensions.getByName("kotlin") as SourceDirectorySet
        // Libraries that may provide interfaces (ADR-0014): module and project dependencies, not the
        // file dependencies this plugin adds (the compiled core modules).
        val libraries = project.configurations.named(main.compileClasspathConfigurationName).map { config ->
            config.incoming.artifactView { view ->
                view.componentFilter { id -> id is ModuleComponentIdentifier || id is ProjectComponentIdentifier }
            }.files
        }
        components.all { c ->
            c.generate.configure { t ->
                t.libraryClasspath.from(extension.useLibraryInterfaces.flatMap { use -> libraries.map { if (use) it else project.files() } })
            }
            kotlinSources.srcDir(c.generate.flatMap { it.outputDir })
            project.dependencies.add("implementation", project.files(c.compile.flatMap { it.jar }))
        }
    }
}

/**
 * Android: the compiled-modules jar is an `implementation` file dependency (dexed and shrunk like
 * any library). Generated sources are registered per variant through the Variant API, which owns
 * the output location, so each variant gets its own (cheap) generate task.
 */
internal object AndroidWiring {
    fun wire(project: Project, extension: Wasm2KtExtension, components: DomainObjectSet<ComponentTasks>) {
        components.all { c -> project.dependencies.add("implementation", project.files(c.compile.flatMap { it.jar })) }
        // Covers both the kotlin-android plugin and AGP 9's built-in Kotlin support.
        enableContextParameters(project)

        val androidComponents = project.extensions.getByType(AndroidComponentsExtension::class.java)
        androidComponents.onVariants(androidComponents.selector().all()) { variant ->
            val variantName = variant.name
            val variantCap = variantName.replaceFirstChar(Char::uppercaseChar)
            val minSdkApi = variant.minSdk.apiLevel
            val minSdkCode = variant.minSdk.codename
            for (c in components) {
                val verifyAndroidApi = project.tasks.register(
                    "wasm2ktVerifyAndroidApi${c.cap}$variantCap",
                    Wasm2KtVerifyAndroidApiTask::class.java,
                ) { t ->
                    t.group = Wasm2KtPlugin.GROUP
                    t.description = "Verifies Android minSdk compatibility for the '${c.component.name}' component ($variantName)."
                    t.coreFeatures.set(c.check.flatMap { it.coreFeatures })
                    t.componentName.set(c.component.name)
                    t.sourceName.set(c.component.source.map { it.asFile.name })
                    t.variantName.set(variantName)
                    t.minSdkApiLevel.set(minSdkApi)
                    if (minSdkCode != null) {
                        t.minSdkCodename.set(minSdkCode)
                    }
                    t.stamp.set(c.buildBaseDir.map { it.file("android-api-verified-$variantName.stamp") })
                }
                val shared = c.generate
                val perVariant = project.tasks.register("${shared.name}$variantCap", Wasm2KtGenerateTask::class.java) { t ->
                    t.group = Wasm2KtPlugin.GROUP
                    t.description = "Generates Kotlin bindings for the '${c.component.name}' component ($variantName)."
                    t.decomposedDir.set(c.decompose.flatMap { it.outputDir })
                    t.componentName.set(c.component.name)
                    t.packageName.set(c.component.packageName)
                    t.internalPackage.set(shared.flatMap { it.internalPackage })
                    t.backend.set(shared.flatMap { it.backend })
                    t.world.set(c.component.world)
                    t.interfaceMappings.set(c.component.interfaceMappings)
                    t.dependsOn(c.check, verifyAndroidApi)
                    // Libraries that may provide interfaces (ADR-0014): the classes jars of this variant's module
                    // and project dependencies. Not `variant.compileClasspath`, which also holds the app's own
                    // compiled classes and would make generating depend on compiling.
                    t.libraryClasspath.from(extension.useLibraryInterfaces.map { use -> if (use) androidLibraries(project, variant.name) else project.files() })
                }
                // Kotlin compilations read the variant's Java source directories; `sources.kotlin` is not
                // consumed by every AGP/KGP combination (e.g. AGP 8.9 + KGP 2.2).
                val sources = variant.sources.java
                    ?: error("Variant ${variant.name} has no Java sources to add wasm2kt bindings to")
                sources.addGeneratedSourceDirectory(perVariant, Wasm2KtGenerateTask::outputDir)
            }
        }
    }
}

/** Classes jars (also extracted from AARs) of the module and project dependencies a variant compiles against. */
private fun androidLibraries(project: Project, variantName: String): FileCollection =
    project.configurations.getByName("${variantName}CompileClasspath").incoming.artifactView { view ->
        view.attributes { it.attribute(ARTIFACT_TYPE, "android-classes-jar") }
        view.componentFilter { id -> id is ModuleComponentIdentifier || id is ProjectComponentIdentifier }
    }.files

private val ARTIFACT_TYPE: Attribute<String> = Attribute.of("artifactType", String::class.java)

/**
 * The generated world DSL uses context parameters, still behind a flag in Kotlin 2.2. Configured
 * through the `kotlin` extension reflectively, for the same class-loader reason as above.
 */
internal fun enableContextParameters(project: Project) {
    project.pluginManager.withPlugin("org.jetbrains.kotlin.jvm") { addContextParametersFlag(project) }
    project.pluginManager.withPlugin("org.jetbrains.kotlin.android") { addContextParametersFlag(project) }
    project.pluginManager.withPlugin("com.android.built-in-kotlin") { addContextParametersFlag(project) }
}

private fun addContextParametersFlag(project: Project) {
    val kotlin = project.extensions.findByName("kotlin") ?: return
    try {
        val options = kotlin.javaClass.getMethod("getCompilerOptions").invoke(kotlin)
        @Suppress("UNCHECKED_CAST")
        val args = options.javaClass.getMethod("getFreeCompilerArgs").invoke(options) as ListProperty<String>
        args.add("-Xcontext-parameters")
    } catch (e: ReflectiveOperationException) {
        project.logger.warn("wasm2kt: could not enable -Xcontext-parameters (${e.javaClass.simpleName}); add it to your Kotlin compiler options")
    }
}
