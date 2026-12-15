// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The two one-time startup questions about the side-by-side Rust launcher.
//!
//! - **Java identity** (the default): when `~/.MicaMinecraftLauncherRS` exists and was not
//!   handled yet, offer once to bring over what the main folder lacks
//!   ([`mmcl_engine::engine::side_by_side`]). [`snapshot`] plans it before the engine starts
//!   (whether the main folder had a `configuration.json` must be read before the engine writes
//!   its defaults); [`check_once`] asks when the main window first shows a screen, ahead of the
//!   quick-start wizard. Bring Them Over copies, shuts the engine down, updates the config and
//!   relaunches the process; Skip records the choice so the offer never comes back.
//! - **Side-by-side identity** (the last `rs-` build): say once that the launcher has moved to
//!   the main Mica Minecraft Launcher, with a button to its latest release.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};

use gpui::{App, AsyncApp};
use mmcl_core::{AppIdentity, IdentityKind};
use mmcl_engine::Engine;
use mmcl_engine::engine::side_by_side::{self, Plan};
use mmcl_i18n::{t, tf};
use mmcl_ui::Question;
use mmcl_ui_kit::Answer;
use mmcl_ui_kit::notify;
use mmcl_util::startup_log;
use parking_lot::Mutex;

/// Where the moved notice sends the user.
pub const LATEST_RELEASE_URL: &str =
    "https://github.com/Mica-Technologies/minecraft-launcher/releases/latest";

/// The marker of the moved notice, at the root of the side-by-side data folder.
const MOVED_NOTICE_MARKER: &str = ".moved-notice-shown";

/// The plan [`snapshot`] made, waiting for [`check_once`].
static PENDING: Mutex<Option<Plan>> = Mutex::new(None);
/// Set while the offer is pending or on screen: the quick-start wizard waits for it.
static HOLDING: AtomicBool = AtomicBool::new(false);
/// Only check once per process.
static CHECKED: AtomicBool = AtomicBool::new(false);

/// Plans the offer before the engine starts (GUI client starts only). Does nothing for the
/// side-by-side identity, with `MMCL_DATA_DIR`, without a side-by-side folder or once handled.
pub fn snapshot() {
    let Some(source) = side_by_side::pending_source() else {
        return;
    };
    let target = mmcl_core::DataPaths::client();
    let had_config = target.config_file().is_file();
    let plan = side_by_side::plan(&source, target.root(), had_config);
    HOLDING.store(!plan.is_empty(), Ordering::SeqCst);
    *PENDING.lock() = Some(plan);
}

/// Whether the quick-start wizard must wait (the offer is pending or on screen).
pub fn holds_quick_start() -> bool {
    HOLDING.load(Ordering::SeqCst)
}

/// The offer's question for `plan`.
pub fn question(plan: &Plan) -> Question {
    let mut items = Vec::new();
    if !plan.accounts.is_empty() {
        items.push(tf!(
            "dialog.sideBySideImport.item.accounts",
            plan.accounts.len().to_string()
        ));
    }
    let packs = plan.packs.len() + plan.vanilla.len();
    if packs > 0 {
        items.push(tf!("dialog.sideBySideImport.item.packs", packs.to_string()));
    }
    if plan.settings {
        items.push(t!("dialog.sideBySideImport.item.settings").into_owned());
    }
    let list = items
        .iter()
        .map(|i| format!("\u{2022} {i}"))
        .collect::<Vec<_>>()
        .join("\n");
    let body = format!(
        "{}\n\n{list}\n\n{}",
        tf!(
            "dialog.sideBySideImport.body",
            plan.source.display().to_string()
        ),
        t!("dialog.sideBySideImport.footer")
    );
    Question::new(
        t!("dialog.sideBySideImport.title"),
        t!("dialog.sideBySideImport.header"),
        body,
        t!("dialog.sideBySideImport.button.import"),
        t!("dialog.sideBySideImport.button.skip"),
    )
}

/// The moved notice's question.
pub fn moved_question() -> Question {
    Question::new(
        t!("dialog.sideBySideMoved.title"),
        t!("dialog.sideBySideMoved.header"),
        t!("dialog.sideBySideMoved.body"),
        t!("dialog.sideBySideMoved.button.download"),
        t!("dialog.sideBySideMoved.button.later"),
    )
}

/// Runs the startup check once per process, from the main window's screen-shown hook.
pub fn check_once(engine: Engine, cx: &mut App) {
    if CHECKED.swap(true, Ordering::AcqRel) {
        return;
    }
    match AppIdentity::current().kind {
        IdentityKind::RustSideBySide => moved_notice(cx),
        IdentityKind::Java => {
            let Some(plan) = PENDING.lock().take() else {
                return;
            };
            offer(plan, engine, cx);
        }
    }
}

fn offer(plan: Plan, engine: Engine, cx: &mut App) {
    let source = plan.source.display().to_string();
    if plan.accounts_unreadable {
        mmcl_log::warn_silent(&tf!("log.sideBySideImport.noKey", source.as_str()));
    }
    for url in &plan.name_taken {
        mmcl_log::std(&tf!("log.sideBySideImport.packNameTaken", url.as_str()));
    }
    if plan.is_empty() {
        mmcl_log::std(&tf!("log.sideBySideImport.nothing", source.as_str()));
        if let Err(e) = side_by_side::record(&plan.source, "nothing") {
            mmcl_log::warn_silent(&tf!("log.sideBySideImport.markerFailed", e.to_string()));
        }
        HOLDING.store(false, Ordering::SeqCst);
        return;
    }
    mmcl_log::std(&tf!(
        "log.sideBySideImport.found",
        source.as_str(),
        plan.accounts.len().to_string(),
        (plan.packs.len() + plan.vanilla.len()).to_string()
    ));
    cx.spawn(async move |cx| run(plan, engine, cx).await)
        .detach();
}

async fn run(plan: Plan, engine: Engine, cx: &mut AsyncApp) {
    let source = plan.source.display().to_string();
    if mmcl_ui::dialogs::ask_multiline(cx, &question(&plan), None).await != Answer::Primary {
        startup_log::record("Skipped bringing things over from the side-by-side folder");
        mmcl_log::std(&tf!("log.sideBySideImport.declined", source.as_str()));
        if let Err(e) = side_by_side::record(&plan.source, "declined") {
            mmcl_log::warn_silent(&tf!("log.sideBySideImport.markerFailed", e.to_string()));
        }
        HOLDING.store(false, Ordering::SeqCst);
        cx.update(|cx| {
            super::quick_start::show_quick_start_if_needed(engine, super::Owner::Main, cx)
        });
        return;
    }
    notify::info(
        &t!("notification.sideBySideImport.title"),
        &t!("notification.sideBySideImport.body"),
    );
    startup_log::record("Bringing things over from the side-by-side folder");
    let task = engine.spawn({
        let engine = engine.clone();
        async move { engine.import_side_by_side(plan).await }
    });
    match task.await {
        Ok(Ok(report)) => {
            startup_log::record(&format!(
                "Brought over {} account(s) and {} modpack(s); {} failure(s)",
                report.accounts,
                report.packs,
                report.failures.len()
            ));
            if !report.complete() {
                mmcl_ui::dialogs::error(
                    cx,
                    &tf!(
                        "dialog.sideBySideImport.failed",
                        report.failures.len().to_string()
                    ),
                    None,
                )
                .await;
            }
            // The engine is shut down: the shell's restart relaunches the process.
            cx.update(crate::gui::restart_app);
        }
        Ok(Err(e)) => {
            HOLDING.store(false, Ordering::SeqCst);
            mmcl_ui::dialogs::error(cx, &e.message(), None).await;
        }
        Err(_) => HOLDING.store(false, Ordering::SeqCst),
    }
}

/// The moved notice's marker in this (side-by-side) build's data folder.
fn moved_marker() -> PathBuf {
    mmcl_core::DataPaths::client()
        .root()
        .join(MOVED_NOTICE_MARKER)
}

fn moved_notice(cx: &mut App) {
    let marker = moved_marker();
    if marker.exists() {
        return;
    }
    cx.spawn(async move |cx| {
        // Recorded first: the notice is shown once, however it is closed.
        let _ = std::fs::write(&marker, b"shown\n");
        mmcl_log::std(&t!("log.sideBySideMoved.shown"));
        if mmcl_ui::dialogs::ask(cx, &moved_question(), None).await == Answer::Primary
            && let Err(e) = mmcl_platform::open::open_url(LATEST_RELEASE_URL)
        {
            mmcl_log::warn_silent(&e.to_string());
        }
    })
    .detach();
}

#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_engine::engine::side_by_side::AccountItem;

    #[test]
    fn the_offer_lists_only_what_there_is() {
        let mut plan = Plan {
            source: PathBuf::from("/home/u/.MicaMinecraftLauncherRS"),
            ..Plan::default()
        };
        plan.accounts.push(AccountItem {
            uuid: "a".into(),
            display_name: "A".into(),
            last_used_ms: 0,
            has_meta: true,
        });
        let q = question(&plan);
        assert!(q.body.contains(".MicaMinecraftLauncherRS"), "{}", q.body);
        assert!(
            q.body
                .contains(&tf!("dialog.sideBySideImport.item.accounts", "1"))
        );
        assert!(
            !q.body
                .contains(&t!("dialog.sideBySideImport.item.settings").into_owned())
        );
        assert_eq!(q.primary, t!("dialog.sideBySideImport.button.import"));
        assert_eq!(q.secondary, t!("dialog.sideBySideImport.button.skip"));
    }

    #[test]
    fn the_moved_notice_points_at_the_latest_release() {
        assert_eq!(
            LATEST_RELEASE_URL,
            "https://github.com/Mica-Technologies/minecraft-launcher/releases/latest"
        );
        let q = moved_question();
        assert_eq!(q.primary, t!("dialog.sideBySideMoved.button.download"));
        for key in [
            "dialog.sideBySideMoved.title",
            "dialog.sideBySideMoved.header",
            "dialog.sideBySideMoved.body",
            "dialog.sideBySideMoved.button.later",
            "log.sideBySideMoved.shown",
        ] {
            assert!(mmcl_i18n::english(key).is_some(), "missing {key}");
        }
    }
}
