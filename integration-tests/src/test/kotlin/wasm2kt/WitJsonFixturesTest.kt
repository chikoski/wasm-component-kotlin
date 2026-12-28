package wasm2kt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The WIT JSON fixtures that generator's unit tests read (fixtures/<name>.json) must match their
 * `.wit`; they are committed so those tests need no wasm-tools, and this check catches a `.wit`
 * changed without regenerating its JSON.
 */
class WitJsonFixturesTest {
    private val wasmToolsBin: String = System.getenv("WASM_TOOLS_BIN")?.takeIf { it.isNotBlank() }
        ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
        ?: "wasm-tools"

    private val fixtures: Path = Paths.get("fixtures").toAbsolutePath()

    @Test
    fun `committed WIT JSON fixtures match their wit files`() {
        for (name in listOf("calculator", "types", "host-res", "roundtrip")) {
            val process = ProcessBuilder(wasmToolsBin, "component", "wit", fixtures.resolve("$name.wit").toString(), "--json")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "wasm-tools failed for $name.wit:\n$output" }
            assertEquals(
                Json.parseToJsonElement(output),
                Json.parseToJsonElement(Files.readString(fixtures.resolve("$name.json"))),
                "fixtures/$name.json is stale; regenerate it with `wasm-tools component wit fixtures/$name.wit --json > fixtures/$name.json`",
            )
        }
    }

    @Test
    fun `committed WASI 0_3 WIT JSON matches runtime-wasi wit sources`() {
        val wasiDir = Paths.get("runtime-wasi").toAbsolutePath()
        val withFeatures = ProcessBuilder(
            wasmToolsBin,
            "component",
            "wit",
            wasiDir.resolve("wit").toString(),
            "--features",
            "clocks-timezone",
            "--json",
        )
            .redirectErrorStream(true)
            .start()
        val output = withFeatures.inputStream.bufferedReader().readText()
        check(withFeatures.waitFor(60, TimeUnit.SECONDS) && withFeatures.exitValue() == 0) {
            "wasm-tools failed for runtime-wasi/wit (--features clocks-timezone):\n$output"
        }
        val parsedWithFeatures = Json.parseToJsonElement(output)
        assertEquals(
            parsedWithFeatures,
            Json.parseToJsonElement(Files.readString(wasiDir.resolve("wit.json"))),
            "runtime-wasi/wit.json is stale; regenerate it with `runtime-wasi/sync-wit.sh regenerate` (or `wasm-tools component wit runtime-wasi/wit --features clocks-timezone --json > runtime-wasi/wit.json`)",
        )

        // Confirm clocks/timezone is present and marked @unstable(feature = clocks-timezone) when enabled.
        val rootObj = parsedWithFeatures.jsonObject
        val clocksPkg = rootObj.getValue("packages").jsonArray
            .map { it.jsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.content?.startsWith("wasi:clocks@") == true }
        assertNotNull(clocksPkg, "wasi:clocks package must exist in runtime-wasi/wit.json")
        val tzIfaceId = clocksPkg.getValue("interfaces").jsonObject["timezone"]?.jsonPrimitive?.int
        assertNotNull(tzIfaceId, "wasi:clocks/timezone must exist when --features clocks-timezone is enabled")
        val tzIface = rootObj.getValue("interfaces").jsonArray[tzIfaceId].jsonObject
        assertEquals(
            "clocks-timezone",
            tzIface["stability"]?.jsonObject?.get("unstable")?.jsonObject?.get("feature")?.jsonPrimitive?.content,
            "wasi:clocks/timezone must carry @unstable(feature = clocks-timezone)",
        )

        // Without --features, resolving runtime-wasi/wit must succeed and structurally exclude timezone.
        val withoutFeatures = ProcessBuilder(
            wasmToolsBin,
            "component",
            "wit",
            wasiDir.resolve("wit").toString(),
            "--json",
        )
            .redirectErrorStream(true)
            .start()
        val stableOutput = withoutFeatures.inputStream.bufferedReader().readText()
        check(withoutFeatures.waitFor(60, TimeUnit.SECONDS) && withoutFeatures.exitValue() == 0) {
            "wasm-tools failed for runtime-wasi/wit (without --features):\n$stableOutput"
        }
        val stableRoot = Json.parseToJsonElement(stableOutput).jsonObject
        val stableClocksPkg = stableRoot.getValue("packages").jsonArray
            .map { it.jsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.content?.startsWith("wasi:clocks@") == true }
        assertNotNull(stableClocksPkg, "wasi:clocks package must exist without --features")
        assertNull(
            stableClocksPkg.getValue("interfaces").jsonObject["timezone"],
            "wasi:clocks/timezone must be omitted from packages when --features is not specified",
        )
        val stableInterfaces = stableRoot.getValue("interfaces").jsonArray.map { it.jsonObject }
        assertFalse(
            stableInterfaces.any { it["name"]?.jsonPrimitive?.content == "timezone" },
            "interfaces array must not include timezone when --features is not specified",
        )
        for (world in stableRoot.getValue("worlds").jsonArray.map { it.jsonObject }) {
            for ((importKey, item) in world.getValue("imports").jsonObject) {
                val ifaceId = item.jsonObject["interface"]?.jsonObject?.get("id")?.jsonPrimitive?.int
                if (ifaceId != null) {
                    assertTrue(
                        stableInterfaces[ifaceId]["name"]?.jsonPrimitive?.content != "timezone",
                        "world '${world["name"]}' must not import timezone without --features (key=$importKey)",
                    )
                } else {
                    assertFalse(
                        "timezone" in importKey,
                        "world '${world["name"]}' must not import '$importKey' without --features",
                    )
                }
            }
        }
    }
}
