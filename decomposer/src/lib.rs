//! Shared library for `wasm2kt-decomposer`: decomposes a WebAssembly component into
//! core modules plus a JSON instantiation plan, and parses in-memory WIT files/directories
//! into `wit.json` (matching `wasm-tools component wit --json`).
//!
//! Like jco's `js-component-bindgen`, component decomposition relies on `wasmtime-environ`
//! to flatten an arbitrarily nested component into a linear list of initializers
//! (instantiate module, extract memory/realloc/post-return, ...). We then serialize a
//! deliberately small, explicit subset of that representation so the Kotlin side never
//! depends on wasmtime-environ's internal serde layout.

pub mod wit_input;

pub use wit_input::{parse_wit_dir_to_json, parse_wit_file_to_json, WitFile};

use anyhow::{anyhow, bail, Context, Result};
use serde_json::{json, Map, Value};
use std::cell::RefCell;
use std::collections::{BTreeSet, HashMap};
use wasmtime_environ::component::*;
use wasmtime_environ::wasmparser::{Validator, WasmFeatures};
use wasmtime_environ::{EntityIndex, EntityType, ModuleTranslation, PrimaryMap, ScopeVec, Tunables};

/// Bump whenever the plan.json schema changes incompatibly.
pub const PLAN_VERSION: u32 = 6;

/// Complete output of decomposing a WebAssembly component.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Decomposed {
    pub plan_json: String,
    pub wit_json: Option<String>,
    pub wit_error: Option<String>,
    pub modules: ModuleFiles,
}

/// Decomposes a WebAssembly component into `plan.json`, core modules, and `wit.json`
/// (or `wit_error` when the component's WIT cannot be decoded).
///
/// Running a component needs only the plan. Its WIT, for binding generation, cannot be
/// decoded for every valid component (e.g. one that exports bare types, as the Component
/// Model reference tests do, #30): such a component receives `wit_error` instead of `wit_json`.
pub fn decompose_component(component_bytes: &[u8]) -> Result<Decomposed> {
    let (plan, modules) = decompose(component_bytes)?;
    let plan_json = serde_json::to_string_pretty(&plan)?;
    let (wit_json, wit_error) = match wit_json(component_bytes) {
        Ok(json) => (Some(json), None),
        Err(e) => (None, Some(format!("{e:#}"))),
    };
    Ok(Decomposed {
        plan_json,
        wit_json,
        wit_error,
        modules,
    })
}

/// The component's type-level WIT, serialized exactly like `wasm-tools component wit --json`.
pub fn wit_json(component_bytes: &[u8]) -> Result<String> {
    match wit_component::decode(component_bytes).context("failed to decode the component's WIT")? {
        wit_component::DecodedWasm::Component(resolve, _) => Ok(serde_json::to_string_pretty(&resolve)?),
        wit_component::DecodedWasm::WitPackage(..) => bail!("expected a component, found a WIT package"),
    }
}

/// Core module files of a decomposed component: `(file name, core module bytes)`.
pub type ModuleFiles = Vec<(String, Vec<u8>)>;

/// Returns the plan and the core module files.
pub fn decompose(component_bytes: &[u8]) -> Result<(Value, ModuleFiles)> {
    let scope = ScopeVec::new();
    let mut tunables = Tunables::default_u32();
    // Only a component that uses the async ABI (#16) gets wasmtime-environ's concurrency support.
    // With it, the fused adapters between child components also save and restore the task's
    // `context.get`/`context.set` slots and push a task for every synchronous call, so a
    // synchronous component keeps the simpler adapters (and its plan) it had before plan v5.
    tunables.concurrency_support = uses_async(component_bytes)?;
    let features = decompose_features();
    validate_component_constraints(component_bytes, features)?;
    let mut validator = Validator::new_with_features(features);
    let mut types = ComponentTypesBuilder::new(&validator);
    let (translation, modules) = Translator::new(&tunables, &mut validator, &mut types, &scope)
        .translate(component_bytes)
        .map_err(|e| anyhow!(e).context("failed to translate component"))?;
    let (types, _) = types.finish(&translation.component);

    let ctx = Ctx {
        component: &translation.component,
        types: &types,
        modules: &modules,
        instance_modules: Vec::new(),
        tables: RefCell::default(),
        stream_tables: RefCell::default(),
        future_tables: RefCell::default(),
        error_context_tables: RefCell::default(),
    };
    ctx.build(&translation)
}

/// Enforces Component Model validation rules that wasmparser 0.254 does not check yet:
/// 1. `canon task.return` results cannot contain a `borrow` handle anywhere (`async/validate-task-return.wast`).
/// 2. `map<K, V>` keys must be one of the 11 non-float, non-error-context primitive types, and
///    values cannot transitively contain any handle (`own`, `borrow`, `stream`, `future`, or
///    `error-context`) (`validation/map.wast`, ADR-0026).
///
/// Runs directly over raw payloads via `Validator` rather than only `translation.trampolines`,
/// because `wasmtime-environ` dead-code-eliminates unreferenced canonical built-ins and unused types.
fn validate_component_constraints(component_bytes: &[u8], features: WasmFeatures) -> Result<()> {
    use wasmtime_environ::wasmparser::component_types::{
        ComponentAnyTypeId, ComponentDefinedType as ValidatedDefinedType, ComponentDefinedTypeId,
        ComponentEntityType, ComponentValType as ValidatedValType,
    };
    use wasmtime_environ::wasmparser::types::TypesRef;
    use wasmtime_environ::wasmparser::{
        CanonicalFunction, ComponentAlias, ComponentDefinedType as AstDefinedType, ComponentExternalKind,
        ComponentOuterAliasKind, ComponentType, ComponentTypeDeclaration, ComponentTypeRef,
        ComponentValType as AstValType, InstanceTypeDeclaration, Parser, Payload, PrimitiveValType,
        TypeBounds,
    };

    fn is_valid_map_key_primitive(p: PrimitiveValType) -> bool {
        matches!(
            p,
            PrimitiveValType::Bool
                | PrimitiveValType::S8
                | PrimitiveValType::U8
                | PrimitiveValType::S16
                | PrimitiveValType::U16
                | PrimitiveValType::S32
                | PrimitiveValType::U32
                | PrimitiveValType::S64
                | PrimitiveValType::U64
                | PrimitiveValType::Char
                | PrimitiveValType::String
        )
    }

    fn val_contains_borrow(
        types: &TypesRef<'_>,
        ty: &ValidatedValType,
        memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<bool> {
        match ty {
            ValidatedValType::Primitive(_) => Ok(false),
            ValidatedValType::Type(id) => defined_contains_borrow(types, *id, memo),
        }
    }

    fn defined_contains_borrow(
        types: &TypesRef<'_>,
        id: ComponentDefinedTypeId,
        memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<bool> {
        if let Some(&cached) = memo.get(&id) {
            return Ok(cached);
        }
        let Some(ty) = types.get(id) else {
            bail!("unknown component defined type in `task.return`");
        };
        let found = match ty {
            ValidatedDefinedType::Primitive(_)
            | ValidatedDefinedType::Flags(_)
            | ValidatedDefinedType::Enum(_)
            | ValidatedDefinedType::Own(_) => false,
            ValidatedDefinedType::Borrow(_) => true,
            ValidatedDefinedType::Record(r) => {
                let mut hit = false;
                for f in r.fields.values() {
                    if val_contains_borrow(types, f, memo)? {
                        hit = true;
                        break;
                    }
                }
                hit
            }
            ValidatedDefinedType::Variant(v) => {
                let mut hit = false;
                for c in v.cases.values() {
                    if let Some(t) = c.ty.as_ref() {
                        if val_contains_borrow(types, t, memo)? {
                            hit = true;
                            break;
                        }
                    }
                }
                hit
            }
            ValidatedDefinedType::List { element, .. }
            | ValidatedDefinedType::FixedLengthList { element, .. }
            | ValidatedDefinedType::Option { ty: element, .. } => val_contains_borrow(types, element, memo)?,
            ValidatedDefinedType::Map { key, value, .. } => {
                val_contains_borrow(types, key, memo)? || val_contains_borrow(types, value, memo)?
            }
            ValidatedDefinedType::Tuple(t) => {
                let mut hit = false;
                for elem in &t.types {
                    if val_contains_borrow(types, elem, memo)? {
                        hit = true;
                        break;
                    }
                }
                hit
            }
            ValidatedDefinedType::Result { ok, err, .. } => {
                let ok_hit = match ok.as_ref() {
                    Some(t) => val_contains_borrow(types, t, memo)?,
                    None => false,
                };
                ok_hit
                    || match err.as_ref() {
                        Some(t) => val_contains_borrow(types, t, memo)?,
                        None => false,
                    }
            }
            ValidatedDefinedType::Future { ty, .. } | ValidatedDefinedType::Stream { ty, .. } => match ty.as_ref() {
                Some(t) => val_contains_borrow(types, t, memo)?,
                None => false,
            },
        };
        memo.insert(id, found);
        Ok(found)
    }

    fn val_is_valid_map_key(types: &TypesRef<'_>, ty: &ValidatedValType) -> Result<bool> {
        match ty {
            ValidatedValType::Primitive(p) => Ok(is_valid_map_key_primitive(*p)),
            ValidatedValType::Type(id) => match types.get(*id) {
                Some(ValidatedDefinedType::Primitive(p)) => Ok(is_valid_map_key_primitive(*p)),
                Some(_) => Ok(false),
                None => bail!("unknown component defined type in `map` key"),
            },
        }
    }

    fn val_contains_handle(
        types: &TypesRef<'_>,
        ty: &ValidatedValType,
        memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<bool> {
        match ty {
            ValidatedValType::Primitive(p) => Ok(matches!(p, PrimitiveValType::ErrorContext)),
            ValidatedValType::Type(id) => defined_contains_handle(types, *id, memo),
        }
    }

    fn defined_contains_handle(
        types: &TypesRef<'_>,
        id: ComponentDefinedTypeId,
        memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<bool> {
        if let Some(&cached) = memo.get(&id) {
            return Ok(cached);
        }
        let Some(ty) = types.get(id) else {
            bail!("unknown component defined type in `map` value");
        };
        let found = match ty {
            ValidatedDefinedType::Primitive(p) => matches!(p, PrimitiveValType::ErrorContext),
            ValidatedDefinedType::Flags(_) | ValidatedDefinedType::Enum(_) => false,
            ValidatedDefinedType::Own(_)
            | ValidatedDefinedType::Borrow(_)
            | ValidatedDefinedType::Future { .. }
            | ValidatedDefinedType::Stream { .. } => true,
            ValidatedDefinedType::Record(r) => {
                let mut hit = false;
                for f in r.fields.values() {
                    if val_contains_handle(types, f, memo)? {
                        hit = true;
                        break;
                    }
                }
                hit
            }
            ValidatedDefinedType::Variant(v) => {
                let mut hit = false;
                for c in v.cases.values() {
                    if let Some(t) = c.ty.as_ref() {
                        if val_contains_handle(types, t, memo)? {
                            hit = true;
                            break;
                        }
                    }
                }
                hit
            }
            ValidatedDefinedType::List { element, .. }
            | ValidatedDefinedType::FixedLengthList { element, .. }
            | ValidatedDefinedType::Option { ty: element, .. } => val_contains_handle(types, element, memo)?,
            ValidatedDefinedType::Map { key, value, .. } => {
                val_contains_handle(types, key, memo)? || val_contains_handle(types, value, memo)?
            }
            ValidatedDefinedType::Tuple(t) => {
                let mut hit = false;
                for elem in &t.types {
                    if val_contains_handle(types, elem, memo)? {
                        hit = true;
                        break;
                    }
                }
                hit
            }
            ValidatedDefinedType::Result { ok, err, .. } => {
                let ok_hit = match ok.as_ref() {
                    Some(t) => val_contains_handle(types, t, memo)?,
                    None => false,
                };
                ok_hit
                    || match err.as_ref() {
                        Some(t) => val_contains_handle(types, t, memo)?,
                        None => false,
                    }
            }
        };
        memo.insert(id, found);
        Ok(found)
    }

    fn validate_defined_maps(
        types: &TypesRef<'_>,
        id: ComponentDefinedTypeId,
        seen: &mut std::collections::HashSet<ComponentAnyTypeId>,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<()> {
        if !seen.insert(ComponentAnyTypeId::Defined(id)) {
            return Ok(());
        }
        let Some(ty) = types.get(id) else {
            return Ok(());
        };
        match ty {
            ValidatedDefinedType::Map { key, value, .. } => {
                if !val_is_valid_map_key(types, key)? {
                    bail!("invalid map key type");
                }
                if val_contains_handle(types, value, handle_memo)? {
                    bail!("map value type cannot contain a handle");
                }
                if let ValidatedValType::Type(vid) = value {
                    validate_defined_maps(types, *vid, seen, handle_memo)?;
                }
            }
            ValidatedDefinedType::Record(r) => {
                for f in r.fields.values() {
                    if let ValidatedValType::Type(fid) = f {
                        validate_defined_maps(types, *fid, seen, handle_memo)?;
                    }
                }
            }
            ValidatedDefinedType::Variant(v) => {
                for c in v.cases.values() {
                    if let Some(ValidatedValType::Type(cid)) = c.ty.as_ref() {
                        validate_defined_maps(types, *cid, seen, handle_memo)?;
                    }
                }
            }
            ValidatedDefinedType::List { element, .. }
            | ValidatedDefinedType::FixedLengthList { element, .. }
            | ValidatedDefinedType::Option { ty: element, .. } => {
                if let ValidatedValType::Type(eid) = element {
                    validate_defined_maps(types, *eid, seen, handle_memo)?;
                }
            }
            ValidatedDefinedType::Tuple(t) => {
                for elem in &t.types {
                    if let ValidatedValType::Type(eid) = elem {
                        validate_defined_maps(types, *eid, seen, handle_memo)?;
                    }
                }
            }
            ValidatedDefinedType::Result { ok, err, .. } => {
                if let Some(ValidatedValType::Type(oid)) = ok.as_ref() {
                    validate_defined_maps(types, *oid, seen, handle_memo)?;
                }
                if let Some(ValidatedValType::Type(eid)) = err.as_ref() {
                    validate_defined_maps(types, *eid, seen, handle_memo)?;
                }
            }
            ValidatedDefinedType::Future { ty, .. } | ValidatedDefinedType::Stream { ty, .. } => {
                if let Some(ValidatedValType::Type(tid)) = ty.as_ref() {
                    validate_defined_maps(types, *tid, seen, handle_memo)?;
                }
            }
            ValidatedDefinedType::Primitive(_)
            | ValidatedDefinedType::Flags(_)
            | ValidatedDefinedType::Enum(_)
            | ValidatedDefinedType::Own(_)
            | ValidatedDefinedType::Borrow(_) => {}
        }
        Ok(())
    }

    fn validate_any_type_maps(
        types: &TypesRef<'_>,
        any: ComponentAnyTypeId,
        seen: &mut std::collections::HashSet<ComponentAnyTypeId>,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<()> {
        if let ComponentAnyTypeId::Defined(id) = any {
            return validate_defined_maps(types, id, seen, handle_memo);
        }
        if !seen.insert(any) {
            return Ok(());
        }
        match any {
            ComponentAnyTypeId::Defined(_) => unreachable!(),
            ComponentAnyTypeId::Func(id) => {
                if let Some(f) = types.get(id) {
                    for (_, ty) in &f.params {
                        if let ValidatedValType::Type(tid) = ty {
                            validate_defined_maps(types, *tid, seen, handle_memo)?;
                        }
                    }
                    if let Some(ValidatedValType::Type(tid)) = f.result.as_ref() {
                        validate_defined_maps(types, *tid, seen, handle_memo)?;
                    }
                }
            }
            ComponentAnyTypeId::Instance(id) => {
                if let Some(inst) = types.get(id) {
                    for entity in inst.exports.values() {
                        validate_entity_maps(types, &entity.ty, seen, handle_memo)?;
                    }
                }
            }
            ComponentAnyTypeId::Component(id) => {
                if let Some(comp) = types.get(id) {
                    for entity in comp.imports.values().chain(comp.exports.values()) {
                        validate_entity_maps(types, &entity.ty, seen, handle_memo)?;
                    }
                }
            }
            ComponentAnyTypeId::Resource(_) => {}
        }
        Ok(())
    }

    fn validate_entity_maps(
        types: &TypesRef<'_>,
        entity: &ComponentEntityType,
        seen: &mut std::collections::HashSet<ComponentAnyTypeId>,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<()> {
        match entity {
            ComponentEntityType::Instance(id) => validate_any_type_maps(types, ComponentAnyTypeId::Instance(*id), seen, handle_memo),
            ComponentEntityType::Func(id) => validate_any_type_maps(types, ComponentAnyTypeId::Func(*id), seen, handle_memo),
            ComponentEntityType::Component(id) => validate_any_type_maps(types, ComponentAnyTypeId::Component(*id), seen, handle_memo),
            ComponentEntityType::Type { referenced, .. } => validate_any_type_maps(types, *referenced, seen, handle_memo),
            ComponentEntityType::Module(_) | ComponentEntityType::Value(_) => Ok(()),
        }
    }

    /// Lightweight summary of a locally declared type inside `ComponentType::Instance` or
    /// `ComponentType::Component`, used to validate unexported local `map<K, V>` declarations
    /// that are not exposed via `TypesRef::component_any_type_at`.
    #[derive(Clone)]
    enum LocalTypeSummary {
        Value { valid_key: bool, has_handle: bool },
        Instance(HashMap<String, LocalTypeSummary>),
        Other,
    }

    fn summarize_validated_any(
        types: &TypesRef<'_>,
        any: ComponentAnyTypeId,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<LocalTypeSummary> {
        Ok(match any {
            ComponentAnyTypeId::Defined(id) => LocalTypeSummary::Value {
                valid_key: val_is_valid_map_key(types, &ValidatedValType::Type(id))?,
                has_handle: defined_contains_handle(types, id, handle_memo)?,
            },
            ComponentAnyTypeId::Instance(id) => {
                let mut exports = HashMap::new();
                if let Some(inst) = types.get(id) {
                    for (name, entity) in &inst.exports {
                        match &entity.ty {
                            ComponentEntityType::Type { referenced, .. } => {
                                exports.insert(name.clone(), summarize_validated_any(types, *referenced, handle_memo)?);
                            }
                            ComponentEntityType::Instance(sub_id) => {
                                exports.insert(
                                    name.clone(),
                                    summarize_validated_any(types, ComponentAnyTypeId::Instance(*sub_id), handle_memo)?,
                                );
                            }
                            _ => {}
                        }
                    }
                }
                LocalTypeSummary::Instance(exports)
            }
            _ => LocalTypeSummary::Other,
        })
    }

    fn ast_val_summary(val: &AstValType, scope: &[LocalTypeSummary]) -> (bool, bool) {
        match val {
            AstValType::Primitive(p) => (is_valid_map_key_primitive(*p), matches!(p, PrimitiveValType::ErrorContext)),
            AstValType::Type(idx) => match scope.get(*idx as usize) {
                Some(LocalTypeSummary::Value { valid_key, has_handle }) => (*valid_key, *has_handle),
                _ => (false, false),
            },
        }
    }

    fn validate_ast_defined(def: &AstDefinedType<'_>, scope: &[LocalTypeSummary]) -> Result<LocalTypeSummary> {
        Ok(match def {
            AstDefinedType::Primitive(p) => LocalTypeSummary::Value {
                valid_key: is_valid_map_key_primitive(*p),
                has_handle: matches!(p, PrimitiveValType::ErrorContext),
            },
            AstDefinedType::Record(fields) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: fields.iter().any(|(_, ty)| ast_val_summary(ty, scope).1),
            },
            AstDefinedType::Variant(cases) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: cases.iter().any(|c| c.ty.as_ref().is_some_and(|t| ast_val_summary(t, scope).1)),
            },
            AstDefinedType::List(el)
            | AstDefinedType::FixedLengthList(el, _)
            | AstDefinedType::Option(el) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: ast_val_summary(el, scope).1,
            },
            AstDefinedType::Map(k, v) => {
                let (k_valid, k_handle) = ast_val_summary(k, scope);
                let (_, v_handle) = ast_val_summary(v, scope);
                if !k_valid {
                    bail!("invalid map key type");
                }
                if v_handle {
                    bail!("map value type cannot contain a handle");
                }
                LocalTypeSummary::Value { valid_key: false, has_handle: k_handle || v_handle }
            }
            AstDefinedType::Tuple(elems) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: elems.iter().any(|t| ast_val_summary(t, scope).1),
            },
            AstDefinedType::Flags(_) | AstDefinedType::Enum(_) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: false,
            },
            AstDefinedType::Result { ok, err } => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: ok.as_ref().is_some_and(|t| ast_val_summary(t, scope).1)
                    || err.as_ref().is_some_and(|t| ast_val_summary(t, scope).1),
            },
            AstDefinedType::Own(_)
            | AstDefinedType::Borrow(_)
            | AstDefinedType::Future(_)
            | AstDefinedType::Stream(_) => LocalTypeSummary::Value {
                valid_key: false,
                has_handle: true,
            },
        })
    }

    fn resolve_outer_type(
        validator: &Validator,
        scopes: &[Vec<LocalTypeSummary>],
        count: u32,
        index: u32,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<LocalTypeSummary> {
        let count_usize = count as usize;
        if count_usize < scopes.len() {
            let target = &scopes[scopes.len() - 1 - count_usize];
            Ok(target.get(index as usize).cloned().unwrap_or(LocalTypeSummary::Other))
        } else {
            let component_depth = count_usize - scopes.len();
            if let Some(types) = validator.types(component_depth) {
                if index < types.component_type_count() {
                    return summarize_validated_any(&types, types.component_any_type_at(index), handle_memo);
                }
            }
            Ok(LocalTypeSummary::Other)
        }
    }

    fn validate_nested_ast_type(
        validator: &Validator,
        ty: &ComponentType<'_>,
        scopes: &mut Vec<Vec<LocalTypeSummary>>,
        handle_memo: &mut HashMap<ComponentDefinedTypeId, bool>,
    ) -> Result<LocalTypeSummary> {
        match ty {
            ComponentType::Defined(def) => {
                let empty = Vec::new();
                let current = scopes.last().unwrap_or(&empty);
                validate_ast_defined(def, current)
            }
            ComponentType::Instance(decls) => {
                scopes.push(Vec::new());
                let mut instances: Vec<HashMap<String, LocalTypeSummary>> = Vec::new();
                let mut exports: HashMap<String, LocalTypeSummary> = HashMap::new();
                let res = (|| -> Result<LocalTypeSummary> {
                    for decl in decls.iter() {
                        match decl {
                            InstanceTypeDeclaration::Type(inner) => {
                                let summary = validate_nested_ast_type(validator, inner, scopes, handle_memo)?;
                                scopes.last_mut().unwrap().push(summary);
                            }
                            InstanceTypeDeclaration::Alias(alias) => match alias {
                                ComponentAlias::Outer { kind: ComponentOuterAliasKind::Type, count, index } => {
                                    let summary = resolve_outer_type(validator, scopes, *count, *index, handle_memo)?;
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentAlias::InstanceExport {
                                    kind: ComponentExternalKind::Type,
                                    instance_index,
                                    name,
                                } => {
                                    let summary = instances
                                        .get(*instance_index as usize)
                                        .and_then(|m| m.get(*name))
                                        .cloned()
                                        .unwrap_or(LocalTypeSummary::Other);
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentAlias::InstanceExport {
                                    kind: ComponentExternalKind::Instance,
                                    instance_index,
                                    name,
                                } => {
                                    let sub = match instances.get(*instance_index as usize).and_then(|m| m.get(*name)) {
                                        Some(LocalTypeSummary::Instance(m)) => m.clone(),
                                        _ => HashMap::new(),
                                    };
                                    instances.push(sub);
                                }
                                _ => {}
                            },
                            InstanceTypeDeclaration::Export { name, ty } => match ty {
                                ComponentTypeRef::Type(bounds) => {
                                    let summary = match bounds {
                                        TypeBounds::Eq(idx) => scopes
                                            .last()
                                            .unwrap()
                                            .get(*idx as usize)
                                            .cloned()
                                            .unwrap_or(LocalTypeSummary::Other),
                                        TypeBounds::SubResource => LocalTypeSummary::Other,
                                    };
                                    scopes.last_mut().unwrap().push(summary.clone());
                                    exports.insert(name.name.to_string(), summary);
                                }
                                ComponentTypeRef::Instance(idx) => {
                                    let inst_map = match scopes.last().unwrap().get(*idx as usize) {
                                        Some(LocalTypeSummary::Instance(m)) => m.clone(),
                                        _ => HashMap::new(),
                                    };
                                    exports.insert(name.name.to_string(), LocalTypeSummary::Instance(inst_map.clone()));
                                    instances.push(inst_map);
                                }
                                _ => {}
                            },
                            InstanceTypeDeclaration::CoreType(_) => {}
                        }
                    }
                    Ok(LocalTypeSummary::Instance(exports))
                })();
                scopes.pop();
                res
            }
            ComponentType::Component(decls) => {
                scopes.push(Vec::new());
                let mut instances: Vec<HashMap<String, LocalTypeSummary>> = Vec::new();
                let res = (|| -> Result<LocalTypeSummary> {
                    for decl in decls.iter() {
                        match decl {
                            ComponentTypeDeclaration::Type(inner) => {
                                let summary = validate_nested_ast_type(validator, inner, scopes, handle_memo)?;
                                scopes.last_mut().unwrap().push(summary);
                            }
                            ComponentTypeDeclaration::Alias(alias) => match alias {
                                ComponentAlias::Outer { kind: ComponentOuterAliasKind::Type, count, index } => {
                                    let summary = resolve_outer_type(validator, scopes, *count, *index, handle_memo)?;
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentAlias::InstanceExport {
                                    kind: ComponentExternalKind::Type,
                                    instance_index,
                                    name,
                                } => {
                                    let summary = instances
                                        .get(*instance_index as usize)
                                        .and_then(|m| m.get(*name))
                                        .cloned()
                                        .unwrap_or(LocalTypeSummary::Other);
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentAlias::InstanceExport {
                                    kind: ComponentExternalKind::Instance,
                                    instance_index,
                                    name,
                                } => {
                                    let sub = match instances.get(*instance_index as usize).and_then(|m| m.get(*name)) {
                                        Some(LocalTypeSummary::Instance(m)) => m.clone(),
                                        _ => HashMap::new(),
                                    };
                                    instances.push(sub);
                                }
                                _ => {}
                            },
                            ComponentTypeDeclaration::Import(imp) => match imp.ty {
                                ComponentTypeRef::Type(bounds) => {
                                    let summary = match bounds {
                                        TypeBounds::Eq(idx) => scopes
                                            .last()
                                            .unwrap()
                                            .get(idx as usize)
                                            .cloned()
                                            .unwrap_or(LocalTypeSummary::Other),
                                        TypeBounds::SubResource => LocalTypeSummary::Other,
                                    };
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentTypeRef::Instance(idx) => {
                                    let inst_map = match scopes.last().unwrap().get(idx as usize) {
                                        Some(LocalTypeSummary::Instance(m)) => m.clone(),
                                        _ => HashMap::new(),
                                    };
                                    instances.push(inst_map);
                                }
                                _ => {}
                            },
                            ComponentTypeDeclaration::Export { ty, .. } => match ty {
                                ComponentTypeRef::Type(bounds) => {
                                    let summary = match bounds {
                                        TypeBounds::Eq(idx) => scopes
                                            .last()
                                            .unwrap()
                                            .get(*idx as usize)
                                            .cloned()
                                            .unwrap_or(LocalTypeSummary::Other),
                                        TypeBounds::SubResource => LocalTypeSummary::Other,
                                    };
                                    scopes.last_mut().unwrap().push(summary);
                                }
                                ComponentTypeRef::Instance(idx) => {
                                    let inst_map = match scopes.last().unwrap().get(*idx as usize) {
                                        Some(LocalTypeSummary::Instance(m)) => m.clone(),
                                        _ => HashMap::new(),
                                    };
                                    instances.push(inst_map);
                                }
                                _ => {}
                            },
                            ComponentTypeDeclaration::CoreType(_) => {}
                        }
                    }
                    Ok(LocalTypeSummary::Other)
                })();
                scopes.pop();
                res
            }
            ComponentType::Func(_) | ComponentType::Resource { .. } => Ok(LocalTypeSummary::Other),
        }
    }

    let mut parser = Parser::new(0);
    parser.set_features(features);
    let mut validator = Validator::new_with_features(features);
    for payload in parser.parse_all(component_bytes) {
        let payload = payload?;
        let type_start = validator.types(0).map_or(0, |t| t.component_type_count());
        // Clone the section reader before validator consumes the payload so we can inspect
        // unexported local type declarations inside ComponentType::Instance / Component.
        let type_reader = match &payload {
            Payload::ComponentTypeSection(r) => Some(r.clone()),
            _ => None,
        };
        validator.payload(&payload)?;
        if let Some(reader) = type_reader {
            let mut handle_memo = HashMap::new();
            if let Some(types) = validator.types(0) {
                let mut seen = std::collections::HashSet::new();
                for idx in type_start..types.component_type_count() {
                    validate_any_type_maps(&types, types.component_any_type_at(idx), &mut seen, &mut handle_memo)?;
                }
            }
            let mut scopes = Vec::new();
            for ty in reader {
                let ty = ty?;
                if matches!(ty, ComponentType::Instance(_) | ComponentType::Component(_)) {
                    validate_nested_ast_type(&validator, &ty, &mut scopes, &mut handle_memo)?;
                }
            }
        }
        if let Payload::ComponentCanonicalSection(reader) = payload {
            if let Some(types) = validator.types(0) {
                let mut borrow_memo = HashMap::new();
                for func in reader {
                    if let CanonicalFunction::TaskReturn { result: Some(AstValType::Type(idx)), .. } = func? {
                        let id = types.component_defined_type_at(idx);
                        if defined_contains_borrow(&types, id, &mut borrow_memo)? {
                            bail!("`task.return` result cannot contain a `borrow` type");
                        }
                    }
                }
            }
        }
    }
    Ok(())
}

/// Core WebAssembly feature set accepted by the decomposer validator (#346).
///
/// `decomposer` validates component structure and core module sections (types, tables, memories,
/// globals, tags, constant expressions, and fused adapters) against these flags, while core
/// function bodies are validated during AOT compilation by `:aot-compiler`'s `CoreWasmParser`.
///
/// Rather than turning on `wasmparser`'s draft `WasmFeatures::WASM3` all at once (which also
/// includes `WasmFeatures::THREADS`, outside the published Core WebAssembly 3.0 specification),
/// features are promoted here one by one as `:aot-compiler` and `:runtime-aot` implement them:
///
/// Enabled (implemented):
/// - `WASM2` (MVP + bulk-memory, reference-types, sign-extension, saturating-float-to-int,
///   multi-value, fixed-width SIMD128)
/// - `MULTI_MEMORY` (ADR-0013 / ADR-0023 / #47; also required to validate fused multi-component
///   adapters that copy across two memories)
/// - `RELAXED_SIMD` (#345 / ADR-0028 / ADR-0029; allows Gradle plugin Android API 33 inspection)
/// - `EXTENDED_CONST` (#339; `i32`/`i64` `{add,sub,mul}` in constant expressions; note that
///   `wasmparser` 0.254 still gates `global.get` of locally defined globals behind `GC`)
/// - `EXCEPTIONS` (#341 / ADR-0031; WebAssembly 3.0 standard `try_table`, `throw`, `throw_ref`,
///   `exnref`/`nullexnref`, and tag section; legacy EH remains disabled)
/// - `TAIL_CALL` (#340 / ADR-0032; `return_call`, `return_call_indirect`, and `return_call_ref`)
/// - `FUNCTION_REFERENCES` (#343 / ADR-0033; generalized reference types `(ref null? ht)`,
///   `call_ref`, `return_call_ref`, `ref.as_non_null`, `br_on_null`, `br_on_non_null`,
///   non-default local initialization tracking, and typed table initializers)
///
/// Pending (enable as each issue completes, then update `wasm3_feature_flags_match_implemented_subset`,
/// run `decomposer/build-wasm.sh` and `decomposer/regenerate-fixtures.sh`, and remove the
/// corresponding entries from `conformance/core-wasm/skip.txt`):
/// - `MEMORY64` (#342)
/// - `GC` (#344)
fn core_wasm_features() -> WasmFeatures {
    WasmFeatures::WASM2
        | WasmFeatures::MULTI_MEMORY
        | WasmFeatures::RELAXED_SIMD
        | WasmFeatures::EXTENDED_CONST
        | WasmFeatures::EXCEPTIONS
        | WasmFeatures::TAIL_CALL
        | WasmFeatures::FUNCTION_REFERENCES
}

/// Complete `WasmFeatures` passed to `wasmparser::Validator` and `wasmtime_environ::component::Translator`.
fn decompose_features() -> WasmFeatures {
    core_wasm_features() | WasmFeatures::COMPONENT_MODEL | async_features()
}

/// The Component Model features enabled during decomposition: `map<K, V>` (#71, ADR-0026), the
/// async ABI with streams and futures (#16), the stackful ABI, the cooperative threads built-ins,
/// `error-context`, and `fixed-length-list` (which the runtime does not support yet but should be
/// reported as an unsupported type rather than fail to decompose; ADR-0026).
fn async_features() -> WasmFeatures {
    WasmFeatures::CM_MAP
        | WasmFeatures::CM_FIXED_LENGTH_LISTS
        | WasmFeatures::CM_ASYNC
        | WasmFeatures::CM_ASYNC_STACKFUL
        | WasmFeatures::CM_MORE_ASYNC_BUILTINS
        | WasmFeatures::CM_THREADING
        | WasmFeatures::CM_ERROR_CONTEXT
}

/// Whether the component, or one nested in it, uses the async ABI: an async lift or lower, an async
/// built-in (`task.return`, `stream.new`, ...), an `async` function type, or any `stream`, `future`,
/// or `error-context` type.
fn uses_async(component_bytes: &[u8]) -> Result<bool> {
    use wasmtime_environ::wasmparser::{
        CanonicalFunction, CanonicalOption, ComponentDefinedType, ComponentType, ComponentTypeDeclaration,
        ComponentTypeRef, ComponentValType, InstanceTypeDeclaration, Parser, Payload, PrimitiveValType,
    };
    let async_options = |options: &[CanonicalOption]| options.iter().any(|o| matches!(o, CanonicalOption::Async | CanonicalOption::Callback(_)));
    fn async_val_type(t: &ComponentValType) -> bool {
        matches!(t, ComponentValType::Primitive(PrimitiveValType::ErrorContext))
    }
    fn async_defined_type(t: &ComponentDefinedType) -> bool {
        match t {
            ComponentDefinedType::Primitive(PrimitiveValType::ErrorContext)
            | ComponentDefinedType::Stream(_)
            | ComponentDefinedType::Future(_) => true,
            ComponentDefinedType::Record(fields) => fields.iter().any(|(_, t)| async_val_type(t)),
            ComponentDefinedType::Variant(cases) => cases.iter().any(|c| c.ty.as_ref().is_some_and(async_val_type)),
            ComponentDefinedType::List(t)
            | ComponentDefinedType::FixedLengthList(t, _)
            | ComponentDefinedType::Option(t) => async_val_type(t),
            ComponentDefinedType::Map(k, v) => async_val_type(k) || async_val_type(v),
            ComponentDefinedType::Tuple(tys) => tys.iter().any(async_val_type),
            ComponentDefinedType::Result { ok, err } => {
                ok.as_ref().is_some_and(async_val_type) || err.as_ref().is_some_and(async_val_type)
            }
            ComponentDefinedType::Primitive(_)
            | ComponentDefinedType::Flags(_)
            | ComponentDefinedType::Enum(_)
            | ComponentDefinedType::Own(_)
            | ComponentDefinedType::Borrow(_) => false,
        }
    }
    fn async_type_ref(t: &ComponentTypeRef) -> bool {
        matches!(t, ComponentTypeRef::Value(v) if async_val_type(v))
    }
    fn async_type(t: &ComponentType) -> bool {
        match t {
            ComponentType::Defined(d) => async_defined_type(d),
            ComponentType::Func(f) => {
                f.async_
                    || f.params.iter().any(|(_, t)| async_val_type(t))
                    || f.result.as_ref().is_some_and(async_val_type)
            }
            ComponentType::Component(decls) => decls.iter().any(|d| match d {
                ComponentTypeDeclaration::Type(t) => async_type(t),
                ComponentTypeDeclaration::Export { ty, .. } => async_type_ref(ty),
                ComponentTypeDeclaration::Import(imp) => async_type_ref(&imp.ty),
                _ => false,
            }),
            ComponentType::Instance(decls) => decls.iter().any(|d| match d {
                InstanceTypeDeclaration::Type(t) => async_type(t),
                InstanceTypeDeclaration::Export { ty, .. } => async_type_ref(ty),
                _ => false,
            }),
            ComponentType::Resource { .. } => false,
        }
    }
    for payload in Parser::new(0).parse_all(component_bytes) {
        match payload? {
            Payload::ComponentCanonicalSection(reader) => {
                for f in reader {
                    let uses = match f? {
                        CanonicalFunction::Lift { options, .. } | CanonicalFunction::Lower { options, .. } => async_options(&options),
                        CanonicalFunction::ResourceNew { .. } | CanonicalFunction::ResourceDrop { .. } | CanonicalFunction::ResourceRep { .. } => false,
                        _ => true,
                    };
                    if uses {
                        return Ok(true);
                    }
                }
            }
            Payload::ComponentTypeSection(reader) => {
                for t in reader {
                    if async_type(&t?) {
                        return Ok(true);
                    }
                }
            }
            Payload::ComponentImportSection(reader) => {
                for imp in reader {
                    if async_type_ref(&imp?.ty) {
                        return Ok(true);
                    }
                }
            }
            Payload::ComponentExportSection(reader) => {
                for exp in reader {
                    if exp?.ty.as_ref().is_some_and(async_type_ref) {
                        return Ok(true);
                    }
                }
            }
            _ => {}
        }
    }
    Ok(false)
}

struct Ctx<'a, 'data> {
    component: &'a Component,
    types: &'a ComponentTypes,
    modules: &'a PrimaryMap<StaticModuleIndex, ModuleTranslation<'data>>,
    /// RuntimeInstanceIndex -> static module it instantiates (filled while walking initializers).
    instance_modules: Vec<StaticModuleIndex>,
    /// Resource tables referenced anywhere in the plan.
    tables: RefCell<BTreeSet<u32>>,
    /// Stream and future tables referenced anywhere in the plan (plan v5).
    stream_tables: RefCell<BTreeSet<u32>>,
    future_tables: RefCell<BTreeSet<u32>>,
    error_context_tables: RefCell<BTreeSet<u32>>,
}

impl Ctx<'_, '_> {
    fn build(mut self, translation: &ComponentTranslation) -> Result<(Value, ModuleFiles)> {
        let mut files = Vec::new();
        let mut module_json = Vec::new();
        for (idx, m) in self.modules.iter() {
            let file = format!("core{}.wasm", idx.as_u32());
            files.push((file.clone(), m.wasm.to_vec()));
            let imports: Vec<Value> = m
                .module
                .imports()
                .map(|(module, name, ty)| json!({ "module": module, "name": name, "kind": entity_kind(&ty) }))
                .collect();
            module_json.push(json!({ "index": idx.as_u32(), "file": file, "imports": imports }));
        }

        let mut lowered_to_import: HashMap<u32, u32> = HashMap::new();
        let mut inits = Vec::new();
        for init in &self.component.initializers {
            match init {
                GlobalInitializer::InstantiateModule(InstantiateModule::Static(midx, args), _) => {
                    let instance = self.instance_modules.len() as u32;
                    let module = &self.modules[*midx].module;
                    let mut arg_json = Vec::new();
                    for ((imod, iname, _), def) in module.imports().zip(args.iter()) {
                        arg_json.push(json!({ "module": imod, "name": iname, "def": self.core_def(def)? }));
                    }
                    inits.push(json!({ "op": "instantiate", "instance": instance, "module": midx.as_u32(), "args": arg_json }));
                    self.instance_modules.push(*midx);
                }
                GlobalInitializer::InstantiateModule(InstantiateModule::Import(..), _) => {
                    bail!("components that import core modules are not supported")
                }
                GlobalInitializer::LowerImport { index, import } => {
                    lowered_to_import.insert(index.as_u32(), import.as_u32());
                }
                GlobalInitializer::ExtractMemory(m) => inits.push(json!({
                    "op": "extract-memory", "index": m.index.as_u32(), "export": self.core_export(&m.export.clone().map_index(EntityIndex::Memory))?,
                })),
                GlobalInitializer::ExtractRealloc(r) => inits.push(json!({
                    "op": "extract-realloc", "index": r.index.as_u32(), "def": self.core_def(&r.def)?,
                })),
                GlobalInitializer::ExtractPostReturn(p) => inits.push(json!({
                    "op": "extract-post-return", "index": p.index.as_u32(), "def": self.core_def(&p.def)?,
                })),
                GlobalInitializer::ExtractTable(t) => inits.push(json!({
                    "op": "extract-table", "index": t.index.as_u32(), "export": self.core_export(&t.export.clone().map_index(EntityIndex::Table))?,
                })),
                GlobalInitializer::ExtractCallback(c) => inits.push(json!({
                    "op": "extract-callback", "index": c.index.as_u32(), "def": self.core_def(&c.def)?,
                })),
                GlobalInitializer::Resource(r) => inits.push(json!({
                    "op": "resource",
                    "resource": self.component.resource_index(r.index).as_u32(),
                    "dtor": match &r.dtor { Some(d) => self.core_def(d)?, None => Value::Null },
                    "instance": r.instance.as_u32(),
                })),
            }
        }

        let mut trampolines = Vec::new();
        for (idx, t) in translation.trampolines.iter() {
            let mut j = match t {
                Trampoline::LowerImport { index, lower_ty, options } => json!({
                    "kind": "lower-import",
                    "import": lowered_to_import.get(&index.as_u32()).copied()
                        .ok_or_else(|| anyhow!("lowered function {} has no import", index.as_u32()))?,
                    "type": self.func_type(*lower_ty),
                    "options": options.as_u32(),
                }),
                Trampoline::ResourceNew { ty, .. } | Trampoline::ResourceRep { ty, .. } | Trampoline::ResourceDrop { ty, .. } => {
                    self.tables.borrow_mut().insert(ty.as_u32());
                    let kind = match t {
                        Trampoline::ResourceNew { .. } => "resource-new",
                        Trampoline::ResourceRep { .. } => "resource-rep",
                        _ => "resource-drop",
                    };
                    json!({ "kind": kind, "table": ty.as_u32() })
                }
                // Raised by fused adapters, e.g. when a string copied between two child
                // components is not valid in its encoding (#47).
                Trampoline::Trap => json!({ "kind": "trap", "messages": trap_messages() }),
                // Copies a string between two child components' memories (#47).
                Trampoline::Transcoder { op, from, from64: false, to, to64: false } => json!({
                    "kind": "transcode", "op": op.desc(), "from": from.as_u32(), "to": to.as_u32(),
                }),
                other => self.async_trampoline(other).unwrap_or_else(|| json!({ "kind": "unsupported", "detail": format!("{other:?}") })),
            };
            j.as_object_mut().unwrap().insert("index".into(), json!(idx.as_u32()));
            trampolines.push(j);
        }

        let mut options: Vec<Value> = self
            .component
            .options
            .iter()
            .map(|(idx, o)| {
                let (memory, realloc) = match o.data_model {
                    CanonicalOptionsDataModel::LinearMemory(lm) => (lm.memory.map(|m| m.as_u32()), lm.realloc.map(|r| r.as_u32())),
                    CanonicalOptionsDataModel::Gc {} => (None, None),
                };
                json!({
                    "index": idx.as_u32(),
                    "instance": o.instance.as_u32(),
                    "stringEncoding": match o.string_encoding {
                        StringEncoding::Utf8 => "utf8", StringEncoding::Utf16 => "utf16", StringEncoding::CompactUtf16 => "latin1+utf16",
                    },
                    "memory": memory,
                    "realloc": realloc,
                    "postReturn": o.post_return.map(|p| p.as_u32()),
                    "async": o.async_,
                    "callback": o.callback.map(|c| c.as_u32()),
                    "cancellable": o.cancellable,
                })
            })
            .collect();

        let imports: Vec<Value> = self
            .component
            .imports
            .iter()
            .map(|(idx, (import_idx, path))| {
                let (name, _) = &self.component.import_types[*import_idx];
                json!({ "index": idx.as_u32(), "name": name, "path": path })
            })
            .collect();

        let mut exports = Vec::new();
        for (name, export_idx) in sorted_exports(self.component.exports.raw_iter()) {
            self.collect_export(None, &name, export_idx, &mut exports)?;
        }

        // Fused adapters name stream, future and error-context tables by index at runtime
        // (`stream-transfer` etc.), so describe all of them, not only those the plan references.
        // ComponentTypes has no public way to count them; its serialized form does.
        if translation.trampolines.iter().any(|(_, t)| is_transfer(t)) {
            let all = serde_json::to_value(self.types)?;
            // A PrimaryMap serializes as `{"elems": [...]}`.
            let count = |key: &str| all.get(key).and_then(|m| m.get("elems")).and_then(Value::as_array).map_or(0, |a| a.len() as u32);
            self.stream_tables.borrow_mut().extend(0..count("stream_tables"));
            self.future_tables.borrow_mut().extend(0..count("future_tables"));
            self.error_context_tables.borrow_mut().extend(0..count("error_context_tables"));
        }
        // Describing an element type can reference more tables (`stream<future<T>>`).
        let (stream_tables, future_tables) = self.transmit_tables();
        // ComponentTypes has no public iterator over resource tables, so we describe exactly the
        // tables referenced by types and trampolines (after the stream and future element types).
        let resource_tables = self.resource_tables();
        let error_context_tables: Vec<Value> = self
            .error_context_tables
            .borrow()
            .iter()
            .map(|&i| json!({ "index": i, "instance": self.types[TypeComponentLocalErrorContextTableIndex::from_u32(i)].instance.as_u32() }))
            .collect();

        renumber_options(&mut options, &mut exports, &mut trampolines);

        let plan = json!({
            "version": PLAN_VERSION,
            "modules": module_json,
            "initializers": inits,
            "trampolines": trampolines,
            "options": options,
            "imports": imports,
            "resourceTables": resource_tables,
            "streamTables": stream_tables,
            "futureTables": future_tables,
            "errorContextTables": error_context_tables,
            "exports": exports,
        });
        Ok((plan, files))
    }

    /// The stream and future tables referenced in the plan: `{index, instance, element}`.
    fn transmit_tables(&self) -> (Vec<Value>, Vec<Value>) {
        let mut streams = std::collections::BTreeMap::new();
        let mut futures = std::collections::BTreeMap::new();
        loop {
            let pending_streams: Vec<u32> = self.stream_tables.borrow().iter().copied().filter(|i| !streams.contains_key(i)).collect();
            let pending_futures: Vec<u32> = self.future_tables.borrow().iter().copied().filter(|i| !futures.contains_key(i)).collect();
            if pending_streams.is_empty() && pending_futures.is_empty() {
                break;
            }
            for i in pending_streams {
                let t = &self.types[TypeStreamTableIndex::from_u32(i)];
                let element = self.types[t.ty].payload.as_ref().map(|p| self.ty(p));
                streams.insert(i, json!({ "index": i, "instance": t.instance.as_u32(), "element": element }));
            }
            for i in pending_futures {
                let t = &self.types[TypeFutureTableIndex::from_u32(i)];
                let element = self.types[t.ty].payload.as_ref().map(|p| self.ty(p));
                futures.insert(i, json!({ "index": i, "instance": t.instance.as_u32(), "element": element }));
            }
        }
        (streams.into_values().collect(), futures.into_values().collect())
    }

    /// The async built-ins and the fused adapters' async intrinsics (plan v5, #16).
    fn async_trampoline(&self, t: &Trampoline) -> Option<Value> {
        let stream = |kind: &str, ty: &TypeStreamTableIndex| {
            self.stream_tables.borrow_mut().insert(ty.as_u32());
            json!({ "kind": kind, "table": ty.as_u32() })
        };
        let future = |kind: &str, ty: &TypeFutureTableIndex| {
            self.future_tables.borrow_mut().insert(ty.as_u32());
            json!({ "kind": kind, "table": ty.as_u32() })
        };
        let with = |mut j: Value, key: &str, v: Value| {
            j.as_object_mut().unwrap().insert(key.into(), v);
            j
        };
        let simple = |kind: &str, instance: &RuntimeComponentInstanceIndex| json!({ "kind": kind, "instance": instance.as_u32() });
        Some(match t {
            Trampoline::BackpressureInc { instance } => simple("backpressure-inc", instance),
            Trampoline::BackpressureDec { instance } => simple("backpressure-dec", instance),
            Trampoline::TaskReturn { instance, results, options } => json!({
                "kind": "task-return", "instance": instance.as_u32(),
                "results": self.types[*results].types.iter().map(|t| self.ty(t)).collect::<Vec<_>>(),
                // The fused adapters name a task's result type by this index (`prepare-call`).
                "resultsIndex": results.as_u32(),
                "options": options.as_u32(),
            }),
            Trampoline::TaskCancel { instance } => simple("task-cancel", instance),
            Trampoline::WaitableSetNew { instance } => simple("waitable-set-new", instance),
            Trampoline::WaitableSetWait { instance, options } => with(
                with(simple("waitable-set-wait", instance), "options", json!(options.as_u32())),
                "cancellable",
                json!(self.component.options[*options].cancellable),
            ),
            Trampoline::WaitableSetPoll { instance, options } => with(
                with(simple("waitable-set-poll", instance), "options", json!(options.as_u32())),
                "cancellable",
                json!(self.component.options[*options].cancellable),
            ),
            Trampoline::WaitableSetDrop { instance } => simple("waitable-set-drop", instance),
            Trampoline::WaitableJoin { instance } => simple("waitable-join", instance),
            Trampoline::SubtaskDrop { instance } => simple("subtask-drop", instance),
            Trampoline::SubtaskCancel { instance, async_ } => with(simple("subtask-cancel", instance), "async", json!(async_)),
            Trampoline::StreamNew { ty, .. } => stream("stream-new", ty),
            Trampoline::StreamRead { ty, options, .. } => with(stream("stream-read", ty), "options", json!(options.as_u32())),
            Trampoline::StreamWrite { ty, options, .. } => with(stream("stream-write", ty), "options", json!(options.as_u32())),
            Trampoline::StreamCancelRead { ty, async_, .. } => with(stream("stream-cancel-read", ty), "async", json!(async_)),
            Trampoline::StreamCancelWrite { ty, async_, .. } => with(stream("stream-cancel-write", ty), "async", json!(async_)),
            Trampoline::StreamDropReadable { ty, .. } => stream("stream-drop-readable", ty),
            Trampoline::StreamDropWritable { ty, .. } => stream("stream-drop-writable", ty),
            Trampoline::FutureNew { ty, .. } => future("future-new", ty),
            Trampoline::FutureRead { ty, options, .. } => with(future("future-read", ty), "options", json!(options.as_u32())),
            Trampoline::FutureWrite { ty, options, .. } => with(future("future-write", ty), "options", json!(options.as_u32())),
            Trampoline::FutureCancelRead { ty, async_, .. } => with(future("future-cancel-read", ty), "async", json!(async_)),
            Trampoline::FutureCancelWrite { ty, async_, .. } => with(future("future-cancel-write", ty), "async", json!(async_)),
            Trampoline::FutureDropReadable { ty, .. } => future("future-drop-readable", ty),
            Trampoline::FutureDropWritable { ty, .. } => future("future-drop-writable", ty),
            Trampoline::ErrorContextNew { instance, options, ty } => {
                self.error_context_tables.borrow_mut().insert(ty.as_u32());
                with(simple("error-context-new", instance), "options", json!(options.as_u32()))
            }
            Trampoline::ErrorContextDebugMessage { instance, options, ty } => {
                self.error_context_tables.borrow_mut().insert(ty.as_u32());
                with(simple("error-context-debug-message", instance), "options", json!(options.as_u32()))
            }
            Trampoline::ErrorContextDrop { instance, ty } => {
                self.error_context_tables.borrow_mut().insert(ty.as_u32());
                simple("error-context-drop", instance)
            }
            // Fused adapters move resources between child components (#70).
            Trampoline::ResourceTransferOwn => json!({ "kind": "resource-transfer-own" }),
            Trampoline::ResourceTransferBorrow => json!({ "kind": "resource-transfer-borrow" }),
            Trampoline::PrepareCall { memory } => json!({ "kind": "prepare-call", "memory": memory.map(|m| m.as_u32()) }),
            Trampoline::SyncStartCall { callback } => json!({ "kind": "sync-start-call", "callback": callback.map(|c| c.as_u32()) }),
            Trampoline::AsyncStartCall { callback, post_return } => json!({
                "kind": "async-start-call", "callback": callback.map(|c| c.as_u32()), "postReturn": post_return.map(|p| p.as_u32()),
            }),
            Trampoline::FutureTransfer => json!({ "kind": "future-transfer" }),
            Trampoline::StreamTransfer => json!({ "kind": "stream-transfer" }),
            Trampoline::ErrorContextTransfer => json!({ "kind": "error-context-transfer" }),
            Trampoline::EnterSyncCall => json!({ "kind": "enter-sync-call" }),
            Trampoline::ExitSyncCall => json!({ "kind": "exit-sync-call" }),
            Trampoline::ThreadIndex { instance } => simple("thread-index", instance),
            Trampoline::ThreadNewIndirect { instance, start_func_table_idx, .. } => {
                with(simple("thread-new-indirect", instance), "table", json!(start_func_table_idx.as_u32()))
            }
            Trampoline::ThreadResumeLater { instance } => simple("thread-resume-later", instance),
            Trampoline::ThreadSuspend { instance, cancellable } => with(simple("thread-suspend", instance), "cancellable", json!(cancellable)),
            Trampoline::ThreadYield { instance, cancellable } => with(simple("thread-yield", instance), "cancellable", json!(cancellable)),
            Trampoline::ThreadSuspendThenResume { instance, cancellable } => {
                with(simple("thread-suspend-then-resume", instance), "cancellable", json!(cancellable))
            }
            Trampoline::ThreadYieldThenResume { instance, cancellable } => {
                with(simple("thread-yield-then-resume", instance), "cancellable", json!(cancellable))
            }
            Trampoline::ThreadSuspendThenPromote { instance, cancellable } => {
                with(simple("thread-suspend-then-promote", instance), "cancellable", json!(cancellable))
            }
            Trampoline::ThreadYieldThenPromote { instance, cancellable } => {
                with(simple("thread-yield-then-promote", instance), "cancellable", json!(cancellable))
            }
            _ => return None,
        })
    }

    fn resource_tables(&self) -> Vec<Value> {
        self
            .tables
            .borrow()
            .iter()
            .map(|&i| {
                let idx = TypeResourceTableIndex::from_u32(i);
                match &self.types[idx] {
                    TypeResourceTable::Concrete { .. } => {
                        let t = &self.types[idx];
                        let res = t.unwrap_concrete_ty();
                        json!({
                            "index": i, "resource": res.as_u32(), "instance": t.unwrap_concrete_instance().as_u32(),
                            "imported": self.component.defined_resource_index(res).is_none(),
                            // For imported (host-defined) resources: the runtime import naming it.
                            "import": self.component.imported_resources.get(res).map(|i| i.as_u32()),
                        })
                    }
                    TypeResourceTable::Abstract(_) => json!({ "index": i, "abstract": true }),
                }
            })
            .collect()
    }

    fn collect_export(&self, instance: Option<&str>, name: &str, idx: ExportIndex, out: &mut Vec<Value>) -> Result<()> {
        match &self.component.export_items[idx] {
            Export::LiftedFunction { ty, func, options } => out.push(json!({
                "instance": instance,
                "name": name,
                "func": self.core_def(func)?,
                "options": options.as_u32(),
                "type": self.func_type(*ty),
            })),
            Export::Instance { exports, .. } => {
                if instance.is_some() {
                    bail!("nested exported instances are not supported ({name})");
                }
                for (inner, inner_idx) in sorted_exports(exports.raw_iter()) {
                    self.collect_export(Some(name), &inner, inner_idx, out)?;
                }
            }
            // Types and modules carry no runtime behaviour for a host binding.
            Export::Type(_) | Export::ModuleStatic { .. } | Export::ModuleImport { .. } => {}
        }
        Ok(())
    }

    fn core_def(&self, def: &CoreDef) -> Result<Value> {
        Ok(match def {
            CoreDef::Export(e) => {
                let mut j = self.core_export(e)?;
                j.as_object_mut().unwrap().insert("kind".into(), json!("export"));
                j
            }
            CoreDef::Trampoline(t) => json!({ "kind": "trampoline", "index": t.as_u32() }),
            CoreDef::InstanceFlags(i) => json!({ "kind": "instance-flags", "index": i.as_u32() }),
            // The fused adapters' access to the current thread's `context.get`/`context.set` slots
            // (plan v5); other unsafe intrinsics are for Wasmtime's own compile-time builtins.
            CoreDef::UnsafeIntrinsic(u) if u.name().starts_with("context-") => json!({ "kind": "intrinsic", "name": u.name() }),
            CoreDef::UnsafeIntrinsic(u) => bail!("unsafe intrinsic {u:?} is not supported"),
            // The per-task "may block" flag (an i32 global). Wasmtime 48's fused adapters import
            // it even for synchronous component-to-component calls.
            CoreDef::TaskMayBlock => json!({ "kind": "task-may-block" }),
        })
    }

    /// Resolves an export to `{instance, name}`; index-based references are
    /// mapped back to the module's export name since Chicory links by name.
    fn core_export(&self, e: &CoreExport<EntityIndex>) -> Result<Value> {
        let name = match &e.item {
            ExportItem::Name(n) => n.clone(),
            ExportItem::Index(entity) => {
                let midx = *self
                    .instance_modules
                    .get(e.instance.as_u32() as usize)
                    .ok_or_else(|| anyhow!("reference to instance {} before it is created", e.instance.as_u32()))?;
                let module = &self.modules[midx].module;
                module
                    .exports
                    .iter()
                    .find(|(_, idx)| *idx == entity)
                    .map(|(atom, _)| module.strings[*atom].to_string())
                    .ok_or_else(|| anyhow!("core module {} does not export {entity:?}", midx.as_u32()))?
            }
        };
        let mut m = Map::new();
        m.insert("instance".into(), json!(e.instance.as_u32()));
        m.insert("name".into(), json!(name));
        Ok(Value::Object(m))
    }

    fn func_type(&self, ty: TypeFuncIndex) -> Value {
        let f = &self.types[ty];
        let params: Vec<Value> = self.types[f.params]
            .types
            .iter()
            .zip(f.param_names.iter())
            .map(|(t, n)| json!({ "name": n, "type": self.ty(t) }))
            .collect();
        let results: Vec<Value> = self.types[f.results].types.iter().map(|t| self.ty(t)).collect();
        json!({ "params": params, "results": results, "async": f.async_ })
    }

    /// Self-contained type descriptor: everything the canonical ABI needs
    /// (shape, field/case names) without referring back to type tables.
    fn ty(&self, t: &InterfaceType) -> Value {
        let k = |s: &str| json!({ "k": s });
        match t {
            InterfaceType::Bool => k("bool"),
            InterfaceType::S8 => k("s8"),
            InterfaceType::U8 => k("u8"),
            InterfaceType::S16 => k("s16"),
            InterfaceType::U16 => k("u16"),
            InterfaceType::S32 => k("s32"),
            InterfaceType::U32 => k("u32"),
            InterfaceType::S64 => k("s64"),
            InterfaceType::U64 => k("u64"),
            InterfaceType::Float32 => k("f32"),
            InterfaceType::Float64 => k("f64"),
            InterfaceType::Char => k("char"),
            InterfaceType::String => k("string"),
            InterfaceType::Record(i) => json!({
                "k": "record",
                "fields": self.types[*i].fields.iter().map(|f| json!({ "name": f.name, "type": self.ty(&f.ty) })).collect::<Vec<_>>(),
            }),
            InterfaceType::Variant(i) => json!({
                "k": "variant",
                "cases": self.types[*i].cases.iter().map(|(n, t)| json!({ "name": n, "type": t.as_ref().map(|t| self.ty(t)) })).collect::<Vec<_>>(),
            }),
            InterfaceType::List(i) => json!({ "k": "list", "element": self.ty(&self.types[*i].element) }),
            InterfaceType::Map(i) => {
                let m = &self.types[*i];
                json!({ "k": "map", "key": self.ty(&m.key), "value": self.ty(&m.value) })
            }
            InterfaceType::Tuple(i) => json!({ "k": "tuple", "types": self.types[*i].types.iter().map(|t| self.ty(t)).collect::<Vec<_>>() }),
            InterfaceType::Flags(i) => json!({ "k": "flags", "names": self.types[*i].names.iter().collect::<Vec<_>>() }),
            InterfaceType::Enum(i) => json!({ "k": "enum", "names": self.types[*i].names.iter().collect::<Vec<_>>() }),
            InterfaceType::Option(i) => json!({ "k": "option", "type": self.ty(&self.types[*i].ty) }),
            InterfaceType::Result(i) => {
                let r = &self.types[*i];
                json!({ "k": "result", "ok": r.ok.as_ref().map(|t| self.ty(t)), "err": r.err.as_ref().map(|t| self.ty(t)) })
            }
            InterfaceType::Own(i) => {
                self.tables.borrow_mut().insert(i.as_u32());
                json!({ "k": "own", "table": i.as_u32() })
            }
            InterfaceType::Borrow(i) => {
                self.tables.borrow_mut().insert(i.as_u32());
                json!({ "k": "borrow", "table": i.as_u32() })
            }
            InterfaceType::Stream(i) => {
                self.stream_tables.borrow_mut().insert(i.as_u32());
                json!({ "k": "stream", "table": i.as_u32() })
            }
            InterfaceType::Future(i) => {
                self.future_tables.borrow_mut().insert(i.as_u32());
                json!({ "k": "future", "table": i.as_u32() })
            }
            InterfaceType::ErrorContext(i) => {
                self.error_context_tables.borrow_mut().insert(i.as_u32());
                json!({ "k": "error-context", "table": i.as_u32() })
            }
            other => json!({ "k": "unsupported", "detail": format!("{other:?}") }),
        }
    }
}

fn is_transfer(t: &Trampoline) -> bool {
    matches!(t, Trampoline::StreamTransfer | Trampoline::FutureTransfer | Trampoline::ErrorContextTransfer)
}

fn entity_kind(ty: &EntityType) -> &'static str {
    match ty {
        EntityType::Function(_) => "func",
        EntityType::Table(_) => "table",
        EntityType::Memory(_) => "memory",
        EntityType::Global(_) => "global",
        EntityType::Tag(_) => "tag",
    }
}

/// Export names with their indices, sorted by name. Name maps iterate in hash order, and plan.json
/// must be deterministic (CI checks the committed fixtures; Gradle caches the decompose output).
fn sorted_exports<'a, K, T>(entries: impl Iterator<Item = (&'a K, &'a (ExportIndex, T))>) -> Vec<(String, ExportIndex)>
where
    K: ToString + ?Sized + 'a,
    T: 'a,
{
    let mut sorted: Vec<(String, ExportIndex)> = entries.map(|(name, (idx, _))| (name.to_string(), *idx)).collect();
    sorted.sort_by(|a, b| a.0.cmp(&b.0));
    sorted
}

/// Renumbers canonical options by first use: sorted exports, then trampolines, then any unused
/// ones in their original order. wasmtime-environ numbers options in translation order, which for
/// some components (e.g. an exported instance bundled from lifted functions) follows hash order,
/// so the raw indices would make plan.json differ between runs.
fn renumber_options(options: &mut [Value], exports: &mut [Value], trampolines: &mut [Value]) {
    let mut map: HashMap<u64, u64> = HashMap::new();
    let assign = |old: u64, map: &mut HashMap<u64, u64>| {
        let next = map.len() as u64;
        *map.entry(old).or_insert(next)
    };
    for v in exports.iter().chain(trampolines.iter()) {
        if let Some(old) = v.get("options").and_then(Value::as_u64) {
            assign(old, &mut map);
        }
    }
    for o in options.iter() {
        if let Some(old) = o.get("index").and_then(Value::as_u64) {
            assign(old, &mut map);
        }
    }
    for v in exports.iter_mut().chain(trampolines.iter_mut()) {
        if let Some(old) = v.get("options").and_then(Value::as_u64) {
            v["options"] = json!(map[&old]);
        }
    }
    for o in options.iter_mut() {
        if let Some(old) = o.get("index").and_then(Value::as_u64) {
            o["index"] = json!(map[&old]);
        }
    }
    options.sort_by_key(|o| o.get("index").and_then(Value::as_u64));
}

/// The message of every trap code a fused adapter can raise through the `trap` trampoline, indexed
/// by code (`null` for unused codes), so the runtime can report it like Wasmtime does.
fn trap_messages() -> Value {
    let codes: Vec<Value> = (0..=u8::MAX)
        .map(|code| wasmtime_environ::Trap::from_u8(code).map_or(Value::Null, |t| json!(t.to_string())))
        .collect();
    let used = codes.iter().rposition(|m| !m.is_null()).map_or(0, |i| i + 1);
    Value::Array(codes[..used].to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;

    fn fixture(name: &str) -> Vec<u8> {
        let dir = std::env::var_os("WASM2KT_FIXTURES")
            .filter(|v| !v.is_empty())
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| Path::new(env!("CARGO_MANIFEST_DIR")).join("../fixtures"));
        let path = dir.join(name);
        std::fs::read(&path).unwrap_or_else(|e| panic!("reading {}: {e}", path.display()))
    }

    /// plan.json must not depend on hash iteration order (committed fixtures, Gradle build cache).
    #[test]
    fn plans_are_deterministic() {
        for name in ["res-edge.wasm", "roundtrip.wasm", "host-res.wasm", "types.wasm", "composed-str.wasm", "async-stream.wasm", "map-type.wasm"] {
            let bytes = fixture(name);
            let first = decompose(&bytes).unwrap().0;
            for _ in 0..5 {
                assert_eq!(first, decompose(&bytes).unwrap().0, "{name}: plan changed between runs");
            }
        }
    }

    /// Child components with their own memories passing strings and lists: the fused adapters
    /// need multi-memory and transcoders, and used to panic the decomposer (#47).
    #[test]
    fn composed_components_with_multi_memory_adapters_decompose() {
        let (plan, modules) = decompose(&fixture("composed-str.wasm")).unwrap();
        let trampolines = plan["trampolines"].as_array().unwrap();
        let kinds: BTreeSet<&str> = trampolines.iter().map(|t| t["kind"].as_str().unwrap()).collect();
        assert_eq!(kinds, BTreeSet::from(["trap", "transcode"]), "{trampolines:?}");
        let ops: BTreeSet<&str> = trampolines.iter().filter_map(|t| t["op"].as_str()).collect();
        assert_eq!(ops.len(), 12, "every transcode op should be exercised: {ops:?}");
        // The adapter module imports both children's memories.
        let memories = |m: &Value| m["imports"].as_array().unwrap().iter().filter(|i| i["kind"] == "memory").count();
        assert!(plan["modules"].as_array().unwrap().iter().any(|m| memories(m) == 2));
        assert_eq!(modules.len(), plan["modules"].as_array().unwrap().len());
    }

    /// An async component (#16): its callbacks, async built-ins and stream / future tables are in the plan.
    #[test]
    fn async_components_decompose() {
        assert!(uses_async(&fixture("async-stream.wasm")).unwrap());
        assert!(!uses_async(&fixture("composed-str.wasm")).unwrap());
        let (plan, _) = decompose(&fixture("async-stream.wasm")).unwrap();
        let kinds: BTreeSet<&str> = plan["trampolines"].as_array().unwrap().iter().map(|t| t["kind"].as_str().unwrap()).collect();
        for k in ["task-return", "stream-new", "stream-write", "future-read", "waitable-set-new", "waitable-join"] {
            assert!(kinds.contains(k), "{k} missing from {kinds:?}");
        }
        assert!(!kinds.contains("unsupported"), "{kinds:?}");
        let callbacks = plan["initializers"].as_array().unwrap().iter().filter(|i| i["op"] == "extract-callback").count();
        assert_eq!(callbacks, 3);
        assert_eq!(plan["streamTables"].as_array().unwrap().len(), 1);
        assert_eq!(plan["futureTables"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn options_are_numbered_by_first_use() {
        let mut options = vec![json!({ "index": 0 }), json!({ "index": 1 }), json!({ "index": 2 })];
        let mut exports = vec![json!({ "name": "a", "options": 2 }), json!({ "name": "b", "options": 0 })];
        let mut trampolines = vec![json!({ "index": 0, "options": 2 })];
        renumber_options(&mut options, &mut exports, &mut trampolines);
        assert_eq!(exports[0]["options"], 0);
        assert_eq!(exports[1]["options"], 1);
        assert_eq!(trampolines[0]["options"], 0);
        let indices: Vec<_> = options.iter().map(|o| o["index"].as_u64().unwrap()).collect();
        assert_eq!(indices, vec![0, 1, 2]);
    }

    #[test]
    fn exports_are_sorted_by_name() {
        let entries = [("b".to_string(), (ExportIndex::from_u32(1), ())), ("a".to_string(), (ExportIndex::from_u32(0), ()))];
        let sorted = sorted_exports(entries.iter().map(|(k, v)| (k, v)));
        assert_eq!(sorted.iter().map(|(n, _)| n.as_str()).collect::<Vec<_>>(), vec!["a", "b"]);
    }

    #[test]
    fn task_return_rejects_borrow_and_accepts_own() {
        fn component_with_types_and_task_return(type_entries: &[&[u8]], result_type_idx: u8) -> Vec<u8> {
            fn push_section(out: &mut Vec<u8>, id: u8, payload: &[u8]) {
                out.push(id);
                let mut n = payload.len();
                loop {
                    let b = (n & 0x7f) as u8;
                    n >>= 7;
                    out.push(if n == 0 { b } else { b | 0x80 });
                    if n == 0 {
                        break;
                    }
                }
                out.extend_from_slice(payload);
            }
            let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
            // Section 1 (Core Module): exports `(memory 1)` as `"m"` for `task.return` memory option.
            push_section(
                &mut out,
                1,
                &[
                    0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
                    0x05, 0x03, 0x01, 0x00, 0x01,
                    0x07, 0x05, 0x01, 0x01, b'm', 0x02, 0x00,
                ],
            );
            // Section 2 (Core Instance): instantiate module 0.
            push_section(&mut out, 2, &[0x01, 0x00, 0x00, 0x00]);
            // Section 6 (Alias): core export memory `"m"` from core instance 0 as core memory 0.
            push_section(&mut out, 6, &[0x01, 0x00, 0x02, 0x01, 0x00, 0x01, b'm']);
            let mut type_sec = vec![type_entries.len() as u8];
            for entry in type_entries {
                type_sec.extend_from_slice(entry);
            }
            push_section(&mut out, 7, &type_sec);
            // Section 8 (Canonical): count=1, TaskReturn(0x09), result=Some(0x00) Type(idx), 1 option Memory(0).
            push_section(&mut out, 8, &[0x01, 0x09, 0x00, result_type_idx, 0x01, 0x03, 0x00]);
            out
        }

        // type 0: resource (rep i32); type 1: borrow<0>
        let direct_borrow = component_with_types_and_task_return(&[&[0x3f, 0x7f, 0x00], &[0x68, 0x00]], 1);
        let err = decompose(&direct_borrow).unwrap_err();
        assert!(err.to_string().contains("`task.return` result cannot contain a `borrow` type"), "got {err}");

        // Wrapped borrow types: tuple, record, variant, list, option, result, future, and stream.
        let nested_cases: [(&str, &[u8]); 8] = [
            ("tuple", &[0x6f, 0x02, 0x79, 0x01]),
            ("record", &[0x72, 0x01, 0x01, b'a', 0x01]),
            ("variant", &[0x71, 0x01, 0x01, b'c', 0x01, 0x01, 0x00]),
            ("list", &[0x70, 0x01]),
            ("option", &[0x6b, 0x01]),
            ("result", &[0x6a, 0x00, 0x01, 0x01]),
            ("future", &[0x65, 0x01, 0x01]),
            ("stream", &[0x66, 0x01, 0x01]),
        ];
        for (label, entry) in nested_cases {
            let bytes = component_with_types_and_task_return(&[&[0x3f, 0x7f, 0x00], &[0x68, 0x00], entry], 2);
            let err_nested = decompose(&bytes).unwrap_err();
            assert!(
                err_nested.to_string().contains("`task.return` result cannot contain a `borrow` type"),
                "{label}: got {err_nested}",
            );
        }

        // type 0: resource (rep i32); type 1: own<0>
        let direct_own = component_with_types_and_task_return(&[&[0x3f, 0x7f, 0x00], &[0x69, 0x00]], 1);
        assert!(decompose(&direct_own).is_ok());
    }

    #[test]
    fn uses_async_detects_stream_future_and_error_context_types_in_sync_components() {
        fn push_section(out: &mut Vec<u8>, id: u8, payload: &[u8]) {
            out.push(id);
            let mut n = payload.len();
            loop {
                let b = (n & 0x7f) as u8;
                n >>= 7;
                out.push(if n == 0 { b } else { b | 0x80 });
                if n == 0 {
                    break;
                }
            }
            out.extend_from_slice(payload);
        }

        fn component_with_types(type_entries: &[&[u8]]) -> Vec<u8> {
            let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
            let mut type_sec = vec![type_entries.len() as u8];
            for entry in type_entries {
                type_sec.extend_from_slice(entry);
            }
            push_section(&mut out, 7, &type_sec);
            out
        }

        // Pure sync types remain non-async.
        let sync_cases: [(&str, &[&[u8]]); 5] = [
            ("sync func u32 -> u32", &[&[0x40, 0x01, 0x01, b'x', 0x79, 0x00, 0x79]]),
            ("sync record", &[&[0x72, 0x01, 0x01, b'a', 0x79]]),
            ("sync variant", &[&[0x71, 0x01, 0x01, b'c', 0x01, 0x79, 0x00]]),
            ("sync resource + own + borrow", &[&[0x3f, 0x7f, 0x00], &[0x69, 0x00], &[0x68, 0x00]]),
            ("sync instance type", &[&[0x42, 0x01, 0x01, 0x40, 0x00, 0x01, 0x00]]),
        ];
        for (label, entries) in sync_cases {
            assert!(!uses_async(&component_with_types(entries)).unwrap(), "{label} should be sync");
        }

        // Async handle types (direct and nested) make uses_async return true even without async functions or built-ins.
        let async_cases: &[(&str, &[&[u8]])] = &[
            ("stream<u32>", &[&[0x66, 0x01, 0x79]]),
            ("bare stream", &[&[0x66, 0x00]]),
            ("future<u32>", &[&[0x65, 0x01, 0x79]]),
            ("bare future", &[&[0x65, 0x00]]),
            ("error-context defined", &[&[0x64]]),
            ("sync func param error-context", &[&[0x40, 0x01, 0x01, b'e', 0x64, 0x01, 0x00]]),
            ("sync func result error-context", &[&[0x40, 0x00, 0x00, 0x64]]),
            ("record with error-context", &[&[0x72, 0x01, 0x01, b'e', 0x64]]),
            ("variant with error-context", &[&[0x71, 0x01, 0x01, b'e', 0x01, 0x64, 0x00]]),
            ("list<error-context>", &[&[0x70, 0x64]]),
            ("fixed-length-list<error-context, 2>", &[&[0x67, 0x64, 0x02]]),
            ("map<string, error-context>", &[&[0x63, 0x73, 0x64]]),
            ("map<error-context, u32>", &[&[0x63, 0x64, 0x79]]),
            ("tuple<u32, error-context>", &[&[0x6f, 0x02, 0x79, 0x64]]),
            ("option<error-context>", &[&[0x6b, 0x64]]),
            ("result<error-context>", &[&[0x6a, 0x01, 0x64, 0x00]]),
            ("result<_, error-context>", &[&[0x6a, 0x00, 0x01, 0x64]]),
            ("record wrapping stream<u32>", &[&[0x66, 0x01, 0x79], &[0x72, 0x01, 0x01, b's', 0x00]]),
            ("option wrapping future<u32>", &[&[0x65, 0x01, 0x79], &[0x6b, 0x00]]),
            ("component type declaring stream<u32>", &[&[0x41, 0x01, 0x01, 0x66, 0x01, 0x79]]),
            ("instance type declaring future<u32>", &[&[0x42, 0x01, 0x01, 0x65, 0x01, 0x79]]),
            // ComponentTypeDeclaration::Export { name: "e", ty: Value(Primitive(ErrorContext)) }
            ("component type exporting error-context value", &[&[0x41, 0x01, 0x04, 0x00, 0x01, b'e', 0x02, 0x64]]),
            // ComponentTypeDeclaration::Import { name: "e", ty: Value(Primitive(ErrorContext)) }
            ("component type importing error-context value", &[&[0x41, 0x01, 0x03, 0x00, 0x01, b'e', 0x02, 0x64]]),
            // InstanceTypeDeclaration::Export { name: "e", ty: Value(Primitive(ErrorContext)) }
            ("instance type exporting error-context value", &[&[0x42, 0x01, 0x04, 0x00, 0x01, b'e', 0x02, 0x64]]),
        ];
        for (label, entries) in async_cases {
            assert!(uses_async(&component_with_types(entries)).unwrap(), "{label} should require async ABI");
        }

        // Nested child component (section 4) with a stream type also triggers uses_async.
        let child = component_with_types(&[&[0x66, 0x01, 0x79]]);
        let mut parent_with_child = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
        push_section(&mut parent_with_child, 4, &child);
        assert!(uses_async(&parent_with_child).unwrap(), "nested child component stream should require async ABI");

        // Top-level component import of an error-context value (section 10) triggers uses_async.
        let mut import_err_ctx = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
        push_section(&mut import_err_ctx, 10, &[0x01, 0x00, 0x01, b'e', 0x02, 0x64]);
        assert!(uses_async(&import_err_ctx).unwrap(), "component value import of error-context should require async ABI");

        // Full valid sync-only component exporting pass-stream(s: stream<u32>) -> stream<u32>
        // and pass-future(f: future<u32>) -> future<u32>, with no async lift/lower or async built-ins.
        let mut sync_passthrough = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
        // Core module exporting (func (export "id") (param i32) (result i32) (local.get 0)).
        let core_mod: &[u8] = &[
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            // type section: 1 func (i32) -> i32
            0x01, 0x06, 0x01, 0x60, 0x01, 0x7f, 0x01, 0x7f,
            // func section: 1 func of type 0
            0x03, 0x02, 0x01, 0x00,
            // export section: "id" -> func 0
            0x07, 0x06, 0x01, 0x02, b'i', b'd', 0x00, 0x00,
            // code section: local.get 0; end
            0x0a, 0x06, 0x01, 0x04, 0x00, 0x20, 0x00, 0x0b,
        ];
        push_section(&mut sync_passthrough, 1, core_mod);
        // Core instance 0 = instantiate core module 0.
        push_section(&mut sync_passthrough, 2, &[0x01, 0x00, 0x00, 0x00]);
        // Alias core export func "id" from core instance 0 -> core func 0.
        push_section(&mut sync_passthrough, 6, &[0x01, 0x00, 0x00, 0x01, 0x00, 0x02, b'i', b'd']);
        // Component types:
        //   0: stream<u32>
        //   1: future<u32>
        //   2: sync func(s: type 0) -> type 0
        //   3: sync func(f: type 1) -> type 1
        push_section(
            &mut sync_passthrough,
            7,
            &[
                0x04,
                0x66, 0x01, 0x79,
                0x65, 0x01, 0x79,
                0x40, 0x01, 0x01, b's', 0x00, 0x00, 0x00,
                0x40, 0x01, 0x01, b'f', 0x01, 0x00, 0x01,
            ],
        );
        // Canonical section: 2 sync lifts (no options).
        push_section(
            &mut sync_passthrough,
            8,
            &[
                0x02,
                0x00, 0x00, 0x00, 0x00, 0x02,
                0x00, 0x00, 0x00, 0x00, 0x03,
            ],
        );
        // Export section: "pass-stream" -> func 0, "pass-future" -> func 1.
        push_section(
            &mut sync_passthrough,
            11,
            &[
                0x02,
                0x00, 0x0b, b'p', b'a', b's', b's', b'-', b's', b't', b'r', b'e', b'a', b'm', 0x01, 0x00, 0x00,
                0x00, 0x0b, b'p', b'a', b's', b's', b'-', b'f', b'u', b't', b'u', b'r', b'e', 0x01, 0x01, 0x00,
            ],
        );

        assert!(uses_async(&sync_passthrough).unwrap());
        let (plan, _) = decompose(&sync_passthrough).unwrap();
        assert_eq!(plan["trampolines"].as_array().unwrap().len(), 0);
        assert_eq!(plan["streamTables"].as_array().unwrap().len(), 1);
        assert_eq!(plan["futureTables"].as_array().unwrap().len(), 1);
        assert!(plan["exports"].as_array().unwrap().iter().all(|e| e["type"]["async"] == false));
        assert!(wit_json(&sync_passthrough).is_ok());
    }

    #[test]
    fn map_type_decomposes_and_validates_key_and_value_constraints() {
        let (plan, _) = decompose(&fixture("map-type.wasm")).unwrap();
        assert_eq!(plan["version"], 6);
        let exports = plan["exports"].as_array().unwrap();
        let echo_str_u32 = exports.iter().find(|e| e["name"] == "echo-str-u32").unwrap();
        assert_eq!(
            echo_str_u32["type"]["params"][0]["type"],
            json!({ "k": "map", "key": { "k": "string" }, "value": { "k": "u32" } })
        );
        let echo_nested = exports.iter().find(|e| e["name"] == "echo-nested").unwrap();
        assert_eq!(
            echo_nested["type"]["results"][0],
            json!({
                "k": "map",
                "key": { "k": "string" },
                "value": { "k": "map", "key": { "k": "string" }, "value": { "k": "list", "element": { "k": "u8" } } }
            })
        );

        let (fll_plan, _) = decompose(&fixture("fixed-length-list.wasm")).unwrap();
        let take_export = fll_plan["exports"].as_array().unwrap().iter().find(|e| e["name"] == "take").unwrap();
        assert_eq!(take_export["type"]["params"][0]["type"]["k"], "unsupported");

        fn component_with_types(type_entries: &[&[u8]]) -> Vec<u8> {
            fn push_section(out: &mut Vec<u8>, id: u8, payload: &[u8]) {
                out.push(id);
                let mut n = payload.len();
                loop {
                    let b = (n & 0x7f) as u8;
                    n >>= 7;
                    out.push(if n == 0 { b } else { b | 0x80 });
                    if n == 0 {
                        break;
                    }
                }
                out.extend_from_slice(payload);
            }
            let mut out = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
            let mut type_sec = vec![type_entries.len() as u8];
            for entry in type_entries {
                type_sec.extend_from_slice(entry);
            }
            push_section(&mut out, 7, &type_sec);
            out
        }

        // Valid primitive key alias: type 0 = string (0x73), type 1 = map<0, u8 (0x7d)> (0x63)
        let valid_alias_key = component_with_types(&[&[0x73], &[0x63, 0x00, 0x7d]]);
        assert!(decompose(&valid_alias_key).is_ok());

        // Invalid float key: map<f32 (0x76), u8 (0x7d)>
        let invalid_f32_key = component_with_types(&[&[0x63, 0x76, 0x7d]]);
        let err = decompose(&invalid_f32_key).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");

        // Invalid error-context key: map<error-context (0x64), u8 (0x7d)>
        let invalid_errctx_key = component_with_types(&[&[0x63, 0x64, 0x7d]]);
        let err = decompose(&invalid_errctx_key).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");

        // Invalid aliased float key: type 0 = f64 (0x75), type 1 = map<0, u8>
        let invalid_alias_key = component_with_types(&[&[0x75], &[0x63, 0x00, 0x7d]]);
        let err = decompose(&invalid_alias_key).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");

        // Invalid compound key: type 0 = list<u8>, type 1 = map<0, u8>
        let invalid_list_key = component_with_types(&[&[0x70, 0x7d], &[0x63, 0x00, 0x7d]]);
        let err = decompose(&invalid_list_key).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");

        // Invalid value containing own resource: type 0 = resource, type 1 = own<0>, type 2 = map<u32, 1>
        let invalid_own_val = component_with_types(&[&[0x3f, 0x7f, 0x00], &[0x69, 0x00], &[0x63, 0x79, 0x01]]);
        let err = decompose(&invalid_own_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid value containing error-context (primitive 0x64): map<string, error-context>
        let invalid_errctx_val = component_with_types(&[&[0x63, 0x73, 0x64]]);
        let err = decompose(&invalid_errctx_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid value containing nested option<error-context>: type 0 = option<error-context>, type 1 = map<string, 0>
        let invalid_opt_errctx_val = component_with_types(&[&[0x6b, 0x64], &[0x63, 0x73, 0x00]]);
        let err = decompose(&invalid_opt_errctx_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid value containing future: type 0 = future<u8>, type 1 = map<string, 0>
        let invalid_future_val = component_with_types(&[&[0x65, 0x01, 0x7d], &[0x63, 0x73, 0x00]]);
        let err = decompose(&invalid_future_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid unexported local map inside ComponentType::Instance (0x42):
        // decl count = 1, InstanceTypeDeclaration::Type (0x01), map<f32, u8> (0x63, 0x76, 0x7d)
        let invalid_local_instance_map = component_with_types(&[&[0x42, 0x01, 0x01, 0x63, 0x76, 0x7d]]);
        let err = decompose(&invalid_local_instance_map).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");

        // Invalid value containing stream<u8>: type 0 = stream<u8> (0x66, 0x01, 0x7d), type 1 = map<string, 0>
        let invalid_stream_val = component_with_types(&[&[0x66, 0x01, 0x7d], &[0x63, 0x73, 0x00]]);
        let err = decompose(&invalid_stream_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid value containing borrow resource: type 0 = resource, type 1 = borrow<0> (0x68, 0x00), type 2 = map<u32, 1>
        let invalid_borrow_val = component_with_types(&[&[0x3f, 0x7f, 0x00], &[0x68, 0x00], &[0x63, 0x79, 0x01]]);
        let err = decompose(&invalid_borrow_val).unwrap_err();
        assert!(err.to_string().contains("map value type cannot contain a handle"), "got {err}");

        // Invalid unexported local map inside ComponentType::Component (0x41) using ComponentAlias::Outer:
        // type 0 = f32 (0x76)
        // type 1 = ComponentType::Component (0x41) with 2 decls:
        //   Alias::Outer Type count=1 index=0 (0x02, 0x03, 0x02, 0x01, 0x00) -> local type 0 = f32
        //   Type map<local 0, u8> (0x01, 0x63, 0x00, 0x7d)
        let invalid_local_component_outer_map =
            component_with_types(&[&[0x76], &[0x41, 0x02, 0x02, 0x03, 0x02, 0x01, 0x00, 0x01, 0x63, 0x00, 0x7d]]);
        let err = decompose(&invalid_local_component_outer_map).unwrap_err();
        assert!(err.to_string().contains("invalid map key type"), "got {err}");
    }

    #[test]
    fn decompose_component_matches_committed_fixtures() {
        let dir = std::env::var_os("WASM2KT_FIXTURES")
            .filter(|v| !v.is_empty())
            .map(std::path::PathBuf::from)
            .unwrap_or_else(|| Path::new(env!("CARGO_MANIFEST_DIR")).join("../fixtures"));
        let decomposed_dir = dir.join("decomposed");
        let mut count = 0;
        for entry in std::fs::read_dir(&decomposed_dir).unwrap() {
            let entry = entry.unwrap();
            if !entry.file_type().unwrap().is_dir() {
                continue;
            }
            let name = entry.file_name().to_string_lossy().into_owned();
            let wasm_path = dir.join(format!("{name}.wasm"));
            let out = decompose_component(&std::fs::read(&wasm_path).unwrap()).unwrap();

            let expected_plan = std::fs::read_to_string(entry.path().join("plan.json")).unwrap();
            assert_eq!(out.plan_json, expected_plan, "{name}: plan.json mismatch");

            let wit_path = entry.path().join("wit.json");
            let wit_err_path = entry.path().join("wit-error.txt");
            if wit_path.exists() {
                let expected_wit = std::fs::read_to_string(&wit_path).unwrap();
                assert_eq!(out.wit_json.as_deref(), Some(expected_wit.as_str()), "{name}: wit.json mismatch");
                assert!(out.wit_error.is_none(), "{name}: unexpected wit_error");
            } else if wit_err_path.exists() {
                let expected_err = std::fs::read_to_string(&wit_err_path).unwrap();
                assert!(out.wit_json.is_none(), "{name}: unexpected wit_json");
                assert_eq!(format!("{}\n", out.wit_error.unwrap()), expected_err, "{name}: wit-error.txt mismatch");
            }

            for (file, bytes) in &out.modules {
                let expected_bytes = std::fs::read(entry.path().join(file)).unwrap();
                assert_eq!(bytes, &expected_bytes, "{name}/{file}: bytes mismatch");
            }
            count += 1;
        }
        assert!(count >= 16, "expected at least 16 decomposed fixtures, checked {count}");
    }

    #[test]
    fn relaxed_simd_component_decomposes() {
        // Minimal valid component wrapping one core module with `f32x4.relaxed_madd` (0xFD 0x105).
        let component: &[u8] = &[
            0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01, 0x25, 0x00, 0x61, 0x73, 0x6d,
            0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x01, 0x60, 0x03, 0x7b, 0x7b, 0x7b, 0x01, 0x7b,
            0x03, 0x02, 0x01, 0x00, 0x0a, 0x0d, 0x01, 0x0b, 0x00, 0x20, 0x00, 0x20, 0x01, 0x20,
            0x02, 0xfd, 0x85, 0x02, 0x0b,
        ];
        let (_plan, modules) = decompose(component).expect("Relaxed SIMD component should decompose (ADR-0028)");
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "core0.wasm");
    }

    #[test]
    fn extended_const_component_decomposes() {
        // Minimal valid component wrapping one core module whose globals, active data offset,
        // and active elem offset use extended constant expressions (`i32.{add,sub,mul}` and
        // `i64.{add,sub,mul}`).
        let mut core_mod = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
        fn push_sec(out: &mut Vec<u8>, id: u8, payload: &[u8]) {
            out.push(id);
            let mut n = payload.len();
            loop {
                let b = (n & 0x7f) as u8;
                n >>= 7;
                out.push(if n == 0 { b } else { b | 0x80 });
                if n == 0 {
                    break;
                }
            }
            out.extend_from_slice(payload);
        }
        // type 0: () -> ()
        push_sec(&mut core_mod, 1, &[0x01, 0x60, 0x00, 0x00]);
        // func 0: type 0
        push_sec(&mut core_mod, 3, &[0x01, 0x00]);
        // table 0: funcref min=8
        push_sec(&mut core_mod, 4, &[0x01, 0x70, 0x00, 0x08]);
        // memory 0: min=1
        push_sec(&mut core_mod, 5, &[0x01, 0x00, 0x01]);
        // globals:
        //   g0: const i32 = (10 + 5) * 2 - 4
        //   g1: const i64 = (20 - 6) * 3 + 1
        push_sec(
            &mut core_mod,
            6,
            &[
                0x02, // count = 2
                0x7f, 0x00, 0x41, 0x0a, 0x41, 0x05, 0x6a, 0x41, 0x02, 0x6c, 0x41, 0x04, 0x6b, 0x0b,
                0x7e, 0x00, 0x42, 0x14, 0x42, 0x06, 0x7d, 0x42, 0x03, 0x7e, 0x42, 0x01, 0x7c, 0x0b,
            ],
        );
        // elem 0: active table 0 offset (1 + 2) [func 0]
        push_sec(&mut core_mod, 9, &[0x01, 0x00, 0x41, 0x01, 0x41, 0x02, 0x6a, 0x0b, 0x01, 0x00]);
        // code 0: empty body
        push_sec(&mut core_mod, 10, &[0x01, 0x02, 0x00, 0x0b]);
        // data 0: active mem 0 offset (4 * 4) "ok"
        push_sec(&mut core_mod, 11, &[0x01, 0x00, 0x41, 0x04, 0x41, 0x04, 0x6c, 0x0b, 0x02, b'o', b'k']);

        let mut component = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00];
        push_sec(&mut component, 1, &core_mod);
        let (_plan, modules) = decompose(&component).expect("Extended-const component should decompose (#339)");
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "core0.wasm");
    }

    #[test]
    fn exception_handling_component_decomposes() {
        let mut core_mod = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
        // type 0: () -> ()
        core_mod.extend_from_slice(&[0x01, 0x04, 0x01, 0x60, 0x00, 0x00]);
        // func 0: type 0
        core_mod.extend_from_slice(&[0x03, 0x02, 0x01, 0x00]);
        // tag 0: attr 0, type 0
        core_mod.extend_from_slice(&[0x0d, 0x03, 0x01, 0x00, 0x00]);
        // code 0: block; try_table (catch 0 0) throw 0 end; end; end
        core_mod.extend_from_slice(&[
            0x0a, 0x10, 0x01, 0x0e, 0x00,
            0x02, 0x40,
            0x1f, 0x40, 0x01, 0x00, 0x00, 0x00,
            0x08, 0x00,
            0x0b,
            0x0b,
            0x0b,
        ]);

        let mut component = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01];
        component.push(core_mod.len() as u8);
        component.extend_from_slice(&core_mod);
        let (_plan, modules) =
            decompose(&component).expect("Standard Wasm 3.0 exception-handling component should decompose (#341)");
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "core0.wasm");
    }

    #[test]
    fn standard_wasm3_tail_call_component_decomposes() {
        // Core module with return_call (0x12) and return_call_indirect (0x13) (#340, ADR-0032).
        let mut core_mod = vec![0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00];
        // type 0: () -> ()
        core_mod.extend_from_slice(&[0x01, 0x04, 0x01, 0x60, 0x00, 0x00]);
        // func 0, func 1: type 0
        core_mod.extend_from_slice(&[0x03, 0x03, 0x02, 0x00, 0x00]);
        // table 0: funcref min 1
        core_mod.extend_from_slice(&[0x04, 0x04, 0x01, 0x70, 0x00, 0x01]);
        // code 0: return_call 1; end
        // code 1: i32.const 0; return_call_indirect 0 0; end
        core_mod.extend_from_slice(&[
            0x0a, 0x0e, 0x02,
            0x04, 0x00, 0x12, 0x01, 0x0b,
            0x07, 0x00, 0x41, 0x00, 0x13, 0x00, 0x00, 0x0b,
        ]);

        let mut component = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01];
        component.push(core_mod.len() as u8);
        component.extend_from_slice(&core_mod);
        let (_plan, modules) =
            decompose(&component).expect("Standard Wasm 3.0 tail-call component should decompose (#340)");
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "core0.wasm");
    }

    #[test]
    fn decomposes_function_references_component() {
        // Core module using typed function reference `(ref null 0)`, typed table initializer,
        // `ref.as_non_null`, `call_ref`, and `return_call_ref` (#343).
        let core_mod: &[u8] = &[
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            // Type section:
            //   type 0 = (func (param i32) (result i32))
            //   type 1 = (func (param (ref null 0) i32) (result i32))
            0x01, 0x0d, 0x02,
            0x60, 0x01, 0x7f, 0x01, 0x7f,
            0x60, 0x02, 0x63, 0x00, 0x7f, 0x01, 0x7f,
            // Function section: func 0: type 0, func 1: type 1, func 2: type 1
            0x03, 0x04, 0x03, 0x00, 0x01, 0x01,
            // Table section: table 0: (ref 0) 1..1 initialized with (ref.func 0)
            0x04, 0x0b, 0x01,
            0x40, 0x00, 0x64, 0x00, 0x01, 0x01, 0x01, 0xd2, 0x00, 0x0b,
            // Code section:
            //   func 0: local.get 0; end
            //   func 1: local.get 1; local.get 0; ref.as_non_null; call_ref 0; end
            //   func 2: local.get 1; local.get 0; return_call_ref 0; end
            0x0a, 0x19, 0x03,
            0x04, 0x00, 0x20, 0x00, 0x0b,
            0x09, 0x00, 0x20, 0x01, 0x20, 0x00, 0xd4, 0x14, 0x00, 0x0b,
            0x08, 0x00, 0x20, 0x01, 0x20, 0x00, 0x15, 0x00, 0x0b,
        ];
        let mut component = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01];
        component.push(core_mod.len() as u8);
        component.extend_from_slice(core_mod);
        let (_plan, modules) = decompose(&component)
            .expect("Standard Wasm 3.0 function-references component should decompose (#343)");
        assert_eq!(modules.len(), 1);
        assert_eq!(modules[0].0, "core0.wasm");
    }

    #[test]
    fn wasm3_feature_flags_match_implemented_subset() {
        let features = decompose_features();
        assert!(features.contains(WasmFeatures::WASM2));
        assert!(features.contains(WasmFeatures::MULTI_MEMORY));
        assert!(features.contains(WasmFeatures::RELAXED_SIMD));
        assert!(features.contains(WasmFeatures::EXTENDED_CONST));
        assert!(features.contains(WasmFeatures::EXCEPTIONS));
        assert!(features.contains(WasmFeatures::TAIL_CALL));
        assert!(features.contains(WasmFeatures::FUNCTION_REFERENCES));
        assert!(features.contains(WasmFeatures::COMPONENT_MODEL));
        assert!(!features.contains(WasmFeatures::LEGACY_EXCEPTIONS));

        // Unimplemented Core Wasm 3.0 proposals remain disabled until promoted (#342, #344).
        assert!(!features.contains(WasmFeatures::MEMORY64));
        assert!(!features.contains(WasmFeatures::GC));
        // Threads is outside published Core Wasm 3.0 even though wasmparser's draft WASM3 sets it.
        assert!(!features.contains(WasmFeatures::THREADS));
    }

    #[test]
    fn unimplemented_wasm3_features_are_rejected_by_decomposer() {
        fn wrap_core_module(core_mod: &[u8]) -> Vec<u8> {
            let mut component = vec![0x00, 0x61, 0x73, 0x6d, 0x0d, 0x00, 0x01, 0x00, 0x01];
            let mut n = core_mod.len();
            loop {
                let b = (n & 0x7f) as u8;
                n >>= 7;
                component.push(if n == 0 { b } else { b | 0x80 });
                if n == 0 {
                    break;
                }
            }
            component.extend_from_slice(core_mod);
            component
        }

        fn assert_rejected_until_flag(core_mod: &[u8], required_flag: WasmFeatures, label: &str) {
            // Confirm the core module itself is valid once its target proposal flag is enabled,
            // so the decompose() rejection below proves feature gating rather than a binary typo.
            Validator::new_with_features(core_wasm_features() | required_flag)
                .validate_all(core_mod)
                .unwrap_or_else(|e| panic!("{label} test module should validate with {required_flag:?}: {e}"));
            let err = decompose(&wrap_core_module(core_mod))
                .expect_err(&format!("{label} component must be rejected until {required_flag:?} is enabled"));
            assert!(
                !err.to_string().is_empty(),
                "{label} rejection error should be non-empty",
            );
        }

        // Core module declaring a 64-bit memory (flags 0x04) — memory64 (#342).
        let memory64_core: &[u8] = &[
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x05, 0x03, 0x01, 0x04, 0x01,
        ];
        assert_rejected_until_flag(memory64_core, WasmFeatures::MEMORY64, "memory64 (#342)");

        // Core module declaring a GC struct type `(type (struct))` — wasm-gc (#344).
        let gc_struct_core: &[u8] = &[
            0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00,
            0x01, 0x03, 0x01, 0x5f, 0x00,
        ];
        assert_rejected_until_flag(gc_struct_core, WasmFeatures::GC, "wasm-gc (#344)");
    }
}

