// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Tool arguments against the tool's schema (shared rules with the Java launcher's
//! `McpToolArguments`): what a call may pass, what the consent prompt lists, and the scope a
//! session approval covers.

use serde_json::{Map, Value};

use super::Args;

/// Longest accepted argument value, in characters of its string form.
pub const MAX_VALUE_CHARS: usize = 4096;
/// Longest unknown argument name shown back in the error.
const SHOWN_NAME_CHARS: usize = 64;

fn properties(schema: &Value) -> Option<&Map<String, Value>> {
    schema.get("properties").and_then(Value::as_object)
}

fn declared_type<'a>(schema: &'a Value, name: &str) -> Option<&'a str> {
    properties(schema)?
        .get(name)?
        .get("type")
        .and_then(Value::as_str)
}

/// The string form of a primitive (a string as is, a number or boolean as written).
fn text_of(v: &Value) -> Option<String> {
    match v {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

/// Why `arguments` (the raw `params.arguments`) does not fit `schema`; `None` when it does.
///
/// It must be an object (or absent or null) whose every key the schema declares (a schema
/// without `properties` accepts none). A declared value may be null; otherwise it must be a
/// string, number or boolean, a `boolean` property also taking "true" or "false" in any case,
/// and its string form at most [`MAX_VALUE_CHARS`] characters.
pub fn rejection(schema: &Value, arguments: Option<&Value>) -> Option<String> {
    let args = match arguments {
        None | Some(Value::Null) => return None,
        Some(Value::Object(o)) => o,
        Some(_) => return Some("Tool arguments must be a JSON object".into()),
    };
    let declared = properties(schema);
    for (name, value) in args {
        if !declared.is_some_and(|p| p.contains_key(name)) {
            return Some(format!(
                "Unknown argument: \"{}\". Only the arguments in the tool's input schema are accepted.",
                mmcl_util::untrusted::single_line(name, SHOWN_NAME_CHARS)
            ));
        }
        if value.is_null() {
            continue;
        }
        let Some(text) = text_of(value) else {
            return Some(format!(
                "Argument \"{name}\" must be a string, number or boolean"
            ));
        };
        if declared_type(schema, name) == Some("boolean")
            && !value.is_boolean()
            && !(text.eq_ignore_ascii_case("true") || text.eq_ignore_ascii_case("false"))
        {
            return Some(format!("Argument \"{name}\" must be true or false"));
        }
        if text.chars().count() > MAX_VALUE_CHARS {
            return Some(format!(
                "Argument \"{name}\" is longer than {MAX_VALUE_CHARS} characters"
            ));
        }
    }
    None
}

/// The declared properties present in `args` with a primitive value, in the schema's order,
/// as `(name, value)` with the value in its string form.
pub fn present(schema: &Value, args: &Args) -> Vec<(String, String)> {
    let Some(props) = properties(schema) else {
        return Vec::new();
    };
    props
        .keys()
        .filter_map(|name| {
            let text = text_of(args.get(name)?)?;
            Some((name.clone(), text))
        })
        .collect()
}

/// The scope a session approval covers: the present declared arguments, values trimmed, as a
/// compact JSON array of `[name, value]` pairs (`[["friendlyName","Pack A"]]`); empty when
/// there are none. A later call is covered only by a byte-identical scope.
pub fn grant_scope(schema: &Value, args: &Args) -> String {
    let pairs: Vec<Value> = present(schema, args)
        .into_iter()
        .map(|(n, v)| Value::Array(vec![Value::String(n), Value::String(v.trim().to_string())]))
        .collect();
    if pairs.is_empty() {
        String::new()
    } else {
        serde_json::to_string(&Value::Array(pairs)).unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn schema() -> Value {
        json!({"type":"object","properties":{
            "friendlyName":{"type":"string"},
            "url":{"type":"string"},
            "includeSaves":{"type":"boolean"}
        }})
    }

    #[test]
    fn only_declared_primitive_arguments_pass() {
        let s = schema();
        assert_eq!(rejection(&s, None), None);
        assert_eq!(rejection(&s, Some(&json!(null))), None);
        assert_eq!(
            rejection(
                &s,
                Some(&json!({"friendlyName": "A", "url": null, "includeSaves": "TRUE"}))
            ),
            None
        );
        assert_eq!(
            rejection(&s, Some(&json!([1]))).as_deref(),
            Some("Tool arguments must be a JSON object")
        );
        let unknown = rejection(&s, Some(&json!({"evil\u{202e}": 1}))).unwrap();
        assert!(
            unknown.starts_with("Unknown argument: \"evil\""),
            "{unknown}"
        );
        assert!(rejection(&s, Some(&json!({"url": ["x"]}))).is_some());
        assert!(rejection(&s, Some(&json!({"url": {"a": 1}}))).is_some());
        assert!(rejection(&s, Some(&json!({"includeSaves": "yes"}))).is_some());
        assert!(rejection(&s, Some(&json!({"url": "x".repeat(4097)}))).is_some());
        assert_eq!(rejection(&s, Some(&json!({"url": "x".repeat(4096)}))), None);
        assert!(rejection(&json!({"type":"object"}), Some(&json!({"a": 1}))).is_some());
    }

    #[test]
    fn the_scope_is_the_present_arguments_in_schema_order() {
        let s = schema();
        let args = json!({"includeSaves": true, "friendlyName": "  Pack A "})
            .as_object()
            .unwrap()
            .clone();
        assert_eq!(
            grant_scope(&s, &args),
            r#"[["friendlyName","Pack A"],["includeSaves","true"]]"#
        );
        assert_eq!(grant_scope(&s, &Args::new()), "");
        assert_eq!(
            present(&s, &args),
            [
                ("friendlyName".to_string(), "  Pack A ".to_string()),
                ("includeSaves".to_string(), "true".to_string())
            ]
        );
    }
}
