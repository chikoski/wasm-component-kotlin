@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.DOUBLE
import com.squareup.kotlinpoet.FLOAT
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.INT
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.LONG
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.PropertySpec
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.UNIT
import com.squareup.kotlinpoet.asClassName
import com.squareup.kotlinpoet.asTypeName
import wasm2kt.runtime.aot.AotCanonOptions
import wasm2kt.runtime.aot.AotResourceTableDesc
import wasm2kt.runtime.aot.AotSpillFrame
import wasm2kt.runtime.aot.FuncRef
import wasm2kt.runtime.aot.HostTrampoline
import wasm2kt.runtime.aot.V128Result
import wasm2kt.runtime.aot.WasmException
import wasm2kt.runtime.canonical.CanonicalAbi
import wasm2kt.runtime.canonical.FuncType
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.TranscodeOp
import wasm2kt.runtime.canonical.Transcoder
import wasm2kt.runtime.canonical.WitType
import wasm2kt.tooling.ir.IrFuncType
import wasm2kt.tooling.ir.IrMutability
import wasm2kt.tooling.ir.IrValType

/**
 * Shared Core Wasm / [BuildPlan] code-emission utilities used by both Phase 1 (`AotComponentCodegen`)
 * and Phase 2 (`DirectAotComponentEmitter`).
 */
internal class AotPlanEmissionHelper(
    val plan: BuildPlan,
    val compiled: CompiledAotComponent,
    val lowerImportEmitter: (
        out: CodeBlock.Builder,
        trampolineIndex: Int,
        tr: BuildTrampoline.LowerImport,
        paramExprs: List<CodeBlock>,
        paramTypes: List<IrValType>,
        resultTypes: List<IrValType>,
        rawArgsVar: String?,
        returnStyle: ReturnStyle,
    ) -> Unit,
) {
    val instanceToModule: Map<Int, Int> = plan.initializers
        .filterIsInstance<BuildInitializer.Instantiate>()
        .associate { it.instance to it.module }

    val moduleIndicesByModule: Map<Int, ModuleExportIndex> = compiled.modules.mapValues { (_, mod) ->
        ModuleExportIndex(mod)
    }

    enum class ReturnKind { DIRECT, LONG_ARRAY, UNIT_STMT, SCALAR_OR_UNIT }

    class ReturnStyle private constructor(
        val kind: ReturnKind,
        val dstMultiValueClass: ClassName? = null,
    ) {
        companion object {
            val LONG_ARRAY = ReturnStyle(ReturnKind.LONG_ARRAY)
            val UNIT_STMT = ReturnStyle(ReturnKind.UNIT_STMT)
            val SCALAR_OR_UNIT = ReturnStyle(ReturnKind.SCALAR_OR_UNIT)
            fun DIRECT(dstMultiValueClass: ClassName?) = ReturnStyle(ReturnKind.DIRECT, dstMultiValueClass)
        }
    }

    fun emitResourceTablesProperty(type: TypeSpec.Builder) {
        val descType = AotResourceTableDesc::class.asClassName()
        val arrayType = ClassName("kotlin", "Array").parameterizedBy(descType)
        val initCode = CodeBlock.builder()
        if (plan.resourceTables.isEmpty()) {
            initCode.add("emptyArray()")
        } else {
            val definedInByResource = LinkedHashMap<Int, Int>()
            for (init in plan.initializers) {
                if (init is BuildInitializer.Resource) {
                    definedInByResource.putIfAbsent(init.resource, init.instance)
                }
            }
            initCode.add("arrayOf(\n").indent()
            for (rt in plan.resourceTables.values.sortedBy { it.index }) {
                val resourceId = rt.resource ?: -1
                val definedIn = rt.resource?.let { definedInByResource[it] } ?: -1
                val dropKey = if (rt.imported) rt.import?.let { plan.imports[it]?.resourceDropKey } else null
                initCode.add(
                    "%T(index = %L, resource = %L, imported = %L, instance = %L, definedInInstance = %L, dropKey = %L),\n",
                    descType,
                    rt.index,
                    resourceId,
                    rt.imported,
                    rt.instance,
                    definedIn,
                    dropKey?.let { CodeBlock.of("%S", it) } ?: CodeBlock.of("null"),
                )
            }
            initCode.unindent().add(")")
        }
        type.addProperty(
            PropertySpec.builder("RESOURCE_TABLES", arrayType, KModifier.PRIVATE)
                .initializer(initCode.build())
                .build(),
        )
    }

    fun emitTrapMessageArrays(type: TypeSpec.Builder) {
        val nullableStringArray = ClassName("kotlin", "Array").parameterizedBy(String::class.asTypeName().copy(nullable = true))
        for ((idx, tr) in plan.trampolines.entries.sortedBy { it.key }) {
            if (tr !is BuildTrampoline.Trap) continue
            val code = CodeBlock.builder()
            if (tr.messages.isEmpty()) {
                code.add("emptyArray()")
            } else {
                code.add("arrayOf(")
                tr.messages.forEachIndexed { i, msg ->
                    if (i > 0) code.add(", ")
                    if (msg == null) code.add("null") else code.add("%S", msg)
                }
                code.add(")")
            }
            type.addProperty(
                PropertySpec.builder("TRAP_MESSAGES_$idx", nullableStringArray, KModifier.PRIVATE)
                    .initializer(code.build())
                    .build(),
            )
        }
    }

    fun emitInstantiateCore(body: CodeBlock.Builder, init: BuildInitializer.Instantiate) {
        val ir = compiled.irModules.getValue(init.module)
        val compiledMod = compiled.modules.getValue(init.module)
        val planMod = plan.modules.first { it.index == init.module }
        val instClass = classNameFromInternal(compiledMod.instanceInternalName)

        val argQueues = buildInstantiateArgQueues(planMod, init)
        val ctorArgs = ArrayList<CodeBlock>()

        // 1. Imported memories.
        for (m in ir.importedMemories) {
            val arg = popInstantiateArg(argQueues, "memory", m.module, m.name, init)
            val exportRef = (arg.def as? BuildCoreDef.Export)?.ref
                ?: error("Core module ${init.module} memory import ${m.module}::${m.name} expects Export, got ${arg.def}")
            val exp = memExport(exportRef)
            ctorArgs += CodeBlock.of("inst_%L.%L", exportRef.instance, exp.fieldName)
        }

        // 2. Imported tables.
        for (t in ir.importedTables) {
            val arg = popInstantiateArg(argQueues, "table", t.module, t.name, init)
            val exportRef = (arg.def as? BuildCoreDef.Export)?.ref
                ?: error("Core module ${init.module} table import ${t.module}::${t.name} expects Export, got ${arg.def}")
            val exp = tabExport(exportRef)
            ctorArgs += CodeBlock.of("inst_%L.%L", exportRef.instance, exp.fieldName)
        }

        // 3. Imported globals.
        for (g in ir.importedGlobals) {
            val arg = popInstantiateArg(argQueues, "global", g.module, g.name, init)
            val expectsVar = g.globalType.mutability == IrMutability.VAR
            if (!expectsVar && g.globalType.valueType == IrValType.V128) {
                val d = arg.def
                if (d is BuildCoreDef.Export) {
                    val exp = globExport(d.ref)
                    if (exp.isBoxedCell) {
                        ctorArgs += CodeBlock.of("inst_%L.%L.lo", d.ref.instance, exp.fieldName)
                        ctorArgs += CodeBlock.of("inst_%L.%L.hi", d.ref.instance, exp.fieldName)
                    } else {
                        ctorArgs += CodeBlock.of("inst_%L.%L_lo", d.ref.instance, exp.fieldName)
                        ctorArgs += CodeBlock.of("inst_%L.%L_hi", d.ref.instance, exp.fieldName)
                    }
                } else {
                    error("Core module ${init.module} v128 global import ${g.module}::${g.name} has unsupported def $d")
                }
            } else {
                ctorArgs += when (val d = arg.def) {
                    is BuildCoreDef.InstanceFlags -> if (expectsVar) {
                        CodeBlock.of("flags_%L", d.index)
                    } else {
                        CodeBlock.of("flags_%L.value", d.index)
                    }
                    is BuildCoreDef.TaskMayBlock -> if (expectsVar) {
                        CodeBlock.of("taskMayBlock")
                    } else {
                        CodeBlock.of("taskMayBlock.value")
                    }
                    is BuildCoreDef.Export -> {
                        val exp = globExport(d.ref)
                        if (!expectsVar && exp.isBoxedCell) {
                            CodeBlock.of("inst_%L.%L.value", d.ref.instance, exp.fieldName)
                        } else {
                            CodeBlock.of("inst_%L.%L", d.ref.instance, exp.fieldName)
                        }
                    }
                    else -> error("Core module ${init.module} global import ${g.module}::${g.name} has unsupported def $d")
                }
            }
        }

        // 3b. Imported tags.
        for (tag in ir.importedTags) {
            val arg = popInstantiateArg(argQueues, "tag", tag.module, tag.name, init)
            val exportRef = (arg.def as? BuildCoreDef.Export)?.ref
                ?: error("Core module ${init.module} tag import ${tag.module}::${tag.name} expects Export, got ${arg.def}")
            val exp = tagExport(exportRef)
            ctorArgs += CodeBlock.of("inst_%L.%L", exportRef.instance, exp.fieldName)
        }

        // 4 & 5. Imports interface + importedFuncRefs array when the module imports functions.
        if (ir.importedFunctions.isNotEmpty()) {
            val funcArgs = ir.importedFunctions.map { f ->
                f to popInstantiateArg(argQueues, "func", f.module, f.name, init)
            }
            val importsIfaceClass = classNameFromInternal(compiledMod.importsInterfaceInternalName!!)

            // 4. object : CoreMInstance.Imports { ... }
            val importsObj = CodeBlock.builder()
            importsObj.add("object : %T {\n", importsIfaceClass).indent()
            for ((imp, arg) in funcArgs) {
                val ft = ir.types[imp.typeIndex]
                val directCount = AotNames.countDirectParams(ft.params)
                val returnType = kotlinResultType(compiledMod.instanceInternalName, ft.results)
                importsObj.add("override fun %L(", AotNames.importBridgeName(imp.funcIndex))
                var sigIdx = 0
                for (p in 0 until directCount) {
                    if (sigIdx > 0) importsObj.add(", ")
                    if (ft.params[p] == IrValType.V128) {
                        importsObj.add("p%L_lo: %T, p%L_hi: %T", p, LONG, p, LONG)
                    } else {
                        importsObj.add("p%L: %T", p, kotlinTypeForVal(ft.params[p]))
                    }
                    sigIdx++
                }
                if (directCount < ft.params.size) {
                    if (sigIdx > 0) importsObj.add(", ")
                    importsObj.add("spill: %T", AotSpillFrame::class)
                }
                importsObj.add(")")
                if (returnType != UNIT) {
                    importsObj.add(": %T", returnType)
                }
                importsObj.add(" {\n").indent()

                val paramExprs = ArrayList<CodeBlock>(ft.params.size)
                val v128Args = HashMap<Int, Pair<CodeBlock, CodeBlock>>()
                for (p in 0 until directCount) {
                    if (ft.params[p] == IrValType.V128) {
                        v128Args[p] = CodeBlock.of("p%L_lo", p) to CodeBlock.of("p%L_hi", p)
                        paramExprs += CodeBlock.of("p%L_lo", p)
                    } else {
                        paramExprs += CodeBlock.of("p%L", p)
                    }
                }
                if (directCount < ft.params.size) {
                    val spillCounter = SpillSlotCounter()
                    for (p in directCount until ft.params.size) {
                        val vt = ft.params[p]
                        val sIdx = spillCounter.next(vt)
                        if (vt == IrValType.V128) {
                            importsObj.addStatement("val op_%L_lo = spill.v128[%L]", p, sIdx * 2)
                            importsObj.addStatement("val op_%L_hi = spill.v128[%L]", p, sIdx * 2 + 1)
                            v128Args[p] = CodeBlock.of("op_%L_lo", p) to CodeBlock.of("op_%L_hi", p)
                            paramExprs += CodeBlock.of("op_%L_lo", p)
                        } else {
                            val opVar = "op_$p"
                            val field = spillArrayField(vt)
                            when {
                                vt.isFuncRefHierarchy() -> importsObj.addStatement("val %L = spill.%L[%L] as %T?", opVar, field, sIdx, FuncRef::class)
                                vt.isExnRefHierarchy() -> importsObj.addStatement("val %L = spill.%L[%L] as %T?", opVar, field, sIdx, WasmException::class)
                                else -> importsObj.addStatement("val %L = spill.%L[%L]", opVar, field, sIdx)
                            }
                            paramExprs += CodeBlock.of("%L", opVar)
                        }
                    }
                }

                val dstMvClass = if (ft.results.size >= 2) {
                    classNameFromInternal(AotNames.multiValueInternalName(compiledMod.instanceInternalName, ft.results))
                } else {
                    null
                }
                emitDefInvocation(
                    out = importsObj,
                    def = arg.def,
                    paramExprs = paramExprs,
                    paramTypes = ft.params,
                    resultTypes = ft.results,
                    rawArgsVar = null,
                    returnStyle = ReturnStyle.DIRECT(dstMvClass),
                    v128Args = v128Args,
                )
                importsObj.unindent().add("}\n")
            }
            importsObj.unindent().add("}")
            ctorArgs += importsObj.build()

            // 5. Trailing Array<FuncRef> for cross-module funcref / call_indirect.
            val funcRefArray = CodeBlock.builder()
            funcRefArray.add("arrayOf<%T>(\n", FuncRef::class).indent()
            for ((imp, arg) in funcArgs) {
                val ft = ir.types[imp.typeIndex]
                val sig = AotNames.canonicalSignature(ft)
                when (val d = arg.def) {
                    is BuildCoreDef.Export -> {
                        val target = funcExport(d.ref)
                        funcRefArray.add(
                            "%T.core(inst_%L, %L, %S),\n",
                            FuncRef::class,
                            d.ref.instance,
                            target.index,
                            sig,
                        )
                    }
                    else -> {
                        val lambdaArg = if (ft.params.isEmpty()) "_" else "a"
                        funcRefArray.add("%T.host(%S, %T { %L ->\n", FuncRef::class, sig, HostTrampoline::class, lambdaArg).indent()
                        emitDefInvocation(
                            out = funcRefArray,
                            def = d,
                            paramExprs = unpackLongArrayArgs("a", ft.params),
                            paramTypes = ft.params,
                            resultTypes = ft.results,
                            rawArgsVar = if (ft.params.isNotEmpty()) "a" else null,
                            returnStyle = ReturnStyle.LONG_ARRAY,
                        )
                        funcRefArray.unindent().add("}),\n")
                    }
                }
            }
            funcRefArray.unindent().add(")")
            ctorArgs += funcRefArray.build()
        }

        if (ctorArgs.isEmpty()) {
            body.addStatement("inst_%L = %T()", init.instance, instClass)
        } else {
            body.add("inst_%L = %T(\n", init.instance, instClass).indent()
            ctorArgs.forEach { argCode ->
                body.add(argCode).add(",\n")
            }
            body.unindent().add(")\n")
        }
    }

    fun emitDefInvocation(
        out: CodeBlock.Builder,
        def: BuildCoreDef,
        paramExprs: List<CodeBlock>,
        paramTypes: List<IrValType>,
        resultTypes: List<IrValType>,
        rawArgsVar: String?,
        returnStyle: ReturnStyle,
        v128Args: Map<Int, Pair<CodeBlock, CodeBlock>> = emptyMap(),
    ) {
        when (def) {
            is BuildCoreDef.Export -> emitExportDefCall(out, def, paramExprs, returnStyle, v128Args)
            is BuildCoreDef.Trampoline -> emitTrampolineDefCall(
                out,
                def.index,
                paramExprs,
                paramTypes,
                resultTypes,
                rawArgsVar,
                returnStyle,
            )
            is BuildCoreDef.Intrinsic -> {
                when {
                    def.name.startsWith("context-get-i32-") -> {
                        val slot = def.name.last() - '0'
                        emitIntToReturn(out, CodeBlock.of("rt.contextGet(%L)", slot), returnStyle)
                    }
                    def.name.startsWith("context-set-i32-") -> {
                        val slot = def.name.last() - '0'
                        out.add("rt.contextSet(%L, ", slot).add(paramExprs[0]).add(")\n")
                        if (returnStyle.kind == ReturnKind.LONG_ARRAY) out.addStatement("null")
                    }
                    else -> out.addStatement("rt.unsupportedTrampoline(%S)", "intrinsic ${def.name}")
                }
            }
            is BuildCoreDef.InstanceFlags,
            is BuildCoreDef.TaskMayBlock,
            -> error("Non-callable core definition $def used as function")
        }
    }

    fun emitExportDefCall(
        out: CodeBlock.Builder,
        def: BuildCoreDef.Export,
        paramExprs: List<CodeBlock>,
        returnStyle: ReturnStyle,
        v128Args: Map<Int, Pair<CodeBlock, CodeBlock>> = emptyMap(),
    ) {
        val exp = funcExport(def.ref)
        val target = exp.target
        val ft = target.funcType
        val targetInstVar = "inst_${def.ref.instance}"
        val directCount = AotNames.countDirectParams(ft.params)

        if (target.overflowParamCount > 0) {
            val spillCounter = SpillSlotCounter()
            for (p in directCount until ft.params.size) {
                val vt = ft.params[p]
                val sIdx = spillCounter.next(vt)
                if (vt == IrValType.V128) {
                    val (loExpr, hiExpr) = v128Args.getValue(p)
                    out.add("%L.spill.v128[%L] = ", targetInstVar, sIdx * 2).add(loExpr).add("\n")
                    out.add("%L.spill.v128[%L] = ", targetInstVar, sIdx * 2 + 1).add(hiExpr).add("\n")
                } else {
                    out.add("%L.spill.%L[%L] = ", targetInstVar, spillArrayField(vt), sIdx)
                        .add(paramExprs[p])
                        .add("\n")
                }
            }
        }

        val ownerClass = classNameFromInternal(target.ownerInternalName)
        val call = CodeBlock.builder()
        call.add("%T.%L(", ownerClass, target.methodName)
        for (p in 0 until directCount) {
            if (ft.params[p] == IrValType.V128) {
                val (loExpr, hiExpr) = v128Args.getValue(p)
                call.add(loExpr).add(", ").add(hiExpr).add(", ")
            } else {
                call.add(paramExprs[p]).add(", ")
            }
        }
        call.add("%L)", targetInstVar)
        val callCode = call.build()

        when (returnStyle.kind) {
            ReturnKind.UNIT_STMT, ReturnKind.SCALAR_OR_UNIT -> {
                out.add(callCode).add("\n")
            }
            ReturnKind.LONG_ARRAY -> {
                when (ft.results.size) {
                    0 -> {
                        out.add(callCode).add("\n")
                        out.addStatement("null")
                    }
                    1 -> {
                        out.add("longArrayOf(").add(packToLong(callCode, ft.results[0])).add(")\n")
                    }
                    else -> {
                        out.add("val mv = ").add(callCode).add("\n")
                        out.add("longArrayOf(")
                        ft.results.forEachIndexed { rIdx, vt ->
                            if (rIdx > 0) out.add(", ")
                            out.add(packToLong(CodeBlock.of("mv.v%L", rIdx), vt))
                        }
                        out.add(")\n")
                    }
                }
            }
            ReturnKind.DIRECT -> {
                when (ft.results.size) {
                    0 -> out.add(callCode).add("\n")
                    1 -> out.add("return ").add(callCode).add("\n")
                    else -> {
                        val dstMvClass = returnStyle.dstMultiValueClass!!
                        val srcMvClass = classNameFromInternal(target.multiValueClassInternalName!!)
                        if (srcMvClass == dstMvClass) {
                            out.add("return ").add(callCode).add("\n")
                        } else {
                            out.add("val mv = ").add(callCode).add("\n")
                            out.addStatement("val res = %T()", dstMvClass)
                            for (rIdx in ft.results.indices) {
                                if (ft.results[rIdx] == IrValType.V128) {
                                    out.addStatement("res.v%L_lo = mv.v%L_lo", rIdx, rIdx)
                                    out.addStatement("res.v%L_hi = mv.v%L_hi", rIdx, rIdx)
                                } else {
                                    out.addStatement("res.v%L = mv.v%L", rIdx, rIdx)
                                }
                            }
                            out.addStatement("return res")
                        }
                    }
                }
            }
        }
    }

    private fun emitTrampolineDefCall(
        out: CodeBlock.Builder,
        trampolineIndex: Int,
        paramExprs: List<CodeBlock>,
        paramTypes: List<IrValType>,
        resultTypes: List<IrValType>,
        rawArgsVar: String?,
        returnStyle: ReturnStyle,
    ) {
        val tr = plan.trampolines[trampolineIndex] ?: error("Unknown trampoline $trampolineIndex")
        when (tr) {
            is BuildTrampoline.LowerImport -> {
                lowerImportEmitter(out, trampolineIndex, tr, paramExprs, paramTypes, resultTypes, rawArgsVar, returnStyle)
            }
            is BuildTrampoline.ResourceNew -> {
                val callCode = CodeBlock.builder()
                    .add("rt.resourceNew(%L, ", tr.table)
                    .add(paramExprs[0])
                    .add(")")
                    .build()
                emitIntToReturn(out, callCode, returnStyle)
            }
            is BuildTrampoline.ResourceRep -> {
                val callCode = CodeBlock.builder()
                    .add("rt.resourceRep(%L, ", tr.table)
                    .add(paramExprs[0])
                    .add(")")
                    .build()
                emitIntToReturn(out, callCode, returnStyle)
            }
            is BuildTrampoline.ResourceDrop -> {
                out.add("rt.resourceDrop(%L, ", tr.table).add(paramExprs[0]).add(")\n")
                if (returnStyle.kind == ReturnKind.LONG_ARRAY) out.addStatement("null")
            }
            is BuildTrampoline.Trap -> {
                out.add("rt.adapterTrap(").add(paramExprs[0]).add(", TRAP_MESSAGES_%L)\n", trampolineIndex)
            }
            is BuildTrampoline.Transcode -> {
                val tcVar = "tc_$trampolineIndex"
                out.addStatement(
                    "val %L = transcoder_%L ?: %T(%T.%L, mem_%L, mem_%L).also { transcoder_%L = it }",
                    tcVar,
                    trampolineIndex,
                    Transcoder::class,
                    TranscodeOp::class,
                    tr.op.name,
                    tr.from,
                    tr.to,
                    trampolineIndex,
                )
                val argsExpr = coreArgsLongArrayExpr(paramExprs, paramTypes, rawArgsVar)
                val callCode = CodeBlock.builder().add("%L.apply(", tcVar).add(argsExpr).add(")").build()
                emitLongArrayToReturn(out, callCode, resultTypes, returnStyle)
            }
            is BuildTrampoline.Unsupported -> {
                out.addStatement("rt.unsupportedTrampoline(%S)", tr.detail)
            }
            is BuildTrampoline.Async -> {
                if (plan.usesAsync) {
                    val argsExpr = coreArgsLongArrayExpr(paramExprs, paramTypes, rawArgsVar, packFuncRef = true)
                    val callCode = CodeBlock.builder()
                        .add("rt.callAsyncTrampoline(%L, ", trampolineIndex)
                        .add(argsExpr)
                        .add(")")
                        .build()
                    emitLongArrayToReturn(out, callCode, resultTypes, returnStyle)
                } else {
                    when (tr.kind) {
                        "enter-sync-call" -> {
                            out.addStatement("rt.enterSyncCall()")
                            if (returnStyle.kind == ReturnKind.LONG_ARRAY) out.addStatement("null")
                        }
                        "exit-sync-call" -> {
                            out.addStatement("rt.exitSyncCall()")
                            if (returnStyle.kind == ReturnKind.LONG_ARRAY) out.addStatement("null")
                        }
                        "resource-transfer-own" -> {
                            val callCode = CodeBlock.builder()
                                .add("rt.resourceTransferOwn(")
                                .add(paramExprs[0]).add(", ")
                                .add(paramExprs[1]).add(", ")
                                .add(paramExprs[2]).add(")")
                                .build()
                            emitIntToReturn(out, callCode, returnStyle)
                        }
                        "resource-transfer-borrow" -> {
                            val callCode = CodeBlock.builder()
                                .add("rt.resourceTransferBorrow(")
                                .add(paramExprs[0]).add(", ")
                                .add(paramExprs[1]).add(", ")
                                .add(paramExprs[2]).add(")")
                                .build()
                            emitIntToReturn(out, callCode, returnStyle)
                        }
                        else -> out.addStatement("rt.unsupportedTrampoline(%S)", tr.kind)
                    }
                }
            }
        }
    }

    fun coreArgsLongArrayExpr(
        paramExprs: List<CodeBlock>,
        paramTypes: List<IrValType>,
        rawArgsVar: String?,
        packFuncRef: Boolean = false,
    ): CodeBlock {
        if (paramTypes.isEmpty()) return CodeBlock.of("%T.EMPTY_LONG_ARRAY", CanonicalAbi::class)
        if (rawArgsVar != null) return CodeBlock.of("%L", rawArgsVar)
        val b = CodeBlock.builder()
        b.add("longArrayOf(")
        paramTypes.forEachIndexed { i, vt ->
            if (i > 0) b.add(", ")
            b.add(packToLong(paramExprs[i], vt, packFuncRef))
        }
        b.add(")")
        return b.build()
    }

    fun emitIntToReturn(out: CodeBlock.Builder, intCall: CodeBlock, returnStyle: ReturnStyle) {
        when (returnStyle.kind) {
            ReturnKind.DIRECT -> out.add("return ").add(intCall).add("\n")
            ReturnKind.SCALAR_OR_UNIT -> out.add(intCall).add("\n")
            ReturnKind.UNIT_STMT -> out.add(intCall).add("\n")
            ReturnKind.LONG_ARRAY -> out.add("longArrayOf((").add(intCall).add(").toLong())\n")
        }
    }

    fun emitLongArrayToReturn(
        out: CodeBlock.Builder,
        callCode: CodeBlock,
        resultTypes: List<IrValType>,
        returnStyle: ReturnStyle,
    ) {
        when (returnStyle.kind) {
            ReturnKind.LONG_ARRAY -> {
                out.add(callCode).add("\n")
            }
            ReturnKind.UNIT_STMT -> {
                out.add(callCode).add("\n")
            }
            ReturnKind.SCALAR_OR_UNIT -> {
                when (resultTypes.size) {
                    0 -> out.add(callCode).add("\n")
                    1 -> {
                        out.add("val raw = ").add(callCode).add("!!\n")
                        out.add(unpackFromLong("raw[0]", resultTypes[0])).add("\n")
                    }
                    else -> error("Scalar return expected, got ${resultTypes.size} results")
                }
            }
            ReturnKind.DIRECT -> {
                when (resultTypes.size) {
                    0 -> out.add(callCode).add("\n")
                    1 -> {
                        out.add("val raw = ").add(callCode).add("!!\n")
                        out.add("return ").add(unpackFromLong("raw[0]", resultTypes[0])).add("\n")
                    }
                    else -> {
                        val dstMvClass = returnStyle.dstMultiValueClass!!
                        out.add("val raw = ").add(callCode).add("!!\n")
                        out.addStatement("val res = %T()", dstMvClass)
                        for (rIdx in resultTypes.indices) {
                            out.add("res.v%L = ", rIdx)
                                .add(unpackFromLong("raw[$rIdx]", resultTypes[rIdx]))
                                .add("\n")
                        }
                        out.addStatement("return res")
                    }
                }
            }
        }
    }

    fun defCoreParamTypes(def: BuildCoreDef): List<IrValType> = when (def) {
        is BuildCoreDef.Export -> funcExport(def.ref).target.funcType.params
        is BuildCoreDef.Trampoline -> trampolineParamTypes(def.index)
        is BuildCoreDef.Intrinsic -> if (def.name.startsWith("context-set-i32-")) listOf(IrValType.I32) else emptyList()
        else -> emptyList()
    }

    fun defCoreResultTypes(def: BuildCoreDef): List<IrValType> = when (def) {
        is BuildCoreDef.Export -> funcExport(def.ref).target.funcType.results
        is BuildCoreDef.Trampoline -> trampolineResultTypes(def.index)
        is BuildCoreDef.Intrinsic -> if (def.name.startsWith("context-get-i32-")) listOf(IrValType.I32) else emptyList()
        else -> emptyList()
    }

    fun trampolineParamTypes(trampolineIndex: Int): List<IrValType> =
        when (val tr = plan.trampolines.getValue(trampolineIndex)) {
            is BuildTrampoline.LowerImport -> {
                val asyncLift = plan.options[tr.options]?.async == true
                val maxFlat = if (asyncLift) CanonicalAbi.MAX_FLAT_ASYNC_PARAMS else CanonicalAbi.MAX_FLAT_PARAMS
                val flatParams = if (tr.type.flatParamCount > maxFlat) {
                    listOf(IrValType.I32)
                } else {
                    tr.type.paramTypes.flatMap { it.flat }.map(::coreTypeToIrValType)
                }
                if (asyncLift) {
                    if (tr.type.results.isNotEmpty()) flatParams + IrValType.I32 else flatParams
                } else if (tr.type.flatResultCount > CanonicalAbi.MAX_FLAT_RESULTS) {
                    flatParams + IrValType.I32
                } else {
                    flatParams
                }
            }
            is BuildTrampoline.ResourceNew -> listOf(IrValType.I32)
            is BuildTrampoline.ResourceRep -> listOf(IrValType.I32)
            is BuildTrampoline.ResourceDrop -> listOf(IrValType.I32)
            is BuildTrampoline.Trap -> listOf(IrValType.I32)
            is BuildTrampoline.Async -> when (tr.kind) {
                "enter-sync-call" -> listOf(IrValType.I32, IrValType.I32, IrValType.I32)
                "exit-sync-call" -> emptyList()
                "resource-transfer-own", "resource-transfer-borrow" -> listOf(IrValType.I32, IrValType.I32, IrValType.I32)
                else -> emptyList()
            }
            is BuildTrampoline.Transcode,
            is BuildTrampoline.Unsupported,
            -> emptyList()
        }

    fun coreTypeToIrValType(ct: CanonicalAbi.CoreType): IrValType = when (ct) {
        CanonicalAbi.CoreType.I32 -> IrValType.I32
        CanonicalAbi.CoreType.I64 -> IrValType.I64
        CanonicalAbi.CoreType.F32 -> IrValType.F32
        CanonicalAbi.CoreType.F64 -> IrValType.F64
    }

    fun trampolineResultTypes(trampolineIndex: Int): List<IrValType> =
        when (val tr = plan.trampolines.getValue(trampolineIndex)) {
            is BuildTrampoline.LowerImport -> if (plan.options[tr.options]?.async == true) listOf(IrValType.I32) else emptyList()
            is BuildTrampoline.ResourceNew -> listOf(IrValType.I32)
            is BuildTrampoline.ResourceRep -> listOf(IrValType.I32)
            is BuildTrampoline.Async -> when (tr.kind) {
                "resource-transfer-own", "resource-transfer-borrow" -> listOf(IrValType.I32)
                else -> emptyList()
            }
            else -> emptyList()
        }

    fun unpackLongArrayArgs(argsVar: String, types: List<IrValType>): List<CodeBlock> =
        types.mapIndexed { idx, vt -> unpackFromLong("$argsVar[$idx]", vt) }

    fun unpackFromLong(expr: String, vt: IrValType): CodeBlock = when (vt) {
        IrValType.I32 -> CodeBlock.of("%L.toInt()", expr)
        IrValType.I64 -> CodeBlock.of("%L", expr)
        IrValType.F32 -> CodeBlock.of("java.lang.Float.intBitsToFloat(%L.toInt())", expr)
        IrValType.F64 -> CodeBlock.of("java.lang.Double.longBitsToDouble(%L)", expr)
        is IrValType.Ref -> when {
            vt.isExnRefHierarchy() -> error("Cannot marshal exnref across LongArray boundary")
            !vt.nullable -> CodeBlock.of(
                "throw %T(%S)",
                UnsupportedOperationException::class,
                "Cannot marshal non-null reference across LongArray boundary",
            )
            vt.isFuncRefHierarchy() -> CodeBlock.of(
                "if (%L == 0L) null else throw %T(%S)",
                expr,
                UnsupportedOperationException::class,
                "Cannot marshal non-null funcref across LongArray boundary",
            )
            else -> CodeBlock.of(
                "if (%L == 0L) null else throw %T(%S)",
                expr,
                UnsupportedOperationException::class,
                "Cannot marshal non-null externref across LongArray boundary",
            )
        }
        IrValType.V128 -> error("Cannot marshal v128 across LongArray boundary")
    }

    fun packToLong(expr: CodeBlock, vt: IrValType, packFuncRef: Boolean = false): CodeBlock = when (vt) {
        IrValType.I32 -> CodeBlock.builder().add("(").add(expr).add(").toLong()").build()
        IrValType.I64 -> expr
        IrValType.F32 -> CodeBlock.builder().add("java.lang.Float.floatToRawIntBits(").add(expr).add(").toLong()").build()
        IrValType.F64 -> CodeBlock.builder().add("java.lang.Double.doubleToRawLongBits(").add(expr).add(")").build()
        is IrValType.Ref -> when {
            vt.isExnRefHierarchy() -> error("Cannot marshal exnref across LongArray boundary")
            !vt.nullable -> if (packFuncRef && vt.isFuncRefHierarchy()) {
                CodeBlock.builder().add("rt.packFuncRef(").add(expr).add(")").build()
            } else {
                CodeBlock.of(
                    "throw %T(%S)",
                    UnsupportedOperationException::class,
                    "Cannot marshal non-null reference across LongArray boundary",
                )
            }
            vt.isFuncRefHierarchy() -> if (packFuncRef) {
                CodeBlock.builder().add("rt.packFuncRef(").add(expr).add(")").build()
            } else {
                CodeBlock.builder()
                    .add("if (").add(expr).add(" == null) 0L else throw %T(%S)", UnsupportedOperationException::class, "Cannot marshal non-null funcref across LongArray boundary")
                    .build()
            }
            else -> CodeBlock.builder()
                .add("if (").add(expr).add(" == null) 0L else throw %T(%S)", UnsupportedOperationException::class, "Cannot marshal non-null externref across LongArray boundary")
                .build()
        }
        IrValType.V128 -> error("Cannot marshal v128 across LongArray boundary")
    }

    fun funcExport(ref: BuildCoreExportRef): CompiledExport.Function =
        exportIndex(ref.instance).functions[ref.name]
            ?: error("Core instance ${ref.instance} has no exported function '${ref.name}'")

    fun memExport(ref: BuildCoreExportRef): CompiledExport.Memory =
        exportIndex(ref.instance).memories[ref.name]
            ?: error("Core instance ${ref.instance} has no exported memory '${ref.name}'")

    fun tabExport(ref: BuildCoreExportRef): CompiledExport.Table =
        exportIndex(ref.instance).tables[ref.name]
            ?: error("Core instance ${ref.instance} has no exported table '${ref.name}'")

    fun globExport(ref: BuildCoreExportRef): CompiledExport.Global =
        exportIndex(ref.instance).globals[ref.name]
            ?: error("Core instance ${ref.instance} has no exported global '${ref.name}'")

    fun tagExport(ref: BuildCoreExportRef): CompiledExport.Tag =
        exportIndex(ref.instance).tags[ref.name]
            ?: error("Core instance ${ref.instance} has no exported tag '${ref.name}'")

    fun exportIndex(instance: Int): ModuleExportIndex {
        val moduleIndex = instanceToModule[instance]
            ?: error("Core instance $instance is not instantiated by plan initializers")
        return moduleIndicesByModule.getValue(moduleIndex)
    }

    fun kotlinTypeForVal(vt: IrValType): TypeName = when (vt) {
        IrValType.I32 -> INT
        IrValType.I64 -> LONG
        IrValType.F32 -> FLOAT
        IrValType.F64 -> DOUBLE
        IrValType.V128 -> V128Result::class.asTypeName()
        is IrValType.Ref -> when {
            vt.isFuncRefHierarchy() -> FuncRef::class.asTypeName().copy(nullable = true)
            vt.isExternRefHierarchy() -> Any::class.asTypeName().copy(nullable = true)
            else -> WasmException::class.asTypeName().copy(nullable = true)
        }
    }

    fun kotlinResultType(instanceInternalName: String, results: List<IrValType>): TypeName = when (results.size) {
        0 -> UNIT
        1 -> kotlinTypeForVal(results[0])
        else -> classNameFromInternal(AotNames.multiValueInternalName(instanceInternalName, results))
    }

    fun spillArrayField(vt: IrValType): String = when (vt) {
        IrValType.I32 -> "i32"
        IrValType.I64 -> "i64"
        IrValType.F32 -> "f32"
        IrValType.F64 -> "f64"
        is IrValType.Ref -> "refs"
        IrValType.V128 -> "v128"
    }

    fun classNameFromInternal(internalName: String): ClassName {
        val lastSlash = internalName.lastIndexOf('/')
        val pkg = if (lastSlash >= 0) internalName.substring(0, lastSlash).replace('/', '.') else ""
        val simple = if (lastSlash >= 0) internalName.substring(lastSlash + 1) else internalName
        val parts = simple.split('$')
        return ClassName(pkg, parts.first(), *parts.drop(1).toTypedArray())
    }

    companion object {
        val REALLOC_IR_TYPE = IrFuncType(
            params = listOf(IrValType.I32, IrValType.I32, IrValType.I32, IrValType.I32),
            results = listOf(IrValType.I32),
        )
        val DTOR_IR_TYPE = IrFuncType(
            params = listOf(IrValType.I32),
            results = emptyList(),
        )
    }
}

internal class ModuleExportIndex(mod: CompiledAotModule) {
    val functions = LinkedHashMap<String, CompiledExport.Function>()
    val memories = LinkedHashMap<String, CompiledExport.Memory>()
    val tables = LinkedHashMap<String, CompiledExport.Table>()
    val globals = LinkedHashMap<String, CompiledExport.Global>()
    val tags = LinkedHashMap<String, CompiledExport.Tag>()

    init {
        for (exp in mod.exports) {
            when (exp) {
                is CompiledExport.Function -> functions[exp.name] = exp
                is CompiledExport.Memory -> memories[exp.name] = exp
                is CompiledExport.Table -> tables[exp.name] = exp
                is CompiledExport.Global -> globals[exp.name] = exp
                is CompiledExport.Tag -> tags[exp.name] = exp
            }
        }
    }
}

internal class SpillSlotCounter {
    private val counts = IntArray(6)

    fun next(vt: IrValType): Int {
        val k = when (vt) {
            IrValType.I32 -> 0
            IrValType.I64 -> 1
            IrValType.F32 -> 2
            IrValType.F64 -> 3
            is IrValType.Ref -> 4
            IrValType.V128 -> 5
        }
        return counts[k]++
    }
}

/**
 * Deduplicates [FuncType] and reused compound [WitType] subtrees and chunks `FUNC_TYPES`
 * initialization into small helper methods so `<clinit>` stays well below the 64 KB JVM ceiling.
 */
internal class FuncTypePool {
    private val indexByKey = LinkedHashMap<String, Int>()
    private val entries = ArrayList<FuncType>()
    private val standaloneTypes = ArrayList<WitType>()
    private var resolvedHelpers: Map<String, String> = emptyMap()

    fun intern(type: FuncType): Int {
        val key = funcTypeKey(type)
        return indexByKey.getOrPut(key) {
            val id = entries.size
            entries.add(type)
            id
        }
    }

    fun registerType(wt: WitType) {
        standaloneTypes.add(wt)
    }

    fun witTypeCode(t: WitType): CodeBlock = emitWitTypeExpr(t, resolvedHelpers, allowHelperForRoot = true)

    fun emitInto(type: TypeSpec.Builder) {
        val funcTypeClass = FuncType::class.asClassName()
        val arrayType = ClassName("kotlin", "Array").parameterizedBy(funcTypeClass)
        if (entries.isEmpty() && standaloneTypes.isEmpty()) {
            type.addProperty(
                PropertySpec.builder("FUNC_TYPES", arrayType, KModifier.PRIVATE)
                    .initializer("emptyArray()")
                    .build(),
            )
            return
        }

        val counts = LinkedHashMap<String, Int>()
        val repByKey = LinkedHashMap<String, WitType>()
        val order = ArrayList<String>()
        fun countType(t: WitType) {
            if (!isCompound(t)) return
            val k = witTypeKey(t)
            val prev = counts[k] ?: 0
            counts[k] = prev + 1
            if (prev == 0) {
                when (t) {
                    is WitType.Record -> t.fields.forEach { countType(it.second) }
                    is WitType.Tuple -> t.types.forEach { countType(it) }
                    is WitType.ListOf -> countType(t.element)
                    is WitType.MapOf -> {
                        countType(t.key)
                        countType(t.value)
                    }
                    is WitType.Variant -> t.cases.forEach { it.second?.let(::countType) }
                    else -> {}
                }
                repByKey[k] = t
                order.add(k)
            }
        }
        for (ft in entries) {
            ft.params.forEach { countType(it.second) }
            ft.results.forEach { countType(it) }
        }
        for (wt in standaloneTypes) {
            countType(wt)
        }

        val helperNameByKey = LinkedHashMap<String, String>()
        var nextHelper = 0
        for (k in order) {
            if ((counts[k] ?: 0) >= 2) {
                helperNameByKey[k] = "wt_${nextHelper++}"
            }
        }
        resolvedHelpers = helperNameByKey

        for (k in order) {
            val hName = helperNameByKey[k] ?: continue
            val wt = repByKey.getValue(k)
            val expr = emitWitTypeExpr(wt, helperNameByKey, allowHelperForRoot = false)
            type.addFunction(
                FunSpec.builder(hName)
                    .addModifiers(KModifier.PRIVATE)
                    .returns(WitType::class)
                    .addCode(CodeBlock.builder().add("return ").add(expr).add("\n").build())
                    .build(),
            )
        }

        val chunkSize = 32
        val chunks = entries.chunked(chunkSize)
        val nullableArrayType = ClassName("kotlin", "Array").parameterizedBy(funcTypeClass.copy(nullable = true))

        chunks.forEachIndexed { chunkIdx, chunk ->
            val baseIdx = chunkIdx * chunkSize
            val fnBody = CodeBlock.builder()
            chunk.forEachIndexed { offset, ft ->
                fnBody.add("out[%L] = ", baseIdx + offset)
                    .add(emitFuncTypeExpr(ft, helperNameByKey))
                    .add("\n")
            }
            type.addFunction(
                FunSpec.builder("initFuncTypes_$chunkIdx")
                    .addModifiers(KModifier.PRIVATE)
                    .addParameter("out", nullableArrayType)
                    .addCode(fnBody.build())
                    .build(),
            )
        }

        val buildBody = CodeBlock.builder()
        buildBody.addStatement("val out = arrayOfNulls<%T>(%L)", funcTypeClass, entries.size)
        for (chunkIdx in chunks.indices) {
            buildBody.addStatement("initFuncTypes_%L(out)", chunkIdx)
        }
        buildBody.addStatement("return out as %T", arrayType)
        type.addFunction(
            FunSpec.builder("buildFuncTypes")
                .addModifiers(KModifier.PRIVATE)
                .returns(arrayType)
                .addCode(buildBody.build())
                .build(),
        )

        type.addProperty(
            PropertySpec.builder("FUNC_TYPES", arrayType, KModifier.PRIVATE)
                .initializer("buildFuncTypes()")
                .build(),
        )
    }

    private fun emitFuncTypeExpr(ft: FuncType, helpers: Map<String, String>): CodeBlock {
        val b = CodeBlock.builder()
        b.add("%T(", FuncType::class)
        if (ft.params.isEmpty()) {
            b.add("emptyList(), ")
        } else {
            b.add("listOf(")
            ft.params.forEachIndexed { idx, (name, wt) ->
                if (idx > 0) b.add(", ")
                b.add("%S to ", name).add(emitWitTypeExpr(wt, helpers, allowHelperForRoot = true))
            }
            b.add("), ")
        }
        if (ft.results.isEmpty()) {
            b.add("emptyList()")
        } else {
            b.add("listOf(")
            ft.results.forEachIndexed { idx, wt ->
                if (idx > 0) b.add(", ")
                b.add(emitWitTypeExpr(wt, helpers, allowHelperForRoot = true))
            }
            b.add(")")
        }
        if (ft.async) b.add(", async = true")
        b.add(")")
        return b.build()
    }

    private fun emitWitTypeExpr(t: WitType, helpers: Map<String, String>, allowHelperForRoot: Boolean): CodeBlock {
        if (allowHelperForRoot && isCompound(t)) {
            helpers[witTypeKey(t)]?.let { h -> return CodeBlock.of("%L()", h) }
        }
        return when (t) {
            WitType.Bool -> CodeBlock.of("%T", WitType.Bool::class)
            WitType.S8 -> CodeBlock.of("%T", WitType.S8::class)
            WitType.U8 -> CodeBlock.of("%T", WitType.U8::class)
            WitType.S16 -> CodeBlock.of("%T", WitType.S16::class)
            WitType.U16 -> CodeBlock.of("%T", WitType.U16::class)
            WitType.S32 -> CodeBlock.of("%T", WitType.S32::class)
            WitType.U32 -> CodeBlock.of("%T", WitType.U32::class)
            WitType.S64 -> CodeBlock.of("%T", WitType.S64::class)
            WitType.U64 -> CodeBlock.of("%T", WitType.U64::class)
            WitType.F32 -> CodeBlock.of("%T", WitType.F32::class)
            WitType.F64 -> CodeBlock.of("%T", WitType.F64::class)
            WitType.Char -> CodeBlock.of("%T", WitType.Char::class)
            WitType.Str -> CodeBlock.of("%T", WitType.Str::class)
            WitType.ErrorContext -> CodeBlock.of("%T", WitType.ErrorContext::class)
            is WitType.Own -> CodeBlock.of("%T(%L)", WitType.Own::class, t.table)
            is WitType.Borrow -> CodeBlock.of("%T(%L)", WitType.Borrow::class, t.table)
            is WitType.Stream -> CodeBlock.of("%T(%L)", WitType.Stream::class, t.table)
            is WitType.Future -> CodeBlock.of("%T(%L)", WitType.Future::class, t.table)
            is WitType.Unsupported -> CodeBlock.of("%T(%S)", WitType.Unsupported::class, t.detail)
            is WitType.ListOf -> CodeBlock.builder()
                .add("%T(", WitType.ListOf::class)
                .add(emitWitTypeExpr(t.element, helpers, allowHelperForRoot = true))
                .add(")")
                .build()
            is WitType.MapOf -> CodeBlock.builder()
                .add("%T(", WitType.MapOf::class)
                .add(emitWitTypeExpr(t.key, helpers, allowHelperForRoot = true))
                .add(", ")
                .add(emitWitTypeExpr(t.value, helpers, allowHelperForRoot = true))
                .add(")")
                .build()
            is WitType.Tuple -> {
                val b = CodeBlock.builder().add("%T(", WitType.Tuple::class)
                if (t.types.isEmpty()) {
                    b.add("emptyList()")
                } else {
                    b.add("listOf(")
                    t.types.forEachIndexed { idx, et ->
                        if (idx > 0) b.add(", ")
                        b.add(emitWitTypeExpr(et, helpers, allowHelperForRoot = true))
                    }
                    b.add(")")
                }
                b.add(")").build()
            }
            is WitType.Flags -> {
                val b = CodeBlock.builder().add("%T(", WitType.Flags::class)
                if (t.names.isEmpty()) {
                    b.add("emptyList()")
                } else {
                    b.add("listOf(")
                    t.names.forEachIndexed { idx, n ->
                        if (idx > 0) b.add(", ")
                        b.add("%S", n)
                    }
                    b.add(")")
                }
                b.add(")").build()
            }
            is WitType.Record -> {
                val b = CodeBlock.builder().add("%T(", WitType.Record::class)
                if (t.fields.isEmpty()) {
                    b.add("emptyList()")
                } else {
                    b.add("listOf(")
                    t.fields.forEachIndexed { idx, (fName, fType) ->
                        if (idx > 0) b.add(", ")
                        b.add("%S to ", fName).add(emitWitTypeExpr(fType, helpers, allowHelperForRoot = true))
                    }
                    b.add(")")
                }
                b.add(")").build()
            }
            is WitType.Variant -> {
                val b = CodeBlock.builder()
                    .add("%T(%T.%L, ", WitType.Variant::class, WitType.VariantKind::class, t.kind.name)
                if (t.cases.isEmpty()) {
                    b.add("emptyList()")
                } else {
                    b.add("listOf(")
                    t.cases.forEachIndexed { idx, (cName, cType) ->
                        if (idx > 0) b.add(", ")
                        if (cType == null) {
                            b.add("%S to null", cName)
                        } else {
                            b.add("%S to ", cName).add(emitWitTypeExpr(cType, helpers, allowHelperForRoot = true))
                        }
                    }
                    b.add(")")
                }
                b.add(")").build()
            }
        }
    }

    private fun isCompound(t: WitType): Boolean = when (t) {
        is WitType.Record,
        is WitType.Tuple,
        is WitType.ListOf,
        is WitType.MapOf,
        is WitType.Flags,
        is WitType.Variant,
        -> true
        else -> false
    }

    private fun funcTypeKey(ft: FuncType): String = buildString {
        append('(')
        ft.params.forEachIndexed { i, (n, wt) ->
            if (i > 0) append(',')
            append(n.length).append(':').append(n).append('=').append(witTypeKey(wt))
        }
        append(")->(")
        ft.results.forEachIndexed { i, wt ->
            if (i > 0) append(',')
            append(witTypeKey(wt))
        }
        append(')')
        if (ft.async) append(":async")
    }

    private fun witTypeKey(t: WitType): String = when (t) {
        WitType.Bool -> "bool"
        WitType.S8 -> "s8"
        WitType.U8 -> "u8"
        WitType.S16 -> "s16"
        WitType.U16 -> "u16"
        WitType.S32 -> "s32"
        WitType.U32 -> "u32"
        WitType.S64 -> "s64"
        WitType.U64 -> "u64"
        WitType.F32 -> "f32"
        WitType.F64 -> "f64"
        WitType.Char -> "char"
        WitType.Str -> "str"
        WitType.ErrorContext -> "ec"
        is WitType.Own -> "own(${t.table})"
        is WitType.Borrow -> "borrow(${t.table})"
        is WitType.Stream -> "stream(${t.table})"
        is WitType.Future -> "future(${t.table})"
        is WitType.Unsupported -> "unsup(${t.detail.length}:${t.detail})"
        is WitType.ListOf -> "list(${witTypeKey(t.element)})"
        is WitType.MapOf -> "map(${witTypeKey(t.key)},${witTypeKey(t.value)})"
        is WitType.Tuple -> t.types.joinToString(",", prefix = "tuple(", postfix = ")", transform = ::witTypeKey)
        is WitType.Flags -> t.names.joinToString(",", prefix = "flags(", postfix = ")") { "${it.length}:$it" }
        is WitType.Record -> t.fields.joinToString(",", prefix = "rec(", postfix = ")") { (n, ft) ->
            "${n.length}:$n:${witTypeKey(ft)}"
        }
        is WitType.Variant -> t.cases.joinToString(",", prefix = "var(${t.kind.name},", postfix = ")") { (n, ct) ->
            "${n.length}:$n:${ct?.let(::witTypeKey) ?: "_"}"
        }
    }
}
