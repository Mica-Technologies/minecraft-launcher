// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! "Allow for this session" grants (Java `McpGrantStore`), in memory for one run.
//!
//! Keyed to the MCP session the launcher assigned at `initialize` (not the client's
//! self-reported name, which any client can copy), the tool, and the scope: the call's
//! declared arguments (see [`crate::tools::arguments::grant_scope`]). A later call is covered
//! only by the same session, tool and byte-identical scope. A grant ends with its session or
//! after its time, whichever is first; a reconnect is a new session and is asked again.

use std::collections::HashMap;

use parking_lot::Mutex;

/// One live grant.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Grant {
    /// The client's name at the time, for display only.
    pub client_name: String,
    /// Normalized (trimmed, lower-case).
    pub tool_name: String,
    pub expires_at_ms: u64,
}

#[derive(Clone)]
struct Entry {
    client_name: String,
    tool_name: String,
    expires_at_ms: u64,
}

/// The grants.
#[derive(Default)]
pub struct GrantStore {
    grants: Mutex<HashMap<String, Entry>>,
}

fn normalize(s: &str) -> Option<String> {
    let n = s.trim().to_lowercase();
    if n.is_empty() { None } else { Some(n) }
}

/// `session \0 tool \0 scope`: NUL because a printable separator is ambiguous; neither the
/// session id (hex) nor a tool name can contain it, and the scope is the last part.
fn key(session: &str, tool: &str, scope: &str) -> Option<String> {
    let session = session.trim();
    if session.is_empty() {
        return None;
    }
    Some(format!("{session}\0{}\0{scope}", normalize(tool)?))
}

impl GrantStore {
    pub fn new() -> GrantStore {
        GrantStore::default()
    }

    /// Grants `tool` with exactly `scope` to `session` until `expires_at_ms`. Ignored for a
    /// blank session or tool.
    pub fn grant(&self, session: &str, client: &str, tool: &str, scope: &str, expires_at_ms: u64) {
        let (Some(k), Some(t)) = (key(session, tool, scope), normalize(tool)) else {
            return;
        };
        self.grants.lock().insert(
            k,
            Entry {
                client_name: client.to_string(),
                tool_name: t,
                expires_at_ms,
            },
        );
    }

    /// When the grant expires; `0` when there is none.
    pub fn expiry_for(&self, session: &str, tool: &str, scope: &str) -> u64 {
        key(session, tool, scope)
            .and_then(|k| self.grants.lock().get(&k).map(|e| e.expires_at_ms))
            .unwrap_or(0)
    }

    /// Removes grants expiring at or before `now_ms`.
    pub fn purge_expired(&self, now_ms: u64) {
        self.grants.lock().retain(|_, e| e.expires_at_ms > now_ms);
    }

    pub fn revoke_all(&self) {
        self.grants.lock().clear();
    }

    /// Removes every grant of `session` (it ended).
    pub fn revoke_session(&self, session: &str) {
        let prefix = format!("{}\0", session.trim());
        self.grants.lock().retain(|k, _| !k.starts_with(&prefix));
    }

    /// The unexpired grants.
    pub fn live_grants(&self, now_ms: u64) -> Vec<Grant> {
        let mut v: Vec<Grant> = self
            .grants
            .lock()
            .values()
            .filter(|e| e.expires_at_ms > now_ms)
            .map(|e| Grant {
                client_name: e.client_name.clone(),
                tool_name: e.tool_name.clone(),
                expires_at_ms: e.expires_at_ms,
            })
            .collect();
        v.sort_by(|a, b| (&a.client_name, &a.tool_name).cmp(&(&b.client_name, &b.tool_name)));
        v
    }

    /// Every stored grant, expired ones included.
    pub fn len(&self) -> usize {
        self.grants.lock().len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SCOPE: &str = r#"[["friendlyName","Pack A"]]"#;

    #[test]
    fn a_grant_covers_only_its_session_tool_and_exact_scope() {
        let g = GrantStore::new();
        g.grant("s1", "Claude", "Set_Optional_Mod", SCOPE, 100);
        assert_eq!(g.expiry_for("s1", "set_optional_mod", SCOPE), 100);
        assert_eq!(
            g.expiry_for("s2", "set_optional_mod", SCOPE),
            0,
            "another session"
        );
        assert_eq!(g.expiry_for("s1", "other", SCOPE), 0);
        assert_eq!(
            g.expiry_for("s1", "set_optional_mod", r#"[["friendlyName","Pack B"]]"#),
            0
        );
        assert_eq!(g.expiry_for("s1", "set_optional_mod", ""), 0);
        assert_eq!(g.live_grants(0)[0].client_name, "Claude");
    }

    #[test]
    fn blank_sessions_and_tools_are_unusable() {
        let g = GrantStore::new();
        g.grant("", "c", "t", "", 100);
        g.grant("s", "c", "  ", "", 100);
        assert!(g.is_empty());
        assert_eq!(g.expiry_for("", "t", ""), 0);
    }

    #[test]
    fn purge_and_live_grants_skip_expired() {
        let g = GrantStore::new();
        g.grant("s", "c", "a", "", 10);
        g.grant("s", "c", "b", "", 20);
        assert_eq!(g.live_grants(10).len(), 1);
        assert_eq!(g.len(), 2);
        g.purge_expired(10);
        assert_eq!(g.len(), 1);
        assert_eq!(g.live_grants(0)[0].tool_name, "b");
    }

    #[test]
    fn an_ended_session_loses_its_grants() {
        let g = GrantStore::new();
        g.grant("s1", "c", "t", "", 10);
        g.grant("s10", "c", "t", "", 10);
        g.revoke_session("s1");
        assert_eq!(g.expiry_for("s1", "t", ""), 0);
        assert_eq!(g.expiry_for("s10", "t", ""), 10);
        g.revoke_all();
        assert!(g.is_empty());
    }
}
