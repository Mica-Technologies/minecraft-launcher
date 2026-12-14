// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The in-process startup guard (packaging-ci §3.7, replacing Java's native starters).
//!
//! - [`install`]: the panic hook (every panic goes to `logs/startup.log`, the session log and
//!   stderr) and the launch record line.
//! - [`attach_console`]: on Windows release builds the executable uses the GUI subsystem, so a
//!   terminal mode (`--cli`, `-s`, usage errors) re-attaches to the parent's console.
//! - [`show_native_dialog`]: an always-on-top native message box for failures that happen
//!   before (or without) the GPUI window: a second launch that cannot reach the first, a
//!   start-up error. Falls back to stderr when no dialog can be shown.
//! - [`confirm_native_dialog`]: the same, as a question with two labelled buttons (a second
//!   launch asking whether to end a frozen launcher, utilities-platform §6.17).

/// How a native dialog looks.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DialogLevel {
    Warning,
    Error,
}

/// Installs the panic hook and, unless `record_launch` is false (the `--mcp` relay), writes the
/// `Start ...` line to `startup.log`.
pub fn install(argc: usize, record_launch: bool) {
    mmcl_log::startup_diag::install_panic_hook();
    install_update_rollback_hook();
    install_failure_dialog_hook();
    if record_launch {
        mmcl_log::startup_diag::record_launch(argc);
    }
}

/// Chains the AppImage update rollback onto the panic hook (packaging-ci §8.5): a panic on the
/// main thread of a swapped-in version that has not shown a window yet puts the previous
/// AppImage back and starts it. Outside an AppImage, or once the update is confirmed, it does
/// nothing.
fn install_update_rollback_hook() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        previous(info);
        if std::thread::current().name() == Some("main")
            && let Some(restored) =
                mmcl_update::appimage::rollback_if_unconfirmed(mmcl_core::build::info().version)
        {
            crate::startup_failure::mark_rolled_back();
            record(&mmcl_i18n::tf!(
                "log.update.appImage.rolledBack",
                restored.version.as_str(),
                restored.from.as_str()
            ));
        }
    }));
}

/// Chains the "launcher couldn't start" dialog onto the panic hook, after the log lines and the
/// AppImage rollback (see [`crate::startup_failure`] for when it shows).
fn install_failure_dialog_hook() {
    let previous = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        previous(info);
        crate::startup_failure::on_panic(info);
    }));
}

/// Records an early failure in `startup.log`.
pub fn record(message: &str) {
    mmcl_log::startup_diag::record(message);
}

/// Windows: attaches to the parent process's console when this process has no usable standard
/// output (a GUI-subsystem release build started from a terminal). Pipes handed down by a parent
/// (the sign-in and RGB helpers, the MCP relay) are left alone. Elsewhere it does nothing.
pub fn attach_console() {
    #[cfg(windows)]
    win::attach_parent_console();
}

/// Whether the terminal UI needs a console window of its own: it was asked for, this is not a
/// headless session, and there is no console to draw in after attaching to the parent's (a
/// `--cli` shortcut or a double-click on Windows).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn needs_own_console(tui: bool, headless: bool, has_console: bool) -> bool {
    tui && !headless && !has_console
}

/// [`attach_console`], and for the terminal UI on Windows with no console to attach to (a
/// shortcut or Explorer), a console window of its own, so `--cli` opens a terminal instead
/// of running unseen. Elsewhere it is [`attach_console`].
pub fn attach_console_for(tui: bool, headless: bool) {
    attach_console();
    #[cfg(windows)]
    if needs_own_console(tui, headless, win::has_console()) {
        win::open_own_console();
    }
    #[cfg(not(windows))]
    let _ = (tui, headless);
}

/// Shows `body` in a native always-on-top dialog titled `title`. Prints to stderr when
/// `headless` is true or no dialog backend is available. Blocks its thread (sometimes the GPUI
/// thread) on purpose, so the UI watchdog is paused meanwhile.
pub fn show_native_dialog(level: DialogLevel, title: &str, body: &str, headless: bool) {
    let _pause = crate::watchdog::pause_ui();
    if headless || !platform_dialog(level, title, body) {
        eprintln!("{body}");
    }
}

/// Asks a yes/no question in a native always-on-top dialog titled `title`, with buttons
/// labelled `confirm` and `cancel`. `Some(true)` only when the user chose `confirm`,
/// `Some(false)` on cancel or close, `None` when `headless` or no dialog backend could show it
/// (the caller then explains in its own way instead of exiting silently).
pub fn confirm_native_dialog(
    title: &str,
    body: &str,
    confirm: &str,
    cancel: &str,
    headless: bool,
) -> Option<bool> {
    if headless {
        return None;
    }
    let _pause = crate::watchdog::pause_ui();
    platform_confirm(title, body, confirm, cancel)
}

#[cfg(windows)]
fn platform_confirm(title: &str, body: &str, confirm: &str, cancel: &str) -> Option<bool> {
    win::confirm(title, body, confirm, cancel)
}

#[cfg(target_os = "macos")]
fn platform_confirm(title: &str, body: &str, confirm: &str, cancel: &str) -> Option<bool> {
    // `on run argv` passes the texts as arguments, so nothing is spliced into the script.
    let script = "on run argv\n\
        set r to display alert (item 1 of argv) message (item 2 of argv) as warning \
        buttons {(item 4 of argv), (item 3 of argv)} default button 2 cancel button 1\n\
        return button returned of r\n\
        end run";
    std::process::Command::new("/usr/bin/osascript")
        .args(["-e", script, title, body, confirm, cancel])
        .stdin(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .output()
        .ok()
        .map(|o| {
            // The cancel button makes the script fail (error -128): that is a "no".
            o.status.success() && macos_confirmed(&String::from_utf8_lossy(&o.stdout), confirm)
        })
}

/// Whether `osascript` printed the confirm button's label (a cancel button makes it fail).
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn macos_confirmed(stdout: &str, confirm: &str) -> bool {
    stdout.trim() == confirm.trim()
}

#[cfg(all(unix, not(target_os = "macos")))]
fn platform_confirm(title: &str, body: &str, confirm: &str, cancel: &str) -> Option<bool> {
    use std::process::{Command, Stdio};
    if std::env::var_os("DISPLAY").is_none() && std::env::var_os("WAYLAND_DISPLAY").is_none() {
        return None;
    }
    let quiet = |c: &mut Command| {
        c.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
    };
    // zenity: 0 = OK, 1 = Cancel or closed, anything else (not installed: spawn error) falls
    // through to kdialog.
    let mut zenity = Command::new("zenity");
    zenity.args([
        "--question",
        "--title",
        title,
        "--text",
        body,
        "--no-markup",
        "--ok-label",
        confirm,
        "--cancel-label",
        cancel,
    ]);
    quiet(&mut zenity);
    if let Some(answer) = zenity
        .status()
        .ok()
        .and_then(|s| yes_no_exit_code(s.code()))
    {
        return Some(answer);
    }
    let mut kdialog = Command::new("kdialog");
    kdialog.args([
        "--title",
        title,
        "--yes-label",
        confirm,
        "--no-label",
        cancel,
        "--yesno",
        body,
    ]);
    quiet(&mut kdialog);
    kdialog
        .status()
        .ok()
        .and_then(|s| yes_no_exit_code(s.code()))
}

/// A zenity / kdialog question's exit code: 0 = yes, 1 = no or closed, anything else (no
/// display, a crash) = no answer.
#[cfg_attr(any(windows, target_os = "macos"), allow(dead_code))]
fn yes_no_exit_code(code: Option<i32>) -> Option<bool> {
    match code {
        Some(0) => Some(true),
        Some(1) => Some(false),
        _ => None,
    }
}

#[cfg(not(any(windows, unix)))]
fn platform_confirm(_title: &str, _body: &str, _confirm: &str, _cancel: &str) -> Option<bool> {
    None
}

#[cfg(windows)]
fn platform_dialog(level: DialogLevel, title: &str, body: &str) -> bool {
    win::message_box(level, title, body)
}

#[cfg(target_os = "macos")]
fn platform_dialog(level: DialogLevel, title: &str, body: &str) -> bool {
    // `on run argv` passes the texts as arguments, so nothing is spliced into the script.
    let kind = match level {
        DialogLevel::Warning => "warning",
        DialogLevel::Error => "critical",
    };
    std::process::Command::new("/usr/bin/osascript")
        .args([
            "-e",
            "on run argv",
            "-e",
            &format!("display alert (item 1 of argv) message (item 2 of argv) as {kind}"),
            "-e",
            "end run",
            title,
            body,
        ])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .is_ok_and(|s| s.success())
}

#[cfg(all(unix, not(target_os = "macos")))]
fn platform_dialog(level: DialogLevel, title: &str, body: &str) -> bool {
    use std::process::{Command, Stdio};
    if std::env::var_os("DISPLAY").is_none() && std::env::var_os("WAYLAND_DISPLAY").is_none() {
        return false;
    }
    let quiet = |c: &mut Command| {
        c.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
    };
    let zenity_kind = match level {
        DialogLevel::Warning => "--warning",
        DialogLevel::Error => "--error",
    };
    let mut zenity = Command::new("zenity");
    zenity.args([zenity_kind, "--title", title, "--text", body, "--no-markup"]);
    quiet(&mut zenity);
    if zenity.status().is_ok_and(|s| s.success()) {
        return true;
    }
    let kdialog_kind = match level {
        DialogLevel::Warning => "--sorry",
        DialogLevel::Error => "--error",
    };
    let mut kdialog = Command::new("kdialog");
    kdialog.args(["--title", title, kdialog_kind, body]);
    quiet(&mut kdialog);
    kdialog.status().is_ok_and(|s| s.success())
}

#[cfg(not(any(windows, unix)))]
fn platform_dialog(_level: DialogLevel, _title: &str, _body: &str) -> bool {
    false
}

#[cfg(windows)]
pub(crate) mod win {
    use super::DialogLevel;
    use windows_sys::Win32::Foundation::{HANDLE, INVALID_HANDLE_VALUE};
    use windows_sys::Win32::System::Console::{
        ATTACH_PARENT_PROCESS, AllocConsole, AttachConsole, GetConsoleWindow, GetStdHandle,
        STD_OUTPUT_HANDLE,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        MB_ICONERROR, MB_ICONWARNING, MB_OK, MB_SETFOREGROUND, MB_TOPMOST, MessageBoxW,
    };

    fn usable(h: HANDLE) -> bool {
        !h.is_null() && h != INVALID_HANDLE_VALUE
    }

    pub fn attach_parent_console() {
        // SAFETY: plain Win32 calls with constant arguments.
        unsafe {
            if usable(GetStdHandle(STD_OUTPUT_HANDLE)) {
                return;
            }
            // Fails harmlessly when the parent has no console (Explorer, a shortcut).
            AttachConsole(ATTACH_PARENT_PROCESS);
        }
    }

    /// Whether this process has a console window to read from and draw in.
    pub fn has_console() -> bool {
        // SAFETY: no arguments; a null handle means no console.
        !unsafe { GetConsoleWindow() }.is_null()
    }

    /// Opens a console window for this process; the standard handles then point at it.
    pub fn open_own_console() {
        // SAFETY: no arguments; fails harmlessly when a console already exists.
        unsafe {
            AllocConsole();
        }
    }

    pub(crate) fn wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    pub fn message_box(level: DialogLevel, title: &str, body: &str) -> bool {
        let icon = match level {
            DialogLevel::Warning => MB_ICONWARNING,
            DialogLevel::Error => MB_ICONERROR,
        };
        let (title, body) = (wide(title), wide(body));
        // SAFETY: both buffers are NUL-terminated and outlive the call; no owner window.
        let r = unsafe {
            MessageBoxW(
                std::ptr::null_mut(),
                body.as_ptr(),
                title.as_ptr(),
                MB_OK | icon | MB_TOPMOST | MB_SETFOREGROUND,
            )
        };
        r != 0
    }

    pub(crate) type TaskDialogIndirectFn = unsafe extern "system" fn(
        *const windows_sys::Win32::UI::Controls::TASKDIALOGCONFIG,
        *mut i32,
        *mut i32,
        *mut windows_sys::core::BOOL,
    )
        -> windows_sys::core::HRESULT;

    /// The button id of the confirm button (the cancel button is `IDCANCEL`, so closing the
    /// dialog or pressing Escape reads as cancel).
    const CONFIRM_ID: i32 = 1000;

    /// `TaskDialogIndirect` from Common Controls v6, looked up at run time: an executable
    /// without the v6 manifest (a test binary) gets v5, which lacks it, and a static import
    /// would keep that executable from loading at all.
    pub(crate) fn task_dialog_indirect() -> Option<TaskDialogIndirectFn> {
        use windows_sys::Win32::System::LibraryLoader::{GetProcAddress, LoadLibraryW};
        let name = wide("comctl32.dll");
        // SAFETY: NUL-terminated name buffers; the module stays loaded for the process.
        unsafe {
            let module = LoadLibraryW(name.as_ptr());
            if module.is_null() {
                return None;
            }
            let proc = GetProcAddress(module, c"TaskDialogIndirect".as_ptr().cast())?;
            Some(std::mem::transmute::<
                unsafe extern "system" fn() -> isize,
                TaskDialogIndirectFn,
            >(proc))
        }
    }

    /// Keeps the task dialog above other windows, like the message boxes.
    unsafe extern "system" fn on_task_dialog(
        hwnd: windows_sys::Win32::Foundation::HWND,
        msg: u32,
        _wparam: windows_sys::Win32::Foundation::WPARAM,
        _lparam: windows_sys::Win32::Foundation::LPARAM,
        _data: isize,
    ) -> windows_sys::core::HRESULT {
        use windows_sys::Win32::UI::Controls::TDN_CREATED;
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            HWND_TOPMOST, SWP_NOMOVE, SWP_NOSIZE, SetForegroundWindow, SetWindowPos,
        };
        if msg == TDN_CREATED as u32 {
            // SAFETY: `hwnd` is the dialog the callback was called for.
            unsafe {
                SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE);
                SetForegroundWindow(hwnd);
            }
        }
        0
    }

    /// A warning question with two labelled buttons; `MessageBoxW` with Yes/No when the task
    /// dialog is unavailable.
    pub fn confirm(title: &str, body: &str, confirm: &str, cancel: &str) -> Option<bool> {
        use windows_sys::Win32::UI::Controls::{
            TASKDIALOG_BUTTON, TASKDIALOGCONFIG, TASKDIALOGCONFIG_0, TD_WARNING_ICON,
            TDF_ALLOW_DIALOG_CANCELLATION,
        };
        use windows_sys::Win32::UI::WindowsAndMessaging::{IDCANCEL, IDYES, MB_YESNO};
        let (title_w, body_w) = (wide(title), wide(body));
        if let Some(task_dialog) = task_dialog_indirect() {
            let (confirm_w, cancel_w) = (wide(confirm), wide(cancel));
            let buttons = [
                TASKDIALOG_BUTTON {
                    nButtonID: CONFIRM_ID,
                    pszButtonText: confirm_w.as_ptr(),
                },
                TASKDIALOG_BUTTON {
                    nButtonID: IDCANCEL,
                    pszButtonText: cancel_w.as_ptr(),
                },
            ];
            let config = TASKDIALOGCONFIG {
                cbSize: std::mem::size_of::<TASKDIALOGCONFIG>() as u32,
                dwFlags: TDF_ALLOW_DIALOG_CANCELLATION,
                pszWindowTitle: title_w.as_ptr(),
                Anonymous1: TASKDIALOGCONFIG_0 {
                    pszMainIcon: TD_WARNING_ICON,
                },
                pszContent: body_w.as_ptr(),
                cButtons: buttons.len() as u32,
                pButtons: buttons.as_ptr(),
                nDefaultButton: CONFIRM_ID,
                pfCallback: Some(on_task_dialog),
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
            if hr == 0 {
                return Some(pressed == CONFIRM_ID);
            }
        }
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            MB_ICONWARNING, MB_SETFOREGROUND, MB_TOPMOST, MessageBoxW,
        };
        // SAFETY: both buffers are NUL-terminated and outlive the call; no owner window.
        let r = unsafe {
            MessageBoxW(
                std::ptr::null_mut(),
                body_w.as_ptr(),
                title_w.as_ptr(),
                MB_YESNO | MB_ICONWARNING | MB_TOPMOST | MB_SETFOREGROUND,
            )
        };
        (r != 0).then_some(r == IDYES)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_visible_terminal_ui_without_a_console_opens_one() {
        assert!(needs_own_console(true, false, false));
        assert!(!needs_own_console(true, false, true), "a terminal is kept");
        assert!(!needs_own_console(true, true, false), "never when headless");
        assert!(
            !needs_own_console(false, false, false),
            "-s and the rest stay as they are"
        );
    }

    #[test]
    fn a_headless_question_is_never_confirmed() {
        assert_eq!(confirm_native_dialog("t", "b", "yes", "no", true), None);
    }

    #[test]
    fn only_yes_and_no_exit_codes_are_answers() {
        assert_eq!(yes_no_exit_code(Some(0)), Some(true));
        assert_eq!(yes_no_exit_code(Some(1)), Some(false));
        assert_eq!(yes_no_exit_code(Some(5)), None);
        assert_eq!(yes_no_exit_code(None), None);
    }

    #[test]
    fn the_macos_answer_counts_only_for_the_confirm_button() {
        assert!(macos_confirmed("End it and start\n", "End it and start"));
        assert!(!macos_confirmed("Cancel\n", "End it and start"));
        assert!(!macos_confirmed("", "End it and start"));
    }
}
