package wasm2kt.tooling.ir

/**
 * Typed Core Wasm instructions covering MVP, sign-extension, non-trapping float-to-int,
 * bulk-memory, reference-types, multi-value, multi-memory, extended-const, and mutable-globals.
 */
sealed interface WasmOp {
    val mnemonic: String

    // --- Control flow ---
    data object Unreachable : WasmOp {
        override val mnemonic: String get() = "unreachable"
    }

    data object Nop : WasmOp {
        override val mnemonic: String get() = "nop"
    }

    data class Block(
        val blockId: Int,
        val blockType: IrBlockType,
        val params: List<IrValType>,
        val results: List<IrValType>,
    ) : WasmOp {
        override val mnemonic: String get() = "block"
    }

    data class Loop(
        val blockId: Int,
        val blockType: IrBlockType,
        val params: List<IrValType>,
        val results: List<IrValType>,
    ) : WasmOp {
        override val mnemonic: String get() = "loop"
    }

    data class If(
        val blockId: Int,
        val blockType: IrBlockType,
        val params: List<IrValType>,
        val results: List<IrValType>,
    ) : WasmOp {
        override val mnemonic: String get() = "if"
    }

    data class Else(val blockId: Int) : WasmOp {
        override val mnemonic: String get() = "else"
    }

    data class End(
        val blockId: Int,
        val kind: IrBlockKind,
    ) : WasmOp {
        override val mnemonic: String get() = "end"
    }

    data class Br(val target: IrBranchTarget) : WasmOp {
        override val mnemonic: String get() = "br"
    }

    data class BrIf(val target: IrBranchTarget) : WasmOp {
        override val mnemonic: String get() = "br_if"
    }

    data class BrTable(
        val targets: List<IrBranchTarget>,
        val defaultTarget: IrBranchTarget,
    ) : WasmOp {
        override val mnemonic: String get() = "br_table"
    }

    data class BrOnNull(
        val target: IrBranchTarget,
        val refType: IrStackType,
    ) : WasmOp {
        override val mnemonic: String get() = "br_on_null"
    }

    data class BrOnNonNull(
        val target: IrBranchTarget,
        val refType: IrStackType,
    ) : WasmOp {
        override val mnemonic: String get() = "br_on_non_null"
    }

    data class Return(val resultTypes: List<IrValType>) : WasmOp {
        override val mnemonic: String get() = "return"
    }

    data class Call(
        val funcIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "call"
    }

    data class CallIndirect(
        val typeIndex: Int,
        val tableIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "call_indirect"
    }

    data class ReturnCall(
        val funcIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "return_call"
    }

    data class ReturnCallIndirect(
        val typeIndex: Int,
        val tableIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "return_call_indirect"
    }

    data class CallRef(
        val typeIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "call_ref"
    }

    data class ReturnCallRef(
        val typeIndex: Int,
        val funcType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "return_call_ref"
    }

    data class TryTable(
        val blockId: Int,
        val blockType: IrBlockType,
        val params: List<IrValType>,
        val results: List<IrValType>,
        val catches: List<IrCatchClause>,
    ) : WasmOp {
        override val mnemonic: String get() = "try_table"
    }

    data class Throw(
        val tagIndex: Int,
        val tagType: IrFuncType,
    ) : WasmOp {
        override val mnemonic: String get() = "throw"
    }

    data object ThrowRef : WasmOp {
        override val mnemonic: String get() = "throw_ref"
    }

    // --- Parametric ---
    data class Drop(val droppedType: IrStackType) : WasmOp {
        override val mnemonic: String get() = "drop"
    }

    data class Select(
        val explicitTypes: List<IrValType>,
        val resolvedType: IrStackType,
    ) : WasmOp {
        override val mnemonic: String get() = if (explicitTypes.isEmpty()) "select" else "select_t"
    }

    // --- Variables & References ---
    data class LocalGet(val localIndex: Int, val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "local.get"
    }

    data class LocalSet(val localIndex: Int, val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "local.set"
    }

    data class LocalTee(val localIndex: Int, val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "local.tee"
    }

    data class GlobalGet(val globalIndex: Int, val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "global.get"
    }

    data class GlobalSet(val globalIndex: Int, val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "global.set"
    }

    data class RefNull(val valType: IrValType) : WasmOp {
        override val mnemonic: String get() = "ref.null"
    }

    data class RefIsNull(val refType: IrStackType) : WasmOp {
        override val mnemonic: String get() = "ref.is_null"
    }

    data class RefFunc(val funcIndex: Int) : WasmOp {
        override val mnemonic: String get() = "ref.func"
    }

    data class RefAsNonNull(val operandType: IrStackType) : WasmOp {
        override val mnemonic: String get() = "ref.as_non_null"
    }

    // --- Table instructions ---
    data class TableGet(val tableIndex: Int, val elemType: IrValType) : WasmOp {
        override val mnemonic: String get() = "table.get"
    }

    data class TableSet(val tableIndex: Int, val elemType: IrValType) : WasmOp {
        override val mnemonic: String get() = "table.set"
    }

    data class TableInit(val elemIndex: Int, val tableIndex: Int, val elemType: IrValType) : WasmOp {
        override val mnemonic: String get() = "table.init"
    }

    data class ElemDrop(val elemIndex: Int) : WasmOp {
        override val mnemonic: String get() = "elem.drop"
    }

    data class TableCopy(val dstTableIndex: Int, val srcTableIndex: Int) : WasmOp {
        override val mnemonic: String get() = "table.copy"
    }

    data class TableGrow(val tableIndex: Int, val elemType: IrValType) : WasmOp {
        override val mnemonic: String get() = "table.grow"
    }

    data class TableSize(val tableIndex: Int) : WasmOp {
        override val mnemonic: String get() = "table.size"
    }

    data class TableFill(val tableIndex: Int, val elemType: IrValType) : WasmOp {
        override val mnemonic: String get() = "table.fill"
    }

    // --- Memory instructions ---
    data class Load(
        val kind: LoadKind,
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
    ) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class Store(
        val kind: StoreKind,
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
    ) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class MemorySize(val memoryIndex: Int) : WasmOp {
        override val mnemonic: String get() = "memory.size"
    }

    data class MemoryGrow(val memoryIndex: Int) : WasmOp {
        override val mnemonic: String get() = "memory.grow"
    }

    data class MemoryInit(val dataIndex: Int, val memoryIndex: Int) : WasmOp {
        override val mnemonic: String get() = "memory.init"
    }

    data class DataDrop(val dataIndex: Int) : WasmOp {
        override val mnemonic: String get() = "data.drop"
    }

    data class MemoryCopy(val dstMemoryIndex: Int, val srcMemoryIndex: Int) : WasmOp {
        override val mnemonic: String get() = "memory.copy"
    }

    data class MemoryFill(val memoryIndex: Int) : WasmOp {
        override val mnemonic: String get() = "memory.fill"
    }

    // --- Constants ---
    data class I32Const(val value: Int) : WasmOp {
        override val mnemonic: String get() = "i32.const"
    }

    data class I64Const(val value: Long) : WasmOp {
        override val mnemonic: String get() = "i64.const"
    }

    data class F32Const(val rawBits: Int) : WasmOp {
        override val mnemonic: String get() = "f32.const"
        fun toFloat(): Float = Float.fromBits(rawBits)
    }

    data class F64Const(val rawBits: Long) : WasmOp {
        override val mnemonic: String get() = "f64.const"
        fun toDouble(): Double = Double.fromBits(rawBits)
    }

    data class V128Const(val lo: Long, val hi: Long) : WasmOp {
        override val mnemonic: String get() = "v128.const"
    }

    // --- Numeric unary / binary ---
    data class Unary(val op: UnaryOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    data class Binary(val op: BinaryOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    // --- SIMD128 ---
    data class SimdLoad(
        val kind: SimdLoadKind,
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
    ) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class SimdStore(
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
    ) : WasmOp {
        override val mnemonic: String get() = "v128.store"
    }

    data class SimdLoadLane(
        val kind: SimdLaneMemKind,
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
        val lane: Int,
    ) : WasmOp {
        override val mnemonic: String get() = kind.loadMnemonic
    }

    data class SimdStoreLane(
        val kind: SimdLaneMemKind,
        val memoryIndex: Int,
        val align: Int,
        val offset: Long,
        val lane: Int,
    ) : WasmOp {
        override val mnemonic: String get() = kind.storeMnemonic
    }

    data class SimdSplat(val kind: SimdSplatKind) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class SimdExtractLane(val kind: SimdExtractKind, val lane: Int) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class SimdReplaceLane(val kind: SimdReplaceKind, val lane: Int) : WasmOp {
        override val mnemonic: String get() = kind.mnemonic
    }

    data class SimdUnary(val op: SimdUnaryOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    data class SimdBinary(val op: SimdBinaryOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    data class SimdTernary(val op: SimdTernaryOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    data class SimdShift(val op: SimdShiftOp) : WasmOp {
        override val mnemonic: String get() = op.mnemonic
    }

    /** `i8x16.shuffle`: 16 lane indices (each in `0..31`) packed little-endian into two 64-bit masks. */
    data class SimdShuffle(val maskLo: Long, val maskHi: Long) : WasmOp {
        override val mnemonic: String get() = "i8x16.shuffle"
    }
}

/**
 * Linear memory load variant with result type and mnemonic.
 */
enum class LoadKind(
    val mnemonic: String,
    val resultType: IrValType,
) {
    I32("i32.load", IrValType.I32),
    I64("i64.load", IrValType.I64),
    F32("f32.load", IrValType.F32),
    F64("f64.load", IrValType.F64),
    I32_8S("i32.load8_s", IrValType.I32),
    I32_8U("i32.load8_u", IrValType.I32),
    I32_16S("i32.load16_s", IrValType.I32),
    I32_16U("i32.load16_u", IrValType.I32),
    I64_8S("i64.load8_s", IrValType.I64),
    I64_8U("i64.load8_u", IrValType.I64),
    I64_16S("i64.load16_s", IrValType.I64),
    I64_16U("i64.load16_u", IrValType.I64),
    I64_32S("i64.load32_s", IrValType.I64),
    I64_32U("i64.load32_u", IrValType.I64),
}

/**
 * Linear memory store variant with stored value type and mnemonic.
 */
enum class StoreKind(
    val mnemonic: String,
    val valueType: IrValType,
) {
    I32("i32.store", IrValType.I32),
    I64("i64.store", IrValType.I64),
    F32("f32.store", IrValType.F32),
    F64("f64.store", IrValType.F64),
    I32_8("i32.store8", IrValType.I32),
    I32_16("i32.store16", IrValType.I32),
    I64_8("i64.store8", IrValType.I64),
    I64_16("i64.store16", IrValType.I64),
    I64_32("i64.store32", IrValType.I64),
}

/**
 * Numeric unary, conversion, sign-extension, saturating truncation, and reinterpret operators.
 */
enum class UnaryOp(
    val mnemonic: String,
    val inputType: IrValType,
    val resultType: IrValType,
) {
    I32_EQZ("i32.eqz", IrValType.I32, IrValType.I32),
    I64_EQZ("i64.eqz", IrValType.I64, IrValType.I32),

    I32_CLZ("i32.clz", IrValType.I32, IrValType.I32),
    I32_CTZ("i32.ctz", IrValType.I32, IrValType.I32),
    I32_POPCNT("i32.popcnt", IrValType.I32, IrValType.I32),

    I64_CLZ("i64.clz", IrValType.I64, IrValType.I64),
    I64_CTZ("i64.ctz", IrValType.I64, IrValType.I64),
    I64_POPCNT("i64.popcnt", IrValType.I64, IrValType.I64),

    F32_ABS("f32.abs", IrValType.F32, IrValType.F32),
    F32_NEG("f32.neg", IrValType.F32, IrValType.F32),
    F32_CEIL("f32.ceil", IrValType.F32, IrValType.F32),
    F32_FLOOR("f32.floor", IrValType.F32, IrValType.F32),
    F32_TRUNC("f32.trunc", IrValType.F32, IrValType.F32),
    F32_NEAREST("f32.nearest", IrValType.F32, IrValType.F32),
    F32_SQRT("f32.sqrt", IrValType.F32, IrValType.F32),

    F64_ABS("f64.abs", IrValType.F64, IrValType.F64),
    F64_NEG("f64.neg", IrValType.F64, IrValType.F64),
    F64_CEIL("f64.ceil", IrValType.F64, IrValType.F64),
    F64_FLOOR("f64.floor", IrValType.F64, IrValType.F64),
    F64_TRUNC("f64.trunc", IrValType.F64, IrValType.F64),
    F64_NEAREST("f64.nearest", IrValType.F64, IrValType.F64),
    F64_SQRT("f64.sqrt", IrValType.F64, IrValType.F64),

    I32_WRAP_I64("i32.wrap_i64", IrValType.I64, IrValType.I32),
    I32_TRUNC_F32_S("i32.trunc_f32_s", IrValType.F32, IrValType.I32),
    I32_TRUNC_F32_U("i32.trunc_f32_u", IrValType.F32, IrValType.I32),
    I32_TRUNC_F64_S("i32.trunc_f64_s", IrValType.F64, IrValType.I32),
    I32_TRUNC_F64_U("i32.trunc_f64_u", IrValType.F64, IrValType.I32),

    I64_EXTEND_I32_S("i64.extend_i32_s", IrValType.I32, IrValType.I64),
    I64_EXTEND_I32_U("i64.extend_i32_u", IrValType.I32, IrValType.I64),
    I64_TRUNC_F32_S("i64.trunc_f32_s", IrValType.F32, IrValType.I64),
    I64_TRUNC_F32_U("i64.trunc_f32_u", IrValType.F32, IrValType.I64),
    I64_TRUNC_F64_S("i64.trunc_f64_s", IrValType.F64, IrValType.I64),
    I64_TRUNC_F64_U("i64.trunc_f64_u", IrValType.F64, IrValType.I64),

    F32_CONVERT_I32_S("f32.convert_i32_s", IrValType.I32, IrValType.F32),
    F32_CONVERT_I32_U("f32.convert_i32_u", IrValType.I32, IrValType.F32),
    F32_CONVERT_I64_S("f32.convert_i64_s", IrValType.I64, IrValType.F32),
    F32_CONVERT_I64_U("f32.convert_i64_u", IrValType.I64, IrValType.F32),
    F32_DEMOTE_F64("f32.demote_f64", IrValType.F64, IrValType.F32),

    F64_CONVERT_I32_S("f64.convert_i32_s", IrValType.I32, IrValType.F64),
    F64_CONVERT_I32_U("f64.convert_i32_u", IrValType.I32, IrValType.F64),
    F64_CONVERT_I64_S("f64.convert_i64_s", IrValType.I64, IrValType.F64),
    F64_CONVERT_I64_U("f64.convert_i64_u", IrValType.I64, IrValType.F64),
    F64_PROMOTE_F32("f64.promote_f32", IrValType.F32, IrValType.F64),

    I32_REINTERPRET_F32("i32.reinterpret_f32", IrValType.F32, IrValType.I32),
    I64_REINTERPRET_F64("i64.reinterpret_f64", IrValType.F64, IrValType.I64),
    F32_REINTERPRET_I32("f32.reinterpret_i32", IrValType.I32, IrValType.F32),
    F64_REINTERPRET_I64("f64.reinterpret_i64", IrValType.I64, IrValType.F64),

    I32_EXTEND_8_S("i32.extend8_s", IrValType.I32, IrValType.I32),
    I32_EXTEND_16_S("i32.extend16_s", IrValType.I32, IrValType.I32),
    I64_EXTEND_8_S("i64.extend8_s", IrValType.I64, IrValType.I64),
    I64_EXTEND_16_S("i64.extend16_s", IrValType.I64, IrValType.I64),
    I64_EXTEND_32_S("i64.extend32_s", IrValType.I64, IrValType.I64),

    I32_TRUNC_SAT_F32_S("i32.trunc_sat_f32_s", IrValType.F32, IrValType.I32),
    I32_TRUNC_SAT_F32_U("i32.trunc_sat_f32_u", IrValType.F32, IrValType.I32),
    I32_TRUNC_SAT_F64_S("i32.trunc_sat_f64_s", IrValType.F64, IrValType.I32),
    I32_TRUNC_SAT_F64_U("i32.trunc_sat_f64_u", IrValType.F64, IrValType.I32),
    I64_TRUNC_SAT_F32_S("i64.trunc_sat_f32_s", IrValType.F32, IrValType.I64),
    I64_TRUNC_SAT_F32_U("i64.trunc_sat_f32_u", IrValType.F32, IrValType.I64),
    I64_TRUNC_SAT_F64_S("i64.trunc_sat_f64_s", IrValType.F64, IrValType.I64),
    I64_TRUNC_SAT_F64_U("i64.trunc_sat_f64_u", IrValType.F64, IrValType.I64),
}

/**
 * Numeric binary arithmetic, bitwise, comparison, and IEEE-754 operators.
 */
enum class BinaryOp(
    val mnemonic: String,
    val operandType: IrValType,
    val resultType: IrValType,
) {
    I32_EQ("i32.eq", IrValType.I32, IrValType.I32),
    I32_NE("i32.ne", IrValType.I32, IrValType.I32),
    I32_LT_S("i32.lt_s", IrValType.I32, IrValType.I32),
    I32_LT_U("i32.lt_u", IrValType.I32, IrValType.I32),
    I32_GT_S("i32.gt_s", IrValType.I32, IrValType.I32),
    I32_GT_U("i32.gt_u", IrValType.I32, IrValType.I32),
    I32_LE_S("i32.le_s", IrValType.I32, IrValType.I32),
    I32_LE_U("i32.le_u", IrValType.I32, IrValType.I32),
    I32_GE_S("i32.ge_s", IrValType.I32, IrValType.I32),
    I32_GE_U("i32.ge_u", IrValType.I32, IrValType.I32),

    I64_EQ("i64.eq", IrValType.I64, IrValType.I32),
    I64_NE("i64.ne", IrValType.I64, IrValType.I32),
    I64_LT_S("i64.lt_s", IrValType.I64, IrValType.I32),
    I64_LT_U("i64.lt_u", IrValType.I64, IrValType.I32),
    I64_GT_S("i64.gt_s", IrValType.I64, IrValType.I32),
    I64_GT_U("i64.gt_u", IrValType.I64, IrValType.I32),
    I64_LE_S("i64.le_s", IrValType.I64, IrValType.I32),
    I64_LE_U("i64.le_u", IrValType.I64, IrValType.I32),
    I64_GE_S("i64.ge_s", IrValType.I64, IrValType.I32),
    I64_GE_U("i64.ge_u", IrValType.I64, IrValType.I32),

    F32_EQ("f32.eq", IrValType.F32, IrValType.I32),
    F32_NE("f32.ne", IrValType.F32, IrValType.I32),
    F32_LT("f32.lt", IrValType.F32, IrValType.I32),
    F32_GT("f32.gt", IrValType.F32, IrValType.I32),
    F32_LE("f32.le", IrValType.F32, IrValType.I32),
    F32_GE("f32.ge", IrValType.F32, IrValType.I32),

    F64_EQ("f64.eq", IrValType.F64, IrValType.I32),
    F64_NE("f64.ne", IrValType.F64, IrValType.I32),
    F64_LT("f64.lt", IrValType.F64, IrValType.I32),
    F64_GT("f64.gt", IrValType.F64, IrValType.I32),
    F64_LE("f64.le", IrValType.F64, IrValType.I32),
    F64_GE("f64.ge", IrValType.F64, IrValType.I32),

    I32_ADD("i32.add", IrValType.I32, IrValType.I32),
    I32_SUB("i32.sub", IrValType.I32, IrValType.I32),
    I32_MUL("i32.mul", IrValType.I32, IrValType.I32),
    I32_DIV_S("i32.div_s", IrValType.I32, IrValType.I32),
    I32_DIV_U("i32.div_u", IrValType.I32, IrValType.I32),
    I32_REM_S("i32.rem_s", IrValType.I32, IrValType.I32),
    I32_REM_U("i32.rem_u", IrValType.I32, IrValType.I32),
    I32_AND("i32.and", IrValType.I32, IrValType.I32),
    I32_OR("i32.or", IrValType.I32, IrValType.I32),
    I32_XOR("i32.xor", IrValType.I32, IrValType.I32),
    I32_SHL("i32.shl", IrValType.I32, IrValType.I32),
    I32_SHR_S("i32.shr_s", IrValType.I32, IrValType.I32),
    I32_SHR_U("i32.shr_u", IrValType.I32, IrValType.I32),
    I32_ROTL("i32.rotl", IrValType.I32, IrValType.I32),
    I32_ROTR("i32.rotr", IrValType.I32, IrValType.I32),

    I64_ADD("i64.add", IrValType.I64, IrValType.I64),
    I64_SUB("i64.sub", IrValType.I64, IrValType.I64),
    I64_MUL("i64.mul", IrValType.I64, IrValType.I64),
    I64_DIV_S("i64.div_s", IrValType.I64, IrValType.I64),
    I64_DIV_U("i64.div_u", IrValType.I64, IrValType.I64),
    I64_REM_S("i64.rem_s", IrValType.I64, IrValType.I64),
    I64_REM_U("i64.rem_u", IrValType.I64, IrValType.I64),
    I64_AND("i64.and", IrValType.I64, IrValType.I64),
    I64_OR("i64.or", IrValType.I64, IrValType.I64),
    I64_XOR("i64.xor", IrValType.I64, IrValType.I64),
    I64_SHL("i64.shl", IrValType.I64, IrValType.I64),
    I64_SHR_S("i64.shr_s", IrValType.I64, IrValType.I64),
    I64_SHR_U("i64.shr_u", IrValType.I64, IrValType.I64),
    I64_ROTL("i64.rotl", IrValType.I64, IrValType.I64),
    I64_ROTR("i64.rotr", IrValType.I64, IrValType.I64),

    F32_ADD("f32.add", IrValType.F32, IrValType.F32),
    F32_SUB("f32.sub", IrValType.F32, IrValType.F32),
    F32_MUL("f32.mul", IrValType.F32, IrValType.F32),
    F32_DIV("f32.div", IrValType.F32, IrValType.F32),
    F32_MIN("f32.min", IrValType.F32, IrValType.F32),
    F32_MAX("f32.max", IrValType.F32, IrValType.F32),
    F32_COPYSIGN("f32.copysign", IrValType.F32, IrValType.F32),

    F64_ADD("f64.add", IrValType.F64, IrValType.F64),
    F64_SUB("f64.sub", IrValType.F64, IrValType.F64),
    F64_MUL("f64.mul", IrValType.F64, IrValType.F64),
    F64_DIV("f64.div", IrValType.F64, IrValType.F64),
    F64_MIN("f64.min", IrValType.F64, IrValType.F64),
    F64_MAX("f64.max", IrValType.F64, IrValType.F64),
    F64_COPYSIGN("f64.copysign", IrValType.F64, IrValType.F64),
}

/** SIMD128 linear memory load variant with natural log2 alignment and mnemonic. */
enum class SimdLoadKind(
    val mnemonic: String,
    val maxAlign: Int,
) {
    V128("v128.load", 4),
    I8X8_S("v128.load8x8_s", 3),
    I8X8_U("v128.load8x8_u", 3),
    I16X4_S("v128.load16x4_s", 3),
    I16X4_U("v128.load16x4_u", 3),
    I32X2_S("v128.load32x2_s", 3),
    I32X2_U("v128.load32x2_u", 3),
    I8_SPLAT("v128.load8_splat", 0),
    I16_SPLAT("v128.load16_splat", 1),
    I32_SPLAT("v128.load32_splat", 2),
    I64_SPLAT("v128.load64_splat", 3),
    I32_ZERO("v128.load32_zero", 2),
    I64_ZERO("v128.load64_zero", 3),
}

/** SIMD128 lane memory load/store variant with natural log2 alignment and valid lane count. */
enum class SimdLaneMemKind(
    val loadMnemonic: String,
    val storeMnemonic: String,
    val maxAlign: Int,
    val laneCount: Int,
) {
    LANE_8("v128.load8_lane", "v128.store8_lane", 0, 16),
    LANE_16("v128.load16_lane", "v128.store16_lane", 1, 8),
    LANE_32("v128.load32_lane", "v128.store32_lane", 2, 4),
    LANE_64("v128.load64_lane", "v128.store64_lane", 3, 2),
}

/** SIMD128 scalar-to-vector splat variant. */
enum class SimdSplatKind(
    val mnemonic: String,
    val inputType: IrValType,
) {
    I8X16("i8x16.splat", IrValType.I32),
    I16X8("i16x8.splat", IrValType.I32),
    I32X4("i32x4.splat", IrValType.I32),
    I64X2("i64x2.splat", IrValType.I64),
    F32X4("f32x4.splat", IrValType.F32),
    F64X2("f64x2.splat", IrValType.F64),
}

/** SIMD128 lane extraction variant. */
enum class SimdExtractKind(
    val mnemonic: String,
    val resultType: IrValType,
    val laneCount: Int,
) {
    I8X16_S("i8x16.extract_lane_s", IrValType.I32, 16),
    I8X16_U("i8x16.extract_lane_u", IrValType.I32, 16),
    I16X8_S("i16x8.extract_lane_s", IrValType.I32, 8),
    I16X8_U("i16x8.extract_lane_u", IrValType.I32, 8),
    I32X4("i32x4.extract_lane", IrValType.I32, 4),
    I64X2("i64x2.extract_lane", IrValType.I64, 2),
    F32X4("f32x4.extract_lane", IrValType.F32, 4),
    F64X2("f64x2.extract_lane", IrValType.F64, 2),
}

/** SIMD128 lane replacement variant. */
enum class SimdReplaceKind(
    val mnemonic: String,
    val laneType: IrValType,
    val laneCount: Int,
) {
    I8X16("i8x16.replace_lane", IrValType.I32, 16),
    I16X8("i16x8.replace_lane", IrValType.I32, 8),
    I32X4("i32x4.replace_lane", IrValType.I32, 4),
    I64X2("i64x2.replace_lane", IrValType.I64, 2),
    F32X4("f32x4.replace_lane", IrValType.F32, 4),
    F64X2("f64x2.replace_lane", IrValType.F64, 2),
}

/** SIMD128 unary vector operator (`v128 -> v128` or `v128 -> i32`). */
enum class SimdUnaryOp(
    val mnemonic: String,
    val resultType: IrValType = IrValType.V128,
) {
    V128_NOT("v128.not"),
    V128_ANY_TRUE("v128.any_true", IrValType.I32),

    I8X16_ABS("i8x16.abs"),
    I8X16_NEG("i8x16.neg"),
    I8X16_POPCNT("i8x16.popcnt"),
    I8X16_ALL_TRUE("i8x16.all_true", IrValType.I32),
    I8X16_BITMASK("i8x16.bitmask", IrValType.I32),

    I16X8_EXTADD_PAIRWISE_I8X16_S("i16x8.extadd_pairwise_i8x16_s"),
    I16X8_EXTADD_PAIRWISE_I8X16_U("i16x8.extadd_pairwise_i8x16_u"),
    I16X8_ABS("i16x8.abs"),
    I16X8_NEG("i16x8.neg"),
    I16X8_ALL_TRUE("i16x8.all_true", IrValType.I32),
    I16X8_BITMASK("i16x8.bitmask", IrValType.I32),
    I16X8_EXTEND_LOW_I8X16_S("i16x8.extend_low_i8x16_s"),
    I16X8_EXTEND_HIGH_I8X16_S("i16x8.extend_high_i8x16_s"),
    I16X8_EXTEND_LOW_I8X16_U("i16x8.extend_low_i8x16_u"),
    I16X8_EXTEND_HIGH_I8X16_U("i16x8.extend_high_i8x16_u"),

    I32X4_EXTADD_PAIRWISE_I16X8_S("i32x4.extadd_pairwise_i16x8_s"),
    I32X4_EXTADD_PAIRWISE_I16X8_U("i32x4.extadd_pairwise_i16x8_u"),
    I32X4_ABS("i32x4.abs"),
    I32X4_NEG("i32x4.neg"),
    I32X4_ALL_TRUE("i32x4.all_true", IrValType.I32),
    I32X4_BITMASK("i32x4.bitmask", IrValType.I32),
    I32X4_EXTEND_LOW_I16X8_S("i32x4.extend_low_i16x8_s"),
    I32X4_EXTEND_HIGH_I16X8_S("i32x4.extend_high_i16x8_s"),
    I32X4_EXTEND_LOW_I16X8_U("i32x4.extend_low_i16x8_u"),
    I32X4_EXTEND_HIGH_I16X8_U("i32x4.extend_high_i16x8_u"),

    I64X2_ABS("i64x2.abs"),
    I64X2_NEG("i64x2.neg"),
    I64X2_ALL_TRUE("i64x2.all_true", IrValType.I32),
    I64X2_BITMASK("i64x2.bitmask", IrValType.I32),
    I64X2_EXTEND_LOW_I32X4_S("i64x2.extend_low_i32x4_s"),
    I64X2_EXTEND_HIGH_I32X4_S("i64x2.extend_high_i32x4_s"),
    I64X2_EXTEND_LOW_I32X4_U("i64x2.extend_low_i32x4_u"),
    I64X2_EXTEND_HIGH_I32X4_U("i64x2.extend_high_i32x4_u"),

    F32X4_CEIL("f32x4.ceil"),
    F32X4_FLOOR("f32x4.floor"),
    F32X4_TRUNC("f32x4.trunc"),
    F32X4_NEAREST("f32x4.nearest"),
    F32X4_ABS("f32x4.abs"),
    F32X4_NEG("f32x4.neg"),
    F32X4_SQRT("f32x4.sqrt"),

    F64X2_CEIL("f64x2.ceil"),
    F64X2_FLOOR("f64x2.floor"),
    F64X2_TRUNC("f64x2.trunc"),
    F64X2_NEAREST("f64x2.nearest"),
    F64X2_ABS("f64x2.abs"),
    F64X2_NEG("f64x2.neg"),
    F64X2_SQRT("f64x2.sqrt"),

    I32X4_TRUNC_SAT_F32X4_S("i32x4.trunc_sat_f32x4_s"),
    I32X4_TRUNC_SAT_F32X4_U("i32x4.trunc_sat_f32x4_u"),
    F32X4_CONVERT_I32X4_S("f32x4.convert_i32x4_s"),
    F32X4_CONVERT_I32X4_U("f32x4.convert_i32x4_u"),
    I32X4_TRUNC_SAT_F64X2_S_ZERO("i32x4.trunc_sat_f64x2_s_zero"),
    I32X4_TRUNC_SAT_F64X2_U_ZERO("i32x4.trunc_sat_f64x2_u_zero"),
    F64X2_CONVERT_LOW_I32X4_S("f64x2.convert_low_i32x4_s"),
    F64X2_CONVERT_LOW_I32X4_U("f64x2.convert_low_i32x4_u"),
    F32X4_DEMOTE_F64X2_ZERO("f32x4.demote_f64x2_zero"),
    F64X2_PROMOTE_LOW_F32X4("f64x2.promote_low_f32x4"),

    // Relaxed SIMD (Wasm 3.0) unary
    I32X4_RELAXED_TRUNC_F32X4_S("i32x4.relaxed_trunc_f32x4_s"),
    I32X4_RELAXED_TRUNC_F32X4_U("i32x4.relaxed_trunc_f32x4_u"),
    I32X4_RELAXED_TRUNC_F64X2_S_ZERO("i32x4.relaxed_trunc_f64x2_s_zero"),
    I32X4_RELAXED_TRUNC_F64X2_U_ZERO("i32x4.relaxed_trunc_f64x2_u_zero"),
}

/** SIMD128 binary vector operator (`v128, v128 -> v128`). */
enum class SimdBinaryOp(
    val mnemonic: String,
) {
    V128_AND("v128.and"),
    V128_ANDNOT("v128.andnot"),
    V128_OR("v128.or"),
    V128_XOR("v128.xor"),

    I8X16_SWIZZLE("i8x16.swizzle"),

    I8X16_EQ("i8x16.eq"),
    I8X16_NE("i8x16.ne"),
    I8X16_LT_S("i8x16.lt_s"),
    I8X16_LT_U("i8x16.lt_u"),
    I8X16_GT_S("i8x16.gt_s"),
    I8X16_GT_U("i8x16.gt_u"),
    I8X16_LE_S("i8x16.le_s"),
    I8X16_LE_U("i8x16.le_u"),
    I8X16_GE_S("i8x16.ge_s"),
    I8X16_GE_U("i8x16.ge_u"),

    I16X8_EQ("i16x8.eq"),
    I16X8_NE("i16x8.ne"),
    I16X8_LT_S("i16x8.lt_s"),
    I16X8_LT_U("i16x8.lt_u"),
    I16X8_GT_S("i16x8.gt_s"),
    I16X8_GT_U("i16x8.gt_u"),
    I16X8_LE_S("i16x8.le_s"),
    I16X8_LE_U("i16x8.le_u"),
    I16X8_GE_S("i16x8.ge_s"),
    I16X8_GE_U("i16x8.ge_u"),

    I32X4_EQ("i32x4.eq"),
    I32X4_NE("i32x4.ne"),
    I32X4_LT_S("i32x4.lt_s"),
    I32X4_LT_U("i32x4.lt_u"),
    I32X4_GT_S("i32x4.gt_s"),
    I32X4_GT_U("i32x4.gt_u"),
    I32X4_LE_S("i32x4.le_s"),
    I32X4_LE_U("i32x4.le_u"),
    I32X4_GE_S("i32x4.ge_s"),
    I32X4_GE_U("i32x4.ge_u"),

    I64X2_EQ("i64x2.eq"),
    I64X2_NE("i64x2.ne"),
    I64X2_LT_S("i64x2.lt_s"),
    I64X2_GT_S("i64x2.gt_s"),
    I64X2_LE_S("i64x2.le_s"),
    I64X2_GE_S("i64x2.ge_s"),

    F32X4_EQ("f32x4.eq"),
    F32X4_NE("f32x4.ne"),
    F32X4_LT("f32x4.lt"),
    F32X4_GT("f32x4.gt"),
    F32X4_LE("f32x4.le"),
    F32X4_GE("f32x4.ge"),

    F64X2_EQ("f64x2.eq"),
    F64X2_NE("f64x2.ne"),
    F64X2_LT("f64x2.lt"),
    F64X2_GT("f64x2.gt"),
    F64X2_LE("f64x2.le"),
    F64X2_GE("f64x2.ge"),

    I8X16_NARROW_I16X8_S("i8x16.narrow_i16x8_s"),
    I8X16_NARROW_I16X8_U("i8x16.narrow_i16x8_u"),
    I8X16_ADD("i8x16.add"),
    I8X16_ADD_SAT_S("i8x16.add_sat_s"),
    I8X16_ADD_SAT_U("i8x16.add_sat_u"),
    I8X16_SUB("i8x16.sub"),
    I8X16_SUB_SAT_S("i8x16.sub_sat_s"),
    I8X16_SUB_SAT_U("i8x16.sub_sat_u"),
    I8X16_MIN_S("i8x16.min_s"),
    I8X16_MIN_U("i8x16.min_u"),
    I8X16_MAX_S("i8x16.max_s"),
    I8X16_MAX_U("i8x16.max_u"),
    I8X16_AVGR_U("i8x16.avgr_u"),

    I16X8_Q15MULR_SAT_S("i16x8.q15mulr_sat_s"),
    I16X8_NARROW_I32X4_S("i16x8.narrow_i32x4_s"),
    I16X8_NARROW_I32X4_U("i16x8.narrow_i32x4_u"),
    I16X8_ADD("i16x8.add"),
    I16X8_ADD_SAT_S("i16x8.add_sat_s"),
    I16X8_ADD_SAT_U("i16x8.add_sat_u"),
    I16X8_SUB("i16x8.sub"),
    I16X8_SUB_SAT_S("i16x8.sub_sat_s"),
    I16X8_SUB_SAT_U("i16x8.sub_sat_u"),
    I16X8_MUL("i16x8.mul"),
    I16X8_MIN_S("i16x8.min_s"),
    I16X8_MIN_U("i16x8.min_u"),
    I16X8_MAX_S("i16x8.max_s"),
    I16X8_MAX_U("i16x8.max_u"),
    I16X8_AVGR_U("i16x8.avgr_u"),
    I16X8_EXTMUL_LOW_I8X16_S("i16x8.extmul_low_i8x16_s"),
    I16X8_EXTMUL_HIGH_I8X16_S("i16x8.extmul_high_i8x16_s"),
    I16X8_EXTMUL_LOW_I8X16_U("i16x8.extmul_low_i8x16_u"),
    I16X8_EXTMUL_HIGH_I8X16_U("i16x8.extmul_high_i8x16_u"),

    I32X4_ADD("i32x4.add"),
    I32X4_SUB("i32x4.sub"),
    I32X4_MUL("i32x4.mul"),
    I32X4_MIN_S("i32x4.min_s"),
    I32X4_MIN_U("i32x4.min_u"),
    I32X4_MAX_S("i32x4.max_s"),
    I32X4_MAX_U("i32x4.max_u"),
    I32X4_DOT_I16X8_S("i32x4.dot_i16x8_s"),
    I32X4_EXTMUL_LOW_I16X8_S("i32x4.extmul_low_i16x8_s"),
    I32X4_EXTMUL_HIGH_I16X8_S("i32x4.extmul_high_i16x8_s"),
    I32X4_EXTMUL_LOW_I16X8_U("i32x4.extmul_low_i16x8_u"),
    I32X4_EXTMUL_HIGH_I16X8_U("i32x4.extmul_high_i16x8_u"),

    I64X2_ADD("i64x2.add"),
    I64X2_SUB("i64x2.sub"),
    I64X2_MUL("i64x2.mul"),
    I64X2_EXTMUL_LOW_I32X4_S("i64x2.extmul_low_i32x4_s"),
    I64X2_EXTMUL_HIGH_I32X4_S("i64x2.extmul_high_i32x4_s"),
    I64X2_EXTMUL_LOW_I32X4_U("i64x2.extmul_low_i32x4_u"),
    I64X2_EXTMUL_HIGH_I32X4_U("i64x2.extmul_high_i32x4_u"),

    F32X4_ADD("f32x4.add"),
    F32X4_SUB("f32x4.sub"),
    F32X4_MUL("f32x4.mul"),
    F32X4_DIV("f32x4.div"),
    F32X4_MIN("f32x4.min"),
    F32X4_MAX("f32x4.max"),
    F32X4_PMIN("f32x4.pmin"),
    F32X4_PMAX("f32x4.pmax"),

    F64X2_ADD("f64x2.add"),
    F64X2_SUB("f64x2.sub"),
    F64X2_MUL("f64x2.mul"),
    F64X2_DIV("f64x2.div"),
    F64X2_MIN("f64x2.min"),
    F64X2_MAX("f64x2.max"),
    F64X2_PMIN("f64x2.pmin"),
    F64X2_PMAX("f64x2.pmax"),

    // Relaxed SIMD (Wasm 3.0) binary
    I8X16_RELAXED_SWIZZLE("i8x16.relaxed_swizzle"),
    F32X4_RELAXED_MIN("f32x4.relaxed_min"),
    F32X4_RELAXED_MAX("f32x4.relaxed_max"),
    F64X2_RELAXED_MIN("f64x2.relaxed_min"),
    F64X2_RELAXED_MAX("f64x2.relaxed_max"),
    I16X8_RELAXED_Q15MULR_S("i16x8.relaxed_q15mulr_s"),
    I16X8_RELAXED_DOT_I8X16_I7X16_S("i16x8.relaxed_dot_i8x16_i7x16_s"),
}

/** SIMD128 shift operator (`v128, i32 -> v128`). */
enum class SimdShiftOp(
    val mnemonic: String,
) {
    I8X16_SHL("i8x16.shl"),
    I8X16_SHR_S("i8x16.shr_s"),
    I8X16_SHR_U("i8x16.shr_u"),
    I16X8_SHL("i16x8.shl"),
    I16X8_SHR_S("i16x8.shr_s"),
    I16X8_SHR_U("i16x8.shr_u"),
    I32X4_SHL("i32x4.shl"),
    I32X4_SHR_S("i32x4.shr_s"),
    I32X4_SHR_U("i32x4.shr_u"),
    I64X2_SHL("i64x2.shl"),
    I64X2_SHR_S("i64x2.shr_s"),
    I64X2_SHR_U("i64x2.shr_u"),
}

/** SIMD128 ternary vector operator (`v128, v128, v128 -> v128`). */
enum class SimdTernaryOp(
    val mnemonic: String,
) {
    V128_BITSELECT("v128.bitselect"),

    // Relaxed SIMD (Wasm 3.0) ternary
    F32X4_RELAXED_MADD("f32x4.relaxed_madd"),
    F32X4_RELAXED_NMADD("f32x4.relaxed_nmadd"),
    F64X2_RELAXED_MADD("f64x2.relaxed_madd"),
    F64X2_RELAXED_NMADD("f64x2.relaxed_nmadd"),
    I8X16_RELAXED_LANESELECT("i8x16.relaxed_laneselect"),
    I16X8_RELAXED_LANESELECT("i16x8.relaxed_laneselect"),
    I32X4_RELAXED_LANESELECT("i32x4.relaxed_laneselect"),
    I64X2_RELAXED_LANESELECT("i64x2.relaxed_laneselect"),
    I32X4_RELAXED_DOT_I8X16_I7X16_ADD_S("i32x4.relaxed_dot_i8x16_i7x16_add_s"),
}
