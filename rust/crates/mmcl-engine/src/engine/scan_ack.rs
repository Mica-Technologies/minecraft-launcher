// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The player's approvals of a pack's scan acknowledgements: stored in the launcher config
//! (`scanAckApprovalsByPack`, shared with the Java launcher) and asked for through the front
//! end's prompter. In server mode, or with no prompter installed, nobody is asked and nothing
//! new is approved.

use std::sync::Arc;

use futures::future::BoxFuture;
use mmcl_config::Config;
use mmcl_modpack::scan::{AckApprovals, AckPrompt};
use parking_lot::RwLock;

use super::Engine;

/// Asks the player whether a pack's acknowledgements may silence scan findings (the front
/// end's "Security scan" dialog). Resolves `true` only for "Allow and launch"; a closed
/// window is "Don't allow".
pub trait ScanAckPrompter: Send + Sync {
    fn ask(&self, prompt: AckPrompt) -> BoxFuture<'static, bool>;
}

/// The engine's [`AckApprovals`]: the config plus the installed prompter.
pub(crate) struct EngineAckApprovals {
    config: Config,
    client: bool,
    prompter: RwLock<Option<Arc<dyn ScanAckPrompter>>>,
}

impl EngineAckApprovals {
    pub(crate) fn new(config: Config, client: bool) -> Self {
        EngineAckApprovals {
            config,
            client,
            prompter: RwLock::new(None),
        }
    }
}

impl AckApprovals for EngineAckApprovals {
    fn is_approved(&self, pack_url: &str, approval: &str) -> bool {
        self.config.is_scan_ack_approved(pack_url, approval)
    }

    fn record(&self, pack_url: &str, approvals: &[String]) {
        self.config.add_scan_ack_approvals(pack_url, approvals);
    }

    fn ask(&self, prompt: AckPrompt) -> BoxFuture<'_, bool> {
        let prompter = if self.client {
            self.prompter.read().clone()
        } else {
            None
        };
        match prompter {
            Some(p) => p.ask(prompt),
            None => Box::pin(async { false }),
        }
    }
}

impl Engine {
    /// Installs the dialog that asks the player before a pack's own scan acknowledgements
    /// silence findings (client mode only; server mode never asks).
    pub fn set_scan_ack_prompter(&self, prompter: Arc<dyn ScanAckPrompter>) {
        *self.inner.scan_acks.prompter.write() = Some(prompter);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_config::{ConfigStore, Document};

    struct Yes;
    impl ScanAckPrompter for Yes {
        fn ask(&self, _prompt: AckPrompt) -> BoxFuture<'static, bool> {
            Box::pin(async { true })
        }
    }

    fn prompt() -> AckPrompt {
        AckPrompt {
            pack_name: "P".into(),
            items: Vec::new(),
        }
    }

    #[tokio::test]
    async fn only_a_client_with_a_prompter_asks() {
        let config = Config::new(ConfigStore::in_memory(Document::new()));
        let client = EngineAckApprovals::new(config.clone(), true);
        assert!(!client.ask(prompt()).await, "no prompter: no");
        *client.prompter.write() = Some(Arc::new(Yes));
        assert!(client.ask(prompt()).await);
        let server = EngineAckApprovals::new(config.clone(), false);
        *server.prompter.write() = Some(Arc::new(Yes));
        assert!(!server.ask(prompt()).await, "server mode never asks");

        client.record("https://x/p.json", &["K|||".to_string()]);
        assert!(server.is_approved("https://x/p.json", "K|||"));
    }
}
