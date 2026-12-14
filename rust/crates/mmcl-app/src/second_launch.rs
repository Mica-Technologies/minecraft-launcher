// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The single-instance hand-off (core-config-i18n §5.1 step 7, Java `handleSecondLaunch`).
//!
//! When the lock is held by another launcher, this process forwards its deep link (or
//! `mmcl://open`) to it and exits. A TUI start never forwards: it prints `tui.alreadyRunning`.
//!
//! When the holder's windows have frozen it answers `OK HUNG <pid>` (utilities-platform §6.17):
//! this launch asks whether to end it, ends that process by its id, takes the lock and carries
//! on starting in its place ([`Outcome::TakeOver`]). Every path that exits writes its own
//! `startup.log` line; a takeover returns to `main`, so the startup guard covers the rest of
//! its start exactly as it covers a first start.

use mmcl_core::args::first_launcher_uri;
use mmcl_platform::single_instance::{ForwardResult, OPEN_PAYLOAD, SingleInstance};

use crate::startup_guard::{self, DialogLevel};

/// How a second launch ends.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Outcome {
    /// Exit the process with this code.
    Exit(i32),
    /// The frozen launcher was ended and this process now holds the lock: start as usual.
    TakeOver,
}

/// What a second launch does, decided before any I/O.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Plan {
    /// TUI with no deep link: print `tui.alreadyRunning`, exit 0.
    TuiAlreadyRunning,
    /// Forward this payload to the running instance.
    Forward(String),
}

/// Decides what to do: the first deep link in argv wins; then a `.mmcjson` the launch was
/// opened with goes over as a `file:` URL (its path made absolute against `cwd`, which the
/// running launcher does not share); a TUI start without either never forwards.
pub fn plan(args: &[String], tui: bool) -> Plan {
    plan_in(args, tui, &std::env::current_dir().unwrap_or_default())
}

/// [`plan`] with the working directory given.
pub fn plan_in(args: &[String], tui: bool, cwd: &std::path::Path) -> Plan {
    if let Some(uri) = first_launcher_uri(args) {
        return Plan::Forward(uri.to_string());
    }
    let opened = mmcl_core::args::opened_mmcjson(&mmcl_core::args::strip_rust_only_flags(args))
        .and_then(|arg| mmcl_ui::shell::opened_mmcjson_url(arg, cwd));
    match opened {
        Some(url) => Plan::Forward(url),
        None if tui => Plan::TuiAlreadyRunning,
        None => Plan::Forward(OPEN_PAYLOAD.to_string()),
    }
}

/// The message key and arguments for a forward that was not delivered. The port is passed as
/// text (no digit grouping).
pub fn failure_message(result: ForwardResult, port: u16, bind_error: &str) -> String {
    match result {
        ForwardResult::DeliveredNoWindow => {
            mmcl_i18n::t!("startup.alreadyRunning.noWindow").into_owned()
        }
        ForwardResult::Rejected => mmcl_i18n::t!("startup.alreadyRunning.unreachable").into_owned(),
        ForwardResult::HolderNotResponding(_) => {
            mmcl_i18n::t!("startup.alreadyRunning.couldNotEnd").into_owned()
        }
        _ => mmcl_i18n::tf!("startup.portUnavailable", port.to_string(), bind_error),
    }
}

/// A frozen-holder reply that names no process, or one that is not this launcher run by this
/// user (`is_own`), counts as no launcher answering: whatever answered is never offered for
/// ending.
pub fn vet_reply(result: ForwardResult, is_own: impl Fn(u32) -> bool) -> ForwardResult {
    match result {
        ForwardResult::HolderNotResponding(pid) if !pid.is_some_and(&is_own) => {
            ForwardResult::Unreachable
        }
        other => other,
    }
}

/// The frozen holder's id, when this launch may offer to end it: a dialog can be shown (not
/// `--cli`, not headless) and the reply named a process other than this one.
pub fn offer_to_end(result: ForwardResult, no_dialog: bool) -> Option<u32> {
    match result {
        ForwardResult::HolderNotResponding(Some(pid))
            if !no_dialog && crate::watchdog::may_end(pid) =>
        {
            Some(pid)
        }
        _ => None,
    }
}

/// Runs the hand-off: exit with a code, or (a frozen launcher was ended) carry on starting.
pub fn run(args: &[String], tui: bool, headless: bool) -> Outcome {
    let lock = SingleInstance::global();
    match plan(args, tui) {
        Plan::TuiAlreadyRunning => {
            startup_guard::record("Second launch in TUI mode; another launcher is running");
            println!("{}", mmcl_i18n::t!("tui.alreadyRunning"));
            Outcome::Exit(0)
        }
        Plan::Forward(payload) => {
            let result = vet_reply(
                lock.forward(Some(&payload)),
                crate::watchdog::is_own_launcher_process,
            );
            startup_guard::record(&format!("Second launch hand-off: {result:?}"));
            if result.delivered() {
                return Outcome::Exit(0);
            }
            let no_dialog = tui || headless;
            let title = mmcl_core::AppIdentity::current().display_name;
            // The running copy's windows are frozen: it can never come forward, and before this
            // reply existed every later launch exited silently into it. Offer to end it.
            if let Some(pid) = offer_to_end(result, no_dialog)
                && let Some(outcome) = end_frozen_launcher(lock, pid, title)
            {
                return outcome;
            }
            let bind_error = lock.last_acquire_failure().unwrap_or_default();
            let body = failure_message(result, lock.port(), &bind_error);
            startup_guard::show_native_dialog(DialogLevel::Warning, title, &body, no_dialog);
            Outcome::Exit(1)
        }
    }
}

/// Asks whether to end the frozen launcher `pid` and does it. `None` when it could not be
/// ended or no question could be shown (the caller then says how to end it by hand);
/// `Some(Exit(1))` when the user chose not to.
fn end_frozen_launcher(lock: &SingleInstance, pid: u32, title: &str) -> Option<Outcome> {
    let answer = startup_guard::confirm_native_dialog(
        title,
        &mmcl_i18n::t!("startup.alreadyRunning.notResponding"),
        &mmcl_i18n::t!("startup.alreadyRunning.endAndStart"),
        &mmcl_i18n::t!("startup.alreadyRunning.cancel"),
        false,
    );
    match answer {
        Some(true) => {}
        Some(false) => {
            startup_guard::record(&format!(
                "Left the frozen launcher (pid {pid}) running; this launch exits"
            ));
            return Some(Outcome::Exit(1));
        }
        None => {
            // No way to ask: end nothing, and say how to end it by hand.
            startup_guard::record(&format!(
                "Could not ask whether to end the frozen launcher (pid {pid})"
            ));
            return None;
        }
    }
    if crate::watchdog::end_process_and_take_lock(pid, || lock.try_acquire()) {
        startup_guard::record(&format!(
            "Ended the frozen launcher (pid {pid}); starting in its place"
        ));
        return Some(Outcome::TakeOver);
    }
    startup_guard::record(&format!("Could not end the frozen launcher (pid {pid})"));
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    fn argv(a: &[&str]) -> Vec<String> {
        a.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn first_deep_link_is_forwarded() {
        assert_eq!(
            plan(&argv(&["-c", "mmcl://play?name=a", "MMCL://open"]), false),
            Plan::Forward("mmcl://play?name=a".into())
        );
    }

    #[test]
    fn a_double_clicked_mmcjson_goes_over_as_an_absolute_file_url() {
        let cwd = std::env::temp_dir();
        let Plan::Forward(url) = plan_in(&argv(&["Pack.mmcjson"]), false, &cwd) else {
            panic!("forwards");
        };
        assert_eq!(
            mmcl_ui::shell::mmcjson_path(&url),
            Some(cwd.join("Pack.mmcjson"))
        );
        // Not a pack name with more arguments, and a deep link still wins.
        assert_eq!(
            plan_in(&argv(&["-c", "Pack.mmcjson"]), false, &cwd),
            Plan::Forward(OPEN_PAYLOAD.into())
        );
        assert_eq!(
            plan_in(&argv(&["mmcl://open", "x.mmcjson"]), false, &cwd),
            Plan::Forward("mmcl://open".into())
        );
    }

    #[test]
    fn plain_second_launch_asks_for_the_window() {
        assert_eq!(plan(&argv(&[]), false), Plan::Forward(OPEN_PAYLOAD.into()));
        assert_eq!(
            plan(&argv(&["-c", "Pack"]), false),
            Plan::Forward(OPEN_PAYLOAD.into())
        );
    }

    #[test]
    fn tui_without_a_link_never_forwards() {
        assert_eq!(plan(&argv(&["--cli"]), true), Plan::TuiAlreadyRunning);
        assert_eq!(
            plan(&argv(&["--tui", "mmcl://open"]), true),
            Plan::Forward("mmcl://open".into())
        );
    }

    #[test]
    fn only_a_frozen_copy_of_this_launcher_is_ever_offered_for_ending() {
        let hung = ForwardResult::HolderNotResponding(Some(4242));
        assert_eq!(vet_reply(hung, |p| p == 4242), hung);
        assert_eq!(vet_reply(hung, |_| false), ForwardResult::Unreachable);
        assert_eq!(
            vet_reply(ForwardResult::HolderNotResponding(None), |_| true),
            ForwardResult::Unreachable
        );
        assert_eq!(
            vet_reply(ForwardResult::DeliveredNoWindow, |_| false),
            ForwardResult::DeliveredNoWindow
        );
        // The real check never matches this process or a process that is not running.
        assert!(!crate::watchdog::is_own_launcher_process(std::process::id()));
        assert!(!crate::watchdog::is_own_launcher_process(0));
        // The OS reveals this process's own program and user, so a real frozen copy can match.
        {
            use sysinfo::{Pid, ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};
            let me = Pid::from_u32(std::process::id());
            let mut sys = System::new();
            sys.refresh_processes_specifics(
                ProcessesToUpdate::Some(&[me]),
                ProcessRefreshKind::new()
                    .with_exe(UpdateKind::Always)
                    .with_user(UpdateKind::Always),
            );
            let p = sys.process(me).unwrap();
            assert!(p.exe().is_some() && p.user_id().is_some());
        }
        use std::path::Path;
        let exe = Some(Path::new("/opt/mica/launcher"));
        let other = Some(Path::new("/tmp/evil"));
        assert!(crate::watchdog::same_program_and_user(
            exe,
            exe,
            Some(&1),
            Some(&1)
        ));
        assert!(!crate::watchdog::same_program_and_user(
            other,
            exe,
            Some(&1),
            Some(&1)
        ));
        assert!(!crate::watchdog::same_program_and_user(
            exe,
            exe,
            Some(&2),
            Some(&1)
        ));
        assert!(!crate::watchdog::same_program_and_user(
            None,
            exe,
            Some(&1),
            Some(&1)
        ));
        assert!(!crate::watchdog::same_program_and_user::<u32>(
            exe, exe, None, None
        ));
    }

    #[test]
    fn only_a_frozen_holder_with_a_pid_and_a_dialog_is_offered_to_end() {
        let hung = ForwardResult::HolderNotResponding(Some(4242));
        assert_eq!(offer_to_end(hung, false), Some(4242));
        assert_eq!(offer_to_end(hung, true), None, "--cli or headless");
        assert_eq!(
            offer_to_end(ForwardResult::HolderNotResponding(None), false),
            None
        );
        let me = ForwardResult::HolderNotResponding(Some(std::process::id()));
        assert_eq!(offer_to_end(me, false), None, "never this process");
        assert_eq!(offer_to_end(ForwardResult::DeliveredNoWindow, false), None);
    }

    #[test]
    fn a_frozen_holder_that_was_not_ended_is_explained() {
        // Never a silent exit (issue #92): without a dialog, a pid, or after a failed end.
        let msg = failure_message(ForwardResult::HolderNotResponding(None), 47831, "x");
        assert_eq!(msg, mmcl_i18n::t!("startup.alreadyRunning.couldNotEnd"));
        for k in [
            "startup.alreadyRunning.notResponding",
            "startup.alreadyRunning.endAndStart",
            "startup.alreadyRunning.cancel",
            "startup.alreadyRunning.couldNotEnd",
        ] {
            assert!(mmcl_i18n::contains(k), "{k}");
        }
    }

    #[test]
    fn failure_messages_follow_the_result() {
        let no_window = failure_message(ForwardResult::DeliveredNoWindow, 47831, "x");
        assert_eq!(no_window, mmcl_i18n::t!("startup.alreadyRunning.noWindow"));
        let rejected = failure_message(ForwardResult::Rejected, 47831, "x");
        assert_eq!(
            rejected,
            mmcl_i18n::t!("startup.alreadyRunning.unreachable")
        );
        let port = failure_message(ForwardResult::Unreachable, 47831, "in use");
        assert!(port.contains("47831"), "{port}");
        assert!(!port.contains("47,831"), "{port}");
        assert!(port.contains("in use"), "{port}");
    }

    #[test]
    fn a_listener_that_could_not_prove_itself_is_never_offered_for_ending() {
        let r = vet_reply(ForwardResult::NotVerified, |_| true);
        assert_eq!(r, ForwardResult::NotVerified);
        assert!(!r.delivered());
        assert_eq!(offer_to_end(r, false), None);
        // The port-unavailable explanation, as when nothing answered.
        let msg = failure_message(r, 47831, "in use");
        assert_eq!(
            msg,
            failure_message(ForwardResult::Unreachable, 47831, "in use")
        );
    }
}
