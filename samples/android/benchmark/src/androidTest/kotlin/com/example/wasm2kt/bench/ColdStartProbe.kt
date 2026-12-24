package com.example.wasm2kt.bench

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import com.example.wasm2kt.bench.arithmetic_aot.ArithmeticAotComponent
import com.example.wasm2kt.bench.heavy_aot.HeavyAotComponent

/**
 * First instantiation and first call in a fresh process (class loading, verification, and core
 * instantiation). Run it alone, once per process (`am instrument -e class ...ColdStartProbe#<method>`);
 * bench.yml repeats it and reads `PHASE` lines from logcat.
 */
@RunWith(AndroidJUnit4::class)
class ColdStartProbe {
    private fun ms(start: Long) = (System.nanoTime() - start) / 1e6
    private fun phase(component: String, name: String, start: Long) = Log.i("wasm2kt-bench", "PHASE $component $name ${"%.3f".format(ms(start))}")

    @Test fun arithmeticAot() {
        val t0 = System.nanoTime()
        val s = com.example.wasm2kt.bench.arithmetic_aot.openSession(ArithmeticAotComponent); phase("arithmetic-aot", "open", t0)
        val t1 = System.nanoTime(); context(s) { com.example.wasm2kt.bench.arithmetic_aot.add(1, 2) }; phase("arithmetic-aot", "first-call", t1)
        phase("arithmetic-aot", "total", t0)
        val t2 = System.nanoTime(); context(s) { com.example.wasm2kt.bench.arithmetic_aot.add(3, 4) }; phase("arithmetic-aot", "second-call", t2)
        s.close()
        val t3 = System.nanoTime(); com.example.wasm2kt.bench.arithmetic_aot.openSession(ArithmeticAotComponent).close(); phase("arithmetic-aot", "second-open", t3)
    }

    @Test fun heavyAot() {
        val t0 = System.nanoTime()
        val s = com.example.wasm2kt.bench.heavy_aot.openSession(HeavyAotComponent); phase("heavy-aot", "open", t0)
        val t1 = System.nanoTime(); context(s) { com.example.wasm2kt.bench.heavy_aot.lcgSum(1u, 1000u) }; phase("heavy-aot", "first-call", t1)
        phase("heavy-aot", "total", t0)
        val t2 = System.nanoTime(); context(s) { com.example.wasm2kt.bench.heavy_aot.lcgSum(2u, 1000u) }; phase("heavy-aot", "second-call", t2)
        s.close()
        val t3 = System.nanoTime(); com.example.wasm2kt.bench.heavy_aot.openSession(HeavyAotComponent).close(); phase("heavy-aot", "second-open", t3)
    }
}
