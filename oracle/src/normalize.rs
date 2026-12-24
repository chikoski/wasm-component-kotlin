//! Deterministic value normalization and canonical hashing rules (ADR-0027 Phase 1).
//!
//! See `oracle/README.md` for the full specification of:
//! - Large payload digest thresholds (bytes > 1024, list > 256, string > 1024 UTF-8 bytes)
//! - Head/tail sample sizes (bytes: 16, list: 8, string: 32 Unicode scalar values)
//! - Typed canonical key representation for `map<K, V>` and duplicate-key preservation
//! - `u64` decimal string encoding and `flags` sorted name arrays
//! - `f32`/`f64` signed-zero preservation and canonical quiet NaN bits

use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use wasmtime::component::{ResourceAny, ResourceDynamic, Type, Val};
use wasmtime::error::Context;
use wasmtime::{bail, Result, StoreContextMut};

use crate::runner::{host_resource_payload, StoreData};

pub const BYTES_DIGEST_THRESHOLD: usize = 1024;
pub const BYTES_SAMPLE_LEN: usize = 16;

pub const LIST_DIGEST_THRESHOLD: usize = 256;
pub const LIST_SAMPLE_LEN: usize = 8;

pub const STRING_DIGEST_THRESHOLD_BYTES: usize = 1024;
pub const STRING_SAMPLE_CHARS: usize = 32;

pub const CANONICAL_F32_NAN_BITS: u32 = 0x7FC0_0000;
pub const CANONICAL_F64_NAN_BITS: u64 = 0x7FF8_0000_0000_0000;

pub fn canonical_f32_bits(v: f32) -> u32 {
    if v.is_nan() {
        CANONICAL_F32_NAN_BITS
    } else {
        v.to_bits()
    }
}

pub fn canonical_f64_bits(v: f64) -> u64 {
    if v.is_nan() {
        CANONICAL_F64_NAN_BITS
    } else {
        v.to_bits()
    }
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

pub fn format_f32(v: f32) -> Value {
    let bits = canonical_f32_bits(v);
    let display = if v.is_nan() {
        "NaN".to_string()
    } else if v.is_infinite() {
        if v.is_sign_negative() {
            "-Infinity".to_string()
        } else {
            "Infinity".to_string()
        }
    } else if bits == 0x8000_0000 {
        "-0.0".to_string()
    } else if bits == 0x0000_0000 {
        "0.0".to_string()
    } else {
        format!("{}", v)
    };
    let mut obj = Map::new();
    obj.insert("$f32".to_string(), Value::String(display));
    obj.insert("bits".to_string(), Value::String(format!("0x{bits:08x}")));
    Value::Object(obj)
}

pub fn format_f64(v: f64) -> Value {
    let bits = canonical_f64_bits(v);
    let display = if v.is_nan() {
        "NaN".to_string()
    } else if v.is_infinite() {
        if v.is_sign_negative() {
            "-Infinity".to_string()
        } else {
            "Infinity".to_string()
        }
    } else if bits == 0x8000_0000_0000_0000 {
        "-0.0".to_string()
    } else if bits == 0x0000_0000_0000_0000 {
        "0.0".to_string()
    } else {
        format!("{}", v)
    };
    let mut obj = Map::new();
    obj.insert("$f64".to_string(), Value::String(display));
    obj.insert("bits".to_string(), Value::String(format!("0x{bits:016x}")));
    Value::Object(obj)
}

pub fn flag_words(count: usize) -> usize {
    count.div_ceil(32)
}

pub fn discriminant_width(count: usize) -> usize {
    if count <= 256 {
        1
    } else if count <= 65536 {
        2
    } else {
        4
    }
}

pub fn write_discriminant(w: &mut Vec<u8>, count: usize, index: usize) {
    match discriminant_width(count) {
        1 => w.push(index as u8),
        2 => w.extend_from_slice(&(index as u16).to_le_bytes()),
        _ => w.extend_from_slice(&(index as u32).to_le_bytes()),
    }
}

pub fn type_tag(ty: &Type) -> &'static str {
    match ty {
        Type::Bool => "bool",
        Type::S8 => "s8",
        Type::U8 => "u8",
        Type::S16 => "s16",
        Type::U16 => "u16",
        Type::S32 => "s32",
        Type::U32 => "u32",
        Type::S64 => "s64",
        Type::U64 => "u64",
        Type::Float32 => "f32",
        Type::Float64 => "f64",
        Type::Char => "char",
        Type::String => "string",
        Type::List(_) => "list",
        Type::Map(_) => "map",
        Type::Record(_) => "record",
        Type::Tuple(_) => "tuple",
        Type::Variant(_) => "variant",
        Type::Enum(_) => "enum",
        Type::Option(_) => "option",
        Type::Result(_) => "result",
        Type::Flags(_) => "flags",
        Type::Own(_) => "own",
        Type::Borrow(_) => "borrow",
        _ => "other",
    }
}

/// Writes canonical ADR-0015-aligned bytes for `val` (with canonical NaN bits and sorted map entries
/// by typed canonical key). Used as the SHA-256 input for large payloads and map key IDs.
pub fn write_canonical_bytes(
    w: &mut Vec<u8>,
    val: &Val,
    ty: &Type,
    store: &mut StoreContextMut<'_, StoreData>,
) -> Result<()> {
    match (val, ty) {
        (Val::Bool(b), _) => w.push(u8::from(*b)),
        (Val::S8(v), _) => w.push(*v as u8),
        (Val::U8(v), _) => w.push(*v),
        (Val::S16(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::U16(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::S32(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::U32(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::S64(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::U64(v), _) => w.extend_from_slice(&v.to_le_bytes()),
        (Val::Float32(v), _) => w.extend_from_slice(&canonical_f32_bits(*v).to_le_bytes()),
        (Val::Float64(v), _) => w.extend_from_slice(&canonical_f64_bits(*v).to_le_bytes()),
        (Val::Char(c), _) => w.extend_from_slice(&(*c as u32).to_le_bytes()),
        (Val::String(s), _) => {
            w.extend_from_slice(&(s.len() as u32).to_le_bytes());
            w.extend_from_slice(s.as_bytes());
        }
        (Val::List(items), Type::List(list_ty)) => {
            w.extend_from_slice(&(items.len() as u32).to_le_bytes());
            let elem_ty = list_ty.ty();
            for item in items {
                write_canonical_bytes(w, item, &elem_ty, store)?;
            }
        }
        (Val::Map(entries), Type::Map(map_ty)) => {
            let key_ty = map_ty.key();
            let val_ty = map_ty.value();
            let mut keyed: Vec<(String, Vec<u8>, Vec<u8>)> = Vec::with_capacity(entries.len());
            for (k, v) in entries {
                let mut kb = Vec::new();
                write_canonical_bytes(&mut kb, k, &key_ty, store)?;
                let mut vb = Vec::new();
                write_canonical_bytes(&mut vb, v, &val_ty, store)?;
                let key_id = format!("{}:{}", type_tag(&key_ty), hex::encode(&kb));
                keyed.push((key_id, kb, vb));
            }
            // Stable sort preserves relative order of duplicate keys.
            keyed.sort_by(|a, b| a.0.cmp(&b.0));
            w.extend_from_slice(&(keyed.len() as u32).to_le_bytes());
            for (_, kb, vb) in keyed {
                w.extend_from_slice(&kb);
                w.extend_from_slice(&vb);
            }
        }
        (Val::Record(fields), Type::Record(rec_ty)) => {
            for ((_, fval), field) in fields.iter().zip(rec_ty.fields()) {
                write_canonical_bytes(w, fval, &field.ty, store)?;
            }
        }
        (Val::Tuple(items), Type::Tuple(tup_ty)) => {
            for (item, elem_ty) in items.iter().zip(tup_ty.types()) {
                write_canonical_bytes(w, item, &elem_ty, store)?;
            }
        }
        (Val::Variant(name, payload), Type::Variant(var_ty)) => {
            let cases: Vec<_> = var_ty.cases().collect();
            let index = cases
                .iter()
                .position(|c| c.name == name)
                .with_context(|| format!("Unknown variant case '{name}'"))?;
            write_discriminant(w, cases.len(), index);
            if let (Some(pval), Some(pty)) = (payload, &cases[index].ty) {
                write_canonical_bytes(w, pval, pty, store)?;
            }
        }
        (Val::Enum(name), Type::Enum(enum_ty)) => {
            let names: Vec<_> = enum_ty.names().collect();
            let index = names
                .iter()
                .position(|n| n == name)
                .with_context(|| format!("Unknown enum case '{name}'"))?;
            write_discriminant(w, names.len(), index);
        }
        (Val::Option(opt), Type::Option(opt_ty)) => match opt {
            Some(inner) => {
                w.push(1);
                write_canonical_bytes(w, inner, &opt_ty.ty(), store)?;
            }
            None => w.push(0),
        },
        (Val::Result(res), Type::Result(res_ty)) => match res {
            Ok(ok) => {
                w.push(0);
                if let (Some(inner), Some(ok_ty)) = (ok, res_ty.ok()) {
                    write_canonical_bytes(w, inner, &ok_ty, store)?;
                }
            }
            Err(err) => {
                w.push(1);
                if let (Some(inner), Some(err_ty)) = (err, res_ty.err()) {
                    write_canonical_bytes(w, inner, &err_ty, store)?;
                }
            }
        },
        (Val::Flags(active), Type::Flags(flags_ty)) => {
            let names: Vec<_> = flags_ty.names().collect();
            let mut words = vec![0u32; flag_words(names.len())];
            for (i, name) in names.iter().enumerate() {
                if active.iter().any(|a| a == name) {
                    words[i / 32] |= 1 << (i % 32);
                }
            }
            match names.len() {
                0 => {}
                1..=8 => w.push(words[0] as u8),
                9..=16 => w.extend_from_slice(&(words[0] as u16).to_le_bytes()),
                _ => words.iter().for_each(|word| w.extend_from_slice(&word.to_le_bytes())),
            }
        }
        (Val::Resource(res_any), _) => {
            let h = resource_canonical_id(*res_any, store)?;
            w.extend_from_slice(&h.to_le_bytes());
        }
        _ => bail!("Type/Val mismatch in write_canonical_bytes: {val:?} vs {ty:?}"),
    }
    Ok(())
}

/// Returns the canonical integer ID for a resource coming out of the guest:
/// host resource rep, or newly allocated guest handle starting from 1.
/// Note: must only be called once per resource value during `normalize_val`.
fn resource_canonical_id(res_any: ResourceAny, store: &mut StoreContextMut<'_, StoreData>) -> Result<u32> {
    if host_resource_payload(&res_any.ty(), store).is_some() {
        Ok(ResourceDynamic::try_from_resource_any(res_any, &mut *store)?.rep())
    } else {
        let data = store.data_mut();
        let handle = data.next_handle;
        data.next_handle += 1;
        data.resources.insert(handle, res_any);
        Ok(handle as u32)
    }
}

/// Normalizes a Wasmtime `Val` (of type `ty`) into the deterministic golden JSON representation.
pub fn normalize_val(
    val: &Val,
    ty: &Type,
    store: &mut StoreContextMut<'_, StoreData>,
) -> Result<Value> {
    Ok(match (val, ty) {
        (Val::Bool(b), _) => Value::Bool(*b),
        (Val::S8(v), _) => Value::from(*v),
        (Val::U8(v), _) => Value::from(*v),
        (Val::S16(v), _) => Value::from(*v),
        (Val::U16(v), _) => Value::from(*v),
        (Val::S32(v), _) => Value::from(*v),
        (Val::U32(v), _) => Value::from(*v),
        (Val::S64(v), _) => Value::from(*v),
        // u64 is always serialized as a decimal string to prevent precision loss.
        (Val::U64(v), _) => Value::String(v.to_string()),
        (Val::Float32(v), _) => format_f32(*v),
        (Val::Float64(v), _) => format_f64(*v),
        (Val::Char(c), _) => Value::String(c.to_string()),
        (Val::String(s), _) => normalize_string(s),
        (Val::List(items), Type::List(list_ty)) => {
            let elem_ty = list_ty.ty();
            if matches!(elem_ty, Type::U8) {
                let raw: Vec<u8> = items
                    .iter()
                    .map(|it| match it {
                        Val::U8(b) => Ok(*b),
                        other => bail!("Expected u8 in byte list, got {other:?}"),
                    })
                    .collect::<Result<_>>()?;
                normalize_bytes(&raw)
            } else if items.len() > LIST_DIGEST_THRESHOLD {
                // Compute canonical bytes once before normalizing elements (important if list contains resources).
                let mut canonical = Vec::new();
                write_canonical_bytes(&mut canonical, val, ty, store)?;
                // Build head/tail from normalized elements; resources were already assigned IDs above,
                // so disallow digesting resource lists unless we snapshot IDs (not needed for fixtures).
                if contains_resource(&elem_ty) {
                    bail!("Digesting large list of resources is not supported");
                }
                let head: Vec<Value> = items
                    .iter()
                    .take(LIST_SAMPLE_LEN)
                    .map(|it| normalize_val(it, &elem_ty, store))
                    .collect::<Result<_>>()?;
                let tail: Vec<Value> = items
                    .iter()
                    .skip(items.len().saturating_sub(LIST_SAMPLE_LEN))
                    .map(|it| normalize_val(it, &elem_ty, store))
                    .collect::<Result<_>>()?;
                let mut inner = Map::new();
                inner.insert("kind".to_string(), Value::String("list".to_string()));
                inner.insert("length".to_string(), Value::from(items.len() as u64));
                inner.insert("sha256".to_string(), Value::String(sha256_hex(&canonical)));
                inner.insert("head".to_string(), Value::Array(head));
                inner.insert("tail".to_string(), Value::Array(tail));
                let mut outer = Map::new();
                outer.insert("$digest".to_string(), Value::Object(inner));
                Value::Object(outer)
            } else {
                let mut out = Vec::with_capacity(items.len());
                for it in items {
                    out.push(normalize_val(it, &elem_ty, store)?);
                }
                Value::Array(out)
            }
        }
        (Val::Map(entries), Type::Map(map_ty)) => {
            let key_ty = map_ty.key();
            let val_ty = map_ty.value();
            if contains_resource(&key_ty) {
                bail!("Resources cannot be map keys");
            }
            let mut keyed: Vec<(String, Value)> = Vec::with_capacity(entries.len());
            for (k, v) in entries {
                let mut kb = Vec::new();
                write_canonical_bytes(&mut kb, k, &key_ty, store)?;
                let key_id = format!("{}:{}", type_tag(&key_ty), hex::encode(&kb));
                let nk = normalize_val(k, &key_ty, store)?;
                let nv = normalize_val(v, &val_ty, store)?;
                let mut entry = Map::new();
                entry.insert("key_id".to_string(), Value::String(key_id.clone()));
                entry.insert("key".to_string(), nk);
                entry.insert("value".to_string(), nv);
                keyed.push((key_id, Value::Object(entry)));
            }
            // Stable sort by typed canonical key_id preserves duplicate keys in wire order.
            keyed.sort_by(|a, b| a.0.cmp(&b.0));
            let mut outer = Map::new();
            outer.insert(
                "$map".to_string(),
                Value::Array(keyed.into_iter().map(|(_, v)| v).collect()),
            );
            Value::Object(outer)
        }
        (Val::Record(fields), Type::Record(rec_ty)) => {
            let mut sorted: Vec<(String, Value)> = Vec::with_capacity(fields.len());
            for ((name, fval), field) in fields.iter().zip(rec_ty.fields()) {
                sorted.push((name.clone(), normalize_val(fval, &field.ty, store)?));
            }
            sorted.sort_by(|a, b| a.0.cmp(&b.0));
            let mut obj = Map::new();
            for (k, v) in sorted {
                obj.insert(k, v);
            }
            Value::Object(obj)
        }
        (Val::Tuple(items), Type::Tuple(tup_ty)) => {
            let mut out = Vec::with_capacity(items.len());
            for (item, elem_ty) in items.iter().zip(tup_ty.types()) {
                out.push(normalize_val(item, &elem_ty, store)?);
            }
            Value::Array(out)
        }
        (Val::Variant(name, payload), Type::Variant(var_ty)) => {
            let cases: Vec<_> = var_ty.cases().collect();
            let case = cases
                .iter()
                .find(|c| c.name == name)
                .with_context(|| format!("Unknown variant case '{name}'"))?;
            let val_json = match (payload, &case.ty) {
                (Some(pval), Some(pty)) => normalize_val(pval, pty, store)?,
                _ => Value::Null,
            };
            let mut obj = Map::new();
            obj.insert("case".to_string(), Value::String(name.clone()));
            obj.insert("value".to_string(), val_json);
            Value::Object(obj)
        }
        (Val::Enum(name), Type::Enum(_)) => Value::String(name.clone()),
        (Val::Option(opt), Type::Option(opt_ty)) => {
            let mut obj = Map::new();
            match opt {
                Some(inner) => {
                    obj.insert("option".to_string(), Value::String("some".to_string()));
                    obj.insert("value".to_string(), normalize_val(inner, &opt_ty.ty(), store)?);
                }
                None => {
                    obj.insert("option".to_string(), Value::String("none".to_string()));
                }
            }
            Value::Object(obj)
        }
        (Val::Result(res), Type::Result(res_ty)) => {
            let mut obj = Map::new();
            match res {
                Ok(ok) => {
                    obj.insert("result".to_string(), Value::String("ok".to_string()));
                    let val_json = match (ok, res_ty.ok()) {
                        (Some(inner), Some(ok_ty)) => normalize_val(inner, &ok_ty, store)?,
                        _ => Value::Null,
                    };
                    obj.insert("value".to_string(), val_json);
                }
                Err(err) => {
                    obj.insert("result".to_string(), Value::String("err".to_string()));
                    let val_json = match (err, res_ty.err()) {
                        (Some(inner), Some(err_ty)) => normalize_val(inner, &err_ty, store)?,
                        _ => Value::Null,
                    };
                    obj.insert("error".to_string(), val_json);
                }
            }
            Value::Object(obj)
        }
        (Val::Flags(active), Type::Flags(_)) => {
            let mut names = active.clone();
            names.sort();
            Value::Array(names.into_iter().map(Value::String).collect())
        }
        (Val::Resource(res_any), _) => {
            let id = resource_canonical_id(*res_any, store)?;
            Value::from(id)
        }
        _ => bail!("Type/Val mismatch in normalize_val: {val:?} vs {ty:?}"),
    })
}

pub fn normalize_bytes(raw: &[u8]) -> Value {
    if raw.len() > BYTES_DIGEST_THRESHOLD {
        let head: Vec<Value> = raw.iter().take(BYTES_SAMPLE_LEN).map(|b| Value::from(*b)).collect();
        let tail: Vec<Value> = raw
            .iter()
            .skip(raw.len().saturating_sub(BYTES_SAMPLE_LEN))
            .map(|b| Value::from(*b))
            .collect();
        let mut inner = Map::new();
        inner.insert("kind".to_string(), Value::String("bytes".to_string()));
        inner.insert("length".to_string(), Value::from(raw.len() as u64));
        inner.insert("sha256".to_string(), Value::String(sha256_hex(raw)));
        inner.insert("head".to_string(), Value::Array(head));
        inner.insert("tail".to_string(), Value::Array(tail));
        let mut outer = Map::new();
        outer.insert("$digest".to_string(), Value::Object(inner));
        Value::Object(outer)
    } else {
        Value::Array(raw.iter().map(|b| Value::from(*b)).collect())
    }
}

pub fn normalize_string(s: &str) -> Value {
    if s.len() > STRING_DIGEST_THRESHOLD_BYTES {
        let head: String = s.chars().take(STRING_SAMPLE_CHARS).collect();
        let chars: Vec<char> = s.chars().collect();
        let tail_start = chars.len().saturating_sub(STRING_SAMPLE_CHARS);
        let tail: String = chars[tail_start..].iter().collect();
        let mut inner = Map::new();
        inner.insert("kind".to_string(), Value::String("string".to_string()));
        inner.insert("byte_length".to_string(), Value::from(s.len() as u64));
        inner.insert("sha256".to_string(), Value::String(sha256_hex(s.as_bytes())));
        inner.insert("head".to_string(), Value::String(head));
        inner.insert("tail".to_string(), Value::String(tail));
        let mut outer = Map::new();
        outer.insert("$digest".to_string(), Value::Object(inner));
        Value::Object(outer)
    } else {
        Value::String(s.to_string())
    }
}

fn contains_resource(ty: &Type) -> bool {
    match ty {
        Type::Own(_) | Type::Borrow(_) => true,
        Type::List(l) => contains_resource(&l.ty()),
        Type::Map(m) => contains_resource(&m.key()) || contains_resource(&m.value()),
        Type::Option(o) => contains_resource(&o.ty()),
        Type::Result(r) => {
            r.ok().is_some_and(|t| contains_resource(&t))
                || r.err().is_some_and(|t| contains_resource(&t))
        }
        Type::Record(r) => r.fields().any(|f| contains_resource(&f.ty)),
        Type::Tuple(t) => t.types().any(|et| contains_resource(&et)),
        Type::Variant(v) => v
            .cases()
            .any(|c| c.ty.as_ref().is_some_and(contains_resource)),
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn float_normalization_distinguishes_signed_zero_and_canonicalizes_nan() {
        assert_eq!(format_f32(0.0)["bits"], "0x00000000");
        assert_eq!(format_f32(-0.0)["bits"], "0x80000000");
        assert_eq!(format_f32(f32::INFINITY)["bits"], "0x7f800000");
        assert_eq!(format_f32(f32::NEG_INFINITY)["bits"], "0xff800000");
        assert_eq!(
            format_f32(f32::from_bits(0x7fc0_1234))["bits"],
            "0x7fc00000"
        );
        assert_eq!(
            format_f32(f32::from_bits(0xffc0_9999))["bits"],
            "0x7fc00000"
        );

        assert_eq!(format_f64(0.0)["bits"], "0x0000000000000000");
        assert_eq!(format_f64(-0.0)["bits"], "0x8000000000000000");
        assert_eq!(format_f64(f64::INFINITY)["bits"], "0x7ff0000000000000");
        assert_eq!(format_f64(f64::NEG_INFINITY)["bits"], "0xfff0000000000000");
        assert_eq!(
            format_f64(f64::from_bits(0x7ff8_1234_5678_9abc))["bits"],
            "0x7ff8000000000000"
        );
        assert_eq!(
            format_f64(f64::from_bits(0xfff8_0000_0000_0001))["bits"],
            "0x7ff8000000000000"
        );
    }

    #[test]
    fn bytes_digest_triggers_above_threshold() {
        let small: Vec<u8> = (0..BYTES_DIGEST_THRESHOLD).map(|i| (i & 0xFF) as u8).collect();
        assert!(normalize_bytes(&small).is_array());

        let large: Vec<u8> = (0..=BYTES_DIGEST_THRESHOLD).map(|i| (i & 0xFF) as u8).collect();
        let norm = normalize_bytes(&large);
        let d = &norm["$digest"];
        assert_eq!(d["kind"], "bytes");
        assert_eq!(d["length"], (BYTES_DIGEST_THRESHOLD + 1) as u64);
        assert_eq!(d["head"].as_array().unwrap().len(), BYTES_SAMPLE_LEN);
        assert_eq!(d["tail"].as_array().unwrap().len(), BYTES_SAMPLE_LEN);
        assert_eq!(d["sha256"].as_str().unwrap(), sha256_hex(&large));
    }

    #[test]
    fn string_digest_preserves_scalar_boundaries() {
        let s = "é".repeat(600); // 1200 UTF-8 bytes > 1024
        let norm = normalize_string(&s);
        let d = &norm["$digest"];
        assert_eq!(d["kind"], "string");
        assert_eq!(d["byte_length"], 1200);
        assert_eq!(d["head"].as_str().unwrap().chars().count(), STRING_SAMPLE_CHARS);
        assert_eq!(d["tail"].as_str().unwrap().chars().count(), STRING_SAMPLE_CHARS);
        assert_eq!(d["sha256"].as_str().unwrap(), sha256_hex(s.as_bytes()));
    }
}
