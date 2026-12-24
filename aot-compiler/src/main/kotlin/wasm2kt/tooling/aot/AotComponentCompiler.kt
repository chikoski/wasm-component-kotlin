@file:OptIn(wasm2kt.runtime.canonical.InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import wasm2kt.tooling.ir.ChicoryWasmAdapter
import wasm2kt.tooling.ir.IrExportKind
import wasm2kt.tooling.ir.IrModule
import wasm2kt.tooling.ir.WasmOp
import java.nio.file.Files
import java.nio.file.Path

/** Result of compiling all core modules of a decomposed component into AOT JVM `.class` files. */
class CompiledAotComponent internal constructor(
    val plan: BuildPlan,
    val modules: Map<Int, CompiledAotModule>,
    val irModules: Map<Int, IrModule>,
)

/**
 * Build-time AOT compiler driver for a decomposed WebAssembly component (`plan.json` + `coreN.wasm`).
 *
 * Emits `.class` files and raw `.data` binary resources without writing `plan.json` or `.meta`
 * resources to the runtime classpath. Supports both synchronous (ADR-0023 Phase 1/2) and async /
 * WASI 0.3 components (Phase 3).
 */
object AotComponentCompiler {
    private val RAW_CALL_TRAMPOLINES = setOf("prepare-call", "sync-start-call", "async-start-call")

    fun compile(
        decomposedDir: Path,
        classesDir: Path,
        resourcesDir: Path,
        packageName: String,
        options: AotCompileOptions = AotCompileOptions(),
    ): CompiledAotComponent {
        Files.createDirectories(classesDir)
        Files.createDirectories(resourcesDir)
        return compileModules(decomposedDir) { ir, baseSimpleName, rawCallable, fixedOverrides ->
            AotCoreCompiler.compileToDirectory(
                ir = ir,
                classesDir = classesDir,
                resourcesDir = resourcesDir,
                packageName = packageName,
                baseSimpleName = baseSimpleName,
                dataResourcePath = null,
                options = if (rawCallable) options.copy(emitRawCallDispatch = true) else options,
                fixedSizeMemoryOverrides = fixedOverrides,
            )
        }
    }

    /**
     * Compiles all core modules of a decomposed component in memory without writing `.class` or
     * `.data` files to disk. Useful when callers only need IR metadata and compilation stats (for
     * example `Wasm2KtGenerateTask`, whose compiled `.class` / `.data` outputs live in `compile`
     * task).
     */
    fun compileInMemory(
        decomposedDir: Path,
        packageName: String,
        options: AotCompileOptions = AotCompileOptions(),
    ): CompiledAotComponent = compileModules(decomposedDir) { ir, baseSimpleName, rawCallable, fixedOverrides ->
        AotCoreCompiler.compile(
            ir = ir,
            packageName = packageName,
            baseSimpleName = baseSimpleName,
            dataResourcePath = null,
            options = if (rawCallable) options.copy(emitRawCallDispatch = true) else options,
            fixedSizeMemoryOverrides = fixedOverrides,
        )
    }

    private inline fun compileModules(
        decomposedDir: Path,
        compileModule: (IrModule, String, Boolean, Map<Int, Int?>) -> CompiledAotModule,
    ): CompiledAotComponent {
        val plan = BuildPlan.fromDirectory(decomposedDir)
        val rawCallableModules = HashSet<Int>()
        for (init in plan.initializers) {
            if (init !is BuildInitializer.Instantiate) continue
            for (arg in init.args) {
                val def = arg.def as? BuildCoreDef.Trampoline ?: continue
                val tr = plan.trampolines[def.index] as? BuildTrampoline.Async ?: continue
                if (tr.kind in RAW_CALL_TRAMPOLINES) {
                    rawCallableModules.add(init.module)
                }
            }
        }
        val irModules = LinkedHashMap<Int, IrModule>(plan.modules.size)
        for (mod in plan.modules) {
            val wasmBytes = Files.readAllBytes(decomposedDir.resolve(mod.file))
            irModules[mod.index] = ChicoryWasmAdapter.convert(wasmBytes, moduleIndex = mod.index)
        }
        val fixedOverridesByModule = computeComponentFixedSizeMemories(plan, irModules)
        val compiledModules = LinkedHashMap<Int, CompiledAotModule>(plan.modules.size)
        for (mod in plan.modules) {
            val ir = irModules.getValue(mod.index)
            compiledModules[mod.index] = compileModule(
                ir,
                "Core${mod.index}",
                mod.index in rawCallableModules,
                fixedOverridesByModule[mod.index] ?: emptyMap(),
            )
        }
        return CompiledAotComponent(plan, compiledModules, irModules)
    }

    private class ActualMemoryInfo(val initialPages: Int, val maxPages: Int?) {
        var canGrow: Boolean = false
    }

    /**
     * Resolves component-wide memory sharing across module instantiations so exported or imported
     * memories that never undergo `memory.grow` anywhere in the component can still use the
     * fixed-size `ByteArray` fast path.
     */
    private fun computeComponentFixedSizeMemories(
        plan: BuildPlan,
        irModules: Map<Int, IrModule>,
    ): Map<Int, Map<Int, Int?>> {
        val planModsByIndex = plan.modules.associateBy { it.index }
        val instanceToModule = HashMap<Int, Int>()
        val actualMemories = ArrayList<ActualMemoryInfo>()
        val instanceSlotToActual = HashMap<Pair<Int, Int>, Int>()
        val moduleSlotBindings = HashMap<Int, HashMap<Int, MutableSet<Int>>>()
        val moduleGrowTargets = irModules.mapValues { (_, ir) ->
            HashSet<Int>().apply {
                for (fn in ir.definedFunctions) {
                    for (insn in fn.instructions) {
                        val op = insn.op
                        if (op is WasmOp.MemoryGrow) add(op.memoryIndex)
                    }
                }
            }
        }

        for (init in plan.initializers) {
            if (init !is BuildInitializer.Instantiate) continue
            val ir = irModules.getValue(init.module)
            val planMod = planModsByIndex.getValue(init.module)
            instanceToModule[init.instance] = init.module
            val slotBindings = moduleSlotBindings.getOrPut(init.module) { HashMap() }

            val queues = buildInstantiateArgQueues(planMod, init)

            for (m in ir.importedMemories) {
                val arg = popInstantiateArg(queues, "memory", m.module, m.name, init)
                val exportRef = (arg.def as? BuildCoreDef.Export)?.ref
                    ?: error("Core module ${init.module} memory import ${m.module}::${m.name} expects Export")
                val exporterIr = irModules.getValue(instanceToModule.getValue(exportRef.instance))
                val exportedMemIdx = exporterIr.exports.first {
                    it.kind == IrExportKind.MEMORY && it.name == exportRef.name
                }.index
                val actualId = instanceSlotToActual.getValue(exportRef.instance to exportedMemIdx)
                instanceSlotToActual[init.instance to m.memoryIndex] = actualId
                slotBindings.getOrPut(m.memoryIndex) { LinkedHashSet() }.add(actualId)
            }
            for (m in ir.definedMemories) {
                val actualId = actualMemories.size
                actualMemories += ActualMemoryInfo(m.type.initialPages, m.type.maxPages)
                instanceSlotToActual[init.instance to m.index] = actualId
                slotBindings.getOrPut(m.index) { LinkedHashSet() }.add(actualId)
            }
            for (growTargetSlot in moduleGrowTargets.getValue(init.module)) {
                val actualId = instanceSlotToActual.getValue(init.instance to growTargetSlot)
                val info = actualMemories[actualId]
                if (info.maxPages != info.initialPages) {
                    info.canGrow = true
                }
            }
        }

        val result = HashMap<Int, Map<Int, Int?>>()
        for ((modIdx, slotBindings) in moduleSlotBindings) {
            val overrides = HashMap<Int, Int?>()
            for ((slot, actualIds) in slotBindings) {
                if (actualIds.isEmpty()) continue
                val allFixed = actualIds.all { !actualMemories[it].canGrow }
                val distinctPages = actualIds.map { actualMemories[it].initialPages }.distinct()
                overrides[slot] = if (allFixed && distinctPages.size == 1) distinctPages[0] else null
            }
            result[modIdx] = overrides
        }
        return result
    }

    fun warningsFor(compiled: CompiledAotComponent): List<String> = buildList {
        for ((index, mod) in compiled.modules) {
            val s = mod.stats
            if (s.artOversizedMethods > 0) {
                add(
                    "wasm2kt (AOT): ${s.artOversizedMethods} method(s) of core module $index exceed ART's compiler instruction limit (max ${s.maxMethodCodeBytes} JVM bytes in ${s.maxMethodName}) and may run in ART's interpreter",
                )
            }
            if (s.hotspotOversizedMethods > 0) {
                add(
                    "wasm2kt (AOT): ${s.hotspotOversizedMethods} method(s) of core module $index exceed HotSpot's 8,000-byte JIT limit (DontCompileHugeMethods; max ${s.maxMethodCodeBytes} bytes in ${s.maxMethodName})",
                )
            }
        }
    }
}

@wasm2kt.runtime.canonical.InternalWasm2KtApi
fun buildInstantiateArgQueues(
    planMod: BuildPlanModule,
    init: BuildInitializer.Instantiate,
): HashMap<Triple<String, String, String>, ArrayDeque<BuildInstantiateArg>> {
    val queues = HashMap<Triple<String, String, String>, ArrayDeque<BuildInstantiateArg>>()
    val alignedWithPlanImports = planMod.imports.size == init.args.size &&
        planMod.imports.indices.all {
            planMod.imports[it].module == init.args[it].module && planMod.imports[it].name == init.args[it].name
        }
    for (i in init.args.indices) {
        val arg = init.args[i]
        val kind = if (alignedWithPlanImports) {
            planMod.imports[i].kind
        } else {
            planMod.imports.first { it.module == arg.module && it.name == arg.name }.kind
        }
        queues.getOrPut(Triple(kind, arg.module, arg.name)) { ArrayDeque() }.addLast(arg)
    }
    return queues
}

@wasm2kt.runtime.canonical.InternalWasm2KtApi
fun popInstantiateArg(
    queues: HashMap<Triple<String, String, String>, ArrayDeque<BuildInstantiateArg>>,
    kind: String,
    module: String,
    name: String,
    init: BuildInitializer.Instantiate,
): BuildInstantiateArg =
    queues[Triple(kind, module, name)]?.removeFirstOrNull()
        ?: error("Missing instantiate arg ($kind $module::$name) for core instance ${init.instance} (module ${init.module})")
