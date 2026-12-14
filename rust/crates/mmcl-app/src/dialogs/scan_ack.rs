// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The "Security scan" question asked before a pack's own scan acknowledgements silence
//! findings (Java `GameModPack.askToApproveAcknowledgements`): the files, the finding kinds and
//! the pack author's reasons, with "Allow and launch" and "Don't allow".

use futures::future::BoxFuture;
use mmcl_i18n::{t, tf};
use mmcl_modpack::scan::AckPrompt;
use mmcl_ui::{Answer, GuiHandle, Question};

/// The question for `prompt`.
pub fn question(prompt: &AckPrompt) -> Question {
    Question::new(
        t!("scan.ack.prompt.title"),
        tf!("scan.ack.prompt.header", prompt.pack_name.as_str()),
        prompt.body(),
        t!("scan.ack.prompt.allow"),
        t!("scan.ack.prompt.deny"),
    )
}

/// Asks on the main window; a closed window or a launcher without one is "Don't allow".
pub struct GpuiScanAckPrompter {
    pub gui: GuiHandle,
}

impl mmcl_engine::ScanAckPrompter for GpuiScanAckPrompter {
    fn ask(&self, prompt: AckPrompt) -> BoxFuture<'static, bool> {
        let gui = self.gui.clone();
        Box::pin(async move {
            gui.is_started() && gui.ask_multiline(question(&prompt)).await == Answer::Primary
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_modpack::scan::AckPromptItem;

    #[test]
    fn the_question_names_the_pack_files_and_reasons() {
        let p = AckPrompt {
            pack_name: "Pack".into(),
            items: vec![AckPromptItem {
                file_name: "a.jar".into(),
                kind: "DISCORD_WEBHOOK".into(),
                reason: "status bot".into(),
            }],
        };
        let q = question(&p);
        assert_eq!(q.title, t!("scan.ack.prompt.title"));
        assert_eq!(q.header, tf!("scan.ack.prompt.header", "Pack"));
        assert_eq!(
            q.body,
            tf!(
                "scan.ack.prompt.item",
                "a.jar",
                "DISCORD_WEBHOOK",
                "status bot"
            )
        );
        assert_eq!(q.primary, t!("scan.ack.prompt.allow"));
        assert_eq!(q.secondary, t!("scan.ack.prompt.deny"));
    }
}
