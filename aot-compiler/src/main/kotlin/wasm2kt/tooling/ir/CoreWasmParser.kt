package wasm2kt.tooling.ir

/**
 * Self-contained Kotlin Core WebAssembly binary parser and validator that decodes `.wasm` bytes
 * directly into parser-independent typed IR ([IrModule]) without external parser dependencies
 * (ADR-0030, Issue #328).
 */
object CoreWasmParser {
    fun parse(wasmBytes: ByteArray, moduleIndex: Int = 0): IrModule =
        ModuleBinaryParser(wasmBytes, moduleIndex).parse()
}

private data class NameSectionData(
    val moduleName: String?,
    val functionNames: Map<Int, String>,
    val localNames: Map<Int, Map<Int, String>>,
    val tableNames: Map<Int, String>,
    val memoryNames: Map<Int, String>,
    val globalNames: Map<Int, String>,
    val tagNames: Map<Int, String>,
)

private data class ControlFrame(
    val blockId: Int,
    val kind: IrBlockKind,
    val blockType: IrBlockType,
    val params: List<IrValType>,
    val results: List<IrValType>,
    val startInsnIndex: Int,
    var elseInsnIndex: Int? = null,
    val baseHeight: Int,
    var unreachable: Boolean = false,
    val newlyInitializedLocals: MutableList<Int> = mutableListOf(),
) {
    val labelTypes: List<IrValType>
        get() = if (kind == IrBlockKind.LOOP) params else results
}

private class ModuleBinaryParser(
    private val wasmBytes: ByteArray,
    private val moduleIndex: Int,
) {
    private var irTypes: List<IrFuncType> = emptyList()
    private var typeDigests: List<String> = emptyList()
    private var irImports: List<IrImport> = emptyList()
    private var importedFuncTypes: List<IrFuncType> = emptyList()
    private var importedTableTypes: List<IrTableType> = emptyList()
    private var importedMemoryTypes: List<IrMemoryType> = emptyList()
    private var importedGlobalTypes: List<IrGlobalType> = emptyList()
    private var importedTagTypes: List<IrFuncType> = emptyList()

    private var funcTypeIndices: IntArray = IntArray(0)
    private var allFuncTypeIndices: IntArray = IntArray(0)
    private var allFuncTypes: List<IrFuncType> = emptyList()

    private var irTables: List<IrTable> = emptyList()
    private var irMemories: List<IrMemory> = emptyList()
    private var irTags: List<IrTag> = emptyList()
    private var irGlobals: List<IrGlobal> = emptyList()
    private var allTableTypes: List<IrTableType> = emptyList()
    private var allMemoryTypes: List<IrMemoryType> = emptyList()
    private var allTagTypes: List<IrFuncType> = emptyList()
    private var allGlobalTypes: List<IrGlobalType> = emptyList()

    private var irExports: List<IrExport> = emptyList()
    private var startFunctionIndex: Int? = null
    private var irElements: List<IrElementSegment> = emptyList()
    private var dataCount: Int? = null
    private var irDataSegments: List<IrDataSegment> = emptyList()

    private var codeSectionRange: IntRange? = null
    private var nameSectionRange: IntRange? = null

    fun parse(): IrModule {
        if (!WasmBinaryReader.hasValidHeader(wasmBytes)) {
            throw IllegalArgumentException("Malformed core module $moduleIndex: invalid Wasm magic/version")
        }
        val cursor = WasmByteCursor(wasmBytes, WasmBinaryReader.WASM_HEADER.size)
        var lastSectionRank = 0
        val rawSlices = HashMap<Int, IntRange>()

        // Pass 1: validate section framing, ordering, and UTF-8 custom section names.
        while (cursor.hasRemaining()) {
            val sectionId = cursor.readByte()
            val sectionSize = cursor.readUleb32()
            if (sectionSize > cursor.remaining) {
                throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: truncated section $sectionId (declared $sectionSize, remaining ${cursor.remaining})",
                )
            }
            val start = cursor.pos
            val end = start + sectionSize
            if (sectionId == SECTION_CUSTOM) {
                val secCursor = WasmByteCursor(wasmBytes, start, end)
                val customName = secCursor.readUtf8Name()
                if (customName == "name" && nameSectionRange == null) {
                    nameSectionRange = secCursor.pos until end
                }
            } else {
                val rank = sectionOrderRank(sectionId)
                    ?: throw IllegalArgumentException(
                        "Malformed core module $moduleIndex: invalid section id $sectionId",
                    )
                if (rank <= lastSectionRank) {
                    throw IllegalArgumentException(
                        "Malformed core module $moduleIndex: out-of-order or duplicate section $sectionId",
                    )
                }
                lastSectionRank = rank
                rawSlices[sectionId] = start until end
            }
            cursor.pos = end
        }

        // Parse optional `name` custom section non-fatally per WebAssembly specification.
        val names = nameSectionRange?.let { parseNameSectionNonFatal(it) }

        // Pass 2: decode module metadata sections in dependency order.
        rawSlices[SECTION_TYPE]?.let {
            val (canonTypes, digests) = parseTypeSection(it)
            irTypes = canonTypes
            typeDigests = digests
        }
        rawSlices[SECTION_IMPORT]?.let { irImports = parseImportSection(it) }

        val importedFuncs = irImports.filterIsInstance<IrImport.Func>()
        importedFuncTypes = importedFuncs.map { irTypes[it.typeIndex] }
        importedTableTypes = irImports.filterIsInstance<IrImport.Table>().map { it.tableType }
        importedMemoryTypes = irImports.filterIsInstance<IrImport.Memory>().map { it.memoryType }
        importedGlobalTypes = irImports.filterIsInstance<IrImport.Global>().map { it.globalType }
        importedTagTypes = irImports.filterIsInstance<IrImport.Tag>().map { irTypes[it.typeIndex] }

        rawSlices[SECTION_FUNCTION]?.let { funcTypeIndices = parseFunctionSection(it) }
        allFuncTypeIndices = IntArray(importedFuncs.size + funcTypeIndices.size).also { arr ->
            for (i in importedFuncs.indices) arr[i] = importedFuncs[i].typeIndex
            for (i in funcTypeIndices.indices) arr[importedFuncs.size + i] = funcTypeIndices[i]
        }
        allFuncTypes = buildList(importedFuncTypes.size + funcTypeIndices.size) {
            addAll(importedFuncTypes)
            for (typeIdx in funcTypeIndices) {
                add(requireFuncType(typeIdx, null))
            }
        }

        rawSlices[SECTION_TABLE]?.let { irTables = parseTableSection(it, names) }
        rawSlices[SECTION_MEMORY]?.let { irMemories = parseMemorySection(it, names) }
        rawSlices[SECTION_TAG]?.let { irTags = parseTagSection(it, names) }
        rawSlices[SECTION_GLOBAL]?.let { irGlobals = parseGlobalSection(it, names) }

        allTableTypes = importedTableTypes + irTables.map { it.type }
        allMemoryTypes = importedMemoryTypes + irMemories.map { it.type }
        allTagTypes = importedTagTypes + irTags.map { it.type }
        allGlobalTypes = importedGlobalTypes + irGlobals.map { it.type }

        rawSlices[SECTION_EXPORT]?.let { irExports = parseExportSection(it) }
        rawSlices[SECTION_START]?.let { startFunctionIndex = parseStartSection(it) }
        rawSlices[SECTION_ELEMENT]?.let { irElements = parseElementSection(it) }
        rawSlices[SECTION_DATACOUNT]?.let { dataCount = parseDataCountSection(it) }
        rawSlices[SECTION_DATA]?.let { irDataSegments = parseDataSection(it) }

        if (dataCount != null && dataCount != irDataSegments.size) {
            throw IllegalArgumentException(
                "DataCount mismatch in core module $moduleIndex: datacount=$dataCount, data segments=${irDataSegments.size}",
            )
        }

        codeSectionRange = rawSlices[SECTION_CODE]
        val declaredFuncs = collectDeclaredFuncs(irExports)
        val exportNameByFunc = irExports
            .filter { it.kind == IrExportKind.FUNCTION }
            .associateBy({ it.index }, { it.name })

        val usesDataCountState = BooleanArray(1)
        val definedFunctions = parseCodeSection(
            range = codeSectionRange,
            names = names,
            exportNameByFunc = exportNameByFunc,
            declaredFuncs = declaredFuncs,
            usesDataCountState = usesDataCountState,
        )

        if (usesDataCountState[0] && dataCount == null) {
            throw IllegalArgumentException(
                "memory.init or data.drop requires DataCount section in core module $moduleIndex",
            )
        }

        return IrModule(
            moduleIndex = moduleIndex,
            moduleName = names?.moduleName?.takeIf { it.isNotEmpty() },
            types = irTypes,
            imports = irImports,
            definedFunctions = definedFunctions,
            definedTables = irTables,
            definedMemories = irMemories,
            definedGlobals = irGlobals,
            exports = irExports,
            startFunctionIndex = startFunctionIndex,
            elements = irElements,
            dataSegments = irDataSegments,
            dataCount = dataCount,
            definedTags = irTags,
            typeDigests = typeDigests,
        )
    }

    private fun isSubtype(actual: IrValType, expected: IrValType): Boolean =
        IrTypeCanonicalizer.isSubtypeOf(actual, expected, typeDigests, typeDigests)

    // ---------------------------------------------------------------- Section Decoders

    private fun parseTypeSection(range: IntRange): Pair<List<IrFuncType>, List<String>> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "type section")
        val rawTypes = ArrayList<IrFuncType>(count)
        for (idx in 0 until count) {
            when (val form = c.readByte()) {
                0x60 -> {
                    val paramCount = readVectorCount(c, "type[$idx].params")
                    val params = List(paramCount) { readValType(c, null, "type[$idx].param", maxValidTypeIndexInclusive = idx) }
                    val resultCount = readVectorCount(c, "type[$idx].results")
                    val results = List(resultCount) { readValType(c, null, "type[$idx].result", maxValidTypeIndexInclusive = idx) }
                    rawTypes += IrFuncType(params, results)
                }
                0x4E, 0x4F, 0x50, 0x5E, 0x5F -> throw UnsupportedWasmFeatureException(
                    feature = "wasm-gc",
                    moduleIndex = moduleIndex,
                    detail = "GC/subtyping type definition (0x${form.toString(16)}) at type[$idx] is not supported",
                )
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid type form 0x${form.toString(16)} at type[$idx]",
                )
            }
        }
        requireSectionConsumed(c, "type")
        return IrTypeCanonicalizer.canonicalizeTypes(rawTypes)
    }

    private fun parseImportSection(range: IntRange): List<IrImport> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "import section")
        val out = ArrayList<IrImport>(count)
        var nextFunc = 0
        var nextTable = 0
        var nextMem = 0
        var nextGlobal = 0
        var nextTag = 0
        for (i in 0 until count) {
            val module = c.readUtf8Name()
            val name = c.readUtf8Name()
            when (val kind = c.readByte()) {
                0x00 -> {
                    val typeIdx = c.readUleb32()
                    requireFuncType(typeIdx, null)
                    out += IrImport.Func(module, name, typeIdx, nextFunc++)
                }
                0x01 -> {
                    val elemType = readRefType(c, "import table '$module.$name'")
                    val limits = readLimits(c, isMemory = false, "import table '$module.$name'")
                    out += IrImport.Table(module, name, IrTableType(elemType, limits), nextTable++)
                }
                0x02 -> {
                    val limits = readLimits(c, isMemory = true, "import memory '$module.$name'")
                    out += IrImport.Memory(module, name, IrMemoryType(limits.min.toInt(), limits.max?.toInt()), nextMem++)
                }
                0x03 -> {
                    val valType = readValType(c, null, "import global '$module.$name'")
                    val mut = readMutability(c, "import global '$module.$name'")
                    out += IrImport.Global(module, name, IrGlobalType(valType, mut), nextGlobal++)
                }
                0x04 -> {
                    val typeIdx = readTagTypeIndex(c, "import tag '$module.$name'")
                    out += IrImport.Tag(module, name, typeIdx, nextTag++)
                }
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid import kind 0x${kind.toString(16)}",
                )
            }
        }
        requireSectionConsumed(c, "import")
        return out
    }

    private fun parseFunctionSection(range: IntRange): IntArray {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "function section")
        val out = IntArray(count)
        for (i in 0 until count) {
            val typeIdx = c.readUleb32()
            requireFuncType(typeIdx, null)
            out[i] = typeIdx
        }
        requireSectionConsumed(c, "function")
        return out
    }

    private fun parseTableSection(range: IntRange, names: NameSectionData?): List<IrTable> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "table section")
        val out = ArrayList<IrTable>(count)
        for (i in 0 until count) {
            val tableIndex = importedTableTypes.size + i
            val hasInitExpr = c.peekByte() == 0x40
            val elemType: IrValType
            val limits: IrLimits
            val initExpr: IrConstExpr?
            if (hasInitExpr) {
                c.readByte() // 0x40 prefix
                val reserved = c.readByte()
                if (reserved != 0x00) {
                    throw IllegalArgumentException(
                        "Malformed core module $moduleIndex: invalid table initializer reserved byte 0x${reserved.toString(16)} at table[$tableIndex]",
                    )
                }
                elemType = readRefType(c, "table[$tableIndex]")
                limits = readLimits(c, isMemory = false, "table[$tableIndex]")
                initExpr = parseConstExpr(c, elemType, "table[$tableIndex].init", importedGlobalTypes)
            } else {
                elemType = readRefType(c, "table[$tableIndex]")
                if (!elemType.isDefaultable()) {
                    throw IllegalArgumentException(
                        "Invalid core module $moduleIndex: table $tableIndex with non-defaultable element type ${elemType.mnemonic} requires an initializer expression",
                    )
                }
                limits = readLimits(c, isMemory = false, "table[$tableIndex]")
                initExpr = null
            }
            out += IrTable(
                index = tableIndex,
                type = IrTableType(elemType, limits),
                initExpr = initExpr,
                debugName = names?.tableNames?.get(tableIndex)?.takeIf { it.isNotEmpty() },
            )
        }
        requireSectionConsumed(c, "table")
        return out
    }

    private fun parseMemorySection(range: IntRange, names: NameSectionData?): List<IrMemory> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "memory section")
        val out = ArrayList<IrMemory>(count)
        for (i in 0 until count) {
            val memIndex = importedMemoryTypes.size + i
            val limits = readLimits(c, isMemory = true, "memory[$memIndex]")
            out += IrMemory(
                index = memIndex,
                type = IrMemoryType(limits.min.toInt(), limits.max?.toInt()),
                debugName = names?.memoryNames?.get(memIndex)?.takeIf { it.isNotEmpty() },
            )
        }
        requireSectionConsumed(c, "memory")
        return out
    }

    private fun parseTagSection(range: IntRange, names: NameSectionData?): List<IrTag> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "tag section")
        val out = ArrayList<IrTag>(count)
        for (i in 0 until count) {
            val tagIdx = importedTagTypes.size + i
            val typeIdx = readTagTypeIndex(c, "tag[$tagIdx]")
            val ft = irTypes[typeIdx]
            out += IrTag(
                index = tagIdx,
                typeIndex = typeIdx,
                type = ft,
                debugName = names?.tagNames?.get(tagIdx)?.takeIf { it.isNotEmpty() },
            )
        }
        requireSectionConsumed(c, "tag")
        return out
    }

    private fun readTagTypeIndex(c: WasmByteCursor, contextDesc: String): Int {
        val attr = c.readByte()
        if (attr != 0x00) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: invalid tag attribute 0x${attr.toString(16)} in $contextDesc",
            )
        }
        val typeIdx = c.readUleb32()
        val ft = requireFuncType(typeIdx, null)
        if (ft.results.isNotEmpty()) {
            throw IllegalArgumentException(
                "Invalid core module $moduleIndex: tag type $typeIdx in $contextDesc must have empty results, got ${ft.compactSignature}",
            )
        }
        return typeIdx
    }

    private fun parseGlobalSection(range: IntRange, names: NameSectionData?): List<IrGlobal> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "global section")
        val out = ArrayList<IrGlobal>(count)
        // WebAssembly 3.0 allows constant initializers in the global section to reference
        // imported immutable globals as well as previously defined immutable globals in the same
        // module. Preserve exact global indices by appending every defined global's type after
        // validating its own initializer; parseConstExpr rejects mutable entries and out-of-bounds
        // (self/forward) indices.
        val visibleGlobals = ArrayList<IrGlobalType>(importedGlobalTypes.size + count)
        visibleGlobals.addAll(importedGlobalTypes)
        for (i in 0 until count) {
            val globalIdx = importedGlobalTypes.size + i
            val valType = readValType(c, null, "global[$globalIdx]")
            val mut = readMutability(c, "global[$globalIdx]")
            val initExpr = parseConstExpr(c, valType, "global[$globalIdx].init", visibleGlobals)
            val globalType = IrGlobalType(valType, mut)
            out += IrGlobal(
                index = globalIdx,
                type = globalType,
                initExpr = initExpr,
                debugName = names?.globalNames?.get(globalIdx)?.takeIf { it.isNotEmpty() },
            )
            visibleGlobals += globalType
        }
        requireSectionConsumed(c, "global")
        return out
    }

    private fun parseExportSection(range: IntRange): List<IrExport> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "export section")
        val seenNames = HashSet<String>(count)
        val out = ArrayList<IrExport>(count)
        for (i in 0 until count) {
            val name = c.readUtf8Name()
            if (!seenNames.add(name)) {
                throw IllegalArgumentException("Duplicate export name '$name' in core module $moduleIndex")
            }
            val kindByte = c.readByte()
            val index = c.readUleb32()
            val kind = when (kindByte) {
                0x00 -> {
                    requireFunctionType(index, null)
                    IrExportKind.FUNCTION
                }
                0x01 -> {
                    if (index !in allTableTypes.indices) {
                        throw IllegalArgumentException(
                            "Export '$name' references out-of-bounds table $index in core module $moduleIndex",
                        )
                    }
                    IrExportKind.TABLE
                }
                0x02 -> {
                    if (index !in allMemoryTypes.indices) {
                        throw IllegalArgumentException(
                            "Export '$name' references out-of-bounds memory $index in core module $moduleIndex",
                        )
                    }
                    IrExportKind.MEMORY
                }
                0x03 -> {
                    if (index !in allGlobalTypes.indices) {
                        throw IllegalArgumentException(
                            "Export '$name' references out-of-bounds global $index in core module $moduleIndex",
                        )
                    }
                    IrExportKind.GLOBAL
                }
                0x04 -> {
                    if (index !in allTagTypes.indices) {
                        throw IllegalArgumentException(
                            "Export '$name' references out-of-bounds tag $index in core module $moduleIndex",
                        )
                    }
                    IrExportKind.TAG
                }
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid export kind 0x${kindByte.toString(16)}",
                )
            }
            out += IrExport(name, kind, index)
        }
        requireSectionConsumed(c, "export")
        return out
    }

    private fun parseStartSection(range: IntRange): Int {
        val c = sectionCursor(range)
        val startFn = c.readUleb32()
        requireSectionConsumed(c, "start")
        val startType = requireFunctionType(startFn, null)
        if (startType.params.isNotEmpty() || startType.results.isNotEmpty()) {
            throw IllegalArgumentException(
                "Start function $startFn in core module $moduleIndex must have type () -> (), got ${startType.compactSignature}",
            )
        }
        return startFn
    }

    private fun parseElementSection(range: IntRange): List<IrElementSegment> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "element section")
        val out = ArrayList<IrElementSegment>(count)
        for (i in 0 until count) {
            val flags = c.readUleb32()
            if (flags !in 0..7) {
                throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid element segment flags $flags at elem[$i]",
                )
            }
            val isPassiveOrDeclarative = (flags and 0x01) != 0
            val hasExplicitTableOrDeclarative = (flags and 0x02) != 0
            val usesExpressions = (flags and 0x04) != 0

            val tableIndex: Int
            val offsetExpr: IrConstExpr?
            if (!isPassiveOrDeclarative) {
                tableIndex = if (hasExplicitTableOrDeclarative) c.readUleb32() else 0
                offsetExpr = parseConstExpr(c, IrValType.I32, "elem[$i].offset", allGlobalTypes)
            } else {
                tableIndex = -1
                offsetExpr = null
            }

            val elemType: IrValType = if (!isPassiveOrDeclarative && !hasExplicitTableOrDeclarative) {
                // Flag 0 (func indices): non-null (ref func); flag 4 (expressions): nullable funcref.
                if (usesExpressions) IrValType.FUNCREF else IrValType.NON_NULL_FUNCREF
            } else if (!usesExpressions) {
                // Flags 1, 2, 3: elemkind byte must be 0x00, typed as non-null (ref func) in Wasm 3.0.
                val elemKind = c.readByte()
                if (elemKind != 0x00) {
                    throw IllegalArgumentException(
                        "Malformed core module $moduleIndex: invalid elemkind 0x${elemKind.toString(16)} at elem[$i]",
                    )
                }
                IrValType.NON_NULL_FUNCREF
            } else {
                // Flags 5, 6, 7: explicit reftype.
                readRefType(c, "elem[$i]")
            }

            val itemCount = readVectorCount(c, "elem[$i].items")
            val items = ArrayList<IrConstExpr>(itemCount)
            if (!usesExpressions) {
                for (itemIdx in 0 until itemCount) {
                    val fnIdx = c.readUleb32()
                    requireFunctionType(fnIdx, null)
                    val refType = IrValType.Ref(nullable = false, IrHeapType.TypeIndex(allFuncTypeIndices[fnIdx]))
                    items += IrConstExpr(listOf(IrConstOp.RefFunc(fnIdx)), refType)
                }
            } else {
                for (itemIdx in 0 until itemCount) {
                    items += parseConstExpr(c, elemType, "elem[$i].item[$itemIdx]", allGlobalTypes)
                }
            }

            out += when {
                !isPassiveOrDeclarative -> {
                    val tableType = allTableTypes.getOrNull(tableIndex)
                        ?: throw IllegalArgumentException(
                            "Active element segment $i references out-of-bounds table $tableIndex in core module $moduleIndex",
                        )
                    if (!isSubtype(elemType, tableType.elementType)) {
                        throw IllegalArgumentException(
                            "Active element segment $i type ${elemType.mnemonic} mismatches table $tableIndex type ${tableType.elementType.mnemonic} in core module $moduleIndex",
                        )
                    }
                    IrElementSegment.Active(
                        index = i,
                        tableIndex = tableIndex,
                        offset = offsetExpr!!,
                        elementType = elemType,
                        items = items,
                    )
                }
                hasExplicitTableOrDeclarative -> IrElementSegment.Declarative(
                    index = i,
                    elementType = elemType,
                    items = items,
                )
                else -> IrElementSegment.Passive(
                    index = i,
                    elementType = elemType,
                    items = items,
                )
            }
        }
        requireSectionConsumed(c, "element")
        return out
    }

    private fun parseDataCountSection(range: IntRange): Int {
        val c = sectionCursor(range)
        val count = c.readUleb32()
        requireSectionConsumed(c, "datacount")
        return count
    }

    private fun parseDataSection(range: IntRange): List<IrDataSegment> {
        val c = sectionCursor(range)
        val count = readVectorCount(c, "data section")
        val out = ArrayList<IrDataSegment>(count)
        for (i in 0 until count) {
            val flags = c.readUleb32()
            when (flags) {
                0, 2 -> {
                    val memIndex = if (flags == 2) c.readUleb32() else 0
                    if (memIndex !in allMemoryTypes.indices) {
                        throw IllegalArgumentException(
                            "Active data segment $i references out-of-bounds memory $memIndex in core module $moduleIndex",
                        )
                    }
                    val offset = parseConstExpr(c, IrValType.I32, "data[$i].offset", allGlobalTypes)
                    val len = c.readUleb32()
                    val data = c.readBytes(len)
                    out += IrDataSegment.Active(index = i, memoryIndex = memIndex, offset = offset, bytes = data)
                }
                1 -> {
                    val len = c.readUleb32()
                    val data = c.readBytes(len)
                    out += IrDataSegment.Passive(index = i, bytes = data)
                }
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid data segment flags $flags at data[$i]",
                )
            }
        }
        requireSectionConsumed(c, "data")
        return out
    }

    private fun parseCodeSection(
        range: IntRange?,
        names: NameSectionData?,
        exportNameByFunc: Map<Int, String>,
        declaredFuncs: Set<Int>,
        usesDataCountState: BooleanArray,
    ): List<IrFunction> {
        val definedFuncCount = funcTypeIndices.size
        if (range == null) {
            if (definedFuncCount != 0) {
                throw IllegalArgumentException(
                    "Core module $moduleIndex function/code count mismatch: $definedFuncCount vs 0",
                )
            }
            return emptyList()
        }
        val c = sectionCursor(range)
        val bodyCount = readVectorCount(c, "code section")
        if (bodyCount != definedFuncCount) {
            throw IllegalArgumentException(
                "Core module $moduleIndex function/code count mismatch: $definedFuncCount vs $bodyCount",
            )
        }
        val out = ArrayList<IrFunction>(bodyCount)
        for (bodyIdx in 0 until bodyCount) {
            val bodySize = c.readUleb32()
            if (bodySize > c.remaining) {
                throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: truncated function body $bodyIdx",
                )
            }
            val bodyStart = c.pos
            val bodyEnd = bodyStart + bodySize
            val bodyCursor = WasmByteCursor(wasmBytes, bodyStart, bodyEnd)

            val funcIndex = importedFuncTypes.size + bodyIdx
            val typeIndex = funcTypeIndices[bodyIdx]
            val funcType = requireFuncType(typeIndex, funcIndex)
            val localNameMap = names?.localNames?.get(funcIndex)

            val params = funcType.params.mapIndexed { idx, vt ->
                IrLocal(
                    index = idx,
                    valType = vt,
                    isParam = true,
                    debugName = localNameMap?.get(idx)?.takeIf { it.isNotEmpty() },
                )
            }

            val declGroupCount = readVectorCount(bodyCursor, "function $funcIndex locals")
            val localDecls = ArrayList<Pair<Int, IrValType>>(declGroupCount)
            var totalBodyLocals = 0L
            for (g in 0 until declGroupCount) {
                val repeatCount = bodyCursor.readUleb32AsLong()
                totalBodyLocals += repeatCount
                if (totalBodyLocals > MAX_LOCALS_U32 ||
                    params.size.toLong() + totalBodyLocals > MAX_LOCALS_U32 ||
                    totalBodyLocals > MAX_MATERIALIZED_LOCALS
                ) {
                    throw IllegalArgumentException(
                        "Malformed core module $moduleIndex, function $funcIndex: too many locals ($totalBodyLocals)",
                    )
                }
                val vt = readValType(bodyCursor, funcIndex, "local group $g")
                localDecls += repeatCount.toInt() to vt
            }
            val bodyLocals = ArrayList<IrLocal>(totalBodyLocals.toInt())
            for ((n, vt) in localDecls) {
                repeat(n) {
                    val slot = params.size + bodyLocals.size
                    bodyLocals += IrLocal(
                        index = slot,
                        valType = vt,
                        isParam = false,
                        debugName = localNameMap?.get(slot)?.takeIf { it.isNotEmpty() },
                    )
                }
            }

            val lowerer = FunctionBodyLowerer(
                funcIndex = funcIndex,
                funcType = funcType,
                allLocals = params + bodyLocals,
                declaredFuncs = declaredFuncs,
                usesDataCountState = usesDataCountState,
            )
            lowerer.parseAndLower(bodyCursor)

            val debugName = names?.functionNames?.get(funcIndex)?.takeIf { it.isNotEmpty() }
                ?: exportNameByFunc[funcIndex]
            out += IrFunction(
                index = funcIndex,
                typeIndex = typeIndex,
                type = funcType,
                params = params,
                locals = bodyLocals,
                blocks = lowerer.completedBlocks,
                instructions = lowerer.emitted,
                debugName = debugName,
            )
            c.pos = bodyEnd
        }
        requireSectionConsumed(c, "code")
        return out
    }

    private fun parseNameSectionNonFatal(range: IntRange): NameSectionData? = try {
        val c = sectionCursor(range)
        var moduleName: String? = null
        val funcNames = HashMap<Int, String>()
        val localNames = HashMap<Int, MutableMap<Int, String>>()
        val tableNames = HashMap<Int, String>()
        val memoryNames = HashMap<Int, String>()
        val globalNames = HashMap<Int, String>()
        val tagNames = HashMap<Int, String>()

        while (c.hasRemaining()) {
            val subId = c.readByte()
            val subSize = c.readUleb32()
            if (subSize > c.remaining) break
            val subStart = c.pos
            val subEnd = subStart + subSize
            val sc = WasmByteCursor(wasmBytes, subStart, subEnd)
            when (subId) {
                0 -> moduleName = sc.readUtf8Name()
                1 -> readNameMap(sc, funcNames)
                2 -> {
                    val fnCount = sc.readUleb32()
                    repeat(fnCount) {
                        val fnIdx = sc.readUleb32()
                        val map = localNames.getOrPut(fnIdx) { HashMap() }
                        readNameMap(sc, map)
                    }
                }
                5 -> readNameMap(sc, tableNames)
                6 -> readNameMap(sc, memoryNames)
                7 -> readNameMap(sc, globalNames)
                11 -> readNameMap(sc, tagNames)
                else -> Unit
            }
            c.pos = subEnd
        }
        NameSectionData(
            moduleName = moduleName,
            functionNames = funcNames,
            localNames = localNames,
            tableNames = tableNames,
            memoryNames = memoryNames,
            globalNames = globalNames,
            tagNames = tagNames,
        )
    } catch (_: RuntimeException) {
        // Per WebAssembly spec, a malformed `name` custom section payload is non-fatal.
        null
    }

    private fun readNameMap(c: WasmByteCursor, dst: MutableMap<Int, String>) {
        val count = c.readUleb32()
        repeat(count) {
            val idx = c.readUleb32()
            val name = c.readUtf8Name()
            dst[idx] = name
        }
    }

    // ---------------------------------------------------------------- Constant Expressions

    private fun parseConstExpr(
        c: WasmByteCursor,
        expectedType: IrValType,
        contextDesc: String,
        visibleGlobals: List<IrGlobalType>,
    ): IrConstExpr {
        val stack = mutableListOf<IrValType>()
        val ops = mutableListOf<IrConstOp>()
        while (true) {
            when (val op = c.readByte()) {
                0x0B -> break
                0x41 -> {
                    ops += IrConstOp.I32Const(c.readSleb32())
                    stack += IrValType.I32
                }
                0x42 -> {
                    ops += IrConstOp.I64Const(c.readSleb64())
                    stack += IrValType.I64
                }
                0x43 -> {
                    ops += IrConstOp.F32Const(c.readF32Bits())
                    stack += IrValType.F32
                }
                0x44 -> {
                    ops += IrConstOp.F64Const(c.readF64Bits())
                    stack += IrValType.F64
                }
                0x23 -> {
                    val globalIdx = c.readUleb32()
                    val gType = visibleGlobals.getOrNull(globalIdx)
                        ?: throw IllegalArgumentException(
                            "Global index $globalIdx out of bounds in $contextDesc of core module $moduleIndex",
                        )
                    if (gType.mutability != IrMutability.CONST) {
                        throw IllegalArgumentException(
                            "Constant expression ($contextDesc) cannot reference mutable global $globalIdx in core module $moduleIndex",
                        )
                    }
                    ops += IrConstOp.GlobalGet(globalIdx, gType.valueType)
                    stack += gType.valueType
                }
                0xD0 -> {
                    val refType = readHeapTypeForRefNull(c, null)
                    ops += IrConstOp.RefNull(refType)
                    stack += refType
                }
                0xD2 -> {
                    val fnIdx = c.readUleb32()
                    requireFunctionType(fnIdx, null)
                    ops += IrConstOp.RefFunc(fnIdx)
                    stack += IrValType.Ref(nullable = false, IrHeapType.TypeIndex(allFuncTypeIndices[fnIdx]))
                }
                0x6A, 0x6B, 0x6C -> {
                    val opName = when (op) {
                        0x6A -> "i32.add"
                        0x6B -> "i32.sub"
                        else -> "i32.mul"
                    }
                    popConstBinary(stack, IrValType.I32, opName, contextDesc)
                    ops += when (op) {
                        0x6A -> IrConstOp.I32Add
                        0x6B -> IrConstOp.I32Sub
                        else -> IrConstOp.I32Mul
                    }
                    stack += IrValType.I32
                }
                0x7C, 0x7D, 0x7E -> {
                    val opName = when (op) {
                        0x7C -> "i64.add"
                        0x7D -> "i64.sub"
                        else -> "i64.mul"
                    }
                    popConstBinary(stack, IrValType.I64, opName, contextDesc)
                    ops += when (op) {
                        0x7C -> IrConstOp.I64Add
                        0x7D -> IrConstOp.I64Sub
                        else -> IrConstOp.I64Mul
                    }
                    stack += IrValType.I64
                }
                0xFD -> {
                    val subOp = c.readUleb32()
                    // Only v128.const (0x0C) is a valid 0xFD constant-expression instruction in Wasm 2.0/3.0.
                    if (subOp == 12) {
                        val lo = c.readI64LE()
                        val hi = c.readI64LE()
                        ops += IrConstOp.V128Const(lo, hi)
                        stack += IrValType.V128
                    } else {
                        throw IllegalArgumentException(
                            "Invalid opcode 0xFD 0x${subOp.toString(16)} in constant expression ($contextDesc) of core module $moduleIndex",
                        )
                    }
                }
                0xFB -> throw UnsupportedWasmFeatureException(
                    feature = "wasm-gc",
                    moduleIndex = moduleIndex,
                    instructionName = "GC_PREFIX_0XFB",
                    detail = "Unsupported GC instruction in constant expression ($contextDesc)",
                )
                else -> throw IllegalArgumentException(
                    "Unsupported opcode 0x${op.toString(16)} in constant expression ($contextDesc) of core module $moduleIndex",
                )
            }
        }
        if (stack.size != 1 || !isSubtype(stack[0], expectedType)) {
            throw IllegalArgumentException(
                "Constant expression ($contextDesc) type mismatch in core module $moduleIndex: expected [${expectedType.mnemonic}], got $stack",
            )
        }
        return IrConstExpr(ops, expectedType)
    }

    private fun popConstBinary(
        stack: MutableList<IrValType>,
        expected: IrValType,
        opName: String,
        contextDesc: String,
    ) {
        if (stack.size < 2) {
            throw IllegalArgumentException(
                "Constant expression stack underflow at $opName ($contextDesc) in core module $moduleIndex",
            )
        }
        val rhs = stack.removeAt(stack.lastIndex)
        val lhs = stack.removeAt(stack.lastIndex)
        if (lhs != expected || rhs != expected) {
            throw IllegalArgumentException(
                "Constant expression type mismatch at $opName ($contextDesc) in core module $moduleIndex",
            )
        }
    }

    // ---------------------------------------------------------------- Types, Limits, Helpers

    private fun readValType(
        c: WasmByteCursor,
        funcIndex: Int?,
        contextDesc: String,
        maxValidTypeIndexInclusive: Int = irTypes.size - 1,
    ): IrValType =
        when (val b = c.readByte()) {
            0x7F -> IrValType.I32
            0x7E -> IrValType.I64
            0x7D -> IrValType.F32
            0x7C -> IrValType.F64
            0x70 -> IrValType.FUNCREF
            0x6F -> IrValType.EXTERNREF
            0x7B -> IrValType.V128
            0x69 -> IrValType.EXNREF
            0x74 -> IrValType.NULLEXNREF
            0x63 -> readHeapType(c, funcIndex, insnName = null, contextDesc = contextDesc, nullable = true, maxValidTypeIndexInclusive = maxValidTypeIndexInclusive)
            0x64 -> readHeapType(c, funcIndex, insnName = null, contextDesc = contextDesc, nullable = false, maxValidTypeIndexInclusive = maxValidTypeIndexInclusive)
            0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x71, 0x72, 0x73 -> throw UnsupportedWasmFeatureException(
                feature = "wasm-gc",
                moduleIndex = moduleIndex,
                functionIndex = funcIndex,
                detail = "GC reference type 0x${b.toString(16)} in $contextDesc is not supported",
            )
            else -> throw IllegalArgumentException(
                "Malformed core module $moduleIndex: invalid valtype 0x${b.toString(16)} in $contextDesc",
            )
        }

    private fun readRefType(c: WasmByteCursor, contextDesc: String): IrValType {
        val vt = readValType(c, null, contextDesc)
        if (!vt.isRef()) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: expected reference type in $contextDesc, got ${vt.mnemonic}",
            )
        }
        return vt
    }

    private fun readHeapTypeForRefNull(c: WasmByteCursor, funcIndex: Int?): IrValType =
        readHeapType(c, funcIndex, insnName = "ref.null", contextDesc = "ref.null", nullable = true)

    /**
     * Decodes a WebAssembly heaptype: either a single-byte abstract heaptype (`0x40..0x7F`) or
     * a non-negative `s33` concrete type index. Multi-byte negative SLEB128 encodings are rejected
     * as malformed per WebAssembly binary specification.
     */
    private fun readHeapType(
        c: WasmByteCursor,
        funcIndex: Int?,
        insnName: String?,
        contextDesc: String,
        nullable: Boolean,
        maxValidTypeIndexInclusive: Int = irTypes.size - 1,
    ): IrValType {
        val first = c.peekByte()
        if ((first and 0x80) == 0 && (first and 0x40) != 0) {
            c.readByte()
            return when (first) {
                0x70 -> IrValType.Ref(nullable, IrHeapType.Func)
                0x6F -> IrValType.Ref(nullable, IrHeapType.Extern)
                0x69 -> IrValType.Ref(nullable, IrHeapType.Exn)
                0x74 -> IrValType.Ref(nullable, IrHeapType.NoExn)
                0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x71, 0x72, 0x73 -> throw UnsupportedWasmFeatureException(
                    feature = "wasm-gc",
                    moduleIndex = moduleIndex,
                    functionIndex = funcIndex,
                    instructionName = insnName,
                    detail = "GC abstract heap type 0x${first.toString(16)} in $contextDesc is not supported",
                )
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex: invalid heap type byte 0x${first.toString(16)} in $contextDesc",
                )
            }
        }
        val sleb = c.readSleb33()
        if (sleb < 0L) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: overlong negative heap type SLEB128=$sleb in $contextDesc",
            )
        }
        if (sleb > Int.MAX_VALUE.toLong() || sleb.toInt() > maxValidTypeIndexInclusive) {
            throw IllegalArgumentException(
                "Unknown type index $sleb in $contextDesc of core module $moduleIndex${funcIndex?.let { ", function $it" } ?: ""}",
            )
        }
        return IrValType.Ref(nullable, IrHeapType.TypeIndex(sleb.toInt()))
    }

    private fun readVectorCount(c: WasmByteCursor, contextDesc: String): Int {
        val count = c.readUleb32()
        if (count > c.remaining) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: declared vector count $count exceeds remaining ${c.remaining} bytes in $contextDesc",
            )
        }
        return count
    }

    private fun readMutability(c: WasmByteCursor, contextDesc: String): IrMutability =
        when (val m = c.readByte()) {
            0x00 -> IrMutability.CONST
            0x01 -> IrMutability.VAR
            else -> throw IllegalArgumentException(
                "Malformed core module $moduleIndex: invalid mutability 0x${m.toString(16)} in $contextDesc",
            )
        }

    private fun readLimits(c: WasmByteCursor, isMemory: Boolean, contextDesc: String): IrLimits {
        val flags = c.readByte()
        if ((flags and 0x07.inv()) != 0) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: invalid limits flags 0x${flags.toString(16)} in $contextDesc",
            )
        }
        if ((flags and 0x04) != 0) {
            throw UnsupportedWasmFeatureException(
                feature = "memory64",
                moduleIndex = moduleIndex,
                detail = "64-bit ${if (isMemory) "memory" else "table"} limits in $contextDesc are not supported",
            )
        }
        if ((flags and 0x02) != 0) {
            throw UnsupportedWasmFeatureException(
                feature = "threads",
                moduleIndex = moduleIndex,
                detail = "Shared ${if (isMemory) "memory" else "table"} limits in $contextDesc are not supported",
            )
        }
        val hasMax = (flags and 0x01) != 0
        val min = c.readUleb32AsLong()
        val max = if (hasMax) c.readUleb32AsLong() else null
        if (max != null && max < min) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: min ($min) exceeds max ($max) in $contextDesc",
            )
        }
        if (isMemory && (min > MAX_WASM32_MEMORY_PAGES || (max != null && max > MAX_WASM32_MEMORY_PAGES))) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: memory pages exceed 65536 in $contextDesc",
            )
        }
        return IrLimits(min, max)
    }

    private fun collectDeclaredFuncs(exports: List<IrExport>): Set<Int> = buildSet {
        for (e in exports) {
            if (e.kind == IrExportKind.FUNCTION) add(e.index)
        }
        for (t in irTables) {
            t.initExpr?.ops?.forEach { op ->
                if (op is IrConstOp.RefFunc) add(op.funcIndex)
            }
        }
        for (g in irGlobals) {
            for (op in g.initExpr.ops) {
                if (op is IrConstOp.RefFunc) add(op.funcIndex)
            }
        }
        for (el in irElements) {
            if (el is IrElementSegment.Active) {
                for (op in el.offset.ops) {
                    if (op is IrConstOp.RefFunc) add(op.funcIndex)
                }
            }
            for (item in el.items) {
                for (op in item.ops) {
                    if (op is IrConstOp.RefFunc) add(op.funcIndex)
                }
            }
        }
    }

    private fun sectionCursor(range: IntRange): WasmByteCursor =
        WasmByteCursor(wasmBytes, range.first, range.last + 1)

    private fun requireSectionConsumed(c: WasmByteCursor, sectionName: String) {
        if (c.hasRemaining()) {
            throw IllegalArgumentException(
                "Malformed core module $moduleIndex: ${c.remaining} trailing byte(s) in $sectionName section",
            )
        }
    }

    private fun requireFuncType(typeIndex: Int, funcIndex: Int?): IrFuncType =
        irTypes.getOrNull(typeIndex)
            ?: throw IllegalArgumentException(
                "Type index $typeIndex out of bounds in core module $moduleIndex${funcIndex?.let { ", function $it" } ?: ""}",
            )

    private fun requireFunctionType(targetFuncIndex: Int, callerFuncIndex: Int?): IrFuncType =
        allFuncTypes.getOrNull(targetFuncIndex)
            ?: throw IllegalArgumentException(
                "Function index $targetFuncIndex out of bounds in core module $moduleIndex${callerFuncIndex?.let { ", function $it" } ?: ""}",
            )

    private fun requireTableType(tableIndex: Int, funcIndex: Int): IrTableType =
        allTableTypes.getOrNull(tableIndex)
            ?: throw IllegalArgumentException(
                "Table index $tableIndex out of bounds in core module $moduleIndex, function $funcIndex",
            )

    private fun requireMemoryType(memoryIndex: Int, funcIndex: Int): IrMemoryType =
        allMemoryTypes.getOrNull(memoryIndex)
            ?: throw IllegalArgumentException(
                "Memory index $memoryIndex out of bounds in core module $moduleIndex, function $funcIndex",
            )

    private fun requireGlobalType(globalIndex: Int, funcIndex: Int): IrGlobalType =
        allGlobalTypes.getOrNull(globalIndex)
            ?: throw IllegalArgumentException(
                "Global index $globalIndex out of bounds in core module $moduleIndex, function $funcIndex",
            )

    private fun requireTagType(tagIndex: Int, funcIndex: Int): IrFuncType =
        allTagTypes.getOrNull(tagIndex)
            ?: throw IllegalArgumentException(
                "Tag index $tagIndex out of bounds in core module $moduleIndex, function $funcIndex",
            )

    // ---------------------------------------------------------------- Function Body Lowerer

    private inner class FunctionBodyLowerer(
        private val funcIndex: Int,
        private val funcType: IrFuncType,
        private val allLocals: List<IrLocal>,
        private val declaredFuncs: Set<Int>,
        private val usesDataCountState: BooleanArray,
    ) {
        private val valueStack = mutableListOf<IrStackType>()
        private val controlStack = ArrayDeque<ControlFrame>()
        private val localInit = BooleanArray(allLocals.size) { idx ->
            allLocals[idx].isParam || allLocals[idx].valType.isDefaultable()
        }
        private var nextBlockId = 1

        val completedBlocks = mutableListOf<IrBlockInfo>()
        val emitted = mutableListOf<IrTypedInsn>()

        fun parseAndLower(c: WasmByteCursor) {
            controlStack.addLast(
                ControlFrame(
                    blockId = 0,
                    kind = IrBlockKind.FUNCTION,
                    blockType = IrBlockType.Empty,
                    params = emptyList(),
                    results = funcType.results,
                    startInsnIndex = -1,
                    elseInsnIndex = null,
                    baseHeight = 0,
                    unreachable = false,
                ),
            )

            while (c.hasRemaining()) {
                if (controlStack.isEmpty()) {
                    throw IllegalArgumentException(
                        "Unexpected trailing byte(s) after function end in core module $moduleIndex, function $funcIndex",
                    )
                }
                val insnOffset = c.pos
                val frameBefore = controlStack.last()
                val stackBefore = valueStack.toList()
                val polyBefore = frameBefore.unreachable
                val baseBefore = frameBefore.baseHeight

                val op = decodeAndValidateOne(c)

                val activeFrameAfter = controlStack.lastOrNull()
                val polyAfter = activeFrameAfter?.unreachable ?: false
                val baseAfter = activeFrameAfter?.baseHeight ?: 0
                val reportedBase = if (op is WasmOp.End) baseBefore else baseAfter

                emitted += IrTypedInsn(
                    wasmOffset = insnOffset,
                    op = op,
                    stackBefore = stackBefore,
                    stackAfter = valueStack.toList(),
                    polymorphicBefore = polyBefore,
                    polymorphicAfter = polyAfter,
                    frameBaseHeight = reportedBase,
                )
            }

            if (controlStack.isNotEmpty()) {
                throw IllegalArgumentException(
                    "Unclosed control block(s) at end of function $funcIndex in core module $moduleIndex",
                )
            }
            completedBlocks.sortBy { it.id }
        }

        private fun requireReturnCallResults(calleeResults: List<IrValType>, opName: String) {
            if (calleeResults.size != funcType.results.size ||
                !calleeResults.indices.all { i -> isSubtype(calleeResults[i], funcType.results[i]) }
            ) {
                throw IllegalArgumentException(
                    "$opName result type mismatch in core module $moduleIndex, function $funcIndex: callee returns ${calleeResults.map { it.mnemonic }}, caller returns ${funcType.results.map { it.mnemonic }}",
                )
            }
        }

        private fun decodeAndValidateOne(c: WasmByteCursor): WasmOp {
            val opcode = c.readByte()
            UNARY_BY_OPCODE[opcode]?.let { unary ->
                popExpected(unary.inputType, unary.mnemonic)
                pushVal(unary.resultType)
                return WasmOp.Unary(unary)
            }
            BINARY_BY_OPCODE[opcode]?.let { binary ->
                popExpected(binary.operandType, binary.mnemonic)
                popExpected(binary.operandType, binary.mnemonic)
                pushVal(binary.resultType)
                return WasmOp.Binary(binary)
            }
            LOAD_BY_OPCODE[opcode]?.let { (loadKind, maxAlign) ->
                val (memIdx, align, offset) = readMemArg(c, maxAlign)
                requireMemoryType(memIdx, funcIndex)
                popExpected(IrValType.I32, loadKind.mnemonic)
                pushVal(loadKind.resultType)
                return WasmOp.Load(loadKind, memIdx, align, offset)
            }
            STORE_BY_OPCODE[opcode]?.let { (storeKind, maxAlign) ->
                val (memIdx, align, offset) = readMemArg(c, maxAlign)
                requireMemoryType(memIdx, funcIndex)
                popExpected(storeKind.valueType, storeKind.mnemonic)
                popExpected(IrValType.I32, storeKind.mnemonic)
                return WasmOp.Store(storeKind, memIdx, align, offset)
            }

            return when (opcode) {
                0x00 -> {
                    setUnreachable()
                    WasmOp.Unreachable
                }
                0x01 -> WasmOp.Nop
                0x02 -> openBlock(c, IrBlockKind.BLOCK)
                0x03 -> openBlock(c, IrBlockKind.LOOP)
                0x04 -> openBlock(c, IrBlockKind.IF)
                0x05 -> handleElse()
                0x0B -> handleEnd()
                0x0C -> {
                    val target = resolveBranchTarget(c.readUleb32(), "br")
                    popTypes(target.labelTypes, "br")
                    setUnreachable()
                    WasmOp.Br(target)
                }
                0x0D -> {
                    val target = resolveBranchTarget(c.readUleb32(), "br_if")
                    popExpected(IrValType.I32, "br_if")
                    popTypes(target.labelTypes, "br_if")
                    pushVals(target.labelTypes)
                    WasmOp.BrIf(target)
                }
                0x0E -> handleBrTable(c)
                0x0F -> {
                    popTypes(funcType.results, "return")
                    setUnreachable()
                    WasmOp.Return(funcType.results)
                }
                0x10 -> {
                    val targetIdx = c.readUleb32()
                    val calleeType = requireFunctionType(targetIdx, funcIndex)
                    popTypes(calleeType.params, "call")
                    pushVals(calleeType.results)
                    WasmOp.Call(targetIdx, calleeType)
                }
                0x11 -> {
                    val callTypeIdx = c.readUleb32()
                    val tableIdx = c.readUleb32()
                    val tableType = requireTableType(tableIdx, funcIndex)
                    if (!isSubtype(tableType.elementType, IrValType.FUNCREF)) {
                        throw IllegalArgumentException(
                            "call_indirect requires funcref subtype table in core module $moduleIndex, function $funcIndex (table $tableIdx has ${tableType.elementType.mnemonic})",
                        )
                    }
                    val calleeType = requireFuncType(callTypeIdx, funcIndex)
                    popExpected(IrValType.I32, "call_indirect")
                    popTypes(calleeType.params, "call_indirect")
                    pushVals(calleeType.results)
                    WasmOp.CallIndirect(callTypeIdx, tableIdx, calleeType)
                }
                0x12 -> {
                    val targetIdx = c.readUleb32()
                    val calleeType = requireFunctionType(targetIdx, funcIndex)
                    popTypes(calleeType.params, "return_call")
                    requireReturnCallResults(calleeType.results, "return_call")
                    setUnreachable()
                    WasmOp.ReturnCall(targetIdx, calleeType)
                }
                0x13 -> {
                    val callTypeIdx = c.readUleb32()
                    val tableIdx = c.readUleb32()
                    val tableType = requireTableType(tableIdx, funcIndex)
                    if (!isSubtype(tableType.elementType, IrValType.FUNCREF)) {
                        throw IllegalArgumentException(
                            "return_call_indirect requires funcref subtype table in core module $moduleIndex, function $funcIndex (table $tableIdx has ${tableType.elementType.mnemonic})",
                        )
                    }
                    val calleeType = requireFuncType(callTypeIdx, funcIndex)
                    popExpected(IrValType.I32, "return_call_indirect")
                    popTypes(calleeType.params, "return_call_indirect")
                    requireReturnCallResults(calleeType.results, "return_call_indirect")
                    setUnreachable()
                    WasmOp.ReturnCallIndirect(callTypeIdx, tableIdx, calleeType)
                }
                0x14 -> {
                    val callTypeIdx = c.readUleb32()
                    val calleeType = requireFuncType(callTypeIdx, funcIndex)
                    popExpected(IrValType.Ref(nullable = true, IrHeapType.TypeIndex(callTypeIdx)), "call_ref")
                    popTypes(calleeType.params, "call_ref")
                    pushVals(calleeType.results)
                    WasmOp.CallRef(callTypeIdx, calleeType)
                }
                0x15 -> {
                    val callTypeIdx = c.readUleb32()
                    val calleeType = requireFuncType(callTypeIdx, funcIndex)
                    popExpected(IrValType.Ref(nullable = true, IrHeapType.TypeIndex(callTypeIdx)), "return_call_ref")
                    popTypes(calleeType.params, "return_call_ref")
                    requireReturnCallResults(calleeType.results, "return_call_ref")
                    setUnreachable()
                    WasmOp.ReturnCallRef(callTypeIdx, calleeType)
                }
                0x1A -> WasmOp.Drop(popAny())
                0x1B -> handleUntypedSelect()
                0x1C -> handleTypedSelect(c)
                0x20 -> {
                    val localIdx = c.readUleb32()
                    val vt = requireLocalType(localIdx)
                    if (!localInit[localIdx]) {
                        throw IllegalArgumentException(
                            "Read of uninitialized local $localIdx (${vt.mnemonic}) in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    pushVal(vt)
                    WasmOp.LocalGet(localIdx, vt)
                }
                0x21 -> {
                    val localIdx = c.readUleb32()
                    val vt = requireLocalType(localIdx)
                    popExpected(vt, "local.set")
                    markLocalInitialized(localIdx)
                    WasmOp.LocalSet(localIdx, vt)
                }
                0x22 -> {
                    val localIdx = c.readUleb32()
                    val vt = requireLocalType(localIdx)
                    popExpected(vt, "local.tee")
                    markLocalInitialized(localIdx)
                    pushVal(vt)
                    WasmOp.LocalTee(localIdx, vt)
                }
                0x23 -> {
                    val globalIdx = c.readUleb32()
                    val vt = requireGlobalType(globalIdx, funcIndex).valueType
                    pushVal(vt)
                    WasmOp.GlobalGet(globalIdx, vt)
                }
                0x24 -> {
                    val globalIdx = c.readUleb32()
                    val gt = requireGlobalType(globalIdx, funcIndex)
                    if (gt.mutability != IrMutability.VAR) {
                        throw IllegalArgumentException(
                            "Cannot mutate const global $globalIdx in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    popExpected(gt.valueType, "global.set")
                    WasmOp.GlobalSet(globalIdx, gt.valueType)
                }
                0x25 -> {
                    val tableIdx = c.readUleb32()
                    val vt = requireTableType(tableIdx, funcIndex).elementType
                    popExpected(IrValType.I32, "table.get")
                    pushVal(vt)
                    WasmOp.TableGet(tableIdx, vt)
                }
                0x26 -> {
                    val tableIdx = c.readUleb32()
                    val vt = requireTableType(tableIdx, funcIndex).elementType
                    popExpected(vt, "table.set")
                    popExpected(IrValType.I32, "table.set")
                    WasmOp.TableSet(tableIdx, vt)
                }
                0x3F -> {
                    val memIdx = c.readUleb32()
                    requireMemoryType(memIdx, funcIndex)
                    pushVal(IrValType.I32)
                    WasmOp.MemorySize(memIdx)
                }
                0x40 -> {
                    val memIdx = c.readUleb32()
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.I32, "memory.grow")
                    pushVal(IrValType.I32)
                    WasmOp.MemoryGrow(memIdx)
                }
                0x41 -> {
                    val v = c.readSleb32()
                    pushVal(IrValType.I32)
                    WasmOp.I32Const(v)
                }
                0x42 -> {
                    val v = c.readSleb64()
                    pushVal(IrValType.I64)
                    WasmOp.I64Const(v)
                }
                0x43 -> {
                    val bits = c.readF32Bits()
                    pushVal(IrValType.F32)
                    WasmOp.F32Const(bits)
                }
                0x44 -> {
                    val bits = c.readF64Bits()
                    pushVal(IrValType.F64)
                    WasmOp.F64Const(bits)
                }
                0xD0 -> {
                    val vt = readHeapTypeForRefNull(c, funcIndex)
                    pushVal(vt)
                    WasmOp.RefNull(vt)
                }
                0xD1 -> {
                    val popped = popAny()
                    if (popped is IrStackType.Concrete && !popped.valType.isRef()) {
                        throw IllegalArgumentException(
                            "ref.is_null requires reference type in core module $moduleIndex, function $funcIndex (found ${popped.valType.mnemonic})",
                        )
                    }
                    pushVal(IrValType.I32)
                    WasmOp.RefIsNull(popped)
                }
                0xD2 -> {
                    val targetFuncIdx = c.readUleb32()
                    requireFunctionType(targetFuncIdx, funcIndex)
                    if (targetFuncIdx !in declaredFuncs) {
                        throw IllegalArgumentException(
                            "Undeclared function reference $targetFuncIdx in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    pushVal(IrValType.Ref(nullable = false, IrHeapType.TypeIndex(allFuncTypeIndices[targetFuncIdx])))
                    WasmOp.RefFunc(targetFuncIdx)
                }
                0xD4 -> {
                    val popped = popAny()
                    val pushed = when (popped) {
                        IrStackType.Unknown, IrStackType.UnknownRef -> IrStackType.UnknownRef
                        is IrStackType.Concrete -> {
                            val vt = popped.valType
                            if (vt !is IrValType.Ref) {
                                throw IllegalArgumentException(
                                    "ref.as_non_null requires reference type in core module $moduleIndex, function $funcIndex (found ${vt.mnemonic})",
                                )
                            }
                            IrStackType.Concrete(IrValType.Ref(nullable = false, vt.heapType))
                        }
                    }
                    pushStackType(pushed)
                    WasmOp.RefAsNonNull(popped)
                }
                0xD5 -> {
                    val target = resolveBranchTarget(c.readUleb32(), "br_on_null")
                    val poppedRef = popAny()
                    val nonNullRef = when (poppedRef) {
                        IrStackType.Unknown, IrStackType.UnknownRef -> IrStackType.UnknownRef
                        is IrStackType.Concrete -> {
                            val vt = poppedRef.valType
                            if (vt !is IrValType.Ref) {
                                throw IllegalArgumentException(
                                    "br_on_null requires reference type in core module $moduleIndex, function $funcIndex (found ${vt.mnemonic})",
                                )
                            }
                            IrStackType.Concrete(IrValType.Ref(nullable = false, vt.heapType))
                        }
                    }
                    popTypes(target.labelTypes, "br_on_null")
                    pushVals(target.labelTypes)
                    pushStackType(nonNullRef)
                    WasmOp.BrOnNull(target, poppedRef)
                }
                0xD6 -> {
                    val target = resolveBranchTarget(c.readUleb32(), "br_on_non_null")
                    if (target.labelTypes.isEmpty()) {
                        throw IllegalArgumentException(
                            "br_on_non_null target must have non-empty label types in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    val lastLabel = target.labelTypes.last()
                    if (lastLabel !is IrValType.Ref) {
                        throw IllegalArgumentException(
                            "br_on_non_null target trailing label type must be a reference type in core module $moduleIndex, function $funcIndex (found ${lastLabel.mnemonic})",
                        )
                    }
                    val poppedRef = popExpected(IrValType.Ref(nullable = true, lastLabel.heapType), "br_on_non_null")
                    val prefix = target.labelTypes.dropLast(1)
                    popTypes(prefix, "br_on_non_null")
                    pushVals(prefix)
                    WasmOp.BrOnNonNull(target, poppedRef)
                }
                0xFC -> decodePrefixFC(c)
                0xFD -> decodePrefixFD(c)
                0xFE -> decodePrefixFE(c)
                0x08 -> {
                    val tagIdx = c.readUleb32()
                    val tagType = requireTagType(tagIdx, funcIndex)
                    popTypes(tagType.params, "throw")
                    setUnreachable()
                    WasmOp.Throw(tagIdx, tagType)
                }
                0x0A -> {
                    popExpected(IrValType.EXNREF, "throw_ref")
                    setUnreachable()
                    WasmOp.ThrowRef
                }
                0x1F -> openTryTable(c)
                0x06, 0x07, 0x09, 0x18, 0x19 -> throw UnsupportedWasmFeatureException(
                    feature = "exception-handling",
                    moduleIndex = moduleIndex,
                    functionIndex = funcIndex,
                    instructionName = when (opcode) {
                        0x06 -> "TRY"
                        0x07 -> "CATCH"
                        0x09 -> "RETHROW"
                        0x18 -> "DELEGATE"
                        else -> "CATCH_ALL"
                    },
                    detail = "Legacy exception-handling instruction is not supported (WebAssembly 3.0 requires try_table)",
                )
                0xD3, 0xFB -> throw UnsupportedWasmFeatureException(
                    feature = "wasm-gc",
                    moduleIndex = moduleIndex,
                    functionIndex = funcIndex,
                    instructionName = when (opcode) {
                        0xD3 -> "REF_EQ"
                        else -> "GC_PREFIX_0XFB"
                    },
                    detail = "Wasm GC instruction is not supported",
                )
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex, function $funcIndex: illegal opcode 0x${opcode.toString(16)}",
                )
            }
        }

        private fun decodePrefixFC(c: WasmByteCursor): WasmOp {
            val subOp = c.readUleb32()
            return when (subOp) {
                0 -> unary(UnaryOp.I32_TRUNC_SAT_F32_S)
                1 -> unary(UnaryOp.I32_TRUNC_SAT_F32_U)
                2 -> unary(UnaryOp.I32_TRUNC_SAT_F64_S)
                3 -> unary(UnaryOp.I32_TRUNC_SAT_F64_U)
                4 -> unary(UnaryOp.I64_TRUNC_SAT_F32_S)
                5 -> unary(UnaryOp.I64_TRUNC_SAT_F32_U)
                6 -> unary(UnaryOp.I64_TRUNC_SAT_F64_S)
                7 -> unary(UnaryOp.I64_TRUNC_SAT_F64_U)
                8 -> {
                    val dataIdx = c.readUleb32()
                    val memIdx = c.readUleb32()
                    usesDataCountState[0] = true
                    if (dataIdx !in irDataSegments.indices) {
                        throw IllegalArgumentException(
                            "Data segment index $dataIdx out of bounds in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.I32, "memory.init")
                    popExpected(IrValType.I32, "memory.init")
                    popExpected(IrValType.I32, "memory.init")
                    WasmOp.MemoryInit(dataIdx, memIdx)
                }
                9 -> {
                    val dataIdx = c.readUleb32()
                    usesDataCountState[0] = true
                    if (dataIdx !in irDataSegments.indices) {
                        throw IllegalArgumentException(
                            "Data segment index $dataIdx out of bounds in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    WasmOp.DataDrop(dataIdx)
                }
                10 -> {
                    val dstMem = c.readUleb32()
                    val srcMem = c.readUleb32()
                    requireMemoryType(dstMem, funcIndex)
                    requireMemoryType(srcMem, funcIndex)
                    popExpected(IrValType.I32, "memory.copy")
                    popExpected(IrValType.I32, "memory.copy")
                    popExpected(IrValType.I32, "memory.copy")
                    WasmOp.MemoryCopy(dstMem, srcMem)
                }
                11 -> {
                    val memIdx = c.readUleb32()
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.I32, "memory.fill")
                    popExpected(IrValType.I32, "memory.fill")
                    popExpected(IrValType.I32, "memory.fill")
                    WasmOp.MemoryFill(memIdx)
                }
                12 -> {
                    val elemIdx = c.readUleb32()
                    val tableIdx = c.readUleb32()
                    val elem = irElements.getOrNull(elemIdx)
                        ?: throw IllegalArgumentException(
                            "Element segment index $elemIdx out of bounds in core module $moduleIndex, function $funcIndex",
                        )
                    val tableType = requireTableType(tableIdx, funcIndex)
                    if (!isSubtype(elem.elementType, tableType.elementType)) {
                        throw IllegalArgumentException(
                            "table.init type mismatch in core module $moduleIndex, function $funcIndex: elem $elemIdx (${elem.elementType.mnemonic}) vs table $tableIdx (${tableType.elementType.mnemonic})",
                        )
                    }
                    popExpected(IrValType.I32, "table.init")
                    popExpected(IrValType.I32, "table.init")
                    popExpected(IrValType.I32, "table.init")
                    WasmOp.TableInit(elemIdx, tableIdx, tableType.elementType)
                }
                13 -> {
                    val elemIdx = c.readUleb32()
                    if (elemIdx !in irElements.indices) {
                        throw IllegalArgumentException(
                            "Element segment index $elemIdx out of bounds in core module $moduleIndex, function $funcIndex",
                        )
                    }
                    WasmOp.ElemDrop(elemIdx)
                }
                14 -> {
                    val dstTable = c.readUleb32()
                    val srcTable = c.readUleb32()
                    val dstType = requireTableType(dstTable, funcIndex)
                    val srcType = requireTableType(srcTable, funcIndex)
                    if (!isSubtype(srcType.elementType, dstType.elementType)) {
                        throw IllegalArgumentException(
                            "table.copy type mismatch in core module $moduleIndex, function $funcIndex: table $dstTable (${dstType.elementType.mnemonic}) vs table $srcTable (${srcType.elementType.mnemonic})",
                        )
                    }
                    popExpected(IrValType.I32, "table.copy")
                    popExpected(IrValType.I32, "table.copy")
                    popExpected(IrValType.I32, "table.copy")
                    WasmOp.TableCopy(dstTable, srcTable)
                }
                15 -> {
                    val tableIdx = c.readUleb32()
                    val elemType = requireTableType(tableIdx, funcIndex).elementType
                    popExpected(IrValType.I32, "table.grow")
                    popExpected(elemType, "table.grow")
                    pushVal(IrValType.I32)
                    WasmOp.TableGrow(tableIdx, elemType)
                }
                16 -> {
                    val tableIdx = c.readUleb32()
                    requireTableType(tableIdx, funcIndex)
                    pushVal(IrValType.I32)
                    WasmOp.TableSize(tableIdx)
                }
                17 -> {
                    val tableIdx = c.readUleb32()
                    val elemType = requireTableType(tableIdx, funcIndex).elementType
                    popExpected(IrValType.I32, "table.fill")
                    popExpected(elemType, "table.fill")
                    popExpected(IrValType.I32, "table.fill")
                    WasmOp.TableFill(tableIdx, elemType)
                }
                else -> throw IllegalArgumentException(
                    "Malformed core module $moduleIndex, function $funcIndex: illegal 0xFC sub-opcode $subOp",
                )
            }
        }

        private fun decodePrefixFD(c: WasmByteCursor): WasmOp {
            val subOp = c.readUleb32()
            SIMD_LOAD_BY_SUBOP.getOrNull(subOp)?.let { kind ->
                val (memIdx, align, offset) = readMemArg(c, kind.maxAlign)
                requireMemoryType(memIdx, funcIndex)
                popExpected(IrValType.I32, kind.mnemonic)
                pushVal(IrValType.V128)
                return WasmOp.SimdLoad(kind, memIdx, align, offset)
            }
            SIMD_SPLAT_BY_SUBOP.getOrNull(subOp)?.let { kind ->
                popExpected(kind.inputType, kind.mnemonic)
                pushVal(IrValType.V128)
                return WasmOp.SimdSplat(kind)
            }
            SIMD_EXTRACT_BY_SUBOP.getOrNull(subOp)?.let { kind ->
                val lane = readLaneIdx(c, kind.laneCount, kind.mnemonic)
                popExpected(IrValType.V128, kind.mnemonic)
                pushVal(kind.resultType)
                return WasmOp.SimdExtractLane(kind, lane)
            }
            SIMD_REPLACE_BY_SUBOP.getOrNull(subOp)?.let { kind ->
                val lane = readLaneIdx(c, kind.laneCount, kind.mnemonic)
                popExpected(kind.laneType, kind.mnemonic)
                popExpected(IrValType.V128, kind.mnemonic)
                pushVal(IrValType.V128)
                return WasmOp.SimdReplaceLane(kind, lane)
            }
            SIMD_UNARY_BY_SUBOP.getOrNull(subOp)?.let { return simdUnary(it) }
            SIMD_BINARY_BY_SUBOP.getOrNull(subOp)?.let { return simdBinary(it) }
            SIMD_SHIFT_BY_SUBOP.getOrNull(subOp)?.let { return simdShift(it) }
            return when (subOp) {
                0x0B -> {
                    val (memIdx, align, offset) = readMemArg(c, maxAlign = 4)
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.V128, "v128.store")
                    popExpected(IrValType.I32, "v128.store")
                    WasmOp.SimdStore(memIdx, align, offset)
                }
                0x0C -> {
                    val lo = c.readI64LE()
                    val hi = c.readI64LE()
                    pushVal(IrValType.V128)
                    WasmOp.V128Const(lo, hi)
                }
                0x0D -> {
                    var maskLo = 0L
                    var maskHi = 0L
                    for (i in 0 until 16) {
                        val lane = readLaneIdx(c, 32, "i8x16.shuffle")
                        if (i < 8) {
                            maskLo = maskLo or (lane.toLong() shl (i * 8))
                        } else {
                            maskHi = maskHi or (lane.toLong() shl ((i - 8) * 8))
                        }
                    }
                    popExpected(IrValType.V128, "i8x16.shuffle")
                    popExpected(IrValType.V128, "i8x16.shuffle")
                    pushVal(IrValType.V128)
                    WasmOp.SimdShuffle(maskLo, maskHi)
                }
                0x52 -> simdTernary(SimdTernaryOp.V128_BITSELECT)
                0x54, 0x55, 0x56, 0x57 -> {
                    val kind = SIMD_LANE_MEM_KINDS[subOp - 0x54]
                    val (memIdx, align, offset) = readMemArg(c, kind.maxAlign)
                    val lane = readLaneIdx(c, kind.laneCount, kind.loadMnemonic)
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.V128, kind.loadMnemonic)
                    popExpected(IrValType.I32, kind.loadMnemonic)
                    pushVal(IrValType.V128)
                    WasmOp.SimdLoadLane(kind, memIdx, align, offset, lane)
                }
                0x58, 0x59, 0x5A, 0x5B -> {
                    val kind = SIMD_LANE_MEM_KINDS[subOp - 0x58]
                    val (memIdx, align, offset) = readMemArg(c, kind.maxAlign)
                    val lane = readLaneIdx(c, kind.laneCount, kind.storeMnemonic)
                    requireMemoryType(memIdx, funcIndex)
                    popExpected(IrValType.V128, kind.storeMnemonic)
                    popExpected(IrValType.I32, kind.storeMnemonic)
                    WasmOp.SimdStoreLane(kind, memIdx, align, offset, lane)
                }
                // Relaxed SIMD (WebAssembly 3.0, 0xFD 0x100..0x113)
                0x100 -> simdBinary(SimdBinaryOp.I8X16_RELAXED_SWIZZLE)
                0x101 -> simdUnary(SimdUnaryOp.I32X4_RELAXED_TRUNC_F32X4_S)
                0x102 -> simdUnary(SimdUnaryOp.I32X4_RELAXED_TRUNC_F32X4_U)
                0x103 -> simdUnary(SimdUnaryOp.I32X4_RELAXED_TRUNC_F64X2_S_ZERO)
                0x104 -> simdUnary(SimdUnaryOp.I32X4_RELAXED_TRUNC_F64X2_U_ZERO)
                0x105 -> simdTernary(SimdTernaryOp.F32X4_RELAXED_MADD)
                0x106 -> simdTernary(SimdTernaryOp.F32X4_RELAXED_NMADD)
                0x107 -> simdTernary(SimdTernaryOp.F64X2_RELAXED_MADD)
                0x108 -> simdTernary(SimdTernaryOp.F64X2_RELAXED_NMADD)
                0x109 -> simdTernary(SimdTernaryOp.I8X16_RELAXED_LANESELECT)
                0x10A -> simdTernary(SimdTernaryOp.I16X8_RELAXED_LANESELECT)
                0x10B -> simdTernary(SimdTernaryOp.I32X4_RELAXED_LANESELECT)
                0x10C -> simdTernary(SimdTernaryOp.I64X2_RELAXED_LANESELECT)
                0x10D -> simdBinary(SimdBinaryOp.F32X4_RELAXED_MIN)
                0x10E -> simdBinary(SimdBinaryOp.F32X4_RELAXED_MAX)
                0x10F -> simdBinary(SimdBinaryOp.F64X2_RELAXED_MIN)
                0x110 -> simdBinary(SimdBinaryOp.F64X2_RELAXED_MAX)
                0x111 -> simdBinary(SimdBinaryOp.I16X8_RELAXED_Q15MULR_S)
                0x112 -> simdBinary(SimdBinaryOp.I16X8_RELAXED_DOT_I8X16_I7X16_S)
                0x113 -> simdTernary(SimdTernaryOp.I32X4_RELAXED_DOT_I8X16_I7X16_ADD_S)
                else -> {
                    throw IllegalArgumentException(
                        "Malformed core module $moduleIndex, function $funcIndex: illegal 0xFD sub-opcode 0x${subOp.toString(16)}",
                    )
                }
            }
        }

        private fun readLaneIdx(c: WasmByteCursor, laneCount: Int, opName: String): Int {
            val lane = c.readByte()
            if (lane >= laneCount) {
                throw IllegalArgumentException(
                    "Invalid lane index $lane for '$opName' (must be < $laneCount) in core module $moduleIndex, function $funcIndex",
                )
            }
            return lane
        }

        private fun simdUnary(op: SimdUnaryOp): WasmOp.SimdUnary {
            popExpected(IrValType.V128, op.mnemonic)
            pushVal(op.resultType)
            return WasmOp.SimdUnary(op)
        }

        private fun simdBinary(op: SimdBinaryOp): WasmOp.SimdBinary {
            popExpected(IrValType.V128, op.mnemonic)
            popExpected(IrValType.V128, op.mnemonic)
            pushVal(IrValType.V128)
            return WasmOp.SimdBinary(op)
        }

        private fun simdTernary(op: SimdTernaryOp): WasmOp.SimdTernary {
            popExpected(IrValType.V128, op.mnemonic)
            popExpected(IrValType.V128, op.mnemonic)
            popExpected(IrValType.V128, op.mnemonic)
            pushVal(IrValType.V128)
            return WasmOp.SimdTernary(op)
        }

        private fun simdShift(op: SimdShiftOp): WasmOp.SimdShift {
            popExpected(IrValType.I32, op.mnemonic)
            popExpected(IrValType.V128, op.mnemonic)
            pushVal(IrValType.V128)
            return WasmOp.SimdShift(op)
        }

        private fun decodePrefixFE(c: WasmByteCursor): Nothing {
            val subOp = c.readUleb32()
            val name = if (subOp == 0x03) "ATOMIC_FENCE" else "THREADS_0XFE_${subOp.toString(16).uppercase()}"
            throw UnsupportedWasmFeatureException(
                feature = "threads",
                moduleIndex = moduleIndex,
                functionIndex = funcIndex,
                instructionName = name,
                detail = "Threads/atomic instruction is not supported",
            )
        }

        private fun unary(u: UnaryOp): WasmOp.Unary {
            popExpected(u.inputType, u.mnemonic)
            pushVal(u.resultType)
            return WasmOp.Unary(u)
        }

        private fun readMemArg(c: WasmByteCursor, maxAlign: Int): Triple<Int, Int, Long> {
            val rawAlign = c.readUleb32AsLong()
            if ((rawAlign and 0x7FL.inv()) != 0L) {
                throw IllegalArgumentException(
                    "Malformed core module $moduleIndex, function $funcIndex: malformed memarg alignment 0x${rawAlign.toString(16)}",
                )
            }
            val rawInt = rawAlign.toInt()
            val hasMemIdx = (rawInt and 0x40) != 0
            val align = rawInt and 0x3F
            if (align > maxAlign) {
                throw IllegalArgumentException(
                    "Invalid core module $moduleIndex, function $funcIndex: alignment $align must not be larger than natural $maxAlign",
                )
            }
            val memIdx = if (hasMemIdx) c.readUleb32() else 0
            val offset = c.readUleb32AsLong()
            return Triple(memIdx, align, offset)
        }

        private fun openBlock(c: WasmByteCursor, kind: IrBlockKind): WasmOp {
            val (blockType, params, results) = decodeBlockType(c, kind.mnemonic)
            if (kind == IrBlockKind.IF) {
                popExpected(IrValType.I32, "if")
            }
            popTypes(params, kind.mnemonic)
            val blockId = nextBlockId++
            val baseHeight = valueStack.size
            controlStack.addLast(
                ControlFrame(
                    blockId = blockId,
                    kind = kind,
                    blockType = blockType,
                    params = params,
                    results = results,
                    startInsnIndex = emitted.size,
                    baseHeight = baseHeight,
                    unreachable = false,
                ),
            )
            pushVals(params)
            return when (kind) {
                IrBlockKind.BLOCK -> WasmOp.Block(blockId, blockType, params, results)
                IrBlockKind.LOOP -> WasmOp.Loop(blockId, blockType, params, results)
                IrBlockKind.IF -> WasmOp.If(blockId, blockType, params, results)
                IrBlockKind.TRY_TABLE, IrBlockKind.FUNCTION -> error("Unexpected block kind $kind")
            }
        }

        private fun openTryTable(c: WasmByteCursor): WasmOp.TryTable {
            val (blockType, params, results) = decodeBlockType(c, "try_table")
            val catchCount = readVectorCount(c, "try_table")
            // Per WebAssembly 3.0 spec, catch clause label depths resolve against the enclosing
            // control stack BEFORE pushing the try_table frame itself (depth 0 = outer block).
            val catches = ArrayList<IrCatchClause>(catchCount)
            for (i in 0 until catchCount) {
                val clause = when (val catchKind = c.readByte()) {
                    0x00 -> {
                        val tagIdx = c.readUleb32()
                        val tagType = requireTagType(tagIdx, funcIndex)
                        val target = resolveBranchTarget(c.readUleb32(), "try_table.catch")
                        validateCatchTypes(tagType.params, target.labelTypes, "catch")
                        IrCatchClause.Catch(tagIdx, tagType, target)
                    }
                    0x01 -> {
                        val tagIdx = c.readUleb32()
                        val tagType = requireTagType(tagIdx, funcIndex)
                        val target = resolveBranchTarget(c.readUleb32(), "try_table.catch_ref")
                        validateCatchTypes(tagType.params + IrValType.NON_NULL_EXNREF, target.labelTypes, "catch_ref")
                        IrCatchClause.CatchRef(tagIdx, tagType, target)
                    }
                    0x02 -> {
                        val target = resolveBranchTarget(c.readUleb32(), "try_table.catch_all")
                        validateCatchTypes(emptyList(), target.labelTypes, "catch_all")
                        IrCatchClause.CatchAll(target)
                    }
                    0x03 -> {
                        val target = resolveBranchTarget(c.readUleb32(), "try_table.catch_all_ref")
                        validateCatchTypes(listOf(IrValType.NON_NULL_EXNREF), target.labelTypes, "catch_all_ref")
                        IrCatchClause.CatchAllRef(target)
                    }
                    else -> throw IllegalArgumentException(
                        "Malformed core module $moduleIndex, function $funcIndex: invalid try_table catch kind 0x${catchKind.toString(16)}",
                    )
                }
                catches += clause
            }
            popTypes(params, "try_table")
            val blockId = nextBlockId++
            val baseHeight = valueStack.size
            controlStack.addLast(
                ControlFrame(
                    blockId = blockId,
                    kind = IrBlockKind.TRY_TABLE,
                    blockType = blockType,
                    params = params,
                    results = results,
                    startInsnIndex = emitted.size,
                    baseHeight = baseHeight,
                    unreachable = false,
                ),
            )
            pushVals(params)
            return WasmOp.TryTable(blockId, blockType, params, results, catches)
        }

        private fun validateCatchTypes(produced: List<IrValType>, expected: List<IrValType>, clauseKind: String) {
            if (produced.size != expected.size || produced.indices.any { !isSubtype(produced[it], expected[it]) }) {
                throw IllegalArgumentException(
                    "try_table $clauseKind type mismatch in core module $moduleIndex, function $funcIndex: produced ${produced.map { it.mnemonic }}, target expects ${expected.map { it.mnemonic }}",
                )
            }
        }

        private fun handleElse(): WasmOp.Else {
            val frame = controlStack.last()
            if (frame.kind != IrBlockKind.IF || frame.elseInsnIndex != null) {
                throw IllegalArgumentException(
                    "Unexpected 'else' in core module $moduleIndex, function $funcIndex",
                )
            }
            popTypes(frame.results, "else")
            if (valueStack.size != frame.baseHeight) {
                throw IllegalArgumentException(
                    "Stack height mismatch before 'else' in core module $moduleIndex, function $funcIndex",
                )
            }
            resetFrameInitializedLocals(frame)
            frame.unreachable = false
            frame.elseInsnIndex = emitted.size
            pushVals(frame.params)
            return WasmOp.Else(frame.blockId)
        }

        private fun handleEnd(): WasmOp.End {
            val frame = controlStack.last()
            if (frame.kind == IrBlockKind.IF && frame.elseInsnIndex == null &&
                (frame.params.size != frame.results.size ||
                    frame.params.indices.any { !isSubtype(frame.params[it], frame.results[it]) })
            ) {
                throw IllegalArgumentException(
                    "'if' without 'else' must preserve types in core module $moduleIndex, function $funcIndex",
                )
            }
            popTypes(frame.results, "end")
            if (valueStack.size != frame.baseHeight) {
                throw IllegalArgumentException(
                    "Stack height mismatch at 'end' in core module $moduleIndex, function $funcIndex",
                )
            }
            resetFrameInitializedLocals(frame)
            controlStack.removeLast()
            pushVals(frame.results)
            completedBlocks += IrBlockInfo(
                id = frame.blockId,
                kind = frame.kind,
                blockType = frame.blockType,
                params = frame.params,
                results = frame.results,
                branchLabelTypes = frame.labelTypes,
                startInsnIndex = frame.startInsnIndex,
                elseInsnIndex = frame.elseInsnIndex,
                endInsnIndex = emitted.size,
            )
            return WasmOp.End(frame.blockId, frame.kind)
        }

        private fun handleBrTable(c: WasmByteCursor): WasmOp.BrTable {
            val count = readVectorCount(c, "br_table")
            val targets = List(count) { resolveBranchTarget(c.readUleb32(), "br_table") }
            val defaultTarget = resolveBranchTarget(c.readUleb32(), "br_table")
            popExpected(IrValType.I32, "br_table")
            val expectedArity = defaultTarget.labelTypes.size
            for (target in targets) {
                if (target.labelTypes.size != expectedArity) {
                    throw IllegalArgumentException(
                        "br_table target arity mismatch in core module $moduleIndex, function $funcIndex",
                    )
                }
                val popped = popTypes(target.labelTypes, "br_table")
                for (t in popped) pushStackType(t)
            }
            popTypes(defaultTarget.labelTypes, "br_table")
            setUnreachable()
            return WasmOp.BrTable(targets, defaultTarget)
        }

        private fun handleUntypedSelect(): WasmOp.Select {
            popExpected(IrValType.I32, "select")
            val v2 = popAny()
            val v1 = popAny()
            if (v1 is IrStackType.UnknownRef || v2 is IrStackType.UnknownRef) {
                throw IllegalArgumentException(
                    "Untyped select cannot operate on reference type in core module $moduleIndex, function $funcIndex",
                )
            }
            val resolved = when {
                v1 is IrStackType.Unknown -> v2
                v2 is IrStackType.Unknown -> v1
                v1 == v2 -> v1
                else -> throw IllegalArgumentException(
                    "select operand mismatch in core module $moduleIndex, function $funcIndex: $v1 vs $v2",
                )
            }
            if (resolved is IrStackType.Concrete && resolved.valType.isRef()) {
                throw IllegalArgumentException(
                    "Untyped select cannot operate on reference type ${resolved.valType.mnemonic} in core module $moduleIndex, function $funcIndex",
                )
            }
            pushStackType(resolved)
            return WasmOp.Select(emptyList(), resolved)
        }

        private fun handleTypedSelect(c: WasmByteCursor): WasmOp.Select {
            val count = readVectorCount(c, "select_t")
            val types = List(count) { readValType(c, funcIndex, "select") }
            if (types.size != 1) {
                throw IllegalArgumentException(
                    "Typed select expects arity 1 in core module $moduleIndex, function $funcIndex (got ${types.size})",
                )
            }
            val vt = types[0]
            popExpected(IrValType.I32, "select_t")
            popExpected(vt, "select_t")
            popExpected(vt, "select_t")
            pushVal(vt)
            return WasmOp.Select(types, IrStackType.Concrete(vt))
        }

        private fun decodeBlockType(
            c: WasmByteCursor,
            opName: String,
        ): Triple<IrBlockType, List<IrValType>, List<IrValType>> {
            val first = c.peekByte()
            if ((first and 0x80) == 0 && (first and 0x40) != 0) {
                if (first == 0x40) {
                    c.readByte()
                    return Triple(IrBlockType.Empty, emptyList(), emptyList())
                }
                val vt = readValType(c, funcIndex, opName)
                return Triple(IrBlockType.Value(vt), emptyList(), listOf(vt))
            }
            val sleb = c.readSleb33()
            if (sleb < 0L) {
                throw IllegalArgumentException(
                    "Malformed core module $moduleIndex, function $funcIndex: overlong negative blocktype SLEB128=$sleb",
                )
            }
            if (sleb > Int.MAX_VALUE.toLong()) {
                throw IllegalArgumentException(
                    "Type index $sleb out of bounds in core module $moduleIndex, function $funcIndex",
                )
            }
            val typeIndex = sleb.toInt()
            val ft = requireFuncType(typeIndex, funcIndex)
            return Triple(IrBlockType.TypeRef(typeIndex), ft.params, ft.results)
        }

        private fun resolveBranchTarget(depth: Int, opName: String): IrBranchTarget {
            if (depth !in 0 until controlStack.size) {
                throw IllegalArgumentException(
                    "Branch depth $depth out of range in core module $moduleIndex, function $funcIndex at '$opName'",
                )
            }
            val targetFrame = controlStack[controlStack.size - 1 - depth]
            return IrBranchTarget(
                depth = depth,
                targetBlockId = targetFrame.blockId,
                targetKind = targetFrame.kind,
                labelTypes = targetFrame.labelTypes,
                unwindHeight = targetFrame.baseHeight,
            )
        }

        private fun requireLocalType(localIndex: Int): IrValType =
            allLocals.getOrNull(localIndex)?.valType
                ?: throw IllegalArgumentException(
                    "Local index $localIndex out of bounds in core module $moduleIndex, function $funcIndex",
                )

        private fun popAny(): IrStackType {
            val frame = controlStack.last()
            if (valueStack.size == frame.baseHeight) {
                if (frame.unreachable) return IrStackType.Unknown
                throw IllegalArgumentException(
                    "Operand stack underflow in core module $moduleIndex, function $funcIndex",
                )
            }
            return valueStack.removeAt(valueStack.lastIndex)
        }

        private fun markLocalInitialized(localIdx: Int) {
            if (!localInit[localIdx]) {
                localInit[localIdx] = true
                controlStack.last().newlyInitializedLocals += localIdx
            }
        }

        private fun resetFrameInitializedLocals(frame: ControlFrame) {
            for (idx in frame.newlyInitializedLocals) {
                localInit[idx] = false
            }
            frame.newlyInitializedLocals.clear()
        }

        private fun popExpected(expected: IrValType, opName: String): IrStackType {
            val popped = popAny()
            if (popped is IrStackType.UnknownRef && !expected.isRef()) {
                throw IllegalArgumentException(
                    "Type mismatch in core module $moduleIndex, function $funcIndex at '$opName': expected ${expected.mnemonic}, found ${popped.mnemonic}",
                )
            }
            if (popped is IrStackType.Concrete && !isSubtype(popped.valType, expected)) {
                throw IllegalArgumentException(
                    "Type mismatch in core module $moduleIndex, function $funcIndex at '$opName': expected ${expected.mnemonic}, found ${popped.valType.mnemonic}",
                )
            }
            return popped
        }

        private fun popTypes(expected: List<IrValType>, opName: String): List<IrStackType> {
            val poppedReversed = ArrayList<IrStackType>(expected.size)
            for (i in expected.lastIndex downTo 0) {
                poppedReversed += popExpected(expected[i], opName)
            }
            return poppedReversed.asReversed()
        }

        private fun pushVal(valType: IrValType) {
            valueStack.add(IrStackType.Concrete(valType))
        }

        private fun pushStackType(stackType: IrStackType) {
            valueStack.add(stackType)
        }

        private fun pushVals(types: List<IrValType>) {
            for (t in types) pushVal(t)
        }

        private fun setUnreachable() {
            val frame = controlStack.last()
            while (valueStack.size > frame.baseHeight) {
                valueStack.removeAt(valueStack.lastIndex)
            }
            frame.unreachable = true
        }
    }

    private companion object {
        const val SECTION_CUSTOM = 0
        const val SECTION_TYPE = 1
        const val SECTION_IMPORT = 2
        const val SECTION_FUNCTION = 3
        const val SECTION_TABLE = 4
        const val SECTION_MEMORY = 5
        const val SECTION_GLOBAL = 6
        const val SECTION_EXPORT = 7
        const val SECTION_START = 8
        const val SECTION_ELEMENT = 9
        const val SECTION_CODE = 10
        const val SECTION_DATA = 11
        const val SECTION_DATACOUNT = 12
        const val SECTION_TAG = 13

        const val MAX_WASM32_MEMORY_PAGES = 65536L
        const val MAX_LOCALS_U32 = 0xFFFF_FFFFL
        const val MAX_MATERIALIZED_LOCALS = 1_000_000L

        fun sectionOrderRank(sectionId: Int): Int? = when (sectionId) {
            SECTION_TYPE -> 1
            SECTION_IMPORT -> 2
            SECTION_FUNCTION -> 3
            SECTION_TABLE -> 4
            SECTION_MEMORY -> 5
            SECTION_TAG -> 6
            SECTION_GLOBAL -> 7
            SECTION_EXPORT -> 8
            SECTION_START -> 9
            SECTION_ELEMENT -> 10
            SECTION_DATACOUNT -> 11
            SECTION_CODE -> 12
            SECTION_DATA -> 13
            else -> null
        }

        val LOAD_BY_OPCODE: Array<Pair<LoadKind, Int>?> = arrayOfNulls<Pair<LoadKind, Int>>(256).apply {
            this[0x28] = LoadKind.I32 to 2
            this[0x29] = LoadKind.I64 to 3
            this[0x2A] = LoadKind.F32 to 2
            this[0x2B] = LoadKind.F64 to 3
            this[0x2C] = LoadKind.I32_8S to 0
            this[0x2D] = LoadKind.I32_8U to 0
            this[0x2E] = LoadKind.I32_16S to 1
            this[0x2F] = LoadKind.I32_16U to 1
            this[0x30] = LoadKind.I64_8S to 0
            this[0x31] = LoadKind.I64_8U to 0
            this[0x32] = LoadKind.I64_16S to 1
            this[0x33] = LoadKind.I64_16U to 1
            this[0x34] = LoadKind.I64_32S to 2
            this[0x35] = LoadKind.I64_32U to 2
        }

        val STORE_BY_OPCODE: Array<Pair<StoreKind, Int>?> = arrayOfNulls<Pair<StoreKind, Int>>(256).apply {
            this[0x36] = StoreKind.I32 to 2
            this[0x37] = StoreKind.I64 to 3
            this[0x38] = StoreKind.F32 to 2
            this[0x39] = StoreKind.F64 to 3
            this[0x3A] = StoreKind.I32_8 to 0
            this[0x3B] = StoreKind.I32_16 to 1
            this[0x3C] = StoreKind.I64_8 to 0
            this[0x3D] = StoreKind.I64_16 to 1
            this[0x3E] = StoreKind.I64_32 to 2
        }

        val UNARY_BY_OPCODE: Array<UnaryOp?> = arrayOfNulls<UnaryOp>(256).apply {
            this[0x45] = UnaryOp.I32_EQZ
            this[0x50] = UnaryOp.I64_EQZ
            this[0x67] = UnaryOp.I32_CLZ
            this[0x68] = UnaryOp.I32_CTZ
            this[0x69] = UnaryOp.I32_POPCNT
            this[0x79] = UnaryOp.I64_CLZ
            this[0x7A] = UnaryOp.I64_CTZ
            this[0x7B] = UnaryOp.I64_POPCNT
            this[0x8B] = UnaryOp.F32_ABS
            this[0x8C] = UnaryOp.F32_NEG
            this[0x8D] = UnaryOp.F32_CEIL
            this[0x8E] = UnaryOp.F32_FLOOR
            this[0x8F] = UnaryOp.F32_TRUNC
            this[0x90] = UnaryOp.F32_NEAREST
            this[0x91] = UnaryOp.F32_SQRT
            this[0x99] = UnaryOp.F64_ABS
            this[0x9A] = UnaryOp.F64_NEG
            this[0x9B] = UnaryOp.F64_CEIL
            this[0x9C] = UnaryOp.F64_FLOOR
            this[0x9D] = UnaryOp.F64_TRUNC
            this[0x9E] = UnaryOp.F64_NEAREST
            this[0x9F] = UnaryOp.F64_SQRT
            this[0xA7] = UnaryOp.I32_WRAP_I64
            this[0xA8] = UnaryOp.I32_TRUNC_F32_S
            this[0xA9] = UnaryOp.I32_TRUNC_F32_U
            this[0xAA] = UnaryOp.I32_TRUNC_F64_S
            this[0xAB] = UnaryOp.I32_TRUNC_F64_U
            this[0xAC] = UnaryOp.I64_EXTEND_I32_S
            this[0xAD] = UnaryOp.I64_EXTEND_I32_U
            this[0xAE] = UnaryOp.I64_TRUNC_F32_S
            this[0xAF] = UnaryOp.I64_TRUNC_F32_U
            this[0xB0] = UnaryOp.I64_TRUNC_F64_S
            this[0xB1] = UnaryOp.I64_TRUNC_F64_U
            this[0xB2] = UnaryOp.F32_CONVERT_I32_S
            this[0xB3] = UnaryOp.F32_CONVERT_I32_U
            this[0xB4] = UnaryOp.F32_CONVERT_I64_S
            this[0xB5] = UnaryOp.F32_CONVERT_I64_U
            this[0xB6] = UnaryOp.F32_DEMOTE_F64
            this[0xB7] = UnaryOp.F64_CONVERT_I32_S
            this[0xB8] = UnaryOp.F64_CONVERT_I32_U
            this[0xB9] = UnaryOp.F64_CONVERT_I64_S
            this[0xBA] = UnaryOp.F64_CONVERT_I64_U
            this[0xBB] = UnaryOp.F64_PROMOTE_F32
            this[0xBC] = UnaryOp.I32_REINTERPRET_F32
            this[0xBD] = UnaryOp.I64_REINTERPRET_F64
            this[0xBE] = UnaryOp.F32_REINTERPRET_I32
            this[0xBF] = UnaryOp.F64_REINTERPRET_I64
            this[0xC0] = UnaryOp.I32_EXTEND_8_S
            this[0xC1] = UnaryOp.I32_EXTEND_16_S
            this[0xC2] = UnaryOp.I64_EXTEND_8_S
            this[0xC3] = UnaryOp.I64_EXTEND_16_S
            this[0xC4] = UnaryOp.I64_EXTEND_32_S
        }

        val BINARY_BY_OPCODE: Array<BinaryOp?> = arrayOfNulls<BinaryOp>(256).apply {
            this[0x46] = BinaryOp.I32_EQ
            this[0x47] = BinaryOp.I32_NE
            this[0x48] = BinaryOp.I32_LT_S
            this[0x49] = BinaryOp.I32_LT_U
            this[0x4A] = BinaryOp.I32_GT_S
            this[0x4B] = BinaryOp.I32_GT_U
            this[0x4C] = BinaryOp.I32_LE_S
            this[0x4D] = BinaryOp.I32_LE_U
            this[0x4E] = BinaryOp.I32_GE_S
            this[0x4F] = BinaryOp.I32_GE_U
            this[0x51] = BinaryOp.I64_EQ
            this[0x52] = BinaryOp.I64_NE
            this[0x53] = BinaryOp.I64_LT_S
            this[0x54] = BinaryOp.I64_LT_U
            this[0x55] = BinaryOp.I64_GT_S
            this[0x56] = BinaryOp.I64_GT_U
            this[0x57] = BinaryOp.I64_LE_S
            this[0x58] = BinaryOp.I64_LE_U
            this[0x59] = BinaryOp.I64_GE_S
            this[0x5A] = BinaryOp.I64_GE_U
            this[0x5B] = BinaryOp.F32_EQ
            this[0x5C] = BinaryOp.F32_NE
            this[0x5D] = BinaryOp.F32_LT
            this[0x5E] = BinaryOp.F32_GT
            this[0x5F] = BinaryOp.F32_LE
            this[0x60] = BinaryOp.F32_GE
            this[0x61] = BinaryOp.F64_EQ
            this[0x62] = BinaryOp.F64_NE
            this[0x63] = BinaryOp.F64_LT
            this[0x64] = BinaryOp.F64_GT
            this[0x65] = BinaryOp.F64_LE
            this[0x66] = BinaryOp.F64_GE
            this[0x6A] = BinaryOp.I32_ADD
            this[0x6B] = BinaryOp.I32_SUB
            this[0x6C] = BinaryOp.I32_MUL
            this[0x6D] = BinaryOp.I32_DIV_S
            this[0x6E] = BinaryOp.I32_DIV_U
            this[0x6F] = BinaryOp.I32_REM_S
            this[0x70] = BinaryOp.I32_REM_U
            this[0x71] = BinaryOp.I32_AND
            this[0x72] = BinaryOp.I32_OR
            this[0x73] = BinaryOp.I32_XOR
            this[0x74] = BinaryOp.I32_SHL
            this[0x75] = BinaryOp.I32_SHR_S
            this[0x76] = BinaryOp.I32_SHR_U
            this[0x77] = BinaryOp.I32_ROTL
            this[0x78] = BinaryOp.I32_ROTR
            this[0x7C] = BinaryOp.I64_ADD
            this[0x7D] = BinaryOp.I64_SUB
            this[0x7E] = BinaryOp.I64_MUL
            this[0x7F] = BinaryOp.I64_DIV_S
            this[0x80] = BinaryOp.I64_DIV_U
            this[0x81] = BinaryOp.I64_REM_S
            this[0x82] = BinaryOp.I64_REM_U
            this[0x83] = BinaryOp.I64_AND
            this[0x84] = BinaryOp.I64_OR
            this[0x85] = BinaryOp.I64_XOR
            this[0x86] = BinaryOp.I64_SHL
            this[0x87] = BinaryOp.I64_SHR_S
            this[0x88] = BinaryOp.I64_SHR_U
            this[0x89] = BinaryOp.I64_ROTL
            this[0x8A] = BinaryOp.I64_ROTR
            this[0x92] = BinaryOp.F32_ADD
            this[0x93] = BinaryOp.F32_SUB
            this[0x94] = BinaryOp.F32_MUL
            this[0x95] = BinaryOp.F32_DIV
            this[0x96] = BinaryOp.F32_MIN
            this[0x97] = BinaryOp.F32_MAX
            this[0x98] = BinaryOp.F32_COPYSIGN
            this[0xA0] = BinaryOp.F64_ADD
            this[0xA1] = BinaryOp.F64_SUB
            this[0xA2] = BinaryOp.F64_MUL
            this[0xA3] = BinaryOp.F64_DIV
            this[0xA4] = BinaryOp.F64_MIN
            this[0xA5] = BinaryOp.F64_MAX
            this[0xA6] = BinaryOp.F64_COPYSIGN
        }

        val SIMD_LOAD_BY_SUBOP: Array<SimdLoadKind?> = arrayOfNulls<SimdLoadKind>(256).apply {
            this[0x00] = SimdLoadKind.V128
            this[0x01] = SimdLoadKind.I8X8_S
            this[0x02] = SimdLoadKind.I8X8_U
            this[0x03] = SimdLoadKind.I16X4_S
            this[0x04] = SimdLoadKind.I16X4_U
            this[0x05] = SimdLoadKind.I32X2_S
            this[0x06] = SimdLoadKind.I32X2_U
            this[0x07] = SimdLoadKind.I8_SPLAT
            this[0x08] = SimdLoadKind.I16_SPLAT
            this[0x09] = SimdLoadKind.I32_SPLAT
            this[0x0A] = SimdLoadKind.I64_SPLAT
            this[0x5C] = SimdLoadKind.I32_ZERO
            this[0x5D] = SimdLoadKind.I64_ZERO
        }

        val SIMD_LANE_MEM_KINDS: Array<SimdLaneMemKind> = arrayOf(
            SimdLaneMemKind.LANE_8,
            SimdLaneMemKind.LANE_16,
            SimdLaneMemKind.LANE_32,
            SimdLaneMemKind.LANE_64,
        )

        val SIMD_SPLAT_BY_SUBOP: Array<SimdSplatKind?> = arrayOfNulls<SimdSplatKind>(256).apply {
            this[0x0F] = SimdSplatKind.I8X16
            this[0x10] = SimdSplatKind.I16X8
            this[0x11] = SimdSplatKind.I32X4
            this[0x12] = SimdSplatKind.I64X2
            this[0x13] = SimdSplatKind.F32X4
            this[0x14] = SimdSplatKind.F64X2
        }

        val SIMD_EXTRACT_BY_SUBOP: Array<SimdExtractKind?> = arrayOfNulls<SimdExtractKind>(256).apply {
            this[0x15] = SimdExtractKind.I8X16_S
            this[0x16] = SimdExtractKind.I8X16_U
            this[0x18] = SimdExtractKind.I16X8_S
            this[0x19] = SimdExtractKind.I16X8_U
            this[0x1B] = SimdExtractKind.I32X4
            this[0x1D] = SimdExtractKind.I64X2
            this[0x1F] = SimdExtractKind.F32X4
            this[0x21] = SimdExtractKind.F64X2
        }

        val SIMD_REPLACE_BY_SUBOP: Array<SimdReplaceKind?> = arrayOfNulls<SimdReplaceKind>(256).apply {
            this[0x17] = SimdReplaceKind.I8X16
            this[0x1A] = SimdReplaceKind.I16X8
            this[0x1C] = SimdReplaceKind.I32X4
            this[0x1E] = SimdReplaceKind.I64X2
            this[0x20] = SimdReplaceKind.F32X4
            this[0x22] = SimdReplaceKind.F64X2
        }

        val SIMD_UNARY_BY_SUBOP: Array<SimdUnaryOp?> = arrayOfNulls<SimdUnaryOp>(256).apply {
            this[0x4D] = SimdUnaryOp.V128_NOT
            this[0x53] = SimdUnaryOp.V128_ANY_TRUE
            this[0x5E] = SimdUnaryOp.F32X4_DEMOTE_F64X2_ZERO
            this[0x5F] = SimdUnaryOp.F64X2_PROMOTE_LOW_F32X4
            this[0x60] = SimdUnaryOp.I8X16_ABS
            this[0x61] = SimdUnaryOp.I8X16_NEG
            this[0x62] = SimdUnaryOp.I8X16_POPCNT
            this[0x63] = SimdUnaryOp.I8X16_ALL_TRUE
            this[0x64] = SimdUnaryOp.I8X16_BITMASK
            this[0x67] = SimdUnaryOp.F32X4_CEIL
            this[0x68] = SimdUnaryOp.F32X4_FLOOR
            this[0x69] = SimdUnaryOp.F32X4_TRUNC
            this[0x6A] = SimdUnaryOp.F32X4_NEAREST
            this[0x74] = SimdUnaryOp.F64X2_CEIL
            this[0x75] = SimdUnaryOp.F64X2_FLOOR
            this[0x7A] = SimdUnaryOp.F64X2_TRUNC
            this[0x7C] = SimdUnaryOp.I16X8_EXTADD_PAIRWISE_I8X16_S
            this[0x7D] = SimdUnaryOp.I16X8_EXTADD_PAIRWISE_I8X16_U
            this[0x7E] = SimdUnaryOp.I32X4_EXTADD_PAIRWISE_I16X8_S
            this[0x7F] = SimdUnaryOp.I32X4_EXTADD_PAIRWISE_I16X8_U
            this[0x80] = SimdUnaryOp.I16X8_ABS
            this[0x81] = SimdUnaryOp.I16X8_NEG
            this[0x83] = SimdUnaryOp.I16X8_ALL_TRUE
            this[0x84] = SimdUnaryOp.I16X8_BITMASK
            this[0x87] = SimdUnaryOp.I16X8_EXTEND_LOW_I8X16_S
            this[0x88] = SimdUnaryOp.I16X8_EXTEND_HIGH_I8X16_S
            this[0x89] = SimdUnaryOp.I16X8_EXTEND_LOW_I8X16_U
            this[0x8A] = SimdUnaryOp.I16X8_EXTEND_HIGH_I8X16_U
            this[0x94] = SimdUnaryOp.F64X2_NEAREST
            this[0xA0] = SimdUnaryOp.I32X4_ABS
            this[0xA1] = SimdUnaryOp.I32X4_NEG
            this[0xA3] = SimdUnaryOp.I32X4_ALL_TRUE
            this[0xA4] = SimdUnaryOp.I32X4_BITMASK
            this[0xA7] = SimdUnaryOp.I32X4_EXTEND_LOW_I16X8_S
            this[0xA8] = SimdUnaryOp.I32X4_EXTEND_HIGH_I16X8_S
            this[0xA9] = SimdUnaryOp.I32X4_EXTEND_LOW_I16X8_U
            this[0xAA] = SimdUnaryOp.I32X4_EXTEND_HIGH_I16X8_U
            this[0xC0] = SimdUnaryOp.I64X2_ABS
            this[0xC1] = SimdUnaryOp.I64X2_NEG
            this[0xC3] = SimdUnaryOp.I64X2_ALL_TRUE
            this[0xC4] = SimdUnaryOp.I64X2_BITMASK
            this[0xC7] = SimdUnaryOp.I64X2_EXTEND_LOW_I32X4_S
            this[0xC8] = SimdUnaryOp.I64X2_EXTEND_HIGH_I32X4_S
            this[0xC9] = SimdUnaryOp.I64X2_EXTEND_LOW_I32X4_U
            this[0xCA] = SimdUnaryOp.I64X2_EXTEND_HIGH_I32X4_U
            this[0xE0] = SimdUnaryOp.F32X4_ABS
            this[0xE1] = SimdUnaryOp.F32X4_NEG
            this[0xE3] = SimdUnaryOp.F32X4_SQRT
            this[0xEC] = SimdUnaryOp.F64X2_ABS
            this[0xED] = SimdUnaryOp.F64X2_NEG
            this[0xEF] = SimdUnaryOp.F64X2_SQRT
            this[0xF8] = SimdUnaryOp.I32X4_TRUNC_SAT_F32X4_S
            this[0xF9] = SimdUnaryOp.I32X4_TRUNC_SAT_F32X4_U
            this[0xFA] = SimdUnaryOp.F32X4_CONVERT_I32X4_S
            this[0xFB] = SimdUnaryOp.F32X4_CONVERT_I32X4_U
            this[0xFC] = SimdUnaryOp.I32X4_TRUNC_SAT_F64X2_S_ZERO
            this[0xFD] = SimdUnaryOp.I32X4_TRUNC_SAT_F64X2_U_ZERO
            this[0xFE] = SimdUnaryOp.F64X2_CONVERT_LOW_I32X4_S
            this[0xFF] = SimdUnaryOp.F64X2_CONVERT_LOW_I32X4_U
        }

        val SIMD_BINARY_BY_SUBOP: Array<SimdBinaryOp?> = arrayOfNulls<SimdBinaryOp>(256).apply {
            this[0x0E] = SimdBinaryOp.I8X16_SWIZZLE
            this[0x23] = SimdBinaryOp.I8X16_EQ
            this[0x24] = SimdBinaryOp.I8X16_NE
            this[0x25] = SimdBinaryOp.I8X16_LT_S
            this[0x26] = SimdBinaryOp.I8X16_LT_U
            this[0x27] = SimdBinaryOp.I8X16_GT_S
            this[0x28] = SimdBinaryOp.I8X16_GT_U
            this[0x29] = SimdBinaryOp.I8X16_LE_S
            this[0x2A] = SimdBinaryOp.I8X16_LE_U
            this[0x2B] = SimdBinaryOp.I8X16_GE_S
            this[0x2C] = SimdBinaryOp.I8X16_GE_U
            this[0x2D] = SimdBinaryOp.I16X8_EQ
            this[0x2E] = SimdBinaryOp.I16X8_NE
            this[0x2F] = SimdBinaryOp.I16X8_LT_S
            this[0x30] = SimdBinaryOp.I16X8_LT_U
            this[0x31] = SimdBinaryOp.I16X8_GT_S
            this[0x32] = SimdBinaryOp.I16X8_GT_U
            this[0x33] = SimdBinaryOp.I16X8_LE_S
            this[0x34] = SimdBinaryOp.I16X8_LE_U
            this[0x35] = SimdBinaryOp.I16X8_GE_S
            this[0x36] = SimdBinaryOp.I16X8_GE_U
            this[0x37] = SimdBinaryOp.I32X4_EQ
            this[0x38] = SimdBinaryOp.I32X4_NE
            this[0x39] = SimdBinaryOp.I32X4_LT_S
            this[0x3A] = SimdBinaryOp.I32X4_LT_U
            this[0x3B] = SimdBinaryOp.I32X4_GT_S
            this[0x3C] = SimdBinaryOp.I32X4_GT_U
            this[0x3D] = SimdBinaryOp.I32X4_LE_S
            this[0x3E] = SimdBinaryOp.I32X4_LE_U
            this[0x3F] = SimdBinaryOp.I32X4_GE_S
            this[0x40] = SimdBinaryOp.I32X4_GE_U
            this[0x41] = SimdBinaryOp.F32X4_EQ
            this[0x42] = SimdBinaryOp.F32X4_NE
            this[0x43] = SimdBinaryOp.F32X4_LT
            this[0x44] = SimdBinaryOp.F32X4_GT
            this[0x45] = SimdBinaryOp.F32X4_LE
            this[0x46] = SimdBinaryOp.F32X4_GE
            this[0x47] = SimdBinaryOp.F64X2_EQ
            this[0x48] = SimdBinaryOp.F64X2_NE
            this[0x49] = SimdBinaryOp.F64X2_LT
            this[0x4A] = SimdBinaryOp.F64X2_GT
            this[0x4B] = SimdBinaryOp.F64X2_LE
            this[0x4C] = SimdBinaryOp.F64X2_GE
            this[0x4E] = SimdBinaryOp.V128_AND
            this[0x4F] = SimdBinaryOp.V128_ANDNOT
            this[0x50] = SimdBinaryOp.V128_OR
            this[0x51] = SimdBinaryOp.V128_XOR
            this[0x65] = SimdBinaryOp.I8X16_NARROW_I16X8_S
            this[0x66] = SimdBinaryOp.I8X16_NARROW_I16X8_U
            this[0x6E] = SimdBinaryOp.I8X16_ADD
            this[0x6F] = SimdBinaryOp.I8X16_ADD_SAT_S
            this[0x70] = SimdBinaryOp.I8X16_ADD_SAT_U
            this[0x71] = SimdBinaryOp.I8X16_SUB
            this[0x72] = SimdBinaryOp.I8X16_SUB_SAT_S
            this[0x73] = SimdBinaryOp.I8X16_SUB_SAT_U
            this[0x76] = SimdBinaryOp.I8X16_MIN_S
            this[0x77] = SimdBinaryOp.I8X16_MIN_U
            this[0x78] = SimdBinaryOp.I8X16_MAX_S
            this[0x79] = SimdBinaryOp.I8X16_MAX_U
            this[0x7B] = SimdBinaryOp.I8X16_AVGR_U
            this[0x82] = SimdBinaryOp.I16X8_Q15MULR_SAT_S
            this[0x85] = SimdBinaryOp.I16X8_NARROW_I32X4_S
            this[0x86] = SimdBinaryOp.I16X8_NARROW_I32X4_U
            this[0x8E] = SimdBinaryOp.I16X8_ADD
            this[0x8F] = SimdBinaryOp.I16X8_ADD_SAT_S
            this[0x90] = SimdBinaryOp.I16X8_ADD_SAT_U
            this[0x91] = SimdBinaryOp.I16X8_SUB
            this[0x92] = SimdBinaryOp.I16X8_SUB_SAT_S
            this[0x93] = SimdBinaryOp.I16X8_SUB_SAT_U
            this[0x95] = SimdBinaryOp.I16X8_MUL
            this[0x96] = SimdBinaryOp.I16X8_MIN_S
            this[0x97] = SimdBinaryOp.I16X8_MIN_U
            this[0x98] = SimdBinaryOp.I16X8_MAX_S
            this[0x99] = SimdBinaryOp.I16X8_MAX_U
            this[0x9B] = SimdBinaryOp.I16X8_AVGR_U
            this[0x9C] = SimdBinaryOp.I16X8_EXTMUL_LOW_I8X16_S
            this[0x9D] = SimdBinaryOp.I16X8_EXTMUL_HIGH_I8X16_S
            this[0x9E] = SimdBinaryOp.I16X8_EXTMUL_LOW_I8X16_U
            this[0x9F] = SimdBinaryOp.I16X8_EXTMUL_HIGH_I8X16_U
            this[0xAE] = SimdBinaryOp.I32X4_ADD
            this[0xB1] = SimdBinaryOp.I32X4_SUB
            this[0xB5] = SimdBinaryOp.I32X4_MUL
            this[0xB6] = SimdBinaryOp.I32X4_MIN_S
            this[0xB7] = SimdBinaryOp.I32X4_MIN_U
            this[0xB8] = SimdBinaryOp.I32X4_MAX_S
            this[0xB9] = SimdBinaryOp.I32X4_MAX_U
            this[0xBA] = SimdBinaryOp.I32X4_DOT_I16X8_S
            this[0xBC] = SimdBinaryOp.I32X4_EXTMUL_LOW_I16X8_S
            this[0xBD] = SimdBinaryOp.I32X4_EXTMUL_HIGH_I16X8_S
            this[0xBE] = SimdBinaryOp.I32X4_EXTMUL_LOW_I16X8_U
            this[0xBF] = SimdBinaryOp.I32X4_EXTMUL_HIGH_I16X8_U
            this[0xCE] = SimdBinaryOp.I64X2_ADD
            this[0xD1] = SimdBinaryOp.I64X2_SUB
            this[0xD5] = SimdBinaryOp.I64X2_MUL
            this[0xD6] = SimdBinaryOp.I64X2_EQ
            this[0xD7] = SimdBinaryOp.I64X2_NE
            this[0xD8] = SimdBinaryOp.I64X2_LT_S
            this[0xD9] = SimdBinaryOp.I64X2_GT_S
            this[0xDA] = SimdBinaryOp.I64X2_LE_S
            this[0xDB] = SimdBinaryOp.I64X2_GE_S
            this[0xDC] = SimdBinaryOp.I64X2_EXTMUL_LOW_I32X4_S
            this[0xDD] = SimdBinaryOp.I64X2_EXTMUL_HIGH_I32X4_S
            this[0xDE] = SimdBinaryOp.I64X2_EXTMUL_LOW_I32X4_U
            this[0xDF] = SimdBinaryOp.I64X2_EXTMUL_HIGH_I32X4_U
            this[0xE4] = SimdBinaryOp.F32X4_ADD
            this[0xE5] = SimdBinaryOp.F32X4_SUB
            this[0xE6] = SimdBinaryOp.F32X4_MUL
            this[0xE7] = SimdBinaryOp.F32X4_DIV
            this[0xE8] = SimdBinaryOp.F32X4_MIN
            this[0xE9] = SimdBinaryOp.F32X4_MAX
            this[0xEA] = SimdBinaryOp.F32X4_PMIN
            this[0xEB] = SimdBinaryOp.F32X4_PMAX
            this[0xF0] = SimdBinaryOp.F64X2_ADD
            this[0xF1] = SimdBinaryOp.F64X2_SUB
            this[0xF2] = SimdBinaryOp.F64X2_MUL
            this[0xF3] = SimdBinaryOp.F64X2_DIV
            this[0xF4] = SimdBinaryOp.F64X2_MIN
            this[0xF5] = SimdBinaryOp.F64X2_MAX
            this[0xF6] = SimdBinaryOp.F64X2_PMIN
            this[0xF7] = SimdBinaryOp.F64X2_PMAX
        }

        val SIMD_SHIFT_BY_SUBOP: Array<SimdShiftOp?> = arrayOfNulls<SimdShiftOp>(256).apply {
            this[0x6B] = SimdShiftOp.I8X16_SHL
            this[0x6C] = SimdShiftOp.I8X16_SHR_S
            this[0x6D] = SimdShiftOp.I8X16_SHR_U
            this[0x8B] = SimdShiftOp.I16X8_SHL
            this[0x8C] = SimdShiftOp.I16X8_SHR_S
            this[0x8D] = SimdShiftOp.I16X8_SHR_U
            this[0xAB] = SimdShiftOp.I32X4_SHL
            this[0xAC] = SimdShiftOp.I32X4_SHR_S
            this[0xAD] = SimdShiftOp.I32X4_SHR_U
            this[0xCB] = SimdShiftOp.I64X2_SHL
            this[0xCC] = SimdShiftOp.I64X2_SHR_S
            this[0xCD] = SimdShiftOp.I64X2_SHR_U
        }
    }
}
