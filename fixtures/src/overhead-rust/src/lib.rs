wit_bindgen::generate!({ path: "overhead.wit", world: "overhead" });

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

export!(Fixture);
