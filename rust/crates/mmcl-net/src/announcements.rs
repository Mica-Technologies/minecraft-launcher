// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Remote announcements and kill switches (`AnnouncementManager`).
//!
//! `announce.json` carries `login`, `home`, `config`, `modpacksedit` (strings) and
//! `disableGameplay`, `disableModpacksEdit` (booleans). Each fetched file replaces the whole
//! state (a key it lacks, or has with the wrong type, is ""/false); a failed fetch keeps the
//! previous one. A `rust` block may override any of the six for this launcher and carries an
//! `endOfLife` notice (parsed, not shown); the `java` block is never read.
//! [`Announcements::start_check_async`] is idempotent
//! while a fetch is in flight; [`Announcements::check_future`] returns the last one so a screen
//! can re-render when it settles. Dismissals last for the session and are keyed by the exact
//! text, so a changed announcement shows again.

use std::collections::HashSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock};

use futures::FutureExt;
use futures::future::{BoxFuture, Shared};
use mmcl_i18n::t;
use parking_lot::{Mutex, RwLock};
use serde_json::Value;

use crate::bounded::{SMALL_JSON_MAX_BYTES, download_string_bounded};
use crate::pool::runtime_handle;

/// Where the announcements live.
pub const ANNOUNCEMENT_URL: &str = "https://micauseaststorage.blob.core.windows.net/mc-launcher-api/launcher-remote-config/announce.json";
/// Body cap.
pub const ANNOUNCEMENT_MAX_BYTES: u64 = SMALL_JSON_MAX_BYTES;

/// The announcement values.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct AnnouncementState {
    pub login: String,
    pub home: String,
    pub config: String,
    pub modpacks_edit: String,
    pub disable_gameplay: bool,
    pub disable_modpacks_edit: bool,
    /// The end-of-life notice from this launcher's block (parsed, not shown).
    pub end_of_life: Option<EndOfLife>,
}

/// Why a document could not be applied.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AnnouncementParseError(pub String);

fn as_string(v: &Value, key: &str) -> Result<String, AnnouncementParseError> {
    // Strict, as both launchers read the file: only a JSON string is text.
    match v {
        Value::String(s) => Ok(s.clone()),
        _ => Err(AnnouncementParseError(format!("{key} is not a string"))),
    }
}

fn as_bool(v: &Value, key: &str) -> Result<bool, AnnouncementParseError> {
    // Strict: only a JSON boolean (a string "true" is ignored).
    match v {
        Value::Bool(b) => Ok(*b),
        _ => Err(AnnouncementParseError(format!("{key} is not a boolean"))),
    }
}

/// The block of `announce.json` this launcher reads besides the top-level keys (the Java
/// launcher reads `java`).
pub const LAUNCHER_BLOCK: &str = "rust";
/// Longest end-of-life message kept, in characters.
pub const END_OF_LIFE_MESSAGE_MAX: usize = 500;
/// Longest end-of-life link label kept, in characters.
pub const END_OF_LIFE_LABEL_MAX: usize = 40;

/// An end-of-life notice from this launcher's block. Parsed so it can be shown later; the
/// launcher does not display it today.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct EndOfLife {
    /// The notice, cleaned and never blank.
    pub message: String,
    /// The button's `https:` link; `None` means no button.
    pub url: Option<String>,
    /// The button text; `None` means the localized "Learn more".
    pub link_label: Option<String>,
}

/// Text from the file with control and bidirectional-formatting characters removed, trimmed
/// and cut to `max` characters.
fn clean_text(s: &str, max: usize) -> String {
    let is_bidi = |c: char| matches!(c, '\u{061C}' | '\u{200E}' | '\u{200F}' | '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}');
    let kept: String = s
        .chars()
        .filter(|c| !c.is_control() && !is_bidi(*c))
        .collect();
    kept.trim()
        .chars()
        .take(max)
        .collect::<String>()
        .trim_end()
        .to_string()
}

impl EndOfLife {
    /// Reads `endOfLife` from a launcher block: `None` unless `message` is a non-blank string.
    /// A `url` that is not `https:` is dropped; a blank or wrong-typed `linkLabel` is the
    /// default.
    fn from_value(v: &Value) -> Option<EndOfLife> {
        let Value::Object(o) = v else {
            return None;
        };
        let message = match o.get("message") {
            Some(Value::String(s)) => clean_text(s, END_OF_LIFE_MESSAGE_MAX),
            _ => return None,
        };
        if message.is_empty() {
            return None;
        }
        let url = match o.get("url") {
            Some(Value::String(s)) => url::Url::parse(s.trim())
                .ok()
                .filter(|u| u.scheme() == "https" && u.host_str().is_some())
                .map(|u| u.to_string()),
            _ => None,
        };
        let link_label = match o.get("linkLabel") {
            Some(Value::String(s)) => Some(clean_text(s, END_OF_LIFE_LABEL_MAX)),
            _ => None,
        }
        .filter(|s| !s.is_empty());
        Some(EndOfLife {
            message,
            url,
            link_label,
        })
    }
}

impl AnnouncementState {
    /// Replaces the whole state with `body`'s: the six top-level keys (a missing, null or
    /// wrong-typed one is ""/false), then the same keys from this launcher's own block
    /// ([`LAUNCHER_BLOCK`]), each of which replaces the top-level value (an empty string clears
    /// the text; a null or wrong-typed one keeps the top-level value). The end-of-life notice
    /// comes from the block only. A block that is not an object is ignored. Types are strict:
    /// text must be a JSON string and switches JSON booleans. A body that is not a JSON object
    /// fails and changes nothing.
    pub fn apply_json(&mut self, body: &str) -> Result<(), AnnouncementParseError> {
        let v: Value =
            serde_json::from_str(body).map_err(|e| AnnouncementParseError(e.to_string()))?;
        let Value::Object(map) = v else {
            return Err(AnnouncementParseError("not a JSON object".into()));
        };
        let mut next = AnnouncementState::default();
        next.apply_keys(&map);
        let block = match map.get(LAUNCHER_BLOCK) {
            Some(Value::Object(b)) => Some(b),
            _ => None,
        };
        if let Some(b) = block {
            next.apply_keys(b);
        }
        next.end_of_life = block
            .and_then(|b| b.get("endOfLife"))
            .and_then(EndOfLife::from_value);
        *self = next;
        Ok(())
    }

    /// The six announcement keys of the right type in `map`; a wrong-typed one is logged and
    /// leaves its value as it was.
    fn apply_keys(&mut self, map: &serde_json::Map<String, Value>) {
        fn set<T>(slot: &mut T, r: Result<T, AnnouncementParseError>) {
            match r {
                Ok(v) => *slot = v,
                Err(e) => mmcl_log::debug(&e.0),
            }
        }
        if let Some(x) = map.get("login") {
            set(&mut self.login, as_string(x, "login"));
        }
        if let Some(x) = map.get("home") {
            set(&mut self.home, as_string(x, "home"));
        }
        if let Some(x) = map.get("config") {
            set(&mut self.config, as_string(x, "config"));
        }
        if let Some(x) = map.get("modpacksedit") {
            set(&mut self.modpacks_edit, as_string(x, "modpacksedit"));
        }
        if let Some(x) = map.get("disableGameplay") {
            set(&mut self.disable_gameplay, as_bool(x, "disableGameplay"));
        }
        if let Some(x) = map.get("disableModpacksEdit") {
            set(
                &mut self.disable_modpacks_edit,
                as_bool(x, "disableModpacksEdit"),
            );
        }
    }
}

/// A fetch that settles to `()`; clone it to await it from several places.
pub type CheckFuture = Shared<BoxFuture<'static, ()>>;

/// The announcement store.
#[derive(Default)]
pub struct Announcements {
    state: RwLock<AnnouncementState>,
    in_flight: Mutex<Option<(CheckFuture, Arc<AtomicBool>)>>,
    dismissed: Mutex<HashSet<String>>,
}

static GLOBAL: LazyLock<Arc<Announcements>> = LazyLock::new(|| Arc::new(Announcements::default()));

impl Announcements {
    /// The process-wide store.
    pub fn global() -> &'static Arc<Announcements> {
        &GLOBAL
    }

    /// Starts a fetch of [`ANNOUNCEMENT_URL`] unless one is in flight, and returns it.
    pub fn start_check_async(self: &Arc<Self>) -> CheckFuture {
        let mut slot = self.in_flight.lock();
        if let Some((f, done)) = slot.as_ref()
            && !done.load(Ordering::SeqCst)
        {
            return f.clone();
        }
        let me = self.clone();
        let done = Arc::new(AtomicBool::new(false));
        let done_task = done.clone();
        // The task marks itself done, so a new fetch can start even if nobody awaited this one.
        let task = runtime_handle().spawn(async move {
            me.check().await;
            done_task.store(true, Ordering::SeqCst);
        });
        let fut: BoxFuture<'static, ()> = async move {
            let _ = task.await;
        }
        .boxed();
        let shared = fut.shared();
        *slot = Some((shared.clone(), done));
        shared
    }

    /// The last fetch started, if any.
    pub fn check_future(&self) -> Option<CheckFuture> {
        self.in_flight.lock().as_ref().map(|(f, _)| f.clone())
    }

    /// Fetches and applies the announcements now. Failures are logged
    /// (`log.announcement.loadFailed`) and keep the previous values.
    pub async fn check(&self) {
        match download_string_bounded(ANNOUNCEMENT_URL, ANNOUNCEMENT_MAX_BYTES).await {
            Ok(body) => self.apply_body(&body),
            Err(e) => {
                mmcl_log::error_silent(&t!("log.announcement.loadFailed"));
                mmcl_log::throwable(&e);
            }
        }
    }

    /// Applies a fetched body (logs a parse failure).
    pub fn apply_body(&self, body: &str) {
        let mut st = self.state.write();
        if let Err(e) = st.apply_json(body) {
            mmcl_log::error_silent(&t!("log.announcement.loadFailed"));
            mmcl_log::debug(&e.0);
        }
    }

    /// A snapshot of every value.
    pub fn state(&self) -> AnnouncementState {
        self.state.read().clone()
    }

    pub fn login(&self) -> String {
        self.state.read().login.clone()
    }

    pub fn home(&self) -> String {
        self.state.read().home.clone()
    }

    pub fn config(&self) -> String {
        self.state.read().config.clone()
    }

    pub fn modpacks_edit(&self) -> String {
        self.state.read().modpacks_edit.clone()
    }

    pub fn disable_gameplay(&self) -> bool {
        self.state.read().disable_gameplay
    }

    pub fn disable_modpacks_edit(&self) -> bool {
        self.state.read().disable_modpacks_edit
    }

    /// Hides `text` for the rest of the session.
    pub fn dismiss_for_session(&self, text: &str) {
        if !text.is_empty() {
            self.dismissed.lock().insert(text.to_string());
        }
    }

    /// `true` when exactly this text was dismissed.
    pub fn is_dismissed(&self, text: &str) -> bool {
        self.dismissed.lock().contains(text)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn each_file_replaces_the_whole_state() {
        let mut s = AnnouncementState::default();
        s.apply_json(r#"{"login":"Maintenance tonight","disableGameplay":true}"#)
            .unwrap();
        assert_eq!(s.login, "Maintenance tonight");
        assert!(s.disable_gameplay);
        s.apply_json(r#"{"home":"Welcome"}"#).unwrap();
        assert_eq!(s.login, "", "a key the new file lacks resets");
        assert_eq!(s.home, "Welcome");
        assert!(!s.disable_gameplay);
        assert!(!s.disable_modpacks_edit);
    }

    #[test]
    fn a_failed_file_keeps_the_state_and_wrong_types_fall_back_alone() {
        let mut s = AnnouncementState::default();
        s.apply_json(r#"{"home":"kept","disableGameplay":true}"#)
            .unwrap();
        assert!(s.apply_json("not json").is_err());
        assert!(s.apply_json("[1]").is_err());
        assert_eq!(s.home, "kept");
        assert!(s.disable_gameplay);
        s.apply_json(
            r#"{"login":"a","home":{"x":1},"config":5,"modpacksedit":null,
                "disableGameplay":"true","disableModpacksEdit":true}"#,
        )
        .unwrap();
        assert_eq!(s.login, "a");
        assert_eq!(s.home, "", "an object is not text");
        assert_eq!(s.config, "", "a number is not text");
        assert_eq!(s.modpacks_edit, "");
        assert!(!s.disable_gameplay, "a string \"true\" is not a boolean");
        assert!(s.disable_modpacks_edit);
    }

    #[test]
    fn the_rust_block_overrides_and_the_java_block_is_ignored() {
        let mut s = AnnouncementState::default();
        s.apply_json(
            r#"{"login":"all","home":"all home","config":"cfg","disableGameplay":false,
                "java":{"home":"java only","disableGameplay":true,"endOfLife":{"message":"old"}},
                "rust":{"home":"rust only","login":"","disableModpacksEdit":true}}"#,
        )
        .unwrap();
        assert_eq!(s.home, "rust only");
        assert_eq!(s.login, "", "an empty string clears the text");
        assert_eq!(s.config, "cfg");
        assert!(!s.disable_gameplay);
        assert!(s.disable_modpacks_edit);
        assert_eq!(s.end_of_life, None, "never read from the java block");
    }

    #[test]
    fn a_block_that_is_not_an_object_is_ignored() {
        for block in [r#""text""#, "[1]", "true", "null"] {
            let mut s = AnnouncementState::default();
            s.apply_json(&format!(r#"{{"home":"h","rust":{block}}}"#))
                .unwrap();
            assert_eq!(s.home, "h");
        }
        let mut s = AnnouncementState::default();
        s.apply_json(
            r#"{"home":"h","config":"c","disableGameplay":true,
                "rust":{"home":5,"config":null,"disableGameplay":"false"}}"#,
        )
        .unwrap();
        assert_eq!(
            s.home, "h",
            "a wrong-typed block key keeps the top-level value"
        );
        assert_eq!(s.config, "c", "so does a null one");
        assert!(s.disable_gameplay);
    }

    #[test]
    fn end_of_life_is_parsed_from_the_rust_block_only_when_it_has_a_message() {
        let eol = |json: &str| {
            let mut s = AnnouncementState::default();
            s.apply_json(&format!(r#"{{"rust":{{"endOfLife":{json}}}}}"#))
                .unwrap();
            s.end_of_life
        };
        let e = eol(
            r#"{"message":"  Moving\u202e on\u0007  ","url":"https://example.com/new","linkLabel":"Get it"}"#,
        )
        .unwrap();
        assert_eq!(e.message, "Moving on");
        assert_eq!(e.url.as_deref(), Some("https://example.com/new"));
        assert_eq!(e.link_label.as_deref(), Some("Get it"));

        let e = eol(r#"{"message":"m","url":"http://example.com","linkLabel":"  "}"#).unwrap();
        assert_eq!(e.url, None, "only https links get a button");
        assert_eq!(e.link_label, None);
        let long = "x".repeat(600);
        let e = eol(&format!(r#"{{"message":"{long}","linkLabel":"{long}"}}"#)).unwrap();
        assert_eq!(e.message.chars().count(), END_OF_LIFE_MESSAGE_MAX);
        assert_eq!(e.link_label.unwrap().chars().count(), END_OF_LIFE_LABEL_MAX);
        assert_eq!(eol(r#"{"message":"   "}"#), None);
        assert_eq!(eol(r#"{"message":5}"#), None);
        assert_eq!(eol(r#""text""#), None);

        // A later document without the notice takes it away.
        let mut s = AnnouncementState::default();
        s.apply_json(r#"{"rust":{"endOfLife":{"message":"m"}}}"#)
            .unwrap();
        assert!(s.end_of_life.is_some());
        s.apply_json(r#"{"home":"h"}"#).unwrap();
        assert_eq!(s.end_of_life, None);
    }

    #[test]
    fn dismissal_is_keyed_by_exact_text() {
        let a = Announcements::default();
        a.dismiss_for_session("Old news");
        a.dismiss_for_session("");
        assert!(a.is_dismissed("Old news"));
        assert!(!a.is_dismissed("Old news!"));
        assert!(!a.is_dismissed(""));
    }

    #[test]
    fn apply_body_updates_the_store() {
        let a = Announcements::default();
        a.apply_body(r#"{"config":"c","modpacksedit":"m","disableModpacksEdit":true}"#);
        let st = a.state();
        assert_eq!((st.config.as_str(), st.modpacks_edit.as_str()), ("c", "m"));
        assert!(a.disable_modpacks_edit());
    }
}
