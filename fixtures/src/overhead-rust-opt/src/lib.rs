#![cfg_attr(not(feature = "std"), no_std)]

extern crate alloc;

use alloc::string::String;
use alloc::vec::Vec;

#[cfg(not(feature = "std"))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    core::arch::wasm32::unreachable();
}

#[cfg(feature = "alloc-talc")]
#[global_allocator]
static ALLOCATOR: talc::cell::TalcSyncCell<talc::wasm::WasmGrowAndClaim, talc::wasm::WasmBinning> =
    talc::cell::TalcSyncCell::new_wasm(talc::wasm::WasmGrowAndClaim);

#[cfg(feature = "alloc-lol")]
#[global_allocator]
static ALLOCATOR: lol_alloc::AssumeSingleThreaded<lol_alloc::FreeListAllocator> =
    unsafe { lol_alloc::AssumeSingleThreaded::new(lol_alloc::FreeListAllocator::new()) };

#[cfg(feature = "alloc-bump")]
mod bump_alloc {
    use core::alloc::{GlobalAlloc, Layout};
    use core::cell::UnsafeCell;
    use core::ptr::null_mut;

    unsafe extern "C" {
        static __heap_base: u8;
    }

    struct BumpState {
        next: usize,
        live: usize,
    }

    pub struct ResettableBumpAlloc(UnsafeCell<BumpState>);

    // Safety: wasm32-unknown-unknown without atomics is single-threaded per component instance.
    unsafe impl Sync for ResettableBumpAlloc {}

    impl ResettableBumpAlloc {
        pub const fn new() -> Self {
            Self(UnsafeCell::new(BumpState { next: 0, live: 0 }))
        }
    }

    unsafe impl GlobalAlloc for ResettableBumpAlloc {
        unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
            let state = unsafe { &mut *self.0.get() };
            let base = (&raw const __heap_base) as usize;
            let cur = if state.next == 0 { base } else { state.next };
            let align = layout.align();
            let Some(aligned_in) = cur.checked_add(align - 1) else {
                return null_mut();
            };
            let ptr = aligned_in & !(align - 1);
            let Some(end) = ptr.checked_add(layout.size()) else {
                return null_mut();
            };
            let cap = core::arch::wasm32::memory_size(0) * 65536;
            if end > cap {
                let pages = (end - cap).div_ceil(65536);
                if core::arch::wasm32::memory_grow(0, pages) == usize::MAX {
                    return null_mut();
                }
            }
            state.next = end;
            state.live += 1;
            ptr as *mut u8
        }

        unsafe fn dealloc(&self, _ptr: *mut u8, _layout: Layout) {
            let state = unsafe { &mut *self.0.get() };
            if state.live > 0 {
                state.live -= 1;
                if state.live == 0 {
                    state.next = (&raw const __heap_base) as usize;
                }
            }
        }
    }

    #[global_allocator]
    static ALLOCATOR: ResettableBumpAlloc = ResettableBumpAlloc::new();
}

#[cfg(feature = "no-ctors-guard")]
mod bindings {
    wit_bindgen::generate!({
        path: "overhead.wit",
        world: "overhead",
        disable_run_ctors_once_workaround: true,
    });
}

#[cfg(not(feature = "no-ctors-guard"))]
mod bindings {
    wit_bindgen::generate!({
        path: "overhead.wit",
        world: "overhead",
    });
}

use bindings::Guest;

struct Fixture;

impl Guest for Fixture {
    fn add(a: i32, b: i32) -> i32 {
        a.wrapping_add(b)
    }

    fn lcg_sum(seed: u32, n: u32) -> u64 {
        let mut x = seed;
        let mut sum = 0u64;
        for _ in 0..n {
            x = x.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            sum = sum.wrapping_add((x >> 8) as u64);
        }
        sum
    }

    fn checksum_bytes(data: Vec<u8>) -> u32 {
        let mut h = 0x811c_9dc5u32;
        for &b in &data {
            h = (h ^ (b as u32)).wrapping_mul(0x0100_0193);
        }
        h
    }

    fn transform_bytes(mut data: Vec<u8>) -> Vec<u8> {
        for b in &mut data {
            *b = b.wrapping_mul(33).wrapping_add(17) ^ 0x5A;
        }
        data
    }

    fn uppercase_ascii(mut text: String) -> String {
        text.make_ascii_uppercase();
        text
    }
}

bindings::export!(Fixture with_types_in bindings);
