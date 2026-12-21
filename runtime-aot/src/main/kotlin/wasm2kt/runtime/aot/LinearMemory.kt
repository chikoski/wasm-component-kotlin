@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt.runtime.aot

import wasm2kt.runtime.canonical.CanonicalMemory
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.canonical.trap
import java.io.EOFException
import java.io.InputStream
import java.util.Arrays

/**
 * Concrete `final` linear memory backed directly by a [ByteArray] without `VarHandle` (compatible
 * with JVM 17 and Android API 26).
 *
 * Logical size [byteLength] is tracked separately from the backing array capacity so [grow] can
 * expand capacity geometrically and avoid copying on every 1-page growth. Effective addresses are
 * bounds-checked in 32-bit signed integer arithmetic against [byteLength] (safe because [MAX_PAGES]
 * is 32,767, keeping [byteLength] <= `0x7FFF_0000`), raising
 * [wasm2kt.runtime.ComponentTrapException] on out-of-bounds access. [grow] supports up to
 * [MAX_PAGES] (32,767) pages and returns `-1` without trapping or poisoning when the limit is
 * exceeded or an [OutOfMemoryError] occurs.
 *
 * Code generated for Core Wasm must read [data] via this object's methods (or reload the backing
 * array after calls and `memory.grow`) rather than caching a local array reference across [grow];
 * [fixedBackingArray] (`mem_N_data`) caching is valid only for memories proven at build time
 * never to grow. Under Component Model async execution, all accesses and `memory.grow` resizes are
 * serialized across threads through `SessionLoop` and `StackSwitching` handoff barriers, so [data]
 * and [pages] are always visible across guest continuation threads without per-load volatile reads.
 */
@InternalWasm2KtApi
class LinearMemory(
    initialPages: Int,
    maxPages: Int? = null,
    dataSegments: Array<ByteArray> = EMPTY_SEGMENTS,
) : CanonicalMemory {
    val maxPages: Int = run {
        require(initialPages in 0..MAX_PAGES) { "initialPages $initialPages out of range 0..$MAX_PAGES" }
        if (maxPages != null) {
            require(maxPages >= initialPages) { "maxPages $maxPages < initialPages $initialPages" }
            minOf(maxPages, MAX_PAGES)
        } else {
            MAX_PAGES
        }
    }

    var pages: Int = initialPages
        private set

    private var byteLength: Int = initialPages * PAGE_SIZE
    private var data: ByteArray = ByteArray(byteLength)
    private val segments: Array<ByteArray> = dataSegments.copyOf()

    override val byteSize: Long
        get() = byteLength.toLong()

    val capacityBytes: Int
        get() = data.size

    /**
     * Returns the current backing byte array. Note that after [grow], `backingArray().size` may
     * exceed the logical [byteSize]; callers must validate offsets against [byteSize] rather than
     * the array's `.size`.
     */
    fun backingArray(): ByteArray = data

    override fun backingByteArrayOrNull(): ByteArray = data

    fun byteLength(): Int = byteLength

    /**
     * Returns the backing byte array for a memory proven at build time never to grow, after
     * verifying that its physical length matches [byteSize].
     */
    fun fixedBackingArray(): ByteArray {
        check(data.size == byteLength) {
            "Fixed-size backing array length ${data.size} != logical byteLength $byteLength"
        }
        return data
    }

    fun pages(): Int = pages

    /**
     * Grows linear memory by [delta] (unsigned 32-bit) pages. Returns the previous page count on
     * success, or `-1` if the growth exceeds [maxPages] or throws [OutOfMemoryError]. Never traps.
     */
    fun grow(delta: Int): Int = growWith(delta) { newCapacity -> data.copyOf(newCapacity) }

    internal inline fun growWith(
        delta: Int,
        allocateCopy: (newByteCapacity: Int) -> ByteArray,
    ): Int {
        val d = delta.toLong() and 0xFFFF_FFFFL
        val oldPages = pages
        if (d == 0L) return oldPages
        val newPagesLong = oldPages.toLong() + d
        if (newPagesLong > maxPages.toLong()) return -1
        val newPages = newPagesLong.toInt()
        val newByteLength = newPages * PAGE_SIZE
        if (newByteLength > data.size) {
            val oldCapPages = data.size / PAGE_SIZE
            val targetPages = computeGrowthTargetPages(oldCapPages, newPages, maxPages)
            val newData = try {
                allocateCopy(targetPages * PAGE_SIZE)
            } catch (_: OutOfMemoryError) {
                if (targetPages == newPages) return -1
                try {
                    allocateCopy(newByteLength)
                } catch (_: OutOfMemoryError) {
                    return -1
                }
            }
            data = newData
        }
        pages = newPages
        byteLength = newByteLength
        return oldPages
    }

    private fun checkDirectRange(addr: Int, len: Int) {
        if (len < 0) trap("Negative memory access length $len")
        val size = byteLength
        if (addr < 0 || addr > size - len) {
            trapLinearOutOfBounds(addr.toLong() and 0xFFFF_FFFFL, len.toLong(), size)
        }
    }

    // ---------------------------------------------------------------- Core Wasm loads (offset == 0)

    fun loadI32(addr: Int): Int =
        readI32LE(data, checkBounds0(addr, 4, byteLength))

    fun loadI64(addr: Int): Long =
        readI64LE(data, checkBounds0(addr, 8, byteLength))

    fun loadF32(addr: Int): Float =
        java.lang.Float.intBitsToFloat(loadI32(addr))

    fun loadF64(addr: Int): Double =
        java.lang.Double.longBitsToDouble(loadI64(addr))

    fun loadI32_8s(addr: Int): Int =
        data[checkBounds0(addr, 1, byteLength)].toInt()

    fun loadI32_8u(addr: Int): Int =
        data[checkBounds0(addr, 1, byteLength)].toInt() and 0xFF

    fun loadI32_16s(addr: Int): Int =
        readI16S(data, checkBounds0(addr, 2, byteLength))

    fun loadI32_16u(addr: Int): Int =
        readI16U(data, checkBounds0(addr, 2, byteLength))

    fun loadI64_8s(addr: Int): Long =
        data[checkBounds0(addr, 1, byteLength)].toLong()

    fun loadI64_8u(addr: Int): Long =
        data[checkBounds0(addr, 1, byteLength)].toLong() and 0xFFL

    fun loadI64_16s(addr: Int): Long = loadI32_16s(addr).toLong()

    fun loadI64_16u(addr: Int): Long = loadI32_16u(addr).toLong()

    fun loadI64_32s(addr: Int): Long = loadI32(addr).toLong()

    fun loadI64_32u(addr: Int): Long = loadI32(addr).toLong() and 0xFFFF_FFFFL

    // ---------------------------------------------------------------- Core Wasm loads (explicit offset)

    fun loadI32(addr: Int, offset: Int): Int =
        readI32LE(data, checkBoundsOffset(addr, offset, 4, byteLength))

    fun loadI64(addr: Int, offset: Int): Long =
        readI64LE(data, checkBoundsOffset(addr, offset, 8, byteLength))

    fun loadF32(addr: Int, offset: Int): Float =
        java.lang.Float.intBitsToFloat(loadI32(addr, offset))

    fun loadF64(addr: Int, offset: Int): Double =
        java.lang.Double.longBitsToDouble(loadI64(addr, offset))

    fun loadI32_8s(addr: Int, offset: Int): Int =
        data[checkBoundsOffset(addr, offset, 1, byteLength)].toInt()

    fun loadI32_8u(addr: Int, offset: Int): Int =
        data[checkBoundsOffset(addr, offset, 1, byteLength)].toInt() and 0xFF

    fun loadI32_16s(addr: Int, offset: Int): Int =
        readI16S(data, checkBoundsOffset(addr, offset, 2, byteLength))

    fun loadI32_16u(addr: Int, offset: Int): Int =
        readI16U(data, checkBoundsOffset(addr, offset, 2, byteLength))

    fun loadI64_8s(addr: Int, offset: Int): Long =
        data[checkBoundsOffset(addr, offset, 1, byteLength)].toLong()

    fun loadI64_8u(addr: Int, offset: Int): Long =
        data[checkBoundsOffset(addr, offset, 1, byteLength)].toLong() and 0xFFL

    fun loadI64_16s(addr: Int, offset: Int): Long = loadI32_16s(addr, offset).toLong()

    fun loadI64_16u(addr: Int, offset: Int): Long = loadI32_16u(addr, offset).toLong()

    fun loadI64_32s(addr: Int, offset: Int): Long = loadI32(addr, offset).toLong()

    fun loadI64_32u(addr: Int, offset: Int): Long = loadI32(addr, offset).toLong() and 0xFFFF_FFFFL

    // ---------------------------------------------------------------- Core Wasm stores (offset == 0)

    fun storeI32_8(addr: Int, value: Int) {
        val ea = checkBounds0(addr, 1, byteLength)
        data[ea] = value.toByte()
    }

    fun storeI32_16(addr: Int, value: Int) {
        writeI16LE(data, checkBounds0(addr, 2, byteLength), value)
    }

    fun storeI32(addr: Int, value: Int) {
        writeI32LE(data, checkBounds0(addr, 4, byteLength), value)
    }

    fun storeI64_8(addr: Int, value: Long) {
        storeI32_8(addr, value.toInt())
    }

    fun storeI64_16(addr: Int, value: Long) {
        storeI32_16(addr, value.toInt())
    }

    fun storeI64_32(addr: Int, value: Long) {
        storeI32(addr, value.toInt())
    }

    fun storeI64(addr: Int, value: Long) {
        writeI64LE(data, checkBounds0(addr, 8, byteLength), value)
    }

    fun storeF32(addr: Int, value: Float) {
        storeI32(addr, java.lang.Float.floatToRawIntBits(value))
    }

    fun storeF64(addr: Int, value: Double) {
        storeI64(addr, java.lang.Double.doubleToRawLongBits(value))
    }

    // ---------------------------------------------------------------- Core Wasm stores (explicit offset)

    fun storeI32_8(addr: Int, offset: Int, value: Int) {
        val ea = checkBoundsOffset(addr, offset, 1, byteLength)
        data[ea] = value.toByte()
    }

    fun storeI32_16(addr: Int, offset: Int, value: Int) {
        writeI16LE(data, checkBoundsOffset(addr, offset, 2, byteLength), value)
    }

    fun storeI32(addr: Int, offset: Int, value: Int) {
        writeI32LE(data, checkBoundsOffset(addr, offset, 4, byteLength), value)
    }

    fun storeI64_8(addr: Int, offset: Int, value: Long) {
        storeI32_8(addr, offset, value.toInt())
    }

    fun storeI64_16(addr: Int, offset: Int, value: Long) {
        storeI32_16(addr, offset, value.toInt())
    }

    fun storeI64_32(addr: Int, offset: Int, value: Long) {
        storeI32(addr, offset, value.toInt())
    }

    fun storeI64(addr: Int, offset: Int, value: Long) {
        writeI64LE(data, checkBoundsOffset(addr, offset, 8, byteLength), value)
    }

    fun storeF32(addr: Int, offset: Int, value: Float) {
        storeI32(addr, offset, java.lang.Float.floatToRawIntBits(value))
    }

    fun storeF64(addr: Int, offset: Int, value: Double) {
        storeI64(addr, offset, java.lang.Double.doubleToRawLongBits(value))
    }

    // ---------------------------------------------------------------- bulk memory & initialization

    /** Wasm `memory.copy` within this memory (handles overlapping ranges). */
    fun copy(dst: Int, src: Int, len: Int) {
        val d = dst.toLong() and 0xFFFF_FFFFL
        val s = src.toLong() and 0xFFFF_FFFFL
        val n = len.toLong() and 0xFFFF_FFFFL
        val size = byteLength
        val sizeLong = size.toLong()
        if (s + n > sizeLong) trapLinearOutOfBounds(s, n, size)
        if (d + n > sizeLong) trapLinearOutOfBounds(d, n, size)
        if (n > 0L) System.arraycopy(data, s.toInt(), data, d.toInt(), n.toInt())
    }

    /** Wasm `memory.copy` between two linear memories (e.g. multi-memory adapters). */
    fun copyFrom(srcMemory: LinearMemory, dst: Int, src: Int, len: Int) {
        val d = dst.toLong() and 0xFFFF_FFFFL
        val s = src.toLong() and 0xFFFF_FFFFL
        val n = len.toLong() and 0xFFFF_FFFFL
        val srcSize = srcMemory.byteLength
        val dstSize = byteLength
        if (s + n > srcSize.toLong()) trapLinearOutOfBounds(s, n, srcSize)
        if (d + n > dstSize.toLong()) trapLinearOutOfBounds(d, n, dstSize)
        if (n > 0L) System.arraycopy(srcMemory.data, s.toInt(), data, d.toInt(), n.toInt())
    }

    /** Wasm `memory.fill`. */
    fun fill(dst: Int, value: Int, len: Int) {
        val d = dst.toLong() and 0xFFFF_FFFFL
        val n = len.toLong() and 0xFFFF_FFFFL
        val size = byteLength
        if (d + n > size.toLong()) trapLinearOutOfBounds(d, n, size)
        if (n > 0L) Arrays.fill(data, d.toInt(), (d + n).toInt(), value.toByte())
    }

    /** Wasm `memory.init`: copies [len] bytes from segment [segmentIndex] at [src] into memory at [dst]. */
    fun init(segmentIndex: Int, dst: Int, src: Int, len: Int) {
        initFrom(segmentAt(segmentIndex), dst, src, len, segmentIndex)
    }

    /** Copies [len] bytes from an external [segment] byte array at [src] into memory at [dst]. */
    fun initFrom(segment: ByteArray, dst: Int, src: Int, len: Int, segmentIndex: Int = 0) {
        val d = dst.toLong() and 0xFFFF_FFFFL
        val s = src.toLong() and 0xFFFF_FFFFL
        val n = len.toLong() and 0xFFFF_FFFFL
        if (s + n > segment.size.toLong()) {
            trap("out of bounds memory access: segment $segmentIndex [$s, ${s + n}) exceeds segment size ${segment.size}")
        }
        val size = byteLength
        if (d + n > size.toLong()) trapLinearOutOfBounds(d, n, size)
        if (n > 0L) System.arraycopy(segment, s.toInt(), data, d.toInt(), n.toInt())
    }

    /** Wasm `data.drop`: clears segment [segmentIndex] to empty bytes (idempotent). */
    fun dataDrop(segmentIndex: Int) {
        if (segmentIndex !in segments.indices) {
            trap("Invalid data segment index $segmentIndex")
        }
        segments[segmentIndex] = EMPTY_BYTES
    }

    /** Applies an active data segment at [dstOffset] during instantiation and drops it. */
    fun initActiveSegment(segmentIndex: Int, dstOffset: Int) {
        val seg = segmentAt(segmentIndex)
        initBytes(dstOffset, seg)
        segments[segmentIndex] = EMPTY_BYTES
    }

    /** Copies raw [bytes] into linear memory at unsigned 32-bit [dstOffset]. */
    fun initBytes(dstOffset: Int, bytes: ByteArray) {
        val d = dstOffset.toLong() and 0xFFFF_FFFFL
        val size = byteLength
        if (d + bytes.size.toLong() > size.toLong()) trapLinearOutOfBounds(d, bytes.size.toLong(), size)
        if (bytes.isNotEmpty()) System.arraycopy(bytes, 0, data, d.toInt(), bytes.size)
    }

    private fun segmentAt(index: Int): ByteArray {
        if (index !in segments.indices) trap("Invalid data segment index $index")
        return segments[index]
    }

    // ---------------------------------------------------------------- CanonicalMemory

    override fun readByte(addr: Int): Byte = loadI32_8s(addr).toByte()

    override fun readShort(addr: Int): Short = loadI32_16s(addr).toShort()

    override fun readInt(addr: Int): Int = loadI32(addr)

    override fun readLong(addr: Int): Long = loadI64(addr)

    override fun readBytes(addr: Int, len: Int): ByteArray {
        checkDirectRange(addr, len)
        return if (len == 0) EMPTY_BYTES else data.copyOfRange(addr, addr + len)
    }

    override fun readBytesInto(addr: Int, dst: ByteArray, dstOffset: Int, len: Int) {
        checkDirectRange(addr, len)
        if (len > 0) System.arraycopy(data, addr, dst, dstOffset, len)
    }

    override fun writeByte(addr: Int, value: Byte) {
        storeI32_8(addr, value.toInt())
    }

    override fun writeShort(addr: Int, value: Short) {
        storeI32_16(addr, value.toInt())
    }

    override fun writeInt(addr: Int, value: Int) {
        storeI32(addr, value)
    }

    override fun writeLong(addr: Int, value: Long) {
        storeI64(addr, value)
    }

    override fun writeBytes(addr: Int, src: ByteArray, srcOffset: Int, len: Int) {
        checkDirectRange(addr, len)
        if (len > 0) System.arraycopy(src, srcOffset, data, addr, len)
    }

    /**
     * Copies [len] bytes from [src] starting at [srcOffset] into [addr] without repeating the
     * linear-memory range check. Callers must have validated `[addr, addr + len)` against
     * `byteSize` beforehand (e.g. via `DirectCanonicalAbi.checkReallocResult`).
     */
    fun writeBytesVerified(addr: Int, src: ByteArray, srcOffset: Int, len: Int) {
        if (len > 0) System.arraycopy(src, srcOffset, data, addr, len)
    }

    companion object {
        const val PAGE_SIZE = 65_536
        const val MAX_PAGES = 32_767
        private val EMPTY_BYTES = ByteArray(0)
        private val EMPTY_SEGMENTS = emptyArray<ByteArray>()

        internal const val MAX_GEOMETRIC_EXTRA_PAGES = 1024

        /**
         * Computes the geometric physical page allocation target clamped to [maxPages] and capped
         * to at most [MAX_GEOMETRIC_EXTRA_PAGES] (64 MiB) extra headroom per expansion.
         */
        internal fun computeGrowthTargetPages(oldCapPages: Int, newPages: Int, maxPages: Int): Int {
            val grown = if (oldCapPages <= 0) {
                newPages.toLong()
            } else {
                minOf(oldCapPages.toLong() * 2L, oldCapPages.toLong() + MAX_GEOMETRIC_EXTRA_PAGES)
            }
            return minOf(maxOf(newPages.toLong(), grown), maxPages.toLong()).toInt()
        }

        /**
         * Reads a signed 16-bit little-endian value from [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 2)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun readI16SVerified(data: ByteArray, ea: Int): Int = readI16S(data, ea)

        /**
         * Reads an unsigned 16-bit little-endian value from [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 2)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun readI16UVerified(data: ByteArray, ea: Int): Int = readI16U(data, ea)

        /**
         * Reads a 32-bit little-endian value from [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 4)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun readI32Verified(data: ByteArray, ea: Int): Int = readI32LE(data, ea)

        /**
         * Reads a 64-bit little-endian value from [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 8)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun readI64Verified(data: ByteArray, ea: Int): Long = readI64LE(data, ea)

        /**
         * Writes a 16-bit little-endian value into [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 2)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun writeI16Verified(data: ByteArray, ea: Int, value: Int) {
            writeI16LE(data, ea, value)
        }

        /**
         * Writes a 32-bit little-endian value into [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 4)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun writeI32Verified(data: ByteArray, ea: Int, value: Int) {
            writeI32LE(data, ea, value)
        }

        /**
         * Writes a 64-bit little-endian value into [data] at [ea] without bounds checking.
         * Callers must have validated `[ea, ea + 8)` against `LinearMemory.byteSize` beforehand.
         */
        @JvmStatic
        fun writeI64Verified(data: ByteArray, ea: Int, value: Long) {
            writeI64LE(data, ea, value)
        }

        /**
         * Reads a raw binary resource from a fixed classpath [resourcePath] without reflection or
         * `ServiceLoader`.
         */
        fun loadResource(loader: ClassLoader, resourcePath: String): ByteArray {
            val normalized = resourcePath.removePrefix("/")
            val stream = loader.getResourceAsStream(normalized)
                ?: throw IllegalStateException("Missing AOT linear memory resource '$normalized'")
            return stream.use { it.readBytes() }
        }

        /**
         * Decodes packed raw data segments from [resourcePath] in `[count: i32 LE] ([len: i32 LE] [bytes])*` format.
         */
        fun loadDataSegments(loader: ClassLoader, resourcePath: String): Array<ByteArray> {
            val normalized = resourcePath.removePrefix("/")
            val stream = loader.getResourceAsStream(normalized)
                ?: throw IllegalStateException("Missing AOT data segments resource '$normalized'")
            return stream.use { decodeDataSegments(it) }
        }

        /**
         * Decodes packed raw data segments from [bytes] in `[count: i32 LE] ([len: i32 LE] [bytes])*` format.
         */
        fun decodeDataSegments(bytes: ByteArray): Array<ByteArray> =
            bytes.inputStream().use { decodeDataSegments(it) }

        /**
         * Instantiates a [LinearMemory] initialized with packed data segments at [resourcePath].
         */
        fun fromResource(
            initialPages: Int,
            maxPages: Int? = null,
            loader: ClassLoader,
            resourcePath: String,
        ): LinearMemory = LinearMemory(initialPages, maxPages, loadDataSegments(loader, resourcePath))

        private fun decodeDataSegments(input: InputStream): Array<ByteArray> {
            val count = readIntLE(input)
            require(count >= 0) { "Negative data segment count $count" }
            val segments = Array(count) { EMPTY_BYTES }
            for (i in 0 until count) {
                val len = readIntLE(input)
                require(len >= 0) { "Negative data segment length $len" }
                if (len > 0) {
                    val buf = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val read = input.read(buf, off, len - off)
                        if (read < 0) throw EOFException("Unexpected end of data segment $i ($off/$len bytes)")
                        off += read
                    }
                    segments[i] = buf
                }
            }
            return segments
        }

        private fun readIntLE(input: InputStream): Int {
            val b0 = input.read()
            val b1 = input.read()
            val b2 = input.read()
            val b3 = input.read()
            if ((b0 or b1 or b2 or b3) < 0) throw EOFException("Unexpected end of data segment header")
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }
    }
}

/**
 * Module-scoped store of passive and active data segments for `memory.init`, `data.drop`, and
 * active instantiation across single or multiple/imported memories.
 */
@InternalWasm2KtApi
class DataSegmentStore(segments: Array<ByteArray>) {
    private val store: Array<ByteArray> = segments.copyOf()

    fun init(memory: LinearMemory, segmentIndex: Int, dst: Int, src: Int, len: Int) {
        memory.initFrom(segmentAt(segmentIndex), dst, src, len, segmentIndex)
    }

    fun initActive(memory: LinearMemory, segmentIndex: Int, dstOffset: Int) {
        val seg = segmentAt(segmentIndex)
        memory.initBytes(dstOffset, seg)
        store[segmentIndex] = EMPTY_BYTES
    }

    fun drop(segmentIndex: Int) {
        if (segmentIndex !in store.indices) {
            trap("Invalid data segment index $segmentIndex")
        }
        store[segmentIndex] = EMPTY_BYTES
    }

    private fun segmentAt(index: Int): ByteArray {
        if (index !in store.indices) trap("Invalid data segment index $index")
        return store[index]
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        val EMPTY = DataSegmentStore(emptyArray())

        @JvmStatic
        fun fromBytes(bytes: ByteArray): DataSegmentStore =
            DataSegmentStore(LinearMemory.decodeDataSegments(bytes))

        @JvmStatic
        fun load(loader: ClassLoader?, resourcePath: String): DataSegmentStore {
            val effective = loader
                ?: Thread.currentThread().contextClassLoader
                ?: LinearMemory::class.java.classLoader
            return DataSegmentStore(LinearMemory.loadDataSegments(effective, resourcePath))
        }
    }
}

internal fun trapLinearOutOfBounds(ea: Long, len: Long, size: Int): Nothing {
    trap("out of bounds memory access: [$ea, ${ea + len}) exceeds linear memory of $size bytes")
}

internal fun trapOutOfBounds0(addr: Int, width: Int, size: Int): Nothing {
    trapLinearOutOfBounds(addr.toLong() and 0xFFFF_FFFFL, width.toLong(), size)
}

internal fun trapOutOfBoundsOffset(addr: Int, offset: Int, width: Int, size: Int): Nothing {
    trapLinearOutOfBounds(
        (addr.toLong() and 0xFFFF_FFFFL) + (offset.toLong() and 0xFFFF_FFFFL),
        width.toLong(),
        size,
    )
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun checkBounds0(addr: Int, width: Int, byteLength: Int): Int {
    if (width == 1) {
        if (Integer.compareUnsigned(addr, byteLength) >= 0) {
            trapOutOfBounds0(addr, 1, byteLength)
        }
        return addr
    }
    if (addr < 0 || addr > byteLength - width) {
        trapOutOfBounds0(addr, width, byteLength)
    }
    return addr
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun checkBoundsOffset(addr: Int, offset: Int, width: Int, byteLength: Int): Int {
    if ((addr or offset) < 0) {
        trapOutOfBoundsOffset(addr, offset, width, byteLength)
    }
    val ea = addr + offset
    if (ea < 0 || ea > byteLength - width) {
        trapOutOfBoundsOffset(addr, offset, width, byteLength)
    }
    return ea
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun readI16S(b: ByteArray, ea: Int): Int =
    (b[ea].toInt() and 0xFF) or (b[ea + 1].toInt() shl 8)

@Suppress("NOTHING_TO_INLINE")
internal inline fun readI16U(b: ByteArray, ea: Int): Int =
    (b[ea].toInt() and 0xFF) or ((b[ea + 1].toInt() and 0xFF) shl 8)

@Suppress("NOTHING_TO_INLINE")
internal inline fun readI32LE(b: ByteArray, ea: Int): Int =
    (b[ea].toInt() and 0xFF) or
        ((b[ea + 1].toInt() and 0xFF) shl 8) or
        ((b[ea + 2].toInt() and 0xFF) shl 16) or
        (b[ea + 3].toInt() shl 24)

@Suppress("NOTHING_TO_INLINE")
internal inline fun readI64LE(b: ByteArray, ea: Int): Long {
    val lo = readI32LE(b, ea)
    val hi = readI32LE(b, ea + 4)
    return (lo.toLong() and 0xFFFF_FFFFL) or (hi.toLong() shl 32)
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun writeI16LE(b: ByteArray, ea: Int, value: Int) {
    b[ea] = value.toByte()
    b[ea + 1] = (value ushr 8).toByte()
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun writeI32LE(b: ByteArray, ea: Int, value: Int) {
    b[ea] = value.toByte()
    b[ea + 1] = (value ushr 8).toByte()
    b[ea + 2] = (value ushr 16).toByte()
    b[ea + 3] = (value ushr 24).toByte()
}

@Suppress("NOTHING_TO_INLINE")
internal inline fun writeI64LE(b: ByteArray, ea: Int, value: Long) {
    writeI32LE(b, ea, value.toInt())
    writeI32LE(b, ea + 4, (value ushr 32).toInt())
}
