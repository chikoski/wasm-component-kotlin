@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.PlanSchema
import wasm2kt.tooling.aot.AotComponentBuild
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies the build-time decomposer, plan checks, fixture freshness, and AOT component pipeline.
 */
class ComponentBuildTest {
    private val fixtures: Path = Paths.get(System.getProperty("wasm2kt.fixtures"))

    @Test
    fun `decomposer running on Chicory matches the expected outputs`(@TempDir dir: Path) {
        Decomposer.decompose(fixtures.resolve("roundtrip.wasm"), dir)
        val files = dir.listDirectoryEntries().map { it.name }.sorted()
        assertEquals(listOf("core0.wasm", "core1.wasm", "core2.wasm", "plan.json", "wit.json"), files)
        assertTrue(Files.readString(dir.resolve("wit.json")).contains("\"transform-summary\""))
    }

    @Test
    fun `unsupported features are found in the plan`(@TempDir dir: Path) {
        Decomposer.decompose(fixtures.resolve("roundtrip.wasm"), dir.resolve("rt"))
        assertEquals(emptyList(), PlanCheck.unsupportedFeatures(dir.resolve("rt")))

        // Nested components passing a resource: the fused adapter's intrinsics are supported (#70).
        Decomposer.decompose(fixtures.resolve("composed-res.wasm"), dir.resolve("composed"))
        assertEquals(emptyList(), PlanCheck.unsupportedFeatures(dir.resolve("composed")))

        // A fixed-length list (list<T, N>) is not supported yet.
        Decomposer.decompose(fixtures.resolve("fixed-length-list.wasm"), dir.resolve("fll"))
        assertEquals(
            listOf("export 'take' uses a type not supported by this backend: FixedLengthList(TypeFixedLengthListIndex(0))"),
            PlanCheck.unsupportedFeatures(dir.resolve("fll")),
        )
    }

    @Test
    fun `unsupported types are reported with the function that uses them`(@TempDir dir: Path) {
        Files.writeString(
            dir.resolve("plan.json"),
            """
            {"version": ${PlanSchema.SUPPORTED_VERSION},
             "options": [{"index": 0, "async": false}, {"index": 1, "async": true}],
             "imports": [{"index": 0, "name": "my:pkg/io", "path": ["read"]}],
             "streamTables": [
               {"index": 2, "instance": 0, "element": {"k": "unsupported", "detail": "Map(0)"}}
             ],
             "futureTables": [
               {"index": 3, "instance": 0, "element": {"k": "list", "element": {"k": "unsupported", "detail": "FixedLengthList(1)"}}}
             ],
             "trampolines": [
               {"index": 0, "kind": "lower-import", "import": 0, "options": 0,
                "type": {"params": [], "results": [{"k": "unsupported", "detail": "Future(0)"}]}},
               {"index": 1, "kind": "task-return", "instance": 0, "options": 0,
                "results": [{"k": "unsupported", "detail": "Map(1)"}]}
             ],
             "exports": [
               {"instance": null, "name": "run", "options": 1, "type": {"params": [], "results": []}},
               {"instance": "my:pkg/api", "name": "stream", "options": 0,
                "type": {"params": [{"name": "s", "type": {"k": "list", "element": {"k": "unsupported", "detail": "Stream(0)"}}}], "results": []}}
             ]}
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "export 'my:pkg/api#stream' uses a type not supported by this backend: Stream(0)",
                "import 'my:pkg/io#read' uses a type not supported by this backend: Future(0)",
                "task.return uses a type not supported by this backend: Map(1)",
                "stream table 2 uses a type not supported by this backend: Map(0)",
                "future table 3 uses a type not supported by this backend: FixedLengthList(1)",
            ),
            PlanCheck.unsupportedFeatures(dir),
        )
    }

    @Test
    fun `decomposer errors are reported`(@TempDir dir: Path) {
        val notAComponent = dir.resolve("bad.wasm")
        Files.write(notAComponent, byteArrayOf(0, 'a'.code.toByte(), 's'.code.toByte(), 'm'.code.toByte(), 1, 0, 0, 0))
        val e = runCatching { Decomposer.decompose(notAComponent, dir.resolve("out")) }.exceptionOrNull()
        assertTrue(e is IllegalStateException && e.message!!.contains("wasm2kt-decompose failed"), "got $e")
    }

    @Test
    fun `regenerate-fixtures script lists all decomposed test components without drift`(@TempDir dir: Path) {
        val repoRoot = fixtures.parent
        val componentsDir = repoRoot.resolve("fixtures/decomposed")
        val regenerateScript = Files.readString(repoRoot.resolve("decomposer/regenerate-fixtures.sh"))

        val discovered = componentsDir.listDirectoryEntries()
            .filter { Files.isDirectory(it) }
            .map { it.name }
            .sorted()
        val match = Regex("""for\s+name\s+in\s+([^;]+);""").find(regenerateScript)
            ?: error("Missing component loop in decomposer/regenerate-fixtures.sh")
        val listed = match.groupValues[1].trim().split(Regex("""\s+""")).sorted()
        assertEquals(discovered, listed, "Every pre-decomposed test component directory must be listed in decomposer/regenerate-fixtures.sh")

        for (name in listOf("async-pipeline", "wasi-03", "wasi-cli")) {
            val out = dir.resolve(name)
            Decomposer.decompose(fixtures.resolve("$name.wasm"), out)
            val expectedDir = componentsDir.resolve(name)
            val actualFiles = out.listDirectoryEntries().map { it.name }.sorted()
            val expectedFiles = expectedDir.listDirectoryEntries().map { it.name }.sorted()
            assertEquals(expectedFiles, actualFiles, "Decomposed file list drifted for $name")
            for (fileName in expectedFiles) {
                assertTrue(
                    Files.readAllBytes(expectedDir.resolve(fileName)).contentEquals(Files.readAllBytes(out.resolve(fileName))),
                    "$name/$fileName drifted from decomposed fixtures/$name.wasm",
                )
            }
        }
    }

    @Test
    fun `AotComponentBuild emits class and data outputs without plan or meta`(@TempDir dir: Path) {
        val output = AotComponentBuild.run(
            component = fixtures.resolve("counter.wasm"),
            componentName = "counter-aot",
            packageName = "com.example.aotbuild",
            workDir = dir,
        )
        assertTrue(Files.exists(output.kotlinDir.resolve("com/example/aotbuild/CounterAotComponent.kt")))
        val classFiles = Files.walk(output.classesDir).use { s -> s.filter { it.toString().endsWith(".class") }.toList() }
        assertTrue(classFiles.isNotEmpty())
        val resourceFiles = if (Files.exists(output.resourcesDir)) {
            Files.walk(output.resourcesDir).use { s -> s.filter { Files.isRegularFile(it) }.toList() }
        } else emptyList()
        assertTrue(resourceFiles.none { it.toString().endsWith("plan.json") || it.toString().endsWith(".meta") })
    }
}
