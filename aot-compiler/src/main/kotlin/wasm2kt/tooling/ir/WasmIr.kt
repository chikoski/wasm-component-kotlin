package wasm2kt.tooling.ir

import java.security.MessageDigest
import java.util.Base64

/**
 * WebAssembly 3.0 heap type for generalized reference types (ADR-0033).
 */
sealed interface IrHeapType {
    val mnemonic: String
    val erasedCode: Char

    data object Func : IrHeapType {
        override val mnemonic: String get() = "func"
        override val erasedCode: Char get() = 'R'
    }

    data object Extern : IrHeapType {
        override val mnemonic: String get() = "extern"
        override val erasedCode: Char get() = 'E'
    }

    data object Exn : IrHeapType {
        override val mnemonic: String get() = "exn"
        override val erasedCode: Char get() = 'N'
    }

    data object NoExn : IrHeapType {
        override val mnemonic: String get() = "noexn"
        override val erasedCode: Char get() = 'N'
    }

    data class TypeIndex(val index: Int) : IrHeapType {
        override val mnemonic: String get() = index.toString()
        override val erasedCode: Char get() = 'R'
    }
}

/**
 * Scalar, vector, and generalized reference value types supported by the Core Wasm typed IR (ADR-0033).
 */
sealed interface IrValType {
    val mnemonic: String

    /**
     * Erased single-character value kind (`I`, `J`, `F`, `D`, `X`, `R`, `E`, `N`) used for JVM
     * storage layout and multi-value tuple class naming (`$Result_*`).
     */
    val erasedCode: Char

    /** Alias of [erasedCode] retained for backward compatibility with scalar-code callers. */
    val signatureCode: Char get() = erasedCode

    fun isRef(): Boolean = this is Ref

    fun isNullableRef(): Boolean = this is Ref && nullable

    fun isDefaultable(): Boolean = this !is Ref || nullable

    fun isFuncRefHierarchy(): Boolean =
        this is Ref && (heapType == IrHeapType.Func || heapType is IrHeapType.TypeIndex)

    fun isExternRefHierarchy(): Boolean =
        this is Ref && heapType == IrHeapType.Extern

    fun isExnRefHierarchy(): Boolean =
        this is Ref && (heapType == IrHeapType.Exn || heapType == IrHeapType.NoExn)

    /**
     * Module-local / abstract assignability check. When comparing concrete [IrHeapType.TypeIndex]
     * values that may have distinct indices across or within modules, use
     * [IrTypeCanonicalizer.isSubtypeOf] with module digests.
     */
    fun isAssignableTo(expected: IrValType): Boolean =
        IrTypeCanonicalizer.isSubtypeOf(this, expected, null, null)

    data object I32 : IrValType {
        override val mnemonic: String get() = "i32"
        override val erasedCode: Char get() = 'I'
    }

    data object I64 : IrValType {
        override val mnemonic: String get() = "i64"
        override val erasedCode: Char get() = 'J'
    }

    data object F32 : IrValType {
        override val mnemonic: String get() = "f32"
        override val erasedCode: Char get() = 'F'
    }

    data object F64 : IrValType {
        override val mnemonic: String get() = "f64"
        override val erasedCode: Char get() = 'D'
    }

    data object V128 : IrValType {
        override val mnemonic: String get() = "v128"
        override val erasedCode: Char get() = 'X'
    }

    data class Ref(
        val nullable: Boolean,
        val heapType: IrHeapType,
    ) : IrValType {
        override val erasedCode: Char get() = heapType.erasedCode

        override val mnemonic: String
            get() = when {
                nullable && heapType == IrHeapType.Func -> "funcref"
                nullable && heapType == IrHeapType.Extern -> "externref"
                nullable && heapType == IrHeapType.Exn -> "exnref"
                nullable && heapType == IrHeapType.NoExn -> "nullexnref"
                nullable -> "(ref null ${heapType.mnemonic})"
                else -> "(ref ${heapType.mnemonic})"
            }
    }

    companion object {
        val FUNCREF: Ref = Ref(nullable = true, heapType = IrHeapType.Func)
        val EXTERNREF: Ref = Ref(nullable = true, heapType = IrHeapType.Extern)
        val EXNREF: Ref = Ref(nullable = true, heapType = IrHeapType.Exn)
        val NULLEXNREF: Ref = Ref(nullable = true, heapType = IrHeapType.NoExn)
        val NON_NULL_FUNCREF: Ref = Ref(nullable = false, heapType = IrHeapType.Func)
        val NON_NULL_EXTERNREF: Ref = Ref(nullable = false, heapType = IrHeapType.Extern)
        val NON_NULL_EXNREF: Ref = Ref(nullable = false, heapType = IrHeapType.Exn)
    }
}

/**
 * Computes module-independent Merkle structural digests (43-char unpadded Base64URL SHA-256) and
 * LL(1) canonical structural signatures for WebAssembly 3.0 function-references types (ADR-0033).
 */
object IrTypeCanonicalizer {
    private val BASE64_URL = Base64.getUrlEncoder().withoutPadding()

    fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return BASE64_URL.encodeToString(digest)
    }

    /**
     * Encodes [vt] using the ADR-0033 LL(1) token grammar:
     * - Scalars and nullable abstract refs: `I`, `J`, `F`, `D`, `X`, `R`, `E`, `N`, `Z`
     * - Non-null abstract refs: `!R`, `!E`, `!N`, `!Z`
     * - Concrete function refs: `?#<digest>;` / `!#<digest>;` (self-ref inside `type[idx]`: `?@0;` / `!@0;`)
     */
    fun encodeValType(
        vt: IrValType,
        digests: List<String>?,
        selfTypeIndex: Int = -1,
    ): String = when (vt) {
        IrValType.I32 -> "I"
        IrValType.I64 -> "J"
        IrValType.F32 -> "F"
        IrValType.F64 -> "D"
        IrValType.V128 -> "X"
        is IrValType.Ref -> {
            val nullable = vt.nullable
            when (val ht = vt.heapType) {
                IrHeapType.Func -> if (nullable) "R" else "!R"
                IrHeapType.Extern -> if (nullable) "E" else "!E"
                IrHeapType.Exn -> if (nullable) "N" else "!N"
                IrHeapType.NoExn -> if (nullable) "Z" else "!Z"
                is IrHeapType.TypeIndex -> {
                    val prefix = if (nullable) "?" else "!"
                    when {
                        ht.index == selfTypeIndex -> "${prefix}@0;"
                        digests != null -> {
                            val d = digests.getOrNull(ht.index)
                                ?: error("Missing canonical digest for type index ${ht.index}")
                            "${prefix}#${d};"
                        }
                        else -> "${prefix}@${ht.index};"
                    }
                }
            }
        }
    }

    fun encodeFuncSignature(
        params: List<IrValType>,
        results: List<IrValType>,
        digests: List<String>?,
        selfTypeIndex: Int = -1,
    ): String = buildString {
        append('(')
        for (p in params) append(encodeValType(p, digests, selfTypeIndex))
        append(')')
        if (results.isEmpty()) {
            append('V')
        } else {
            for (r in results) append(encodeValType(r, digests, selfTypeIndex))
        }
    }

    /**
     * Canonicalizes a module's type section in ascending index order, computing each type's
     * canonical signature and Merkle structural digest in linear time over the type AST.
     */
    fun canonicalizeTypes(rawTypes: List<IrFuncType>): Pair<List<IrFuncType>, List<String>> {
        val canonicalTypes = ArrayList<IrFuncType>(rawTypes.size)
        val digests = ArrayList<String>(rawTypes.size)
        for (idx in rawTypes.indices) {
            val raw = rawTypes[idx]
            val sig = encodeFuncSignature(raw.params, raw.results, digests, selfTypeIndex = idx)
            val digest = sha256Base64Url(sig)
            digests += digest
            canonicalTypes += IrFuncType(raw.params, raw.results, sig)
        }
        return canonicalTypes to digests
    }

    fun isSubtypeOf(
        actual: IrValType,
        expected: IrValType,
        actualDigests: List<String>?,
        expectedDigests: List<String>?,
    ): Boolean {
        if (actual !is IrValType.Ref || expected !is IrValType.Ref) {
            return actual == expected
        }
        if (actual.nullable && !expected.nullable) {
            return false
        }
        val ah = actual.heapType
        val eh = expected.heapType
        return when {
            ah == eh && ah !is IrHeapType.TypeIndex -> true
            ah is IrHeapType.TypeIndex && eh is IrHeapType.TypeIndex -> {
                if (actualDigests != null && expectedDigests != null) {
                    val ad = actualDigests.getOrNull(ah.index) ?: return false
                    val ed = expectedDigests.getOrNull(eh.index) ?: return false
                    ad == ed
                } else {
                    ah.index == eh.index
                }
            }
            ah is IrHeapType.TypeIndex && eh == IrHeapType.Func -> true
            ah == IrHeapType.NoExn && eh == IrHeapType.Exn -> true
            else -> false
        }
    }

    fun areEquivalent(
        a: IrValType,
        b: IrValType,
        aDigests: List<String>?,
        bDigests: List<String>?,
    ): Boolean = isSubtypeOf(a, b, aDigests, bDigests) && isSubtypeOf(b, a, bDigests, aDigests)
}

/**
 * Stack element type carried in [IrTypedInsn.stackBefore] and [IrTypedInsn.stackAfter].
 */
sealed interface IrStackType {
    val mnemonic: String

    /** Concrete known value type. */
    data class Concrete(val valType: IrValType) : IrStackType {
        override val mnemonic: String get() = valType.mnemonic
    }

    /** Polymorphic bottom value produced inside unreachable stack regions. */
    data object Unknown : IrStackType {
        override val mnemonic: String get() = "?"
    }

    /** Polymorphic bottom reference value (`ref bot`) produced by `ref.as_non_null` / `br_on_null` on unreachable stacks. */
    data object UnknownRef : IrStackType {
        override val mnemonic: String get() = "?ref"
    }
}

/**
 * Mutability of a Core Wasm global variable.
 */
enum class IrMutability(val mnemonic: String) {
    CONST("const"),
    VAR("var"),
}

/**
 * Structural function signature in the Core Wasm type section.
 */
data class IrFuncType(
    val params: List<IrValType>,
    val results: List<IrValType>,
    val canonicalSignature: String = IrTypeCanonicalizer.encodeFuncSignature(params, results, null),
) {
    /**
     * Compatibility alias of [canonicalSignature] retained for callers and tests.
     */
    val compactSignature: String get() = canonicalSignature
}

/**
 * Kind of structured Core Wasm control block.
 */
enum class IrBlockKind(val mnemonic: String) {
    FUNCTION("func"),
    BLOCK("block"),
    LOOP("loop"),
    IF("if"),
    TRY_TABLE("try_table"),
}

/**
 * Syntactic blocktype immediate encoded on `block`, `loop`, and `if`.
 */
sealed interface IrBlockType {
    data object Empty : IrBlockType
    data class Value(val type: IrValType) : IrBlockType
    data class TypeRef(val typeIndex: Int) : IrBlockType
}

/**
 * Control-block descriptor with resolved signature and instruction bounds.
 */
data class IrBlockInfo(
    val id: Int,
    val kind: IrBlockKind,
    val blockType: IrBlockType,
    val params: List<IrValType>,
    val results: List<IrValType>,
    val branchLabelTypes: List<IrValType>,
    val startInsnIndex: Int,
    val elseInsnIndex: Int?,
    val endInsnIndex: Int,
)

/**
 * Resolved branch target referenced by `br`, `br_if`, `br_table`, and `try_table` catch clauses.
 */
data class IrBranchTarget(
    val depth: Int,
    val targetBlockId: Int,
    val targetKind: IrBlockKind,
    val labelTypes: List<IrValType>,
    val unwindHeight: Int,
)

/**
 * Resolved catch clause attached to a WebAssembly 3.0 `try_table` instruction.
 */
sealed interface IrCatchClause {
    val target: IrBranchTarget

    data class Catch(
        val tagIndex: Int,
        val tagType: IrFuncType,
        override val target: IrBranchTarget,
    ) : IrCatchClause

    data class CatchRef(
        val tagIndex: Int,
        val tagType: IrFuncType,
        override val target: IrBranchTarget,
    ) : IrCatchClause

    data class CatchAll(
        override val target: IrBranchTarget,
    ) : IrCatchClause

    data class CatchAllRef(
        override val target: IrBranchTarget,
    ) : IrCatchClause
}

/**
 * Limits for a table or linear memory (32-bit address space).
 */
data class IrLimits(
    val min: Long,
    val max: Long?,
)

/**
 * Descriptor of a Core Wasm table.
 */
data class IrTableType(
    val elementType: IrValType,
    val limits: IrLimits,
)

/**
 * Descriptor of a Core Wasm 32-bit linear memory.
 */
data class IrMemoryType(
    val initialPages: Int,
    val maxPages: Int?,
)

/**
 * Descriptor of a Core Wasm global.
 */
data class IrGlobalType(
    val valueType: IrValType,
    val mutability: IrMutability,
)

/**
 * Imported entity occupying the head of its respective module index space.
 */
sealed interface IrImport {
    val module: String
    val name: String

    data class Func(
        override val module: String,
        override val name: String,
        val typeIndex: Int,
        val funcIndex: Int,
    ) : IrImport

    data class Table(
        override val module: String,
        override val name: String,
        val tableType: IrTableType,
        val tableIndex: Int,
    ) : IrImport

    data class Memory(
        override val module: String,
        override val name: String,
        val memoryType: IrMemoryType,
        val memoryIndex: Int,
    ) : IrImport

    data class Global(
        override val module: String,
        override val name: String,
        val globalType: IrGlobalType,
        val globalIndex: Int,
    ) : IrImport

    data class Tag(
        override val module: String,
        override val name: String,
        val typeIndex: Int,
        val tagIndex: Int,
    ) : IrImport
}

/**
 * External kind of an exported module entity.
 */
enum class IrExportKind(val mnemonic: String) {
    FUNCTION("func"),
    TABLE("table"),
    MEMORY("memory"),
    GLOBAL("global"),
    TAG("tag"),
}

/**
 * Exported entity descriptor.
 */
data class IrExport(
    val name: String,
    val kind: IrExportKind,
    val index: Int,
)

/**
 * Single constant-expression operator supported by MVP, reference-types, and extended-const.
 */
sealed interface IrConstOp {
    data class I32Const(val value: Int) : IrConstOp
    data class I64Const(val value: Long) : IrConstOp
    data class F32Const(val rawBits: Int) : IrConstOp
    data class F64Const(val rawBits: Long) : IrConstOp
    data class V128Const(val lo: Long, val hi: Long) : IrConstOp
    data class GlobalGet(val globalIndex: Int, val valType: IrValType) : IrConstOp
    data class RefNull(val valType: IrValType) : IrConstOp
    data class RefFunc(val funcIndex: Int) : IrConstOp
    data object I32Add : IrConstOp
    data object I32Sub : IrConstOp
    data object I32Mul : IrConstOp
    data object I64Add : IrConstOp
    data object I64Sub : IrConstOp
    data object I64Mul : IrConstOp
}

/**
 * Typed constant initializer expression used in globals, active data/element offsets, and element items.
 */
data class IrConstExpr(
    val ops: List<IrConstOp>,
    val resultType: IrValType,
)

/**
 * Defined Core Wasm global.
 */
data class IrGlobal(
    val index: Int,
    val type: IrGlobalType,
    val initExpr: IrConstExpr,
    val debugName: String? = null,
)

/**
 * Defined Core Wasm table.
 */
data class IrTable(
    val index: Int,
    val type: IrTableType,
    val initExpr: IrConstExpr? = null,
    val debugName: String? = null,
)

/**
 * Defined Core Wasm linear memory.
 */
data class IrMemory(
    val index: Int,
    val type: IrMemoryType,
    val debugName: String? = null,
)

/**
 * Defined Core Wasm exception tag (attribute `0x00`, empty result list).
 */
data class IrTag(
    val index: Int,
    val typeIndex: Int,
    val type: IrFuncType,
    val debugName: String? = null,
)

/**
 * Core Wasm element segment (active, passive, or declarative).
 */
sealed interface IrElementSegment {
    val index: Int
    val elementType: IrValType
    val items: List<IrConstExpr>

    data class Active(
        override val index: Int,
        val tableIndex: Int,
        val offset: IrConstExpr,
        override val elementType: IrValType,
        override val items: List<IrConstExpr>,
    ) : IrElementSegment

    data class Passive(
        override val index: Int,
        override val elementType: IrValType,
        override val items: List<IrConstExpr>,
    ) : IrElementSegment

    data class Declarative(
        override val index: Int,
        override val elementType: IrValType,
        override val items: List<IrConstExpr>,
    ) : IrElementSegment
}

/**
 * Core Wasm linear-memory data segment (active or passive).
 */
sealed interface IrDataSegment {
    val index: Int
    val bytes: ByteArray

    data class Active(
        override val index: Int,
        val memoryIndex: Int,
        val offset: IrConstExpr,
        override val bytes: ByteArray,
    ) : IrDataSegment {
        override fun equals(other: Any?): Boolean =
            other is Active &&
                index == other.index &&
                memoryIndex == other.memoryIndex &&
                offset == other.offset &&
                bytes.contentEquals(other.bytes)

        override fun hashCode(): Int {
            var result = index
            result = 31 * result + memoryIndex
            result = 31 * result + offset.hashCode()
            result = 31 * result + bytes.contentHashCode()
            return result
        }
    }

    data class Passive(
        override val index: Int,
        override val bytes: ByteArray,
    ) : IrDataSegment {
        override fun equals(other: Any?): Boolean =
            other is Passive &&
                index == other.index &&
                bytes.contentEquals(other.bytes)

        override fun hashCode(): Int {
            var result = index
            result = 31 * result + bytes.contentHashCode()
            return result
        }
    }
}

/**
 * Parameter or local slot inside a Core Wasm function.
 */
data class IrLocal(
    val index: Int,
    val valType: IrValType,
    val isParam: Boolean,
    val debugName: String? = null,
)

/**
 * Instruction paired with its Wasm byte offset and resolved operand stack types before/after execution.
 */
data class IrTypedInsn(
    val wasmOffset: Int,
    val op: WasmOp,
    val stackBefore: List<IrStackType>,
    val stackAfter: List<IrStackType>,
    val polymorphicBefore: Boolean,
    val polymorphicAfter: Boolean,
    val frameBaseHeight: Int,
)

/**
 * Defined Core Wasm function with resolved locals, blocks, and typed instruction sequence.
 */
data class IrFunction(
    val index: Int,
    val typeIndex: Int,
    val type: IrFuncType,
    val params: List<IrLocal>,
    val locals: List<IrLocal>,
    val blocks: List<IrBlockInfo>,
    val instructions: List<IrTypedInsn>,
    val debugName: String? = null,
) {
    val allLocals: List<IrLocal> = params + locals
}

/**
 * Parser-independent typed IR for a single Core Wasm module.
 */
data class IrModule(
    val moduleIndex: Int,
    val moduleName: String?,
    val types: List<IrFuncType>,
    val imports: List<IrImport>,
    val definedFunctions: List<IrFunction>,
    val definedTables: List<IrTable>,
    val definedMemories: List<IrMemory>,
    val definedGlobals: List<IrGlobal>,
    val exports: List<IrExport>,
    val startFunctionIndex: Int?,
    val elements: List<IrElementSegment>,
    val dataSegments: List<IrDataSegment>,
    val dataCount: Int?,
    val definedTags: List<IrTag> = emptyList(),
    val typeDigests: List<String> = emptyList(),
) {
    val resolvedTypeDigests: List<String> =
        if (typeDigests.size == types.size) typeDigests else IrTypeCanonicalizer.canonicalizeTypes(types).second

    fun canonicalValType(vt: IrValType): String =
        IrTypeCanonicalizer.encodeValType(vt, resolvedTypeDigests)

    fun isSubtypeOf(actual: IrValType, expected: IrValType): Boolean =
        IrTypeCanonicalizer.isSubtypeOf(actual, expected, resolvedTypeDigests, resolvedTypeDigests)
    val importedFunctions: List<IrImport.Func> = imports.filterIsInstance<IrImport.Func>()
    val importedTables: List<IrImport.Table> = imports.filterIsInstance<IrImport.Table>()
    val importedMemories: List<IrImport.Memory> = imports.filterIsInstance<IrImport.Memory>()
    val importedGlobals: List<IrImport.Global> = imports.filterIsInstance<IrImport.Global>()
    val importedTags: List<IrImport.Tag> = imports.filterIsInstance<IrImport.Tag>()

    private val functionTypesByIndex: List<IrFuncType> = buildList {
        for (imp in importedFunctions) add(types[imp.typeIndex])
        for (fn in definedFunctions) add(fn.type)
    }

    private val tableTypesByIndex: List<IrTableType> = buildList {
        for (imp in importedTables) add(imp.tableType)
        for (t in definedTables) add(t.type)
    }

    private val memoryTypesByIndex: List<IrMemoryType> = buildList {
        for (imp in importedMemories) add(imp.memoryType)
        for (m in definedMemories) add(m.type)
    }

    private val globalTypesByIndex: List<IrGlobalType> = buildList {
        for (imp in importedGlobals) add(imp.globalType)
        for (g in definedGlobals) add(g.type)
    }

    private val tagTypesByIndex: List<IrFuncType> = buildList {
        for (imp in importedTags) add(types[imp.typeIndex])
        for (t in definedTags) add(t.type)
    }

    val totalFunctionCount: Int get() = functionTypesByIndex.size
    val totalTableCount: Int get() = tableTypesByIndex.size
    val totalMemoryCount: Int get() = memoryTypesByIndex.size
    val totalGlobalCount: Int get() = globalTypesByIndex.size
    val totalTagCount: Int get() = tagTypesByIndex.size

    fun functionTypeOrNull(funcIndex: Int): IrFuncType? = functionTypesByIndex.getOrNull(funcIndex)
    fun tableTypeOrNull(tableIndex: Int): IrTableType? = tableTypesByIndex.getOrNull(tableIndex)
    fun memoryTypeOrNull(memoryIndex: Int): IrMemoryType? = memoryTypesByIndex.getOrNull(memoryIndex)
    fun globalTypeOrNull(globalIndex: Int): IrGlobalType? = globalTypesByIndex.getOrNull(globalIndex)
    fun tagTypeOrNull(tagIndex: Int): IrFuncType? = tagTypesByIndex.getOrNull(tagIndex)
}
