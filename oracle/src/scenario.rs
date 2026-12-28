//! Declarative input scenario schema for the recorded Wasmtime oracle (ADR-0027).

use wasmtime::error::Context;
use wasmtime::{bail, Result};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct ScenarioFile {
    pub schema_version: u32,
    pub fixture: String,
    #[serde(default)]
    pub description: Option<String>,
    pub sessions: Vec<SessionSpec>,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct SessionSpec {
    pub name: String,
    #[serde(default = "default_host_mock")]
    pub host_mock: HostMockSpec,
    pub steps: Vec<Step>,
}

fn default_host_mock() -> HostMockSpec {
    HostMockSpec::None
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(tag = "kind", rename_all = "kebab-case")]
pub enum HostMockSpec {
    None,
    EnvProvider,
    RecordOnly,
    Ping,
    HostResStore,
    SameNameHost,
    FailImport {
        exception_type: String,
        message: String,
    },
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(tag = "op", rename_all = "kebab-case")]
pub enum Step {
    Invoke {
        #[serde(rename = "fn")]
        func: String,
        #[serde(default)]
        args: Vec<Value>,
        #[serde(default)]
        exclude_reason: Option<String>,
    },
    DropResource {
        handle: i32,
        #[serde(default)]
        exclude_reason: Option<String>,
    },
    Resolve {
        #[serde(rename = "fn")]
        func: String,
    },
}

/// Expands declarative value generators (`{"$gen": ...}`) into plain JSON values.
pub fn expand_value(v: &Value) -> Result<Value> {
    match v {
        Value::Object(map) => {
            if let Some(gen_kind) = map.get("$gen").and_then(Value::as_str) {
                match gen_kind {
                    "byte-seq" => {
                        let len = req_usize(map, "len")?;
                        let mul = map.get("mul").and_then(Value::as_i64).unwrap_or(1);
                        let add = map.get("add").and_then(Value::as_i64).unwrap_or(0);
                        let mut out = Vec::with_capacity(len);
                        for i in 0..len {
                            let b = ((i as i64).wrapping_mul(mul).wrapping_add(add)) & 0xFF;
                            out.push(Value::from(b as u64));
                        }
                        Ok(Value::Array(out))
                    }
                    "opt-s32-seq" => {
                        let len = req_usize(map, "len")?;
                        let none_every = map.get("noneEvery").and_then(Value::as_u64).unwrap_or(3) as usize;
                        let offset = map.get("offset").and_then(Value::as_i64).unwrap_or(0);
                        if none_every == 0 {
                            bail!("opt-s32-seq noneEvery must be > 0");
                        }
                        let mut out = Vec::with_capacity(len);
                        for i in 0..len {
                            if i % none_every == 0 {
                                out.push(Value::Null);
                            } else {
                                out.push(Value::from(i as i64 + offset));
                            }
                        }
                        Ok(Value::Array(out))
                    }
                    "u32-seq" => {
                        let len = req_usize(map, "len")?;
                        let mul = map.get("mul").and_then(Value::as_u64).unwrap_or(1);
                        let add = map.get("add").and_then(Value::as_u64).unwrap_or(0);
                        let mut out = Vec::with_capacity(len);
                        for i in 0..len {
                            out.push(Value::from((i as u64).wrapping_mul(mul).wrapping_add(add)));
                        }
                        Ok(Value::Array(out))
                    }
                    "repeat-str" => {
                        let text = map
                            .get("text")
                            .and_then(Value::as_str)
                            .context("repeat-str requires string 'text'")?;
                        let count = req_usize(map, "count")?;
                        Ok(Value::String(text.repeat(count)))
                    }
                    "char" => {
                        let cp = req_u64(map, "cp")?;
                        let ch = u32::try_from(cp)
                            .ok()
                            .and_then(char::from_u32)
                            .with_context(|| format!("Invalid Unicode scalar value: {cp}"))?;
                        Ok(Value::String(ch.to_string()))
                    }
                    other => bail!("Unknown $gen kind '{other}'"),
                }
            } else {
                let mut out = serde_json::Map::with_capacity(map.len());
                for (k, val) in map {
                    out.insert(k.clone(), expand_value(val)?);
                }
                Ok(Value::Object(out))
            }
        }
        Value::Array(items) => {
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                out.push(expand_value(item)?);
            }
            Ok(Value::Array(out))
        }
        other => Ok(other.clone()),
    }
}

fn req_u64(map: &serde_json::Map<String, Value>, key: &str) -> Result<u64> {
    map.get(key)
        .and_then(Value::as_u64)
        .with_context(|| format!("Generator requires integer '{key}'"))
}

fn req_usize(map: &serde_json::Map<String, Value>, key: &str) -> Result<usize> {
    usize::try_from(req_u64(map, key)?).with_context(|| format!("Generator '{key}' overflows usize"))
}
