// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! `scanAckApprovalsByPack`: the scan findings the player allowed a pack's acknowledgements to
//! silence, in the format both launchers share.

use mmcl_config::keys::SCAN_ACK_APPROVALS_BY_PACK_KEY;
use mmcl_config::{Config, ConfigStore, Document};
use serde_json::{Value, json};

const URL: &str = "https://example.com/pack.json";
const KEY: &str = "DISCORD_WEBHOOK|aa|bb|a/B.class";

fn inject(map: Option<Value>) -> Config {
    let mut doc = Document::new();
    if let Some(m) = map {
        doc.insert(SCAN_ACK_APPROVALS_BY_PACK_KEY.into(), m);
    }
    Config::new(ConfigStore::in_memory(doc))
}

#[test]
fn approvals_written_by_either_launcher_are_read() {
    let c = inject(Some(json!({ URL: [KEY, 5, null] })));
    assert!(c.is_scan_ack_approved(URL, KEY));
    assert!(!c.is_scan_ack_approved(URL, "DISCORD_WEBHOOK|aa|bb|other"));
    assert!(!c.is_scan_ack_approved("https://example.com/other.json", KEY));
    assert!(!c.is_scan_ack_approved("", KEY));
}

#[test]
fn malformed_entries_approve_nothing() {
    assert!(!inject(None).is_scan_ack_approved(URL, KEY));
    assert!(!inject(Some(json!("x"))).is_scan_ack_approved(URL, KEY));
    assert!(!inject(Some(json!({ URL: KEY }))).is_scan_ack_approved(URL, KEY));
}

#[test]
fn adding_keeps_what_is_there_and_adds_each_once() {
    let c = inject(Some(
        json!({ URL: ["OLD|||"], "https://x/y.json": ["Y|||"] }),
    ));
    c.add_scan_ack_approvals(
        URL,
        &[KEY.to_string(), KEY.to_string(), "OLD|||".to_string()],
    );
    assert!(c.is_scan_ack_approved(URL, KEY));
    assert!(c.is_scan_ack_approved(URL, "OLD|||"));
    assert!(c.is_scan_ack_approved("https://x/y.json", "Y|||"));
    let stored = c
        .store()
        .read(|d| d.get(SCAN_ACK_APPROVALS_BY_PACK_KEY).cloned());
    assert_eq!(stored.unwrap()[URL], json!(["OLD|||", KEY]));

    let fresh = inject(Some(json!("not an object")));
    fresh.add_scan_ack_approvals(URL, &[KEY.to_string()]);
    assert!(fresh.is_scan_ack_approved(URL, KEY));
    fresh.add_scan_ack_approvals("  ", &[KEY.to_string()]);
}
