@file:OptIn(InternalWasm2KtApi::class)

package wasm2kt

import kotlinx.coroutines.runBlocking
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import wasm2kt.runtime.ComponentBackend
import wasm2kt.runtime.ComponentBackendFactory
import wasm2kt.runtime.WitWriter
import wasm2kt.runtime.canonical.InternalWasm2KtApi
import wasm2kt.runtime.chicory.ChicoryComponent
import wasm2kt.tooling.BuildBackend
import wasm2kt.tooling.ComponentBuild
import wasm2kt.tooling.ComponentCodegen
import wasm2kt.tooling.Decomposer
import wasm2kt.tooling.aot.AotComponentBuild
import wasm2kt.tooling.aot.AotComponentCodegen
import wasm2kt.tooling.aot.AotComponentCompiler
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * End-to-end tests for handle-bearing streams and futures across the host boundary and
 * cross-table/cross-instance passthrough on both Chicory and AOT backends (#309).
 */
class HandleBearingAsyncE2ETest {
    private val wasmToolsBin: String = System.getenv("WASM_TOOLS_BIN")
        ?: Paths.get(System.getProperty("user.home"), ".cargo", "bin", "wasm-tools").takeIf { Files.isExecutable(it) }?.toString()
        ?: "wasm-tools"

    private fun parseWat(tempDir: Path, name: String, wat: String): Path {
        val watPath = tempDir.resolve("$name.wat")
        val wasmPath = tempDir.resolve("$name.wasm")
        Files.writeString(watPath, wat)
        val process = ProcessBuilder(wasmToolsBin, "parse", watPath.toString(), "-o", wasmPath.toString())
            .redirectErrorStream(true)
            .start()
        val out = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) {
            "wasm-tools parse failed for $name:\n$out"
        }
        return wasmPath
    }

    /**
     * A real component with:
     * - imported host-defined resource `token` (method `val`, dtor via host `[resource-drop]token`)
     * - exported interface `example:handles/api@0.1.0` defining guest resource `item` (with dtor + `value` method + `dropped-count`)
     * - async exports for:
     *   - `stream<own<item>>` (produce / consume)
     *   - `future<result<own<item>, u32>>` (produce / consume)
     *   - `stream<own<token>>` (echo-tokens / drop-tokens)
     *   - `future<result<own<token>, u32>>` (echo-token-future)
     *   - `stream<stream<u8>>` (produce-nested-streams / sum-nested-streams)
     *   - `future<stream<u8>>` (produce-future-stream / sum-future-stream)
     *   - `stream<future<u32>>` (produce-stream-futures / sum-stream-futures)
     *   - `future<future<u32>>` (produce-future-future / read-future-future)
     */
    private val handleWorldWat = $$"""
        (component
          (import "example:handles/host@0.1.0" (instance $HOST
            (export "token" (type (sub resource)))
            (export "[method]token.get" (func (param "self" (borrow 0)) (result u32)))
          ))

          (component $Api
            (import "example:handles/host@0.1.0" (instance $HOST
              (export "token" (type (sub resource)))
              (export "[method]token.get" (func (param "self" (borrow 0)) (result u32)))
            ))
            (alias export $HOST "token" (type $Token))
            (alias export $HOST "[method]token.get" (func $host-token-get))

            (type $SToken (stream (own $Token)))
            (type $ResToken (result (own $Token) (error u32)))
            (type $FResToken (future $ResToken))
            (type $SU8 (stream u8))
            (type $SSU8 (stream $SU8))
            (type $FSU8 (future $SU8))
            (type $FU32 (future u32))
            (type $SFU32 (stream $FU32))
            (type $FFU32 (future $FU32))

            (core module $Mem (memory (export "mem") 1))
            (core instance $mem (instantiate $Mem))

            (core module $DtorMod
              (import "" "mem" (memory 1))
              (func (export "dtor") (param $rep i32)
                (i32.store (i32.const 0) (i32.add (i32.load (i32.const 0)) (i32.const 1)))
                (i32.store (i32.const 4) (i32.add (i32.load (i32.const 4)) (local.get $rep)))
              )
            )
            (core instance $dtor-inst (instantiate $DtorMod (with "" (instance (export "mem" (memory $mem "mem"))))))
            (type $Item (resource (rep i32) (dtor (func $dtor-inst "dtor"))))
            (export $Itemx "item" (type $Item))
            (type $SItem (stream (own $Itemx)))
            (type $ResItem (result (own $Itemx) (error u32)))
            (type $FResItem (future $ResItem))

            (core func $item-new (canon resource.new $Item))
            (core func $item-rep (canon resource.rep $Item))
            (core func $item-drop (canon resource.drop $Item))
            (core func $token-drop (canon resource.drop $Token))
            (core func $token-get (canon lower (func $host-token-get)))

            (core func $ret-u32 (canon task.return (result u32)))
            (core func $ret-sitem (canon task.return (result $SItem)))
            (core func $ret-fresitem (canon task.return (result $FResItem)))
            (core func $ret-stoken (canon task.return (result $SToken)))
            (core func $ret-frestoken (canon task.return (result $FResToken)))
            (core func $ret-ssu8 (canon task.return (result $SSU8)))
            (core func $ret-fsu8 (canon task.return (result $FSU8)))
            (core func $ret-sfu32 (canon task.return (result $SFU32)))
            (core func $ret-ffu32 (canon task.return (result $FFU32)))

            (core func $sitem-new (canon stream.new $SItem))
            (core func $sitem-read (canon stream.read $SItem (memory (core memory $mem "mem"))))
            (core func $sitem-write (canon stream.write $SItem (memory (core memory $mem "mem"))))
            (core func $sitem-drop-r (canon stream.drop-readable $SItem))
            (core func $sitem-drop-w (canon stream.drop-writable $SItem))

            (core func $fresitem-new (canon future.new $FResItem))
            (core func $fresitem-read (canon future.read $FResItem (memory (core memory $mem "mem"))))
            (core func $fresitem-write (canon future.write $FResItem (memory (core memory $mem "mem"))))
            (core func $fresitem-drop-r (canon future.drop-readable $FResItem))
            (core func $fresitem-drop-w (canon future.drop-writable $FResItem))

            (core func $stoken-new (canon stream.new $SToken))
            (core func $stoken-read (canon stream.read $SToken (memory (core memory $mem "mem"))))
            (core func $stoken-write (canon stream.write $SToken (memory (core memory $mem "mem"))))
            (core func $stoken-drop-r (canon stream.drop-readable $SToken))
            (core func $stoken-drop-w (canon stream.drop-writable $SToken))

            (core func $frestoken-new (canon future.new $FResToken))
            (core func $frestoken-read (canon future.read $FResToken (memory (core memory $mem "mem"))))
            (core func $frestoken-write (canon future.write $FResToken (memory (core memory $mem "mem"))))
            (core func $frestoken-drop-r (canon future.drop-readable $FResToken))
            (core func $frestoken-drop-w (canon future.drop-writable $FResToken))

            (core func $su8-new (canon stream.new $SU8))
            (core func $su8-read (canon stream.read $SU8 (memory (core memory $mem "mem"))))
            (core func $su8-write (canon stream.write $SU8 (memory (core memory $mem "mem"))))
            (core func $su8-drop-r (canon stream.drop-readable $SU8))
            (core func $su8-drop-w (canon stream.drop-writable $SU8))

            (core func $ssu8-new (canon stream.new $SSU8))
            (core func $ssu8-read (canon stream.read $SSU8 (memory (core memory $mem "mem"))))
            (core func $ssu8-write (canon stream.write $SSU8 (memory (core memory $mem "mem"))))
            (core func $ssu8-drop-r (canon stream.drop-readable $SSU8))
            (core func $ssu8-drop-w (canon stream.drop-writable $SSU8))

            (core func $fsu8-new (canon future.new $FSU8))
            (core func $fsu8-read (canon future.read $FSU8 (memory (core memory $mem "mem"))))
            (core func $fsu8-write (canon future.write $FSU8 (memory (core memory $mem "mem"))))
            (core func $fsu8-drop-r (canon future.drop-readable $FSU8))
            (core func $fsu8-drop-w (canon future.drop-writable $FSU8))

            (core func $fu32-new (canon future.new $FU32))
            (core func $fu32-read (canon future.read $FU32 (memory (core memory $mem "mem"))))
            (core func $fu32-write (canon future.write $FU32 (memory (core memory $mem "mem"))))
            (core func $fu32-drop-r (canon future.drop-readable $FU32))
            (core func $fu32-drop-w (canon future.drop-writable $FU32))

            (core func $sfu32-new (canon stream.new $SFU32))
            (core func $sfu32-read (canon stream.read $SFU32 (memory (core memory $mem "mem"))))
            (core func $sfu32-write (canon stream.write $SFU32 (memory (core memory $mem "mem"))))
            (core func $sfu32-drop-r (canon stream.drop-readable $SFU32))
            (core func $sfu32-drop-w (canon stream.drop-writable $SFU32))

            (core func $ffu32-new (canon future.new $FFU32))
            (core func $ffu32-read (canon future.read $FFU32 (memory (core memory $mem "mem"))))
            (core func $ffu32-write (canon future.write $FFU32 (memory (core memory $mem "mem"))))
            (core func $ffu32-drop-r (canon future.drop-readable $FFU32))
            (core func $ffu32-drop-w (canon future.drop-writable $FFU32))

            (core module $M
              (import "" "mem" (memory 1))
              (import "" "item.new" (func $item-new (param i32) (result i32)))
              (import "" "item.rep" (func $item-rep (param i32) (result i32)))
              (import "" "item.drop" (func $item-drop (param i32)))
              (import "" "token.drop" (func $token-drop (param i32)))
              (import "" "token.get" (func $token-get (param i32) (result i32)))
              (import "" "ret.u32" (func $ret-u32 (param i32)))
              (import "" "ret.sitem" (func $ret-sitem (param i32)))
              (import "" "ret.fresitem" (func $ret-fresitem (param i32)))
              (import "" "ret.stoken" (func $ret-stoken (param i32)))
              (import "" "ret.frestoken" (func $ret-frestoken (param i32)))
              (import "" "ret.ssu8" (func $ret-ssu8 (param i32)))
              (import "" "ret.fsu8" (func $ret-fsu8 (param i32)))
              (import "" "ret.sfu32" (func $ret-sfu32 (param i32)))
              (import "" "ret.ffu32" (func $ret-ffu32 (param i32)))

              (import "" "sitem.new" (func $sitem-new (result i64)))
              (import "" "sitem.read" (func $sitem-read (param i32 i32 i32) (result i32)))
              (import "" "sitem.write" (func $sitem-write (param i32 i32 i32) (result i32)))
              (import "" "sitem.drop-r" (func $sitem-drop-r (param i32)))
              (import "" "sitem.drop-w" (func $sitem-drop-w (param i32)))

              (import "" "fresitem.new" (func $fresitem-new (result i64)))
              (import "" "fresitem.read" (func $fresitem-read (param i32 i32) (result i32)))
              (import "" "fresitem.write" (func $fresitem-write (param i32 i32) (result i32)))
              (import "" "fresitem.drop-r" (func $fresitem-drop-r (param i32)))
              (import "" "fresitem.drop-w" (func $fresitem-drop-w (param i32)))

              (import "" "stoken.new" (func $stoken-new (result i64)))
              (import "" "stoken.read" (func $stoken-read (param i32 i32 i32) (result i32)))
              (import "" "stoken.write" (func $stoken-write (param i32 i32 i32) (result i32)))
              (import "" "stoken.drop-r" (func $stoken-drop-r (param i32)))
              (import "" "stoken.drop-w" (func $stoken-drop-w (param i32)))

              (import "" "frestoken.new" (func $frestoken-new (result i64)))
              (import "" "frestoken.read" (func $frestoken-read (param i32 i32) (result i32)))
              (import "" "frestoken.write" (func $frestoken-write (param i32 i32) (result i32)))
              (import "" "frestoken.drop-r" (func $frestoken-drop-r (param i32)))
              (import "" "frestoken.drop-w" (func $frestoken-drop-w (param i32)))

              (import "" "su8.new" (func $su8-new (result i64)))
              (import "" "su8.read" (func $su8-read (param i32 i32 i32) (result i32)))
              (import "" "su8.write" (func $su8-write (param i32 i32 i32) (result i32)))
              (import "" "su8.drop-r" (func $su8-drop-r (param i32)))
              (import "" "su8.drop-w" (func $su8-drop-w (param i32)))

              (import "" "ssu8.new" (func $ssu8-new (result i64)))
              (import "" "ssu8.read" (func $ssu8-read (param i32 i32 i32) (result i32)))
              (import "" "ssu8.write" (func $ssu8-write (param i32 i32 i32) (result i32)))
              (import "" "ssu8.drop-r" (func $ssu8-drop-r (param i32)))
              (import "" "ssu8.drop-w" (func $ssu8-drop-w (param i32)))

              (import "" "fsu8.new" (func $fsu8-new (result i64)))
              (import "" "fsu8.read" (func $fsu8-read (param i32 i32) (result i32)))
              (import "" "fsu8.write" (func $fsu8-write (param i32 i32) (result i32)))
              (import "" "fsu8.drop-r" (func $fsu8-drop-r (param i32)))
              (import "" "fsu8.drop-w" (func $fsu8-drop-w (param i32)))

              (import "" "fu32.new" (func $fu32-new (result i64)))
              (import "" "fu32.read" (func $fu32-read (param i32 i32) (result i32)))
              (import "" "fu32.write" (func $fu32-write (param i32 i32) (result i32)))
              (import "" "fu32.drop-r" (func $fu32-drop-r (param i32)))
              (import "" "fu32.drop-w" (func $fu32-drop-w (param i32)))

              (import "" "sfu32.new" (func $sfu32-new (result i64)))
              (import "" "sfu32.read" (func $sfu32-read (param i32 i32 i32) (result i32)))
              (import "" "sfu32.write" (func $sfu32-write (param i32 i32 i32) (result i32)))
              (import "" "sfu32.drop-r" (func $sfu32-drop-r (param i32)))
              (import "" "sfu32.drop-w" (func $sfu32-drop-w (param i32)))

              (import "" "ffu32.new" (func $ffu32-new (result i64)))
              (import "" "ffu32.read" (func $ffu32-read (param i32 i32) (result i32)))
              (import "" "ffu32.write" (func $ffu32-write (param i32 i32) (result i32)))
              (import "" "ffu32.drop-r" (func $ffu32-drop-r (param i32)))
              (import "" "ffu32.drop-w" (func $ffu32-drop-w (param i32)))

              (func (export "item-ctor") (param $v i32) (result i32) (call $item-new (local.get $v)))
              (func (export "item-value") (param $rep i32) (result i32) (local.get $rep))
              (func (export "dropped-count") (result i32) (i32.load (i32.const 0)))
              (func (export "dropped-sum") (result i32) (i32.load (i32.const 4)))

              (func (export "produce-items") (param $n i32)
                (local $ends i64) (local $w i32) (local $i i32) (local $h i32)
                (local.set $ends (call $sitem-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $ends) (i64.const 32))))
                (call $ret-sitem (i32.wrap_i64 (local.get $ends)))
                (loop $lp
                  (if (i32.lt_u (local.get $i) (local.get $n)) (then
                    (local.set $i (i32.add (local.get $i) (i32.const 1)))
                    (local.set $h (call $item-new (i32.mul (local.get $i) (i32.const 10))))
                    (i32.store (i32.const 128) (local.get $h))
                    (drop (call $sitem-write (local.get $w) (i32.const 128) (i32.const 1)))
                    (br $lp)
                  ))
                )
                (call $sitem-drop-w (local.get $w))
              )

              (func (export "consume-items") (param $s i32)
                (local $ret i32) (local $sum i32) (local $h i32)
                (loop $lp
                  (local.set $ret (call $sitem-read (local.get $s) (i32.const 144) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $h (i32.load (i32.const 144)))
                    (local.set $sum (i32.add (local.get $sum) (call $item-rep (local.get $h))))
                    (call $item-drop (local.get $h))
                  ))
                  (br_if $lp (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $sitem-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )

              (func (export "produce-item-future") (param $v i32)
                (local $ends i64) (local $w i32)
                (local.set $ends (call $fresitem-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $ends) (i64.const 32))))
                (call $ret-fresitem (i32.wrap_i64 (local.get $ends)))
                (if (local.get $v)
                  (then
                    (i32.store8 (i32.const 160) (i32.const 0))
                    (i32.store (i32.const 164) (call $item-new (local.get $v)))
                  )
                  (else
                    (i32.store8 (i32.const 160) (i32.const 1))
                    (i32.store (i32.const 164) (i32.const 404))
                  )
                )
                (drop (call $fresitem-write (local.get $w) (i32.const 160)))
                (call $fresitem-drop-w (local.get $w))
              )

              (func (export "consume-item-future") (param $f i32)
                (local $h i32) (local $out i32)
                (drop (call $fresitem-read (local.get $f) (i32.const 176)))
                (call $fresitem-drop-r (local.get $f))
                (if (i32.eqz (i32.load8_u (i32.const 176)))
                  (then
                    (local.set $h (i32.load (i32.const 180)))
                    (local.set $out (call $item-rep (local.get $h)))
                    (call $item-drop (local.get $h))
                  )
                  (else
                    (local.set $out (i32.add (i32.const 1000) (i32.load (i32.const 180))))
                  )
                )
                (call $ret-u32 (local.get $out))
              )

              (func (export "echo-tokens") (param $s i32)
                (local $ends i64) (local $w i32) (local $ret i32) (local $h i32)
                (local.set $ends (call $stoken-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $ends) (i64.const 32))))
                (call $ret-stoken (i32.wrap_i64 (local.get $ends)))
                (loop $lp
                  (local.set $ret (call $stoken-read (local.get $s) (i32.const 192) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $h (i32.load (i32.const 192)))
                    (drop (call $token-get (local.get $h)))
                    (i32.store (i32.const 196) (local.get $h))
                    (drop (call $stoken-write (local.get $w) (i32.const 196) (i32.const 1)))
                  ))
                  (br_if $lp (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $stoken-drop-r (local.get $s))
                (call $stoken-drop-w (local.get $w))
              )

              (func (export "sum-and-drop-tokens") (param $s i32)
                (local $ret i32) (local $sum i32) (local $h i32)
                (loop $lp
                  (local.set $ret (call $stoken-read (local.get $s) (i32.const 208) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $h (i32.load (i32.const 208)))
                    (local.set $sum (i32.add (local.get $sum) (call $token-get (local.get $h))))
                    (call $token-drop (local.get $h))
                  ))
                  (br_if $lp (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $stoken-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )

              (func (export "echo-token-future") (param $f i32)
                (local $ends i64) (local $w i32) (local $h i32)
                (local.set $ends (call $frestoken-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $ends) (i64.const 32))))
                (call $ret-frestoken (i32.wrap_i64 (local.get $ends)))
                (drop (call $frestoken-read (local.get $f) (i32.const 224)))
                (call $frestoken-drop-r (local.get $f))
                (if (i32.eqz (i32.load8_u (i32.const 224)))
                  (then
                    (local.set $h (i32.load (i32.const 228)))
                    (drop (call $token-get (local.get $h)))
                  )
                )
                (drop (call $frestoken-write (local.get $w) (i32.const 224)))
                (call $frestoken-drop-w (local.get $w))
              )

              (func (export "produce-nested-streams")
                (local $outer i64) (local $ow i32) (local $in1 i64) (local $in2 i64)
                (local.set $outer (call $ssu8-new))
                (local.set $ow (i32.wrap_i64 (i64.shr_u (local.get $outer) (i64.const 32))))
                (call $ret-ssu8 (i32.wrap_i64 (local.get $outer)))

                (local.set $in1 (call $su8-new))
                (i32.store (i32.const 256) (i32.wrap_i64 (local.get $in1)))
                (drop (call $ssu8-write (local.get $ow) (i32.const 256) (i32.const 1)))
                (i32.store8 (i32.const 260) (i32.const 104))
                (i32.store8 (i32.const 261) (i32.const 105))
                (drop (call $su8-write (i32.wrap_i64 (i64.shr_u (local.get $in1) (i64.const 32))) (i32.const 260) (i32.const 2)))
                (call $su8-drop-w (i32.wrap_i64 (i64.shr_u (local.get $in1) (i64.const 32))))

                (local.set $in2 (call $su8-new))
                (i32.store (i32.const 256) (i32.wrap_i64 (local.get $in2)))
                (drop (call $ssu8-write (local.get $ow) (i32.const 256) (i32.const 1)))
                (i32.store8 (i32.const 260) (i32.const 111))
                (i32.store8 (i32.const 261) (i32.const 107))
                (drop (call $su8-write (i32.wrap_i64 (i64.shr_u (local.get $in2) (i64.const 32))) (i32.const 260) (i32.const 2)))
                (call $su8-drop-w (i32.wrap_i64 (i64.shr_u (local.get $in2) (i64.const 32))))

                (call $ssu8-drop-w (local.get $ow))
              )

              (func (export "sum-nested-streams") (param $s i32)
                (local $ret i32) (local $in i32) (local $iret i32) (local $k i32) (local $i i32) (local $sum i32)
                (loop $outer
                  (local.set $ret (call $ssu8-read (local.get $s) (i32.const 272) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $in (i32.load (i32.const 272)))
                    (loop $inner
                      (local.set $iret (call $su8-read (local.get $in) (i32.const 288) (i32.const 16)))
                      (local.set $k (i32.shr_u (local.get $iret) (i32.const 4)))
                      (local.set $i (i32.const 0))
                      (block $done
                        (loop $add
                          (br_if $done (i32.ge_u (local.get $i) (local.get $k)))
                          (local.set $sum (i32.add (local.get $sum) (i32.load8_u (i32.add (i32.const 288) (local.get $i)))))
                          (local.set $i (i32.add (local.get $i) (i32.const 1)))
                          (br $add)
                        )
                      )
                      (br_if $inner (i32.eqz (i32.and (local.get $iret) (i32.const 0xf))))
                    )
                    (call $su8-drop-r (local.get $in))
                  ))
                  (br_if $outer (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $ssu8-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )

              (func (export "produce-future-stream")
                (local $f i64) (local $fw i32) (local $s i64) (local $sw i32)
                (local.set $f (call $fsu8-new))
                (local.set $fw (i32.wrap_i64 (i64.shr_u (local.get $f) (i64.const 32))))
                (call $ret-fsu8 (i32.wrap_i64 (local.get $f)))
                (local.set $s (call $su8-new))
                (local.set $sw (i32.wrap_i64 (i64.shr_u (local.get $s) (i64.const 32))))
                (i32.store (i32.const 320) (i32.wrap_i64 (local.get $s)))
                (drop (call $fsu8-write (local.get $fw) (i32.const 320)))
                (call $fsu8-drop-w (local.get $fw))
                (i32.store8 (i32.const 324) (i32.const 103))
                (i32.store8 (i32.const 325) (i32.const 111))
                (drop (call $su8-write (local.get $sw) (i32.const 324) (i32.const 2)))
                (call $su8-drop-w (local.get $sw))
              )

              (func (export "sum-future-stream") (param $f i32)
                (local $in i32) (local $iret i32) (local $k i32) (local $i i32) (local $sum i32)
                (drop (call $fsu8-read (local.get $f) (i32.const 336)))
                (call $fsu8-drop-r (local.get $f))
                (local.set $in (i32.load (i32.const 336)))
                (loop $inner
                  (local.set $iret (call $su8-read (local.get $in) (i32.const 352) (i32.const 16)))
                  (local.set $k (i32.shr_u (local.get $iret) (i32.const 4)))
                  (local.set $i (i32.const 0))
                  (block $done
                    (loop $add
                      (br_if $done (i32.ge_u (local.get $i) (local.get $k)))
                      (local.set $sum (i32.add (local.get $sum) (i32.load8_u (i32.add (i32.const 352) (local.get $i)))))
                      (local.set $i (i32.add (local.get $i) (i32.const 1)))
                      (br $add)
                    )
                  )
                  (br_if $inner (i32.eqz (i32.and (local.get $iret) (i32.const 0xf))))
                )
                (call $su8-drop-r (local.get $in))
                (call $ret-u32 (local.get $sum))
              )

              (func (export "produce-stream-futures")
                (local $s i64) (local $sw i32) (local $f1 i64) (local $f2 i64)
                (local.set $s (call $sfu32-new))
                (local.set $sw (i32.wrap_i64 (i64.shr_u (local.get $s) (i64.const 32))))
                (call $ret-sfu32 (i32.wrap_i64 (local.get $s)))

                (local.set $f1 (call $fu32-new))
                (i32.store (i32.const 384) (i32.wrap_i64 (local.get $f1)))
                (drop (call $sfu32-write (local.get $sw) (i32.const 384) (i32.const 1)))
                (i32.store (i32.const 388) (i32.const 7))
                (drop (call $fu32-write (i32.wrap_i64 (i64.shr_u (local.get $f1) (i64.const 32))) (i32.const 388)))
                (call $fu32-drop-w (i32.wrap_i64 (i64.shr_u (local.get $f1) (i64.const 32))))

                (local.set $f2 (call $fu32-new))
                (i32.store (i32.const 384) (i32.wrap_i64 (local.get $f2)))
                (drop (call $sfu32-write (local.get $sw) (i32.const 384) (i32.const 1)))
                (i32.store (i32.const 388) (i32.const 8))
                (drop (call $fu32-write (i32.wrap_i64 (i64.shr_u (local.get $f2) (i64.const 32))) (i32.const 388)))
                (call $fu32-drop-w (i32.wrap_i64 (i64.shr_u (local.get $f2) (i64.const 32))))

                (call $sfu32-drop-w (local.get $sw))
              )

              (func (export "sum-stream-futures") (param $s i32)
                (local $ret i32) (local $f i32) (local $sum i32)
                (loop $lp
                  (local.set $ret (call $sfu32-read (local.get $s) (i32.const 400) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $f (i32.load (i32.const 400)))
                    (drop (call $fu32-read (local.get $f) (i32.const 404)))
                    (call $fu32-drop-r (local.get $f))
                    (local.set $sum (i32.add (local.get $sum) (i32.load (i32.const 404))))
                  ))
                  (br_if $lp (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $sfu32-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )

              (func (export "produce-future-future") (param $v i32)
                (local $o i64) (local $ow i32) (local $in i64) (local $iw i32)
                (local.set $o (call $ffu32-new))
                (local.set $ow (i32.wrap_i64 (i64.shr_u (local.get $o) (i64.const 32))))
                (call $ret-ffu32 (i32.wrap_i64 (local.get $o)))
                (local.set $in (call $fu32-new))
                (local.set $iw (i32.wrap_i64 (i64.shr_u (local.get $in) (i64.const 32))))
                (i32.store (i32.const 416) (i32.wrap_i64 (local.get $in)))
                (drop (call $ffu32-write (local.get $ow) (i32.const 416)))
                (call $ffu32-drop-w (local.get $ow))
                (i32.store (i32.const 420) (i32.add (local.get $v) (i32.const 100)))
                (drop (call $fu32-write (local.get $iw) (i32.const 420)))
                (call $fu32-drop-w (local.get $iw))
              )

              (func (export "read-future-future") (param $f i32)
                (local $in i32)
                (drop (call $ffu32-read (local.get $f) (i32.const 432)))
                (call $ffu32-drop-r (local.get $f))
                (local.set $in (i32.load (i32.const 432)))
                (drop (call $fu32-read (local.get $in) (i32.const 436)))
                (call $fu32-drop-r (local.get $in))
                (call $ret-u32 (i32.load (i32.const 436)))
              )
            )

            (core instance $m (instantiate $M (with "" (instance
              (export "mem" (memory $mem "mem"))
              (export "item.new" (func $item-new))
              (export "item.rep" (func $item-rep))
              (export "item.drop" (func $item-drop))
              (export "token.drop" (func $token-drop))
              (export "token.get" (func $token-get))
              (export "ret.u32" (func $ret-u32))
              (export "ret.sitem" (func $ret-sitem))
              (export "ret.fresitem" (func $ret-fresitem))
              (export "ret.stoken" (func $ret-stoken))
              (export "ret.frestoken" (func $ret-frestoken))
              (export "ret.ssu8" (func $ret-ssu8))
              (export "ret.fsu8" (func $ret-fsu8))
              (export "ret.sfu32" (func $ret-sfu32))
              (export "ret.ffu32" (func $ret-ffu32))
              (export "sitem.new" (func $sitem-new))
              (export "sitem.read" (func $sitem-read))
              (export "sitem.write" (func $sitem-write))
              (export "sitem.drop-r" (func $sitem-drop-r))
              (export "sitem.drop-w" (func $sitem-drop-w))
              (export "fresitem.new" (func $fresitem-new))
              (export "fresitem.read" (func $fresitem-read))
              (export "fresitem.write" (func $fresitem-write))
              (export "fresitem.drop-r" (func $fresitem-drop-r))
              (export "fresitem.drop-w" (func $fresitem-drop-w))
              (export "stoken.new" (func $stoken-new))
              (export "stoken.read" (func $stoken-read))
              (export "stoken.write" (func $stoken-write))
              (export "stoken.drop-r" (func $stoken-drop-r))
              (export "stoken.drop-w" (func $stoken-drop-w))
              (export "frestoken.new" (func $frestoken-new))
              (export "frestoken.read" (func $frestoken-read))
              (export "frestoken.write" (func $frestoken-write))
              (export "frestoken.drop-r" (func $frestoken-drop-r))
              (export "frestoken.drop-w" (func $frestoken-drop-w))
              (export "su8.new" (func $su8-new))
              (export "su8.read" (func $su8-read))
              (export "su8.write" (func $su8-write))
              (export "su8.drop-r" (func $su8-drop-r))
              (export "su8.drop-w" (func $su8-drop-w))
              (export "ssu8.new" (func $ssu8-new))
              (export "ssu8.read" (func $ssu8-read))
              (export "ssu8.write" (func $ssu8-write))
              (export "ssu8.drop-r" (func $ssu8-drop-r))
              (export "ssu8.drop-w" (func $ssu8-drop-w))
              (export "fsu8.new" (func $fsu8-new))
              (export "fsu8.read" (func $fsu8-read))
              (export "fsu8.write" (func $fsu8-write))
              (export "fsu8.drop-r" (func $fsu8-drop-r))
              (export "fsu8.drop-w" (func $fsu8-drop-w))
              (export "fu32.new" (func $fu32-new))
              (export "fu32.read" (func $fu32-read))
              (export "fu32.write" (func $fu32-write))
              (export "fu32.drop-r" (func $fu32-drop-r))
              (export "fu32.drop-w" (func $fu32-drop-w))
              (export "sfu32.new" (func $sfu32-new))
              (export "sfu32.read" (func $sfu32-read))
              (export "sfu32.write" (func $sfu32-write))
              (export "sfu32.drop-r" (func $sfu32-drop-r))
              (export "sfu32.drop-w" (func $sfu32-drop-w))
              (export "ffu32.new" (func $ffu32-new))
              (export "ffu32.read" (func $ffu32-read))
              (export "ffu32.write" (func $ffu32-write))
              (export "ffu32.drop-r" (func $ffu32-drop-r))
              (export "ffu32.drop-w" (func $ffu32-drop-w))
            ))))

            (func $ctor (param "v" u32) (result (own $Itemx)) (canon lift (core func $m "item-ctor")))
            (func $val (param "self" (borrow $Itemx)) (result u32) (canon lift (core func $m "item-value")))
            (func $dropped-count (result u32) (canon lift (core func $m "dropped-count")))
            (func $dropped-sum (result u32) (canon lift (core func $m "dropped-sum")))
            (func $produce-items async (param "n" u32) (result $SItem) (canon lift (core func $m "produce-items") async))
            (func $consume-items async (param "xs" $SItem) (result u32) (canon lift (core func $m "consume-items") async))
            (func $produce-item-future async (param "v" u32) (result $FResItem) (canon lift (core func $m "produce-item-future") async))
            (func $consume-item-future async (param "f" $FResItem) (result u32) (canon lift (core func $m "consume-item-future") async))
            (func $echo-tokens async (param "xs" $SToken) (result $SToken) (canon lift (core func $m "echo-tokens") async))
            (func $sum-and-drop-tokens async (param "xs" $SToken) (result u32) (canon lift (core func $m "sum-and-drop-tokens") async))
            (func $echo-token-future async (param "f" $FResToken) (result $FResToken) (canon lift (core func $m "echo-token-future") async))
            (func $produce-nested-streams async (result $SSU8) (canon lift (core func $m "produce-nested-streams") async))
            (func $sum-nested-streams async (param "xs" $SSU8) (result u32) (canon lift (core func $m "sum-nested-streams") async))
            (func $produce-future-stream async (result $FSU8) (canon lift (core func $m "produce-future-stream") async))
            (func $sum-future-stream async (param "f" $FSU8) (result u32) (canon lift (core func $m "sum-future-stream") async))
            (func $produce-stream-futures async (result $SFU32) (canon lift (core func $m "produce-stream-futures") async))
            (func $sum-stream-futures async (param "xs" $SFU32) (result u32) (canon lift (core func $m "sum-stream-futures") async))
            (func $produce-future-future async (param "v" u32) (result $FFU32) (canon lift (core func $m "produce-future-future") async))
            (func $read-future-future async (param "f" $FFU32) (result u32) (canon lift (core func $m "read-future-future") async))

            (export "[constructor]item" (func $ctor))
            (export "[method]item.value" (func $val))
            (export "dropped-count" (func $dropped-count))
            (export "dropped-sum" (func $dropped-sum))
            (export "produce-items" (func $produce-items))
            (export "consume-items" (func $consume-items))
            (export "produce-item-future" (func $produce-item-future))
            (export "consume-item-future" (func $consume-item-future))
            (export "echo-tokens" (func $echo-tokens))
            (export "sum-and-drop-tokens" (func $sum-and-drop-tokens))
            (export "echo-token-future" (func $echo-token-future))
            (export "produce-nested-streams" (func $produce-nested-streams))
            (export "sum-nested-streams" (func $sum-nested-streams))
            (export "produce-future-stream" (func $produce-future-stream))
            (export "sum-future-stream" (func $sum-future-stream))
            (export "produce-stream-futures" (func $produce-stream-futures))
            (export "sum-stream-futures" (func $sum-stream-futures))
            (export "produce-future-future" (func $produce-future-future))
            (export "read-future-future" (func $read-future-future))
          )

          (instance $api-inst (instantiate $Api (with "example:handles/host@0.1.0" (instance $HOST))))
          (export "example:handles/api@0.1.0" (instance $api-inst))
        )
    """.trimIndent()

    /**
     * Composed multi-instance component where child A and child B have SEPARATE resource, stream,
     * future, and error-context tables:
     * - A produces `stream<own<r>>`, `stream<stream<u8>>`, `stream<error-context>`, `future<error-context>`
     * - B consumes them across distinct table indices & component instances!
     */
    private val crossInstanceWat = $$"""
        (component
          (component $A
            (type $R (resource (rep i32)))
            (type $SR (stream (own $R)))
            (type $SU8 (stream u8))
            (type $SSU8 (stream $SU8))
            (type $SEC (stream error-context))
            (type $FEC (future error-context))

            (core module $Mem (memory (export "mem") 1))
            (core instance $mem (instantiate $Mem))

            (core func $r-new (canon resource.new $R))
            (core func $ret-sr (canon task.return (result $SR)))
            (core func $ret-ssu8 (canon task.return (result $SSU8)))
            (core func $ret-sec (canon task.return (result $SEC)))
            (core func $ret-fec (canon task.return (result $FEC)))
            (core func $sr-new (canon stream.new $SR))
            (core func $sr-write (canon stream.write $SR (memory (core memory $mem "mem"))))
            (core func $sr-drop-w (canon stream.drop-writable $SR))
            (core func $su8-new (canon stream.new $SU8))
            (core func $su8-write (canon stream.write $SU8 (memory (core memory $mem "mem"))))
            (core func $su8-drop-w (canon stream.drop-writable $SU8))
            (core func $ssu8-new (canon stream.new $SSU8))
            (core func $ssu8-write (canon stream.write $SSU8 (memory (core memory $mem "mem"))))
            (core func $ssu8-drop-w (canon stream.drop-writable $SSU8))
            (core func $ec-new (canon error-context.new (memory (core memory $mem "mem"))))
            (core func $ec-drop (canon error-context.drop))
            (core func $sec-new (canon stream.new $SEC))
            (core func $sec-write (canon stream.write $SEC (memory (core memory $mem "mem"))))
            (core func $sec-drop-w (canon stream.drop-writable $SEC))
            (core func $fec-new (canon future.new $FEC))
            (core func $fec-write (canon future.write $FEC (memory (core memory $mem "mem"))))
            (core func $fec-drop-w (canon future.drop-writable $FEC))

            (core module $M
              (import "" "mem" (memory 1))
              (import "" "r.new" (func $r-new (param i32) (result i32)))
              (import "" "ret.sr" (func $ret-sr (param i32)))
              (import "" "ret.ssu8" (func $ret-ssu8 (param i32)))
              (import "" "ret.sec" (func $ret-sec (param i32)))
              (import "" "ret.fec" (func $ret-fec (param i32)))
              (import "" "sr.new" (func $sr-new (result i64)))
              (import "" "sr.write" (func $sr-write (param i32 i32 i32) (result i32)))
              (import "" "sr.drop-w" (func $sr-drop-w (param i32)))
              (import "" "su8.new" (func $su8-new (result i64)))
              (import "" "su8.write" (func $su8-write (param i32 i32 i32) (result i32)))
              (import "" "su8.drop-w" (func $su8-drop-w (param i32)))
              (import "" "ssu8.new" (func $ssu8-new (result i64)))
              (import "" "ssu8.write" (func $ssu8-write (param i32 i32 i32) (result i32)))
              (import "" "ssu8.drop-w" (func $ssu8-drop-w (param i32)))
              (import "" "ec.new" (func $ec-new (param i32 i32) (result i32)))
              (import "" "ec.drop" (func $ec-drop (param i32)))
              (import "" "sec.new" (func $sec-new (result i64)))
              (import "" "sec.write" (func $sec-write (param i32 i32 i32) (result i32)))
              (import "" "sec.drop-w" (func $sec-drop-w (param i32)))
              (import "" "fec.new" (func $fec-new (result i64)))
              (import "" "fec.write" (func $fec-write (param i32 i32) (result i32)))
              (import "" "fec.drop-w" (func $fec-drop-w (param i32)))
              (data (i32.const 16) "err-stream")
              (data (i32.const 32) "err-future")

              (func (export "make-sr")
                (local $e i64) (local $w i32)
                (local.set $e (call $sr-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $e) (i64.const 32))))
                (call $ret-sr (i32.wrap_i64 (local.get $e)))
                (i32.store (i32.const 64) (call $r-new (i32.const 30)))
                (i32.store (i32.const 68) (call $r-new (i32.const 12)))
                (drop (call $sr-write (local.get $w) (i32.const 64) (i32.const 2)))
                (call $sr-drop-w (local.get $w))
              )
              (func (export "make-ssu8")
                (local $o i64) (local $ow i32) (local $in i64) (local $iw i32)
                (local.set $o (call $ssu8-new))
                (local.set $ow (i32.wrap_i64 (i64.shr_u (local.get $o) (i64.const 32))))
                (call $ret-ssu8 (i32.wrap_i64 (local.get $o)))
                (local.set $in (call $su8-new))
                (local.set $iw (i32.wrap_i64 (i64.shr_u (local.get $in) (i64.const 32))))
                (i32.store (i32.const 80) (i32.wrap_i64 (local.get $in)))
                (drop (call $ssu8-write (local.get $ow) (i32.const 80) (i32.const 1)))
                (i32.store8 (i32.const 84) (i32.const 10))
                (i32.store8 (i32.const 85) (i32.const 20))
                (i32.store8 (i32.const 86) (i32.const 30))
                (drop (call $su8-write (local.get $iw) (i32.const 84) (i32.const 3)))
                (call $su8-drop-w (local.get $iw))
                (call $ssu8-drop-w (local.get $ow))
              )
              (func (export "make-sec")
                (local $e i64) (local $w i32) (local $ec i32)
                (local.set $e (call $sec-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $e) (i64.const 32))))
                (call $ret-sec (i32.wrap_i64 (local.get $e)))
                (local.set $ec (call $ec-new (i32.const 16) (i32.const 10)))
                (i32.store (i32.const 96) (local.get $ec))
                (drop (call $sec-write (local.get $w) (i32.const 96) (i32.const 1)))
                (call $ec-drop (local.get $ec))
                (call $sec-drop-w (local.get $w))
              )
              (func (export "make-fec")
                (local $e i64) (local $w i32) (local $ec i32)
                (local.set $e (call $fec-new))
                (local.set $w (i32.wrap_i64 (i64.shr_u (local.get $e) (i64.const 32))))
                (call $ret-fec (i32.wrap_i64 (local.get $e)))
                (local.set $ec (call $ec-new (i32.const 32) (i32.const 10)))
                (i32.store (i32.const 112) (local.get $ec))
                (drop (call $fec-write (local.get $w) (i32.const 112)))
                (call $ec-drop (local.get $ec))
                (call $fec-drop-w (local.get $w))
              )
            )

            (core instance $m (instantiate $M (with "" (instance
              (export "mem" (memory $mem "mem"))
              (export "r.new" (func $r-new))
              (export "ret.sr" (func $ret-sr))
              (export "ret.ssu8" (func $ret-ssu8))
              (export "ret.sec" (func $ret-sec))
              (export "ret.fec" (func $ret-fec))
              (export "sr.new" (func $sr-new))
              (export "sr.write" (func $sr-write))
              (export "sr.drop-w" (func $sr-drop-w))
              (export "su8.new" (func $su8-new))
              (export "su8.write" (func $su8-write))
              (export "su8.drop-w" (func $su8-drop-w))
              (export "ssu8.new" (func $ssu8-new))
              (export "ssu8.write" (func $ssu8-write))
              (export "ssu8.drop-w" (func $ssu8-drop-w))
              (export "ec.new" (func $ec-new))
              (export "ec.drop" (func $ec-drop))
              (export "sec.new" (func $sec-new))
              (export "sec.write" (func $sec-write))
              (export "sec.drop-w" (func $sec-drop-w))
              (export "fec.new" (func $fec-new))
              (export "fec.write" (func $fec-write))
              (export "fec.drop-w" (func $fec-drop-w))
            ))))

            (core module $RepMod (func (export "id") (param i32) (result i32) (local.get 0)))
            (core instance $rep-i (instantiate $RepMod))
            (alias core export $rep-i "id" (core func $r-rep))
            (export $Rx "r" (type $R))
            (type $SRx (stream (own $Rx)))
            (func $f-sr async (result $SRx) (canon lift (core func $m "make-sr") async))
            (func $f-ssu8 async (result $SSU8) (canon lift (core func $m "make-ssu8") async))
            (func $f-sec async (result $SEC) (canon lift (core func $m "make-sec") async))
            (func $f-fec async (result $FEC) (canon lift (core func $m "make-fec") async))
            (func $f-rep (param "self" (borrow $Rx)) (result u32) (canon lift (core func $r-rep)))
            (export "make-sr" (func $f-sr))
            (export "make-ssu8" (func $f-ssu8))
            (export "make-sec" (func $f-sec))
            (export "make-fec" (func $f-fec))
            (export "rep" (func $f-rep))
          )

          (instance $ai (instantiate $A))
          (alias export $ai "r" (type $R))

          (component $B
            (import "r" (type $R (sub resource)))
            (import "rep" (func $rep (param "self" (borrow $R)) (result u32)))
            (type $SR (stream (own $R)))
            (type $SU8 (stream u8))
            (type $SSU8 (stream $SU8))
            (type $SEC (stream error-context))
            (type $FEC (future error-context))

            (core module $Mem
              (memory (export "mem") 1)
              (global $bump (mut i32) (i32.const 1024))
              (func (export "realloc") (param i32 i32 i32 i32) (result i32)
                (local $p i32)
                (local.set $p (global.get $bump))
                (global.set $bump (i32.add (local.get $p) (local.get 3)))
                (local.get $p)
              )
            )
            (core instance $mem (instantiate $Mem))

            (core func $r-rep (canon lower (func $rep)))
            (core func $r-drop (canon resource.drop $R))
            (core func $ret-u32 (canon task.return (result u32)))
            (core func $ret-str (canon task.return (result string) (memory (core memory $mem "mem"))))
            (core func $sr-read (canon stream.read $SR (memory (core memory $mem "mem"))))
            (core func $sr-drop-r (canon stream.drop-readable $SR))
            (core func $su8-read (canon stream.read $SU8 (memory (core memory $mem "mem"))))
            (core func $su8-drop-r (canon stream.drop-readable $SU8))
            (core func $ssu8-read (canon stream.read $SSU8 (memory (core memory $mem "mem"))))
            (core func $ssu8-drop-r (canon stream.drop-readable $SSU8))
            (core func $sec-read (canon stream.read $SEC (memory (core memory $mem "mem"))))
            (core func $sec-drop-r (canon stream.drop-readable $SEC))
            (core func $fec-read (canon future.read $FEC (memory (core memory $mem "mem"))))
            (core func $fec-drop-r (canon future.drop-readable $FEC))
            (core func $ec-msg (canon error-context.debug-message (memory (core memory $mem "mem")) (realloc (core func $mem "realloc"))))
            (core func $ec-drop (canon error-context.drop))

            (core module $M
              (import "" "mem" (memory 1))
              (import "" "r.rep" (func $r-rep (param i32) (result i32)))
              (import "" "r.drop" (func $r-drop (param i32)))
              (import "" "ret.u32" (func $ret-u32 (param i32)))
              (import "" "ret.str" (func $ret-str (param i32 i32)))
              (import "" "sr.read" (func $sr-read (param i32 i32 i32) (result i32)))
              (import "" "sr.drop-r" (func $sr-drop-r (param i32)))
              (import "" "su8.read" (func $su8-read (param i32 i32 i32) (result i32)))
              (import "" "su8.drop-r" (func $su8-drop-r (param i32)))
              (import "" "ssu8.read" (func $ssu8-read (param i32 i32 i32) (result i32)))
              (import "" "ssu8.drop-r" (func $ssu8-drop-r (param i32)))
              (import "" "sec.read" (func $sec-read (param i32 i32 i32) (result i32)))
              (import "" "sec.drop-r" (func $sec-drop-r (param i32)))
              (import "" "fec.read" (func $fec-read (param i32 i32) (result i32)))
              (import "" "fec.drop-r" (func $fec-drop-r (param i32)))
              (import "" "ec.msg" (func $ec-msg (param i32 i32)))
              (import "" "ec.drop" (func $ec-drop (param i32)))

              (func (export "sum-sr") (param $s i32)
                (local $ret i32) (local $k i32) (local $i i32) (local $h i32) (local $sum i32)
                (loop $lp
                  (local.set $ret (call $sr-read (local.get $s) (i32.const 64) (i32.const 4)))
                  (local.set $k (i32.shr_u (local.get $ret) (i32.const 4)))
                  (local.set $i (i32.const 0))
                  (block $done
                    (loop $add
                      (br_if $done (i32.ge_u (local.get $i) (local.get $k)))
                      (local.set $h (i32.load (i32.add (i32.const 64) (i32.shl (local.get $i) (i32.const 2)))))
                      (local.set $sum (i32.add (local.get $sum) (call $r-rep (local.get $h))))
                      (call $r-drop (local.get $h))
                      (local.set $i (i32.add (local.get $i) (i32.const 1)))
                      (br $add)
                    )
                  )
                  (br_if $lp (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $sr-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )
              (func (export "sum-ssu8") (param $s i32)
                (local $ret i32) (local $in i32) (local $iret i32) (local $k i32) (local $i i32) (local $sum i32)
                (loop $outer
                  (local.set $ret (call $ssu8-read (local.get $s) (i32.const 128) (i32.const 1)))
                  (if (i32.gt_u (i32.shr_u (local.get $ret) (i32.const 4)) (i32.const 0)) (then
                    (local.set $in (i32.load (i32.const 128)))
                    (loop $inner
                      (local.set $iret (call $su8-read (local.get $in) (i32.const 144) (i32.const 16)))
                      (local.set $k (i32.shr_u (local.get $iret) (i32.const 4)))
                      (local.set $i (i32.const 0))
                      (block $done
                        (loop $add
                          (br_if $done (i32.ge_u (local.get $i) (local.get $k)))
                          (local.set $sum (i32.add (local.get $sum) (i32.load8_u (i32.add (i32.const 144) (local.get $i)))))
                          (local.set $i (i32.add (local.get $i) (i32.const 1)))
                          (br $add)
                        )
                      )
                      (br_if $inner (i32.eqz (i32.and (local.get $iret) (i32.const 0xf))))
                    )
                    (call $su8-drop-r (local.get $in))
                  ))
                  (br_if $outer (i32.eqz (i32.and (local.get $ret) (i32.const 0xf))))
                )
                (call $ssu8-drop-r (local.get $s))
                (call $ret-u32 (local.get $sum))
              )
              (func (export "read-sec") (param $s i32)
                (local $ec i32)
                (drop (call $sec-read (local.get $s) (i32.const 200) (i32.const 1)))
                (call $sec-drop-r (local.get $s))
                (local.set $ec (i32.load (i32.const 200)))
                (call $ec-msg (local.get $ec) (i32.const 208))
                (call $ec-drop (local.get $ec))
                (call $ret-str (i32.load (i32.const 208)) (i32.load (i32.const 212)))
              )
              (func (export "read-fec") (param $f i32)
                (local $ec i32)
                (drop (call $fec-read (local.get $f) (i32.const 224)))
                (call $fec-drop-r (local.get $f))
                (local.set $ec (i32.load (i32.const 224)))
                (call $ec-msg (local.get $ec) (i32.const 232))
                (call $ec-drop (local.get $ec))
                (call $ret-str (i32.load (i32.const 232)) (i32.load (i32.const 236)))
              )
            )

            (core instance $m (instantiate $M (with "" (instance
              (export "mem" (memory $mem "mem"))
              (export "r.rep" (func $r-rep))
              (export "r.drop" (func $r-drop))
              (export "ret.u32" (func $ret-u32))
              (export "ret.str" (func $ret-str))
              (export "sr.read" (func $sr-read))
              (export "sr.drop-r" (func $sr-drop-r))
              (export "su8.read" (func $su8-read))
              (export "su8.drop-r" (func $su8-drop-r))
              (export "ssu8.read" (func $ssu8-read))
              (export "ssu8.drop-r" (func $ssu8-drop-r))
              (export "sec.read" (func $sec-read))
              (export "sec.drop-r" (func $sec-drop-r))
              (export "fec.read" (func $fec-read))
              (export "fec.drop-r" (func $fec-drop-r))
              (export "ec.msg" (func $ec-msg))
              (export "ec.drop" (func $ec-drop))
            ))))

            (func $sum-sr async (param "s" $SR) (result u32) (canon lift (core func $m "sum-sr") async))
            (func $sum-ssu8 async (param "s" $SSU8) (result u32) (canon lift (core func $m "sum-ssu8") async))
            (func $read-sec async (param "s" $SEC) (result string) (canon lift (core func $m "read-sec") async (memory (core memory $mem "mem"))))
            (func $read-fec async (param "f" $FEC) (result string) (canon lift (core func $m "read-fec") async (memory (core memory $mem "mem"))))
            (export "sum-sr" (func $sum-sr))
            (export "sum-ssu8" (func $sum-ssu8))
            (export "read-sec" (func $read-sec))
            (export "read-fec" (func $read-fec))
          )

          (instance $bi (instantiate $B (with "r" (type $R)) (with "rep" (func $ai "rep"))))
          (export "a" (instance $ai))
          (export "b" (instance $bi))
        )
    """.trimIndent()

    private fun runGeneratedBindingsHarness(tempDir: Path, wasmPath: Path, useAot: Boolean): String {
        val pkg = if (useAot) "com.example.handles.aot" else "com.example.handles.chicory"
        val buildDir = tempDir.resolve(if (useAot) "aot-build" else "chicory-build")
        val kotlinDir: Path
        val classesDir: Path
        val resourcesDir: Path
        if (useAot) {
            val out = AotComponentBuild.run(
                component = wasmPath,
                componentName = "handle-world",
                packageName = pkg,
                workDir = buildDir,
            )
            kotlinDir = out.kotlinDir
            classesDir = out.classesDir
            resourcesDir = out.resourcesDir
        } else {
            val out = ComponentBuild.run(
                component = wasmPath,
                componentName = "handle-world",
                packageName = pkg,
                workDir = buildDir,
                backend = BuildBackend.CHICORY,
            )
            kotlinDir = out.kotlinDir
            classesDir = out.classesDir
            resourcesDir = out.resourcesDir
        }

        val harness = """
            package $pkg

            import $pkg.example.handles.host.Host
            import $pkg.example.handles.host.Token
            import $pkg.exports.example.handles.api.Item
            import $pkg.exports.example.handles.api.consumeItemFuture
            import $pkg.exports.example.handles.api.consumeItems
            import $pkg.exports.example.handles.api.droppedCount
            import $pkg.exports.example.handles.api.droppedSum
            import $pkg.exports.example.handles.api.echoTokenFuture
            import $pkg.exports.example.handles.api.echoTokens
            import $pkg.exports.example.handles.api.produceFutureFuture
            import $pkg.exports.example.handles.api.produceFutureStream
            import $pkg.exports.example.handles.api.produceItemFuture
            import $pkg.exports.example.handles.api.produceItems
            import $pkg.exports.example.handles.api.produceNestedStreams
            import $pkg.exports.example.handles.api.produceStreamFutures
            import $pkg.exports.example.handles.api.readFutureFuture
            import $pkg.exports.example.handles.api.sumAndDropTokens
            import $pkg.exports.example.handles.api.sumFutureStream
            import $pkg.exports.example.handles.api.sumNestedStreams
            import $pkg.exports.example.handles.api.sumStreamFutures
            import kotlinx.coroutines.CompletableDeferred
            import kotlinx.coroutines.flow.asFlow
            import kotlinx.coroutines.flow.flowOf
            import kotlinx.coroutines.flow.map
            import kotlinx.coroutines.flow.toList
            import kotlinx.coroutines.runBlocking
            import java.util.concurrent.atomic.AtomicInteger

            fun run(): String {
                val closedTokens = AtomicInteger()
                class MyToken(val v: UInt) : Token {
                    override fun get(): UInt = v
                    override fun close() { closedTokens.incrementAndGet() }
                }
                val hostImports = imports(
                    exampleHandlesHost = { object : Host {} },
                )
                return withSession(HandleWorldComponent, hostImports) {
                    runBlocking {
                        // 1. Guest -> Host stream<own<item>>
                        val receivedItems = produceItems(3u).toList()
                        val receivedVals = receivedItems.map { it.value() }
                        receivedItems[0].close() // dtor(10)

                        // 2. Host -> Guest stream<own<item>> (moves remaining 20, 30 back; markMoved must prevent reuse)
                        val sentSum = consumeItems(listOf(receivedItems[1], receivedItems[2]).asFlow())
                        val movedRejected = runCatching { receivedItems[1].value() }.isFailure

                        // 3. Streaming guest-returned stream<own<item>> through host Flow.map back to guest
                        val passthroughSum = consumeItems(produceItems(2u).map { it }) // 10 + 20 = 30

                        // 4. Guest -> Host and Host -> Guest future<result<own<item>, u32>>
                        val okItem = produceItemFuture(77u).await().getOrThrow()
                        val okVal = okItem.value()
                        val consumedOk = consumeItemFuture(CompletableDeferred(WitResult.Ok(okItem)))
                        val okMovedRejected = runCatching { okItem.value() }.isFailure
                        val errRes = produceItemFuture(0u).await().errorOrNull()
                        val consumedErr = consumeItemFuture(CompletableDeferred(WitResult.Err(55u)))

                        // 5. Host-defined resource: stream<own<token>> echo & drop, future<result<own<token>, u32>>
                        val t1 = MyToken(3u)
                        val t2 = MyToken(4u)
                        val echoed = echoTokens(flowOf(t1, t2)).toList()
                        val sameIdentity = (echoed[0] === t1 && echoed[1] === t2)
                        val tokenSum = sumAndDropTokens(echoed.asFlow())
                        val closedAfterDrop = closedTokens.get()

                        val t3 = MyToken(9u)
                        val echoedFutTok = echoTokenFuture(CompletableDeferred(WitResult.Ok(t3))).await().getOrThrow()
                        val futTokSame = (echoedFutTok === t3)
                        val errFutTok = echoTokenFuture(CompletableDeferred(WitResult.Err(12u))).await().errorOrNull()

                        // 6. Nested stream<stream<u8>>, future<stream<u8>>, stream<future<u32>>, future<future<u32>>
                        val nestedStrings = produceNestedStreams().map { inner ->
                            inner.toList().fold(ByteArray(0)) { acc, b -> acc + b }.decodeToString()
                        }.toList()
                        val nestedSum = sumNestedStreams(flowOf(flowOf("ab".encodeToByteArray()), flowOf("cd".encodeToByteArray())))
                        val passthroughNestedSum = sumNestedStreams(produceNestedStreams().map { inner -> inner.map { it } })

                        val futStreamStr = produceFutureStream().await().toList().fold(ByteArray(0)) { acc, b -> acc + b }.decodeToString()
                        val futStreamSum = sumFutureStream(CompletableDeferred(flowOf("xy".encodeToByteArray())))

                        val streamFutVals = produceStreamFutures().map { it.await() }.toList()
                        val streamFutSum = sumStreamFutures(flowOf(CompletableDeferred(11u), CompletableDeferred(22u)))

                        val futFutVal = produceFutureFuture(23u).await().await()
                        val outerFut = CompletableDeferred<kotlinx.coroutines.Deferred<UInt>>().apply {
                            complete(CompletableDeferred(321u))
                        }
                        val futFutRead = readFutureFuture(outerFut)

                        "rec=${'$'}receivedVals,sent=${'$'}sentSum,moved=${'$'}movedRejected,pt=${'$'}passthroughSum," +
                            "ok=${'$'}okVal/${'$'}consumedOk/${'$'}okMovedRejected,err=${'$'}errRes/${'$'}consumedErr," +
                            "dtor=${'$'}{droppedCount()}/${'$'}{droppedSum()}," +
                            "tok=${'$'}sameIdentity/${'$'}tokenSum/${'$'}closedAfterDrop/${'$'}futTokSame/${'$'}errFutTok," +
                            "ss=${'$'}nestedStrings/${'$'}nestedSum/${'$'}passthroughNestedSum," +
                            "fs=${'$'}futStreamStr/${'$'}futStreamSum,sf=${'$'}streamFutVals/${'$'}streamFutSum,ff=${'$'}futFutVal/${'$'}futFutRead"
                    }
                }
            }
        """.trimIndent()

        val harnessPath = tempDir.resolve(if (useAot) "HarnessAot.kt" else "HarnessChicory.kt")
        Files.writeString(harnessPath, harness)
        val compiledDir = tempDir.resolve(if (useAot) "compiled-aot" else "compiled-chicory")
        Files.createDirectories(compiledDir)
        val sources = generatedSources(kotlinDir) + listOf(harnessPath.toString())
        val classpath = listOf(System.getProperty("java.class.path"), classesDir.toString()).joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", classpath,
            "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "Generated bindings + harness must compile (useAot=$useAot)")
        val urls = arrayOf(compiledDir.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        return URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val clsName = if (useAot) "$pkg.HarnessAotKt" else "$pkg.HarnessChicoryKt"
            loader.loadClass(clsName).getDeclaredMethod("run").invoke(null) as String
        }
    }

    @Test
    fun `handle-bearing streams and futures work end-to-end with generated bindings on both Chicory and AOT`(@TempDir tempDir: Path) {
        val wasmPath = parseWat(tempDir, "handle-world", handleWorldWat)
        val expected =
            "rec=[10, 20, 30],sent=50,moved=true,pt=30," +
                "ok=77/77/true,err=404/1055," +
                "dtor=6/167," +
                "tok=true/7/2/true/12," +
                "ss=[hi, ok]/${"abcd".sumOf { it.code }}/${"hiok".sumOf { it.code }}," +
                "fs=go/${"xy".sumOf { it.code }},sf=[7, 8]/33,ff=123/321"

        assertEquals(expected, runGeneratedBindingsHarness(tempDir, wasmPath, useAot = false), "Chicory E2E")
        assertEquals(expected, runGeneratedBindingsHarness(tempDir, wasmPath, useAot = true), "AOT E2E")
    }

    private fun verifyCrossInstanceBackend(backend: ComponentBackend, label: String) = runBlocking {
        backend.use { c ->
            // 1. Cross-instance passthrough of stream<own<R>> (table in A -> different table in B, same resource identity)
            val sr = c.invokeSuspending(c.resolve("a#make-sr"), WitWriter().toReader()).int()
            assertEquals(42, c.invokeSuspending(c.resolve("b#sum-sr"), WitWriter().apply { int(sr) }.toReader()).int(), "$label stream<own<R>> passthrough")

            // 2. Cross-instance passthrough of stream<stream<u8>> (table in A -> different table in B, structurally equal)
            val ssu8 = c.invokeSuspending(c.resolve("a#make-ssu8"), WitWriter().toReader()).int()
            assertEquals(60, c.invokeSuspending(c.resolve("b#sum-ssu8"), WitWriter().apply { int(ssu8) }.toReader()).int(), "$label stream<stream<u8>> passthrough")

            // 3. Cross-instance passthrough of stream<error-context> and future<error-context>
            val secPt = c.invokeSuspending(c.resolve("a#make-sec"), WitWriter().toReader()).int()
            assertEquals("err-stream", c.invokeSuspending(c.resolve("b#read-sec"), WitWriter().apply { int(secPt) }.toReader()).string(), "$label stream<error-context> passthrough")
            val fecPt = c.invokeSuspending(c.resolve("a#make-fec"), WitWriter().toReader()).int()
            assertEquals("err-future", c.invokeSuspending(c.resolve("b#read-fec"), WitWriter().apply { int(fecPt) }.toReader()).string(), "$label future<error-context> passthrough")

            // 4. Host reads stream<error-context> & future<error-context> from A, then passes them via newStream/newFuture into B
            val sec = c.invokeSuspending(c.resolve("a#make-sec"), WitWriter().toReader()).int()
            val secReader = c.readStreamSuspending(sec, 4)!!
            assertEquals(1, secReader.length())
            val ecFromStream = secReader.int()
            assertNull(c.readStreamSuspending(sec, 4))
            val hostSec = c.newStream(WitWriter().apply { int(ecFromStream) }.toByteArray(), 1)
            assertEquals("err-stream", c.invokeSuspending(c.resolve("b#read-sec"), WitWriter().apply { int(hostSec) }.toReader()).string(), "$label stream<error-context> host roundtrip")

            val fec = c.invokeSuspending(c.resolve("a#make-fec"), WitWriter().toReader()).int()
            val ecFromFuture = c.readFutureSuspending(fec)!!.int()
            val hostFec = c.newFuture(WitWriter().apply { int(ecFromFuture) }.toByteArray())
            assertEquals("err-future", c.invokeSuspending(c.resolve("b#read-fec"), WitWriter().apply { int(hostFec) }.toReader()).string(), "$label future<error-context> host roundtrip")
        }
    }

    @Test
    fun `cross-instance passthrough and error-context streams and futures work on both Chicory and AOT`(@TempDir tempDir: Path) {
        val wasmPath = parseWat(tempDir, "cross-instance", crossInstanceWat)

        // 1. Chicory backend (decomposed on the fly)
        val decomposedDir = tempDir.resolve("decomposed")
        Decomposer.decompose(wasmPath, decomposedDir)
        verifyCrossInstanceBackend(ChicoryComponent.fromDirectory(decomposedDir).instantiate(null), "Chicory")

        // 2. AOT backend (compiled statically without WIT generation so raw error-context exports work directly)
        val pkg = "com.example.crossinst.aot"
        val internalPkg = "$pkg.wasm2kt"
        val classesDir = Files.createDirectories(tempDir.resolve("aot-cross/classes"))
        val resourcesDir = Files.createDirectories(tempDir.resolve("aot-cross/resources"))
        val kotlinDir = Files.createDirectories(tempDir.resolve("aot-cross/kotlin"))
        val compiledDir = Files.createDirectories(tempDir.resolve("compiled-cross"))
        val compiled = AotComponentCompiler.compile(decomposedDir, classesDir, resourcesDir, internalPkg)
        AotComponentCodegen.generateComponentOnly(kotlinDir, "cross-inst", pkg, compiled, internalPkg)
        val sources = generatedSources(kotlinDir)
        val classpath = listOf(System.getProperty("java.class.path"), classesDir.toString()).joinToString(File.pathSeparator)
        val exit = K2JVMCompiler().exec(
            System.err,
            "-Xcontext-parameters", "-jvm-target", "17", "-no-stdlib",
            "-classpath", classpath,
            "-d", compiledDir.toString(),
            *sources.toTypedArray(),
        )
        assertEquals(ExitCode.OK, exit, "AOT cross-instance component must compile")
        val urls = arrayOf(compiledDir.toUri().toURL(), classesDir.toUri().toURL(), resourcesDir.toUri().toURL())
        URLClassLoader(urls, javaClass.classLoader).use { loader ->
            val factory = loader.loadClass("$pkg.${ComponentCodegen.componentObjectName("cross-inst")}").getField("INSTANCE").get(null) as ComponentBackendFactory
            verifyCrossInstanceBackend(factory.instantiate(null), "AOT")
        }
    }
}
