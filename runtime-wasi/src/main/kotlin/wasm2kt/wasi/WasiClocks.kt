package wasm2kt.wasi

import kotlinx.coroutines.delay
import wasm2kt.runtime.Linker
import wasm2kt.wasi.wasi.clocks.monotonic_clock.Mark
import wasm2kt.wasi.wasi.clocks.monotonic_clock.MonotonicClock
import wasm2kt.wasi.wasi.clocks.monotonic_clock.add
import wasm2kt.wasi.wasi.clocks.system_clock.Instant
import wasm2kt.wasi.wasi.clocks.system_clock.SystemClock
import wasm2kt.wasi.wasi.clocks.system_clock.add
import wasm2kt.wasi.wasi.clocks.timezone.Timezone
import wasm2kt.wasi.wasi.clocks.timezone.add
import wasm2kt.wasi.wasi.clocks.types.Duration
import java.time.Clock
import java.time.ZoneId
import java.time.Instant as JavaInstant

/** Host implementation of `wasi:clocks/monotonic-clock@0.3.0`. */
class WasiMonotonicClock(
    private val nanoTime: () -> Long = System::nanoTime,
    private val resolutionNanos: Duration = 1uL,
) : MonotonicClock {
    private val origin: Long = nanoTime()

    override fun now(): Mark = (nanoTime() - origin).coerceAtLeast(0L).toULong()

    override fun getResolution(): Duration = resolutionNanos

    override suspend fun waitUntil(`when`: Mark) {
        while (true) {
            val current = now()
            if (current >= `when`) return
            waitFor(`when` - current)
        }
    }

    override suspend fun waitFor(howLong: Duration) {
        if (howLong == 0uL) return
        val fullMillis = howLong / 1_000_000uL
        val remNanos = howLong % 1_000_000uL
        val maxMillis = Long.MAX_VALUE.toULong()
        val delayMillis = if (fullMillis >= maxMillis) {
            Long.MAX_VALUE
        } else {
            val base = fullMillis.toLong()
            if (remNanos > 0uL) base + 1L else base
        }
        delay(delayMillis)
    }
}

/** Host implementation of `wasi:clocks/system-clock@0.3.0`. */
class WasiSystemClock(
    private val clock: Clock = Clock.systemUTC(),
    private val resolutionNanos: Duration = 1_000_000uL,
) : SystemClock {
    override fun now(): Instant {
        val instant = clock.instant()
        return Instant(seconds = instant.epochSecond, nanoseconds = instant.nano.toUInt())
    }

    override fun getResolution(): Duration = resolutionNanos
}

/**
 * Host implementation of the unstable `wasi:clocks/timezone@0.3.0` interface
 * (`@unstable(feature = clocks-timezone)`).
 *
 * Not registered by default by [Wasi03] or [Linker.addWasiClocks]; opt in via
 * [Wasi03.Builder.includeUnstableTimezone], [Linker.addWasiClocks], or [Linker.addWasiTimezone].
 */
class WasiTimezone(
    private val zoneSupplier: () -> ZoneId = ZoneId::systemDefault,
) : Timezone {
    override fun ianaId(): String? {
        val id = zoneSupplier().id
        return if (isIanaIdentifier(id)) id else null
    }

    override fun utcOffset(`when`: Instant): Long? = runCatching {
        val instant = JavaInstant.ofEpochSecond(`when`.seconds, `when`.nanoseconds.toLong())
        zoneSupplier().rules.getOffset(instant).totalSeconds.toLong() * 1_000_000_000L
    }.getOrNull()

    override fun toDebugString(): String = zoneSupplier().id

    private fun isIanaIdentifier(id: String): Boolean {
        if (id.isEmpty()) return false
        if (id == "UTC" || id == "GMT") return true
        return '/' in id && !id.startsWith("+") && !id.startsWith("-")
    }
}

/**
 * Registers the stable `wasi:clocks/monotonic-clock` and `wasi:clocks/system-clock` interfaces.
 *
 * The unstable `wasi:clocks/timezone` interface is not registered by default; pass a non-null
 * [timezone] or call [Linker.addWasiTimezone] to opt in explicitly.
 */
fun Linker.addWasiClocks(
    monotonicClock: MonotonicClock = WasiMonotonicClock(),
    systemClock: SystemClock = WasiSystemClock(),
    timezone: Timezone? = null,
): Linker = apply {
    add(monotonicClock)
    add(systemClock)
    if (timezone != null) {
        add(timezone)
    }
}

/**
 * Registers the unstable `wasi:clocks/timezone` interface (`@unstable(feature = clocks-timezone)`).
 */
fun Linker.addWasiTimezone(
    timezone: Timezone = WasiTimezone(),
): Linker = apply {
    add(timezone)
}
