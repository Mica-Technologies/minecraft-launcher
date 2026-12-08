// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The pending reboot-delete install guard's prompt (Java
//! `PendingRebootDeleteGuard.checkOnceAsync` / `promptAndFix`, packaging-ci §9).
//!
//! Once per process, when the main window first shows a screen: scan the pending boot-time file
//! operations off the GUI thread ([`mmcl_platform::pending_reboot::find_threatened`]); if they
//! would delete the launcher's executable, ask on the main window whether to fix it. Fix Now
//! removes exactly those delete entries through an elevated PowerShell (on its own thread, it
//! can wait for the UAC prompt for minutes), scans again, then shows the fixed notification or
//! the failed message. Windows only; elsewhere, and for cargo build outputs, nothing happens.
//! Everything is best effort: a failed scan is logged and never stops the launcher.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};

use gpui::{App, AsyncApp};
use mmcl_i18n::{t, tf};
use mmcl_platform::pending_reboot;
use mmcl_ui::Question;
use mmcl_ui_kit::Answer;
use mmcl_ui_kit::notify;
use mmcl_util::startup_log;

/// Only check once per process, however many times a screen is shown.
static CHECKED: AtomicBool = AtomicBool::new(false);

/// Runs the check once per process and prompts on the main window if the install is at risk.
/// Call it from the main window's screen-shown hook. Does nothing off Windows or for a cargo
/// build output.
pub fn check_once(cx: &mut App) {
    if CHECKED.swap(true, Ordering::AcqRel) {
        return;
    }
    let Some(exe) = pending_reboot::install_exe() else {
        return;
    };
    cx.spawn(async move |cx| run(exe, cx).await).detach();
}

/// The question shown when `count` files are at risk.
pub fn question(count: usize) -> Question {
    Question::new(
        t!("dialog.installGuard.title"),
        t!("dialog.installGuard.header"),
        tf!("dialog.installGuard.body", count),
        t!("dialog.installGuard.button.fix"),
        t!("dialog.installGuard.button.later"),
    )
}

/// The failure text after a fix: `None` when nothing is left at risk.
pub fn fix_outcome(exit: i32, remaining: usize) -> Option<String> {
    (remaining > 0).then(|| format!("exit {exit}, {remaining} still queued"))
}

/// `[a, b]`, as Java printed the list in `log.installGuard.threatened`.
fn list_text(paths: &[String]) -> String {
    format!("[{}]", paths.join(", "))
}

async fn run(exe: PathBuf, cx: &mut AsyncApp) {
    let scan_exe = exe.clone();
    let scanned = cx
        .background_executor()
        .spawn(async move { pending_reboot::find_threatened(&scan_exe) })
        .await;
    let threatened = match scanned {
        Ok(found) if found.is_empty() => return,
        Ok(found) => found,
        Err(e) => {
            mmcl_log::error_silent(&format!("{}: {e}", t!("log.installGuard.checkFailed")));
            return;
        }
    };
    let list = list_text(&threatened);
    startup_log::record(&format!(
        "Pending reboot operations will delete {} install file(s): {list}",
        threatened.len()
    ));
    mmcl_log::warn_silent(&tf!(
        "log.installGuard.threatened",
        threatened.len(),
        list.as_str()
    ));

    // Multi-line so the body's paragraph break stays.
    if mmcl_ui::dialogs::ask_multiline(cx, &question(threatened.len()), None).await
        != Answer::Primary
    {
        startup_log::record("User postponed removing the pending install-file deletes");
        return;
    }

    // The elevated fix can wait on the UAC prompt for minutes: its own thread, not the pool.
    let (tx, rx) = futures::channel::oneshot::channel::<Option<String>>();
    let spawned = std::thread::Builder::new()
        .name("install-guard-fix".into())
        .spawn(move || {
            let _ = tx.send(fix(&threatened, &exe));
        });
    let outcome = match spawned {
        Ok(_) => rx
            .await
            .unwrap_or_else(|_| Some("the fix stopped unexpectedly".to_string())),
        Err(e) => Some(e.to_string()),
    };
    startup_log::record(&format!(
        "Pending install-file delete fix: {}",
        outcome.as_deref().unwrap_or("done")
    ));
    match outcome {
        None => notify::info(
            &t!("dialog.installGuard.fixed.title"),
            &t!("dialog.installGuard.fixed.body"),
        ),
        Some(reason) => {
            mmcl_ui::dialogs::error(
                cx,
                &tf!("dialog.installGuard.failed.body", reason.as_str()),
                None,
            )
            .await
        }
    }
}

/// Runs the elevated removal, logs its exit code and scans again. `None` when the executable is
/// no longer at risk, else what went wrong.
fn fix(threatened: &[String], exe: &std::path::Path) -> Option<String> {
    let exit = match pending_reboot::remove_pending_deletes(threatened) {
        Ok(exit) => exit,
        Err(e) => {
            mmcl_log::error_silent(&e);
            return Some(e);
        }
    };
    mmcl_log::std(&tf!("log.installGuard.fixExit", exit.to_string()));
    match pending_reboot::find_threatened(exe) {
        Ok(remaining) => fix_outcome(exit, remaining.len()),
        Err(e) => Some(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_question_offers_fix_now_and_not_now_with_the_count() {
        let q = question(2);
        assert_eq!(q.primary, t!("dialog.installGuard.button.fix"));
        assert_eq!(q.secondary, t!("dialog.installGuard.button.later"));
        assert!(q.body.contains('2'), "{}", q.body);
        assert!(!q.title.is_empty() && !q.header.is_empty());
    }

    #[test]
    fn the_outcome_is_done_only_when_nothing_is_left() {
        assert_eq!(fix_outcome(0, 0), None);
        assert_eq!(fix_outcome(1223, 0), None);
        assert_eq!(
            fix_outcome(1223, 1).as_deref(),
            Some("exit 1223, 1 still queued")
        );
    }

    #[test]
    fn the_logged_list_reads_like_java() {
        assert_eq!(list_text(&["a".into(), "b".into()]), "[a, b]");
        assert_eq!(list_text(&[]), "[]");
    }

    #[test]
    fn every_key_exists() {
        for key in [
            "dialog.installGuard.title",
            "dialog.installGuard.header",
            "dialog.installGuard.body",
            "dialog.installGuard.button.fix",
            "dialog.installGuard.button.later",
            "dialog.installGuard.fixed.title",
            "dialog.installGuard.fixed.body",
            "dialog.installGuard.failed.body",
            "log.installGuard.threatened",
            "log.installGuard.checkFailed",
            "log.installGuard.fixExit",
        ] {
            assert!(mmcl_i18n::english(key).is_some(), "missing {key}");
        }
    }
}
