// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Settings export and import (Settings, System), in the format the Java launcher shares.
//!
//! Only plain preferences travel: [`TRANSFERABLE_KEYS`]. An export writes those keys and
//! nothing else, so a shared file never carries tokens, keys, accounts, the pack list, Java
//! arguments, proxy, link handling, scan or MCP settings. An import reads only those keys,
//! accepts a plain value of the same kind as the current one (text of at most
//! [`MAX_VALUE_LENGTH`] characters), and leaves every key absent from the file alone; the
//! caller shows [`Plan::changes`] and applies the plan only after the player confirms.

use serde_json::{Map, Value};

use crate::keys::{CONFIG_VERSION, CONFIG_VERSION_KEY, DISCORD_INVITES_ENABLE_KEY};
use crate::store::Document;

/// The settings an export writes and an import may change (the Java list, in its order).
pub const TRANSFERABLE_KEYS: [&str; 37] = [
    "minRAM",
    "maxRAM",
    "theme",
    "localeOverride",
    "debug",
    "enhancedLogging",
    "launcherUpdateCheck",
    "discordRpc",
    "discordInvites",
    "resizableWindows",
    "inGameConsole",
    "runningGamesDocked",
    "runningGamesDockHeight",
    "consoleLogMaxLines",
    "rgbEnable",
    "rgbBackend",
    "rgbEnableOpenRGB",
    "rgbEnableChromaNative",
    "rgbEnableChromaRest",
    "rgbEnableWindowsDL",
    "rgbEnableCorsair",
    "rgbEnableAsusAura",
    "rgbMenuEffectEnable",
    "rgbEffectStyle",
    "rgbUsePackColors",
    "rgbHighlightKeys",
    "backupAutoBeforeUpdate",
    "backupMaxCountPerPack",
    "backupMaxAgeDays",
    "backupIncludeSaves",
    "batteryThrottleEnable",
    "showPackBackgrounds",
    "wavyProgress",
    "reduceMotion",
    "uiScalePercent",
    "imageCycleInterval",
    "imageCycleShuffle",
];

/// Longest imported text value accepted, in characters.
pub const MAX_VALUE_LENGTH: usize = 64;

/// One setting an import would change; `from` is empty when the setting is not set yet.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Change {
    pub key: String,
    pub from: String,
    pub to: String,
}

/// What an import would do.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Plan {
    /// Every change, in [`TRANSFERABLE_KEYS`] order.
    pub changes: Vec<Change>,
    /// The file's other entries, left alone (not transferable, or not an acceptable value).
    pub skipped: Vec<String>,
    values: Map<String, Value>,
}

impl Plan {
    pub fn changes_anything(&self) -> bool {
        !self.changes.is_empty()
    }
}

fn is_transferable(key: &str) -> bool {
    TRANSFERABLE_KEYS.contains(&key)
}

fn is_plain(v: &Value) -> bool {
    matches!(v, Value::Bool(_) | Value::Number(_) | Value::String(_))
}

/// The part of the settings an export writes.
pub fn exportable(config: &Document) -> Map<String, Value> {
    let mut out = Map::new();
    for key in TRANSFERABLE_KEYS {
        if let Some(v) = config.get(key).filter(|v| is_plain(v)) {
            out.insert(key.to_string(), v.clone());
        }
    }
    // Says which settings format wrote the file (see `invites_setting_is_a_choice`). Rust and
    // Java number the format the same way, so a file from either launcher reads alike.
    out.insert(CONFIG_VERSION_KEY.to_string(), Value::from(CONFIG_VERSION));
    out
}

/// The first settings format in which Discord invites are off unless the player chose them.
pub const INVITES_OPT_IN_VERSION: i64 = 8;

/// Whether a file's Discord invites value was a choice. Exports written before invites became
/// opt-in carry no version, and their value is only the old default (on), so it is not
/// imported.
fn invites_setting_is_a_choice(imported: &Map<String, Value>) -> bool {
    imported
        .get(CONFIG_VERSION_KEY)
        .and_then(Value::as_f64)
        .is_some_and(|v| v >= INVITES_OPT_IN_VERSION as f64)
}

/// What importing `imported` into `current` would change. `None` when the file does not hold
/// a JSON object.
pub fn plan(current: &Document, imported: &Value) -> Option<Plan> {
    let Value::Object(imported) = imported else {
        return None;
    };
    let mut plan = Plan::default();
    let invites_trusted = invites_setting_is_a_choice(imported);
    for (key, value) in imported {
        if key == CONFIG_VERSION_KEY {
            continue;
        }
        if !is_transferable(key)
            || !acceptable(current.get(key), value)
            || (key == DISCORD_INVITES_ENABLE_KEY && !invites_trusted)
        {
            plan.skipped.push(key.clone());
        }
    }
    for key in TRANSFERABLE_KEYS {
        let Some(value) = imported.get(key) else {
            continue;
        };
        if key == DISCORD_INVITES_ENABLE_KEY && !invites_trusted {
            continue;
        }
        let existing = current.get(key);
        if !acceptable(existing, value) || existing == Some(value) {
            continue;
        }
        plan.changes.push(Change {
            key: key.to_string(),
            from: existing
                .filter(|v| !v.is_null())
                .map(text_of)
                .unwrap_or_default(),
            to: text_of(value),
        });
        plan.values.insert(key.to_string(), value.clone());
    }
    Some(plan)
}

/// Applies a confirmed plan to `config`.
pub fn apply(config: &mut Document, plan: &Plan) {
    for (key, value) in &plan.values {
        if is_transferable(key) {
            config.insert(key.clone(), value.clone());
        }
    }
}

fn acceptable(existing: Option<&Value>, value: &Value) -> bool {
    if !is_plain(value) {
        return false;
    }
    if let Value::String(s) = value
        && s.chars().count() > MAX_VALUE_LENGTH
    {
        return false;
    }
    match existing {
        Some(e) if is_plain(e) => std::mem::discriminant(e) == std::mem::discriminant(value),
        _ => true,
    }
}

fn text_of(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn doc(v: Value) -> Document {
        let Value::Object(m) = v else { panic!() };
        m
    }

    #[test]
    fn an_export_holds_only_plain_preferences() {
        let config = doc(json!({
            "theme": "dark", "minRAM": 2048, "mcpToken": "secret", "jvmArgs": "-x",
            "modpacks": ["https://a"], "debug": {"nested": true}
        }));
        let mut out = exportable(&config);
        assert_eq!(out.remove(CONFIG_VERSION_KEY), Some(json!(CONFIG_VERSION)));
        assert_eq!(Value::Object(out), json!({"minRAM": 2048, "theme": "dark"}));
    }

    #[test]
    fn an_old_export_cannot_switch_invites_back_on() {
        let current = doc(json!({ "discordInvites": false }));
        for old in [
            json!({ "discordInvites": true }),
            json!({ "discordInvites": true, "configVersion": 7 }),
            json!({ "discordInvites": true, "configVersion": "8" }),
        ] {
            let p = plan(&current, &old).unwrap();
            assert!(p.changes.is_empty(), "{old}");
            assert!(p.skipped.contains(&"discordInvites".to_string()), "{old}");
            assert!(!p.skipped.contains(&"configVersion".to_string()), "{old}");
        }
    }

    #[test]
    fn a_new_export_carries_the_invites_choice() {
        let exported = exportable(&doc(json!({ "discordInvites": true })));
        assert_eq!(exported.get("configVersion"), Some(&json!(8)));
        let mut current = doc(json!({ "discordInvites": false }));
        let p = plan(&current, &Value::Object(exported)).unwrap();
        assert_eq!(p.changes.len(), 1);
        assert!(p.skipped.is_empty());
        apply(&mut current, &p);
        assert_eq!(current.get("discordInvites"), Some(&json!(true)));
        // A Java export of the same version reads alike.
        let java = json!({ "discordInvites": true, "configVersion": 8 });
        assert_eq!(
            plan(&doc(json!({ "discordInvites": false })), &java)
                .unwrap()
                .changes
                .len(),
            1
        );
    }

    #[test]
    fn an_import_merges_plain_values_of_the_same_kind_and_lists_the_rest() {
        let current =
            doc(json!({"theme": "dark", "minRAM": 2048, "debug": false, "mcpToken": "t"}));
        let file = json!({
            "theme": "light", "minRAM": "lots", "debug": false, "maxRAM": 8192,
            "mcpToken": "mine", "jvmArgs": "-javaagent:x.jar", "rgbBackend": "x".repeat(65),
            "wavyProgress": [true]
        });
        let p = plan(&current, &file).unwrap();
        assert_eq!(
            p.changes,
            [
                Change {
                    key: "maxRAM".into(),
                    from: String::new(),
                    to: "8192".into()
                },
                Change {
                    key: "theme".into(),
                    from: "dark".into(),
                    to: "light".into()
                },
            ]
        );
        let mut skipped = p.skipped.clone();
        skipped.sort();
        assert_eq!(
            skipped,
            [
                "jvmArgs",
                "mcpToken",
                "minRAM",
                "rgbBackend",
                "wavyProgress"
            ]
        );
        let mut after = current.clone();
        apply(&mut after, &p);
        assert_eq!(after.get("theme"), Some(&json!("light")));
        assert_eq!(after.get("maxRAM"), Some(&json!(8192)));
        assert_eq!(after.get("mcpToken"), Some(&json!("t")), "left alone");
        assert_eq!(after.get("minRAM"), Some(&json!(2048)));
        assert!(plan(&current, &json!([1])).is_none());
        assert!(
            !plan(&current, &json!({"theme": "dark"}))
                .unwrap()
                .changes_anything()
        );
    }
}
