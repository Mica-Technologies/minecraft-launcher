// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! `mcpToolPoliciesMac`: the launcher's signature over the MCP tool policies, in the format
//! both launchers share.

use mmcl_config::keys::{MCP_TOOL_POLICIES_KEY, MCP_TOOL_POLICIES_MAC_KEY};
use mmcl_config::{Config, ConfigStore, StoreHooks};
use serde_json::Value;

const POLICIES: &str = r#"{"install_modpack":"ALWAYS_ALLOW"}"#;

#[test]
fn matches_the_shared_test_vector() {
    let secret: Vec<u8> = (0u8..32).collect();
    assert_eq!(
        Config::mcp_policy_mac(&secret, POLICIES),
        "65c6d04fedae9b6f9c8d76a2cf6df28954b4eb6e2718a2ccc71323c7dec15546"
    );
}

fn open(dir: &std::path::Path) -> Config {
    Config::new(ConfigStore::open(
        dir.join("configuration.json"),
        StoreHooks::default(),
    ))
}

#[test]
fn policies_set_here_are_signed_and_edits_elsewhere_are_not() {
    let dir = tempfile::tempdir().unwrap();
    let secret: Vec<u8> = (0u8..32).collect();
    std::fs::write(dir.path().join("machine-key.bin"), &secret).unwrap();
    let c = open(dir.path());
    c.set_mcp_tool_policies(POLICIES);
    assert!(c.mcp_tool_policies_signed());
    let mac = c.store().read(|d| {
        d.get(MCP_TOOL_POLICIES_MAC_KEY)
            .and_then(Value::as_str)
            .map(str::to_string)
    });
    assert_eq!(
        mac.as_deref(),
        Some(&*Config::mcp_policy_mac(&secret, POLICIES))
    );

    // The policies changed without the launcher (a settings file, another program).
    c.store().set_value(
        MCP_TOOL_POLICIES_KEY,
        Value::from(r#"{"uninstall_modpack":"ALWAYS_ALLOW"}"#),
    );
    assert!(!c.mcp_tool_policies_signed());

    // Signed with another install's secret.
    let other: Vec<u8> = (1u8..33).collect();
    c.store().set_value(
        MCP_TOOL_POLICIES_MAC_KEY,
        Value::from(Config::mcp_policy_mac(&other, &c.mcp_tool_policies())),
    );
    assert!(!c.mcp_tool_policies_signed());
}

#[test]
fn without_a_readable_secret_nothing_is_signed() {
    let dir = tempfile::tempdir().unwrap();
    let c = open(dir.path());
    c.set_mcp_tool_policies(POLICIES);
    assert!(!c.mcp_tool_policies_signed());
    std::fs::write(dir.path().join("machine-key.bin"), [7u8; 16]).unwrap();
    c.set_mcp_tool_policies(POLICIES);
    assert!(!c.mcp_tool_policies_signed(), "a short secret is not used");
}
