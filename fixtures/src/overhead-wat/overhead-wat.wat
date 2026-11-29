;; Hand-written minimal Component Model fixture for Android ART AOT overhead measurement (#212).
;; Uses a resettable bump allocator (`cabi_realloc`, `cabi_post_reset`, and reset inside
;; `checksum-bytes`) so repeated benchmark calls reuse linear memory without growth or leaks.
(component
  (core module $m
    (memory (export "memory") 2)
    (global $bump (mut i32) (i32.const 0x100))

    ;; Canonical ABI realloc with alignment, 64-bit overflow/capacity checks, memory.grow, and old-size copy.
    (func (export "cabi_realloc")
      (param $old_ptr i32) (param $old_size i32) (param $align i32) (param $new_size i32) (result i32)
      (local $bump_cur i32)
      (local $aligned_in i32)
      (local $p i32)
      (local $end i32)
      (local $cap64 i64)
      (local $end64 i64)
      (local $pages64 i64)
      (local $copy_len i32)
      (local $i i32)

      (if (i32.eqz (local.get $align))
        (then (unreachable)))
      (local.set $bump_cur (global.get $bump))
      (local.set $aligned_in (i32.add (local.get $bump_cur) (i32.sub (local.get $align) (i32.const 1))))
      (if (i32.lt_u (local.get $aligned_in) (local.get $bump_cur))
        (then (unreachable)))
      (local.set $p
        (i32.and (local.get $aligned_in) (i32.sub (i32.const 0) (local.get $align))))
      (local.set $end (i32.add (local.get $p) (local.get $new_size)))
      (if (i32.lt_u (local.get $end) (local.get $p))
        (then (unreachable)))

      (local.set $cap64 (i64.shl (i64.extend_i32_u (memory.size)) (i64.const 16)))
      (local.set $end64 (i64.extend_i32_u (local.get $end)))
      (if (i64.gt_u (local.get $end64) (local.get $cap64))
        (then
          (local.set $pages64
            (i64.shr_u
              (i64.add (i64.sub (local.get $end64) (local.get $cap64)) (i64.const 65535))
              (i64.const 16)))
          (if (i64.gt_u (local.get $pages64) (i64.const 65535))
            (then (unreachable)))
          (if (i32.lt_s (memory.grow (i32.wrap_i64 (local.get $pages64))) (i32.const 0))
            (then (unreachable)))))

      (if (i32.ne (local.get $old_size) (i32.const 0))
        (then
          (local.set $copy_len
            (select (local.get $old_size) (local.get $new_size)
              (i32.lt_u (local.get $old_size) (local.get $new_size))))
          (local.set $i (i32.const 0))
          (block $done
            (loop $copy
              (br_if $done (i32.ge_u (local.get $i) (local.get $copy_len)))
              (i32.store8
                (i32.add (local.get $p) (local.get $i))
                (i32.load8_u (i32.add (local.get $old_ptr) (local.get $i))))
              (local.set $i (i32.add (local.get $i) (i32.const 1)))
              (br $copy)))))

      (global.set $bump (local.get $end))
      (local.get $p))

    (func (export "cabi_post_reset") (param i32)
      (global.set $bump (i32.const 0x100)))

    (func (export "add") (param i32 i32) (result i32)
      (i32.add (local.get 0) (local.get 1)))

    (func (export "lcg-sum") (param $seed i32) (param $n i32) (result i64)
      (local $x i32)
      (local $sum i64)
      (local $rem i32)
      (local.set $x (local.get $seed))
      (local.set $sum (i64.const 0))
      (local.set $rem (local.get $n))
      (block $done
        (loop $loop
          (br_if $done (i32.eqz (local.get $rem)))
          (local.set $x
            (i32.add
              (i32.mul (local.get $x) (i32.const 1664525))
              (i32.const 1013904223)))
          (local.set $sum
            (i64.add (local.get $sum) (i64.extend_i32_u (i32.shr_u (local.get $x) (i32.const 8)))))
          (local.set $rem (i32.sub (local.get $rem) (i32.const 1)))
          (br $loop)))
      (local.get $sum))

    (func (export "checksum-bytes") (param $ptr i32) (param $len i32) (result i32)
      (local $h i32)
      (local $p i32)
      (local $end i32)
      (local.set $h (i32.const 0x811c9dc5))
      (local.set $p (local.get $ptr))
      (local.set $end (i32.add (local.get $ptr) (local.get $len)))
      (block $done
        (loop $loop
          (br_if $done (i32.ge_u (local.get $p) (local.get $end)))
          (local.set $h
            (i32.mul
              (i32.xor (local.get $h) (i32.load8_u (local.get $p)))
              (i32.const 0x01000193)))
          (local.set $p (i32.add (local.get $p) (i32.const 1)))
          (br $loop)))
      (global.set $bump (i32.const 0x100))
      (local.get $h))

    (func (export "transform-bytes") (param $ptr i32) (param $len i32) (result i32)
      (local $p i32)
      (local $end i32)
      (local.set $p (local.get $ptr))
      (local.set $end (i32.add (local.get $ptr) (local.get $len)))
      (block $done
        (loop $loop
          (br_if $done (i32.ge_u (local.get $p) (local.get $end)))
          (i32.store8
            (local.get $p)
            (i32.xor
              (i32.add
                (i32.mul (i32.load8_u (local.get $p)) (i32.const 33))
                (i32.const 17))
              (i32.const 0x5A)))
          (local.set $p (i32.add (local.get $p) (i32.const 1)))
          (br $loop)))
      (i32.store (i32.const 0x10) (local.get $ptr))
      (i32.store (i32.const 0x14) (local.get $len))
      (i32.const 0x10))

    (func (export "uppercase-ascii") (param $ptr i32) (param $len i32) (result i32)
      (local $p i32)
      (local $end i32)
      (local $b i32)
      (local.set $p (local.get $ptr))
      (local.set $end (i32.add (local.get $ptr) (local.get $len)))
      (block $done
        (loop $loop
          (br_if $done (i32.ge_u (local.get $p) (local.get $end)))
          (local.set $b (i32.load8_u (local.get $p)))
          (if (i32.le_u (i32.sub (local.get $b) (i32.const 0x61)) (i32.const 25))
            (then
              (i32.store8 (local.get $p) (i32.sub (local.get $b) (i32.const 32)))))
          (local.set $p (i32.add (local.get $p) (i32.const 1)))
          (br $loop)))
      (i32.store (i32.const 0x10) (local.get $ptr))
      (i32.store (i32.const 0x14) (local.get $len))
      (i32.const 0x10))
  )

  (core instance $i (instantiate $m))
  (alias core export $i "memory" (core memory $mem))
  (alias core export $i "cabi_realloc" (core func $realloc))
  (alias core export $i "cabi_post_reset" (core func $post_reset))

  (func (export "add") (param "a" s32) (param "b" s32) (result s32)
    (canon lift (core func $i "add")))
  (func (export "lcg-sum") (param "seed" u32) (param "n" u32) (result u64)
    (canon lift (core func $i "lcg-sum")))
  (func (export "checksum-bytes") (param "data" (list u8)) (result u32)
    (canon lift (core func $i "checksum-bytes") (memory $mem) (realloc $realloc)))
  (func (export "transform-bytes") (param "data" (list u8)) (result (list u8))
    (canon lift (core func $i "transform-bytes") (memory $mem) (realloc $realloc) (post-return $post_reset)))
  (func (export "uppercase-ascii") (param "text" string) (result string)
    (canon lift (core func $i "uppercase-ascii") (memory $mem) (realloc $realloc) (post-return $post_reset) string-encoding=utf8))
)
