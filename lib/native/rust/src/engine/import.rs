//! Module format importer: Egern YAML, Surge .sgmodule, Loon .plugin
//! converted into the Dreambox module JSON schema (see ModuleDef.kt).
//!
//! Conversion is strict about anything that would change behaviour:
//! unsupported sections (rewrite rules, cron scripts, map-local) are
//! reported by name instead of being silently dropped, so an installed
//! module never pretends to do more than it does.

use serde_json::{json, Map as JsonMap, Value as JsonValue};

/// Import one module document. Returns module JSON text on success.
pub fn import_module(text: &str, source_url: &str) -> Result<String, String> {
    let trimmed = text.trim_start_matches('\u{feff}').trim();
    if trimmed.starts_with('{') {
        return Err("already Dreambox module JSON".to_string());
    }
    let module = if looks_like_ini_module(trimmed) {
        import_ini_module(trimmed, source_url)?
    } else {
        import_egern_yaml(trimmed, source_url)?
    };
    serde_json::to_string(&module).map_err(|e| format!("encode module: {e}"))
}

fn looks_like_ini_module(text: &str) -> bool {
    text.lines().any(|line| {
        let line = line.trim();
        line.starts_with("#!name")
            || matches!(
                line.to_ascii_lowercase().as_str(),
                "[rule]" | "[script]" | "[mitm]" | "[panel]" | "[argument]" | "[rewrite]"
            )
    })
}

fn slugify(name: &str, source_url: &str) -> String {
    let mut slug = String::new();
    for ch in name.chars() {
        if ch.is_ascii_alphanumeric() {
            slug.push(ch.to_ascii_lowercase());
        } else if !slug.is_empty() && !slug.ends_with('-') {
            slug.push('-');
        }
    }
    let slug = slug.trim_matches('-').to_string();
    if !slug.is_empty() {
        return slug;
    }
    // Non-ASCII names (common for Chinese modules): fall back to the
    // file stem of the source URL, then a hash so ids stay stable.
    let stem = source_url
        .rsplit('/')
        .next()
        .unwrap_or("")
        .split(['.', '?', '#'])
        .next()
        .unwrap_or("");
    let stem_slug: String = stem
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .map(|c| c.to_ascii_lowercase())
        .collect();
    if !stem_slug.is_empty() {
        return stem_slug;
    }
    use sha2::{Digest, Sha256};
    let hash = Sha256::digest(name.as_bytes());
    format!("mod-{}", hex(&hash[..4]))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn base_module(name: &str, source_url: &str) -> JsonMap<String, JsonValue> {
    let mut map = JsonMap::new();
    map.insert("id".into(), json!(slugify(name, source_url)));
    map.insert("name".into(), json!(name));
    map.insert("desc".into(), json!(""));
    map.insert("author".into(), json!("未知"));
    map.insert("homepage".into(), json!(""));
    map.insert("version".into(), json!("1"));
    map.insert("category".into(), json!("导入"));
    map.insert("kind".into(), json!("rules"));
    map.insert("sourceUrl".into(), json!(source_url));
    map.insert("rules".into(), json!([]));
    map.insert("ruleProviders".into(), json!({}));
    map.insert("panels".into(), json!([]));
    map.insert("scriptings".into(), json!([]));
    map.insert("mitmIncludes".into(), json!([]));
    map.insert("mitmExcludes".into(), json!([]));
    map.insert("arguments".into(), json!([]));
    map
}

/// Surge/Loon rule policies we can honour. Anything else (a named policy
/// group from the author's config) cannot be resolved here.
fn normalize_rule(line: &str) -> Result<Option<String>, String> {
    let line = line.trim();
    if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
        return Ok(None);
    }
    // Strip inline comments Surge style: "DOMAIN,x,REJECT // note"
    let line = match line.find(" //") {
        Some(idx) => line[..idx].trim(),
        None => line,
    };
    let parts: Vec<&str> = line.split(',').map(|p| p.trim()).collect();
    if parts.len() < 3 {
        return Err(format!("rule format not understood: {line}"));
    }
    let kind = parts[0].to_ascii_uppercase();
    // RULE-SET with a URL is handled by the caller (needs provider synth).
    let policy = parts[2].to_ascii_uppercase();
    let allowed = [
        "DIRECT",
        "REJECT",
        "REJECT-DROP",
        "REJECT-IMG",
        "REJECT-DICT",
        "REJECT-ARRAY",
        "PROXY",
    ];
    if !allowed.contains(&policy.as_str()) {
        return Err(format!(
            "rule policy {policy} is a named group from the author's config and cannot be imported: {line}"
        ));
    }
    let mut out = vec![kind, parts[1].to_string(), policy];
    out.extend(parts[3..].iter().map(|p| p.to_string()));
    Ok(Some(out.join(",")))
}

/// Add a rule line, synthesizing a rule-provider for Surge URL RULE-SETs.
fn push_rule(
    module: &mut JsonMap<String, JsonValue>,
    line: &str,
) -> Result<(), String> {
    let trimmed = line.trim();
    let parts: Vec<&str> = trimmed.split(',').map(|p| p.trim()).collect();
    if parts.len() >= 3
        && parts[0].eq_ignore_ascii_case("RULE-SET")
        && (parts[1].starts_with("http://") || parts[1].starts_with("https://"))
    {
        let url = parts[1];
        let policy = parts[2].to_ascii_uppercase();
        use sha2::{Digest, Sha256};
        let hash = Sha256::digest(url.as_bytes());
        let provider_name = format!("rs-{}", hex(&hash[..4]));
        let behavior = if url.contains("ipcidr") || url.contains("ip-cidr") {
            "ipcidr"
        } else if url.ends_with(".mrs") {
            "domain"
        } else {
            "classical"
        };
        let format = if url.ends_with(".mrs") {
            "mrs"
        } else if url.ends_with(".txt") || url.ends_with(".list") {
            "text"
        } else {
            "yaml"
        };
        let providers = module
            .get_mut("ruleProviders")
            .and_then(|v| v.as_object_mut())
            .expect("ruleProviders object");
        providers.insert(
            provider_name.clone(),
            json!({
                "type": "http",
                "url": url,
                "behavior": behavior,
                "format": format,
                "interval": 86400,
            }),
        );
        let mut rule = format!("RULE-SET,{provider_name},{policy}");
        if parts.len() > 3 {
            rule.push(',');
            rule.push_str(&parts[3..].join(","));
        }
        push_rule_line(module, &rule);
        return Ok(());
    }
    if let Some(rule) = normalize_rule(line)? {
        push_rule_line(module, &rule);
    }
    Ok(())
}

fn push_rule_line(module: &mut JsonMap<String, JsonValue>, rule: &str) {
    if let Some(rules) = module.get_mut("rules").and_then(|v| v.as_array_mut())
        && !rules.iter().any(|r| r.as_str() == Some(rule))
    {
        rules.push(json!(rule));
    }
}

// ── Egern YAML ───────────────────────────────────────────────────────────

fn import_egern_yaml(text: &str, source_url: &str) -> Result<JsonValue, String> {
    let root = crate::engine::yaml::yaml_to_json(text)
        .map_err(|e| format!("parse Egern YAML: {e}"))?;
    let obj = root
        .as_object()
        .ok_or_else(|| "Egern module is not a YAML mapping".to_string())?;
    let name = obj
        .get("name")
        .and_then(|v| v.as_str())
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| "Egern module missing name".to_string())?;
    let mut module = base_module(name.trim(), source_url);
    if let Some(desc) = obj.get("description").and_then(|v| v.as_str()) {
        module.insert("desc".into(), json!(desc));
    }
    if let Some(author) = obj.get("author").and_then(|v| v.as_str()) {
        module.insert("author".into(), json!(author));
    }
    if let Some(homepage) = obj.get("homepage").and_then(|v| v.as_str()) {
        module.insert("homepage".into(), json!(homepage));
    }

    let mut unsupported: Vec<String> = Vec::new();
    for key in obj.keys() {
        match key.as_str() {
            "name" | "description" | "author" | "homepage" | "icon" | "compat_arguments"
            | "compat_arguments_schema" | "compat_arguments_desc" | "arguments"
            | "scriptings" | "mitm" | "rules" | "rule_sets" | "widgets" | "panels" => {}
            other => unsupported.push(other.to_string()),
        }
    }

    import_egern_arguments(obj, &mut module);
    import_egern_rules(obj, &mut module)?;
    import_egern_scriptings(obj, &mut module, &mut unsupported)?;
    import_egern_mitm(obj, &mut module);

    if !unsupported.is_empty() {
        return Err(format!(
            "module uses unsupported sections: {}",
            unsupported.join(", ")
        ));
    }
    Ok(JsonValue::Object(module))
}

fn scalar_to_string(value: &JsonValue) -> String {
    match value {
        JsonValue::String(s) => s.clone(),
        JsonValue::Bool(b) => b.to_string(),
        JsonValue::Number(n) => n.to_string(),
        JsonValue::Null => String::new(),
        other => other.to_string(),
    }
}

fn import_egern_arguments(obj: &JsonMap<String, JsonValue>, module: &mut JsonMap<String, JsonValue>) {
    let mut arguments: Vec<JsonValue> = Vec::new();
    let defaults = obj.get("compat_arguments").and_then(|v| v.as_object());
    let schema = obj
        .get("compat_arguments_schema")
        .and_then(|v| v.as_object());
    let mut keys: Vec<String> = Vec::new();
    if let Some(schema) = schema {
        keys.extend(schema.keys().cloned());
    }
    if let Some(defaults) = defaults {
        for key in defaults.keys() {
            if !keys.contains(key) {
                keys.push(key.clone());
            }
        }
    }
    // Native Egern arguments: list of {name, default_value, options...}
    if let Some(list) = obj.get("arguments").and_then(|v| v.as_array()) {
        for item in list {
            let Some(item) = item.as_object() else { continue };
            let Some(key) = item.get("name").and_then(|v| v.as_str()) else {
                continue;
            };
            arguments.push(json!({
                "key": key,
                "name": item.get("description").and_then(|v| v.as_str()).unwrap_or(key),
                "defaultValue": item.get("default_value").map(scalar_to_string).unwrap_or_default(),
                "options": item.get("options").cloned().unwrap_or_else(|| json!([])),
                "description": item.get("description").and_then(|v| v.as_str()).unwrap_or(""),
            }));
        }
    }
    for key in keys {
        let schema_item = schema.and_then(|s| s.get(&key)).and_then(|v| v.as_object());
        let default_value = defaults
            .and_then(|d| d.get(&key))
            .map(scalar_to_string)
            .or_else(|| {
                schema_item
                    .and_then(|s| s.get("default_value"))
                    .map(scalar_to_string)
            })
            .unwrap_or_default();
        arguments.push(json!({
            "key": key,
            "name": schema_item.and_then(|s| s.get("name")).and_then(|v| v.as_str()).unwrap_or(&key),
            "defaultValue": default_value,
            "options": schema_item.and_then(|s| s.get("options")).cloned().unwrap_or_else(|| json!([])),
            "description": schema_item.and_then(|s| s.get("description")).and_then(|v| v.as_str()).unwrap_or(""),
        }));
    }
    module.insert("arguments".into(), JsonValue::Array(arguments));
}

fn import_egern_rules(
    obj: &JsonMap<String, JsonValue>,
    module: &mut JsonMap<String, JsonValue>,
) -> Result<(), String> {
    if let Some(rules) = obj.get("rules").and_then(|v| v.as_array()) {
        for rule in rules {
            match rule {
                JsonValue::String(line) => push_rule(module, line)?,
                JsonValue::Object(map) => {
                    // Egern native rule objects, e.g.
                    // - domain_suffix: { match: example.com, policy: REJECT }
                    // - domain: example.com  (with sibling policy key)
                    let policy = map
                        .get("policy")
                        .and_then(|v| v.as_str())
                        .unwrap_or("REJECT");
                    let mut handled = false;
                    for (kind_key, kind) in [
                        ("domain", "DOMAIN"),
                        ("domain_suffix", "DOMAIN-SUFFIX"),
                        ("domain_keyword", "DOMAIN-KEYWORD"),
                        ("domain_regex", "DOMAIN-REGEX"),
                        ("ip_cidr", "IP-CIDR"),
                        ("ip_cidr6", "IP-CIDR6"),
                        ("geoip", "GEOIP"),
                        ("user_agent", "USER-AGENT"),
                        ("url_regex", "URL-REGEX"),
                        ("process_name", "PROCESS-NAME"),
                    ] {
                        if let Some(value) = map.get(kind_key) {
                            let (match_value, item_policy) = match value {
                                JsonValue::String(s) => (s.clone(), policy),
                                JsonValue::Object(inner) => (
                                    inner
                                        .get("match")
                                        .and_then(|v| v.as_str())
                                        .unwrap_or("")
                                        .to_string(),
                                    inner
                                        .get("policy")
                                        .and_then(|v| v.as_str())
                                        .unwrap_or(policy),
                                ),
                                _ => (String::new(), policy),
                            };
                            if !match_value.is_empty() {
                                push_rule(
                                    module,
                                    &format!("{kind},{match_value},{}", item_policy.to_ascii_uppercase()),
                                )?;
                                handled = true;
                            }
                        }
                    }
                    if !handled {
                        return Err(format!("unsupported Egern rule object: {rule}"));
                    }
                }
                other => return Err(format!("unsupported Egern rule entry: {other}")),
            }
        }
    }
    Ok(())
}

fn import_egern_scriptings(
    obj: &JsonMap<String, JsonValue>,
    module: &mut JsonMap<String, JsonValue>,
    unsupported: &mut Vec<String>,
) -> Result<(), String> {
    let mut scriptings: Vec<JsonValue> = Vec::new();
    let mut panels: Vec<JsonValue> = Vec::new();
    if let Some(list) = obj.get("scriptings").and_then(|v| v.as_array()) {
        for entry in list {
            let Some(entry) = entry.as_object() else {
                return Err(format!("unsupported scripting entry: {entry}"));
            };
            for (kind, body) in entry {
                let Some(body) = body.as_object() else {
                    return Err(format!("scripting {kind} is not a mapping"));
                };
                let name = body
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or(kind)
                    .to_string();
                let script_url = body
                    .get("script_url")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let argument = body
                    .get("env")
                    .and_then(|v| v.get("argument"))
                    .map(scalar_to_string)
                    .unwrap_or_default();
                match kind.as_str() {
                    "http_request" | "http_response" => {
                        let match_regex = body
                            .get("match")
                            .and_then(|v| v.as_str())
                            .ok_or_else(|| format!("scripting {name} missing match"))?;
                        scriptings.push(json!({
                            "name": name,
                            "phase": if kind == "http_request" { "request" } else { "response" },
                            "match": match_regex,
                            "script": "",
                            "scriptUrl": script_url,
                            "argument": argument,
                            "binaryBody": body.get("binary_body").and_then(|v| v.as_bool()).unwrap_or(false),
                            "bodyRequired": body.get("body_required").and_then(|v| v.as_bool()).unwrap_or(false),
                            "timeoutSecs": body.get("timeout").and_then(|v| v.as_u64()).unwrap_or(20),
                        }));
                    }
                    "widget" | "panel" | "generic" => {
                        panels.push(json!({
                            "id": slugify(&name, ""),
                            "title": name,
                            "script": "",
                            "scriptUrl": script_url,
                            "argument": argument,
                        }));
                    }
                    other => unsupported.push(format!("scriptings.{other}")),
                }
            }
        }
    }
    module.insert("scriptings".into(), JsonValue::Array(scriptings));
    module.insert("panels".into(), JsonValue::Array(panels));
    Ok(())
}

fn import_egern_mitm(obj: &JsonMap<String, JsonValue>, module: &mut JsonMap<String, JsonValue>) {
    let Some(mitm) = obj.get("mitm").and_then(|v| v.as_object()) else {
        return;
    };
    let hostnames = mitm.get("hostnames").and_then(|v| v.as_object());
    let includes = hostnames
        .and_then(|h| h.get("includes"))
        .and_then(|v| v.as_array())
        .map(|list| {
            list.iter()
                .filter_map(|v| v.as_str().map(|s| json!(s)))
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    let excludes = hostnames
        .and_then(|h| h.get("excludes"))
        .and_then(|v| v.as_array())
        .map(|list| {
            list.iter()
                .filter_map(|v| v.as_str().map(|s| json!(s)))
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    module.insert("mitmIncludes".into(), JsonValue::Array(includes));
    module.insert("mitmExcludes".into(), JsonValue::Array(excludes));
}

// ── Surge .sgmodule / Loon .plugin ───────────────────────────────────────

fn import_ini_module(text: &str, source_url: &str) -> Result<JsonValue, String> {
    let mut meta: BTreeMap<String, String> = BTreeMap::new();
    let mut sections: Vec<(String, Vec<String>)> = Vec::new();
    let mut current: Option<usize> = None;
    for raw_line in text.lines() {
        let line = raw_line.trim();
        if let Some(rest) = line.strip_prefix("#!") {
            if let Some((key, value)) = rest.split_once('=') {
                meta.insert(
                    key.trim().to_ascii_lowercase(),
                    value.trim().to_string(),
                );
            }
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') {
            let name = line[1..line.len() - 1].trim().to_ascii_lowercase();
            sections.push((name, Vec::new()));
            current = Some(sections.len() - 1);
            continue;
        }
        if line.is_empty() || line.starts_with('#') || line.starts_with("//") {
            continue;
        }
        if let Some(idx) = current {
            sections[idx].1.push(line.to_string());
        }
    }

    let name = meta
        .get("name")
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "module missing #!name".to_string())?
        .clone();
    let mut module = base_module(&name, source_url);
    if let Some(desc) = meta.get("desc") {
        module.insert("desc".into(), json!(desc));
    }
    if let Some(author) = meta.get("author") {
        module.insert("author".into(), json!(author));
    }
    if let Some(homepage) = meta.get("homepage") {
        module.insert("homepage".into(), json!(homepage));
    }

    let mut scriptings: Vec<JsonValue> = Vec::new();
    let mut panels: Vec<JsonValue> = Vec::new();
    let mut arguments: Vec<JsonValue> = Vec::new();
    let mut mitm_includes: Vec<JsonValue> = Vec::new();
    let mut unsupported: Vec<String> = Vec::new();

    for (section, lines) in &sections {
        match section.as_str() {
            "rule" => {
                for line in lines {
                    push_rule(&mut module, line)?;
                }
            }
            "script" => {
                for line in lines {
                    parse_ini_script_line(
                        line,
                        &mut scriptings,
                        &mut panels,
                        &mut unsupported,
                    )?;
                }
            }
            "panel" => {
                for line in lines {
                    // name = script-name=xxx,title=yyy
                    let Some((panel_name, rest)) = line.split_once('=') else {
                        continue;
                    };
                    let params = parse_ini_params(rest);
                    let title = params
                        .get("title")
                        .cloned()
                        .unwrap_or_else(|| panel_name.trim().to_string());
                    // Panel scripts are declared in [Script] as generic;
                    // reference by name is resolved by the host later.
                    panels.push(json!({
                        "id": slugify(panel_name.trim(), ""),
                        "title": title,
                        "script": "",
                        "scriptUrl": params.get("script-path").cloned().unwrap_or_default(),
                        "argument": params.get("argument").cloned().unwrap_or_default(),
                    }));
                }
            }
            "argument" => {
                for line in lines {
                    parse_ini_argument_line(line, &mut arguments);
                }
            }
            "mitm" => {
                for line in lines {
                    if let Some((key, value)) = line.split_once('=')
                        && key.trim().eq_ignore_ascii_case("hostname")
                    {
                        for host in value.split(',') {
                            let host = host
                                .trim()
                                .trim_start_matches("%APPEND%")
                                .trim()
                                .trim_start_matches('-');
                            if !host.is_empty() {
                                mitm_includes.push(json!(host));
                            }
                        }
                    }
                }
            }
            "general" | "host" => {
                unsupported.push(format!("[{section}]"));
            }
            other => unsupported.push(format!("[{other}]")),
        }
    }

    if !unsupported.is_empty() {
        return Err(format!(
            "module uses unsupported sections: {}",
            unsupported.join(", ")
        ));
    }
    module.insert("scriptings".into(), JsonValue::Array(scriptings));
    module.insert("panels".into(), JsonValue::Array(panels));
    module.insert("arguments".into(), JsonValue::Array(arguments));
    module.insert("mitmIncludes".into(), JsonValue::Array(mitm_includes));
    Ok(JsonValue::Object(module))
}

use std::collections::BTreeMap;

/// Parse `key=value,key2=value2` where values may contain commas inside
/// URLs/regexes only when quoted; Surge/Loon convention is that known
/// keys delimit. We split on commas that precede a known key.
fn parse_ini_params(text: &str) -> BTreeMap<String, String> {
    const KNOWN_KEYS: [&str; 16] = [
        "type",
        "pattern",
        "script-path",
        "requires-body",
        "binary-body-mode",
        "max-size",
        "timeout",
        "argument",
        "script-name",
        "title",
        "content",
        "style",
        "update-interval",
        "enable",
        "cronexp",
        "wake-system",
    ];
    let mut params = BTreeMap::new();
    let mut rest = text.trim();
    while !rest.is_empty() {
        let Some(eq) = rest.find('=') else { break };
        let key = rest[..eq].trim().to_ascii_lowercase();
        let after = &rest[eq + 1..];
        // Find the next ",known-key=" boundary.
        let mut end = after.len();
        for known in KNOWN_KEYS {
            let needle = format!(",{known}=");
            if let Some(idx) = after.find(&needle)
                && idx < end
            {
                end = idx;
            }
            let needle_spaced = format!(", {known}=");
            if let Some(idx) = after.find(&needle_spaced)
                && idx < end
            {
                end = idx;
            }
        }
        let value = after[..end].trim().trim_matches('"').to_string();
        params.insert(key, value);
        if end >= after.len() {
            break;
        }
        rest = after[end + 1..].trim_start();
    }
    params
}

fn parse_ini_script_line(
    line: &str,
    scriptings: &mut Vec<JsonValue>,
    panels: &mut Vec<JsonValue>,
    unsupported: &mut Vec<String>,
) -> Result<(), String> {
    // Surge: name = type=http-response,pattern=...,script-path=...
    // Loon:  http-response pattern script-path=... requires-body=true
    let (name, params) = if let Some((name, rest)) = line.split_once('=')
        && !name.trim().contains(' ')
        && (rest.contains("type=") || rest.contains("script-path="))
    {
        (name.trim().to_string(), parse_ini_params(rest))
    } else {
        let mut split = line.splitn(3, ' ');
        let kind = split.next().unwrap_or("").trim().to_ascii_lowercase();
        let pattern = split.next().unwrap_or("").trim().to_string();
        let rest = split.next().unwrap_or("");
        let mut params = parse_ini_params(&rest.replace(' ', ","));
        params.insert("type".into(), kind);
        params.insert("pattern".into(), pattern);
        (format!("script-{}", scriptings.len() + panels.len() + 1), params)
    };
    let kind = params
        .get("type")
        .cloned()
        .unwrap_or_default()
        .to_ascii_lowercase();
    let script_url = params.get("script-path").cloned().unwrap_or_default();
    let argument = params.get("argument").cloned().unwrap_or_default();
    let truthy = |key: &str| {
        params
            .get(key)
            .map(|v| matches!(v.trim().to_ascii_lowercase().as_str(), "1" | "true" | "yes"))
            .unwrap_or(false)
    };
    match kind.as_str() {
        "http-request" | "http-response" => {
            let pattern = params
                .get("pattern")
                .cloned()
                .ok_or_else(|| format!("script {name} missing pattern"))?;
            scriptings.push(json!({
                "name": name,
                "phase": if kind == "http-request" { "request" } else { "response" },
                "match": pattern,
                "script": "",
                "scriptUrl": script_url,
                "argument": argument,
                "binaryBody": truthy("binary-body-mode"),
                "bodyRequired": truthy("requires-body"),
                "timeoutSecs": params.get("timeout").and_then(|v| v.parse::<u64>().ok()).unwrap_or(20),
            }));
        }
        "generic" | "panel" => {
            panels.push(json!({
                "id": slugify(&name, ""),
                "title": name,
                "script": "",
                "scriptUrl": script_url,
                "argument": argument,
            }));
        }
        other => unsupported.push(format!("script type {other}")),
    }
    Ok(())
}

fn parse_ini_argument_line(line: &str, arguments: &mut Vec<JsonValue>) {
    // Surge: key = value
    //        key = select,opt1,opt2
    //        key = input,default
    let Some((key, rest)) = line.split_once('=') else {
        return;
    };
    let key = key.trim().to_string();
    let rest = rest.trim();
    let (default_value, options) = if let Some(options_text) = rest.strip_prefix("select,") {
        let options: Vec<String> = options_text
            .split(',')
            .map(|s| s.trim().to_string())
            .collect();
        (options.first().cloned().unwrap_or_default(), options)
    } else if let Some(default_text) = rest.strip_prefix("input,") {
        (default_text.trim().to_string(), Vec::new())
    } else {
        (rest.to_string(), Vec::new())
    };
    arguments.push(json!({
        "key": key,
        "name": key,
        "defaultValue": default_value,
        "options": options,
        "description": "",
    }));
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn egern_youtube_module() {
        let text = r#"
name: YouTube
description: test
author: 'someone'
compat_arguments:
  blockShorts: false
  captionLang: 'off'
compat_arguments_schema:
  blockShorts:
    name: 屏蔽Shorts按钮
    default_value: 'false'
    options: ['true', 'false']
scriptings:
- http_response:
    name: youtube.response
    script_url: https://example.com/youtube.response.js
    timeout: 20
    match: (?i:^https://youtubei\.googleapis\.com/youtubei/v1/browse)
    body_required: true
    binary_body: true
    env:
      argument: '{"blockShorts":{{{blockShorts}}}}'
mitm:
  hostnames:
    includes:
    - '*.googlevideo.com'
    - youtubei.googleapis.com
    excludes: []
"#;
        let out = import_module(text, "https://example.com/YouTube.yaml").unwrap();
        let value: JsonValue = serde_json::from_str(&out).unwrap();
        assert_eq!(value["id"], "youtube");
        assert_eq!(value["scriptings"][0]["phase"], "response");
        assert_eq!(value["scriptings"][0]["binaryBody"], true);
        assert_eq!(value["mitmIncludes"][0], "*.googlevideo.com");
        assert_eq!(value["arguments"][0]["key"], "blockShorts");
        assert_eq!(value["arguments"][0]["defaultValue"], "false");
    }

    #[test]
    fn surge_module_with_url_ruleset() {
        let text = r#"
#!name=Test Module
#!desc=demo
[Rule]
DOMAIN,ads.example.com,REJECT
RULE-SET,https://example.com/ads.list,REJECT
[Script]
yt = type=http-response,pattern=^https://youtubei\.googleapis\.com/,requires-body=1,binary-body-mode=1,script-path=https://example.com/yt.js,argument=foo
[MITM]
hostname = %APPEND% youtubei.googleapis.com, *.googlevideo.com
"#;
        let out = import_module(text, "https://example.com/test.sgmodule").unwrap();
        let value: JsonValue = serde_json::from_str(&out).unwrap();
        assert_eq!(value["id"], "test-module");
        assert_eq!(value["rules"].as_array().unwrap().len(), 2);
        assert!(value["rules"][1].as_str().unwrap().starts_with("RULE-SET,rs-"));
        assert_eq!(value["scriptings"][0]["binaryBody"], true);
        assert_eq!(value["mitmIncludes"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn unsupported_section_reported() {
        let text = "#!name=X\n[Rewrite]\n^https://a.com - reject\n";
        let err = import_module(text, "https://example.com/x.sgmodule").unwrap_err();
        assert!(err.contains("rewrite"), "{err}");
    }
}
