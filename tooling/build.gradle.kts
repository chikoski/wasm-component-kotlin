import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Build-time tooling shared by the Gradle plugin and CLI: decompose components and parse WIT
// using the self-hosted AOT decomposer, compile core modules to JVM bytecode, and generate
// Kotlin bindings.
plugins {
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

val codegen = sourceSets.create("codegen")

val selfHostedDecomposerDir = layout.buildDirectory.dir("generated/self-hosted-decomposer")
val selfHostedKotlinDir = selfHostedDecomposerDir.map { it.dir("kotlin") }
val selfHostedClassesDir = selfHostedDecomposerDir.map { it.dir("classes") }
val selfHostedResourcesDir = selfHostedDecomposerDir.map { it.dir("resources") }

dependencies {
    val codegenApi = "codegenApi"
    val codegenImplementation = "codegenImplementation"

    codegenApi(project(":aot-compiler"))
    codegenApi(project(":generator"))
    codegenImplementation(project(":runtime-canonical"))
    codegenImplementation(project(":runtime-aot"))
    codegenImplementation(libs.kotlinpoet)

    api(project(":aot-compiler"))
    api(project(":generator"))
    implementation(project(":runtime-canonical"))
    implementation(project(":runtime-aot"))
    implementation(libs.kotlinpoet)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(project(":runtime-wasi"))
    testImplementation(libs.asm)
    testImplementation(libs.asm.tree)
    testImplementation(kotlin("test"))
    testImplementation(kotlin("compiler-embeddable"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Compile decomposer/dist/ (plan.json, wit.json, core0.wasm) into JVM bytecode + direct-wired
// Kotlin bindings at build time using :aot-compiler with emitLineNumbers = false.
val generateSelfHostedDecomposer = tasks.register<JavaExec>("generateSelfHostedDecomposer") {
    description = "Compiles decomposer/dist/ into self-hosted JVM classes, resources, and Kotlin bindings."
    group = "build"
    val distDir = rootProject.layout.projectDirectory.dir("decomposer/dist")
    inputs.files(
        distDir.file("plan.json"),
        distDir.file("wit.json"),
        distDir.file("core0.wasm"),
    )
    outputs.dir(selfHostedKotlinDir)
    outputs.dir(selfHostedClassesDir)
    outputs.dir(selfHostedResourcesDir)

    classpath = codegen.runtimeClasspath
    mainClass.set("wasm2kt.tooling.selfhost.SelfHostDecomposerDriver")
    args(
        distDir.asFile.absolutePath,
        selfHostedKotlinDir.get().asFile.absolutePath,
        selfHostedClassesDir.get().asFile.absolutePath,
        selfHostedResourcesDir.get().asFile.absolutePath,
    )
}

sourceSets.main {
    compileClasspath += codegen.output + files(selfHostedClassesDir)
    runtimeClasspath += codegen.output + files(selfHostedClassesDir)
    kotlin.srcDir(selfHostedKotlinDir)
    resources.srcDir(selfHostedResourcesDir)
}

sourceSets.test {
    compileClasspath += codegen.output + files(selfHostedClassesDir)
    runtimeClasspath += codegen.output + files(selfHostedClassesDir)
}

tasks.named("compileKotlin") {
    dependsOn(generateSelfHostedDecomposer)
}

tasks.processResources {
    dependsOn(generateSelfHostedDecomposer)
    from(rootProject.file("decomposer/dist/THIRD_PARTY_LICENSES.txt")) {
        into("wasm2kt/tooling")
    }
}

tasks.named<Jar>("jar") {
    dependsOn(generateSelfHostedDecomposer)
    from(codegen.output) {
        exclude("wasm2kt/tooling/selfhost/**")
    }
    from(selfHostedClassesDir)
}

tasks.matching { it.name == "sourcesJar" }.configureEach {
    dependsOn(generateSelfHostedDecomposer)
    if (this is Jar) {
        from(codegen.allSource) {
            exclude("wasm2kt/tooling/selfhost/**")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll("-Xjdk-release=21", "-Xcontext-parameters")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.test {
    useJUnitPlatform()
    systemProperty("wasm2kt.fixtures", rootProject.file("fixtures").absolutePath)
    systemProperty("wasm2kt.examples", rootProject.file("examples").absolutePath)
    systemProperty("wasm2kt.rootDir", rootProject.projectDir.absolutePath)
}
