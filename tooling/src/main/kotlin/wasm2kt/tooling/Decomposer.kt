package wasm2kt.tooling

import wasm2kt.tooling.decomposer.Decomposed
import wasm2kt.tooling.decomposer.DecomposerComponent
import wasm2kt.tooling.decomposer.WitFile
import wasm2kt.tooling.decomposer.decompose as callDecompose
import wasm2kt.tooling.decomposer.getOrElse
import wasm2kt.tooling.decomposer.parseWitDir as callParseWitDir
import wasm2kt.tooling.decomposer.parseWitFile as callParseWitFile
import wasm2kt.tooling.decomposer.withSession
import java.nio.file.Files
import java.nio.file.Path

/**
 * Runs the self-hosted AOT `decomposer` component (`wasm2kt.tooling.decomposer.DecomposerComponent`)
 * compiled at build time from `decomposer/dist/` with zero WASI imports, zero temporary directories,
 * and zero runtime Chicory dependencies.
 *
 * Each call opens a fresh component session with its own `LinearMemory` and instance state, so
 * concurrent calls from multiple threads require no synchronization.
 */
object Decomposer {
    /**
     * The `wit.json` of a decomposed component, for binding generation. Some valid components have no
     * WIT form (e.g. ones exporting bare types); the decomposer then writes `wit-error.txt` instead.
     */
    fun witJson(decomposedDir: Path): Path {
        val wit = decomposedDir.resolve("wit.json")
        if (Files.exists(wit)) return wit
        val reason = decomposedDir.resolve("wit-error.txt").takeIf { Files.exists(it) }?.let { Files.readString(it).trim() }
        throw IllegalStateException("No bindings can be generated: the component's WIT could not be decoded" + (reason?.let { ": $it" } ?: ""))
    }

    /**
     * Decomposes [component] in memory and returns `plan.json`, core modules, and `wit.json`
     * (or `witError` when the component's WIT cannot be decoded).
     */
    fun decomposeBytes(component: ByteArray, description: String = "<bytes>"): Decomposed =
        withSession(DecomposerComponent) {
            callDecompose(component).getOrElse { err ->
                throw IllegalStateException("wasm2kt-decompose failed for $description:\n$err")
            }
        }

    /**
     * Decomposes [component] into [outDir], which receives `plan.json`, `wit.json` (or
     * `wit-error.txt`), and `core<N>.wasm`. Existing unrelated files in [outDir] are left alone;
     * callers should pass a clean directory.
     */
    fun decompose(component: Path, outDir: Path) {
        val input = component.toAbsolutePath()
        require(Files.isRegularFile(input)) { "Component $input does not exist" }
        val output = Files.createDirectories(outDir.toAbsolutePath())
        val bytes = Files.readAllBytes(input)
        val result = decomposeBytes(bytes, input.toString())

        for (mod in result.modules) {
            Files.write(output.resolve(mod.name), mod.bytes)
        }
        Files.writeString(output.resolve("plan.json"), result.planJson)

        Files.deleteIfExists(output.resolve("wit-error.txt"))
        val witJson = result.witJson
        val witError = result.witError
        if (witJson != null) {
            Files.writeString(output.resolve("wit.json"), witJson)
        } else if (witError != null) {
            Files.deleteIfExists(output.resolve("wit.json"))
            Files.writeString(output.resolve("wit-error.txt"), "$witError\n")
        }
    }

    /**
     * Parses a single WIT file (`.wit`, `.wat`, or `.wasm`-encoded WIT package) in memory into
     * `wit.json` matching `wasm-tools component wit --json`.
     */
    fun parseWitFile(file: Path): String {
        val input = file.toAbsolutePath()
        require(Files.isRegularFile(input)) { "WIT input file $input does not exist" }
        val entry = WitFile(path = input.fileName.toString(), contents = Files.readAllBytes(input))
        return withSession(DecomposerComponent) {
            callParseWitFile(entry).getOrElse { err ->
                throw IllegalStateException("Failed to parse WIT file $input:\n$err")
            }
        }
    }

    /**
     * Parses a WIT directory (including non-recursive `deps/` packages) in memory into `wit.json`
     * matching `wasm-tools component wit --json`.
     *
     * Symlink handling mirrors `wit-parser`'s `Resolve::push_dir`:
     * - Top-level directory symlinks are ignored; matching file symlinks are followed.
     * - Inside `deps/`, directory symlinks are followed non-recursively and matching file symlinks
     *   are followed.
     */
    fun parseWitDir(dir: Path): String {
        val root = dir.toAbsolutePath()
        require(Files.isDirectory(root)) { "WIT directory $root does not exist" }
        val entries = collectWitDirEntries(root)
        return withSession(DecomposerComponent) {
            callParseWitDir(entries).getOrElse { err ->
                throw IllegalStateException("Failed to parse WIT directory $root:\n$err")
            }
        }
    }

    /**
     * Extracts `wit.json` from a `.wit` file, `.wat`/`.wasm` encoded WIT package, `.wasm` component,
     * or WIT directory (with optional `deps/`), without invoking an external `wasm-tools` binary.
     */
    fun witJsonFromPath(path: Path): String {
        val input = path.toAbsolutePath()
        require(Files.exists(input)) { "WIT input $input does not exist" }
        if (Files.isDirectory(input)) {
            return parseWitDir(input)
        }
        val name = input.fileName.toString()
        if (name.endsWith(".wit") || name.endsWith(".wat")) {
            return parseWitFile(input)
        }
        val bytes = Files.readAllBytes(input)
        val decomposed = try {
            decomposeBytes(bytes, input.toString())
        } catch (decomposeError: IllegalStateException) {
            // Fall back to encoded WIT package decoding for `.wasm` files produced by `wit-component`.
            return try {
                val entry = WitFile(path = name, contents = bytes)
                withSession(DecomposerComponent) {
                    callParseWitFile(entry).getOrElse { err ->
                        throw IllegalStateException(err)
                    }
                }
            } catch (_: Exception) {
                throw decomposeError
            }
        }
        return decomposed.witJson
            ?: throw IllegalStateException(
                "No bindings can be generated: the component's WIT could not be decoded" +
                    (decomposed.witError?.let { ": $it" } ?: ""),
            )
    }

    private fun collectWitDirEntries(root: Path): List<WitFile> {
        val entries = mutableListOf<WitFile>()
        Files.newDirectoryStream(root).use { stream ->
            for (child in stream.sortedBy { it.fileName.toString() }) {
                val name = child.fileName.toString()
                if (Files.isDirectory(child)) {
                    continue
                }
                if (Files.isRegularFile(child) && name.endsWith(".wit")) {
                    entries += WitFile(path = name, contents = Files.readAllBytes(child))
                }
            }
        }
        val depsDir = root.resolve("deps")
        if (Files.isDirectory(depsDir)) {
            Files.newDirectoryStream(depsDir).use { stream ->
                for (dep in stream.sortedBy { it.fileName.toString() }) {
                    val depName = dep.fileName.toString()
                    if (Files.isDirectory(dep)) {
                        Files.newDirectoryStream(dep).use { pkgStream ->
                            for (pkgFile in pkgStream.sortedBy { it.fileName.toString() }) {
                                val pkgFileName = pkgFile.fileName.toString()
                                if (Files.isDirectory(pkgFile)) {
                                    continue
                                }
                                if (Files.isRegularFile(pkgFile) && pkgFileName.endsWith(".wit")) {
                                    entries += WitFile(
                                        path = "deps/$depName/$pkgFileName",
                                        contents = Files.readAllBytes(pkgFile),
                                    )
                                }
                            }
                        }
                    } else if (
                        Files.isRegularFile(dep) &&
                        (depName.endsWith(".wit") || depName.endsWith(".wat") || depName.endsWith(".wasm"))
                    ) {
                        entries += WitFile(path = "deps/$depName", contents = Files.readAllBytes(dep))
                    }
                }
            }
        }
        return entries
    }
}
