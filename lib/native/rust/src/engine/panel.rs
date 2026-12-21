//! Panel / generic script runtime (Surge-Loon style module scripts).
//!
//! Separate realm and entry point from JS overrides: overrides define
//! `main(profile)`, panel scripts run top-level code and finish with
//! `$done(result)`. Everything crosses the boundary as JSON data — store
//! snapshot in, store writes / notifications / logs / result out — so the
//! Kotlin host owns persistence and Android notifications, and no JNI
//! callback is needed mid-script. HTTP goes through the shared fetch
//! module (HTTPS included).
//!
//! Hard deadline: the loop interleaves boa job pumping with the JS-side
//! timer queue and stops at the deadline. A single blocking fetch is
//! bounded by its own timeout inside the fetch module.

use std::collections::BTreeMap;
use std::time::{Duration, Instant};

use boa_engine::{Context, JsValue};
use serde::{Deserialize, Serialize};
use serde_json::Value as JsonValue;

use crate::engine::js::{
    apply_runtime_limits, evaluate, helper_script, js_string_value, register_native_helpers,
    set_global,
};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PanelRequest {
    pub module_id: String,
    pub script: String,
    /// Module argument: string (Surge style) or object (parameter table).
    #[serde(default)]
    pub argument: JsonValue,
    /// This module's persistent store snapshot. The host namespaces keys
    /// per module; a script only ever sees its own snapshot.
    #[serde(default)]
    pub store: BTreeMap<String, String>,
    #[serde(default)]
    pub timeout_secs: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PanelOutcome {
    pub ok: bool,
    /// Argument passed to $done(), null when $done() had none / never ran.
    pub done: JsonValue,
    pub error: Option<String>,
    pub logs: Vec<String>,
    pub notifications: Vec<JsonValue>,
    /// key -> new value, null deletes the key.
    pub store_writes: BTreeMap<String, Option<String>>,
}

impl PanelOutcome {
    fn failure(error: String) -> Self {
        Self {
            ok: false,
            done: JsonValue::Null,
            error: Some(error),
            logs: Vec::new(),
            notifications: Vec::new(),
            store_writes: BTreeMap::new(),
        }
    }
}

const DEFAULT_TIMEOUT: Duration = Duration::from_secs(30);

pub fn run_panel_script(request: PanelRequest) -> PanelOutcome {
    match run_inner(&request) {
        Ok(outcome) => outcome,
        Err(err) => PanelOutcome::failure(err),
    }
}

fn run_inner(request: &PanelRequest) -> Result<PanelOutcome, String> {
    let timeout = request
        .timeout_secs
        .map(Duration::from_secs)
        .unwrap_or(DEFAULT_TIMEOUT)
        .clamp(Duration::from_secs(1), Duration::from_secs(60));
    let deadline = Instant::now() + timeout;

    let mut context = Context::default();
    apply_runtime_limits(&mut context);
    register_native_helpers(&mut context)?;

    // Every global the helper/bridge scripts read at eval time must be set
    // BEFORE evaluating either of them. Order bugs here surfaced as
    // ReferenceErrors on first console.log / store read.
    set_global(&mut context, "__encrypted", js_string_value("false"))?;
    let console_logs = JsValue::from_json(&JsonValue::Array(Vec::new()), &mut context)
        .map_err(|err| format!("init console logs: {err}"))?;
    set_global(&mut context, "__consoleLogs", console_logs)?;
    set_global(
        &mut context,
        "__panelModuleId",
        js_string_value(&request.module_id),
    )?;
    let store_json = serde_json::to_string(&request.store)
        .map_err(|err| format!("encode store snapshot: {err}"))?;
    set_global(
        &mut context,
        "__panelStoreSnapshot",
        js_string_value(&store_json),
    )?;
    let argument_json = serde_json::to_string(&request.argument)
        .map_err(|err| format!("encode argument: {err}"))?;
    set_global(
        &mut context,
        "__panelArgumentJson",
        js_string_value(&argument_json),
    )?;

    evaluate(&mut context, helper_script(), "panel helper")?;
    evaluate(&mut context, panel_bridge_script(), "panel bridge")?;

    // Top-level return is legal in Surge/Loon scripts; wrap in an IIFE.
    let wrapped = format!("(() => {{\n{}\n}})()", request.script);
    let mut script_error: Option<String> = None;
    if let Err(err) = evaluate(&mut context, &wrapped, &request.module_id) {
        script_error = Some(err);
    }

    // Pump promise jobs and timers until $done, quiescence, or deadline.
    loop {
        if let Err(err) = context.run_jobs() {
            if script_error.is_none() {
                script_error = Some(format!("run JS jobs failed: {err}"));
            }
            break;
        }
        if eval_bool(&mut context, "__panelState.done") {
            break;
        }
        let next_delay = eval_number(&mut context, "__panelNextTimerDelay()");
        if next_delay < 0.0 {
            // No timers pending. If the script neither finished nor threw,
            // it is waiting on something that will never arrive.
            if script_error.is_none() {
                script_error = Some(
                    "panel script ended without calling $done and has no pending timers"
                        .to_string(),
                );
            }
            break;
        }
        let now = Instant::now();
        if now >= deadline {
            if script_error.is_none() {
                script_error = Some(format!(
                    "panel script timed out after {}s",
                    timeout.as_secs()
                ));
            }
            break;
        }
        let wait = Duration::from_millis(next_delay.max(0.0) as u64)
            .min(deadline.duration_since(now));
        if !wait.is_zero() {
            std::thread::sleep(wait);
        }
        if let Err(err) = evaluate(&mut context, "__panelFireTimers()", "panel timers") {
            if script_error.is_none() {
                script_error = Some(err);
            }
            break;
        }
    }

    let logs = eval_json(&mut context, "JSON.stringify(__consoleLogs)")
        .and_then(|v| serde_json::from_value::<Vec<String>>(v).ok())
        .unwrap_or_default();
    // B-11: hard cap regardless of bridge behaviour.
    let notifications = eval_json(&mut context, "JSON.stringify(__panelState.notifications)")
        .and_then(|v| v.as_array().cloned())
        .unwrap_or_default()
        .into_iter()
        .take(20)
        .collect();
    let store_writes = eval_json(&mut context, "JSON.stringify(__panelState.storeWrites)")
        .and_then(|v| serde_json::from_value::<BTreeMap<String, Option<String>>>(v).ok())
        .unwrap_or_default();
    let done = eval_json(&mut context, "__panelState.resultJson").unwrap_or(JsonValue::Null);

    Ok(PanelOutcome {
        ok: script_error.is_none(),
        done,
        error: script_error,
        logs,
        notifications,
        store_writes,
    })
}

fn eval_bool(context: &mut Context, source: &str) -> bool {
    evaluate(context, source, "panel state")
        .map(|v| v.as_boolean().unwrap_or(false))
        .unwrap_or(false)
}

fn eval_number(context: &mut Context, source: &str) -> f64 {
    evaluate(context, source, "panel state")
        .ok()
        .and_then(|v| v.as_number())
        .unwrap_or(-1.0)
}

fn eval_json(context: &mut Context, source: &str) -> Option<JsonValue> {
    let value = evaluate(context, source, "panel state").ok()?;
    let text = value.to_string(context).ok()?.to_std_string_escaped();
    if text == "null" || text == "undefined" {
        return Some(JsonValue::Null);
    }
    serde_json::from_str(&text).ok()
}

/// Surge/Loon compatibility surface. Only what panel/generic scripts
/// actually use; implemented on top of the shared native fetch and the
/// helper script's fetch/console/Buffer.
fn panel_bridge_script() -> &'static str {
    r#"
const __panelState = {
  done: false,
  resultJson: "null",
  notifications: [],
  storeWrites: {},
  store: JSON.parse(__panelStoreSnapshot || "{}"),
  timers: [],
  nextTimerId: 1,
};
globalThis.__panelState = __panelState;

const $argument = (() => {
  try {
    const parsed = JSON.parse(__panelArgumentJson || "null");
    return parsed === null ? "" : parsed;
  } catch (e) {
    return "";
  }
})();
globalThis.$argument = $argument;
globalThis.$script = Object.freeze({ name: __panelModuleId, startTime: Date.now() });
globalThis.$environment = Object.freeze({ "dreambox-panel": true });

globalThis.$done = (result) => {
  if (__panelState.done) return;
  __panelState.done = true;
  __panelState.resultJson = JSON.stringify(result === undefined ? null : result);
};

globalThis.$persistentStore = Object.freeze({
  read(key) {
    const k = String(key);
    if (Object.prototype.hasOwnProperty.call(__panelState.storeWrites, k)) {
      return __panelState.storeWrites[k];
    }
    return Object.prototype.hasOwnProperty.call(__panelState.store, k)
      ? __panelState.store[k]
      : null;
  },
  write(value, key) {
    const k = String(key);
    __panelState.storeWrites[k] = value === null || value === undefined ? null : String(value);
    return true;
  },
});
// Quantumult X spelling of the same store.
globalThis.$prefs = Object.freeze({
  valueForKey(key) { return $persistentStore.read(key); },
  setValueForKey(value, key) { return $persistentStore.write(value, key); },
  removeValueForKey(key) { return $persistentStore.write(null, key); },
});

globalThis.$notification = Object.freeze({
  post(title, subtitle, body, options) {
    if (__panelState.notifications.length < 20) {
      __panelState.notifications.push({
        title: String(title ?? ""),
        subtitle: String(subtitle ?? ""),
        body: String(body ?? ""),
        options: options === undefined ? null : options,
      });
    }
  },
});

// Timers: JS-side queue, the Rust loop sleeps until the next due time and
// calls __panelFireTimers(). setInterval is capped by the run deadline.
const __panelSetTimer = (callback, delay, interval) => {
  const id = __panelState.nextTimerId++;
  const ms = Math.max(0, Number(delay) || 0);
  __panelState.timers.push({
    id,
    due: Date.now() + ms,
    interval: interval ? Math.max(10, ms) : 0,
    callback,
  });
  return id;
};
globalThis.setTimeout = (callback, delay, ...args) =>
  __panelSetTimer(() => callback(...args), delay, false);
globalThis.setInterval = (callback, delay, ...args) =>
  __panelSetTimer(() => callback(...args), delay, true);
const __panelClearTimer = (id) => {
  __panelState.timers = __panelState.timers.filter((t) => t.id !== id);
};
globalThis.clearTimeout = __panelClearTimer;
globalThis.clearInterval = __panelClearTimer;
globalThis.__panelNextTimerDelay = () => {
  if (__panelState.timers.length === 0) return -1;
  const next = Math.min(...__panelState.timers.map((t) => t.due));
  return Math.max(0, next - Date.now());
};
globalThis.__panelFireTimers = () => {
  const now = Date.now();
  const due = __panelState.timers.filter((t) => t.due <= now);
  __panelState.timers = __panelState.timers.filter((t) => t.due > now);
  for (const timer of due) {
    if (timer.interval > 0) {
      timer.due = now + timer.interval;
      __panelState.timers.push(timer);
    }
    timer.callback();
  }
};

// $httpClient: callback style, synchronous underneath (native fetch
// blocks). Scripts written against async callbacks still work; ordering
// relative to timers is the only observable difference.
const __panelHttp = (method) => (options, callback) => {
  const opts = typeof options === "string" ? { url: options } : (options || {});
  const request = {
    url: String(opts.url || ""),
    method,
    headers: opts.headers || {},
  };
  if (opts.body !== undefined) {
    request.body = typeof opts.body === "string" ? opts.body : JSON.stringify(opts.body);
  }
  if (opts.timeout !== undefined) {
    request.timeoutSecs = Math.max(1, Math.ceil(Number(opts.timeout) || 0));
  }
  let payload;
  try {
    payload = JSON.parse(__fetchNative(JSON.stringify(request)));
  } catch (error) {
    if (typeof callback === "function") callback(String(error), null, null);
    return;
  }
  const response = {
    status: payload.status,
    statusCode: payload.status,
    headers: payload.headers || {},
  };
  if (typeof callback === "function") callback(null, response, payload.body);
};
globalThis.$httpClient = Object.freeze({
  get: __panelHttp("GET"),
  post: __panelHttp("POST"),
  put: __panelHttp("PUT"),
  delete: __panelHttp("DELETE"),
  head: __panelHttp("HEAD"),
  patch: __panelHttp("PATCH"),
});
// Quantumult X promise spelling.
globalThis.$task = Object.freeze({
  fetch: async (options) => {
    const opts = typeof options === "string" ? { url: options } : (options || {});
    const response = await fetch(opts.url, {
      method: opts.method || "GET",
      headers: opts.headers || {},
      body: opts.body,
    });
    const headers = {};
    for (const [k, v] of Object.entries(response.headers)) headers[k] = v;
    return {
      statusCode: response.status,
      headers,
      body: await response.text(),
    };
  },
});

if (typeof globalThis.atob === "undefined") {
  globalThis.atob = (value) => __b64dNative(String(value));
}
if (typeof globalThis.btoa === "undefined") {
  globalThis.btoa = (value) => __b64eNative(String(value));
}
if (typeof globalThis.TextEncoder === "undefined") {
  globalThis.TextEncoder = class TextEncoder {
    encode(value) {
      const text = String(value ?? "");
      const bytes = [];
      for (let i = 0; i < text.length; i++) {
        let code = text.codePointAt(i);
        if (code > 0xffff) i++;
        if (code < 0x80) bytes.push(code);
        else if (code < 0x800) bytes.push(0xc0 | (code >> 6), 0x80 | (code & 0x3f));
        else if (code < 0x10000) bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f));
        else bytes.push(0xf0 | (code >> 18), 0x80 | ((code >> 12) & 0x3f), 0x80 | ((code >> 6) & 0x3f), 0x80 | (code & 0x3f));
      }
      return new Uint8Array(bytes);
    }
  };
}
if (typeof globalThis.TextDecoder === "undefined") {
  globalThis.TextDecoder = class TextDecoder {
    decode(bytes) {
      const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes || []);
      let out = "";
      let i = 0;
      while (i < view.length) {
        const b = view[i];
        let code;
        if (b < 0x80) { code = b; i += 1; }
        else if ((b & 0xe0) === 0xc0) { code = ((b & 0x1f) << 6) | (view[i + 1] & 0x3f); i += 2; }
        else if ((b & 0xf0) === 0xe0) { code = ((b & 0x0f) << 12) | ((view[i + 1] & 0x3f) << 6) | (view[i + 2] & 0x3f); i += 3; }
        else { code = ((b & 0x07) << 18) | ((view[i + 1] & 0x3f) << 12) | ((view[i + 2] & 0x3f) << 6) | (view[i + 3] & 0x3f); i += 4; }
        out += String.fromCodePoint(code);
      }
      return out;
    }
  };
}
"#
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(script: &str) -> PanelOutcome {
        run_panel_script(PanelRequest {
            module_id: "testmod".to_string(),
            script: script.to_string(),
            argument: JsonValue::String("arg1".to_string()),
            store: BTreeMap::from([("token".to_string(), "abc".to_string())]),
            timeout_secs: Some(10),
        })
    }

    #[test]
    fn panel_console_first_line_and_done() {
        let outcome = run(
            r#"
            console.log("first line", $argument);
            $done({ title: "电费", content: "余额 56.20" });
            "#,
        );
        assert!(outcome.ok, "{:?}", outcome.error);
        assert_eq!(outcome.done["title"], "电费");
        assert_eq!(outcome.logs.len(), 1);
        assert!(outcome.logs[0].contains("first line") && outcome.logs[0].contains("arg1"), "{:?}", outcome.logs);
    }

    #[test]
    fn panel_store_notification_and_timer() {
        let outcome = run(
            r#"
            const token = $persistentStore.read("token");
            $persistentStore.write("xyz", "token");
            $persistentStore.write(null, "gone");
            $notification.post("t", "s", "b");
            setTimeout(() => $done({ token }), 30);
            "#,
        );
        assert!(outcome.ok, "{:?}", outcome.error);
        assert_eq!(outcome.done["token"], "abc");
        assert_eq!(
            outcome.store_writes.get("token"),
            Some(&Some("xyz".to_string()))
        );
        assert_eq!(outcome.store_writes.get("gone"), Some(&None));
        assert_eq!(outcome.notifications.len(), 1);
    }

    #[test]
    fn panel_async_fetch_and_interval_cap() {
        let outcome = run(
            r#"
            let ticks = 0;
            const id = setInterval(() => { ticks++; }, 10);
            (async () => {
              await new Promise((resolve) => setTimeout(resolve, 45));
              clearInterval(id);
              $done({ ticks: ticks >= 2 });
            })();
            "#,
        );
        assert!(outcome.ok, "{:?}", outcome.error);
        assert_eq!(outcome.done["ticks"], true);
    }

    #[test]
    fn panel_infinite_loop_is_interrupted_by_runtime_limits() {
        // B-01: must return (with an error), not hang the test thread.
        let outcome = run("while (true) {}");
        assert!(!outcome.ok, "{:?}", outcome.done);
    }

    #[test]
    fn panel_script_error_is_reported_not_panicked() {
        let outcome = run("throw new Error('boom');");
        assert!(!outcome.ok);
        assert!(outcome.error.unwrap_or_default().contains("boom"));
    }

    #[test]
    fn panel_http_client_against_local_server() {
        use std::io::{Read as _, Write as _};
        use std::net::TcpListener;
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept");
            let mut buf = [0u8; 8192];
            let _ = stream.read(&mut buf);
            let _ = stream.write_all(
                b"HTTP/1.1 200 OK\r\ncontent-type: application/json\r\nconnection: close\r\n\r\n{\"remain\":120}",
            );
        });
        let script = format!(
            r#"
            $httpClient.get("http://{addr}/sub", (error, response, data) => {{
              if (error) {{ $done({{ error: String(error) }}); return; }}
              $done({{ status: response.status, remain: JSON.parse(data).remain }});
            }});
            "#
        );
        let outcome = run(&script);
        assert!(outcome.ok, "{:?}", outcome.error);
        assert_eq!(outcome.done["status"], 200);
        assert_eq!(outcome.done["remain"], 120);
    }
}
