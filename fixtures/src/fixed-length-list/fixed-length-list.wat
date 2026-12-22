;; A component whose export takes a `list<u32, 2>` (fixed-length list), a type the runtime
;; backends do not support yet (ADR-0026). Used as the sentinel fixture to verify that builds
;; report unsupported types up front (#39) and that only calls using them fail at run time.
(component
  (core module $m
    (func (export "take") (param i32 i32) (result i32) (local.get 0))
    (func (export "answer") (result i32) (i32.const 42)))
  (core instance $i (instantiate $m))
  (func (export "take") (param "xs" (list u32 2)) (result u32)
    (canon lift (core func $i "take")))
  (func (export "answer") (result u32) (canon lift (core func $i "answer")))
)
