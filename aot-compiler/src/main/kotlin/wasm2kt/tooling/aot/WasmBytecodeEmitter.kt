@file:OptIn(wasm2kt.runtime.canonical.InternalWasm2KtApi::class)

package wasm2kt.tooling.aot

import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TryCatchBlockNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import wasm2kt.tooling.ir.BinaryOp
import wasm2kt.tooling.ir.IrBlockKind
import wasm2kt.tooling.ir.IrBranchTarget
import wasm2kt.tooling.ir.IrCatchClause
import wasm2kt.tooling.ir.IrFuncType
import wasm2kt.tooling.ir.IrFunction
import wasm2kt.tooling.ir.IrModule
import wasm2kt.tooling.ir.IrStackType
import wasm2kt.tooling.ir.IrTypedInsn
import wasm2kt.tooling.ir.IrValType
import wasm2kt.tooling.ir.LoadKind
import wasm2kt.tooling.ir.SimdBinaryOp
import wasm2kt.tooling.ir.SimdExtractKind
import wasm2kt.tooling.ir.SimdLaneMemKind
import wasm2kt.tooling.ir.SimdLoadKind
import wasm2kt.tooling.ir.SimdReplaceKind
import wasm2kt.tooling.ir.SimdShiftOp
import wasm2kt.tooling.ir.SimdSplatKind
import wasm2kt.tooling.ir.SimdTernaryOp
import wasm2kt.tooling.ir.SimdUnaryOp
import wasm2kt.tooling.ir.StoreKind
import wasm2kt.tooling.ir.UnaryOp
import wasm2kt.tooling.ir.WasmOp

internal data class DispatchCallSite(
    val ownerInternalName: String,
    val methodName: String,
    val methodDescriptor: String,
)

internal interface ModuleEmitContext {
    val ir: IrModule
    val instanceInternalName: String
    val hasElemSegments: Boolean
    val hasDataSegments: Boolean
    val hasFuncRefs: Boolean
    val emitLineNumbers: Boolean
    fun funcTarget(funcIndex: Int): CompiledFunctionTarget
    fun callIndirectDispatcher(funcType: IrFuncType): DispatchCallSite
    fun callRefDispatcher(funcType: IrFuncType): DispatchCallSite
    fun isSharedGlobal(globalIndex: Int): Boolean
    fun isFixedSizeMemory(memoryIndex: Int): Boolean = false
    fun fixedMemoryPages(memoryIndex: Int): Int? = null
    fun multiValueReturnClass(results: List<IrValType>): String
}

/**
 * Directly translates a [FunctionSplitPlan] (root body plus pre-split helpers) into verified-clean
 * ASM [MethodNode]s without `invokedynamic` or `condy`.
 */
internal object WasmBytecodeEmitter {
    fun emitFunctionMethods(
        plan: FunctionSplitPlan,
        ctx: ModuleEmitContext,
    ): List<MethodNode> {
        val methods = ArrayList<MethodNode>(1 + plan.helpers.size + if (plan.usesTrampoline) 1 else 0)
        for (helper in plan.helpers) {
            methods += emitHelperMethod(plan, helper, ctx)
        }
        if (plan.usesTrampoline) {
            methods += emitTailEntryWrapper(plan, ctx)
            methods += emitRootMethod(plan, ctx, isTailStep = true)
        } else {
            methods += emitRootMethod(plan, ctx, isTailStep = false)
        }
        return methods
    }

    private fun emitTailEntryWrapper(
        plan: FunctionSplitPlan,
        ctx: ModuleEmitContext,
    ): MethodNode {
        val fn = plan.fn
        val directCount = AotNames.countDirectParams(fn.type.params)
        val desc = AotNames.staticFuncDescriptor(ctx.instanceInternalName, fn.type, directCount)
        val mn = MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, AotNames.funcMethodName(fn.index), desc, null, null)
        val insns = mn.instructions

        val paramSlots = IntArray(directCount)
        var nextSlot = 0
        for (i in 0 until directCount) {
            paramSlots[i] = nextSlot
            nextSlot += AotNames.slotSize(fn.type.params[i])
        }
        val instSlot = nextSlot++
        val frameSlot = nextSlot++
        val scratchSlot = nextSlot

        insns.add(TypeInsnNode(Opcodes.NEW, AotNames.TAIL_CALL_FRAME_INTERNAL))
        insns.add(InsnNode(Opcodes.DUP))
        insns.add(MethodInsnNode(Opcodes.INVOKESPECIAL, AotNames.TAIL_CALL_FRAME_INTERNAL, "<init>", "()V", false))
        insns.add(VarInsnNode(Opcodes.ASTORE, frameSlot))

        for (i in 0 until directCount) {
            AotNames.emitLoadLocal(insns, fn.type.params[i], paramSlots[i])
        }
        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
        val target = ctx.funcTarget(fn.index)
        val tailDesc = AotNames.staticTailStepDescriptor(ctx.instanceInternalName, fn.type, directCount)
        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, target.ownerInternalName, AotNames.funcTailMethodName(fn.index), tailDesc, false))

        val doneLbl = LabelNode()
        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "hasPending", "Z"))
        insns.add(JumpInsnNode(Opcodes.IFEQ, doneLbl))
        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.TAIL_CALL_TRAMPOLINE_INTERNAL, "run", "(${AotNames.TAIL_CALL_FRAME_DESC})V", false))
        insns.add(doneLbl)

        val results = fn.type.results
        when (results.size) {
            0 -> insns.add(InsnNode(Opcodes.RETURN))
            1 -> {
                val vt = results[0]
                when (vt) {
                    IrValType.I32 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resI32", "I"))
                        insns.add(InsnNode(Opcodes.IRETURN))
                    }
                    IrValType.I64 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resI64", "J"))
                        insns.add(InsnNode(Opcodes.LRETURN))
                    }
                    IrValType.F32 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resF32", "F"))
                        insns.add(InsnNode(Opcodes.FRETURN))
                    }
                    IrValType.F64 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resF64", "D"))
                        insns.add(InsnNode(Opcodes.DRETURN))
                    }
                    IrValType.V128 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "v128Ret", AotNames.V128_RESULT_DESC))
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resV128Lo", "J"))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.V128_RESULT_INTERNAL, "lo", "J"))
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resV128Hi", "J"))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.V128_RESULT_INTERNAL, "hi", "J"))
                        insns.add(InsnNode(Opcodes.ARETURN))
                    }
                    is IrValType.Ref -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resRef", "Ljava/lang/Object;"))
                        if (vt.isFuncRefHierarchy()) {
                            insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                        } else if (vt.isExnRefHierarchy()) {
                            insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                        }
                        insns.add(InsnNode(Opcodes.ARETURN))
                    }
                }
            }
            else -> {
                val tupleClass = ctx.multiValueReturnClass(results)
                val hasRefs = results.any { AotNames.isRef(it) }
                if (hasRefs) {
                    insns.add(TypeInsnNode(Opcodes.NEW, tupleClass))
                    insns.add(InsnNode(Opcodes.DUP))
                    insns.add(MethodInsnNode(Opcodes.INVOKESPECIAL, tupleClass, "<init>", "()V", false))
                } else {
                    val fieldName = "mv_${AotNames.multiValueKey(results)}"
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, "L$tupleClass;"))
                }
                insns.add(VarInsnNode(Opcodes.ASTORE, scratchSlot))
                val counters = TypeSlotCounters()
                for (k in results.indices) {
                    val vt = results[k]
                    val idx = counters.next(vt)
                    if (vt == IrValType.V128) {
                        insns.add(VarInsnNode(Opcodes.ALOAD, scratchSlot))
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "v128Buf", "[J"))
                        pushInt(insns, idx * 2)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v${k}_lo", "J"))
                        insns.add(VarInsnNode(Opcodes.ALOAD, scratchSlot))
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "v128Buf", "[J"))
                        pushInt(insns, idx * 2 + 1)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v${k}_hi", "J"))
                    } else {
                        val (bufField, bufDesc, loadOp) = tailBufFieldTriplet(vt)
                        insns.add(VarInsnNode(Opcodes.ALOAD, scratchSlot))
                        insns.add(VarInsnNode(Opcodes.ALOAD, frameSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, bufField, bufDesc))
                        pushInt(insns, idx)
                        insns.add(InsnNode(loadOp))
                        when {
                            vt.isFuncRefHierarchy() -> insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                            vt.isExnRefHierarchy() -> insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                        }
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v$k", AotNames.jvmDesc(vt)))
                    }
                }
                insns.add(VarInsnNode(Opcodes.ALOAD, scratchSlot))
                insns.add(InsnNode(Opcodes.ARETURN))
            }
        }
        mn.maxStack = 256
        mn.maxLocals = scratchSlot + 2
        return mn
    }

    internal fun tailBufFieldTriplet(vt: IrValType): Triple<String, String, Int> = when (vt) {
        IrValType.I32 -> Triple("i32Buf", "[I", Opcodes.IALOAD)
        IrValType.I64 -> Triple("i64Buf", "[J", Opcodes.LALOAD)
        IrValType.F32 -> Triple("f32Buf", "[F", Opcodes.FALOAD)
        IrValType.F64 -> Triple("f64Buf", "[D", Opcodes.DALOAD)
        IrValType.V128 -> error("V128 uses v128Buf with 2-long indexing")
        is IrValType.Ref ->
            Triple("refBuf", "[Ljava/lang/Object;", Opcodes.AALOAD)
    }

    private fun emitRootMethod(
        plan: FunctionSplitPlan,
        ctx: ModuleEmitContext,
        isTailStep: Boolean,
    ): MethodNode {
        val fn = plan.fn
        val directCount = AotNames.countDirectParams(fn.type.params)
        val methodName = if (isTailStep) AotNames.funcTailMethodName(fn.index) else AotNames.funcMethodName(fn.index)
        val desc = if (isTailStep) {
            AotNames.staticTailStepDescriptor(ctx.instanceInternalName, fn.type, directCount)
        } else {
            AotNames.staticFuncDescriptor(ctx.instanceInternalName, fn.type, directCount)
        }
        val mn = MethodNode(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, methodName, desc, null, null)
        val selfLoopStart = if (plan.hasRootSelfTailCall) LabelNode() else null

        val fl = plan.frameLayout
        if (fl != null) {
            val localSlots = IntArray(fn.allLocals.size) { -1 }
            val paramSlots = IntArray(directCount) { -1 }
            var nextSlot = 0
            for (i in 0 until directCount) {
                paramSlots[i] = nextSlot
                if (!fl.isFrameBacked(i)) {
                    localSlots[i] = nextSlot
                }
                nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
            }
            val instSlot = nextSlot++
            val tailFrameSlot = if (isTailStep) nextSlot++ else -1
            val frameArraySlots = IntArray(LocalFrameLayout.KIND_COUNT) { -1 }
            for ((kind, _) in fl.arrayParams) {
                frameArraySlots[kind] = nextSlot++
            }
            for (i in directCount until fn.params.size) {
                if (!fl.isFrameBacked(i)) {
                    localSlots[i] = nextSlot
                    nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
                }
            }
            for (i in fn.params.size until fn.allLocals.size) {
                if (!fl.isFrameBacked(i) && plan.rootLiveLocalsUsed.get(i)) {
                    localSlots[i] = nextSlot
                    nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
                }
            }
            val builder = BodyEmitter(
                fn = fn,
                ctx = ctx,
                instSlot = instSlot,
                localSlots = localSlots,
                firstScratchSlot = nextSlot,
                mn = mn,
                helperSpec = null,
                baseWasmOffset = fn.instructions.firstOrNull()?.wasmOffset ?: 0,
                frameLayout = fl,
                frameArraySlots = frameArraySlots,
                tailFrameSlot = tailFrameSlot,
                selfLoopStart = selfLoopStart,
            )
            builder.emitFrameAllocations()
            for (i in 0 until directCount) {
                if (fl.isFrameBacked(i)) {
                    val vt = fn.params[i].valType
                    val kind = LocalFrameLayout.kindOf(vt)
                    builder.emitFrameArrayStoreFromLocal(kind, fl.indexInTypeArray[i], vt, paramSlots[i])
                }
            }
            if (directCount < fn.params.size) {
                val spillAlloc = TypeSlotCounters()
                for (i in directCount until fn.params.size) {
                    val vt = fn.params[i].valType
                    val spillIdx = spillAlloc.next(vt)
                    if (fl.isFrameBacked(i)) {
                        val kind = LocalFrameLayout.kindOf(vt)
                        builder.emitFrameArrayStoreFromSpill(kind, fl.indexInTypeArray[i], vt, spillIdx)
                    } else {
                        builder.emitSpillLoadToLocal(vt, spillIdx, localSlots[i])
                    }
                }
            }
            if (selfLoopStart != null) {
                mn.instructions.add(selfLoopStart)
                builder.emitFrameNonParamZeroInit()
            }
            for (i in fn.params.size until fn.allLocals.size) {
                val slot = localSlots[i]
                if (slot >= 0) {
                    builder.emitZeroInitLocal(fn.allLocals[i].valType, slot)
                }
            }
            val rootFrame = ControlBlockState(
                blockId = 0,
                kind = IrBlockKind.FUNCTION,
                unwindHeight = 0,
                labelTypes = fn.type.results,
                entryLabel = LabelNode(),
                elseLabel = null,
                endLabel = LabelNode(),
                endReachable = false,
                elseReachable = false,
            )
            builder.pushBlock(rootFrame)
            builder.emitRootBody(plan.rootBody)
            builder.finishRoot(rootFrame)
            mn.maxStack = 256
            mn.maxLocals = builder.maxLocalUsed.coerceAtLeast(nextSlot)
            return mn
        }

        val localSlots = IntArray(fn.allLocals.size) { -1 }
        var nextSlot = 0
        for (i in 0 until directCount) {
            localSlots[i] = nextSlot
            nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
        }
        val instSlot = nextSlot++
        val tailFrameSlot = if (isTailStep) nextSlot++ else -1

        for (i in directCount until fn.params.size) {
            localSlots[i] = nextSlot
            nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
        }
        for (i in fn.params.size until fn.allLocals.size) {
            if (plan.rootLiveLocalsUsed.get(i)) {
                localSlots[i] = nextSlot
                nextSlot += AotNames.slotSize(fn.allLocals[i].valType)
            }
        }

        val builder = BodyEmitter(
            fn = fn,
            ctx = ctx,
            instSlot = instSlot,
            localSlots = localSlots,
            firstScratchSlot = nextSlot,
            mn = mn,
            helperSpec = null,
            baseWasmOffset = fn.instructions.firstOrNull()?.wasmOffset ?: 0,
            frameLayout = null,
            frameArraySlots = IntArray(0),
            tailFrameSlot = tailFrameSlot,
            selfLoopStart = selfLoopStart,
        )

        if (directCount < fn.params.size) {
            val spillAlloc = TypeSlotCounters()
            val overflowEntries = (directCount until fn.params.size).map { i ->
                val vt = fn.params[i].valType
                i to SplitSpillSlot(vt, spillAlloc.next(vt))
            }
            builder.emitBatchSpillLoadsToLocals(overflowEntries) { localSlots[it] }
        }
        if (selfLoopStart != null) {
            mn.instructions.add(selfLoopStart)
        }
        for (i in fn.params.size until fn.allLocals.size) {
            val slot = localSlots[i]
            if (slot >= 0) {
                builder.emitZeroInitLocal(fn.allLocals[i].valType, slot)
            }
        }

        val rootFrame = ControlBlockState(
            blockId = 0,
            kind = IrBlockKind.FUNCTION,
            unwindHeight = 0,
            labelTypes = fn.type.results,
            entryLabel = LabelNode(),
            elseLabel = null,
            endLabel = LabelNode(),
            endReachable = false,
            elseReachable = false,
        )
        builder.pushBlock(rootFrame)
        builder.emitRootBody(plan.rootBody)
        builder.finishRoot(rootFrame)
        mn.maxStack = 256
        mn.maxLocals = builder.maxLocalUsed.coerceAtLeast(nextSlot)
        return mn
    }

    private fun emitHelperMethod(
        plan: FunctionSplitPlan,
        helper: HelperMethodSpec,
        ctx: ModuleEmitContext,
    ): MethodNode {
        val fn = plan.fn
        val mn = MethodNode(Opcodes.ACC_PRIVATE or Opcodes.ACC_STATIC, helper.name, helper.descriptor, null, null)

        val fl = plan.frameLayout
        if (fl != null) {
            val localSlots = IntArray(fn.allLocals.size) { -1 }
            val instSlot = 0
            var nextSlot = 1
            val tailFrameSlot = if (helper.hasTailCall) nextSlot++ else -1
            val frameArraySlots = IntArray(LocalFrameLayout.KIND_COUNT) { -1 }
            for ((kind, _) in fl.arrayParams) {
                frameArraySlots[kind] = nextSlot++
            }
            var l = helper.referencedLocals.nextSetBit(0)
            while (l >= 0) {
                if (!fl.isFrameBacked(l)) {
                    localSlots[l] = nextSlot
                    nextSlot += AotNames.slotSize(fn.allLocals[l].valType)
                }
                l = helper.referencedLocals.nextSetBit(l + 1)
            }
            val exitCodeSlot = if (helper.returnShape is ReturnShape.SpillAndExitCode && helper.returnShape.returnsExitCode) {
                nextSlot++
            } else {
                -1
            }
            val builder = BodyEmitter(
                fn = fn,
                ctx = ctx,
                instSlot = instSlot,
                localSlots = localSlots,
                firstScratchSlot = nextSlot,
                mn = mn,
                helperSpec = helper,
                baseWasmOffset = fn.instructions.firstOrNull()?.wasmOffset ?: 0,
                frameLayout = fl,
                frameArraySlots = frameArraySlots,
                tailFrameSlot = tailFrameSlot,
                selfLoopStart = null,
            )
            var refLocal = helper.referencedLocals.nextSetBit(0)
            while (refLocal >= 0) {
                if (!fl.isFrameBacked(refLocal)) {
                    builder.emitZeroInitLocal(fn.allLocals[refLocal].valType, localSlots[refLocal])
                }
                refLocal = helper.referencedLocals.nextSetBit(refLocal + 1)
            }
            builder.emitHelperBodyAndExit(helper, exitCodeSlot)
            mn.maxStack = 256
            mn.maxLocals = builder.maxLocalUsed.coerceAtLeast(nextSlot)
            return mn
        }

        val localSlots = IntArray(fn.allLocals.size) { -1 }
        val instSlot = 0
        var nextSlot = 1
        val tailFrameSlot = if (helper.hasTailCall) nextSlot++ else -1

        val directSet = HashSet<Int>(helper.directParams.size)
        for ((localIdx, vt) in helper.directParams) {
            localSlots[localIdx] = nextSlot
            nextSlot += AotNames.slotSize(vt)
            directSet += localIdx
        }

        val spillSet = HashSet<Int>(helper.spillInLocals.size)
        for ((localIdx, _) in helper.spillInLocals) {
            spillSet += localIdx
        }

        var l = helper.referencedLocals.nextSetBit(0)
        while (l >= 0) {
            if (l !in directSet) {
                localSlots[l] = nextSlot
                nextSlot += AotNames.slotSize(fn.allLocals[l].valType)
            }
            l = helper.referencedLocals.nextSetBit(l + 1)
        }

        val exitCodeSlot = if (helper.returnShape is ReturnShape.SpillAndExitCode && helper.returnShape.returnsExitCode) {
            nextSlot++
        } else {
            -1
        }

        val builder = BodyEmitter(
            fn = fn,
            ctx = ctx,
            instSlot = instSlot,
            localSlots = localSlots,
            firstScratchSlot = nextSlot,
            mn = mn,
            helperSpec = helper,
            baseWasmOffset = fn.instructions.firstOrNull()?.wasmOffset ?: 0,
            frameLayout = null,
            frameArraySlots = IntArray(0),
            tailFrameSlot = tailFrameSlot,
            selfLoopStart = null,
        )

        builder.emitBatchSpillLoadsToLocals(helper.spillInLocals) { localSlots[it] }
        var refLocal = helper.referencedLocals.nextSetBit(0)
        while (refLocal >= 0) {
            if (!helper.liveInSet.get(refLocal) && refLocal !in directSet && refLocal !in spillSet) {
                builder.emitZeroInitLocal(fn.allLocals[refLocal].valType, localSlots[refLocal])
            }
            refLocal = helper.referencedLocals.nextSetBit(refLocal + 1)
        }

        builder.emitHelperBodyAndExit(helper, exitCodeSlot)
        mn.maxStack = 256
        mn.maxLocals = builder.maxLocalUsed.coerceAtLeast(nextSlot)
        return mn
    }

    internal class TypeSlotCounters {
        private val counts = IntArray(LocalFrameLayout.KIND_COUNT)
        fun next(vt: IrValType): Int {
            val k = LocalFrameLayout.kindOf(vt)
            return counts[k]++
        }
    }

    private data class ControlBlockState(
        val blockId: Int,
        val kind: IrBlockKind,
        val unwindHeight: Int,
        val labelTypes: List<IrValType>,
        val entryLabel: LabelNode,
        val elseLabel: LabelNode?,
        val endLabel: LabelNode,
        var endReachable: Boolean,
        var elseReachable: Boolean,
    )

    private data class HoistedMemorySlots(
        val dataSlot: Int,
        val lengthSlot: Int,
    )

    private class BodyEmitter(
        private val fn: IrFunction,
        private val ctx: ModuleEmitContext,
        private val instSlot: Int,
        private val localSlots: IntArray,
        private val firstScratchSlot: Int,
        mn: MethodNode,
        private val helperSpec: HelperMethodSpec?,
        private val baseWasmOffset: Int,
        private val frameLayout: LocalFrameLayout?,
        private val frameArraySlots: IntArray,
        private val tailFrameSlot: Int = -1,
        private val selfLoopStart: LabelNode? = null,
    ) {
        private val methodNode: MethodNode = mn
        private val insns: InsnList = mn.instructions
        private val blockStack = ArrayDeque<ControlBlockState>()
        private val blockMap = HashMap<Int, ControlBlockState>()
        private val externalExitLabels = HashMap<Int, LabelNode>()
        private val hoistedMemories = HashMap<Int, HoistedMemorySlots>()
        private var helperEntryHeight: Int = 0
        private var jvmReachable: Boolean = true
        private var lastEmittedLine = -1
        private var scratchTop: Int = firstScratchSlot

        var maxLocalUsed: Int = firstScratchSlot
            private set

        init {
            val shape = helperSpec?.returnShape
            if (shape is ReturnShape.SpillAndExitCode) {
                for (ext in shape.externalExits) {
                    externalExitLabels[ext.blockId] = LabelNode()
                }
            }
        }

        fun emitFrameAllocations() {
            val fl = frameLayout ?: return
            for ((kind, _) in fl.arrayParams) {
                val len = if (kind == 5) fl.counts[kind] * 2 else fl.counts[kind]
                pushInt(insns, len)
                when (kind) {
                    0 -> insns.add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_INT))
                    1, 5 -> insns.add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_LONG))
                    2 -> insns.add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_FLOAT))
                    3 -> insns.add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_DOUBLE))
                    else -> insns.add(TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"))
                }
                insns.add(VarInsnNode(Opcodes.ASTORE, frameArraySlots[kind]))
            }
        }

        fun emitFrameNonParamZeroInit() {
            val fl = frameLayout ?: return
            for ((kind, _) in fl.arrayParams) {
                val from = if (kind == 5) fl.paramCounts[kind] * 2 else fl.paramCounts[kind]
                val to = if (kind == 5) fl.counts[kind] * 2 else fl.counts[kind]
                if (from >= to) continue
                val arrSlot = frameArraySlots[kind]
                if (to - from <= 4) {
                    for (idx in from until to) {
                        insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                        pushInt(insns, idx)
                        when (kind) {
                            0 -> {
                                insns.add(InsnNode(Opcodes.ICONST_0))
                                insns.add(InsnNode(Opcodes.IASTORE))
                            }
                            1, 5 -> {
                                insns.add(InsnNode(Opcodes.LCONST_0))
                                insns.add(InsnNode(Opcodes.LASTORE))
                            }
                            2 -> {
                                insns.add(InsnNode(Opcodes.FCONST_0))
                                insns.add(InsnNode(Opcodes.FASTORE))
                            }
                            3 -> {
                                insns.add(InsnNode(Opcodes.DCONST_0))
                                insns.add(InsnNode(Opcodes.DASTORE))
                            }
                            else -> {
                                insns.add(InsnNode(Opcodes.ACONST_NULL))
                                insns.add(InsnNode(Opcodes.AASTORE))
                            }
                        }
                    }
                } else {
                    insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                    pushInt(insns, from)
                    pushInt(insns, to)
                    when (kind) {
                        0 -> {
                            insns.add(InsnNode(Opcodes.ICONST_0))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill", "([IIII)V", false))
                        }
                        1, 5 -> {
                            insns.add(InsnNode(Opcodes.LCONST_0))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill", "([JIIJ)V", false))
                        }
                        2 -> {
                            insns.add(InsnNode(Opcodes.FCONST_0))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill", "([FIIF)V", false))
                        }
                        3 -> {
                            insns.add(InsnNode(Opcodes.DCONST_0))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill", "([DIID)V", false))
                        }
                        else -> {
                            insns.add(InsnNode(Opcodes.ACONST_NULL))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Arrays", "fill", "([Ljava/lang/Object;IILjava/lang/Object;)V", false))
                        }
                    }
                }
            }
        }

        fun emitFrameArrayStoreFromLocal(kind: Int, arrIdx: Int, vt: IrValType, srcSlot: Int) {
            if (vt == IrValType.V128) {
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx * 2)
                insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot))
                insns.add(InsnNode(Opcodes.LASTORE))
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx * 2 + 1)
                insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot + 2))
                insns.add(InsnNode(Opcodes.LASTORE))
            } else {
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx)
                insns.add(VarInsnNode(AotNames.loadOpcode(vt), srcSlot))
                insns.add(InsnNode(arrayStoreOpcode(vt)))
            }
        }

        fun emitFrameArrayStoreFromSpill(kind: Int, arrIdx: Int, vt: IrValType, spillIdx: Int) {
            if (vt == IrValType.V128) {
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx * 2)
                pushSpillFrame()
                insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, "v128", "[J"))
                pushInt(insns, spillIdx * 2)
                insns.add(InsnNode(Opcodes.LALOAD))
                insns.add(InsnNode(Opcodes.LASTORE))
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx * 2 + 1)
                pushSpillFrame()
                insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, "v128", "[J"))
                pushInt(insns, spillIdx * 2 + 1)
                insns.add(InsnNode(Opcodes.LALOAD))
                insns.add(InsnNode(Opcodes.LASTORE))
            } else {
                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                pushInt(insns, arrIdx)
                emitSpillLoadToStack(vt, spillIdx)
                insns.add(InsnNode(arrayStoreOpcode(vt)))
            }
        }

        fun pushBlock(state: ControlBlockState) {
            blockStack.addLast(state)
            blockMap[state.blockId] = state
        }

        fun popBlock(state: ControlBlockState) {
            blockStack.removeLast()
            blockMap.remove(state.blockId)
        }

        private inline fun <T> withScratchScope(block: () -> T): T {
            val saved = scratchTop
            return try {
                block()
            } finally {
                scratchTop = saved
            }
        }

        private fun allocScratch(types: List<IrValType>): IntArray {
            val slots = IntArray(types.size)
            for (i in types.indices) {
                slots[i] = allocSingleScratch(types[i])
            }
            return slots
        }

        private fun allocSingleScratch(vt: IrValType): Int {
            val slot = scratchTop
            scratchTop += AotNames.slotSize(vt)
            if (scratchTop > maxLocalUsed) maxLocalUsed = scratchTop
            return slot
        }

        private fun recordLine(wasmOffset: Int) {
            if (!ctx.emitLineNumbers) return
            val line = (wasmOffset - baseWasmOffset + 1).coerceIn(1, 65535)
            if (line != lastEmittedLine) {
                lastEmittedLine = line
                val lbl = LabelNode()
                insns.add(lbl)
                insns.add(LineNumberNode(line, lbl))
            }
        }

        fun emitZeroInitLocal(vt: IrValType, slot: Int) {
            when (vt) {
                IrValType.I32 -> {
                    insns.add(InsnNode(Opcodes.ICONST_0))
                    insns.add(VarInsnNode(Opcodes.ISTORE, slot))
                }
                IrValType.I64 -> {
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(VarInsnNode(Opcodes.LSTORE, slot))
                }
                IrValType.F32 -> {
                    insns.add(InsnNode(Opcodes.FCONST_0))
                    insns.add(VarInsnNode(Opcodes.FSTORE, slot))
                }
                IrValType.F64 -> {
                    insns.add(InsnNode(Opcodes.DCONST_0))
                    insns.add(VarInsnNode(Opcodes.DSTORE, slot))
                }
                IrValType.V128 -> {
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(VarInsnNode(Opcodes.LSTORE, slot))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(VarInsnNode(Opcodes.LSTORE, slot + 2))
                }
                is IrValType.Ref -> {
                    insns.add(InsnNode(Opcodes.ACONST_NULL))
                    insns.add(VarInsnNode(Opcodes.ASTORE, slot))
                }
            }
        }

        private fun pushSpillFrame() {
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "spill", AotNames.SPILL_FRAME_DESC))
        }

        private fun spillArrayField(vt: IrValType): Pair<String, String> = when (vt) {
            IrValType.I32 -> "i32" to "[I"
            IrValType.I64 -> "i64" to "[J"
            IrValType.F32 -> "f32" to "[F"
            IrValType.F64 -> "f64" to "[D"
            is IrValType.Ref -> "refs" to "[Ljava/lang/Object;"
            IrValType.V128 -> "v128" to "[J"
        }

        private fun arrayLoadOpcode(vt: IrValType): Int = when (vt) {
            IrValType.I32 -> Opcodes.IALOAD
            IrValType.I64, IrValType.V128 -> Opcodes.LALOAD
            IrValType.F32 -> Opcodes.FALOAD
            IrValType.F64 -> Opcodes.DALOAD
            is IrValType.Ref -> Opcodes.AALOAD
        }

        private fun arrayStoreOpcode(vt: IrValType): Int = when (vt) {
            IrValType.I32 -> Opcodes.IASTORE
            IrValType.I64, IrValType.V128 -> Opcodes.LASTORE
            IrValType.F32 -> Opcodes.FASTORE
            IrValType.F64 -> Opcodes.DASTORE
            is IrValType.Ref -> Opcodes.AASTORE
        }

        fun emitSpillLoadToStack(vt: IrValType, spillIndex: Int) {
            if (vt == IrValType.V128) {
                pushSpillFrame()
                insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, "v128", "[J"))
                insns.add(InsnNode(Opcodes.DUP))
                pushInt(insns, spillIndex * 2)
                insns.add(InsnNode(Opcodes.LALOAD))
                insns.add(InsnNode(Opcodes.DUP2_X1))
                insns.add(InsnNode(Opcodes.POP2))
                pushInt(insns, spillIndex * 2 + 1)
                insns.add(InsnNode(Opcodes.LALOAD))
                return
            }
            val (fieldName, fieldDesc) = spillArrayField(vt)
            pushSpillFrame()
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, fieldName, fieldDesc))
            pushInt(insns, spillIndex)
            insns.add(InsnNode(arrayLoadOpcode(vt)))
            if (vt.isFuncRefHierarchy()) {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                clearSpillRef(spillIndex)
            } else if (vt.isExnRefHierarchy()) {
                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                clearSpillRef(spillIndex)
            } else if (vt.isExternRefHierarchy()) {
                clearSpillRef(spillIndex)
            }
        }

        private fun clearSpillRef(spillIndex: Int) {
            pushSpillFrame()
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, "refs", "[Ljava/lang/Object;"))
            pushInt(insns, spillIndex)
            insns.add(InsnNode(Opcodes.ACONST_NULL))
            insns.add(InsnNode(Opcodes.AASTORE))
        }

        fun emitSpillLoadToLocal(vt: IrValType, spillIndex: Int, dstLocalSlot: Int) {
            check(dstLocalSlot >= 0) { "Unallocated local slot for spill load ($vt index $spillIndex)" }
            emitSpillLoadToStack(vt, spillIndex)
            AotNames.emitStoreLocal(insns, vt, dstLocalSlot)
        }

        private fun emitSpillStoreFromStackTop(vt: IrValType, spillIndex: Int) = withScratchScope {
            val tmp = allocSingleScratch(vt)
            AotNames.emitStoreLocal(insns, vt, tmp)
            val (fieldName, fieldDesc) = spillArrayField(vt)
            pushSpillFrame()
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, fieldName, fieldDesc))
            if (vt == IrValType.V128) {
                insns.add(InsnNode(Opcodes.DUP))
                pushInt(insns, spillIndex * 2)
                insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                insns.add(InsnNode(Opcodes.LASTORE))
                pushInt(insns, spillIndex * 2 + 1)
                insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                insns.add(InsnNode(Opcodes.LASTORE))
            } else {
                pushInt(insns, spillIndex)
                insns.add(VarInsnNode(AotNames.loadOpcode(vt), tmp))
                insns.add(InsnNode(arrayStoreOpcode(vt)))
            }
        }

        private fun emitSpillStoreFromLocal(vt: IrValType, spillIndex: Int, localIdx: Int) {
            val srcSlot = localSlots[localIdx]
            check(srcSlot >= 0) { "Unallocated local slot for Wasm local $localIdx in spill store" }
            val (fieldName, fieldDesc) = spillArrayField(vt)
            pushSpillFrame()
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, fieldName, fieldDesc))
            if (vt == IrValType.V128) {
                insns.add(InsnNode(Opcodes.DUP))
                pushInt(insns, spillIndex * 2)
                insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot))
                insns.add(InsnNode(Opcodes.LASTORE))
                pushInt(insns, spillIndex * 2 + 1)
                insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot + 2))
                insns.add(InsnNode(Opcodes.LASTORE))
            } else {
                pushInt(insns, spillIndex)
                insns.add(VarInsnNode(AotNames.loadOpcode(vt), srcSlot))
                insns.add(InsnNode(arrayStoreOpcode(vt)))
            }
        }

        fun emitBatchSpillLoadsToLocals(
            entries: List<Pair<Int, SplitSpillSlot>>,
            slotLookup: (Int) -> Int,
        ) {
            if (entries.isEmpty()) return
            if (entries.size == 1) {
                val (localIdx, spillSlot) = entries[0]
                emitSpillLoadToLocal(spillSlot.valType, spillSlot.typeIndex, slotLookup(localIdx))
                return
            }
            val groups = LinkedHashMap<Pair<String, String>, MutableList<Pair<Int, SplitSpillSlot>>>()
            for (entry in entries) {
                groups.getOrPut(spillArrayField(entry.second.valType)) { mutableListOf() }.add(entry)
            }
            for ((fieldPair, group) in groups) {
                if (group.size == 1) {
                    val (localIdx, spillSlot) = group[0]
                    emitSpillLoadToLocal(spillSlot.valType, spillSlot.typeIndex, slotLookup(localIdx))
                    continue
                }
                withScratchScope {
                    val arrSlot = allocSingleScratch(IrValType.EXTERNREF)
                    pushSpillFrame()
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, fieldPair.first, fieldPair.second))
                    insns.add(VarInsnNode(Opcodes.ASTORE, arrSlot))
                    for ((localIdx, spillSlot) in group) {
                        val vt = spillSlot.valType
                        val dstSlot = slotLookup(localIdx)
                        check(dstSlot >= 0) { "Unallocated local slot for Wasm local $localIdx in batch spill load" }
                        if (vt == IrValType.V128) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex * 2)
                            insns.add(InsnNode(Opcodes.LALOAD))
                            insns.add(VarInsnNode(Opcodes.LSTORE, dstSlot))
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex * 2 + 1)
                            insns.add(InsnNode(Opcodes.LALOAD))
                            insns.add(VarInsnNode(Opcodes.LSTORE, dstSlot + 2))
                        } else {
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex)
                            insns.add(InsnNode(arrayLoadOpcode(vt)))
                            if (vt.isFuncRefHierarchy()) {
                                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                            } else if (vt.isExnRefHierarchy()) {
                                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                            }
                            insns.add(VarInsnNode(AotNames.storeOpcode(vt), dstSlot))
                            if (AotNames.isRef(vt)) {
                                insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                                pushInt(insns, spillSlot.typeIndex)
                                insns.add(InsnNode(Opcodes.ACONST_NULL))
                                insns.add(InsnNode(Opcodes.AASTORE))
                            }
                        }
                    }
                }
            }
        }

        fun emitBatchSpillStoresFromLocals(entries: List<Pair<Int, SplitSpillSlot>>) {
            if (entries.isEmpty()) return
            if (entries.size == 1) {
                val (localIdx, spillSlot) = entries[0]
                emitSpillStoreFromLocal(spillSlot.valType, spillSlot.typeIndex, localIdx)
                return
            }
            val groups = LinkedHashMap<Pair<String, String>, MutableList<Pair<Int, SplitSpillSlot>>>()
            for (entry in entries) {
                groups.getOrPut(spillArrayField(entry.second.valType)) { mutableListOf() }.add(entry)
            }
            for ((fieldPair, group) in groups) {
                if (group.size == 1) {
                    val (localIdx, spillSlot) = group[0]
                    emitSpillStoreFromLocal(spillSlot.valType, spillSlot.typeIndex, localIdx)
                    continue
                }
                withScratchScope {
                    val arrSlot = allocSingleScratch(IrValType.EXTERNREF)
                    pushSpillFrame()
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.SPILL_FRAME_INTERNAL, fieldPair.first, fieldPair.second))
                    insns.add(VarInsnNode(Opcodes.ASTORE, arrSlot))
                    for ((localIdx, spillSlot) in group) {
                        val vt = spillSlot.valType
                        val srcSlot = localSlots[localIdx]
                        check(srcSlot >= 0) { "Unallocated local slot for Wasm local $localIdx in batch spill store" }
                        if (vt == IrValType.V128) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex * 2)
                            insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot))
                            insns.add(InsnNode(Opcodes.LASTORE))
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex * 2 + 1)
                            insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot + 2))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        } else {
                            insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                            pushInt(insns, spillSlot.typeIndex)
                            insns.add(VarInsnNode(AotNames.loadOpcode(vt), srcSlot))
                            insns.add(InsnNode(arrayStoreOpcode(vt)))
                        }
                    }
                }
            }
        }

        fun emitNodeList(nodes: List<IrNode>) {
            var i = 0
            while (i < nodes.size) {
                val node = nodes[i]
                if (!node.entryJvmReachable) {
                    jvmReachable = false
                    return
                }
                if (jvmReachable && node is IrNode.InsnNode && !node.insn.polymorphicBefore && isFusibleCondition(node.insn.op)) {
                    var nextIdx = i + 1
                    while (nextIdx < nodes.size) {
                        val cand = nodes[nextIdx]
                        if (cand is IrNode.InsnNode && cand.insn.op is WasmOp.Nop && cand.entryJvmReachable) {
                            nextIdx++
                        } else {
                            break
                        }
                    }
                    if (nextIdx < nodes.size) {
                        val next = nodes[nextIdx]
                        if (next.entryJvmReachable && next is IrNode.IfNode && !next.openInsn.polymorphicBefore) {
                            recordLine(node.insn.wasmOffset)
                            val trueJump = emitConditionSetupAndTrueJump(node.insn.op)
                            emitIfNode(next, condFalseJump = negateJump(trueJump))
                            i = nextIdx + 1
                            continue
                        }
                        if (next.entryJvmReachable && next is IrNode.InsnNode && !next.insn.polymorphicBefore && next.insn.op is WasmOp.BrIf) {
                            recordLine(node.insn.wasmOffset)
                            val trueJump = emitConditionSetupAndTrueJump(node.insn.op)
                            recordLine(next.insn.wasmOffset)
                            emitBrIf(next.insn, condTrueJump = trueJump)
                            i = nextIdx + 1
                            continue
                        }
                    }
                }
                emitNode(node)
                i++
            }
        }

        fun emitRootBody(nodes: List<IrNode>) {
            withHoistedMemories(nodes, minAccesses = 2) {
                emitNodeList(nodes)
            }
        }

        fun finishRoot(rootFrame: ControlBlockState) {
            if (jvmReachable) {
                emitMethodReturnFromTop(fn.type.results)
            }
            if (rootFrame.endReachable) {
                insns.add(rootFrame.endLabel)
                emitMethodReturnFromTop(fn.type.results)
            }
            popBlock(rootFrame)
        }

        fun emitHelperBodyAndExit(helper: HelperMethodSpec, exitCodeSlot: Int) {
            helperEntryHeight = helper.body.firstOrNull()?.entryStackHeight ?: 0
            withHoistedMemories(helper.body, minAccesses = 2) {
                emitNodeList(helper.body)
            }

            val commonEpilogueLabel = LabelNode()
            val hasNonTailExternalExit = helper.returnShape is ReturnShape.SpillAndExitCode &&
                helper.returnShape.externalExits.any { it.blockId != IrMethodSplitter.TAIL_CALL_BLOCK_ID }
            val commonReached = jvmReachable || hasNonTailExternalExit

            when (val shape = helper.returnShape) {
                is ReturnShape.Void -> {
                    if (jvmReachable) {
                        insns.add(InsnNode(Opcodes.RETURN))
                    }
                }
                is ReturnShape.DirectStackValue -> {
                    if (jvmReachable) {
                        if (shape.valType == IrValType.V128) {
                            emitReturnV128FromStack()
                        } else {
                            insns.add(InsnNode(AotNames.returnOpcode(shape.valType)))
                        }
                    }
                }
                is ReturnShape.DirectLiveOut -> {
                    if (jvmReachable) {
                        val slot = localSlots[shape.localIndex]
                        check(slot >= 0) { "Unallocated local slot for Wasm local ${shape.localIndex} in ${helper.name} DirectLiveOut" }
                        if (shape.valType == IrValType.V128) {
                            emitReturnV128FromLocal(slot)
                        } else {
                            insns.add(VarInsnNode(AotNames.loadOpcode(shape.valType), slot))
                            insns.add(InsnNode(AotNames.returnOpcode(shape.valType)))
                        }
                    }
                }
                is ReturnShape.SpillAndExitCode -> {
                    if (jvmReachable) {
                        for (idx in shape.normalStackSlots.lastIndex downTo 0) {
                            val slotSpec = shape.normalStackSlots[idx]
                            emitSpillStoreFromStackTop(slotSpec.valType, slotSpec.typeIndex)
                        }
                        if (shape.returnsExitCode) {
                            insns.add(InsnNode(Opcodes.ICONST_0))
                            insns.add(VarInsnNode(Opcodes.ISTORE, exitCodeSlot))
                        }
                        if (shape.externalExits.isNotEmpty()) {
                            insns.add(JumpInsnNode(Opcodes.GOTO, commonEpilogueLabel))
                        }
                    }

                    for (ext in shape.externalExits) {
                        val stubLabel = externalExitLabels.getValue(ext.blockId)
                        insns.add(stubLabel)
                        if (ext.blockId == IrMethodSplitter.TAIL_CALL_BLOCK_ID) {
                            insns.add(InsnNode(Opcodes.ICONST_M1))
                            insns.add(InsnNode(Opcodes.IRETURN))
                        } else {
                            for (idx in ext.spillSlots.lastIndex downTo 0) {
                                val slotSpec = ext.spillSlots[idx]
                                emitSpillStoreFromStackTop(slotSpec.valType, slotSpec.typeIndex)
                            }
                            pushInt(insns, ext.exitCode)
                            insns.add(VarInsnNode(Opcodes.ISTORE, exitCodeSlot))
                            insns.add(JumpInsnNode(Opcodes.GOTO, commonEpilogueLabel))
                        }
                    }

                    if (commonReached) {
                        if (shape.externalExits.isNotEmpty()) {
                            insns.add(commonEpilogueLabel)
                        }
                        emitBatchSpillStoresFromLocals(shape.liveOutSlots)
                        if (shape.returnsExitCode) {
                            insns.add(VarInsnNode(Opcodes.ILOAD, exitCodeSlot))
                            insns.add(InsnNode(Opcodes.IRETURN))
                        } else {
                            insns.add(InsnNode(Opcodes.RETURN))
                        }
                    }
                }
            }
        }

        private fun emitNode(node: IrNode) {
            if (!node.entryJvmReachable) {
                jvmReachable = false
                return
            }
            when (node) {
                is IrNode.InsnNode -> emitInsn(node.insn)
                is IrNode.BlockNode -> emitBlockNode(node)
                is IrNode.LoopNode -> emitLoopNode(node)
                is IrNode.IfNode -> emitIfNode(node)
                is IrNode.TryTableNode -> emitTryTableNode(node)
                is IrNode.OutlinedCallNode -> emitOutlinedCallNode(node)
            }
        }

        private fun emitBlockNode(node: IrNode.BlockNode) {
            val endLbl = LabelNode()
            val state = ControlBlockState(
                blockId = node.blockInfo.id,
                kind = IrBlockKind.BLOCK,
                unwindHeight = node.openInsn.frameBaseHeight,
                labelTypes = node.blockInfo.branchLabelTypes,
                entryLabel = LabelNode(),
                elseLabel = null,
                endLabel = endLbl,
                endReachable = false,
                elseReachable = false,
            )
            pushBlock(state)
            emitNodeList(node.body)
            if (jvmReachable) state.endReachable = true
            if (state.endReachable) {
                insns.add(endLbl)
            }
            jvmReachable = state.endReachable
            popBlock(state)
        }

        private fun emitLoopNode(node: IrNode.LoopNode) {
            val loopStart = LabelNode()
            val endLbl = LabelNode()
            val state = ControlBlockState(
                blockId = node.blockInfo.id,
                kind = IrBlockKind.LOOP,
                unwindHeight = node.openInsn.frameBaseHeight,
                labelTypes = node.blockInfo.branchLabelTypes,
                entryLabel = loopStart,
                elseLabel = null,
                endLabel = endLbl,
                endReachable = false,
                elseReachable = false,
            )
            pushBlock(state)
            withHoistedMemories(node.body, minAccesses = 1) {
                insns.add(loopStart)
                emitNodeList(node.body)
            }
            popBlock(state)
        }

        private inline fun withHoistedMemories(
            nodes: List<IrNode>,
            minAccesses: Int,
            block: () -> Unit,
        ) {
            val targets = findHoistableMemories(nodes, minAccesses)
            if (targets.isEmpty()) {
                block()
                return
            }
            withScratchScope {
                for (m in targets) {
                    val dataSlot = allocSingleScratch(IrValType.EXTERNREF)
                    if (ctx.isFixedSizeMemory(m)) {
                        pushMemoryData(m)
                        insns.add(VarInsnNode(Opcodes.ASTORE, dataSlot))
                        hoistedMemories[m] = HoistedMemorySlots(dataSlot, -1)
                    } else {
                        val lengthSlot = allocSingleScratch(IrValType.I32)
                        pushMemory(m)
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.LINEAR_MEMORY_INTERNAL, "backingArray", "()[B", false))
                        insns.add(VarInsnNode(Opcodes.ASTORE, dataSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.LINEAR_MEMORY_INTERNAL, "byteLength", "()I", false))
                        insns.add(VarInsnNode(Opcodes.ISTORE, lengthSlot))
                        hoistedMemories[m] = HoistedMemorySlots(dataSlot, lengthSlot)
                    }
                }
                try {
                    block()
                } finally {
                    for (m in targets) {
                        hoistedMemories.remove(m)
                    }
                }
            }
        }

        private fun findHoistableMemories(nodes: List<IrNode>, minAccesses: Int): List<Int> {
            val counts = HashMap<Int, Int>()
            val grown = HashSet<Int>()
            var hasImportedGrow = false
            val importedMemCount = ctx.ir.importedMemories.size

            fun scan(list: List<IrNode>): Boolean {
                for (n in list) {
                    when (n) {
                        is IrNode.InsnNode -> {
                            when (val op = n.insn.op) {
                                is WasmOp.Load -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.Store -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.SimdLoad -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.SimdStore -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.SimdLoadLane -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.SimdStoreLane -> {
                                    counts[op.memoryIndex] = (counts[op.memoryIndex] ?: 0) + 1
                                }
                                is WasmOp.MemoryGrow -> {
                                    if (!ctx.isFixedSizeMemory(op.memoryIndex)) {
                                        grown.add(op.memoryIndex)
                                        if (op.memoryIndex < importedMemCount) {
                                            hasImportedGrow = true
                                        }
                                    }
                                }
                                is WasmOp.Call, is WasmOp.CallIndirect, is WasmOp.CallRef, is WasmOp.ReturnCall, is WasmOp.ReturnCallIndirect, is WasmOp.ReturnCallRef -> return false
                                else -> {}
                            }
                        }
                        is IrNode.BlockNode -> if (!scan(n.body)) return false
                        is IrNode.LoopNode -> if (!scan(n.body)) return false
                        is IrNode.IfNode -> {
                            if (!scan(n.thenBody)) return false
                            if (!scan(n.elseBody)) return false
                        }
                        is IrNode.TryTableNode -> if (!scan(n.body)) return false
                        is IrNode.OutlinedCallNode -> return false
                    }
                }
                return true
            }

            if (!scan(nodes) || counts.isEmpty()) return emptyList()
            val result = ArrayList<Int>(counts.size)
            for ((memIndex, count) in counts) {
                val blockedByGrow = memIndex in grown ||
                    (hasImportedGrow && memIndex < importedMemCount && !ctx.isFixedSizeMemory(memIndex))
                if (count >= minAccesses && !blockedByGrow && memIndex !in hoistedMemories) {
                    result += memIndex
                }
            }
            result.sort()
            return result
        }

        private fun emitIfNode(node: IrNode.IfNode, condFalseJump: Int = Opcodes.IFEQ) {
            val hasElse = node.elseInsn != null
            val elseLbl = if (hasElse) LabelNode() else null
            val endLbl = LabelNode()
            val state = ControlBlockState(
                blockId = node.blockInfo.id,
                kind = IrBlockKind.IF,
                unwindHeight = node.openInsn.frameBaseHeight,
                labelTypes = node.blockInfo.branchLabelTypes,
                entryLabel = LabelNode(),
                elseLabel = elseLbl,
                endLabel = endLbl,
                endReachable = false,
                elseReachable = hasElse,
            )
            recordLine(node.openInsn.wasmOffset)
            pushBlock(state)
            if (hasElse) {
                insns.add(JumpInsnNode(condFalseJump, elseLbl))
            } else {
                state.endReachable = true
                insns.add(JumpInsnNode(condFalseJump, endLbl))
            }
            emitNodeList(node.thenBody)
            if (jvmReachable) {
                state.endReachable = true
                if (hasElse) {
                    insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                }
            }
            if (hasElse) {
                insns.add(elseLbl!!)
                jvmReachable = true
                emitNodeList(node.elseBody)
                if (jvmReachable) {
                    state.endReachable = true
                }
            }
            if (state.endReachable) {
                insns.add(endLbl)
            }
            jvmReachable = state.endReachable
            popBlock(state)
        }

        private fun hasRealJvmInsnBetween(start: LabelNode, end: LabelNode): Boolean {
            var cur = start.next
            while (cur != null && cur !== end) {
                if (cur.opcode >= 0) return true
                cur = cur.next
            }
            return false
        }

        private fun emitTryTableNode(node: IrNode.TryTableNode) {
            val endLbl = LabelNode()
            val state = ControlBlockState(
                blockId = node.blockInfo.id,
                kind = IrBlockKind.TRY_TABLE,
                unwindHeight = node.openInsn.frameBaseHeight,
                labelTypes = node.blockInfo.branchLabelTypes,
                entryLabel = LabelNode(),
                elseLabel = null,
                endLabel = endLbl,
                endReachable = false,
                elseReachable = false,
            )
            if (!IrMethodSplitter.hasActiveCatchHandler(node)) {
                pushBlock(state)
                emitNodeList(node.body)
                if (jvmReachable) state.endReachable = true
                if (state.endReachable) {
                    insns.add(endLbl)
                }
                jvmReachable = state.endReachable
                popBlock(state)
                return
            }

            val reachableCatches = IrMethodSplitter.reachableCatchClauses(node.catches)
            var maxInternalUnwind = helperEntryHeight
            for (clause in reachableCatches) {
                val targetState = blockMap[clause.target.targetBlockId]
                if (targetState != null && clause.target.unwindHeight > maxInternalUnwind) {
                    maxInternalUnwind = clause.target.unwindHeight
                }
            }
            val stackAtEntry = node.openInsn.stackBefore
            withScratchScope {
                val prefixTypes: List<IrValType>
                val prefixSlots: IntArray
                if (maxInternalUnwind > helperEntryHeight) {
                    prefixTypes = (helperEntryHeight until maxInternalUnwind).map { idx ->
                        (stackAtEntry[idx] as IrStackType.Concrete).valType
                    }
                    prefixSlots = allocScratch(prefixTypes)
                    if (stackAtEntry.size > maxInternalUnwind) {
                        withScratchScope {
                            val upperTypes = (maxInternalUnwind until stackAtEntry.size).map { idx ->
                                (stackAtEntry[idx] as IrStackType.Concrete).valType
                            }
                            val upperSlots = allocScratch(upperTypes)
                            for (k in upperTypes.lastIndex downTo 0) {
                                AotNames.emitStoreLocal(insns, upperTypes[k], upperSlots[k])
                            }
                            for (k in prefixTypes.lastIndex downTo 0) {
                                AotNames.emitStoreLocal(insns, prefixTypes[k], prefixSlots[k])
                            }
                            for (k in prefixTypes.indices) {
                                AotNames.emitLoadLocal(insns, prefixTypes[k], prefixSlots[k])
                            }
                            for (k in upperTypes.indices) {
                                AotNames.emitLoadLocal(insns, upperTypes[k], upperSlots[k])
                            }
                        }
                    } else {
                        for (k in prefixTypes.lastIndex downTo 0) {
                            AotNames.emitStoreLocal(insns, prefixTypes[k], prefixSlots[k])
                        }
                        for (k in prefixTypes.indices) {
                            AotNames.emitLoadLocal(insns, prefixTypes[k], prefixSlots[k])
                        }
                    }
                } else {
                    prefixTypes = emptyList()
                    prefixSlots = IntArray(0)
                }

                val tryStart = LabelNode()
                val tryEnd = LabelNode()
                val handlerLbl = LabelNode()

                pushBlock(state)
                insns.add(tryStart)
                emitNodeList(node.body)
                val bodyFellThrough = jvmReachable
                if (bodyFellThrough) {
                    state.endReachable = true
                }
                insns.add(tryEnd)
                if (bodyFellThrough) {
                    insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                }

                if (hasRealJvmInsnBetween(tryStart, tryEnd)) {
                    // Add outer TryCatchBlockNode after body emission so nested inner handlers precede outer ones.
                    methodNode.tryCatchBlocks.add(
                        TryCatchBlockNode(tryStart, tryEnd, handlerLbl, AotNames.WASM_EXCEPTION_INTERNAL),
                    )
                    insns.add(handlerLbl)
                    emitCatchDispatch(reachableCatches, prefixTypes, prefixSlots)
                }

                if (state.endReachable) {
                    insns.add(endLbl)
                }
                jvmReachable = state.endReachable
                popBlock(state)
            }
        }

        private fun emitCatchDispatch(
            catches: List<IrCatchClause>,
            prefixTypes: List<IrValType>,
            prefixSlots: IntArray,
        ) = withScratchScope {
            val exnSlot = allocSingleScratch(IrValType.EXNREF)
            insns.add(VarInsnNode(Opcodes.ASTORE, exnSlot))
            var hasUnconditionalCatch = false
            for (clause in catches) {
                when (clause) {
                    is IrCatchClause.Catch -> {
                        val nextClauseLbl = LabelNode()
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "tag", AotNames.WASM_TAG_DESC))
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.tagFieldName(clause.tagIndex), AotNames.WASM_TAG_DESC))
                        insns.add(JumpInsnNode(Opcodes.IF_ACMPNE, nextClauseLbl))
                        emitCatchTargetTransition(clause.target, prefixTypes, prefixSlots) {
                            emitUnpackExceptionPayload(exnSlot, clause.tagType.params)
                        }
                        insns.add(nextClauseLbl)
                    }
                    is IrCatchClause.CatchRef -> {
                        val nextClauseLbl = LabelNode()
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "tag", AotNames.WASM_TAG_DESC))
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.tagFieldName(clause.tagIndex), AotNames.WASM_TAG_DESC))
                        insns.add(JumpInsnNode(Opcodes.IF_ACMPNE, nextClauseLbl))
                        emitCatchTargetTransition(clause.target, prefixTypes, prefixSlots) {
                            emitUnpackExceptionPayload(exnSlot, clause.tagType.params)
                            insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        }
                        insns.add(nextClauseLbl)
                    }
                    is IrCatchClause.CatchAll -> {
                        emitCatchTargetTransition(clause.target, prefixTypes, prefixSlots) {}
                        hasUnconditionalCatch = true
                        break
                    }
                    is IrCatchClause.CatchAllRef -> {
                        emitCatchTargetTransition(clause.target, prefixTypes, prefixSlots) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        }
                        hasUnconditionalCatch = true
                        break
                    }
                }
            }
            if (!hasUnconditionalCatch) {
                insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                insns.add(InsnNode(Opcodes.ATHROW))
            }
        }

        private inline fun emitCatchTargetTransition(
            target: IrBranchTarget,
            prefixTypes: List<IrValType>,
            prefixSlots: IntArray,
            pushValues: () -> Unit,
        ) {
            val internalState = blockMap[target.targetBlockId]
            if (internalState != null) {
                val prefixCount = (target.unwindHeight - helperEntryHeight).coerceAtLeast(0)
                for (k in 0 until prefixCount) {
                    AotNames.emitLoadLocal(insns, prefixTypes[k], prefixSlots[k])
                }
                pushValues()
                if (internalState.blockId == 0) {
                    emitMethodReturnFromTop(fn.type.results)
                } else {
                    val dst = if (internalState.kind == IrBlockKind.LOOP) {
                        internalState.entryLabel
                    } else {
                        internalState.endReachable = true
                        internalState.endLabel
                    }
                    insns.add(JumpInsnNode(Opcodes.GOTO, dst))
                }
            } else {
                pushValues()
                val extLbl = externalExitLabels[target.targetBlockId]
                    ?: error("Missing external exit label for block ${target.targetBlockId} in helper ${helperSpec?.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            }
        }

        private fun emitUnpackExceptionPayload(exnSlot: Int, params: List<IrValType>) {
            if (params.isEmpty()) return
            var numIdx = 0
            var refIdx = 0
            for (vt in params) {
                when (vt) {
                    IrValType.I32 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(InsnNode(Opcodes.L2I))
                    }
                    IrValType.I64 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                    }
                    IrValType.F32 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(InsnNode(Opcodes.L2I))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false))
                    }
                    IrValType.F64 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false))
                    }
                    IrValType.V128 -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "nums", "[J"))
                        pushInt(insns, numIdx++)
                        insns.add(InsnNode(Opcodes.LALOAD))
                    }
                    is IrValType.Ref -> {
                        insns.add(VarInsnNode(Opcodes.ALOAD, exnSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.WASM_EXCEPTION_INTERNAL, "refs", "[Ljava/lang/Object;"))
                        pushInt(insns, refIdx++)
                        insns.add(InsnNode(Opcodes.AALOAD))
                        if (vt.isFuncRefHierarchy()) {
                            insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                        } else if (vt.isExnRefHierarchy()) {
                            insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                        }
                    }
                }
            }
        }

        private fun emitThrow(op: WasmOp.Throw) = withScratchScope {
            val params = op.tagType.params
            var numCount = 0
            var refCount = 0
            for (vt in params) {
                when {
                    vt == IrValType.V128 -> numCount += 2
                    AotNames.isRef(vt) -> refCount += 1
                    else -> numCount += 1
                }
            }
            val numsSlot = if (numCount > 0) allocSingleScratch(IrValType.EXTERNREF) else -1
            val refsSlot = if (refCount > 0) allocSingleScratch(IrValType.EXTERNREF) else -1
            if (numCount > 0) {
                pushInt(insns, numCount)
                insns.add(IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_LONG))
                insns.add(VarInsnNode(Opcodes.ASTORE, numsSlot))
            }
            if (refCount > 0) {
                pushInt(insns, refCount)
                insns.add(TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"))
                insns.add(VarInsnNode(Opcodes.ASTORE, refsSlot))
            }
            var curNum = numCount
            var curRef = refCount
            for (i in params.lastIndex downTo 0) {
                val vt = params[i]
                withScratchScope {
                    when (vt) {
                        IrValType.V128 -> {
                            curNum -= 2
                            val tmp = allocSingleScratch(IrValType.V128)
                            AotNames.emitStoreLocal(insns, IrValType.V128, tmp)
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum)
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                            insns.add(InsnNode(Opcodes.LASTORE))
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum + 1)
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        }
                        IrValType.I32 -> {
                            curNum -= 1
                            val tmp = allocSingleScratch(IrValType.I32)
                            insns.add(VarInsnNode(Opcodes.ISTORE, tmp))
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum)
                            insns.add(VarInsnNode(Opcodes.ILOAD, tmp))
                            insns.add(InsnNode(Opcodes.I2L))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        }
                        IrValType.I64 -> {
                            curNum -= 1
                            val tmp = allocSingleScratch(IrValType.I64)
                            insns.add(VarInsnNode(Opcodes.LSTORE, tmp))
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum)
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        }
                        IrValType.F32 -> {
                            curNum -= 1
                            val tmp = allocSingleScratch(IrValType.F32)
                            insns.add(VarInsnNode(Opcodes.FSTORE, tmp))
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum)
                            insns.add(VarInsnNode(Opcodes.FLOAD, tmp))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false))
                            insns.add(InsnNode(Opcodes.I2L))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        }
                        IrValType.F64 -> {
                            curNum -= 1
                            val tmp = allocSingleScratch(IrValType.F64)
                            insns.add(VarInsnNode(Opcodes.DSTORE, tmp))
                            insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot))
                            pushInt(insns, curNum)
                            insns.add(VarInsnNode(Opcodes.DLOAD, tmp))
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false))
                            insns.add(InsnNode(Opcodes.LASTORE))
                        }
                        is IrValType.Ref -> {
                            curRef -= 1
                            val tmp = allocSingleScratch(vt)
                            insns.add(VarInsnNode(Opcodes.ASTORE, tmp))
                            insns.add(VarInsnNode(Opcodes.ALOAD, refsSlot))
                            pushInt(insns, curRef)
                            insns.add(VarInsnNode(Opcodes.ALOAD, tmp))
                            insns.add(InsnNode(Opcodes.AASTORE))
                        }
                    }
                }
            }
            insns.add(TypeInsnNode(Opcodes.NEW, AotNames.WASM_EXCEPTION_INTERNAL))
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.tagFieldName(op.tagIndex), AotNames.WASM_TAG_DESC))
            if (numsSlot >= 0) insns.add(VarInsnNode(Opcodes.ALOAD, numsSlot)) else insns.add(InsnNode(Opcodes.ACONST_NULL))
            if (refsSlot >= 0) insns.add(VarInsnNode(Opcodes.ALOAD, refsSlot)) else insns.add(InsnNode(Opcodes.ACONST_NULL))
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKESPECIAL,
                    AotNames.WASM_EXCEPTION_INTERNAL,
                    "<init>",
                    "(${AotNames.WASM_TAG_DESC}[J[Ljava/lang/Object;)V",
                    false,
                ),
            )
            insns.add(InsnNode(Opcodes.ATHROW))
            jvmReachable = false
        }

        private fun emitThrowRef() {
            val nonNullLbl = LabelNode()
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(JumpInsnNode(Opcodes.IFNONNULL, nonNullLbl))
            insns.add(InsnNode(Opcodes.POP))
            insns.add(LdcInsnNode("null exception reference"))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.TRAP_SUPPORT_INTERNAL, "trap", "(Ljava/lang/String;)Ljava/lang/Void;", false))
            insns.add(InsnNode(Opcodes.POP))
            insns.add(InsnNode(Opcodes.ACONST_NULL))
            insns.add(InsnNode(Opcodes.ATHROW))
            insns.add(nonNullLbl)
            insns.add(InsnNode(Opcodes.ATHROW))
            jvmReachable = false
        }

        private fun emitOutlinedCallNode(node: IrNode.OutlinedCallNode) {
            val helper = node.helper
            recordLine(node.firstInsnOffset)

            val fl = frameLayout
            if (fl != null) {
                insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                if (helper.hasTailCall) {
                    insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                }
                for ((kind, _) in fl.arrayParams) {
                    insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                }
            } else {
                emitBatchSpillStoresFromLocals(helper.spillInLocals)

                insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                if (helper.hasTailCall) {
                    insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                }
                for ((localIdx, vt) in helper.directParams) {
                    val srcSlot = localSlots[localIdx]
                    check(srcSlot >= 0) { "Unallocated local slot for Wasm local $localIdx in ${helper.name} directParams" }
                    AotNames.emitLoadLocal(insns, vt, srcSlot)
                }
            }
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    ctx.funcTarget(fn.index).ownerInternalName,
                    helper.name,
                    helper.descriptor,
                    false,
                ),
            )

            when (val shape = helper.returnShape) {
                is ReturnShape.Void -> {
                    if (!helper.normalExitReachable) {
                        insns.add(InsnNode(Opcodes.ACONST_NULL))
                        insns.add(InsnNode(Opcodes.ATHROW))
                        jvmReachable = false
                    }
                }
                is ReturnShape.DirectStackValue -> {
                    if (shape.valType == IrValType.V128) {
                        emitUnpackV128ResultToStack()
                    }
                }
                is ReturnShape.DirectLiveOut -> {
                    val dstSlot = localSlots[shape.localIndex]
                    check(dstSlot >= 0) { "Unallocated local slot for Wasm local ${shape.localIndex} in ${helper.name} DirectLiveOut" }
                    if (shape.valType == IrValType.V128) {
                        emitUnpackV128ResultToLocal(dstSlot)
                    } else {
                        insns.add(VarInsnNode(AotNames.storeOpcode(shape.valType), dstSlot))
                    }
                }
                is ReturnShape.SpillAndExitCode -> withScratchScope {
                    val tailExitSpec = shape.externalExits.firstOrNull { it.blockId == IrMethodSplitter.TAIL_CALL_BLOCK_ID }
                    val normalExits = shape.externalExits.filter { it.blockId != IrMethodSplitter.TAIL_CALL_BLOCK_ID }

                    if (tailExitSpec != null && !helper.normalExitReachable && normalExits.isEmpty()) {
                        insns.add(InsnNode(Opcodes.POP))
                        emitTailCallCallerExit(node)
                        jvmReachable = false
                        return@withScratchScope
                    }

                    var exitCodeScratch = -1
                    if (shape.returnsExitCode) {
                        exitCodeScratch = allocSingleScratch(IrValType.I32)
                        insns.add(VarInsnNode(Opcodes.ISTORE, exitCodeScratch))
                    }
                    if (tailExitSpec != null) {
                        val notTailLbl = LabelNode()
                        insns.add(VarInsnNode(Opcodes.ILOAD, exitCodeScratch))
                        insns.add(InsnNode(Opcodes.ICONST_M1))
                        insns.add(JumpInsnNode(Opcodes.IF_ICMPNE, notTailLbl))
                        emitTailCallCallerExit(node)
                        insns.add(notTailLbl)
                    }
                    emitBatchSpillLoadsToLocals(shape.liveOutSlots) { localIdx ->
                        localSlots[localIdx].also { slot ->
                            check(slot >= 0) { "Unallocated local slot for Wasm local $localIdx in ${helper.name} liveOut" }
                        }
                    }
                    if (!shape.returnsExitCode || normalExits.isEmpty()) {
                        for (slotSpec in shape.normalStackSlots) {
                            emitSpillLoadToStack(slotSpec.valType, slotSpec.typeIndex)
                        }
                        if (!helper.normalExitReachable) {
                            insns.add(InsnNode(Opcodes.ACONST_NULL))
                            insns.add(InsnNode(Opcodes.ATHROW))
                            jvmReachable = false
                        }
                    } else {
                        val normalLabel = LabelNode()
                        val exitLabels = normalExits.map { LabelNode() }
                        val dflt = if (helper.normalExitReachable) normalLabel else exitLabels.last()
                        insns.add(VarInsnNode(Opcodes.ILOAD, exitCodeScratch))
                        insns.add(TableSwitchInsnNode(1, normalExits.size, dflt, *exitLabels.toTypedArray()))

                        val prefixTypes = node.startStackBefore.subList(0, node.entryHeight)
                        for (idx in normalExits.indices) {
                            val ext = normalExits[idx]
                            val extLabel = exitLabels[idx]
                            insns.add(extLabel)
                            val fullStack = ArrayList<IrStackType>(node.entryHeight + ext.labelTypes.size).apply {
                                addAll(prefixTypes)
                                for (t in ext.labelTypes) add(IrStackType.Concrete(t))
                            }
                            for (slotSpec in ext.spillSlots) {
                                emitSpillLoadToStack(slotSpec.valType, slotSpec.typeIndex)
                            }
                            emitBranchFromStack(
                                targetBlockId = ext.blockId,
                                labelTypes = ext.labelTypes,
                                wasmUnwindHeight = ext.target?.unwindHeight ?: 0,
                                stackAtBranch = fullStack,
                            )
                        }
                        if (helper.normalExitReachable) {
                            insns.add(normalLabel)
                            for (slotSpec in shape.normalStackSlots) {
                                emitSpillLoadToStack(slotSpec.valType, slotSpec.typeIndex)
                            }
                            jvmReachable = true
                        } else {
                            jvmReachable = false
                        }
                    }
                }
            }
        }

        private fun emitInsn(insn: IrTypedInsn) {
            if (!jvmReachable || insn.polymorphicBefore) return
            val op = insn.op
            if (op is WasmOp.Nop) return
            recordLine(insn.wasmOffset)

            when (op) {
                is WasmOp.Nop, is WasmOp.Block, is WasmOp.Loop, is WasmOp.If, is WasmOp.Else, is WasmOp.End, is WasmOp.TryTable -> {}
                is WasmOp.Throw -> emitThrow(op)
                WasmOp.ThrowRef -> emitThrowRef()
                is WasmOp.Unreachable -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.TRAP_SUPPORT_INTERNAL, "unreachable", "()Ljava/lang/Void;", false))
                    insns.add(InsnNode(Opcodes.POP))
                    insns.add(InsnNode(Opcodes.ACONST_NULL))
                    insns.add(InsnNode(Opcodes.ATHROW))
                    jvmReachable = false
                }
                is WasmOp.Return -> {
                    emitReturnFromStack(insn.stackBefore)
                    jvmReachable = false
                }
                is WasmOp.Br -> {
                    emitBranchFromStack(op.target.targetBlockId, op.target.labelTypes, op.target.unwindHeight, insn.stackBefore)
                    jvmReachable = false
                }
                is WasmOp.BrIf -> emitBrIf(insn, condTrueJump = Opcodes.IFNE)
                is WasmOp.BrOnNull -> emitBrOnNull(insn, op)
                is WasmOp.BrOnNonNull -> emitBrOnNonNull(insn, op)
                is WasmOp.BrTable -> {
                    val stackAfterSelector = insn.stackBefore.dropLast(1)
                    if (op.targets.isEmpty()) {
                        insns.add(InsnNode(Opcodes.POP))
                        val dt = op.defaultTarget
                        emitBranchFromStack(dt.targetBlockId, dt.labelTypes, dt.unwindHeight, stackAfterSelector)
                        jvmReachable = false
                        return
                    }
                    val targetOrder = LinkedHashMap<Int, wasm2kt.tooling.ir.IrBranchTarget>()
                    for (t in op.targets) targetOrder.putIfAbsent(t.targetBlockId, t)
                    targetOrder.putIfAbsent(op.defaultTarget.targetBlockId, op.defaultTarget)

                    val directLabels = HashMap<Int, LabelNode>()
                    val trampolines = LinkedHashMap<Int, Pair<LabelNode, wasm2kt.tooling.ir.IrBranchTarget>>()
                    for ((bid, tgt) in targetOrder) {
                        val internalState = blockMap[bid]
                        val unwindH = if (internalState != null) tgt.unwindHeight else helperEntryHeight
                        val excess = stackAfterSelector.size - tgt.labelTypes.size - unwindH
                        if (internalState != null && internalState.blockId != 0 && excess == 0) {
                            val lbl = if (internalState.kind == IrBlockKind.LOOP) {
                                internalState.entryLabel
                            } else {
                                internalState.endReachable = true
                                internalState.endLabel
                            }
                            directLabels[bid] = lbl
                        } else {
                            trampolines[bid] = LabelNode() to tgt
                        }
                    }

                    fun labelFor(bid: Int): LabelNode =
                        directLabels[bid] ?: trampolines.getValue(bid).first

                    val caseLabels = Array(op.targets.size) { i -> labelFor(op.targets[i].targetBlockId) }
                    val dfltLabel = labelFor(op.defaultTarget.targetBlockId)
                    insns.add(TableSwitchInsnNode(0, op.targets.size - 1, dfltLabel, *caseLabels))
                    for ((_, pair) in trampolines) {
                        val (lbl, tgt) = pair
                        insns.add(lbl)
                        emitBranchFromStack(tgt.targetBlockId, tgt.labelTypes, tgt.unwindHeight, stackAfterSelector)
                    }
                    jvmReachable = false
                }
                is WasmOp.Call -> emitDirectCall(op)
                is WasmOp.CallIndirect -> emitIndirectCall(op)
                is WasmOp.CallRef -> emitCallRef(op)
                is WasmOp.ReturnCall -> emitReturnCall(op, insn.stackBefore)
                is WasmOp.ReturnCallIndirect -> emitReturnCallIndirect(op, insn.stackBefore)
                is WasmOp.ReturnCallRef -> emitReturnCallRef(op, insn.stackBefore)
                is WasmOp.Drop -> popStackItem(op.droppedType)
                is WasmOp.Select -> {
                    val vt = (op.resolvedType as IrStackType.Concrete).valType
                    val takeV2 = LabelNode()
                    val endLbl = LabelNode()
                    when (AotNames.slotSize(vt)) {
                        1 -> {
                            insns.add(JumpInsnNode(Opcodes.IFEQ, takeV2))
                            insns.add(InsnNode(Opcodes.POP))
                            insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                            insns.add(takeV2)
                            insns.add(InsnNode(Opcodes.SWAP))
                            insns.add(InsnNode(Opcodes.POP))
                            insns.add(endLbl)
                        }
                        2 -> withScratchScope {
                            val tmp = allocSingleScratch(vt)
                            insns.add(JumpInsnNode(Opcodes.IFEQ, takeV2))
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                            insns.add(takeV2)
                            insns.add(VarInsnNode(AotNames.storeOpcode(vt), tmp))
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(VarInsnNode(AotNames.loadOpcode(vt), tmp))
                            insns.add(endLbl)
                        }
                        else -> withScratchScope {
                            val tmp = allocSingleScratch(vt)
                            insns.add(JumpInsnNode(Opcodes.IFEQ, takeV2))
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                            insns.add(takeV2)
                            AotNames.emitStoreLocal(insns, vt, tmp)
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(InsnNode(Opcodes.POP2))
                            AotNames.emitLoadLocal(insns, vt, tmp)
                            insns.add(endLbl)
                        }
                    }
                }
                is WasmOp.LocalGet -> {
                    val fl = frameLayout
                    val arrIdx = if (fl != null) fl.indexInTypeArray[op.localIndex] else -1
                    if (fl != null && arrIdx >= 0) {
                        val kind = LocalFrameLayout.kindOf(op.valType)
                        if (op.valType == IrValType.V128) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                            insns.add(InsnNode(Opcodes.DUP))
                            pushInt(insns, arrIdx * 2)
                            insns.add(InsnNode(Opcodes.LALOAD))
                            insns.add(InsnNode(Opcodes.DUP2_X1))
                            insns.add(InsnNode(Opcodes.POP2))
                            pushInt(insns, arrIdx * 2 + 1)
                            insns.add(InsnNode(Opcodes.LALOAD))
                        } else {
                            insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                            pushInt(insns, arrIdx)
                            insns.add(InsnNode(arrayLoadOpcode(op.valType)))
                            if (op.valType.isFuncRefHierarchy()) {
                                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.FUNC_REF_INTERNAL))
                            } else if (op.valType.isExnRefHierarchy()) {
                                insns.add(TypeInsnNode(Opcodes.CHECKCAST, AotNames.WASM_EXCEPTION_INTERNAL))
                            }
                        }
                    } else {
                        val slot = localSlots[op.localIndex]
                        check(slot >= 0) { "Unallocated local slot for Wasm local ${op.localIndex} in local.get" }
                        AotNames.emitLoadLocal(insns, op.valType, slot)
                    }
                }
                is WasmOp.LocalSet -> {
                    val fl = frameLayout
                    val arrIdx = if (fl != null) fl.indexInTypeArray[op.localIndex] else -1
                    if (fl != null && arrIdx >= 0) {
                        withScratchScope {
                            val tmp = allocSingleScratch(op.valType)
                            val kind = LocalFrameLayout.kindOf(op.valType)
                            AotNames.emitStoreLocal(insns, op.valType, tmp)
                            if (op.valType == IrValType.V128) {
                                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                                insns.add(InsnNode(Opcodes.DUP))
                                pushInt(insns, arrIdx * 2)
                                insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                                insns.add(InsnNode(Opcodes.LASTORE))
                                pushInt(insns, arrIdx * 2 + 1)
                                insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                                insns.add(InsnNode(Opcodes.LASTORE))
                            } else {
                                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                                pushInt(insns, arrIdx)
                                insns.add(VarInsnNode(AotNames.loadOpcode(op.valType), tmp))
                                insns.add(InsnNode(arrayStoreOpcode(op.valType)))
                            }
                        }
                    } else {
                        val slot = localSlots[op.localIndex]
                        check(slot >= 0) { "Unallocated local slot for Wasm local ${op.localIndex} in local.set" }
                        AotNames.emitStoreLocal(insns, op.valType, slot)
                    }
                }
                is WasmOp.LocalTee -> {
                    val fl = frameLayout
                    val arrIdx = if (fl != null) fl.indexInTypeArray[op.localIndex] else -1
                    if (fl != null && arrIdx >= 0) {
                        withScratchScope {
                            val tmp = allocSingleScratch(op.valType)
                            val kind = LocalFrameLayout.kindOf(op.valType)
                            AotNames.emitStoreLocal(insns, op.valType, tmp)
                            if (op.valType == IrValType.V128) {
                                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                                insns.add(InsnNode(Opcodes.DUP))
                                pushInt(insns, arrIdx * 2)
                                insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                                insns.add(InsnNode(Opcodes.LASTORE))
                                pushInt(insns, arrIdx * 2 + 1)
                                insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                                insns.add(InsnNode(Opcodes.LASTORE))
                                AotNames.emitLoadLocal(insns, op.valType, tmp)
                            } else {
                                insns.add(VarInsnNode(Opcodes.ALOAD, frameArraySlots[kind]))
                                pushInt(insns, arrIdx)
                                insns.add(VarInsnNode(AotNames.loadOpcode(op.valType), tmp))
                                insns.add(InsnNode(arrayStoreOpcode(op.valType)))
                                insns.add(VarInsnNode(AotNames.loadOpcode(op.valType), tmp))
                            }
                        }
                    } else {
                        val slot = localSlots[op.localIndex]
                        check(slot >= 0) { "Unallocated local slot for Wasm local ${op.localIndex} in local.tee" }
                        if (op.valType == IrValType.V128) {
                            AotNames.emitStoreLocal(insns, op.valType, slot)
                            AotNames.emitLoadLocal(insns, op.valType, slot)
                        } else {
                            val dupOp = if (AotNames.slotSize(op.valType) == 2) Opcodes.DUP2 else Opcodes.DUP
                            insns.add(InsnNode(dupOp))
                            insns.add(VarInsnNode(AotNames.storeOpcode(op.valType), slot))
                        }
                    }
                }
                is WasmOp.GlobalGet -> {
                    val fieldName = AotNames.globalFieldName(op.globalIndex)
                    if (op.valType == IrValType.V128) {
                        if (ctx.isSharedGlobal(op.globalIndex)) {
                            val boxInternal = AotNames.boxedGlobalInternalName(op.valType)
                            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, "L$boxInternal;"))
                            insns.add(InsnNode(Opcodes.DUP))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, boxInternal, "lo", "J"))
                            insns.add(InsnNode(Opcodes.DUP2_X1))
                            insns.add(InsnNode(Opcodes.POP2))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, boxInternal, "hi", "J"))
                        } else {
                            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.globalLoFieldName(op.globalIndex), "J"))
                            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.globalHiFieldName(op.globalIndex), "J"))
                        }
                    } else {
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        if (ctx.isSharedGlobal(op.globalIndex)) {
                            val boxInternal = AotNames.boxedGlobalInternalName(op.valType)
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, "L$boxInternal;"))
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, boxInternal, "value", AotNames.jvmDesc(op.valType)))
                        } else {
                            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, AotNames.jvmDesc(op.valType)))
                        }
                    }
                }
                is WasmOp.GlobalSet -> {
                    val fieldName = AotNames.globalFieldName(op.globalIndex)
                    if (ctx.isSharedGlobal(op.globalIndex)) {
                        val boxDesc = AotNames.boxedGlobalDesc(op.valType)
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, boxDesc))
                        insns.add(
                            MethodInsnNode(
                                Opcodes.INVOKESTATIC,
                                AotNames.OPS_INTERNAL,
                                AotNames.globalSetHelperName(op.valType),
                                "(${AotNames.paramJvmDesc(op.valType)}$boxDesc)V",
                                false,
                            ),
                        )
                    } else if (op.valType == IrValType.V128) withScratchScope {
                        val tmp = allocSingleScratch(IrValType.V128)
                        AotNames.emitStoreLocal(insns, IrValType.V128, tmp)
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, ctx.instanceInternalName, AotNames.globalLoFieldName(op.globalIndex), "J"))
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, ctx.instanceInternalName, AotNames.globalHiFieldName(op.globalIndex), "J"))
                    } else if (AotNames.slotSize(op.valType) == 1) {
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(InsnNode(Opcodes.SWAP))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, ctx.instanceInternalName, fieldName, AotNames.jvmDesc(op.valType)))
                    } else withScratchScope {
                        val tmp = allocSingleScratch(op.valType)
                        insns.add(VarInsnNode(AotNames.storeOpcode(op.valType), tmp))
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(VarInsnNode(AotNames.loadOpcode(op.valType), tmp))
                        insns.add(FieldInsnNode(Opcodes.PUTFIELD, ctx.instanceInternalName, fieldName, AotNames.jvmDesc(op.valType)))
                    }
                }
                is WasmOp.RefNull -> insns.add(InsnNode(Opcodes.ACONST_NULL))
                is WasmOp.RefIsNull -> {
                    val nullLbl = LabelNode()
                    val endLbl = LabelNode()
                    insns.add(JumpInsnNode(Opcodes.IFNULL, nullLbl))
                    insns.add(InsnNode(Opcodes.ICONST_0))
                    insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
                    insns.add(nullLbl)
                    insns.add(InsnNode(Opcodes.ICONST_1))
                    insns.add(endLbl)
                }
                is WasmOp.RefFunc -> {
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "funcRefs", "[${AotNames.FUNC_REF_DESC}"))
                    pushInt(insns, op.funcIndex)
                    insns.add(InsnNode(Opcodes.AALOAD))
                }
                is WasmOp.RefAsNonNull -> emitRefAsNonNull()
                is WasmOp.TableGet -> {
                    pushTable(op.tableIndex)
                    val (helperName, retDesc) = when {
                        op.elemType.isFuncRefHierarchy() -> "tableGetFuncRef" to AotNames.FUNC_REF_DESC
                        op.elemType.isExnRefHierarchy() -> "tableGetExnRef" to AotNames.WASM_EXCEPTION_DESC
                        else -> "tableGetExternRef" to "Ljava/lang/Object;"
                    }
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, helperName, "(I${AotNames.WASM_TABLE_DESC})$retDesc", false))
                }
                is WasmOp.TableSet -> {
                    pushTable(op.tableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "tableSet", "(ILjava/lang/Object;${AotNames.WASM_TABLE_DESC})V", false))
                }
                is WasmOp.TableGrow -> {
                    pushTable(op.tableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "tableGrow", "(Ljava/lang/Object;I${AotNames.WASM_TABLE_DESC})I", false))
                }
                is WasmOp.TableSize -> {
                    pushTable(op.tableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.WASM_TABLE_INTERNAL, "size", "()I", false))
                }
                is WasmOp.TableFill -> {
                    pushTable(op.tableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "tableFill", "(ILjava/lang/Object;I${AotNames.WASM_TABLE_DESC})V", false))
                }
                is WasmOp.TableCopy -> {
                    pushTable(op.dstTableIndex)
                    pushTable(op.srcTableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "tableCopy", "(III${AotNames.WASM_TABLE_DESC}${AotNames.WASM_TABLE_DESC})V", false))
                }
                is WasmOp.TableInit -> {
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "elemSegments", AotNames.ELEM_STORE_DESC))
                    pushInt(insns, op.elemIndex)
                    pushTable(op.tableIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "tableInit", "(III${AotNames.ELEM_STORE_DESC}I${AotNames.WASM_TABLE_DESC})V", false))
                }
                is WasmOp.ElemDrop -> {
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "elemSegments", AotNames.ELEM_STORE_DESC))
                    pushInt(insns, op.elemIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.ELEM_STORE_INTERNAL, "drop", "(I)V", false))
                }
                is WasmOp.Load -> emitLoad(op)
                is WasmOp.Store -> emitStore(op)
                is WasmOp.MemorySize -> {
                    val fixedPages = ctx.fixedMemoryPages(op.memoryIndex)
                    val hoisted = hoistedMemories[op.memoryIndex]
                    when {
                        fixedPages != null -> pushInt(insns, fixedPages)
                        hoisted != null && hoisted.lengthSlot >= 0 -> {
                            insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                            pushInt(insns, 16)
                            insns.add(InsnNode(Opcodes.IUSHR))
                        }
                        else -> {
                            pushMemory(op.memoryIndex)
                            insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.LINEAR_MEMORY_INTERNAL, "pages", "()I", false))
                        }
                    }
                }
                is WasmOp.MemoryGrow -> {
                    pushMemory(op.memoryIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "memoryGrow", "(I${AotNames.LINEAR_MEMORY_DESC})I", false))
                }
                is WasmOp.MemoryInit -> {
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "dataSegments", AotNames.DATA_STORE_DESC))
                    pushInt(insns, op.dataIndex)
                    pushMemory(op.memoryIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "memoryInit", "(III${AotNames.DATA_STORE_DESC}I${AotNames.LINEAR_MEMORY_DESC})V", false))
                }
                is WasmOp.DataDrop -> {
                    insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                    insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "dataSegments", AotNames.DATA_STORE_DESC))
                    pushInt(insns, op.dataIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.DATA_STORE_INTERNAL, "drop", "(I)V", false))
                }
                is WasmOp.MemoryCopy -> {
                    pushMemory(op.dstMemoryIndex)
                    pushMemory(op.srcMemoryIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "memoryCopy", "(III${AotNames.LINEAR_MEMORY_DESC}${AotNames.LINEAR_MEMORY_DESC})V", false))
                }
                is WasmOp.MemoryFill -> {
                    pushMemory(op.memoryIndex)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, "memoryFill", "(III${AotNames.LINEAR_MEMORY_DESC})V", false))
                }
                is WasmOp.I32Const -> pushInt(insns, op.value)
                is WasmOp.I64Const -> pushLong(insns, op.value)
                is WasmOp.F32Const -> pushF32Bits(insns, op.rawBits)
                is WasmOp.F64Const -> pushF64Bits(insns, op.rawBits)
                is WasmOp.V128Const -> {
                    pushLong(insns, op.lo)
                    pushLong(insns, op.hi)
                }
                is WasmOp.Unary -> emitUnary(op.op)
                is WasmOp.Binary -> emitBinary(op.op)
                is WasmOp.SimdLoad -> emitSimdLoad(op)
                is WasmOp.SimdStore -> emitSimdStore(op)
                is WasmOp.SimdLoadLane -> emitSimdLoadLane(op)
                is WasmOp.SimdStoreLane -> emitSimdStoreLane(op)
                is WasmOp.SimdSplat -> emitSimdSplat(op.kind)
                is WasmOp.SimdExtractLane -> emitSimdExtractLane(op.kind, op.lane)
                is WasmOp.SimdReplaceLane -> emitSimdReplaceLane(op.kind, op.lane)
                is WasmOp.SimdUnary -> emitSimdUnary(op.op)
                is WasmOp.SimdBinary -> emitSimdBinary(op.op)
                is WasmOp.SimdTernary -> emitSimdTernary(op.op)
                is WasmOp.SimdShift -> emitSimdShift(op.op)
                is WasmOp.SimdShuffle -> emitSimdShuffle(op.maskLo, op.maskHi)
            }
        }

        private fun pushMemory(memoryIndex: Int) {
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.memoryFieldName(memoryIndex), AotNames.LINEAR_MEMORY_DESC))
        }

        private fun pushMemoryData(memoryIndex: Int) {
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.memoryDataFieldName(memoryIndex), "[B"))
        }

        private fun pushTable(tableIndex: Int) {
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, AotNames.tableFieldName(tableIndex), AotNames.WASM_TABLE_DESC))
        }

        private fun emitReturnFromStack(stackBefore: List<IrStackType>) {
            if (helperSpec != null) {
                emitBranchFromStack(0, fn.type.results, helperEntryHeight, stackBefore)
            } else {
                emitMethodReturnFromTop(fn.type.results)
            }
        }

        private fun emitBranchFromStack(
            targetBlockId: Int,
            labelTypes: List<IrValType>,
            wasmUnwindHeight: Int,
            stackAtBranch: List<IrStackType>,
        ) {
            val internalState = blockMap[targetBlockId]
            val targetUnwind = if (internalState != null) wasmUnwindHeight else helperEntryHeight
            val excess = stackAtBranch.size - labelTypes.size - targetUnwind
            if (excess > 0) {
                if (labelTypes.isEmpty()) {
                    for (idx in (stackAtBranch.size - 1) downTo targetUnwind) {
                        popStackItem(stackAtBranch[idx])
                    }
                } else withScratchScope {
                    val tmpSlots = allocScratch(labelTypes)
                    for (k in labelTypes.lastIndex downTo 0) {
                        AotNames.emitStoreLocal(insns, labelTypes[k], tmpSlots[k])
                    }
                    for (idx in (stackAtBranch.size - 1 - labelTypes.size) downTo targetUnwind) {
                        popStackItem(stackAtBranch[idx])
                    }
                    for (k in labelTypes.indices) {
                        AotNames.emitLoadLocal(insns, labelTypes[k], tmpSlots[k])
                    }
                }
            }

            if (internalState != null) {
                if (internalState.blockId == 0) {
                    emitMethodReturnFromTop(fn.type.results)
                } else {
                    val dst = if (internalState.kind == IrBlockKind.LOOP) {
                        internalState.entryLabel
                    } else {
                        internalState.endReachable = true
                        internalState.endLabel
                    }
                    insns.add(JumpInsnNode(Opcodes.GOTO, dst))
                }
            } else {
                val extLbl = externalExitLabels[targetBlockId]
                    ?: error("Missing external exit label for block $targetBlockId in helper ${helperSpec?.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            }
        }

        private fun popStackItem(st: IrStackType) {
            val vt = (st as? IrStackType.Concrete)?.valType
            when (vt) {
                IrValType.V128 -> {
                    insns.add(InsnNode(Opcodes.POP2))
                    insns.add(InsnNode(Opcodes.POP2))
                }
                IrValType.I64, IrValType.F64 -> insns.add(InsnNode(Opcodes.POP2))
                else -> insns.add(InsnNode(Opcodes.POP))
            }
        }

        private fun emitReturnV128FromStack() = withScratchScope {
            val tmp = allocSingleScratch(IrValType.V128)
            AotNames.emitStoreLocal(insns, IrValType.V128, tmp)
            emitReturnV128FromLocal(tmp)
        }

        private fun emitReturnV128FromLocal(srcSlot: Int) {
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "v128Ret", AotNames.V128_RESULT_DESC))
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot))
            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.V128_RESULT_INTERNAL, "lo", "J"))
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(VarInsnNode(Opcodes.LLOAD, srcSlot + 2))
            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.V128_RESULT_INTERNAL, "hi", "J"))
            insns.add(InsnNode(Opcodes.ARETURN))
        }

        private fun emitUnpackV128ResultToStack() {
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.V128_RESULT_INTERNAL, "lo", "J"))
            insns.add(InsnNode(Opcodes.DUP2_X1))
            insns.add(InsnNode(Opcodes.POP2))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.V128_RESULT_INTERNAL, "hi", "J"))
        }

        private fun emitUnpackV128ResultToLocal(dstSlot: Int) {
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.V128_RESULT_INTERNAL, "lo", "J"))
            insns.add(VarInsnNode(Opcodes.LSTORE, dstSlot))
            insns.add(FieldInsnNode(Opcodes.GETFIELD, AotNames.V128_RESULT_INTERNAL, "hi", "J"))
            insns.add(VarInsnNode(Opcodes.LSTORE, dstSlot + 2))
        }

        private fun emitMethodReturnFromTop(results: List<IrValType>) {
            if (helperSpec == null && tailFrameSlot >= 0) {
                emitStoreValuesToTailFrameResults(results)
                insns.add(InsnNode(Opcodes.RETURN))
                return
            }
            when (results.size) {
                0 -> insns.add(InsnNode(Opcodes.RETURN))
                1 -> if (results[0] == IrValType.V128) {
                    emitReturnV128FromStack()
                } else {
                    insns.add(InsnNode(AotNames.returnOpcode(results[0])))
                }
                else -> withScratchScope {
                    val tupleClass = ctx.multiValueReturnClass(results)
                    val tmpSlots = allocScratch(results)
                    for (k in results.lastIndex downTo 0) {
                        AotNames.emitStoreLocal(insns, results[k], tmpSlots[k])
                    }
                    val hasRefs = results.any { AotNames.isRef(it) }
                    val tupleScratch = allocSingleScratch(IrValType.EXTERNREF)
                    if (hasRefs) {
                        insns.add(TypeInsnNode(Opcodes.NEW, tupleClass))
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(MethodInsnNode(Opcodes.INVOKESPECIAL, tupleClass, "<init>", "()V", false))
                        insns.add(VarInsnNode(Opcodes.ASTORE, tupleScratch))
                    } else {
                        val fieldName = "mv_${AotNames.multiValueKey(results)}"
                        insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, fieldName, "L$tupleClass;"))
                        insns.add(VarInsnNode(Opcodes.ASTORE, tupleScratch))
                    }
                    for (k in results.indices) {
                        if (results[k] == IrValType.V128) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tupleScratch))
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmpSlots[k]))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v${k}_lo", "J"))
                            insns.add(VarInsnNode(Opcodes.ALOAD, tupleScratch))
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmpSlots[k] + 2))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v${k}_hi", "J"))
                        } else {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tupleScratch))
                            insns.add(VarInsnNode(AotNames.loadOpcode(results[k]), tmpSlots[k]))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, tupleClass, "v$k", AotNames.jvmDesc(results[k])))
                        }
                    }
                    insns.add(VarInsnNode(Opcodes.ALOAD, tupleScratch))
                    insns.add(InsnNode(Opcodes.ARETURN))
                }
            }
        }

        private fun emitDirectCall(op: WasmOp.Call) {
            val target = ctx.funcTarget(op.funcIndex)
            val params = op.funcType.params
            if (target.overflowParamCount > 0) {
                val directCount = params.size - target.overflowParamCount
                val spillAlloc = TypeSlotCounters()
                val indices = IntArray(target.overflowParamCount)
                for (i in 0 until target.overflowParamCount) {
                    indices[i] = spillAlloc.next(params[directCount + i])
                }
                for (i in (target.overflowParamCount - 1) downTo 0) {
                    emitSpillStoreFromStackTop(params[directCount + i], indices[i])
                }
            }
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, target.ownerInternalName, target.methodName, target.methodDescriptor, false))
            unpackMultiValueIfNeeded(op.funcType.results)
        }

        private fun emitIndirectCall(op: WasmOp.CallIndirect) {
            val params = op.funcType.params
            val directCount = AotNames.countDirectParams(params)
            if (directCount < params.size) withScratchScope {
                val elemTmp = allocSingleScratch(IrValType.I32)
                insns.add(VarInsnNode(Opcodes.ISTORE, elemTmp))
                val spillAlloc = TypeSlotCounters()
                val indices = IntArray(params.size - directCount)
                for (i in directCount until params.size) {
                    indices[i - directCount] = spillAlloc.next(params[i])
                }
                for (i in (params.size - 1) downTo directCount) {
                    emitSpillStoreFromStackTop(params[i], indices[i - directCount])
                }
                insns.add(VarInsnNode(Opcodes.ILOAD, elemTmp))
            }
            pushTable(op.tableIndex)
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            val dispatch = ctx.callIndirectDispatcher(op.funcType)
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, dispatch.ownerInternalName, dispatch.methodName, dispatch.methodDescriptor, false))
            unpackMultiValueIfNeeded(op.funcType.results)
        }

        private fun emitCallRef(op: WasmOp.CallRef) {
            val params = op.funcType.params
            val directCount = AotNames.countDirectParams(params)
            if (directCount < params.size) withScratchScope {
                val refTmp = allocSingleScratch(IrValType.FUNCREF)
                insns.add(VarInsnNode(Opcodes.ASTORE, refTmp))
                val spillAlloc = TypeSlotCounters()
                val indices = IntArray(params.size - directCount)
                for (i in directCount until params.size) {
                    indices[i - directCount] = spillAlloc.next(params[i])
                }
                for (i in (params.size - 1) downTo directCount) {
                    emitSpillStoreFromStackTop(params[i], indices[i - directCount])
                }
                insns.add(VarInsnNode(Opcodes.ALOAD, refTmp))
            }
            insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
            val dispatch = ctx.callRefDispatcher(op.funcType)
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, dispatch.ownerInternalName, dispatch.methodName, dispatch.methodDescriptor, false))
            unpackMultiValueIfNeeded(op.funcType.results)
        }

        private fun emitRefAsNonNull() {
            val okLbl = LabelNode()
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(JumpInsnNode(Opcodes.IFNONNULL, okLbl))
            insns.add(InsnNode(Opcodes.POP))
            insns.add(LdcInsnNode("null reference"))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.TRAP_SUPPORT_INTERNAL, "trap", "(Ljava/lang/String;)Ljava/lang/Void;", false))
            insns.add(InsnNode(Opcodes.POP))
            insns.add(InsnNode(Opcodes.ACONST_NULL))
            insns.add(InsnNode(Opcodes.ATHROW))
            insns.add(okLbl)
        }

        private fun emitBrOnNull(insn: IrTypedInsn, op: WasmOp.BrOnNull) {
            val target = op.target
            val stackAfterRef = insn.stackBefore.dropLast(1)
            val fallthroughLbl = LabelNode()
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(JumpInsnNode(Opcodes.IFNONNULL, fallthroughLbl))
            insns.add(InsnNode(Opcodes.POP))
            emitBranchFromStack(target.targetBlockId, target.labelTypes, target.unwindHeight, stackAfterRef)
            insns.add(fallthroughLbl)
        }

        private fun emitBrOnNonNull(insn: IrTypedInsn, op: WasmOp.BrOnNonNull) {
            val target = op.target
            val fallthroughNullLbl = LabelNode()
            insns.add(InsnNode(Opcodes.DUP))
            insns.add(JumpInsnNode(Opcodes.IFNULL, fallthroughNullLbl))
            emitBranchFromStack(target.targetBlockId, target.labelTypes, target.unwindHeight, insn.stackBefore)
            insns.add(fallthroughNullLbl)
            insns.add(InsnNode(Opcodes.POP))
        }

        private fun emitTailCallCallerExit(node: IrNode.OutlinedCallNode) {
            if (helperSpec != null) {
                for (idx in (node.entryHeight - 1) downTo helperEntryHeight) {
                    popStackItem(node.startStackBefore[idx])
                }
                val extLbl = externalExitLabels[IrMethodSplitter.TAIL_CALL_BLOCK_ID]
                    ?: error("Missing tail-call external exit label in helper ${helperSpec.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            } else {
                insns.add(InsnNode(Opcodes.RETURN))
            }
        }

        private fun emitStoreValuesToTailFrameResults(results: List<IrValType>) {
            when (results.size) {
                0 -> {}
                1 -> withScratchScope {
                    val vt = results[0]
                    val tmp = allocSingleScratch(vt)
                    AotNames.emitStoreLocal(insns, vt, tmp)
                    when (vt) {
                        IrValType.I32 -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.ILOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resI32", "I"))
                        }
                        IrValType.I64 -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resI64", "J"))
                        }
                        IrValType.F32 -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.FLOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resF32", "F"))
                        }
                        IrValType.F64 -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.DLOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resF64", "D"))
                        }
                        IrValType.V128 -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resV128Lo", "J"))
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.LLOAD, tmp + 2))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resV128Hi", "J"))
                        }
                        is IrValType.Ref -> {
                            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                            insns.add(VarInsnNode(Opcodes.ALOAD, tmp))
                            insns.add(FieldInsnNode(Opcodes.PUTFIELD, AotNames.TAIL_CALL_FRAME_INTERNAL, "resRef", "Ljava/lang/Object;"))
                        }
                    }
                }
                else -> emitStoreValuesToTailFrameBuffers(results)
            }
        }

        private fun emitStoreValuesToTailFrameBuffers(types: List<IrValType>) {
            if (types.isEmpty()) return
            withScratchScope {
                val tmpSlots = allocScratch(types)
                for (k in types.lastIndex downTo 0) {
                    AotNames.emitStoreLocal(insns, types[k], tmpSlots[k])
                }
                val counts = IntArray(LocalFrameLayout.KIND_COUNT)
                for (vt in types) counts[LocalFrameLayout.kindOf(vt)]++

                val bufSlots = IntArray(LocalFrameLayout.KIND_COUNT) { -1 }
                for (kind in 0 until LocalFrameLayout.KIND_COUNT) {
                    val cnt = counts[kind]
                    if (cnt == 0) continue
                    val slot = allocSingleScratch(IrValType.EXTERNREF)
                    bufSlots[kind] = slot
                    val (ensureName, ensureDesc) = when (kind) {
                        0 -> "ensureI32" to "(I)[I"
                        1 -> "ensureI64" to "(I)[J"
                        2 -> "ensureF32" to "(I)[F"
                        3 -> "ensureF64" to "(I)[D"
                        4 -> "ensureRef" to "(I)[Ljava/lang/Object;"
                        else -> "ensureV128" to "(I)[J"
                    }
                    insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                    pushInt(insns, cnt)
                    insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.TAIL_CALL_FRAME_INTERNAL, ensureName, ensureDesc, false))
                    insns.add(VarInsnNode(Opcodes.ASTORE, slot))
                }

                val cursors = IntArray(LocalFrameLayout.KIND_COUNT)
                for (k in types.indices) {
                    val vt = types[k]
                    val kind = LocalFrameLayout.kindOf(vt)
                    val idx = cursors[kind]++
                    val arrSlot = bufSlots[kind]
                    if (vt == IrValType.V128) {
                        insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                        pushInt(insns, idx * 2)
                        insns.add(VarInsnNode(Opcodes.LLOAD, tmpSlots[k]))
                        insns.add(InsnNode(Opcodes.LASTORE))
                        insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                        pushInt(insns, idx * 2 + 1)
                        insns.add(VarInsnNode(Opcodes.LLOAD, tmpSlots[k] + 2))
                        insns.add(InsnNode(Opcodes.LASTORE))
                    } else {
                        insns.add(VarInsnNode(Opcodes.ALOAD, arrSlot))
                        pushInt(insns, idx)
                        insns.add(VarInsnNode(AotNames.loadOpcode(vt), tmpSlots[k]))
                        insns.add(InsnNode(arrayStoreOpcode(vt)))
                    }
                }
            }
        }

        private fun emitReturnCall(op: WasmOp.ReturnCall, stackBefore: List<IrStackType>) {
            val params = op.funcType.params
            if (helperSpec == null && op.funcIndex == fn.index) {
                val fl = frameLayout
                for (p in params.lastIndex downTo 0) {
                    val vt = params[p]
                    if (fl != null && fl.isFrameBacked(p)) {
                        withScratchScope {
                            val tmp = allocSingleScratch(vt)
                            AotNames.emitStoreLocal(insns, vt, tmp)
                            emitFrameArrayStoreFromLocal(LocalFrameLayout.kindOf(vt), fl.indexInTypeArray[p], vt, tmp)
                        }
                    } else {
                        val slot = localSlots[p]
                        if (slot >= 0) {
                            AotNames.emitStoreLocal(insns, vt, slot)
                        } else {
                            popStackItem(IrStackType.Concrete(vt))
                        }
                    }
                }
                for (idx in (stackBefore.size - 1 - params.size) downTo 0) {
                    popStackItem(stackBefore[idx])
                }
                insns.add(JumpInsnNode(Opcodes.GOTO, selfLoopStart ?: error("Missing selfLoopStart in function ${fn.index}")))
                jvmReachable = false
                return
            }

            check(tailFrameSlot >= 0) { "Missing tailFrameSlot for non-self return_call in function ${fn.index}" }
            emitStoreValuesToTailFrameBuffers(params)
            val sig = AotNames.canonicalSignature(op.funcType)
            if (op.funcIndex < ctx.ir.importedFunctions.size) {
                insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                pushInt(insns, op.funcIndex)
                insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                insns.add(FieldInsnNode(Opcodes.GETFIELD, ctx.instanceInternalName, "importedFuncRefs", "[${AotNames.FUNC_REF_DESC}"))
                pushInt(insns, op.funcIndex)
                insns.add(InsnNode(Opcodes.AALOAD))
                insns.add(LdcInsnNode(sig))
                insns.add(
                    MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL,
                        AotNames.TAIL_CALL_FRAME_INTERNAL,
                        "setImportedTarget",
                        "(Ljava/lang/Object;I${AotNames.FUNC_REF_DESC}Ljava/lang/String;)V",
                        false,
                    ),
                )
            } else {
                insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
                insns.add(VarInsnNode(Opcodes.ALOAD, instSlot))
                pushInt(insns, op.funcIndex)
                insns.add(LdcInsnNode(sig))
                insns.add(
                    MethodInsnNode(
                        Opcodes.INVOKEVIRTUAL,
                        AotNames.TAIL_CALL_FRAME_INTERNAL,
                        "setCoreTarget",
                        "(Ljava/lang/Object;ILjava/lang/String;)V",
                        false,
                    ),
                )
            }

            if (helperSpec != null) {
                for (idx in (stackBefore.size - 1 - params.size) downTo helperEntryHeight) {
                    popStackItem(stackBefore[idx])
                }
                val extLbl = externalExitLabels[IrMethodSplitter.TAIL_CALL_BLOCK_ID]
                    ?: error("Missing tail-call external exit label in helper ${helperSpec.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            } else {
                insns.add(InsnNode(Opcodes.RETURN))
            }
            jvmReachable = false
        }

        private fun emitReturnCallIndirect(op: WasmOp.ReturnCallIndirect, stackBefore: List<IrStackType>) = withScratchScope {
            check(tailFrameSlot >= 0) { "Missing tailFrameSlot for return_call_indirect in function ${fn.index}" }
            val params = op.funcType.params
            val sig = AotNames.canonicalSignature(op.funcType)
            val refSlot = allocSingleScratch(IrValType.FUNCREF)

            // Stack top holds table index i32; validate lookup first before mutating TailCallFrame.
            insns.add(LdcInsnNode(sig))
            pushTable(op.tableIndex)
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    AotNames.OPS_INTERNAL,
                    "callIndirectLookup",
                    "(ILjava/lang/String;${AotNames.WASM_TABLE_DESC})${AotNames.FUNC_REF_DESC}",
                    false,
                ),
            )
            insns.add(VarInsnNode(Opcodes.ASTORE, refSlot))

            emitStoreValuesToTailFrameBuffers(params)

            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
            insns.add(VarInsnNode(Opcodes.ALOAD, refSlot))
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    AotNames.TAIL_CALL_FRAME_INTERNAL,
                    "setTargetFromFuncRef",
                    "(${AotNames.FUNC_REF_DESC})V",
                    false,
                ),
            )

            if (helperSpec != null) {
                for (idx in (stackBefore.size - 1 - (params.size + 1)) downTo helperEntryHeight) {
                    popStackItem(stackBefore[idx])
                }
                val extLbl = externalExitLabels[IrMethodSplitter.TAIL_CALL_BLOCK_ID]
                    ?: error("Missing tail-call external exit label in helper ${helperSpec.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            } else {
                insns.add(InsnNode(Opcodes.RETURN))
            }
            jvmReachable = false
        }

        private fun emitReturnCallRef(op: WasmOp.ReturnCallRef, stackBefore: List<IrStackType>) = withScratchScope {
            check(tailFrameSlot >= 0) { "Missing tailFrameSlot for return_call_ref in function ${fn.index}" }
            val params = op.funcType.params
            val refSlot = allocSingleScratch(IrValType.FUNCREF)

            // Stack top holds FuncRef; validate non-null first before mutating TailCallFrame.
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    AotNames.OPS_INTERNAL,
                    "requireNonNullFuncRef",
                    "(${AotNames.FUNC_REF_DESC})${AotNames.FUNC_REF_DESC}",
                    false,
                ),
            )
            insns.add(VarInsnNode(Opcodes.ASTORE, refSlot))

            emitStoreValuesToTailFrameBuffers(params)

            insns.add(VarInsnNode(Opcodes.ALOAD, tailFrameSlot))
            insns.add(VarInsnNode(Opcodes.ALOAD, refSlot))
            insns.add(
                MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    AotNames.TAIL_CALL_FRAME_INTERNAL,
                    "setTargetFromFuncRef",
                    "(${AotNames.FUNC_REF_DESC})V",
                    false,
                ),
            )

            if (helperSpec != null) {
                for (idx in (stackBefore.size - 1 - (params.size + 1)) downTo helperEntryHeight) {
                    popStackItem(stackBefore[idx])
                }
                val extLbl = externalExitLabels[IrMethodSplitter.TAIL_CALL_BLOCK_ID]
                    ?: error("Missing tail-call external exit label in helper ${helperSpec.name}")
                insns.add(JumpInsnNode(Opcodes.GOTO, extLbl))
            } else {
                insns.add(InsnNode(Opcodes.RETURN))
            }
            jvmReachable = false
        }

        private fun unpackMultiValueIfNeeded(results: List<IrValType>) {
            if (results.isEmpty()) return
            if (results.size == 1) {
                if (results[0] == IrValType.V128) {
                    emitUnpackV128ResultToStack()
                }
                return
            }
            withScratchScope {
                val tupleClass = ctx.multiValueReturnClass(results)
                val tupleSlot = allocSingleScratch(IrValType.EXTERNREF)
                insns.add(VarInsnNode(Opcodes.ASTORE, tupleSlot))
                for (i in results.indices) {
                    if (results[i] == IrValType.V128) {
                        insns.add(VarInsnNode(Opcodes.ALOAD, tupleSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, tupleClass, "v${i}_lo", "J"))
                        insns.add(VarInsnNode(Opcodes.ALOAD, tupleSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, tupleClass, "v${i}_hi", "J"))
                    } else {
                        insns.add(VarInsnNode(Opcodes.ALOAD, tupleSlot))
                        insns.add(FieldInsnNode(Opcodes.GETFIELD, tupleClass, "v$i", AotNames.jvmDesc(results[i])))
                    }
                }
            }
        }

        private fun emitLoad(op: WasmOp.Load) {
            val baseName = when (op.kind) {
                LoadKind.I32 -> "loadI32"
                LoadKind.I64 -> "loadI64"
                LoadKind.F32 -> "loadF32"
                LoadKind.F64 -> "loadF64"
                LoadKind.I32_8S -> "loadI32_8s"
                LoadKind.I32_8U -> "loadI32_8u"
                LoadKind.I32_16S -> "loadI32_16s"
                LoadKind.I32_16U -> "loadI32_16u"
                LoadKind.I64_8S -> "loadI64_8s"
                LoadKind.I64_8U -> "loadI64_8u"
                LoadKind.I64_16S -> "loadI64_16s"
                LoadKind.I64_16U -> "loadI64_16u"
                LoadKind.I64_32S -> "loadI64_32s"
                LoadKind.I64_32U -> "loadI64_32u"
            }
            val retDesc = AotNames.jvmDesc(op.kind.resultType)
            val hoisted = hoistedMemories[op.memoryIndex]
            if (hoisted != null) {
                insns.add(VarInsnNode(Opcodes.ALOAD, hoisted.dataSlot))
                if (hoisted.lengthSlot < 0) {
                    if (op.offset == 0L) {
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I[B)$retDesc", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I[BI)$retDesc", false))
                    }
                } else {
                    val boundedName = "${baseName}Bounded"
                    if (op.offset == 0L) {
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, boundedName, "(I[BI)$retDesc", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, boundedName, "(I[BII)$retDesc", false))
                    }
                }
                return
            }
            val fixed = ctx.isFixedSizeMemory(op.memoryIndex)
            val memDesc = if (fixed) {
                pushMemoryData(op.memoryIndex)
                "[B"
            } else {
                pushMemory(op.memoryIndex)
                AotNames.LINEAR_MEMORY_DESC
            }
            if (op.offset == 0L) {
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I$memDesc)$retDesc", false))
            } else {
                pushInt(insns, op.offset.toInt())
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I${memDesc}I)$retDesc", false))
            }
        }

        private fun emitStore(op: WasmOp.Store) {
            val baseName = when (op.kind) {
                StoreKind.I32 -> "storeI32"
                StoreKind.I64 -> "storeI64"
                StoreKind.F32 -> "storeF32"
                StoreKind.F64 -> "storeF64"
                StoreKind.I32_8 -> "storeI32_8"
                StoreKind.I32_16 -> "storeI32_16"
                StoreKind.I64_8 -> "storeI64_8"
                StoreKind.I64_16 -> "storeI64_16"
                StoreKind.I64_32 -> "storeI64_32"
            }
            val valDesc = AotNames.jvmDesc(op.kind.valueType)
            val hoisted = hoistedMemories[op.memoryIndex]
            if (hoisted != null) {
                insns.add(VarInsnNode(Opcodes.ALOAD, hoisted.dataSlot))
                if (hoisted.lengthSlot < 0) {
                    if (op.offset == 0L) {
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I$valDesc[B)V", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I$valDesc[BI)V", false))
                    }
                } else {
                    val boundedName = "${baseName}Bounded"
                    if (op.offset == 0L) {
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, boundedName, "(I$valDesc[BI)V", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, boundedName, "(I$valDesc[BII)V", false))
                    }
                }
                return
            }
            val fixed = ctx.isFixedSizeMemory(op.memoryIndex)
            val memDesc = if (fixed) {
                pushMemoryData(op.memoryIndex)
                "[B"
            } else {
                pushMemory(op.memoryIndex)
                AotNames.LINEAR_MEMORY_DESC
            }
            if (op.offset == 0L) {
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I$valDesc$memDesc)V", false))
            } else {
                pushInt(insns, op.offset.toInt())
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.OPS_INTERNAL, baseName, "(I$valDesc${memDesc}I)V", false))
            }
        }

        private fun emitUnary(op: UnaryOp) {
            when (op) {
                UnaryOp.I32_EQZ -> emitZeroCmp(Opcodes.IFEQ)
                UnaryOp.I64_EQZ -> {
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(InsnNode(Opcodes.LCMP))
                    emitZeroCmp(Opcodes.IFEQ)
                }
                UnaryOp.I32_CLZ -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "numberOfLeadingZeros", "(I)I", false))
                UnaryOp.I32_CTZ -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "numberOfTrailingZeros", "(I)I", false))
                UnaryOp.I32_POPCNT -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "bitCount", "(I)I", false))
                UnaryOp.I64_CLZ -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "numberOfLeadingZeros", "(J)I", false))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.I64_CTZ -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "numberOfTrailingZeros", "(J)I", false))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.I64_POPCNT -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "bitCount", "(J)I", false))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.F32_ABS -> numericsCall("f32Abs", "(F)F")
                UnaryOp.F32_NEG -> numericsCall("f32Neg", "(F)F")
                UnaryOp.F32_CEIL -> numericsCall("f32Ceil", "(F)F")
                UnaryOp.F32_FLOOR -> numericsCall("f32Floor", "(F)F")
                UnaryOp.F32_TRUNC -> numericsCall("f32Trunc", "(F)F")
                UnaryOp.F32_NEAREST -> numericsCall("f32Nearest", "(F)F")
                UnaryOp.F32_SQRT -> numericsCall("f32Sqrt", "(F)F")
                UnaryOp.F64_ABS -> numericsCall("f64Abs", "(D)D")
                UnaryOp.F64_NEG -> numericsCall("f64Neg", "(D)D")
                UnaryOp.F64_CEIL -> numericsCall("f64Ceil", "(D)D")
                UnaryOp.F64_FLOOR -> numericsCall("f64Floor", "(D)D")
                UnaryOp.F64_TRUNC -> numericsCall("f64Trunc", "(D)D")
                UnaryOp.F64_NEAREST -> numericsCall("f64Nearest", "(D)D")
                UnaryOp.F64_SQRT -> numericsCall("f64Sqrt", "(D)D")
                UnaryOp.I32_WRAP_I64 -> insns.add(InsnNode(Opcodes.L2I))
                UnaryOp.I32_TRUNC_F32_S -> numericsCall("i32TruncF32S", "(F)I")
                UnaryOp.I32_TRUNC_F32_U -> numericsCall("i32TruncF32U", "(F)I")
                UnaryOp.I32_TRUNC_F64_S -> numericsCall("i32TruncF64S", "(D)I")
                UnaryOp.I32_TRUNC_F64_U -> numericsCall("i32TruncF64U", "(D)I")
                UnaryOp.I64_EXTEND_I32_S -> insns.add(InsnNode(Opcodes.I2L))
                UnaryOp.I64_EXTEND_I32_U -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    insns.add(LdcInsnNode(0xFFFF_FFFFL))
                    insns.add(InsnNode(Opcodes.LAND))
                }
                UnaryOp.I64_TRUNC_F32_S -> numericsCall("i64TruncF32S", "(F)J")
                UnaryOp.I64_TRUNC_F32_U -> numericsCall("i64TruncF32U", "(F)J")
                UnaryOp.I64_TRUNC_F64_S -> numericsCall("i64TruncF64S", "(D)J")
                UnaryOp.I64_TRUNC_F64_U -> numericsCall("i64TruncF64U", "(D)J")
                UnaryOp.F32_CONVERT_I32_S -> insns.add(InsnNode(Opcodes.I2F))
                UnaryOp.F32_CONVERT_I32_U -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    insns.add(LdcInsnNode(0xFFFF_FFFFL))
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(InsnNode(Opcodes.L2F))
                }
                UnaryOp.F32_CONVERT_I64_S -> insns.add(InsnNode(Opcodes.L2F))
                UnaryOp.F32_CONVERT_I64_U -> numericsCall("f32ConvertI64U", "(J)F")
                UnaryOp.F32_DEMOTE_F64 -> insns.add(InsnNode(Opcodes.D2F))
                UnaryOp.F64_CONVERT_I32_S -> insns.add(InsnNode(Opcodes.I2D))
                UnaryOp.F64_CONVERT_I32_U -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    insns.add(LdcInsnNode(0xFFFF_FFFFL))
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(InsnNode(Opcodes.L2D))
                }
                UnaryOp.F64_CONVERT_I64_S -> insns.add(InsnNode(Opcodes.L2D))
                UnaryOp.F64_CONVERT_I64_U -> numericsCall("f64ConvertI64U", "(J)D")
                UnaryOp.F64_PROMOTE_F32 -> insns.add(InsnNode(Opcodes.F2D))
                UnaryOp.I32_REINTERPRET_F32 -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false))
                UnaryOp.I64_REINTERPRET_F64 -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false))
                UnaryOp.F32_REINTERPRET_I32 -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false))
                UnaryOp.F64_REINTERPRET_I64 -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false))
                UnaryOp.I32_EXTEND_8_S -> insns.add(InsnNode(Opcodes.I2B))
                UnaryOp.I32_EXTEND_16_S -> insns.add(InsnNode(Opcodes.I2S))
                UnaryOp.I64_EXTEND_8_S -> {
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2B))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.I64_EXTEND_16_S -> {
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2S))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.I64_EXTEND_32_S -> {
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2L))
                }
                UnaryOp.I32_TRUNC_SAT_F32_S -> numericsCall("i32TruncSatF32S", "(F)I")
                UnaryOp.I32_TRUNC_SAT_F32_U -> numericsCall("i32TruncSatF32U", "(F)I")
                UnaryOp.I32_TRUNC_SAT_F64_S -> numericsCall("i32TruncSatF64S", "(D)I")
                UnaryOp.I32_TRUNC_SAT_F64_U -> numericsCall("i32TruncSatF64U", "(D)I")
                UnaryOp.I64_TRUNC_SAT_F32_S -> numericsCall("i64TruncSatF32S", "(F)J")
                UnaryOp.I64_TRUNC_SAT_F32_U -> numericsCall("i64TruncSatF32U", "(F)J")
                UnaryOp.I64_TRUNC_SAT_F64_S -> numericsCall("i64TruncSatF64S", "(D)J")
                UnaryOp.I64_TRUNC_SAT_F64_U -> numericsCall("i64TruncSatF64U", "(D)J")
            }
        }

        private fun emitBinary(op: BinaryOp) {
            when (op) {
                BinaryOp.I32_EQ -> emitZeroCmp(Opcodes.IF_ICMPEQ)
                BinaryOp.I32_NE -> emitZeroCmp(Opcodes.IF_ICMPNE)
                BinaryOp.I32_LT_S -> emitZeroCmp(Opcodes.IF_ICMPLT)
                BinaryOp.I32_GT_S -> emitZeroCmp(Opcodes.IF_ICMPGT)
                BinaryOp.I32_LE_S -> emitZeroCmp(Opcodes.IF_ICMPLE)
                BinaryOp.I32_GE_S -> emitZeroCmp(Opcodes.IF_ICMPGE)
                BinaryOp.I32_LT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    emitZeroCmp(Opcodes.IFLT)
                }
                BinaryOp.I32_GT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    emitZeroCmp(Opcodes.IFGT)
                }
                BinaryOp.I32_LE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    emitZeroCmp(Opcodes.IFLE)
                }
                BinaryOp.I32_GE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    emitZeroCmp(Opcodes.IFGE)
                }

                BinaryOp.I64_EQ -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFEQ) }
                BinaryOp.I64_NE -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFNE) }
                BinaryOp.I64_LT_S -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFLT) }
                BinaryOp.I64_GT_S -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFGT) }
                BinaryOp.I64_LE_S -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFLE) }
                BinaryOp.I64_GE_S -> { insns.add(InsnNode(Opcodes.LCMP)); emitZeroCmp(Opcodes.IFGE) }
                BinaryOp.I64_LT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    emitZeroCmp(Opcodes.IFLT)
                }
                BinaryOp.I64_GT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    emitZeroCmp(Opcodes.IFGT)
                }
                BinaryOp.I64_LE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    emitZeroCmp(Opcodes.IFLE)
                }
                BinaryOp.I64_GE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    emitZeroCmp(Opcodes.IFGE)
                }

                BinaryOp.F32_EQ -> { insns.add(InsnNode(Opcodes.FCMPL)); emitZeroCmp(Opcodes.IFEQ) }
                BinaryOp.F32_NE -> { insns.add(InsnNode(Opcodes.FCMPL)); emitZeroCmp(Opcodes.IFNE) }
                BinaryOp.F32_LT -> { insns.add(InsnNode(Opcodes.FCMPG)); emitZeroCmp(Opcodes.IFLT) }
                BinaryOp.F32_LE -> { insns.add(InsnNode(Opcodes.FCMPG)); emitZeroCmp(Opcodes.IFLE) }
                BinaryOp.F32_GT -> { insns.add(InsnNode(Opcodes.FCMPL)); emitZeroCmp(Opcodes.IFGT) }
                BinaryOp.F32_GE -> { insns.add(InsnNode(Opcodes.FCMPL)); emitZeroCmp(Opcodes.IFGE) }

                BinaryOp.F64_EQ -> { insns.add(InsnNode(Opcodes.DCMPL)); emitZeroCmp(Opcodes.IFEQ) }
                BinaryOp.F64_NE -> { insns.add(InsnNode(Opcodes.DCMPL)); emitZeroCmp(Opcodes.IFNE) }
                BinaryOp.F64_LT -> { insns.add(InsnNode(Opcodes.DCMPG)); emitZeroCmp(Opcodes.IFLT) }
                BinaryOp.F64_LE -> { insns.add(InsnNode(Opcodes.DCMPG)); emitZeroCmp(Opcodes.IFLE) }
                BinaryOp.F64_GT -> { insns.add(InsnNode(Opcodes.DCMPL)); emitZeroCmp(Opcodes.IFGT) }
                BinaryOp.F64_GE -> { insns.add(InsnNode(Opcodes.DCMPL)); emitZeroCmp(Opcodes.IFGE) }

                BinaryOp.I32_ADD -> insns.add(InsnNode(Opcodes.IADD))
                BinaryOp.I32_SUB -> insns.add(InsnNode(Opcodes.ISUB))
                BinaryOp.I32_MUL -> insns.add(InsnNode(Opcodes.IMUL))
                BinaryOp.I32_DIV_S -> numericsCall("i32DivS", "(II)I")
                BinaryOp.I32_DIV_U -> numericsCall("i32DivU", "(II)I")
                BinaryOp.I32_REM_S -> numericsCall("i32RemS", "(II)I")
                BinaryOp.I32_REM_U -> numericsCall("i32RemU", "(II)I")
                BinaryOp.I32_AND -> insns.add(InsnNode(Opcodes.IAND))
                BinaryOp.I32_OR -> insns.add(InsnNode(Opcodes.IOR))
                BinaryOp.I32_XOR -> insns.add(InsnNode(Opcodes.IXOR))
                BinaryOp.I32_SHL -> insns.add(InsnNode(Opcodes.ISHL))
                BinaryOp.I32_SHR_S -> insns.add(InsnNode(Opcodes.ISHR))
                BinaryOp.I32_SHR_U -> insns.add(InsnNode(Opcodes.IUSHR))
                BinaryOp.I32_ROTL -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "rotateLeft", "(II)I", false))
                BinaryOp.I32_ROTR -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "rotateRight", "(II)I", false))

                BinaryOp.I64_ADD -> insns.add(InsnNode(Opcodes.LADD))
                BinaryOp.I64_SUB -> insns.add(InsnNode(Opcodes.LSUB))
                BinaryOp.I64_MUL -> insns.add(InsnNode(Opcodes.LMUL))
                BinaryOp.I64_DIV_S -> numericsCall("i64DivS", "(JJ)J")
                BinaryOp.I64_DIV_U -> numericsCall("i64DivU", "(JJ)J")
                BinaryOp.I64_REM_S -> numericsCall("i64RemS", "(JJ)J")
                BinaryOp.I64_REM_U -> numericsCall("i64RemU", "(JJ)J")
                BinaryOp.I64_AND -> insns.add(InsnNode(Opcodes.LAND))
                BinaryOp.I64_OR -> insns.add(InsnNode(Opcodes.LOR))
                BinaryOp.I64_XOR -> insns.add(InsnNode(Opcodes.LXOR))
                BinaryOp.I64_SHL -> { insns.add(InsnNode(Opcodes.L2I)); insns.add(InsnNode(Opcodes.LSHL)) }
                BinaryOp.I64_SHR_S -> { insns.add(InsnNode(Opcodes.L2I)); insns.add(InsnNode(Opcodes.LSHR)) }
                BinaryOp.I64_SHR_U -> { insns.add(InsnNode(Opcodes.L2I)); insns.add(InsnNode(Opcodes.LUSHR)) }
                BinaryOp.I64_ROTL -> {
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "rotateLeft", "(JI)J", false))
                }
                BinaryOp.I64_ROTR -> {
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "rotateRight", "(JI)J", false))
                }

                BinaryOp.F32_ADD -> insns.add(InsnNode(Opcodes.FADD))
                BinaryOp.F32_SUB -> insns.add(InsnNode(Opcodes.FSUB))
                BinaryOp.F32_MUL -> insns.add(InsnNode(Opcodes.FMUL))
                BinaryOp.F32_DIV -> insns.add(InsnNode(Opcodes.FDIV))
                BinaryOp.F32_MIN -> numericsCall("f32Min", "(FF)F")
                BinaryOp.F32_MAX -> numericsCall("f32Max", "(FF)F")
                BinaryOp.F32_COPYSIGN -> numericsCall("f32Copysign", "(FF)F")

                BinaryOp.F64_ADD -> insns.add(InsnNode(Opcodes.DADD))
                BinaryOp.F64_SUB -> insns.add(InsnNode(Opcodes.DSUB))
                BinaryOp.F64_MUL -> insns.add(InsnNode(Opcodes.DMUL))
                BinaryOp.F64_DIV -> insns.add(InsnNode(Opcodes.DDIV))
                BinaryOp.F64_MIN -> numericsCall("f64Min", "(DD)D")
                BinaryOp.F64_MAX -> numericsCall("f64Max", "(DD)D")
                BinaryOp.F64_COPYSIGN -> numericsCall("f64Copysign", "(DD)D")
            }
        }

        private fun emitBrIf(insn: IrTypedInsn, condTrueJump: Int) {
            val op = insn.op as WasmOp.BrIf
            val stackAfterCond = insn.stackAfter
            val target = op.target
            val internalState = blockMap[target.targetBlockId]
            val unwindH = if (internalState != null) target.unwindHeight else helperEntryHeight
            val excess = stackAfterCond.size - target.labelTypes.size - unwindH
            if (internalState != null && internalState.blockId != 0 && excess == 0) {
                val dst = if (internalState.kind == IrBlockKind.LOOP) {
                    internalState.entryLabel
                } else {
                    internalState.endReachable = true
                    internalState.endLabel
                }
                insns.add(JumpInsnNode(condTrueJump, dst))
            } else {
                val skipLabel = LabelNode()
                insns.add(JumpInsnNode(negateJump(condTrueJump), skipLabel))
                emitBranchFromStack(target.targetBlockId, target.labelTypes, target.unwindHeight, stackAfterCond)
                insns.add(skipLabel)
            }
        }

        private fun isFusibleCondition(op: WasmOp): Boolean = when (op) {
            is WasmOp.RefIsNull -> true
            is WasmOp.Unary -> op.op == UnaryOp.I32_EQZ || op.op == UnaryOp.I64_EQZ
            is WasmOp.Binary -> when (op.op) {
                BinaryOp.I32_EQ, BinaryOp.I32_NE, BinaryOp.I32_LT_S, BinaryOp.I32_GT_S, BinaryOp.I32_LE_S, BinaryOp.I32_GE_S,
                BinaryOp.I32_LT_U, BinaryOp.I32_GT_U, BinaryOp.I32_LE_U, BinaryOp.I32_GE_U,
                BinaryOp.I64_EQ, BinaryOp.I64_NE, BinaryOp.I64_LT_S, BinaryOp.I64_GT_S, BinaryOp.I64_LE_S, BinaryOp.I64_GE_S,
                BinaryOp.I64_LT_U, BinaryOp.I64_GT_U, BinaryOp.I64_LE_U, BinaryOp.I64_GE_U,
                BinaryOp.F32_EQ, BinaryOp.F32_NE, BinaryOp.F32_LT, BinaryOp.F32_LE, BinaryOp.F32_GT, BinaryOp.F32_GE,
                BinaryOp.F64_EQ, BinaryOp.F64_NE, BinaryOp.F64_LT, BinaryOp.F64_LE, BinaryOp.F64_GT, BinaryOp.F64_GE -> true
                else -> false
            }
            else -> false
        }

        private fun emitConditionSetupAndTrueJump(op: WasmOp): Int = when (op) {
            is WasmOp.RefIsNull -> Opcodes.IFNULL
            is WasmOp.Unary -> when (op.op) {
                UnaryOp.I32_EQZ -> Opcodes.IFEQ
                UnaryOp.I64_EQZ -> {
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(InsnNode(Opcodes.LCMP))
                    Opcodes.IFEQ
                }
                else -> error("Not a fusible unary condition: ${op.op}")
            }
            is WasmOp.Binary -> when (op.op) {
                BinaryOp.I32_EQ -> Opcodes.IF_ICMPEQ
                BinaryOp.I32_NE -> Opcodes.IF_ICMPNE
                BinaryOp.I32_LT_S -> Opcodes.IF_ICMPLT
                BinaryOp.I32_GT_S -> Opcodes.IF_ICMPGT
                BinaryOp.I32_LE_S -> Opcodes.IF_ICMPLE
                BinaryOp.I32_GE_S -> Opcodes.IF_ICMPGE
                BinaryOp.I32_LT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    Opcodes.IFLT
                }
                BinaryOp.I32_GT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    Opcodes.IFGT
                }
                BinaryOp.I32_LE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    Opcodes.IFLE
                }
                BinaryOp.I32_GE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Integer", "compareUnsigned", "(II)I", false))
                    Opcodes.IFGE
                }
                BinaryOp.I64_EQ -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFEQ }
                BinaryOp.I64_NE -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFNE }
                BinaryOp.I64_LT_S -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFLT }
                BinaryOp.I64_GT_S -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFGT }
                BinaryOp.I64_LE_S -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFLE }
                BinaryOp.I64_GE_S -> { insns.add(InsnNode(Opcodes.LCMP)); Opcodes.IFGE }
                BinaryOp.I64_LT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    Opcodes.IFLT
                }
                BinaryOp.I64_GT_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    Opcodes.IFGT
                }
                BinaryOp.I64_LE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    Opcodes.IFLE
                }
                BinaryOp.I64_GE_U -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Long", "compareUnsigned", "(JJ)I", false))
                    Opcodes.IFGE
                }
                BinaryOp.F32_EQ -> { insns.add(InsnNode(Opcodes.FCMPL)); Opcodes.IFEQ }
                BinaryOp.F32_NE -> { insns.add(InsnNode(Opcodes.FCMPL)); Opcodes.IFNE }
                BinaryOp.F32_LT -> { insns.add(InsnNode(Opcodes.FCMPG)); Opcodes.IFLT }
                BinaryOp.F32_LE -> { insns.add(InsnNode(Opcodes.FCMPG)); Opcodes.IFLE }
                BinaryOp.F32_GT -> { insns.add(InsnNode(Opcodes.FCMPL)); Opcodes.IFGT }
                BinaryOp.F32_GE -> { insns.add(InsnNode(Opcodes.FCMPL)); Opcodes.IFGE }
                BinaryOp.F64_EQ -> { insns.add(InsnNode(Opcodes.DCMPL)); Opcodes.IFEQ }
                BinaryOp.F64_NE -> { insns.add(InsnNode(Opcodes.DCMPL)); Opcodes.IFNE }
                BinaryOp.F64_LT -> { insns.add(InsnNode(Opcodes.DCMPG)); Opcodes.IFLT }
                BinaryOp.F64_LE -> { insns.add(InsnNode(Opcodes.DCMPG)); Opcodes.IFLE }
                BinaryOp.F64_GT -> { insns.add(InsnNode(Opcodes.DCMPL)); Opcodes.IFGT }
                BinaryOp.F64_GE -> { insns.add(InsnNode(Opcodes.DCMPL)); Opcodes.IFGE }
                else -> error("Not a fusible binary condition: ${op.op}")
            }
            else -> error("Not a fusible condition: $op")
        }

        private fun negateJump(jumpOpcode: Int): Int = when (jumpOpcode) {
            Opcodes.IFEQ -> Opcodes.IFNE
            Opcodes.IFNE -> Opcodes.IFEQ
            Opcodes.IFLT -> Opcodes.IFGE
            Opcodes.IFGE -> Opcodes.IFLT
            Opcodes.IFGT -> Opcodes.IFLE
            Opcodes.IFLE -> Opcodes.IFGT
            Opcodes.IF_ICMPEQ -> Opcodes.IF_ICMPNE
            Opcodes.IF_ICMPNE -> Opcodes.IF_ICMPEQ
            Opcodes.IF_ICMPLT -> Opcodes.IF_ICMPGE
            Opcodes.IF_ICMPGE -> Opcodes.IF_ICMPLT
            Opcodes.IF_ICMPGT -> Opcodes.IF_ICMPLE
            Opcodes.IF_ICMPLE -> Opcodes.IF_ICMPGT
            Opcodes.IFNULL -> Opcodes.IFNONNULL
            Opcodes.IFNONNULL -> Opcodes.IFNULL
            else -> error("Unsupported jump opcode for negation: $jumpOpcode")
        }

        private fun emitZeroCmp(jumpOpcode: Int) {
            val trueLbl = LabelNode()
            val endLbl = LabelNode()
            insns.add(JumpInsnNode(jumpOpcode, trueLbl))
            insns.add(InsnNode(Opcodes.ICONST_0))
            insns.add(JumpInsnNode(Opcodes.GOTO, endLbl))
            insns.add(trueLbl)
            insns.add(InsnNode(Opcodes.ICONST_1))
            insns.add(endLbl)
        }

        private fun numericsCall(name: String, desc: String) {
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.NUMERICS_INTERNAL, name, desc, false))
        }

        // ---------------------------------------------------------------- SIMD128 emission

        private fun emitSimdLoad(op: WasmOp.SimdLoad) {
            when (op.kind) {
                SimdLoadKind.V128 -> withScratchScope {
                    val eaSlot = allocSingleScratch(IrValType.I32)
                    val hoisted = hoistedMemories[op.memoryIndex]
                    val dataSlot: Int
                    if (hoisted != null) {
                        dataSlot = hoisted.dataSlot
                        if (hoisted.lengthSlot < 0) {
                            insns.add(VarInsnNode(Opcodes.ALOAD, dataSlot))
                            if (op.offset == 0L) {
                                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I[B)I", false))
                            } else {
                                pushInt(insns, op.offset.toInt())
                                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I[BI)I", false))
                            }
                        } else {
                            if (op.offset == 0L) {
                                insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128BoundsBounded", "(II)I", false))
                            } else {
                                pushInt(insns, op.offset.toInt())
                                insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128BoundsBounded", "(III)I", false))
                            }
                        }
                        insns.add(VarInsnNode(Opcodes.ISTORE, eaSlot))
                    } else if (ctx.isFixedSizeMemory(op.memoryIndex)) {
                        dataSlot = allocSingleScratch(IrValType.EXTERNREF)
                        pushMemoryData(op.memoryIndex)
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(VarInsnNode(Opcodes.ASTORE, dataSlot))
                        if (op.offset == 0L) {
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I[B)I", false))
                        } else {
                            pushInt(insns, op.offset.toInt())
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I[BI)I", false))
                        }
                        insns.add(VarInsnNode(Opcodes.ISTORE, eaSlot))
                    } else {
                        val memSlot = allocSingleScratch(IrValType.EXTERNREF)
                        dataSlot = allocSingleScratch(IrValType.EXTERNREF)
                        pushMemory(op.memoryIndex)
                        insns.add(InsnNode(Opcodes.DUP))
                        insns.add(VarInsnNode(Opcodes.ASTORE, memSlot))
                        if (op.offset == 0L) {
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I${AotNames.LINEAR_MEMORY_DESC})I", false))
                        } else {
                            pushInt(insns, op.offset.toInt())
                            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "checkV128Bounds", "(I${AotNames.LINEAR_MEMORY_DESC}I)I", false))
                        }
                        insns.add(VarInsnNode(Opcodes.ISTORE, eaSlot))
                        insns.add(VarInsnNode(Opcodes.ALOAD, memSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKEVIRTUAL, AotNames.LINEAR_MEMORY_INTERNAL, "backingArray", "()[B", false))
                        insns.add(VarInsnNode(Opcodes.ASTORE, dataSlot))
                    }
                    insns.add(VarInsnNode(Opcodes.ALOAD, dataSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, eaSlot))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.LINEAR_MEMORY_INTERNAL, "readI64Verified", "([BI)J", false))
                    insns.add(VarInsnNode(Opcodes.ALOAD, dataSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, eaSlot))
                    pushInt(insns, 8)
                    insns.add(InsnNode(Opcodes.IADD))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.LINEAR_MEMORY_INTERNAL, "readI64Verified", "([BI)J", false))
                }
                SimdLoadKind.I8X8_S -> emitSimdWidenLoad(op, "extendI8x4ToI16x4S")
                SimdLoadKind.I8X8_U -> emitSimdWidenLoad(op, "extendI8x4ToI16x4U")
                SimdLoadKind.I16X4_S -> emitSimdWidenLoad(op, "extendI16x2ToI32x2S")
                SimdLoadKind.I16X4_U -> emitSimdWidenLoad(op, "extendI16x2ToI32x2U")
                SimdLoadKind.I32X2_S -> withScratchScope {
                    val rawSlot = allocSingleScratch(IrValType.I64)
                    emitLoad(WasmOp.Load(LoadKind.I64, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.DUP2))
                    insns.add(VarInsnNode(Opcodes.LSTORE, rawSlot))
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2L))
                    insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
                    pushInt(insns, 32)
                    insns.add(InsnNode(Opcodes.LSHR))
                }
                SimdLoadKind.I32X2_U -> withScratchScope {
                    val rawSlot = allocSingleScratch(IrValType.I64)
                    emitLoad(WasmOp.Load(LoadKind.I64, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.DUP2))
                    insns.add(VarInsnNode(Opcodes.LSTORE, rawSlot))
                    pushLong(insns, 0xFFFF_FFFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
                    pushInt(insns, 32)
                    insns.add(InsnNode(Opcodes.LUSHR))
                }
                SimdLoadKind.I8_SPLAT -> {
                    emitLoad(WasmOp.Load(LoadKind.I32_8U, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0x0101_0101_0101_0101L)
                    insns.add(InsnNode(Opcodes.LMUL))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdLoadKind.I16_SPLAT -> {
                    emitLoad(WasmOp.Load(LoadKind.I32_16U, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0x0001_0001_0001_0001L)
                    insns.add(InsnNode(Opcodes.LMUL))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdLoadKind.I32_SPLAT -> {
                    emitLoad(WasmOp.Load(LoadKind.I32, op.memoryIndex, op.align, op.offset))
                    emitSimdSplat(SimdSplatKind.I32X4)
                }
                SimdLoadKind.I64_SPLAT -> {
                    emitLoad(WasmOp.Load(LoadKind.I64, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdLoadKind.I32_ZERO -> {
                    emitLoad(WasmOp.Load(LoadKind.I64_32U, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                }
                SimdLoadKind.I64_ZERO -> {
                    emitLoad(WasmOp.Load(LoadKind.I64, op.memoryIndex, op.align, op.offset))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                }
            }
        }

        private fun emitSimdWidenLoad(op: WasmOp.SimdLoad, helperName: String) = withScratchScope {
            val rawSlot = allocSingleScratch(IrValType.I64)
            emitLoad(WasmOp.Load(LoadKind.I64, op.memoryIndex, op.align, op.offset))
            insns.add(InsnNode(Opcodes.DUP2))
            insns.add(VarInsnNode(Opcodes.LSTORE, rawSlot))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, helperName, "(I)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
            pushInt(insns, 32)
            insns.add(InsnNode(Opcodes.LUSHR))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, helperName, "(I)J", false))
        }

        private fun emitSimdStore(op: WasmOp.SimdStore) {
            val hoisted = hoistedMemories[op.memoryIndex]
            if (hoisted != null) {
                insns.add(VarInsnNode(Opcodes.ALOAD, hoisted.dataSlot))
                if (hoisted.lengthSlot < 0) {
                    if (op.offset == 0L) {
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128", "(IJJ[B)V", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128", "(IJJ[BI)V", false))
                    }
                } else {
                    if (op.offset == 0L) {
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128Bounded", "(IJJ[BI)V", false))
                    } else {
                        pushInt(insns, op.offset.toInt())
                        insns.add(VarInsnNode(Opcodes.ILOAD, hoisted.lengthSlot))
                        insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128Bounded", "(IJJ[BII)V", false))
                    }
                }
                return
            }
            val fixed = ctx.isFixedSizeMemory(op.memoryIndex)
            val memDesc = if (fixed) {
                pushMemoryData(op.memoryIndex)
                "[B"
            } else {
                pushMemory(op.memoryIndex)
                AotNames.LINEAR_MEMORY_DESC
            }
            if (op.offset == 0L) {
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128", "(IJJ$memDesc)V", false))
            } else {
                pushInt(insns, op.offset.toInt())
                insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_MEM_OPS_INTERNAL, "storeV128", "(IJJ${memDesc}I)V", false))
            }
        }

        private fun emitSimdLoadLane(op: WasmOp.SimdLoadLane) = withScratchScope {
            val vecSlot = allocSingleScratch(IrValType.V128)
            AotNames.emitStoreLocal(insns, IrValType.V128, vecSlot)
            val (loadKind, replaceKind) = when (op.kind) {
                SimdLaneMemKind.LANE_8 -> LoadKind.I32_8U to SimdReplaceKind.I8X16
                SimdLaneMemKind.LANE_16 -> LoadKind.I32_16U to SimdReplaceKind.I16X8
                SimdLaneMemKind.LANE_32 -> LoadKind.I32 to SimdReplaceKind.I32X4
                SimdLaneMemKind.LANE_64 -> LoadKind.I64 to SimdReplaceKind.I64X2
            }
            emitLoad(WasmOp.Load(loadKind, op.memoryIndex, op.align, op.offset))
            val laneSlot = allocSingleScratch(loadKind.resultType)
            AotNames.emitStoreLocal(insns, loadKind.resultType, laneSlot)
            AotNames.emitLoadLocal(insns, IrValType.V128, vecSlot)
            AotNames.emitLoadLocal(insns, loadKind.resultType, laneSlot)
            emitSimdReplaceLane(replaceKind, op.lane)
        }

        private fun emitSimdStoreLane(op: WasmOp.SimdStoreLane) {
            val (extractKind, storeKind) = when (op.kind) {
                SimdLaneMemKind.LANE_8 -> SimdExtractKind.I8X16_U to StoreKind.I32_8
                SimdLaneMemKind.LANE_16 -> SimdExtractKind.I16X8_U to StoreKind.I32_16
                SimdLaneMemKind.LANE_32 -> SimdExtractKind.I32X4 to StoreKind.I32
                SimdLaneMemKind.LANE_64 -> SimdExtractKind.I64X2 to StoreKind.I64
            }
            emitSimdExtractLane(extractKind, op.lane)
            emitStore(WasmOp.Store(storeKind, op.memoryIndex, op.align, op.offset))
        }

        private fun emitSimdSplat(kind: SimdSplatKind) {
            when (kind) {
                SimdSplatKind.I8X16 -> {
                    pushInt(insns, 0xFF)
                    insns.add(InsnNode(Opcodes.IAND))
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0x0101_0101_0101_0101L)
                    insns.add(InsnNode(Opcodes.LMUL))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdSplatKind.I16X8 -> {
                    pushInt(insns, 0xFFFF)
                    insns.add(InsnNode(Opcodes.IAND))
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0x0001_0001_0001_0001L)
                    insns.add(InsnNode(Opcodes.LMUL))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdSplatKind.I32X4 -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0xFFFF_FFFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(InsnNode(Opcodes.DUP2))
                    pushInt(insns, 32)
                    insns.add(InsnNode(Opcodes.LSHL))
                    insns.add(InsnNode(Opcodes.LOR))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
                SimdSplatKind.I64X2 -> insns.add(InsnNode(Opcodes.DUP2))
                SimdSplatKind.F32X4 -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false))
                    emitSimdSplat(SimdSplatKind.I32X4)
                }
                SimdSplatKind.F64X2 -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false))
                    insns.add(InsnNode(Opcodes.DUP2))
                }
            }
        }

        private fun emitSimdExtractLane(kind: SimdExtractKind, lane: Int) {
            val halfLanes = kind.laneCount / 2
            val isHi = lane >= halfLanes
            val subLane = if (isHi) lane - halfLanes else lane
            if (isHi) {
                insns.add(InsnNode(Opcodes.DUP2_X2))
                insns.add(InsnNode(Opcodes.POP2))
                insns.add(InsnNode(Opcodes.POP2))
            } else {
                insns.add(InsnNode(Opcodes.POP2))
            }
            when (kind) {
                SimdExtractKind.I8X16_S -> {
                    if (subLane > 0) {
                        pushInt(insns, subLane * 8)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2B))
                }
                SimdExtractKind.I8X16_U -> {
                    if (subLane > 0) {
                        pushInt(insns, subLane * 8)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                    pushInt(insns, 0xFF)
                    insns.add(InsnNode(Opcodes.IAND))
                }
                SimdExtractKind.I16X8_S -> {
                    if (subLane > 0) {
                        pushInt(insns, subLane * 16)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.I2S))
                }
                SimdExtractKind.I16X8_U -> {
                    if (subLane > 0) {
                        pushInt(insns, subLane * 16)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                    pushInt(insns, 0xFFFF)
                    insns.add(InsnNode(Opcodes.IAND))
                }
                SimdExtractKind.I32X4 -> {
                    if (subLane > 0) {
                        pushInt(insns, 32)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                }
                SimdExtractKind.I64X2 -> {}
                SimdExtractKind.F32X4 -> {
                    if (subLane > 0) {
                        pushInt(insns, 32)
                        insns.add(InsnNode(Opcodes.LUSHR))
                    }
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false))
                }
                SimdExtractKind.F64X2 -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false))
                }
            }
        }

        private fun emitSimdReplaceLane(kind: SimdReplaceKind, lane: Int) = withScratchScope {
            when (kind) {
                SimdReplaceKind.I8X16 -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0xFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                }
                SimdReplaceKind.I16X8 -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0xFFFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                }
                SimdReplaceKind.I32X4 -> {
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0xFFFF_FFFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                }
                SimdReplaceKind.F32X4 -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false))
                    insns.add(InsnNode(Opcodes.I2L))
                    pushLong(insns, 0xFFFF_FFFFL)
                    insns.add(InsnNode(Opcodes.LAND))
                }
                SimdReplaceKind.I64X2 -> {}
                SimdReplaceKind.F64X2 -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false))
                }
            }
            val valSlot = allocSingleScratch(IrValType.I64)
            insns.add(VarInsnNode(Opcodes.LSTORE, valSlot))

            if (kind == SimdReplaceKind.I64X2 || kind == SimdReplaceKind.F64X2) {
                if (lane == 0) {
                    val hiSlot = allocSingleScratch(IrValType.I64)
                    insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
                    insns.add(InsnNode(Opcodes.POP2))
                    insns.add(VarInsnNode(Opcodes.LLOAD, valSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                } else {
                    insns.add(InsnNode(Opcodes.POP2))
                    insns.add(VarInsnNode(Opcodes.LLOAD, valSlot))
                }
                return@withScratchScope
            }

            val halfLanes = kind.laneCount / 2
            val bitWidth = 64 / halfLanes
            val laneMask = (1L shl bitWidth) - 1L
            val isHi = lane >= halfLanes
            val subLane = if (isHi) lane - halfLanes else lane
            val shift = subLane * bitWidth
            val clearMask = (laneMask shl shift).inv()

            if (!isHi) {
                val hiSlot = allocSingleScratch(IrValType.I64)
                insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
                pushLong(insns, clearMask)
                insns.add(InsnNode(Opcodes.LAND))
                insns.add(VarInsnNode(Opcodes.LLOAD, valSlot))
                if (shift > 0) {
                    pushInt(insns, shift)
                    insns.add(InsnNode(Opcodes.LSHL))
                }
                insns.add(InsnNode(Opcodes.LOR))
                insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
            } else {
                pushLong(insns, clearMask)
                insns.add(InsnNode(Opcodes.LAND))
                insns.add(VarInsnNode(Opcodes.LLOAD, valSlot))
                if (shift > 0) {
                    pushInt(insns, shift)
                    insns.add(InsnNode(Opcodes.LSHL))
                }
                insns.add(InsnNode(Opcodes.LOR))
            }
        }

        private fun emitSimdUnary(op: SimdUnaryOp) {
            when (op) {
                SimdUnaryOp.V128_NOT -> withScratchScope {
                    val hiSlot = allocSingleScratch(IrValType.I64)
                    pushLong(insns, -1L)
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
                    pushLong(insns, -1L)
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                }
                SimdUnaryOp.V128_ANY_TRUE -> {
                    insns.add(InsnNode(Opcodes.LOR))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                    insns.add(InsnNode(Opcodes.LCMP))
                    emitZeroCmp(Opcodes.IFNE)
                }
                SimdUnaryOp.I8X16_ABS -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Abs")
                SimdUnaryOp.I8X16_NEG -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Neg")
                SimdUnaryOp.I8X16_POPCNT -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Popcnt")
                SimdUnaryOp.I8X16_ALL_TRUE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i8x16AllTrue", "(JJ)I", false))
                SimdUnaryOp.I8X16_BITMASK -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i8x16Bitmask", "(JJ)I", false))

                SimdUnaryOp.I16X8_EXTADD_PAIRWISE_I8X16_S -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4ExtaddPairwiseI8x8S")
                SimdUnaryOp.I16X8_EXTADD_PAIRWISE_I8X16_U -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4ExtaddPairwiseI8x8U")
                SimdUnaryOp.I16X8_ABS -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Abs")
                SimdUnaryOp.I16X8_NEG -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Neg")
                SimdUnaryOp.I16X8_ALL_TRUE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i16x8AllTrue", "(JJ)I", false))
                SimdUnaryOp.I16X8_BITMASK -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i16x8Bitmask", "(JJ)I", false))
                SimdUnaryOp.I16X8_EXTEND_LOW_I8X16_S -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI8x4ToI16x4S")
                SimdUnaryOp.I16X8_EXTEND_HIGH_I8X16_S -> emitSimdWidenHalf(takeHigh = true, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI8x4ToI16x4S")
                SimdUnaryOp.I16X8_EXTEND_LOW_I8X16_U -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI8x4ToI16x4U")
                SimdUnaryOp.I16X8_EXTEND_HIGH_I8X16_U -> emitSimdWidenHalf(takeHigh = true, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI8x4ToI16x4U")

                SimdUnaryOp.I32X4_EXTADD_PAIRWISE_I16X8_S -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2ExtaddPairwiseI16x4S")
                SimdUnaryOp.I32X4_EXTADD_PAIRWISE_I16X8_U -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2ExtaddPairwiseI16x4U")
                SimdUnaryOp.I32X4_ABS -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Abs")
                SimdUnaryOp.I32X4_NEG -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Neg")
                SimdUnaryOp.I32X4_ALL_TRUE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i32x4AllTrue", "(JJ)I", false))
                SimdUnaryOp.I32X4_BITMASK -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i32x4Bitmask", "(JJ)I", false))
                SimdUnaryOp.I32X4_EXTEND_LOW_I16X8_S -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI16x2ToI32x2S")
                SimdUnaryOp.I32X4_EXTEND_HIGH_I16X8_S -> emitSimdWidenHalf(takeHigh = true, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI16x2ToI32x2S")
                SimdUnaryOp.I32X4_EXTEND_LOW_I16X8_U -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI16x2ToI32x2U")
                SimdUnaryOp.I32X4_EXTEND_HIGH_I16X8_U -> emitSimdWidenHalf(takeHigh = true, AotNames.SIMD_MEM_OPS_INTERNAL, "extendI16x2ToI32x2U")

                SimdUnaryOp.I64X2_ABS -> emitSimdUnaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64Abs")
                SimdUnaryOp.I64X2_NEG -> withScratchScope {
                    val hiSlot = allocSingleScratch(IrValType.I64)
                    insns.add(InsnNode(Opcodes.LNEG))
                    insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
                    insns.add(InsnNode(Opcodes.LNEG))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                }
                SimdUnaryOp.I64X2_ALL_TRUE -> insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, "i64x2AllTrue", "(JJ)I", false))
                SimdUnaryOp.I64X2_BITMASK -> withScratchScope {
                    val hiSlot = allocSingleScratch(IrValType.I64)
                    insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
                    pushInt(insns, 63)
                    insns.add(InsnNode(Opcodes.LUSHR))
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                    pushInt(insns, 63)
                    insns.add(InsnNode(Opcodes.LUSHR))
                    insns.add(InsnNode(Opcodes.L2I))
                    insns.add(InsnNode(Opcodes.ICONST_1))
                    insns.add(InsnNode(Opcodes.ISHL))
                    insns.add(InsnNode(Opcodes.IOR))
                }
                SimdUnaryOp.I64X2_EXTEND_LOW_I32X4_S -> emitSimdI64ExtendI32(takeHigh = false, signed = true)
                SimdUnaryOp.I64X2_EXTEND_HIGH_I32X4_S -> emitSimdI64ExtendI32(takeHigh = true, signed = true)
                SimdUnaryOp.I64X2_EXTEND_LOW_I32X4_U -> emitSimdI64ExtendI32(takeHigh = false, signed = false)
                SimdUnaryOp.I64X2_EXTEND_HIGH_I32X4_U -> emitSimdI64ExtendI32(takeHigh = true, signed = false)

                SimdUnaryOp.F32X4_CEIL -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Ceil")
                SimdUnaryOp.F32X4_FLOOR -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Floor")
                SimdUnaryOp.F32X4_TRUNC -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Trunc")
                SimdUnaryOp.F32X4_NEAREST -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Nearest")
                SimdUnaryOp.F32X4_ABS -> emitSimdMaskBothHalves(Opcodes.LAND, 0x7FFF_FFFF_7FFF_FFFFL)
                SimdUnaryOp.F32X4_NEG -> emitSimdMaskBothHalves(Opcodes.LXOR, 0x8000_0000_8000_0000UL.toLong())
                SimdUnaryOp.F32X4_SQRT -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Sqrt")

                SimdUnaryOp.F64X2_CEIL -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsCeil")
                SimdUnaryOp.F64X2_FLOOR -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsFloor")
                SimdUnaryOp.F64X2_TRUNC -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsTrunc")
                SimdUnaryOp.F64X2_NEAREST -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsNearest")
                SimdUnaryOp.F64X2_ABS -> emitSimdMaskBothHalves(Opcodes.LAND, 0x7FFF_FFFF_FFFF_FFFFL)
                SimdUnaryOp.F64X2_NEG -> emitSimdMaskBothHalves(Opcodes.LXOR, Long.MIN_VALUE)
                SimdUnaryOp.F64X2_SQRT -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsSqrt")

                SimdUnaryOp.I32X4_TRUNC_SAT_F32X4_S,
                SimdUnaryOp.I32X4_RELAXED_TRUNC_F32X4_S -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "i32x2TruncSatF32x2S")
                SimdUnaryOp.I32X4_TRUNC_SAT_F32X4_U,
                SimdUnaryOp.I32X4_RELAXED_TRUNC_F32X4_U -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "i32x2TruncSatF32x2U")
                SimdUnaryOp.F32X4_CONVERT_I32X4_S -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2ConvertI32x2S")
                SimdUnaryOp.F32X4_CONVERT_I32X4_U -> emitSimdUnaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2ConvertI32x2U")
                SimdUnaryOp.I32X4_TRUNC_SAT_F64X2_S_ZERO,
                SimdUnaryOp.I32X4_RELAXED_TRUNC_F64X2_S_ZERO -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_FLOAT_OPS_INTERNAL, "i32x2TruncSatF64x2S", "(JJ)J", false))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                }
                SimdUnaryOp.I32X4_TRUNC_SAT_F64X2_U_ZERO,
                SimdUnaryOp.I32X4_RELAXED_TRUNC_F64X2_U_ZERO -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_FLOAT_OPS_INTERNAL, "i32x2TruncSatF64x2U", "(JJ)J", false))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                }
                SimdUnaryOp.F64X2_CONVERT_LOW_I32X4_S -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsConvertI32S")
                SimdUnaryOp.F64X2_CONVERT_LOW_I32X4_U -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsConvertI32U")
                SimdUnaryOp.F32X4_DEMOTE_F64X2_ZERO -> {
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2DemoteF64x2", "(JJ)J", false))
                    insns.add(InsnNode(Opcodes.LCONST_0))
                }
                SimdUnaryOp.F64X2_PROMOTE_LOW_F32X4 -> emitSimdWidenHalf(takeHigh = false, AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsPromoteF32Bits")
            }
        }

        private fun emitSimdUnaryHalf(owner: String, name: String) = withScratchScope {
            val hiSlot = allocSingleScratch(IrValType.I64)
            insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, "(J)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, "(J)J", false))
        }

        private fun emitSimdMaskBothHalves(bitOp: Int, mask: Long) = withScratchScope {
            val hiSlot = allocSingleScratch(IrValType.I64)
            pushLong(insns, mask)
            insns.add(InsnNode(bitOp))
            insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
            pushLong(insns, mask)
            insns.add(InsnNode(bitOp))
            insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
        }

        private fun emitSimdSelectHalf(takeHigh: Boolean) {
            if (!takeHigh) {
                insns.add(InsnNode(Opcodes.POP2))
            } else {
                insns.add(InsnNode(Opcodes.DUP2_X2))
                insns.add(InsnNode(Opcodes.POP2))
                insns.add(InsnNode(Opcodes.POP2))
            }
        }

        private fun emitSimdWidenHalf(takeHigh: Boolean, owner: String, helperName: String) = withScratchScope {
            val rawSlot = allocSingleScratch(IrValType.I64)
            emitSimdSelectHalf(takeHigh)
            insns.add(InsnNode(Opcodes.DUP2))
            insns.add(VarInsnNode(Opcodes.LSTORE, rawSlot))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(I)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
            pushInt(insns, 32)
            insns.add(InsnNode(Opcodes.LUSHR))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(I)J", false))
        }

        private fun emitSimdI64ExtendI32(takeHigh: Boolean, signed: Boolean) = withScratchScope {
            val rawSlot = allocSingleScratch(IrValType.I64)
            emitSimdSelectHalf(takeHigh)
            insns.add(InsnNode(Opcodes.DUP2))
            insns.add(VarInsnNode(Opcodes.LSTORE, rawSlot))
            if (signed) {
                insns.add(InsnNode(Opcodes.L2I))
                insns.add(InsnNode(Opcodes.I2L))
                insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LSHR))
            } else {
                pushLong(insns, 0xFFFF_FFFFL)
                insns.add(InsnNode(Opcodes.LAND))
                insns.add(VarInsnNode(Opcodes.LLOAD, rawSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LUSHR))
            }
        }

        private fun emitSimdBinary(op: SimdBinaryOp) {
            when (op) {
                SimdBinaryOp.I8X16_SWIZZLE,
                SimdBinaryOp.I8X16_RELAXED_SWIZZLE -> withScratchScope {
                    val bSlot = allocSingleScratch(IrValType.V128)
                    val aSlot = allocSingleScratch(IrValType.V128)
                    AotNames.emitStoreLocal(insns, IrValType.V128, bSlot)
                    AotNames.emitStoreLocal(insns, IrValType.V128, aSlot)
                    insns.add(VarInsnNode(Opcodes.LLOAD, aSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, aSlot + 2))
                    insns.add(VarInsnNode(Opcodes.LLOAD, bSlot))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_SHUFFLE_OPS_INTERNAL, "i8x8SwizzleHalf", "(JJJ)J", false))
                    insns.add(VarInsnNode(Opcodes.LLOAD, aSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, aSlot + 2))
                    insns.add(VarInsnNode(Opcodes.LLOAD, bSlot + 2))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_SHUFFLE_OPS_INTERNAL, "i8x8SwizzleHalf", "(JJJ)J", false))
                }
                SimdBinaryOp.I8X16_NARROW_I16X8_S -> emitSimdNarrow("i8x8NarrowI16x8S")
                SimdBinaryOp.I8X16_NARROW_I16X8_U -> emitSimdNarrow("i8x8NarrowI16x8U")
                SimdBinaryOp.I16X8_NARROW_I32X4_S -> emitSimdNarrow("i16x4NarrowI32x4S")
                SimdBinaryOp.I16X8_NARROW_I32X4_U -> emitSimdNarrow("i16x4NarrowI32x4U")
                SimdBinaryOp.I16X8_EXTMUL_LOW_I8X16_S -> emitSimdExtmulHelper(takeHigh = false, "i16x4ExtmulI8x4S")
                SimdBinaryOp.I16X8_EXTMUL_HIGH_I8X16_S -> emitSimdExtmulHelper(takeHigh = true, "i16x4ExtmulI8x4S")
                SimdBinaryOp.I16X8_EXTMUL_LOW_I8X16_U -> emitSimdExtmulHelper(takeHigh = false, "i16x4ExtmulI8x4U")
                SimdBinaryOp.I16X8_EXTMUL_HIGH_I8X16_U -> emitSimdExtmulHelper(takeHigh = true, "i16x4ExtmulI8x4U")
                SimdBinaryOp.I32X4_EXTMUL_LOW_I16X8_S -> emitSimdExtmulHelper(takeHigh = false, "i32x2ExtmulI16x2S")
                SimdBinaryOp.I32X4_EXTMUL_HIGH_I16X8_S -> emitSimdExtmulHelper(takeHigh = true, "i32x2ExtmulI16x2S")
                SimdBinaryOp.I32X4_EXTMUL_LOW_I16X8_U -> emitSimdExtmulHelper(takeHigh = false, "i32x2ExtmulI16x2U")
                SimdBinaryOp.I32X4_EXTMUL_HIGH_I16X8_U -> emitSimdExtmulHelper(takeHigh = true, "i32x2ExtmulI16x2U")
                SimdBinaryOp.I64X2_EXTMUL_LOW_I32X4_S -> emitSimdI64Extmul(takeHigh = false, signed = true)
                SimdBinaryOp.I64X2_EXTMUL_HIGH_I32X4_S -> emitSimdI64Extmul(takeHigh = true, signed = true)
                SimdBinaryOp.I64X2_EXTMUL_LOW_I32X4_U -> emitSimdI64Extmul(takeHigh = false, signed = false)
                SimdBinaryOp.I64X2_EXTMUL_HIGH_I32X4_U -> emitSimdI64Extmul(takeHigh = true, signed = false)
                SimdBinaryOp.V128_AND -> emitSimdBinaryInline(Opcodes.LAND)
                SimdBinaryOp.V128_OR -> emitSimdBinaryInline(Opcodes.LOR)
                SimdBinaryOp.V128_XOR -> emitSimdBinaryInline(Opcodes.LXOR)
                SimdBinaryOp.I64X2_ADD -> emitSimdBinaryInline(Opcodes.LADD)
                SimdBinaryOp.I64X2_SUB -> emitSimdBinaryInline(Opcodes.LSUB)
                SimdBinaryOp.I64X2_MUL -> emitSimdBinaryInline(Opcodes.LMUL)
                SimdBinaryOp.V128_ANDNOT -> withScratchScope {
                    val rhsSlot = allocSingleScratch(IrValType.V128)
                    val lhsHiSlot = allocSingleScratch(IrValType.I64)
                    AotNames.emitStoreLocal(insns, IrValType.V128, rhsSlot)
                    insns.add(VarInsnNode(Opcodes.LSTORE, lhsHiSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot))
                    pushLong(insns, -1L)
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(VarInsnNode(Opcodes.LLOAD, lhsHiSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot + 2))
                    pushLong(insns, -1L)
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(InsnNode(Opcodes.LAND))
                }

                // i8x16 comparisons & arithmetic
                SimdBinaryOp.I8X16_EQ -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Eq")
                SimdBinaryOp.I8X16_NE -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Ne")
                SimdBinaryOp.I8X16_LT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8LtS")
                SimdBinaryOp.I8X16_LT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8LtU")
                SimdBinaryOp.I8X16_GT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8GtS")
                SimdBinaryOp.I8X16_GT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8GtU")
                SimdBinaryOp.I8X16_LE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8LeS")
                SimdBinaryOp.I8X16_LE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8LeU")
                SimdBinaryOp.I8X16_GE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8GeS")
                SimdBinaryOp.I8X16_GE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8GeU")
                SimdBinaryOp.I8X16_ADD -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Add")
                SimdBinaryOp.I8X16_ADD_SAT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8AddSatS")
                SimdBinaryOp.I8X16_ADD_SAT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8AddSatU")
                SimdBinaryOp.I8X16_SUB -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8Sub")
                SimdBinaryOp.I8X16_SUB_SAT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8SubSatS")
                SimdBinaryOp.I8X16_SUB_SAT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8SubSatU")
                SimdBinaryOp.I8X16_MIN_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8MinS")
                SimdBinaryOp.I8X16_MIN_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8MinU")
                SimdBinaryOp.I8X16_MAX_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8MaxS")
                SimdBinaryOp.I8X16_MAX_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8MaxU")
                SimdBinaryOp.I8X16_AVGR_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i8x8AvgrU")

                // i16x8 comparisons & arithmetic
                SimdBinaryOp.I16X8_EQ -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Eq")
                SimdBinaryOp.I16X8_NE -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Ne")
                SimdBinaryOp.I16X8_LT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4LtS")
                SimdBinaryOp.I16X8_LT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4LtU")
                SimdBinaryOp.I16X8_GT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4GtS")
                SimdBinaryOp.I16X8_GT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4GtU")
                SimdBinaryOp.I16X8_LE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4LeS")
                SimdBinaryOp.I16X8_LE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4LeU")
                SimdBinaryOp.I16X8_GE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4GeS")
                SimdBinaryOp.I16X8_GE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4GeU")
                SimdBinaryOp.I16X8_Q15MULR_SAT_S,
                SimdBinaryOp.I16X8_RELAXED_Q15MULR_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Q15mulrSatS")
                SimdBinaryOp.I16X8_RELAXED_DOT_I8X16_I7X16_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4RelaxedDotI8x8I7x8S")
                SimdBinaryOp.I16X8_ADD -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Add")
                SimdBinaryOp.I16X8_ADD_SAT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4AddSatS")
                SimdBinaryOp.I16X8_ADD_SAT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4AddSatU")
                SimdBinaryOp.I16X8_SUB -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Sub")
                SimdBinaryOp.I16X8_SUB_SAT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4SubSatS")
                SimdBinaryOp.I16X8_SUB_SAT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4SubSatU")
                SimdBinaryOp.I16X8_MUL -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4Mul")
                SimdBinaryOp.I16X8_MIN_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4MinS")
                SimdBinaryOp.I16X8_MIN_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4MinU")
                SimdBinaryOp.I16X8_MAX_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4MaxS")
                SimdBinaryOp.I16X8_MAX_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4MaxU")
                SimdBinaryOp.I16X8_AVGR_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i16x4AvgrU")

                // i32x4 comparisons & arithmetic
                SimdBinaryOp.I32X4_EQ -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Eq")
                SimdBinaryOp.I32X4_NE -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Ne")
                SimdBinaryOp.I32X4_LT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2LtS")
                SimdBinaryOp.I32X4_LT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2LtU")
                SimdBinaryOp.I32X4_GT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2GtS")
                SimdBinaryOp.I32X4_GT_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2GtU")
                SimdBinaryOp.I32X4_LE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2LeS")
                SimdBinaryOp.I32X4_LE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2LeU")
                SimdBinaryOp.I32X4_GE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2GeS")
                SimdBinaryOp.I32X4_GE_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2GeU")
                SimdBinaryOp.I32X4_ADD -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Add")
                SimdBinaryOp.I32X4_SUB -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Sub")
                SimdBinaryOp.I32X4_MUL -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2Mul")
                SimdBinaryOp.I32X4_MIN_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2MinS")
                SimdBinaryOp.I32X4_MIN_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2MinU")
                SimdBinaryOp.I32X4_MAX_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2MaxS")
                SimdBinaryOp.I32X4_MAX_U -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2MaxU")
                SimdBinaryOp.I32X4_DOT_I16X8_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2DotI16x4S")

                // i64x2 comparisons
                SimdBinaryOp.I64X2_EQ -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64EqMask")
                SimdBinaryOp.I64X2_NE -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64NeMask")
                SimdBinaryOp.I64X2_LT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64LtSMask")
                SimdBinaryOp.I64X2_GT_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64GtSMask")
                SimdBinaryOp.I64X2_LE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64LeSMask")
                SimdBinaryOp.I64X2_GE_S -> emitSimdBinaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i64GeSMask")

                // f32x4 comparisons & arithmetic
                SimdBinaryOp.F32X4_EQ -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Eq")
                SimdBinaryOp.F32X4_NE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Ne")
                SimdBinaryOp.F32X4_LT -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Lt")
                SimdBinaryOp.F32X4_GT -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Gt")
                SimdBinaryOp.F32X4_LE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Le")
                SimdBinaryOp.F32X4_GE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Ge")
                SimdBinaryOp.F32X4_ADD -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Add")
                SimdBinaryOp.F32X4_SUB -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Sub")
                SimdBinaryOp.F32X4_MUL -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Mul")
                SimdBinaryOp.F32X4_DIV -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Div")
                SimdBinaryOp.F32X4_MIN,
                SimdBinaryOp.F32X4_RELAXED_MIN -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Min")
                SimdBinaryOp.F32X4_MAX,
                SimdBinaryOp.F32X4_RELAXED_MAX -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Max")
                SimdBinaryOp.F32X4_PMIN -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Pmin")
                SimdBinaryOp.F32X4_PMAX -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f32x2Pmax")

                // f64x2 comparisons & arithmetic
                SimdBinaryOp.F64X2_EQ -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsEq")
                SimdBinaryOp.F64X2_NE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsNe")
                SimdBinaryOp.F64X2_LT -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsLt")
                SimdBinaryOp.F64X2_GT -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsGt")
                SimdBinaryOp.F64X2_LE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsLe")
                SimdBinaryOp.F64X2_GE -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsGe")
                SimdBinaryOp.F64X2_ADD -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsAdd")
                SimdBinaryOp.F64X2_SUB -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsSub")
                SimdBinaryOp.F64X2_MUL -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsMul")
                SimdBinaryOp.F64X2_DIV -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsDiv")
                SimdBinaryOp.F64X2_MIN,
                SimdBinaryOp.F64X2_RELAXED_MIN -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsMin")
                SimdBinaryOp.F64X2_MAX,
                SimdBinaryOp.F64X2_RELAXED_MAX -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsMax")
                SimdBinaryOp.F64X2_PMIN -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsPmin")
                SimdBinaryOp.F64X2_PMAX -> emitSimdBinaryHalf(AotNames.SIMD_FLOAT_OPS_INTERNAL, "f64BitsPmax")
            }
        }

        private fun emitSimdBinaryInline(opcode: Int) = withScratchScope {
            val rhsSlot = allocSingleScratch(IrValType.V128)
            val lhsHiSlot = allocSingleScratch(IrValType.I64)
            AotNames.emitStoreLocal(insns, IrValType.V128, rhsSlot)
            insns.add(VarInsnNode(Opcodes.LSTORE, lhsHiSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot))
            insns.add(InsnNode(opcode))
            insns.add(VarInsnNode(Opcodes.LLOAD, lhsHiSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot + 2))
            insns.add(InsnNode(opcode))
        }

        private fun emitSimdBinaryHalf(owner: String, helperName: String) = withScratchScope {
            val rhsSlot = allocSingleScratch(IrValType.V128)
            val lhsHiSlot = allocSingleScratch(IrValType.I64)
            AotNames.emitStoreLocal(insns, IrValType.V128, rhsSlot)
            insns.add(VarInsnNode(Opcodes.LSTORE, lhsHiSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(JJ)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, lhsHiSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot + 2))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(JJ)J", false))
        }

        private fun emitSimdNarrow(helperName: String) = withScratchScope {
            val rhsSlot = allocSingleScratch(IrValType.V128)
            AotNames.emitStoreLocal(insns, IrValType.V128, rhsSlot)
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(JJ)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, rhsSlot + 2))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(JJ)J", false))
        }

        private fun emitSimdExtmulHelper(takeHigh: Boolean, helperName: String) = withScratchScope {
            val bHalfSlot = allocSingleScratch(IrValType.I64)
            val aHalfSlot = allocSingleScratch(IrValType.I64)
            emitSimdSelectHalf(takeHigh)
            insns.add(VarInsnNode(Opcodes.LSTORE, bHalfSlot))
            emitSimdSelectHalf(takeHigh)
            insns.add(VarInsnNode(Opcodes.LSTORE, aHalfSlot))
            // Low 32 bits -> resLo
            insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(II)J", false))
            // High 32 bits -> resHi
            insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
            pushInt(insns, 32)
            insns.add(InsnNode(Opcodes.LUSHR))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
            pushInt(insns, 32)
            insns.add(InsnNode(Opcodes.LUSHR))
            insns.add(InsnNode(Opcodes.L2I))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(II)J", false))
        }

        private fun emitSimdI64Extmul(takeHigh: Boolean, signed: Boolean) = withScratchScope {
            val bHalfSlot = allocSingleScratch(IrValType.I64)
            val aHalfSlot = allocSingleScratch(IrValType.I64)
            emitSimdSelectHalf(takeHigh)
            insns.add(VarInsnNode(Opcodes.LSTORE, bHalfSlot))
            emitSimdSelectHalf(takeHigh)
            insns.add(VarInsnNode(Opcodes.LSTORE, aHalfSlot))
            if (signed) {
                insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
                insns.add(InsnNode(Opcodes.L2I))
                insns.add(InsnNode(Opcodes.I2L))
                insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
                insns.add(InsnNode(Opcodes.L2I))
                insns.add(InsnNode(Opcodes.I2L))
                insns.add(InsnNode(Opcodes.LMUL))
                insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LSHR))
                insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LSHR))
                insns.add(InsnNode(Opcodes.LMUL))
            } else {
                insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
                pushLong(insns, 0xFFFF_FFFFL)
                insns.add(InsnNode(Opcodes.LAND))
                insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
                pushLong(insns, 0xFFFF_FFFFL)
                insns.add(InsnNode(Opcodes.LAND))
                insns.add(InsnNode(Opcodes.LMUL))
                insns.add(VarInsnNode(Opcodes.LLOAD, aHalfSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LUSHR))
                insns.add(VarInsnNode(Opcodes.LLOAD, bHalfSlot))
                pushInt(insns, 32)
                insns.add(InsnNode(Opcodes.LUSHR))
                insns.add(InsnNode(Opcodes.LMUL))
            }
        }

        private fun emitSimdShift(op: SimdShiftOp) = withScratchScope {
            val shiftSlot = allocSingleScratch(IrValType.I32)
            val hiSlot = allocSingleScratch(IrValType.I64)
            insns.add(VarInsnNode(Opcodes.ISTORE, shiftSlot))
            insns.add(VarInsnNode(Opcodes.LSTORE, hiSlot))
            when (op) {
                SimdShiftOp.I64X2_SHL -> {
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LSHL))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LSHL))
                }
                SimdShiftOp.I64X2_SHR_S -> {
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LSHR))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LSHR))
                }
                SimdShiftOp.I64X2_SHR_U -> {
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LUSHR))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(InsnNode(Opcodes.LUSHR))
                }
                else -> {
                    val helperName = when (op) {
                        SimdShiftOp.I8X16_SHL -> "i8x8Shl"
                        SimdShiftOp.I8X16_SHR_S -> "i8x8ShrS"
                        SimdShiftOp.I8X16_SHR_U -> "i8x8ShrU"
                        SimdShiftOp.I16X8_SHL -> "i16x4Shl"
                        SimdShiftOp.I16X8_SHR_S -> "i16x4ShrS"
                        SimdShiftOp.I16X8_SHR_U -> "i16x4ShrU"
                        SimdShiftOp.I32X4_SHL -> "i32x2Shl"
                        SimdShiftOp.I32X4_SHR_S -> "i32x2ShrS"
                        SimdShiftOp.I32X4_SHR_U -> "i32x2ShrU"
                        SimdShiftOp.I64X2_SHL, SimdShiftOp.I64X2_SHR_S, SimdShiftOp.I64X2_SHR_U ->
                            error("Handled inline: $op")
                    }
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(JI)J", false))
                    insns.add(VarInsnNode(Opcodes.LLOAD, hiSlot))
                    insns.add(VarInsnNode(Opcodes.ILOAD, shiftSlot))
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_INT_OPS_INTERNAL, helperName, "(JI)J", false))
                }
            }
        }

        private fun emitSimdShuffle(maskLo: Long, maskHi: Long) = withScratchScope {
            val bSlot = allocSingleScratch(IrValType.V128)
            val aSlot = allocSingleScratch(IrValType.V128)
            AotNames.emitStoreLocal(insns, IrValType.V128, bSlot)
            AotNames.emitStoreLocal(insns, IrValType.V128, aSlot)
            insns.add(VarInsnNode(Opcodes.LLOAD, aSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, aSlot + 2))
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot + 2))
            pushLong(insns, maskLo)
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_SHUFFLE_OPS_INTERNAL, "i8x8ShuffleHalf", "(JJJJJ)J", false))
            insns.add(VarInsnNode(Opcodes.LLOAD, aSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, aSlot + 2))
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot + 2))
            pushLong(insns, maskHi)
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, AotNames.SIMD_SHUFFLE_OPS_INTERNAL, "i8x8ShuffleHalf", "(JJJJJ)J", false))
        }

        private fun emitSimdTernary(op: SimdTernaryOp) = withScratchScope {
            when (op) {
                SimdTernaryOp.V128_BITSELECT,
                SimdTernaryOp.I8X16_RELAXED_LANESELECT,
                SimdTernaryOp.I16X8_RELAXED_LANESELECT,
                SimdTernaryOp.I32X4_RELAXED_LANESELECT,
                SimdTernaryOp.I64X2_RELAXED_LANESELECT -> {
                    // Stack: [v1Lo, v1Hi, v2Lo, v2Hi, cLo, cHi] -> (v1 & c) | (v2 & ~c) == v2 ^ ((v1 ^ v2) & c)
                    val cSlot = allocSingleScratch(IrValType.V128)
                    val v2Slot = allocSingleScratch(IrValType.V128)
                    val v1HiSlot = allocSingleScratch(IrValType.I64)
                    AotNames.emitStoreLocal(insns, IrValType.V128, cSlot)
                    AotNames.emitStoreLocal(insns, IrValType.V128, v2Slot)
                    insns.add(VarInsnNode(Opcodes.LSTORE, v1HiSlot))
                    // Stack: [v1Lo] -> resLo = v2Lo ^ ((v1Lo ^ v2Lo) & cLo)
                    insns.add(VarInsnNode(Opcodes.LLOAD, v2Slot))
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(VarInsnNode(Opcodes.LLOAD, cSlot))
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(VarInsnNode(Opcodes.LLOAD, v2Slot))
                    insns.add(InsnNode(Opcodes.LXOR))
                    // resHi = v2Hi ^ ((v1Hi ^ v2Hi) & cHi)
                    insns.add(VarInsnNode(Opcodes.LLOAD, v1HiSlot))
                    insns.add(VarInsnNode(Opcodes.LLOAD, v2Slot + 2))
                    insns.add(InsnNode(Opcodes.LXOR))
                    insns.add(VarInsnNode(Opcodes.LLOAD, cSlot + 2))
                    insns.add(InsnNode(Opcodes.LAND))
                    insns.add(VarInsnNode(Opcodes.LLOAD, v2Slot + 2))
                    insns.add(InsnNode(Opcodes.LXOR))
                }
                SimdTernaryOp.F32X4_RELAXED_MADD -> emitSimdTernaryHalf(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL, "f32x2RelaxedMadd")
                SimdTernaryOp.F32X4_RELAXED_NMADD -> emitSimdTernaryHalf(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL, "f32x2RelaxedNmadd")
                SimdTernaryOp.F64X2_RELAXED_MADD -> emitSimdTernaryHalf(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL, "f64BitsRelaxedMadd")
                SimdTernaryOp.F64X2_RELAXED_NMADD -> emitSimdTernaryHalf(AotNames.RELAXED_SIMD_FMA_OPS_INTERNAL, "f64BitsRelaxedNmadd")
                SimdTernaryOp.I32X4_RELAXED_DOT_I8X16_I7X16_ADD_S -> emitSimdTernaryHalf(AotNames.SIMD_INT_OPS_INTERNAL, "i32x2RelaxedDotI8x8I7x8AddS")
            }
        }

        private fun emitSimdTernaryHalf(owner: String, helperName: String) = withScratchScope {
            val cSlot = allocSingleScratch(IrValType.V128)
            val bSlot = allocSingleScratch(IrValType.V128)
            val aHiSlot = allocSingleScratch(IrValType.I64)
            AotNames.emitStoreLocal(insns, IrValType.V128, cSlot)
            AotNames.emitStoreLocal(insns, IrValType.V128, bSlot)
            insns.add(VarInsnNode(Opcodes.LSTORE, aHiSlot))
            // Stack: [aLo] -> helper(aLo, bLo, cLo)
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, cSlot))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(JJJ)J", false))
            // helper(aHi, bHi, cHi)
            insns.add(VarInsnNode(Opcodes.LLOAD, aHiSlot))
            insns.add(VarInsnNode(Opcodes.LLOAD, bSlot + 2))
            insns.add(VarInsnNode(Opcodes.LLOAD, cSlot + 2))
            insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, owner, helperName, "(JJJ)J", false))
        }
    }

    internal fun pushInt(insns: InsnList, value: Int) {
        when (value) {
            -1 -> insns.add(InsnNode(Opcodes.ICONST_M1))
            0 -> insns.add(InsnNode(Opcodes.ICONST_0))
            1 -> insns.add(InsnNode(Opcodes.ICONST_1))
            2 -> insns.add(InsnNode(Opcodes.ICONST_2))
            3 -> insns.add(InsnNode(Opcodes.ICONST_3))
            4 -> insns.add(InsnNode(Opcodes.ICONST_4))
            5 -> insns.add(InsnNode(Opcodes.ICONST_5))
            in Byte.MIN_VALUE..Byte.MAX_VALUE -> insns.add(IntInsnNode(Opcodes.BIPUSH, value))
            in Short.MIN_VALUE..Short.MAX_VALUE -> insns.add(IntInsnNode(Opcodes.SIPUSH, value))
            else -> insns.add(LdcInsnNode(value))
        }
    }

    internal fun pushLong(insns: InsnList, value: Long) {
        when (value) {
            0L -> insns.add(InsnNode(Opcodes.LCONST_0))
            1L -> insns.add(InsnNode(Opcodes.LCONST_1))
            else -> insns.add(LdcInsnNode(value))
        }
    }

    internal fun pushF32Bits(insns: InsnList, rawBits: Int) {
        when (rawBits) {
            0 -> insns.add(InsnNode(Opcodes.FCONST_0))
            0x3F80_0000 -> insns.add(InsnNode(Opcodes.FCONST_1))
            0x4000_0000 -> insns.add(InsnNode(Opcodes.FCONST_2))
            else -> {
                if ((rawBits and 0x7F80_0000) == 0x7F80_0000 && (rawBits and 0x007F_FFFF) != 0) {
                    pushInt(insns, rawBits)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false))
                } else {
                    insns.add(LdcInsnNode(java.lang.Float.intBitsToFloat(rawBits)))
                }
            }
        }
    }

    internal fun pushF64Bits(insns: InsnList, rawBits: Long) {
        when (rawBits) {
            0L -> insns.add(InsnNode(Opcodes.DCONST_0))
            0x3FF0_0000_0000_0000L -> insns.add(InsnNode(Opcodes.DCONST_1))
            else -> {
                if ((rawBits and 0x7FF0_0000_0000_0000L) == 0x7FF0_0000_0000_0000L &&
                    (rawBits and 0x000F_FFFF_FFFF_FFFFL) != 0L
                ) {
                    pushLong(insns, rawBits)
                    insns.add(MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false))
                } else {
                    insns.add(LdcInsnNode(java.lang.Double.longBitsToDouble(rawBits)))
                }
            }
        }
    }
}
