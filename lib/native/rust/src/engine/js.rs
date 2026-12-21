use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};

use boa_engine::builtins::promise::PromiseState;
use boa_engine::object::builtins::JsPromise;
use boa_engine::object::FunctionObjectBuilder;
use boa_engine::property::Attribute;
use boa_engine::{js_string, Context, JsNativeError, JsValue, NativeFunction, Source};
use serde_json::Value as JsonValue;

use crate::engine::fetch::{execute_fetch, FetchRequest};
use crate::model::LoadedOverride;

pub struct JsOverrideOutcome {
    pub root: JsonValue,
    pub warnings: Vec<String>,
}

/// Reused JS realm for one compile/override chain.
///
/// Creating a `boa_engine::Context` and evaluating the prelude dominates multi-JS chains.
/// Keep one realm, pass profiles via `JsValue::from_json`, and call `main` without JSON string round-trips.
pub struct JsRuntime {
    context: Context,
    encrypted: bool,
}

/// Boa runtime limits (B-01): a synchronous `while (true) {}` or deep
/// recursion in any script (override / panel / MITM) must throw instead of
/// pinning a thread forever. Boa has no wall-clock preemption and counts
/// loop iterations per call frame, so this bounds a single frame's loops;
/// the existing job/timer deadline checks bound the rest. Native calls
/// (fetch) keep their own timeouts.
pub(crate) fn apply_runtime_limits(context: &mut Context) {
    let limits = context.runtime_limits_mut();
    limits.set_loop_iteration_limit(10_000_000);
    limits.set_recursion_limit(512);
    limits.set_stack_size_limit(10_240);
}

impl JsRuntime {
    pub fn new(encrypted: bool) -> Result<Self, String> {
        let mut context = Context::default();
        apply_runtime_limits(&mut context);
        register_native_helpers(&mut context)?;
        set_global(
            &mut context,
            "__encrypted",
            js_string_value(if encrypted { "true" } else { "false" }),
        )?;
        evaluate(&mut context, helper_script(), "override helper")?;
        Ok(Self { context, encrypted })
    }

    pub fn apply(
        &mut self,
        root: JsonValue,
        override_item: &LoadedOverride,
    ) -> Result<JsOverrideOutcome, String> {
        let log_path = override_log_path(&override_item.path);
        let mut warnings = Vec::new();
        if let Err(err) = reset_override_log(&log_path) {
            let warning = if self.encrypted {
                format!("initialize JS override log failed for encrypted profile: {err}")
            } else {
                format!(
                    "initialize JS override log {} failed: {err}",
                    log_path.to_string_lossy()
                )
            };
            warnings.push(warning);
        }
        let _ = append_override_log(&log_path, "info", "开始执行脚本");

        match self.try_apply(root, override_item, &log_path) {
            Ok(next_root) => {
                let _ = append_override_log(&log_path, "info", "脚本执行成功");
                Ok(JsOverrideOutcome {
                    root: next_root,
                    warnings,
                })
            }
            Err(err) => {
                let failure_message = if self.encrypted {
                    "脚本执行失败：(redacted, encrypted profile)".to_string()
                } else {
                    format!("脚本执行失败：{err}")
                };
                let _ = append_override_log(&log_path, "exception", &failure_message);
                if self.encrypted {
                    Err("JS override failed for encrypted profile".to_string())
                } else {
                    Err(format!("JS override {}: {err}", override_item.path))
                }
            }
        }
    }

    fn try_apply(
        &mut self,
        root: JsonValue,
        override_item: &LoadedOverride,
        log_path: &Path,
    ) -> Result<JsonValue, String> {
        let profile = JsValue::from_json(&root, &mut self.context)
            .map_err(|err| format!("convert profile to js value: {err}"))?;
        // Profile was deep-copied into the JS heap; free the Rust tree before running user code.
        drop(root);

        set_global(&mut self.context, "__profile", profile)?;
        set_global(
            &mut self.context,
            "__overridePath",
            js_string_value(&override_item.path),
        )?;
        set_global(
            &mut self.context,
            "__overrideLogPath",
            js_string_value(log_path.to_string_lossy().as_ref()),
        )?;
        // Clear any previous main so a script that forgets to define one cannot reuse the last.
        set_global(&mut self.context, "main", JsValue::undefined())?;

        let main_fn = evaluate(
            &mut self.context,
            &wrap_override_script(&override_item.content),
            &override_item.path,
        )?;
        let main_callable = main_fn
            .as_callable()
            .ok_or_else(|| "JS override must define main(profile)".to_string())?;

        let profile_arg = self
            .context
            .global_object()
            .clone()
            .get(js_string!("__profile"), &mut self.context)
            .map_err(|err| format!("read __profile failed: {err}"))?;

        let result = main_callable
            .call(&JsValue::undefined(), &[profile_arg], &mut self.context)
            .map_err(|err| format!("invoke main(profile) failed: {err}"))?;

        let resolved = resolve_main_result(result, &mut self.context)?;
        let result_json = resolved
            .to_json(&mut self.context)
            .map_err(|err| format!("convert JS override result to json: {err}"))?
            .ok_or_else(|| "JS override result cannot be converted to json".to_string())?;
        if !result_json.is_object() {
            return Err("JS override result must be an object".to_string());
        }

        // Drop large temporary values from the shared realm before the next script.
        let _ = set_global(&mut self.context, "main", JsValue::undefined());
        let _ = set_global(&mut self.context, "__profile", JsValue::undefined());

        Ok(result_json)
    }
}

/// One-shot convenience wrapper used by tests and isolated callers.
pub fn apply_js_override(
    root: JsonValue,
    override_item: &LoadedOverride,
    encrypted: bool,
) -> JsOverrideOutcome {
    let mut runtime = match JsRuntime::new(encrypted) {
        Ok(rt) => rt,
        Err(err) => return JsOverrideOutcome {
            root,
            warnings: vec![format!("initialize JS runtime failed: {err}")],
        },
    };
    match runtime.apply(root, override_item) {
        Ok(outcome) => outcome,
        Err(err) => JsOverrideOutcome {
            root: JsonValue::Object(Default::default()),
            warnings: vec![err],
        },
    }
}

pub(crate) fn set_global(context: &mut Context, key: &str, value: JsValue) -> Result<(), String> {
    context
        .global_object()
        .clone()
        .set(js_string!(key), value, true, context)
        .map_err(|err| format!("set global {key} failed: {err}"))?;
    Ok(())
}

/// Wraps the user script inside an IIFE so `function main` / `var` do not leak across reused realms, then returns the main function for a direct native call.
fn wrap_override_script(content: &str) -> String {
    let mut wrapped = String::with_capacity(content.len().saturating_add(160));
    wrapped.push_str("(() => {\n");
    wrapped.push_str(content);
    wrapped.push_str(
        "\n;if (typeof main !== \"function\") { throw new Error(\"JS override must define main(profile)\"); } return main;\n})()",
    );
    wrapped
}

pub(crate) fn js_string_value(value: &str) -> JsValue {
    JsValue::new(js_string!(value))
}

pub(crate) fn register_native_helpers(context: &mut Context) -> Result<(), String> {
    let yaml_parse = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let content = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let payload =
                crate::engine::yaml::parse_yaml_to_json_string(&content).map_err(js_error)?;
            Ok(js_string_value(&payload))
        }),
    )
    .name("__yamlParseNative")
    .length(1)
    .build();
    context
        .register_global_property(
            js_string!("__yamlParseNative"),
            yaml_parse,
            Attribute::all(),
        )
        .map_err(|err| format!("register __yamlParseNative failed: {err}"))?;

    let yaml_stringify = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let content = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let payload =
                crate::engine::yaml::stringify_json_to_yaml_string(&content).map_err(js_error)?;
            Ok(js_string_value(&payload))
        }),
    )
    .name("__yamlStringifyNative")
    .length(1)
    .build();
    context
        .register_global_property(
            js_string!("__yamlStringifyNative"),
            yaml_stringify,
            Attribute::all(),
        )
        .map_err(|err| format!("register __yamlStringifyNative failed: {err}"))?;

    let b64d = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let content = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let decoded = base64_decode_string(&content).map_err(js_error)?;
            Ok(js_string_value(&decoded))
        }),
    )
    .name("__b64dNative")
    .length(1)
    .build();
    context
        .register_global_property(js_string!("__b64dNative"), b64d, Attribute::all())
        .map_err(|err| format!("register __b64dNative failed: {err}"))?;

    let b64e = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let content = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let encoded = base64_encode_string(content.as_bytes());
            Ok(js_string_value(&encoded))
        }),
    )
    .name("__b64eNative")
    .length(1)
    .build();
    context
        .register_global_property(js_string!("__b64eNative"), b64e, Attribute::all())
        .map_err(|err| format!("register __b64eNative failed: {err}"))?;

    let console_log = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let level = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let message = args
                .get(1)
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let _ = append_override_log_from_context(context, &level, &message);
            Ok(JsValue::undefined())
        }),
    )
    .name("__consoleLogNative")
    .length(2)
    .build();
    context
        .register_global_property(
            js_string!("__consoleLogNative"),
            console_log,
            Attribute::all(),
        )
        .map_err(|err| format!("register __consoleLogNative failed: {err}"))?;

    let fetch_native = FunctionObjectBuilder::new(
        context.realm(),
        NativeFunction::from_copy_closure(|_, args, context| {
            let request_json = args.first()
                .cloned()
                .unwrap_or_default()
                .to_string(context)?
                .to_std_string_escaped();
            let request: FetchRequest =
                serde_json::from_str(&request_json).map_err(|err| js_error(err.to_string()))?;
            let payload = execute_fetch(request).map_err(js_error)?;
            let payload_json =
                serde_json::to_string(&payload).map_err(|err| js_error(err.to_string()))?;
            Ok(js_string_value(&payload_json))
        }),
    )
    .name("__fetchNative")
    .length(1)
    .build();
    context
        .register_global_property(js_string!("__fetchNative"), fetch_native, Attribute::all())
        .map_err(|err| format!("register __fetchNative failed: {err}"))?;

    Ok(())
}

pub(crate) fn evaluate(context: &mut Context, source: &str, label: &str) -> Result<JsValue, String> {
    // Re-assert limits on every entry (cheap; covers contexts created
    // outside JsRuntime, e.g. panel/MITM, and any script that somehow
    // reached a limits setter).
    apply_runtime_limits(context);
    context.eval(Source::from_bytes(source)).map_err(|err| {
        let detail = err.to_string();
        format!("{label} failed: {detail}")
    })
}

pub(crate) fn helper_script() -> &'static str {
    r#"
const yaml = Object.freeze({
  parse(value) {
    return JSON.parse(__yamlParseNative(String(value)));
  },
  stringify(value) {
    return __yamlStringifyNative(JSON.stringify(value));
  }
});
const trimWrap = (value) => {
  if (typeof value !== "string") {
    return value;
  }
  if (value.startsWith("<") && value.endsWith(">")) {
    return value.slice(1, -1);
  }
  return value;
};
const isObject = (item) => item && typeof item === "object" && !Array.isArray(item);
const deepMerge = (target, other, isOverride = true) => {
  for (const key in other) {
    if (isObject(other[key])) {
      if (key.endsWith("!")) {
        const nextKey = trimWrap(key.slice(0, -1));
        target[nextKey] = other[key];
      } else {
        const nextKey = trimWrap(key);
        if (!target[nextKey]) {
          Object.assign(target, { [nextKey]: {} });
        }
        deepMerge(target[nextKey], other[key], isOverride);
      }
    } else if (Array.isArray(other[key])) {
      if (isOverride && key.startsWith("+")) {
        const nextKey = trimWrap(key.slice(1));
        if (!target[nextKey]) {
          Object.assign(target, { [nextKey]: [] });
        }
        target[nextKey] = [...other[key], ...target[nextKey]];
      } else if (isOverride && key.endsWith("+")) {
        const nextKey = trimWrap(key.slice(0, -1));
        if (!target[nextKey]) {
          Object.assign(target, { [nextKey]: [] });
        }
        target[nextKey] = [...target[nextKey], ...other[key]];
      } else {
        const nextKey = trimWrap(key);
        Object.assign(target, { [nextKey]: [...other[key]] });
      }
    } else {
      Object.assign(target, { [key]: other[key] });
    }
  }
  return target;
};
const formatLogValue = (value) => {
  if (typeof __encrypted !== "undefined" && __encrypted === "true") {
    return "(redacted, encrypted profile)";
  }
  if (value instanceof Error) {
    return `${value.name}: ${value.message}`;
  }
  try {
    const serialized = JSON.stringify(value);
    const text = serialized === undefined ? String(value) : serialized;
    return text;
  } catch (error) {
    return String(value);
  }
};
const emitConsoleLog = (level, args) => {
  const message = args.map(formatLogValue).join(" ");
  // Panel runs collect logs into the outcome instead of a log file:
  // the host sets __consoleLogs to an array before evaluating anything.
  if (typeof __consoleLogs !== "undefined" && Array.isArray(__consoleLogs)) {
    if (__consoleLogs.length < 500) __consoleLogs.push(level + ": " + message);
    return;
  }
  __consoleLogNative(level, message);
};
const console = Object.freeze({
  log: (...args) => emitConsoleLog("log", args),
  info: (...args) => emitConsoleLog("info", args),
  error: (...args) => emitConsoleLog("error", args),
  debug: (...args) => emitConsoleLog("debug", args),
  warn: (...args) => emitConsoleLog("warn", args)
});
const normalizeFetchRequest = (input, init = undefined) => {
  const base = typeof input === "string" ? { url: input } : { ...(input || {}) };
  const requestInit = init ? { ...init } : {};
  const url = String(requestInit.url ?? base.url ?? "");
  if (!url) {
    throw new Error("fetch(url) requires a non-empty url");
  }
  const method = String(requestInit.method ?? base.method ?? "GET").toUpperCase();
  const headers = { ...(base.headers || {}), ...(requestInit.headers || {}) };
  const bodySource = requestInit.body !== undefined ? requestInit.body : base.body;
  const request = { url, method, headers };
  if (bodySource !== undefined) {
    request.body = typeof bodySource === "string" ? bodySource : JSON.stringify(bodySource);
  }
  return request;
};
const createFetchResponse = (payload) => {
  const headerEntries = Object.freeze({ ...(payload.headers || {}) });
  return Object.freeze({
    ok: Boolean(payload.ok),
    status: Number(payload.status || 0),
    statusText: String(payload.statusText || ""),
    url: String(payload.url || ""),
    headers: Object.freeze({
      ...headerEntries,
      get(name) {
        const key = String(name).toLowerCase();
        return headerEntries[key] ?? null;
      },
      has(name) {
        const key = String(name).toLowerCase();
        return key in headerEntries;
      },
      toJSON() {
        return { ...headerEntries };
      }
    }),
    async text() {
      return String(payload.body ?? "");
    },
    async json() {
      return JSON.parse(String(payload.body ?? ""));
    },
    async yaml() {
      return yaml.parse(String(payload.body ?? ""));
    }
  });
};
const fetch = async (input, init = undefined) => {
  const request = normalizeFetchRequest(input, init);
  const payload = JSON.parse(__fetchNative(JSON.stringify(request)));
  return createFetchResponse(payload);
};
const b64d = (value) => __b64dNative(String(value));
const createBuffer = (base64Value) => Object.freeze({
  __isYumeBuffer: true,
  __base64: String(base64Value),
  toString(encoding = "utf8") {
    const normalizedEncoding = String(encoding).toLowerCase();
    if (normalizedEncoding === "base64") {
      return this.__base64;
    }
    if (normalizedEncoding === "utf8" || normalizedEncoding === "utf-8") {
      return __b64dNative(this.__base64);
    }
    throw new Error(`Buffer.toString() unsupported encoding: ${encoding}`);
  },
  valueOf() {
    return this.toString("utf8");
  }
});
const Buffer = Object.freeze({
  from(value, encoding = "utf8") {
    if (value && value.__isYumeBuffer === true && typeof value.__base64 === "string") {
      return createBuffer(value.__base64);
    }
    const normalizedEncoding = String(encoding).toLowerCase();
    if (normalizedEncoding === "base64") {
      return createBuffer(String(value));
    }
    if (normalizedEncoding === "utf8" || normalizedEncoding === "utf-8") {
      return createBuffer(__b64eNative(String(value)));
    }
    throw new Error(`Buffer.from() unsupported encoding: ${encoding}`);
  },
  isBuffer(value) {
    return Boolean(value && value.__isYumeBuffer === true && typeof value.__base64 === "string");
  }
});
const b64e = (value) => Buffer.isBuffer(value) ? value.toString("base64") : __b64eNative(String(value));
const installBuiltin = (name, value) => {
  Object.defineProperty(globalThis, name, {
    value, writable: false, enumerable: false, configurable: false
  });
};
installBuiltin("yaml", yaml);
installBuiltin("deepMerge", deepMerge);
installBuiltin("b64d", b64d);
installBuiltin("b64e", b64e);
installBuiltin("Buffer", Buffer);
installBuiltin("console", console);
installBuiltin("fetch", fetch);
"#
}

pub(crate) fn js_error(message: String) -> boa_engine::JsError {
    JsNativeError::typ().with_message(message).into()
}

fn resolve_main_result(result: JsValue, context: &mut Context) -> Result<JsValue, String> {
    let Some(object) = result.as_object() else {
        return Ok(result);
    };
    let promise = match JsPromise::from_object(object) {
        Ok(promise) => promise,
        Err(_) => return Ok(result),
    };
    for _ in 0..MAX_PROMISE_JOB_PASSES {
        context
            .run_jobs()
            .map_err(|err| format!("run JS promise jobs failed: {err}"))?;
        match promise.state() {
            PromiseState::Pending => continue,
            PromiseState::Fulfilled(value) => return Ok(value),
            PromiseState::Rejected(reason) => {
                let message = reason
                    .to_string(context)
                    .map_err(|err| format!("stringify JS rejection failed: {err}"))?
                    .to_std_string_escaped();
                return Err(format!("JS override rejected: {message}"));
            }
        }
    }
    Err("async main(profile) did not settle".to_string())
}

fn override_log_path(override_path: &str) -> PathBuf {
    Path::new(override_path).with_extension("log")
}

fn reset_override_log(log_path: &Path) -> Result<(), String> {
    if let Some(parent) = log_path.parent() {
        fs::create_dir_all(parent).map_err(|err| err.to_string())?;
    }
    fs::write(log_path, "").map_err(|err| err.to_string())
}

fn append_override_log(log_path: &Path, level: &str, message: &str) -> Result<(), String> {
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(log_path)
        .map_err(|err| err.to_string())?;
    writeln!(file, "[{level}] {message}").map_err(|err| err.to_string())
}

fn append_override_log_from_context(
    context: &mut Context,
    level: &str,
    message: &str,
) -> Result<(), String> {
    let log_path = context
        .global_object()
        .clone()
        .get(js_string!("__overrideLogPath"), context)
        .map_err(|err| format!("read __overrideLogPath failed: {err}"))?
        .to_string(context)
        .map_err(|err| format!("stringify __overrideLogPath failed: {err}"))?
        .to_std_string_escaped();
    append_override_log(Path::new(&log_path), level, message)
}

fn base64_encode_string(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut encoded = String::new();
    let mut index = 0;
    while index < data.len() {
        let first = data[index];
        let second = if index + 1 < data.len() {
            data[index + 1]
        } else {
            0
        };
        let third = if index + 2 < data.len() {
            data[index + 2]
        } else {
            0
        };
        let value = ((first as u32) << 16) | ((second as u32) << 8) | (third as u32);
        encoded.push(TABLE[((value >> 18) & 0x3F) as usize] as char);
        encoded.push(TABLE[((value >> 12) & 0x3F) as usize] as char);
        encoded.push(if index + 1 < data.len() {
            TABLE[((value >> 6) & 0x3F) as usize] as char
        } else {
            '='
        });
        encoded.push(if index + 2 < data.len() {
            TABLE[(value & 0x3F) as usize] as char
        } else {
            '='
        });
        index += 3;
    }
    encoded
}

fn base64_decode_string(content: &str) -> Result<String, String> {
    let mut bytes = Vec::new();
    let mut chunk = [0u8; 4];
    let mut chunk_len = 0usize;
    for byte in content.bytes().filter(|value| !value.is_ascii_whitespace()) {
        chunk[chunk_len] = byte;
        chunk_len += 1;
        if chunk_len == 4 {
            decode_base64_chunk(&chunk, &mut bytes)?;
            chunk_len = 0;
        }
    }
    if chunk_len != 0 {
        return Err("invalid base64 padding".to_string());
    }
    String::from_utf8(bytes).map_err(|err| err.to_string())
}

fn decode_base64_chunk(chunk: &[u8; 4], bytes: &mut Vec<u8>) -> Result<(), String> {
    let mut values = [0u8; 4];
    let mut padding = 0usize;
    for (index, item) in chunk.iter().enumerate() {
        values[index] = match item {
            b'A'..=b'Z' => item - b'A',
            b'a'..=b'z' => item - b'a' + 26,
            b'0'..=b'9' => item - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' => {
                padding += 1;
                0
            }
            _ => return Err(format!("invalid base64 character: {}", *item as char)),
        };
    }
    let combined = ((values[0] as u32) << 18)
        | ((values[1] as u32) << 12)
        | ((values[2] as u32) << 6)
        | values[3] as u32;
    bytes.push(((combined >> 16) & 0xFF) as u8);
    if padding < 2 {
        bytes.push(((combined >> 8) & 0xFF) as u8);
    }
    if padding < 1 {
        bytes.push((combined & 0xFF) as u8);
    }
    Ok(())
}

const MAX_PROMISE_JOB_PASSES: usize = 1024;
