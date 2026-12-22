;; A component exercising `map<K, V>` exports (ADR-0026, #71):
;; - `size`: returns entry count
;; - `answer`: constant 42
;; - `echo-*`: echoes (ptr, len) back through a bump allocator
;; - `dup-keys`: returns a map with duplicate keys ("a":1, "b":2, "a":99, "c":3)
;;   to verify last-key-wins while preserving first insertion position.
(component
  (core module $m
    (memory (export "mem") 4)

    ;; Static strings for dup-keys: "a" at 64, "b" at 65, "c" at 66
    (data (i32.const 64) "abc")
    ;; Static map<string, u32> entry array at 128 (4 entries x 12 bytes each):
    ;; [0]: ptr=64, len=1, val=1   ("a" -> 1)
    ;; [1]: ptr=65, len=1, val=2   ("b" -> 2)
    ;; [2]: ptr=64, len=1, val=99  ("a" -> 99)
    ;; [3]: ptr=66, len=1, val=3   ("c" -> 3)
    (data (i32.const 128)
      "\40\00\00\00\01\00\00\00\01\00\00\00"
      "\41\00\00\00\01\00\00\00\02\00\00\00"
      "\40\00\00\00\01\00\00\00\63\00\00\00"
      "\42\00\00\00\01\00\00\00\03\00\00\00")

    (global $next (mut i32) (i32.const 65536))
    (func (export "realloc") (param $old i32) (param $os i32) (param $al i32) (param $ns i32) (result i32)
      (local $mask i32)
      (local $aligned i32)
      (local.set $mask (i32.sub (local.get $al) (i32.const 1)))
      (local.set $aligned
        (i32.and
          (i32.add (global.get $next) (local.get $mask))
          (i32.xor (local.get $mask) (i32.const -1))))
      (global.set $next (i32.add (local.get $aligned) (local.get $ns)))
      (local.get $aligned))

    (func (export "size") (param i32 i32) (result i32) (local.get 1))
    (func (export "answer") (result i32) (i32.const 42))

    (func $ret_pair (param $p i32) (param $n i32) (result i32)
      (i32.store (i32.const 0) (local.get $p))
      (i32.store (i32.const 4) (local.get $n))
      (i32.const 0))

    (func (export "echo-str-u32") (param $p i32) (param $n i32) (result i32)
      (call $ret_pair (local.get $p) (local.get $n)))
    (func (export "echo-u32-str") (param $p i32) (param $n i32) (result i32)
      (call $ret_pair (local.get $p) (local.get $n)))
    (func (export "echo-char-bool") (param $p i32) (param $n i32) (result i32)
      (call $ret_pair (local.get $p) (local.get $n)))
    (func (export "echo-opt-val") (param $p i32) (param $n i32) (result i32)
      (call $ret_pair (local.get $p) (local.get $n)))
    (func (export "echo-nested") (param $p i32) (param $n i32) (result i32)
      (call $ret_pair (local.get $p) (local.get $n)))
    (func (export "dup-keys") (result i32)
      (call $ret_pair (i32.const 128) (i32.const 4)))
  )
  (core instance $i (instantiate $m))
  (func (export "size") (param "m" (map string u32)) (result u32)
    (canon lift (core func $i "size") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "answer") (result u32)
    (canon lift (core func $i "answer")))
  (func (export "echo-str-u32") (param "m" (map string u32)) (result (map string u32))
    (canon lift (core func $i "echo-str-u32") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "echo-u32-str") (param "m" (map u32 string)) (result (map u32 string))
    (canon lift (core func $i "echo-u32-str") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "echo-char-bool") (param "m" (map char bool)) (result (map char bool))
    (canon lift (core func $i "echo-char-bool") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "echo-opt-val") (param "m" (map s16 (option string))) (result (map s16 (option string)))
    (canon lift (core func $i "echo-opt-val") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "echo-nested") (param "m" (map string (map string (list u8)))) (result (map string (map string (list u8))))
    (canon lift (core func $i "echo-nested") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
  (func (export "dup-keys") (result (map string u32))
    (canon lift (core func $i "dup-keys") (memory (core memory $i "mem")) (realloc (func $i "realloc"))))
)
