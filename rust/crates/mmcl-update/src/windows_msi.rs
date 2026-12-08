// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Installs a Windows update from the staged MSI (Java `WindowsMsiInstaller`).
//!
//! Windows cannot replace the launcher's files while it runs, and the MSI refuses to upgrade a
//! running launcher. So a helper outside the install folder does it after the launcher exits.
//! Java wrote a PowerShell script; here the launcher copies its own executable to the temp
//! folder and starts that copy in helper mode ([`HELPER_FLAG`]):
//!
//! ```text
//! <copy>.exe --apply-update --msi <file> --wait-pid <pid> --elevate 0|1 --log <file> [--relaunch <exe>]
//! ```
//!
//! The helper waits up to five minutes for the launcher to exit, runs
//! `msiexec /i <msi> /passive /norestart` (through UAC only for the per-machine MSI; it never
//! switches scope), notes the result in the log, and starts the launcher again. The copy cannot
//! delete itself; the launcher's next start sweeps old copies ([`sweep_old_helpers`]).

use std::io;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

use mmcl_i18n::{t, tf};

/// The argument that starts helper mode (the first argument).
pub const HELPER_FLAG: &str = "--apply-update";

/// File-name start of the helper copies in the temp folder.
pub const HELPER_PREFIX: &str = "mmcl-update-helper-";

/// How long the helper waits for the launcher to exit.
pub const EXIT_WAIT: Duration = Duration::from_secs(5 * 60);

/// msiexec: success, success with a restart needed, cancelled by the user.
pub const MSI_SUCCESS: i32 = 0;
pub const MSI_SUCCESS_REBOOT: i32 = 3010;
pub const MSI_USER_CANCELLED: i32 = 1602;

/// The helper's arguments.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct HelperArgs {
    /// The staged MSI.
    pub msi: PathBuf,
    /// The processes to wait for.
    pub wait_pids: Vec<u32>,
    /// Whether msiexec runs through UAC (the per-machine MSI).
    pub elevate: bool,
    /// The file the helper notes its result in.
    pub log: PathBuf,
    /// The launcher to start afterwards.
    pub relaunch: Option<PathBuf>,
}

impl HelperArgs {
    /// The command-line form (after the executable).
    pub fn to_argv(&self) -> Vec<String> {
        let s = |p: &Path| p.to_string_lossy().into_owned();
        let mut out = vec![HELPER_FLAG.to_string(), "--msi".into(), s(&self.msi)];
        for pid in &self.wait_pids {
            out.push("--wait-pid".into());
            out.push(pid.to_string());
        }
        out.push("--elevate".into());
        out.push(if self.elevate { "1" } else { "0" }.into());
        out.push("--log".into());
        out.push(s(&self.log));
        if let Some(r) = &self.relaunch {
            out.push("--relaunch".into());
            out.push(s(r));
        }
        out
    }

    /// Parses the arguments after [`HELPER_FLAG`]; `None` when the MSI or the log is missing.
    pub fn parse(rest: &[String]) -> Option<HelperArgs> {
        let mut msi = None;
        let mut log = None;
        let mut relaunch = None;
        let mut elevate = false;
        let mut wait_pids = Vec::new();
        let mut it = rest.iter();
        while let Some(flag) = it.next() {
            let value = it.next()?;
            match flag.as_str() {
                "--msi" => msi = Some(PathBuf::from(value)),
                "--log" => log = Some(PathBuf::from(value)),
                "--relaunch" if !value.trim().is_empty() => relaunch = Some(PathBuf::from(value)),
                "--elevate" => elevate = value == "1",
                "--wait-pid" => wait_pids.extend(value.parse::<u32>().ok()),
                _ => {}
            }
        }
        Some(HelperArgs {
            msi: msi?,
            wait_pids,
            elevate,
            log: log?,
            relaunch,
        })
    }
}

/// Whether `args` (without the executable) ask for helper mode.
pub fn helper_requested(args: &[String]) -> bool {
    args.first().is_some_and(|a| a == HELPER_FLAG)
}

/// msiexec's arguments.
pub fn msiexec_args(msi: &Path) -> Vec<String> {
    vec![
        "/i".into(),
        msi.to_string_lossy().into_owned(),
        "/passive".into(),
        "/norestart".into(),
    ]
}

/// What an msiexec exit code means, as the note the helper writes.
pub fn outcome_note(code: i32, msi: &Path) -> String {
    match code {
        MSI_SUCCESS | MSI_SUCCESS_REBOOT => {
            tf!("log.update.helper.installed", msi.display().to_string())
        }
        MSI_USER_CANCELLED => t!("log.update.helper.cancelled").into_owned(),
        other => tf!("log.update.helper.failedCode", other.to_string()),
    }
}

/// Copies `exe` to the temp folder and starts the copy in helper mode, detached.
///
/// # Errors
/// When the copy or the start fails (the copy is then removed).
pub fn schedule(exe: &Path, args: &HelperArgs) -> io::Result<()> {
    let helper = std::env::temp_dir().join(format!("{HELPER_PREFIX}{}.exe", uuid::Uuid::new_v4()));
    std::fs::copy(exe, &helper)?;
    let mut cmd = Command::new(&helper);
    cmd.args(args.to_argv())
        .current_dir(std::env::temp_dir())
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    crate::process::detach(&mut cmd);
    if let Err(e) = cmd.spawn() {
        let _ = std::fs::remove_file(&helper);
        return Err(e);
    }
    Ok(())
}

/// Deletes helper copies left in the temp folder by earlier updates (the running one, if this
/// process is one, cannot be deleted and is skipped).
pub fn sweep_old_helpers() {
    let Ok(entries) = std::fs::read_dir(std::env::temp_dir()) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with(HELPER_PREFIX) && name.ends_with(".exe") {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// Helper mode's `main`: waits, installs, relaunches. Returns the process exit code.
pub fn run_helper(args: &[String]) -> i32 {
    let Some(args) = HelperArgs::parse(args.get(1..).unwrap_or_default()) else {
        return 2;
    };
    let note = |text: &str| crate::note(&args.log, text);
    let mut all_exited = true;
    for pid in &args.wait_pids {
        all_exited &= platform::wait_for_exit(*pid, EXIT_WAIT);
    }
    let mut code = 1;
    if !all_exited {
        note(&t!("log.update.helper.notExited"));
    } else {
        match platform::run_msiexec(&msiexec_args(&args.msi), args.elevate) {
            Ok(c) => {
                note(&outcome_note(c, &args.msi));
                if c == MSI_SUCCESS || c == MSI_SUCCESS_REBOOT {
                    code = 0;
                }
            }
            Err(e) => note(&tf!("log.update.helper.notStarted", e.to_string())),
        }
    }
    if let Some(exe) = &args.relaunch {
        let mut cmd = Command::new(exe);
        if let Some(dir) = exe.parent() {
            cmd.current_dir(dir);
        }
        cmd.stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        crate::process::detach(&mut cmd);
        if let Err(e) = cmd.spawn() {
            note(&tf!("log.update.helper.relaunchFailed", e.to_string()));
        }
    }
    code
}

#[cfg(windows)]
mod platform {
    use std::io;
    use std::os::windows::ffi::OsStrExt as _;
    use std::time::Duration;

    use windows_sys::Win32::Foundation::{CloseHandle, WAIT_OBJECT_0};
    use windows_sys::Win32::System::Threading::{
        GetExitCodeProcess, INFINITE, OpenProcess, PROCESS_SYNCHRONIZE, WaitForSingleObject,
    };
    use windows_sys::Win32::UI::Shell::{
        SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW, ShellExecuteExW,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

    fn wide(s: &str) -> Vec<u16> {
        std::ffi::OsStr::new(s)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect()
    }

    /// `true` once `pid` has exited (or is not there), `false` after the timeout.
    pub fn wait_for_exit(pid: u32, timeout: Duration) -> bool {
        // SAFETY: plain Win32 calls; the handle is closed before returning.
        unsafe {
            let handle = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
            if handle.is_null() {
                return true;
            }
            let ms = u32::try_from(timeout.as_millis()).unwrap_or(u32::MAX - 1);
            let result = WaitForSingleObject(handle, ms);
            CloseHandle(handle);
            result == WAIT_OBJECT_0
        }
    }

    /// Quotes one msiexec argument for a ShellExecute parameter string.
    fn quote(arg: &str) -> String {
        if arg.contains(' ') || arg.contains('\t') {
            format!("\"{arg}\"")
        } else {
            arg.to_string()
        }
    }

    /// Runs msiexec and waits; through UAC (`runas`) when `elevate`. A declined UAC prompt is
    /// an error (`ERROR_CANCELLED`).
    pub fn run_msiexec(args: &[String], elevate: bool) -> io::Result<i32> {
        if !elevate {
            let status = std::process::Command::new("msiexec.exe")
                .args(args)
                .status()?;
            return Ok(status.code().unwrap_or(-1));
        }
        let params = args.iter().map(|a| quote(a)).collect::<Vec<_>>().join(" ");
        let (verb, file, params) = (wide("runas"), wide("msiexec.exe"), wide(&params));
        let mut info = SHELLEXECUTEINFOW {
            cbSize: std::mem::size_of::<SHELLEXECUTEINFOW>() as u32,
            fMask: SEE_MASK_NOCLOSEPROCESS,
            lpVerb: verb.as_ptr(),
            lpFile: file.as_ptr(),
            lpParameters: params.as_ptr(),
            nShow: SW_SHOWNORMAL,
            ..Default::default()
        };
        // SAFETY: every pointer is a NUL-terminated buffer that outlives the calls; the process
        // handle is closed before returning.
        unsafe {
            if ShellExecuteExW(&mut info) == 0 {
                return Err(io::Error::last_os_error());
            }
            if info.hProcess.is_null() {
                return Ok(0);
            }
            WaitForSingleObject(info.hProcess, INFINITE);
            let mut code = 0u32;
            let ok = GetExitCodeProcess(info.hProcess, &mut code);
            CloseHandle(info.hProcess);
            if ok == 0 {
                return Err(io::Error::last_os_error());
            }
            Ok(code as i32)
        }
    }
}

#[cfg(not(windows))]
mod platform {
    use std::io;
    use std::time::Duration;

    /// Not used off Windows; reports the process as gone.
    pub fn wait_for_exit(_pid: u32, _timeout: Duration) -> bool {
        true
    }

    /// There is no msiexec off Windows.
    pub fn run_msiexec(_args: &[String], _elevate: bool) -> io::Result<i32> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "msiexec exists only on Windows",
        ))
    }
}

/// Java `WindowsMsiInstallerTest`.
#[cfg(test)]
mod tests {
    use super::*;

    fn args() -> HelperArgs {
        HelperArgs {
            msi: PathBuf::from(r"C:\Users\u\.M\updates\Mica Launcher-26.12.1-user.msi"),
            wait_pids: vec![42],
            elevate: false,
            log: PathBuf::from(r"C:\Users\u\.M\logs\update-install.log"),
            relaunch: Some(PathBuf::from(
                r"C:\Users\u\AppData\Local\Programs\Mica\Mica.exe",
            )),
        }
    }

    #[test]
    fn argv_round_trips() {
        let a = args();
        let argv = a.to_argv();
        assert!(helper_requested(&argv));
        assert_eq!(
            argv[1..3],
            [
                "--msi",
                r"C:\Users\u\.M\updates\Mica Launcher-26.12.1-user.msi"
            ]
        );
        assert_eq!(HelperArgs::parse(&argv[1..]), Some(a.clone()));
        let mut system = a;
        system.elevate = true;
        system.relaunch = None;
        system.wait_pids = vec![1, 2];
        assert_eq!(HelperArgs::parse(&system.to_argv()[1..]), Some(system));
    }

    #[test]
    fn incomplete_arguments_are_refused() {
        assert!(!helper_requested(&["--cli".to_string()]));
        assert!(!helper_requested(&[]));
        let only_msi = ["--msi".to_string(), "x.msi".to_string()];
        assert_eq!(HelperArgs::parse(&only_msi), None);
        let dangling = ["--msi".to_string()];
        assert_eq!(HelperArgs::parse(&dangling), None);
        let bad_pid = ["--msi", "x.msi", "--log", "l", "--wait-pid", "abc"].map(String::from);
        assert_eq!(
            HelperArgs::parse(&bad_pid).unwrap().wait_pids,
            Vec::<u32>::new()
        );
        // Helper mode with nothing usable exits with a usage code, touching nothing.
        assert_eq!(run_helper(&[HELPER_FLAG.to_string()]), 2);
    }

    #[test]
    fn msiexec_is_passive_and_never_restarts() {
        let a = msiexec_args(Path::new(r"C:\x y\a.msi"));
        assert_eq!(a, ["/i", r"C:\x y\a.msi", "/passive", "/norestart"]);
    }

    #[test]
    fn outcome_notes() {
        let msi = Path::new("a.msi");
        assert!(outcome_note(0, msi).contains("a.msi"));
        assert!(outcome_note(3010, msi).contains("a.msi"));
        assert_eq!(outcome_note(1602, msi), t!("log.update.helper.cancelled"));
        assert!(outcome_note(1603, msi).contains("1603"));
    }
}
