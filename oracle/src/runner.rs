//! Wasmtime 48 execution engine, host mock protocol, and ADR-0010/0011 compatibility layer.

use std::collections::HashMap;
use std::path::Path;

use serde_json::{Map, Value};
use wasmtime::component::types::ComponentItem;
use wasmtime::component::{
    Component, Func, Instance, Linker, ResourceAny, ResourceDynamic, ResourceType, Type, Val,
};
use wasmtime::error::Context;
use wasmtime::{
    bail, AsContextMut, Config, Engine, Error as WtError, Result, Store, StoreContextMut,
};

use crate::normalize::normalize_val;
use crate::scenario::{expand_value, HostMockSpec, ScenarioFile, SessionSpec, Step};

pub struct StoreData {
    pub host_mock: HostMockSpec,
    pub host_events: Vec<String>,
    pub last_host_exception: Option<String>,
    pub resources: HashMap<i32, ResourceAny>,
    pub next_handle: i32,
    pub imported_resource_types: Vec<ResourceType>,
    /// ADR-0010 workaround: temporary own handles standing in for host borrows during a call.
    pub lent_host_resources: Vec<ResourceAny>,
    /// Maps synthetic temporary own reps (created for host borrows) back to the real host rep.
    pub lent_host_reps: HashMap<u32, u32>,
    pub next_lent_rep: u32,
    pub moved_handles: Vec<(i32, ResourceAny)>,
    pub borrowed_handles: Vec<i32>,
    // Common mock state (host-res and same-name).
    pub next_host_obj_id: u32,
    pub blobs: HashMap<u32, Vec<u8>>,
    pub tickets: HashMap<u32, u32>,
    pub tallies: HashMap<u32, u32>,
}

impl StoreData {
    fn new(host_mock: HostMockSpec, imported_resource_types: Vec<ResourceType>) -> Self {
        Self {
            host_mock,
            host_events: Vec::new(),
            last_host_exception: None,
            resources: HashMap::new(),
            next_handle: 1,
            imported_resource_types,
            lent_host_resources: Vec::new(),
            lent_host_reps: HashMap::new(),
            next_lent_rep: 0x8000_0001,
            moved_handles: Vec::new(),
            borrowed_handles: Vec::new(),
            next_host_obj_id: 1,
            blobs: HashMap::new(),
            tickets: HashMap::new(),
            tallies: HashMap::new(),
        }
    }

    fn alloc_host_obj_id(&mut self) -> u32 {
        let id = self.next_host_obj_id;
        self.next_host_obj_id += 1;
        id
    }
}

pub fn host_resource_payload(rt: &ResourceType, store: &StoreContextMut<'_, StoreData>) -> Option<u32> {
    let imported = &store.data().imported_resource_types;
    if let Some(i) = imported.iter().position(|t| t == rt) {
        return Some(i as u32);
    }
    (0..imported.len() as u32).find(|&i| *rt == ResourceType::host_dynamic(i))
}

enum DecodeError {
    HostArg,
    DuplicateBorrowOwn,
}

pub fn create_engine() -> Result<Engine> {
    let mut config = Config::new();
    config.wasm_component_model(true);
    config.wasm_component_model_map(true);
    // Keep Relaxed SIMD execution deterministic across host CPUs (Issue #345).
    // Note: Wasmtime's deterministic profile uses double-rounded `a * b + c` for
    // `relaxed_madd`/`relaxed_nmadd`, whereas `wasm2kt`'s AOT runtime uses single-rounding
    // `Math.fma` (ADR-0028). Future Relaxed SIMD oracle scenarios must therefore use inputs
    // whose FMA and unfused multiply-add results coincide (avoiding double-rounding boundary cases).
    config.relaxed_simd_deterministic(true);
    Engine::new(&config)
}

pub fn run_scenario(engine: &Engine, fixtures_dir: &Path, scenario: &ScenarioFile) -> Result<Value> {
    let wasm_path = fixtures_dir.join(format!("{}.wasm", scenario.fixture));
    let component = Component::from_file(engine, &wasm_path)
        .with_context(|| format!("Failed to load fixture {}", wasm_path.display()))?;

    let mut sessions_out = Vec::with_capacity(scenario.sessions.len());
    for session_spec in &scenario.sessions {
        sessions_out.push(run_session(engine, &component, session_spec)?);
    }

    let mut root = Map::new();
    root.insert("schema_version".to_string(), Value::from(1));
    root.insert("wasmtime_version".to_string(), Value::String("48.0.12".to_string()));
    root.insert("fixture".to_string(), Value::String(scenario.fixture.clone()));
    root.insert("sessions".to_string(), Value::Array(sessions_out));
    Ok(Value::Object(root))
}

fn run_session(engine: &Engine, component: &Component, spec: &SessionSpec) -> Result<Value> {
    let mut linker = Linker::new(engine);
    let imported_resource_types = register_host_imports(&mut linker, component)?;
    let mut store = Store::new(
        engine,
        StoreData::new(spec.host_mock.clone(), imported_resource_types),
    );
    let instance = linker
        .instantiate(&mut store, component)
        .with_context(|| format!("Failed to instantiate session '{}'", spec.name))?;

    let mut steps_out: Vec<Value> = Vec::with_capacity(spec.steps.len());
    for step in &spec.steps {
        store.data_mut().host_events.clear();
        store.data_mut().last_host_exception = None;
        let (record, saw_cannot_enter) = match step {
            Step::Resolve { func } => (execute_resolve(component, &instance, &mut store, func), false),
            Step::DropResource {
                handle,
                exclude_reason,
            } => (
                execute_drop_resource(&mut store, *handle, exclude_reason.as_deref()),
                false,
            ),
            Step::Invoke {
                func,
                args,
                exclude_reason,
            } => execute_invoke(
                component,
                &instance,
                &mut store,
                func,
                args,
                exclude_reason.as_deref(),
            )?,
        };
        // If this step observed Wasmtime's "cannot enter component instance", backfill poisoned=true
        // onto the immediately preceding trap/exception step in the same session.
        if saw_cannot_enter {
            for prev in steps_out.iter_mut().rev() {
                let kind = prev.get("kind").and_then(Value::as_str);
                if matches!(kind, Some("guest_trap" | "host_import_exception")) {
                    if let Some(obj) = prev.as_object_mut() {
                        obj.insert("poisoned".to_string(), Value::Bool(true));
                    }
                    break;
                }
            }
        }
        steps_out.push(record);
    }

    let mut obj = Map::new();
    obj.insert("name".to_string(), Value::String(spec.name.clone()));
    obj.insert("steps".to_string(), Value::Array(steps_out));
    Ok(Value::Object(obj))
}

fn make_step_result(
    op: &str,
    func: Option<&str>,
    kind: &str,
    poisoned: Option<bool>,
    extra: Vec<(&str, Value)>,
    host_events: Vec<String>,
    exclude_reason: Option<&str>,
) -> Value {
    let mut obj = Map::new();
    obj.insert("op".to_string(), Value::String(op.to_string()));
    if let Some(f) = func {
        obj.insert("fn".to_string(), Value::String(f.to_string()));
    }
    obj.insert("kind".to_string(), Value::String(kind.to_string()));
    if let Some(p) = poisoned {
        obj.insert("poisoned".to_string(), Value::Bool(p));
    }
    for (k, v) in extra {
        obj.insert(k.to_string(), v);
    }
    if !host_events.is_empty() {
        obj.insert(
            "host_events".to_string(),
            Value::Array(host_events.into_iter().map(Value::String).collect()),
        );
    }
    if let Some(reason) = exclude_reason {
        obj.insert("exclude_reason".to_string(), Value::String(reason.to_string()));
    }
    Value::Object(obj)
}

fn execute_resolve(
    component: &Component,
    instance: &Instance,
    store: &mut Store<StoreData>,
    func_spec: &str,
) -> Value {
    match resolve_exported_func(component, instance, store, func_spec) {
        Ok((canonical, _)) => make_step_result(
            "resolve",
            Some(func_spec),
            "ok",
            Some(false),
            vec![("value", Value::String(canonical))],
            Vec::new(),
            None,
        ),
        Err(e) => {
            let msg = format!("{e:#}");
            let reason = if msg.contains("ambiguous") {
                "ambiguous"
            } else {
                "not_found"
            };
            make_step_result(
                "resolve",
                Some(func_spec),
                "resolve_error",
                Some(false),
                vec![("reason", Value::String(reason.to_string()))],
                Vec::new(),
                None,
            )
        }
    }
}

fn execute_drop_resource(
    store: &mut Store<StoreData>,
    handle: i32,
    exclude_reason: Option<&str>,
) -> Value {
    let removed = store.data_mut().resources.remove(&handle);
    let result = match removed {
        None => make_step_result(
            "drop-resource",
            None,
            "host_arg_error",
            Some(false),
            vec![("handle", Value::from(handle))],
            std::mem::take(&mut store.data_mut().host_events),
            exclude_reason,
        ),
        Some(res_any) => match res_any.resource_drop(&mut *store) {
            Ok(()) => make_step_result(
                "drop-resource",
                None,
                "ok",
                Some(false),
                vec![("handle", Value::from(handle)), ("value", Value::Null)],
                std::mem::take(&mut store.data_mut().host_events),
                exclude_reason,
            ),
            Err(_) => make_step_result(
                "drop-resource",
                None,
                "guest_trap",
                Some(true),
                vec![("handle", Value::from(handle))],
                std::mem::take(&mut store.data_mut().host_events),
                exclude_reason,
            ),
        },
    };
    result
}

fn execute_invoke(
    component: &Component,
    instance: &Instance,
    store: &mut Store<StoreData>,
    func_spec: &str,
    raw_args: &[Value],
    exclude_reason: Option<&str>,
) -> Result<(Value, bool)> {
    let (_, func) = match resolve_exported_func(component, instance, store, func_spec) {
        Ok(pair) => pair,
        Err(e) => {
            let msg = format!("{e:#}");
            let reason = if msg.contains("ambiguous") {
                "ambiguous"
            } else {
                "not_found"
            };
            return Ok((
                make_step_result(
                    "invoke",
                    Some(func_spec),
                    "resolve_error",
                    Some(false),
                    vec![("reason", Value::String(reason.to_string()))],
                    Vec::new(),
                    exclude_reason,
                ),
                false,
            ));
        }
    };

    let func_ty = func.ty(&*store);
    let param_types: Vec<Type> = func_ty.params().map(|(_, ty)| ty).collect();
    let result_types: Vec<Type> = func_ty.results().collect();

    if raw_args.len() != param_types.len() {
        return Ok((
            make_step_result(
                "invoke",
                Some(func_spec),
                "arg_count_mismatch",
                Some(false),
                vec![],
                Vec::new(),
                exclude_reason,
            ),
            false,
        ));
    }

    let mut params = Vec::with_capacity(param_types.len());
    let mut decode_err: Option<DecodeError> = None;
    for (raw, p_ty) in raw_args.iter().zip(param_types.iter()) {
        let expanded = match expand_value(raw) {
            Ok(v) => v,
            Err(_) => {
                decode_err = Some(DecodeError::HostArg);
                break;
            }
        };
        match json_to_val(&expanded, p_ty, &mut store.as_context_mut()) {
            Ok(v) => params.push(v),
            Err(e) => {
                decode_err = Some(e);
                break;
            }
        }
    }

    if let Some(err) = decode_err {
        cleanup_lent_host_resources(store);
        store.data_mut().borrowed_handles.clear();
        let moved = std::mem::take(&mut store.data_mut().moved_handles);
        store.data_mut().resources.extend(moved);
        let kind = match err {
            DecodeError::HostArg => "host_arg_error",
            DecodeError::DuplicateBorrowOwn => "duplicate_borrow_own",
        };
        return Ok((
            make_step_result(
                "invoke",
                Some(func_spec),
                kind,
                Some(false),
                vec![],
                std::mem::take(&mut store.data_mut().host_events),
                exclude_reason,
            ),
            false,
        ));
    }

    // All arguments lowered cleanly: commit moved handles before entering guest code (#135).
    store.data_mut().borrowed_handles.clear();
    store.data_mut().moved_handles.clear();

    let mut results = vec![Val::Bool(false); result_types.len()];
    let call_res = func.call(&mut *store, &params, &mut results);

    // ADR-0010: release temporary own handles standing in for host borrows.
    cleanup_lent_host_resources(store);

    let host_events = std::mem::take(&mut store.data_mut().host_events);
    let host_exc = store.data_mut().last_host_exception.take();

    match call_res {
        Ok(()) => {
            let value = match results.len() {
                0 => Value::Null,
                1 => normalize_val(&results[0], &result_types[0], &mut store.as_context_mut())?,
                _ => {
                    let mut arr = Vec::with_capacity(results.len());
                    for (r_val, r_ty) in results.iter().zip(result_types.iter()) {
                        arr.push(normalize_val(r_val, r_ty, &mut store.as_context_mut())?);
                    }
                    Value::Array(arr)
                }
            };
            Ok((
                make_step_result(
                    "invoke",
                    Some(func_spec),
                    "ok",
                    Some(false),
                    vec![("value", value)],
                    host_events,
                    exclude_reason,
                ),
                false,
            ))
        }
        Err(err) => {
            let saw_cannot_enter = format!("{err:#}").contains("cannot enter component instance");
            let poisoned = err_indicates_poison(&err);
            if let Some(exc_type) = host_exc {
                Ok((
                    make_step_result(
                        "invoke",
                        Some(func_spec),
                        "host_import_exception",
                        Some(poisoned),
                        vec![("exception_type", Value::String(exc_type))],
                        host_events,
                        exclude_reason,
                    ),
                    saw_cannot_enter,
                ))
            } else {
                Ok((
                    make_step_result(
                        "invoke",
                        Some(func_spec),
                        "guest_trap",
                        Some(poisoned),
                        vec![],
                        host_events,
                        exclude_reason,
                    ),
                    saw_cannot_enter,
                ))
            }
        }
    }
}

fn err_indicates_poison(err: &WtError) -> bool {
    if err.downcast_ref::<wasmtime::Trap>().is_some() {
        return true;
    }
    let msg = format!("{err:#}");
    msg.contains("cannot enter component instance")
}

fn cleanup_lent_host_resources(store: &mut Store<StoreData>) {
    let lent = std::mem::take(&mut store.data_mut().lent_host_resources);
    for r in lent {
        let _ = r.resource_drop(&mut *store);
    }
    store.data_mut().lent_host_reps.clear();
}

fn register_host_imports(
    linker: &mut Linker<StoreData>,
    component: &Component,
) -> Result<Vec<ResourceType>> {
    let mut imported_resource_types: Vec<ResourceType> = Vec::new();
    let mut drop_keys: Vec<String> = Vec::new();
    let comp_ty = component.component_type();
    let engine = component.engine();

    for (import_name, import_item) in comp_ty.imports(engine) {
        match import_item.ty {
            ComponentItem::ComponentFunc(func_ty) => {
                let key = import_name.to_string();
                let param_types: Vec<Type> = func_ty.params().map(|(_, ty)| ty).collect();
                let result_types: Vec<Type> = func_ty.results().collect();
                linker.root().func_new(import_name, move |mut ctx, _ty, params, results| {
                    dispatch_host_import(&mut ctx, &key, params, &param_types, results, &result_types)
                })?;
            }
            ComponentItem::ComponentInstance(inst_ty) => {
                let mut inst = linker
                    .instance(import_name)
                    .with_context(|| format!("Failed to define linker instance '{import_name}'"))?;
                for (export_name, export_item) in inst_ty.exports(engine) {
                    match export_item.ty {
                        ComponentItem::Resource(rt) => {
                            let (payload, drop_key) = register_resource_type(
                                &mut imported_resource_types,
                                &mut drop_keys,
                                rt,
                                format!("{import_name}#[resource-drop]{export_name}"),
                            );
                            inst.resource(
                                export_name,
                                ResourceType::host_dynamic(payload),
                                make_host_dtor(drop_key),
                            )?;
                        }
                        ComponentItem::ComponentFunc(func_ty) => {
                            let key = format!("{import_name}#{export_name}");
                            let param_types: Vec<Type> = func_ty.params().map(|(_, ty)| ty).collect();
                            let result_types: Vec<Type> = func_ty.results().collect();
                            inst.func_new(export_name, move |mut ctx, _ty, params, results| {
                                dispatch_host_import(
                                    &mut ctx,
                                    &key,
                                    params,
                                    &param_types,
                                    results,
                                    &result_types,
                                )
                            })?;
                        }
                        _ => {}
                    }
                }
            }
            ComponentItem::Resource(rt) => {
                let (payload, drop_key) = register_resource_type(
                    &mut imported_resource_types,
                    &mut drop_keys,
                    rt,
                    format!("[resource-drop]{import_name}"),
                );
                linker.root().resource(
                    import_name,
                    ResourceType::host_dynamic(payload),
                    make_host_dtor(drop_key),
                )?;
            }
            _ => {}
        }
    }

    Ok(imported_resource_types)
}

fn register_resource_type(
    types: &mut Vec<ResourceType>,
    drop_keys: &mut Vec<String>,
    rt: ResourceType,
    drop_key: String,
) -> (u32, String) {
    if let Some(i) = types.iter().position(|t| *t == rt) {
        return (i as u32, drop_keys[i].clone());
    }
    types.push(rt);
    drop_keys.push(drop_key.clone());
    ((types.len() - 1) as u32, drop_key)
}

fn make_host_dtor(
    drop_key: String,
) -> impl Fn(StoreContextMut<'_, StoreData>, u32) -> Result<()> + Send + Sync + 'static {
    move |mut ctx, rep| dispatch_host_drop(&mut ctx, &drop_key, rep)
}

fn dispatch_host_drop(
    ctx: &mut StoreContextMut<'_, StoreData>,
    drop_key: &str,
    rep: u32,
) -> Result<()> {
    // Ignore drops of synthetic temporary own handles used for the ADR-0010 borrow workaround.
    if ctx.data_mut().lent_host_reps.remove(&rep).is_some() {
        return Ok(());
    }
    match ctx.data().host_mock.clone() {
        HostMockSpec::HostResStore => match drop_key {
            "example:host-res/store@0.1.0#[resource-drop]blob" => {
                ctx.data_mut().blobs.remove(&rep);
                ctx.data_mut().host_events.push(format!("drop:{rep}"));
                Ok(())
            }
            "[resource-drop]ticket" => {
                ctx.data_mut().tickets.remove(&rep);
                ctx.data_mut().host_events.push(format!("drop-ticket:{rep}"));
                Ok(())
            }
            other => bail!("Unexpected drop key in host-res-store: {other}"),
        },
        HostMockSpec::SameNameHost => match drop_key {
            "example:http/types@0.1.0#[resource-drop]tally" => {
                ctx.data_mut().tallies.remove(&rep);
                ctx.data_mut().host_events.push(format!("drop-tally:{rep}"));
                Ok(())
            }
            other => bail!("Unexpected drop key in same-name-host: {other}"),
        },
        _ => Ok(()),
    }
}

fn dispatch_host_import(
    ctx: &mut StoreContextMut<'_, StoreData>,
    key: &str,
    params: &[Val],
    _param_types: &[Type],
    results: &mut [Val],
    result_types: &[Type],
) -> Result<()> {
    let mock = ctx.data().host_mock.clone();
    match mock {
        HostMockSpec::None => bail!("Component imports '{key}' but host_mock is 'none'"),
        HostMockSpec::EnvProvider => match key {
            "example:roundtrip/env-provider@0.1.0#get-multiplier" => {
                ctx.data_mut().host_events.push("get-multiplier".to_string());
                results[0] = Val::S32(3);
                Ok(())
            }
            "example:roundtrip/env-provider@0.1.0#format-tag" => {
                let prefix = expect_string(&params[0])?;
                let code = expect_u32(&params[1])?;
                ctx.data_mut()
                    .host_events
                    .push(format!("format-tag({prefix},{code})"));
                results[0] = Val::String(format!("{prefix}-{code}"));
                Ok(())
            }
            other => bail!("Unexpected import in env-provider: {other}"),
        },
        HostMockSpec::RecordOnly => {
            let formatted: Vec<String> = params
                .iter()
                .map(|p| match p {
                    Val::S32(v) => v.to_string(),
                    Val::U32(v) => v.to_string(),
                    Val::String(s) => s.clone(),
                    other => format!("{other:?}"),
                })
                .collect();
            ctx.data_mut()
                .host_events
                .push(format!("{key}({})", formatted.join(", ")));
            Ok(())
        }
        HostMockSpec::Ping => {
            ctx.data_mut().host_events.push("ping".to_string());
            Ok(())
        }
        HostMockSpec::FailImport {
            exception_type,
            message,
        } => {
            ctx.data_mut()
                .host_events
                .push(format!("import-exception:{key}:{exception_type}"));
            ctx.data_mut().last_host_exception = Some(exception_type);
            bail!("{message}")
        }
        HostMockSpec::HostResStore => dispatch_host_res_store(ctx, key, params, results, result_types),
        HostMockSpec::SameNameHost => dispatch_same_name_host(ctx, key, params, results, result_types),
    }
}

fn dispatch_host_res_store(
    ctx: &mut StoreContextMut<'_, StoreData>,
    key: &str,
    params: &[Val],
    results: &mut [Val],
    result_types: &[Type],
) -> Result<()> {
    match key {
        "example:host-res/store@0.1.0#[constructor]blob" => {
            let bytes = expect_bytes(&params[0])?;
            let id = ctx.data_mut().alloc_host_obj_id();
            ctx.data_mut().host_events.push(format!("new:{id}:{}", bytes.len()));
            ctx.data_mut().blobs.insert(id, bytes);
            let payload = own_payload(&result_types[0], ctx)?;
            let handle = ResourceDynamic::new_own(id, payload).try_into_resource_any(&mut *ctx)?;
            results[0] = Val::Resource(handle);
            Ok(())
        }
        "example:host-res/store@0.1.0#[method]blob.size" => {
            let rep = extract_host_rep(&params[0], ctx)?;
            let len = ctx.data().blobs.get(&rep).map(Vec::len).context("Missing blob")?;
            ctx.data_mut().host_events.push(format!("size:{rep}"));
            results[0] = Val::U32(len as u32);
            Ok(())
        }
        "example:host-res/store@0.1.0#[method]blob.append" => {
            let rep = extract_host_rep(&params[0], ctx)?;
            let extra = expect_bytes(&params[1])?;
            let extra_len = extra.len();
            let blob = ctx.data_mut().blobs.get_mut(&rep).context("Missing blob")?;
            blob.extend_from_slice(&extra);
            ctx.data_mut()
                .host_events
                .push(format!("append:{rep}:{extra_len}"));
            Ok(())
        }
        "example:host-res/store@0.1.0#[method]blob.read" => {
            let rep = extract_host_rep(&params[0], ctx)?;
            let bytes = ctx.data().blobs.get(&rep).cloned().context("Missing blob")?;
            ctx.data_mut()
                .host_events
                .push(format!("read:{rep}:{}", bytes.len()));
            results[0] = Val::List(bytes.into_iter().map(Val::U8).collect());
            Ok(())
        }
        "example:host-res/store@0.1.0#[static]blob.merge" => {
            let a_rep = extract_host_rep(&params[0], ctx)?;
            let b_rep = extract_host_rep(&params[1], ctx)?;
            let a_bytes = ctx.data().blobs.get(&a_rep).cloned().context("Missing blob a")?;
            let b_bytes = ctx.data_mut().blobs.remove(&b_rep).context("Missing blob b")?;
            let new_id = ctx.data_mut().alloc_host_obj_id();
            ctx.data_mut()
                .host_events
                .push(format!("merge:{a_rep}+{b_rep}->{new_id}"));
            ctx.data_mut().host_events.push(format!("drop:{b_rep}"));
            let mut merged = Vec::with_capacity(a_bytes.len() + b_bytes.len());
            merged.extend_from_slice(&a_bytes);
            merged.extend_from_slice(&b_bytes);
            ctx.data_mut().blobs.insert(new_id, merged);
            let payload = own_payload(&result_types[0], ctx)?;
            let handle = ResourceDynamic::new_own(new_id, payload).try_into_resource_any(&mut *ctx)?;
            results[0] = Val::Resource(handle);
            Ok(())
        }
        "example:host-res/store@0.1.0#log" => {
            let msg = expect_string(&params[0])?;
            ctx.data_mut().host_events.push(format!("log:{msg}"));
            Ok(())
        }
        "example:host-res/store@0.1.0#find" => {
            let name = expect_string(&params[0])?;
            if name == "none" {
                ctx.data_mut().host_events.push("find:none:miss".to_string());
                results[0] = Val::Option(None);
            } else {
                let id = ctx.data_mut().alloc_host_obj_id();
                ctx.data_mut()
                    .host_events
                    .push(format!("find:{name}:hit:{id}"));
                ctx.data_mut().blobs.insert(id, name.into_bytes());
                let inner_ty = match &result_types[0] {
                    Type::Option(opt) => opt.ty(),
                    other => bail!("Expected option result for find, got {other:?}"),
                };
                let payload = own_payload(&inner_ty, ctx)?;
                let handle = ResourceDynamic::new_own(id, payload).try_into_resource_any(&mut *ctx)?;
                results[0] = Val::Option(Some(Box::new(Val::Resource(handle))));
            }
            Ok(())
        }
        "[constructor]ticket" => {
            let val = expect_u32(&params[0])?;
            let id = ctx.data_mut().alloc_host_obj_id();
            ctx.data_mut()
                .host_events
                .push(format!("new-ticket:{id}:{val}"));
            ctx.data_mut().tickets.insert(id, val);
            let payload = own_payload(&result_types[0], ctx)?;
            let handle = ResourceDynamic::new_own(id, payload).try_into_resource_any(&mut *ctx)?;
            results[0] = Val::Resource(handle);
            Ok(())
        }
        "[method]ticket.id" => {
            let rep = extract_host_rep(&params[0], ctx)?;
            let val = *ctx.data().tickets.get(&rep).context("Missing ticket")?;
            ctx.data_mut()
                .host_events
                .push(format!("ticket-id:{rep}:{val}"));
            results[0] = Val::U32(val);
            Ok(())
        }
        other => bail!("Unexpected import in host-res-store: {other}"),
    }
}

fn dispatch_same_name_host(
    ctx: &mut StoreContextMut<'_, StoreData>,
    key: &str,
    params: &[Val],
    results: &mut [Val],
    result_types: &[Type],
) -> Result<()> {
    match key {
        "example:http/types@0.1.0#[constructor]tally" => {
            let start = expect_u32(&params[0])?;
            let id = ctx.data_mut().alloc_host_obj_id();
            ctx.data_mut()
                .host_events
                .push(format!("new-tally:{id}:{start}"));
            ctx.data_mut().tallies.insert(id, start);
            let payload = own_payload(&result_types[0], ctx)?;
            let handle = ResourceDynamic::new_own(id, payload).try_into_resource_any(&mut *ctx)?;
            results[0] = Val::Resource(handle);
            Ok(())
        }
        "example:http/types@0.1.0#[method]tally.get" => {
            let rep = extract_host_rep(&params[0], ctx)?;
            let val = {
                let entry = ctx.data_mut().tallies.get_mut(&rep).context("Missing tally")?;
                *entry += 10;
                *entry
            };
            ctx.data_mut()
                .host_events
                .push(format!("tally-get:{rep}:{val}"));
            results[0] = Val::U32(val);
            Ok(())
        }
        "example:http/types@0.1.0#describe" => {
            let code = match &params[0] {
                Val::Record(fields) => fields
                    .iter()
                    .find(|(n, _)| n == "code")
                    .map(|(_, v)| expect_u32(v))
                    .transpose()?
                    .context("Missing 'code' field")?,
                other => bail!("Expected http error-code record, got {other:?}"),
            };
            ctx.data_mut()
                .host_events
                .push(format!("http-describe:{code}"));
            results[0] = Val::String(format!("host-http:{code}"));
            Ok(())
        }
        "example:fs/types@0.1.0#describe" => {
            let (case_name, payload) = match &params[0] {
                Val::Variant(c, p) => (c.as_str(), p.as_deref()),
                other => bail!("Expected fs error-code variant, got {other:?}"),
            };
            let text = match case_name {
                "missing" => {
                    let s = expect_string(payload.context("missing payload required")?)?;
                    ctx.data_mut()
                        .host_events
                        .push(format!("fs-describe:missing:{s}"));
                    format!("host-fs:missing:{s}")
                }
                "denied" => {
                    ctx.data_mut()
                        .host_events
                        .push("fs-describe:denied".to_string());
                    "host-fs:denied".to_string()
                }
                other => bail!("Unknown fs error-code case: {other}"),
            };
            results[0] = Val::String(text);
            Ok(())
        }
        other => bail!("Unexpected import in same-name-host: {other}"),
    }
}

fn own_payload(ty: &Type, ctx: &StoreContextMut<'_, StoreData>) -> Result<u32> {
    let rt = match ty {
        Type::Own(rt) => rt,
        other => bail!("Expected own resource type, got {other:?}"),
    };
    host_resource_payload(rt, ctx).with_context(|| format!("Unknown host resource type {rt:?}"))
}

fn extract_host_rep(val: &Val, ctx: &mut StoreContextMut<'_, StoreData>) -> Result<u32> {
    let res = match val {
        Val::Resource(r) => *r,
        other => bail!("Expected resource val, got {other:?}"),
    };
    let rep = ResourceDynamic::try_from_resource_any(res, &mut *ctx)?.rep();
    Ok(ctx.data().lent_host_reps.get(&rep).copied().unwrap_or(rep))
}

fn expect_u32(val: &Val) -> Result<u32> {
    match val {
        Val::U32(v) => Ok(*v),
        other => bail!("Expected u32, got {other:?}"),
    }
}

fn expect_string(val: &Val) -> Result<String> {
    match val {
        Val::String(s) => Ok(s.clone()),
        other => bail!("Expected string, got {other:?}"),
    }
}

fn expect_bytes(val: &Val) -> Result<Vec<u8>> {
    match val {
        Val::List(items) => items
            .iter()
            .map(|it| match it {
                Val::U8(b) => Ok(*b),
                other => bail!("Expected u8, got {other:?}"),
            })
            .collect(),
        other => bail!("Expected list<u8>, got {other:?}"),
    }
}

/// Converts a declarative scenario JSON value into a Wasmtime `Val`.
fn json_to_val(
    v: &Value,
    ty: &Type,
    store: &mut StoreContextMut<'_, StoreData>,
) -> std::result::Result<Val, DecodeError> {
    Ok(match ty {
        Type::Bool => Val::Bool(v.as_bool().ok_or(DecodeError::HostArg)?),
        Type::S8 => Val::S8(json_signed(v, i8::MIN as i64, i8::MAX as i64)? as i8),
        Type::U8 => Val::U8(json_unsigned(v, u8::MAX as u64)? as u8),
        Type::S16 => Val::S16(json_signed(v, i16::MIN as i64, i16::MAX as i64)? as i16),
        Type::U16 => Val::U16(json_unsigned(v, u16::MAX as u64)? as u16),
        Type::S32 => Val::S32(json_signed(v, i32::MIN as i64, i32::MAX as i64)? as i32),
        Type::U32 => Val::U32(json_unsigned(v, u32::MAX as u64)? as u32),
        Type::S64 => Val::S64(json_signed(v, i64::MIN, i64::MAX)?),
        Type::U64 => Val::U64(json_u64(v)?),
        Type::Float32 => Val::Float32(json_f32(v)?),
        Type::Float64 => Val::Float64(json_f64(v)?),
        Type::Char => {
            let s = v.as_str().ok_or(DecodeError::HostArg)?;
            let mut chars = s.chars();
            let ch = chars.next().ok_or(DecodeError::HostArg)?;
            if chars.next().is_some() {
                return Err(DecodeError::HostArg);
            }
            Val::Char(ch)
        }
        Type::String => Val::String(v.as_str().ok_or(DecodeError::HostArg)?.to_string()),
        Type::List(list_ty) => {
            let arr = v.as_array().ok_or(DecodeError::HostArg)?;
            let elem_ty = list_ty.ty();
            let mut out = Vec::with_capacity(arr.len());
            for item in arr {
                out.push(json_to_val(item, &elem_ty, store)?);
            }
            Val::List(out)
        }
        Type::Map(map_ty) => {
            let arr = v.as_array().ok_or(DecodeError::HostArg)?;
            let key_ty = map_ty.key();
            let val_ty = map_ty.value();
            let mut out = Vec::with_capacity(arr.len());
            for entry in arr {
                let pair = entry
                    .as_array()
                    .filter(|p| p.len() == 2)
                    .ok_or(DecodeError::HostArg)?;
                let k = json_to_val(&pair[0], &key_ty, store)?;
                let val = json_to_val(&pair[1], &val_ty, store)?;
                out.push((k, val));
            }
            Val::Map(out)
        }
        Type::Record(rec_ty) => {
            let obj = v.as_object().ok_or(DecodeError::HostArg)?;
            let mut fields = Vec::new();
            for field in rec_ty.fields() {
                let fv = obj.get(field.name).ok_or(DecodeError::HostArg)?;
                fields.push((field.name.to_string(), json_to_val(fv, &field.ty, store)?));
            }
            Val::Record(fields)
        }
        Type::Tuple(tup_ty) => {
            let arr = v.as_array().ok_or(DecodeError::HostArg)?;
            let types: Vec<Type> = tup_ty.types().collect();
            if arr.len() != types.len() {
                return Err(DecodeError::HostArg);
            }
            let mut out = Vec::with_capacity(types.len());
            for (item, et) in arr.iter().zip(types.iter()) {
                out.push(json_to_val(item, et, store)?);
            }
            Val::Tuple(out)
        }
        Type::Enum(enum_ty) => {
            let name = v.as_str().ok_or(DecodeError::HostArg)?;
            if !enum_ty.names().any(|n| n == name) {
                return Err(DecodeError::HostArg);
            }
            Val::Enum(name.to_string())
        }
        Type::Variant(var_ty) => {
            let obj = v.as_object().ok_or(DecodeError::HostArg)?;
            let name = obj
                .get("case")
                .and_then(Value::as_str)
                .ok_or(DecodeError::HostArg)?;
            let case = var_ty
                .cases()
                .find(|c| c.name == name)
                .ok_or(DecodeError::HostArg)?;
            let payload = match &case.ty {
                Some(pty) => {
                    let pv = obj.get("value").unwrap_or(&Value::Null);
                    Some(Box::new(json_to_val(pv, pty, store)?))
                }
                None => None,
            };
            Val::Variant(name.to_string(), payload)
        }
        Type::Flags(flags_ty) => {
            let names: Vec<&str> = flags_ty.names().collect();
            let active = if let Some(arr) = v.as_array() {
                let mut out = Vec::with_capacity(arr.len());
                for item in arr {
                    let name = item.as_str().ok_or(DecodeError::HostArg)?;
                    if !names.contains(&name) {
                        return Err(DecodeError::HostArg);
                    }
                    out.push(name.to_string());
                }
                out
            } else {
                let bits = json_u64(v)?;
                if names.len() < 64 && (bits >> names.len()) != 0 {
                    return Err(DecodeError::HostArg);
                }
                names
                    .iter()
                    .enumerate()
                    .filter(|(i, _)| (bits & (1u64 << i)) != 0)
                    .map(|(_, n)| (*n).to_string())
                    .collect()
            };
            Val::Flags(active)
        }
        Type::Option(opt_ty) => {
            let inner_ty = opt_ty.ty();
            if v.is_null() {
                Val::Option(None)
            } else if is_tagged_option(v, &inner_ty) {
                let obj = v.as_object().unwrap();
                match obj.get("option").and_then(Value::as_str) {
                    Some("none") => Val::Option(None),
                    Some("some") => {
                        let iv = obj.get("value").unwrap_or(&Value::Null);
                        Val::Option(Some(Box::new(json_to_val(iv, &inner_ty, store)?)))
                    }
                    _ => return Err(DecodeError::HostArg),
                }
            } else {
                Val::Option(Some(Box::new(json_to_val(v, &inner_ty, store)?)))
            }
        }
        Type::Result(res_ty) => {
            let obj = v.as_object().ok_or(DecodeError::HostArg)?;
            match obj.get("result").and_then(Value::as_str) {
                Some("ok") => {
                    let ok = match res_ty.ok() {
                        Some(ok_ty) => {
                            let ov = obj.get("value").unwrap_or(&Value::Null);
                            Some(Box::new(json_to_val(ov, &ok_ty, store)?))
                        }
                        None => None,
                    };
                    Val::Result(Ok(ok))
                }
                Some("err") => {
                    let err = match res_ty.err() {
                        Some(err_ty) => {
                            let ev = obj.get("error").unwrap_or(&Value::Null);
                            Some(Box::new(json_to_val(ev, &err_ty, store)?))
                        }
                        None => None,
                    };
                    Val::Result(Err(err))
                }
                _ => return Err(DecodeError::HostArg),
            }
        }
        Type::Own(rt) if host_resource_payload(rt, store).is_some() => {
            let payload = host_resource_payload(rt, store).unwrap();
            let rep = json_handle(v)? as u32;
            let any = ResourceDynamic::new_own(rep, payload)
                .try_into_resource_any(&mut *store)
                .map_err(|_| DecodeError::HostArg)?;
            Val::Resource(any)
        }
        Type::Borrow(rt) if host_resource_payload(rt, store).is_some() => {
            // ADR-0010 workaround: lower host borrow as a synthetic temporary own handle, dropped
            // after the call returns without firing a real host drop event.
            let payload = host_resource_payload(rt, store).unwrap();
            let real_rep = json_handle(v)? as u32;
            let temp_rep = store.data().next_lent_rep;
            store.data_mut().next_lent_rep = temp_rep.wrapping_add(1);
            store.data_mut().lent_host_reps.insert(temp_rep, real_rep);
            let any = ResourceDynamic::new_own(temp_rep, payload)
                .try_into_resource_any(&mut *store)
                .map_err(|_| DecodeError::HostArg)?;
            store.data_mut().lent_host_resources.push(any);
            Val::Resource(any)
        }
        Type::Own(rt) => {
            let handle = json_handle(v)?;
            if store.data().moved_handles.iter().any(|(h, _)| *h == handle) {
                return Err(DecodeError::DuplicateBorrowOwn);
            }
            if store.data().borrowed_handles.contains(&handle) {
                return Err(DecodeError::DuplicateBorrowOwn);
            }
            let res = store
                .data_mut()
                .resources
                .remove(&handle)
                .ok_or(DecodeError::HostArg)?;
            if res.ty() != *rt {
                store.data_mut().resources.insert(handle, res);
                return Err(DecodeError::HostArg);
            }
            store.data_mut().moved_handles.push((handle, res));
            Val::Resource(res)
        }
        Type::Borrow(rt) => {
            let handle = json_handle(v)?;
            if store.data().moved_handles.iter().any(|(h, _)| *h == handle) {
                return Err(DecodeError::DuplicateBorrowOwn);
            }
            let res = store
                .data()
                .resources
                .get(&handle)
                .copied()
                .ok_or(DecodeError::HostArg)?;
            if res.ty() != *rt {
                return Err(DecodeError::HostArg);
            }
            store.data_mut().borrowed_handles.push(handle);
            Val::Resource(res)
        }
        _ => return Err(DecodeError::HostArg),
    })
}

fn is_tagged_option(v: &Value, payload_ty: &Type) -> bool {
    let Some(obj) = v.as_object() else {
        return false;
    };
    let Some(tag) = obj.get("option").and_then(Value::as_str) else {
        return false;
    };
    if tag != "some" && tag != "none" {
        return false;
    }
    if !obj.keys().all(|k| k == "option" || k == "value") {
        return false;
    }
    if let Type::Record(rec_ty) = payload_ty {
        let fields: Vec<&str> = rec_ty.fields().map(|f| f.name).collect();
        if fields.iter().all(|f| *f == "option" || *f == "value") {
            return false;
        }
    }
    true
}

fn json_signed(v: &Value, min: i64, max: i64) -> std::result::Result<i64, DecodeError> {
    let n = v.as_i64().ok_or(DecodeError::HostArg)?;
    if n < min || n > max {
        return Err(DecodeError::HostArg);
    }
    Ok(n)
}

fn json_unsigned(v: &Value, max: u64) -> std::result::Result<u64, DecodeError> {
    let n = v.as_u64().ok_or(DecodeError::HostArg)?;
    if n > max {
        return Err(DecodeError::HostArg);
    }
    Ok(n)
}

fn json_u64(v: &Value) -> std::result::Result<u64, DecodeError> {
    if let Some(n) = v.as_u64() {
        return Ok(n);
    }
    if let Some(s) = v.as_str() {
        if let Ok(n) = s.parse::<u64>() {
            return Ok(n);
        }
    }
    Err(DecodeError::HostArg)
}

fn json_f32(v: &Value) -> std::result::Result<f32, DecodeError> {
    if let Some(obj) = v.as_object() {
        if let Some(bits_str) = obj.get("$f32_bits").and_then(Value::as_str) {
            let trimmed = bits_str.strip_prefix("0x").unwrap_or(bits_str);
            let bits = u32::from_str_radix(trimmed, 16).map_err(|_| DecodeError::HostArg)?;
            return Ok(f32::from_bits(bits));
        }
    }
    if let Some(s) = v.as_str() {
        return match s {
            "-0.0" => Ok(-0.0f32),
            "+0.0" | "0.0" => Ok(0.0f32),
            "NaN" => Ok(f32::NAN),
            "Infinity" | "+Infinity" => Ok(f32::INFINITY),
            "-Infinity" => Ok(f32::NEG_INFINITY),
            other => other.parse::<f32>().map_err(|_| DecodeError::HostArg),
        };
    }
    if let Some(n) = v.as_f64() {
        return Ok(n as f32);
    }
    Err(DecodeError::HostArg)
}

fn json_f64(v: &Value) -> std::result::Result<f64, DecodeError> {
    if let Some(obj) = v.as_object() {
        if let Some(bits_str) = obj.get("$f64_bits").and_then(Value::as_str) {
            let trimmed = bits_str.strip_prefix("0x").unwrap_or(bits_str);
            let bits = u64::from_str_radix(trimmed, 16).map_err(|_| DecodeError::HostArg)?;
            return Ok(f64::from_bits(bits));
        }
    }
    if let Some(s) = v.as_str() {
        return match s {
            "-0.0" => Ok(-0.0f64),
            "+0.0" | "0.0" => Ok(0.0f64),
            "NaN" => Ok(f64::NAN),
            "Infinity" | "+Infinity" => Ok(f64::INFINITY),
            "-Infinity" => Ok(f64::NEG_INFINITY),
            other => other.parse::<f64>().map_err(|_| DecodeError::HostArg),
        };
    }
    if let Some(n) = v.as_f64() {
        return Ok(n);
    }
    Err(DecodeError::HostArg)
}

fn json_handle(v: &Value) -> std::result::Result<i32, DecodeError> {
    let raw = if let Some(obj) = v.as_object() {
        obj.get("handle").and_then(Value::as_i64)
    } else {
        v.as_i64()
    };
    let n = raw.ok_or(DecodeError::HostArg)?;
    i32::try_from(n).map_err(|_| DecodeError::HostArg)
}

/// Resolves an exported function following ADR-0011 qualified/unversioned/short/ambiguous rules.
fn resolve_exported_func(
    component: &Component,
    instance: &Instance,
    store: &mut Store<StoreData>,
    func_spec: &str,
) -> Result<(String, Func)> {
    let comp_ty = component.component_type();
    let engine = component.engine();
    let interface_exports: Vec<String> = comp_ty
        .exports(engine)
        .filter(|(_, item)| matches!(item.ty, ComponentItem::ComponentInstance(_)))
        .map(|(name, _)| name.to_string())
        .collect();

    let lookup = |store: &mut Store<StoreData>, iface: &str, fn_name: &str| {
        let iface_idx = instance.get_export_index(&mut *store, None, iface)?;
        let fn_idx = instance.get_export_index(&mut *store, Some(&iface_idx), fn_name)?;
        instance.get_func(&mut *store, fn_idx)
    };

    let (candidates, not_found) = if let Some((iface_name, fn_name)) = func_spec.split_once('#') {
        if let Some(f) = lookup(store, iface_name, fn_name) {
            return Ok((func_spec.to_string(), f));
        }
        let mut found = Vec::new();
        for export_name in &interface_exports {
            if interface_name_matches(export_name, iface_name) {
                if let Some(f) = lookup(store, export_name, fn_name) {
                    found.push((format!("{export_name}#{fn_name}"), f));
                }
            }
        }
        (
            found,
            format!("Exported function '{fn_name}' not found in interface '{iface_name}'"),
        )
    } else {
        if let Some(f) = instance.get_func(&mut *store, func_spec) {
            return Ok((func_spec.to_string(), f));
        }
        let mut found = Vec::new();
        for export_name in &interface_exports {
            if let Some(f) = lookup(store, export_name, func_spec) {
                found.push((format!("{export_name}#{func_spec}"), f));
            }
        }
        (
            found,
            format!("Exported function '{func_spec}' not found in component"),
        )
    };
    match candidates.len() {
        0 => bail!("{not_found}"),
        1 => Ok(candidates.into_iter().next().unwrap()),
        _ => bail!(
            "Function name '{}' is ambiguous; use one of: {}",
            func_spec,
            candidates
                .iter()
                .map(|(name, _)| name.as_str())
                .collect::<Vec<_>>()
                .join(", ")
        ),
    }
}

fn interface_name_matches(export_name: &str, iface: &str) -> bool {
    let unversioned = export_name.split('@').next().unwrap_or(export_name);
    let short = unversioned
        .split_once('/')
        .map(|(_, s)| s)
        .unwrap_or(unversioned);
    unversioned == iface || short == iface
}
