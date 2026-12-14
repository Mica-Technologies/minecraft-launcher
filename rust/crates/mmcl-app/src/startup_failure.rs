// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The "launcher couldn't start" dialog (packaging-ci §3.7; Java's native starters
//! `starter.c` / `starter_unix.c`).
//!
//! Shown for a panic on the main thread before the first window, an engine that cannot start,
//! and a main window that cannot open. It names what happened, keeps the details (the panic
//! text) behind "Show details", and offers a fix: **Repair the installation** on Windows when
//! this executable belongs to an MSI install of this launcher (`msiexec /fpums`, then the
//! launcher starts again), otherwise **Download the launcher again** (the releases page), plus
//! **Open the log folder** and **Close**. Never in terminal or headless modes, at most once per
//! process, and not after an AppImage update rolled back (the previous version is already
//! starting).
//!
//! A native crash (an access violation in a driver) ends the process before any of this runs;
//! catching it needs a supervising process, which the spec leaves out of v1.

use std::sync::atomic::{AtomicBool, Ordering};

use mmcl_i18n::{t, tf};

/// What went wrong.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Failure {
    /// A panic before the first window (`detail` = the panic message and place).
    Crashed { detail: String },
    /// The engine or the main window could not start (`message` = the localized reason).
    CouldNotStart { message: String },
}

/// The fix the dialog offers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Fix {
    /// Windows MSI install: reinstall missing files from the cached installer.
    Repair,
    /// Anything else: open the download page.
    Download,
}

/// What the dialog says and offers.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Plan {
    pub heading: String,
    pub body: String,
    /// Behind "Show details"; empty for none.
    pub details: String,
    pub fix: Fix,
}

/// What the player chose.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Choice {
    Fix,
    Close,
}

/// Decides the dialog. `repairable`: this executable belongs to an MSI install of this
/// launcher.
pub fn plan(failure: &Failure, repairable: bool) -> Plan {
    let fix = if repairable {
        Fix::Repair
    } else {
        Fix::Download
    };
    match failure {
        Failure::Crashed { detail } => Plan {
            heading: t!("starter.crashed.heading").into_owned(),
            body: t!("starter.crashed.body.noCode").into_owned(),
            details: detail.clone(),
            fix,
        },
        Failure::CouldNotStart { message } => Plan {
            heading: t!("starter.failed.heading").into_owned(),
            body: message.clone(),
            details: String::new(),
            fix,
        },
    }
}

/// The fix button's label and note.
pub fn fix_label(fix: Fix) -> (String, String) {
    match fix {
        Fix::Repair => (
            t!("starter.button.repair").into_owned(),
            t!("starter.button.repair.note").into_owned(),
        ),
        Fix::Download => (
            t!("starter.button.download").into_owned(),
            t!("starter.button.download.note").into_owned(),
        ),
    }
}

/// Whether a dialog may be shown at all in this process.
static ALLOWED: AtomicBool = AtomicBool::new(false);
/// A window has been shown (a later panic is the running launcher's, not a start failure).
static WINDOW_SHOWN: AtomicBool = AtomicBool::new(false);
/// The dialog was shown already.
static SHOWN: AtomicBool = AtomicBool::new(false);
/// An AppImage update was rolled back by this panic: the previous version is starting.
static ROLLED_BACK: AtomicBool = AtomicBool::new(false);

/// Allows the dialog: called for a GUI client start only (not `-s`, `--cli`, helpers or a
/// headless environment).
pub fn allow() {
    ALLOWED.store(true, Ordering::SeqCst);
}

/// The first window is up; later panics are not start failures.
pub fn mark_window_shown() {
    WINDOW_SHOWN.store(true, Ordering::SeqCst);
}

/// The AppImage rollback ran.
pub fn mark_rolled_back() {
    ROLLED_BACK.store(true, Ordering::SeqCst);
}

/// Whether a panic now should show the dialog: allowed, on the main thread, before the first
/// window, not rolled back, not shown before.
pub fn should_show_for_panic(
    allowed: bool,
    main_thread: bool,
    window_shown: bool,
    rolled_back: bool,
    shown: bool,
) -> bool {
    allowed && main_thread && !window_shown && !rolled_back && !shown
}

/// The panic hook's part: shows the dialog for a start-up panic (see the module docs).
pub fn on_panic(info: &std::panic::PanicHookInfo<'_>) {
    let main_thread = std::thread::current().name() == Some("main");
    if !should_show_for_panic(
        ALLOWED.load(Ordering::SeqCst),
        main_thread,
        WINDOW_SHOWN.load(Ordering::SeqCst),
        ROLLED_BACK.load(Ordering::SeqCst),
        SHOWN.load(Ordering::SeqCst),
    ) {
        return;
    }
    show(&Failure::Crashed {
        detail: info.to_string(),
    });
}

/// Shows the dialog for `failure` (once per process) and carries out the player's choice.
/// Returns `false` when no dialog could be shown, so the caller can fall back to its own.
pub fn show(failure: &Failure) -> bool {
    if !ALLOWED.load(Ordering::SeqCst) || SHOWN.swap(true, Ordering::SeqCst) {
        return false;
    }
    let _pause = crate::watchdog::pause_ui();
    let repairable = platform::installed_product().is_some();
    let plan = plan(failure, repairable);
    let title = mmcl_core::AppIdentity::current().display_name;
    let Some(choice) = platform::ask(title, &plan, &logs_folder()) else {
        return false;
    };
    if choice == Choice::Fix {
        match plan.fix {
            Fix::Download => {
                let _ = mmcl_platform::open::open_url(mmcl_core::consts::release::RELEASES_PAGE);
            }
            Fix::Repair => repair_and_restart(title),
        }
    }
    true
}

fn logs_folder() -> std::path::PathBuf {
    let log = mmcl_log::startup_diag::log_path();
    log.parent()
        .map(std::path::Path::to_path_buf)
        .unwrap_or(log)
}

/// Opens the log folder (the dialog's "Open the log folder"; the dialog stays open).
pub fn open_logs() {
    let _ = mmcl_platform::open::open_folder(&logs_folder());
}

/// Runs the repair; on success starts the launcher again, otherwise says why it did not work.
fn repair_and_restart(title: &str) {
    match platform::repair() {
        RepairOutcome::Done => {
            crate::startup_guard::record("Repair finished; starting the launcher again");
            if let Ok(exe) = std::env::current_exe() {
                let _ = std::process::Command::new(exe)
                    .args(std::env::args_os().skip(1))
                    .spawn();
            }
        }
        other => {
            let body = repair_failure_text(other);
            crate::startup_guard::show_native_dialog(
                crate::startup_guard::DialogLevel::Error,
                title,
                &format!("{}\n\n{body}", t!("starter.repair.heading")),
                false,
            );
        }
    }
}

/// How a repair ended.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[cfg_attr(not(windows), allow(dead_code))]
pub enum RepairOutcome {
    Done,
    /// Windows has no install of this launcher for this folder.
    NotFound,
    /// `msiexec` ended with this code (or could not run: a Win32 error).
    Failed(u32),
}

/// The text for a repair that did not work.
pub fn repair_failure_text(outcome: RepairOutcome) -> String {
    match outcome {
        RepairOutcome::NotFound | RepairOutcome::Done => t!("starter.repair.notFound").into_owned(),
        RepairOutcome::Failed(code) => tf!("starter.repair.failed", code.to_string()),
    }
}

/// `msiexec`'s success codes: done, done but needs a restart.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn msiexec_succeeded(code: u32) -> bool {
    matches!(code, 0 | 3010 | 1641)
}

/// The MSI UpgradeCode as Windows Installer expects it: upper case in braces.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn braced_upgrade_code(code: &str) -> String {
    format!(
        "{{{}}}",
        code.trim().trim_matches(['{', '}']).to_ascii_uppercase()
    )
}

/// Whether an install location names `dir` (case and trailing separators ignored).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn same_folder(location: &str, dir: &str) -> bool {
    let norm = |s: &str| {
        s.trim()
            .trim_end_matches(['\\', '/'])
            .replace('/', "\\")
            .to_lowercase()
    };
    !location.trim().is_empty() && norm(location) == norm(dir)
}

#[cfg(windows)]
mod platform {
    use super::*;
    use crate::startup_guard::win::{task_dialog_indirect, wide};
    use windows_sys::Win32::Foundation::{HWND, LPARAM, WPARAM};

    const ID_FIX: i32 = 1000;
    const ID_LOGS: i32 = 1001;

    /// The MSI product code of this launcher's install in this executable's folder, and
    /// whether it is per-machine.
    pub fn installed_product() -> Option<(String, bool)> {
        use windows_sys::Win32::System::ApplicationInstallationAndServicing::{
            MsiEnumRelatedProductsW, MsiGetProductInfoW,
        };
        let dir = std::env::current_exe()
            .ok()?
            .parent()?
            .to_string_lossy()
            .into_owned();
        let upgrade = wide(&braced_upgrade_code(
            mmcl_core::AppIdentity::current().win_upgrade_code,
        ));
        let location_prop = wide("InstallLocation");
        let assignment_prop = wide("AssignmentType");
        for i in 0u32.. {
            let mut code = [0u16; 39];
            // SAFETY: NUL-terminated input; a 39-character output buffer as the API requires.
            let r = unsafe { MsiEnumRelatedProductsW(upgrade.as_ptr(), 0, i, code.as_mut_ptr()) };
            if r != 0 {
                return None;
            }
            let mut location = vec![0u16; 1024];
            let mut n = location.len() as u32;
            // SAFETY: `n` is the buffer's length in characters.
            let r = unsafe {
                MsiGetProductInfoW(
                    code.as_ptr(),
                    location_prop.as_ptr(),
                    location.as_mut_ptr(),
                    &mut n,
                )
            };
            if r != 0 {
                continue;
            }
            let location = String::from_utf16_lossy(&location[..n as usize]);
            if !same_folder(&location, &dir) {
                continue;
            }
            let mut assignment = [0u16; 8];
            let mut an = assignment.len() as u32;
            // SAFETY: `an` is the buffer's length in characters.
            let per_machine = unsafe {
                MsiGetProductInfoW(
                    code.as_ptr(),
                    assignment_prop.as_ptr(),
                    assignment.as_mut_ptr(),
                    &mut an,
                )
            } == 0
                && assignment[0] == u16::from(b'1');
            let end = code.iter().position(|&c| c == 0).unwrap_or(code.len());
            return Some((String::from_utf16_lossy(&code[..end]), per_machine));
        }
        None
    }

    /// `msiexec /fpums <product> /passive /norestart`, elevated for a per-machine install.
    pub fn repair() -> RepairOutcome {
        use windows_sys::Win32::Foundation::CloseHandle;
        use windows_sys::Win32::System::Threading::{
            GetExitCodeProcess, INFINITE, WaitForSingleObject,
        };
        use windows_sys::Win32::UI::Shell::{
            SEE_MASK_NOASYNC, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW, ShellExecuteExW,
        };
        use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;
        let Some((code, per_machine)) = installed_product() else {
            crate::startup_guard::record("Repair: no Windows Installer product for this folder");
            return RepairOutcome::NotFound;
        };
        let params = format!("/fpums {code} /passive /norestart");
        crate::startup_guard::record(&format!("Repair: msiexec {params}"));
        let verb = wide(if per_machine { "runas" } else { "open" });
        let file = wide("msiexec.exe");
        let params_w = wide(&params);
        let mut sei = SHELLEXECUTEINFOW {
            cbSize: std::mem::size_of::<SHELLEXECUTEINFOW>() as u32,
            fMask: SEE_MASK_NOCLOSEPROCESS | SEE_MASK_NOASYNC,
            lpVerb: verb.as_ptr(),
            lpFile: file.as_ptr(),
            lpParameters: params_w.as_ptr(),
            nShow: SW_SHOWNORMAL,
            ..Default::default()
        };
        // SAFETY: every string outlives the call; `sei` is sized and zeroed.
        let ok = unsafe { ShellExecuteExW(&mut sei) } != 0;
        if !ok || sei.hProcess.is_null() {
            return RepairOutcome::Failed(1627);
        }
        let mut exit = 1627u32;
        // SAFETY: the process handle was returned by ShellExecuteExW and is closed once.
        unsafe {
            WaitForSingleObject(sei.hProcess, INFINITE);
            GetExitCodeProcess(sei.hProcess, &mut exit);
            CloseHandle(sei.hProcess);
        }
        crate::startup_guard::record(&format!("Repair finished with msiexec exit code {exit}"));
        if msiexec_succeeded(exit) {
            RepairOutcome::Done
        } else {
            RepairOutcome::Failed(exit)
        }
    }

    unsafe extern "system" fn on_event(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        _lparam: LPARAM,
        _data: isize,
    ) -> windows_sys::core::HRESULT {
        use windows_sys::Win32::UI::Controls::{TDN_BUTTON_CLICKED, TDN_CREATED};
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            HWND_TOPMOST, SWP_NOMOVE, SWP_NOSIZE, SetForegroundWindow, SetWindowPos,
        };
        if msg == TDN_CREATED as u32 {
            // SAFETY: `hwnd` is the dialog the callback was called for.
            unsafe {
                SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
                SetForegroundWindow(hwnd);
            }
        } else if msg == TDN_BUTTON_CLICKED as u32 && wparam == ID_LOGS as usize {
            open_logs();
            // S_FALSE: keep the dialog open.
            return 1;
        }
        0
    }

    pub fn ask(title: &str, plan: &Plan, _logs: &std::path::Path) -> Option<Choice> {
        use windows_sys::Win32::UI::Controls::{
            TASKDIALOG_BUTTON, TASKDIALOGCONFIG, TASKDIALOGCONFIG_0, TD_ERROR_ICON,
            TDCBF_CLOSE_BUTTON, TDF_ALLOW_DIALOG_CANCELLATION, TDF_USE_COMMAND_LINKS,
        };
        let task_dialog = task_dialog_indirect()?;
        let (label, note) = fix_label(plan.fix);
        let fix = wide(&format!("{label}\n{note}"));
        let logs = wide(&t!("starter.button.logs"));
        let (title_w, heading, body, details) = (
            wide(title),
            wide(&plan.heading),
            wide(&plan.body),
            wide(&plan.details),
        );
        let (show, hide) = (
            wide(&t!("starter.details.show")),
            wide(&t!("starter.details.hide")),
        );
        let buttons = [
            TASKDIALOG_BUTTON {
                nButtonID: ID_FIX,
                pszButtonText: fix.as_ptr(),
            },
            TASKDIALOG_BUTTON {
                nButtonID: ID_LOGS,
                pszButtonText: logs.as_ptr(),
            },
        ];
        let has_details = !plan.details.trim().is_empty();
        let config = TASKDIALOGCONFIG {
            cbSize: std::mem::size_of::<TASKDIALOGCONFIG>() as u32,
            dwFlags: TDF_USE_COMMAND_LINKS | TDF_ALLOW_DIALOG_CANCELLATION,
            dwCommonButtons: TDCBF_CLOSE_BUTTON,
            pszWindowTitle: title_w.as_ptr(),
            Anonymous1: TASKDIALOGCONFIG_0 {
                pszMainIcon: TD_ERROR_ICON,
            },
            pszMainInstruction: heading.as_ptr(),
            pszContent: body.as_ptr(),
            cButtons: buttons.len() as u32,
            pButtons: buttons.as_ptr(),
            nDefaultButton: ID_FIX,
            pszExpandedInformation: if has_details {
                details.as_ptr()
            } else {
                std::ptr::null()
            },
            pszExpandedControlText: hide.as_ptr(),
            pszCollapsedControlText: show.as_ptr(),
            pfCallback: Some(on_event),
            ..Default::default()
        };
        let mut pressed = 0i32;
        // SAFETY: every pointer in `config` points into buffers that outlive the call.
        let hr = unsafe {
            task_dialog(
                &config,
                &mut pressed,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            )
        };
        (hr == 0).then_some(if pressed == ID_FIX {
            Choice::Fix
        } else {
            Choice::Close
        })
    }
}

#[cfg(not(windows))]
mod platform {
    use super::*;

    /// Only Windows MSI installs can be repaired in place.
    pub fn installed_product() -> Option<(String, bool)> {
        None
    }

    pub fn repair() -> RepairOutcome {
        RepairOutcome::NotFound
    }

    /// The question with Fix, Open the log folder and Close; "Open the log folder" opens it
    /// and asks again.
    pub fn ask(title: &str, plan: &Plan, _logs: &std::path::Path) -> Option<Choice> {
        let (fix, _) = fix_label(plan.fix);
        let logs = t!("starter.button.logs").into_owned();
        let close = t!("starter.button.close").into_owned();
        let mut text = format!("{}\n\n{}", plan.heading, plan.body);
        if !plan.details.trim().is_empty() {
            text.push_str("\n\n");
            text.push_str(&plan.details);
        }
        for _ in 0..8 {
            match choose(title, &text, &fix, &logs, &close)? {
                Picked::Fix => return Some(Choice::Fix),
                Picked::Logs => open_logs(),
                Picked::Close => return Some(Choice::Close),
            }
        }
        Some(Choice::Close)
    }

    enum Picked {
        Fix,
        Logs,
        Close,
    }

    #[cfg(target_os = "macos")]
    fn choose(title: &str, text: &str, fix: &str, logs: &str, close: &str) -> Option<Picked> {
        // `on run argv` passes the texts as arguments, so nothing is spliced into the script.
        let script = "on run argv\n\
            set r to display alert (item 1 of argv) message (item 2 of argv) as critical \
            buttons {(item 5 of argv), (item 4 of argv), (item 3 of argv)} default button 3\n\
            return button returned of r\n\
            end run";
        let out = std::process::Command::new("/usr/bin/osascript")
            .args(["-e", script, title, text, fix, logs, close])
            .stdin(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .output()
            .ok()?;
        if !out.status.success() {
            return None;
        }
        let picked = String::from_utf8_lossy(&out.stdout).trim().to_string();
        Some(if picked == fix.trim() {
            Picked::Fix
        } else if picked == logs.trim() {
            Picked::Logs
        } else {
            Picked::Close
        })
    }

    #[cfg(not(target_os = "macos"))]
    fn choose(title: &str, text: &str, fix: &str, logs: &str, close: &str) -> Option<Picked> {
        use std::process::{Command, Stdio};
        if std::env::var_os("DISPLAY").is_none() && std::env::var_os("WAYLAND_DISPLAY").is_none() {
            return None;
        }
        // zenity: OK = 0, Cancel or closed = 1, an extra button prints its label (exit 1).
        let out = Command::new("zenity")
            .args([
                "--question",
                "--title",
                title,
                "--text",
                text,
                "--no-markup",
                "--ok-label",
                fix,
                "--cancel-label",
                close,
                "--extra-button",
                logs,
            ])
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .output();
        if let Ok(out) = out
            && let Some(code) = out.status.code()
            && code <= 1
        {
            let printed = String::from_utf8_lossy(&out.stdout).trim().to_string();
            return Some(if code == 0 {
                Picked::Fix
            } else if printed == logs.trim() {
                Picked::Logs
            } else {
                Picked::Close
            });
        }
        // kdialog: Yes = fix, No = logs, Cancel = close.
        let status = Command::new("kdialog")
            .args([
                "--title",
                title,
                "--yes-label",
                fix,
                "--no-label",
                logs,
                "--cancel-label",
                close,
                "--warningyesnocancel",
                text,
            ])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .ok()?;
        match status.code() {
            Some(0) => Some(Picked::Fix),
            Some(1) => Some(Picked::Logs),
            Some(2) => Some(Picked::Close),
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_crash_shows_its_details_and_the_fix_follows_the_install() {
        let p = plan(
            &Failure::Crashed {
                detail: "panicked at main.rs:1".into(),
            },
            true,
        );
        assert_eq!(p.heading, t!("starter.crashed.heading"));
        assert_eq!(p.body, t!("starter.crashed.body.noCode"));
        assert_eq!(p.details, "panicked at main.rs:1");
        assert_eq!(p.fix, Fix::Repair);
        let p = plan(
            &Failure::CouldNotStart {
                message: "no GPU".into(),
            },
            false,
        );
        assert_eq!(p.heading, t!("starter.failed.heading"));
        assert_eq!(p.body, "no GPU");
        assert!(p.details.is_empty());
        assert_eq!(p.fix, Fix::Download);
        assert_eq!(fix_label(Fix::Download).0, t!("starter.button.download"));
        assert_eq!(fix_label(Fix::Repair).1, t!("starter.button.repair.note"));
    }

    #[test]
    fn only_an_allowed_first_main_thread_panic_before_a_window_shows_it() {
        assert!(should_show_for_panic(true, true, false, false, false));
        assert!(!should_show_for_panic(false, true, false, false, false));
        assert!(!should_show_for_panic(true, false, false, false, false));
        assert!(!should_show_for_panic(true, true, true, false, false));
        assert!(!should_show_for_panic(true, true, false, true, false));
        assert!(!should_show_for_panic(true, true, false, false, true));
    }

    #[test]
    fn installer_helpers() {
        assert_eq!(
            braced_upgrade_code("71cbbacc-9bc5-4759-a454-1cb7c7ff2296"),
            "{71CBBACC-9BC5-4759-A454-1CB7C7FF2296}"
        );
        assert_eq!(braced_upgrade_code("{ab}"), "{AB}");
        assert!(same_folder(
            "C:\\Program Files\\Mica\\",
            "c:\\program files\\mica"
        ));
        assert!(same_folder("C:/Users/x/App", "C:\\Users\\x\\App\\"));
        assert!(!same_folder("", "C:\\x"));
        assert!(!same_folder("C:\\x\\y", "C:\\x"));
        assert!(msiexec_succeeded(0) && msiexec_succeeded(3010) && msiexec_succeeded(1641));
        assert!(!msiexec_succeeded(1603));
        assert_eq!(
            repair_failure_text(RepairOutcome::Failed(1603)),
            tf!("starter.repair.failed", "1603")
        );
        assert_eq!(
            repair_failure_text(RepairOutcome::NotFound),
            t!("starter.repair.notFound")
        );
    }

    #[test]
    fn nothing_shows_unless_allowed() {
        // `ALLOWED` is never set in tests, so this never opens a dialog.
        assert!(!show(&Failure::CouldNotStart {
            message: "x".into()
        }));
    }
}
