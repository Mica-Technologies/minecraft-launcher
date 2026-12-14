// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The UI-hang watchdog, the exit watchdog, and ending a frozen launcher (utilities-platform
//! §6.17; Java `FxWatchdog` and `ExitWatchdog`).
//!
//! - [`start_ui`]: a background thread pings the GPUI thread every [`PING_MS`] ms. It counts
//!   the ticks that found the last ping still unanswered (never a clock: a computer waking from
//!   sleep must not read as a stall). After [`UNRESPONSIVE_MS`] the single-instance hand-off
//!   answers `OK HUNG <pid>` ([`is_unresponsive`]); after [`STALL_MS`] it writes
//!   `logs/ui-hang-<time>.log` and notes it in `startup.log` (plus a minidump on Windows).
//! - [`arm_exit`]: once the GUI quits, halts the process if it is still alive after
//!   [`EXIT_DEADLINE`], with a report that names every live child process.
//! - [`end_process_and_take_lock`]: a second launch whose user chose to end a frozen copy ends
//!   it by its process id and takes the single-instance lock in its place.
//!
//! Rust cannot walk other threads' stacks portably, so a report records what is known: the
//! build, the GUI state readable off the UI thread, the child processes and, on Linux, every
//! thread's name and scheduler state. The Windows minidump has every thread's stack.

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering};
use std::time::{Duration, Instant};

/// How often the UI thread is pinged.
pub const PING_MS: u64 = 1_000;

/// How long without an answer counts as a stall worth a report.
pub const STALL_MS: u64 = 10_000;

/// How long without an answer the hand-off treats the launcher as not responding.
pub const UNRESPONSIVE_MS: u64 = 5_000;

/// Most UI-hang reports written in one process, so a launcher stuck for hours does not fill
/// the disk.
pub const MAX_REPORTS: u32 = 5;

/// How long a quit may take before the process is halted.
pub const EXIT_DEADLINE: Duration = Duration::from_secs(20);

/// How long to wait for a frozen launcher to go after it was ended.
const END_WAIT: Duration = Duration::from_secs(5);

/// How often, and how far apart, a takeover tries the lock (the port can take a moment to
/// free after the process is gone).
const ACQUIRE_ATTEMPTS: u32 = 20;
const ACQUIRE_INTERVAL: Duration = Duration::from_millis(250);

/// Consecutive ticks that found the ping unanswered; what [`is_unresponsive`] reads.
static MISSED: AtomicU32 = AtomicU32::new(0);
/// Whether a ping is posted and has not run yet.
static PENDING: AtomicBool = AtomicBool::new(false);
static UI_STARTED: AtomicBool = AtomicBool::new(false);
static UI_STOP: AtomicBool = AtomicBool::new(false);
/// Live [`UiPause`] guards.
static PAUSED: AtomicUsize = AtomicUsize::new(0);
static EXIT_ARMED: AtomicBool = AtomicBool::new(false);

/// Whether a run of `missed` unanswered ticks reaches `threshold_ms`.
pub fn stalled_for(missed: u32, threshold_ms: u64) -> bool {
    u64::from(missed) * PING_MS >= threshold_ms
}

/// Whether the UI thread has gone [`UNRESPONSIVE_MS`] or more without answering. Always
/// `false` before [`start_ui`] and after [`stop_ui`]. Reads one atomic, so it answers even when
/// the watchdog thread itself is stuck writing a report.
pub fn is_unresponsive() -> bool {
    stalled_for(MISSED.load(Ordering::SeqCst), UNRESPONSIVE_MS)
}

/// What one tick asks the watchdog thread to do.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Tick {
    /// Post a new ping (the last one was answered).
    pub post_ping: bool,
    /// Write a hang report.
    pub report: bool,
}

/// The watchdog's counting, without threads or clocks.
#[derive(Debug, Default)]
pub struct UiWatch {
    missed: u32,
    reported_this_stall: bool,
    reports: u32,
}

impl UiWatch {
    /// One tick. `pending`: the last ping is still unanswered. `paused`: a blocking dialog is
    /// up on purpose, so nothing counts.
    pub fn tick(&mut self, pending: bool, paused: bool) -> Tick {
        if paused {
            self.missed = 0;
            self.reported_this_stall = false;
            return Tick {
                post_ping: !pending,
                report: false,
            };
        }
        let post_ping = if pending {
            self.missed = self.missed.saturating_add(1);
            false
        } else {
            self.missed = 0;
            true
        };
        let mut report = false;
        if !stalled_for(self.missed, STALL_MS) {
            self.reported_this_stall = false;
        } else if !self.reported_this_stall && self.reports < MAX_REPORTS {
            self.reported_this_stall = true;
            self.reports += 1;
            report = true;
        }
        Tick { post_ping, report }
    }

    /// Consecutive unanswered ticks.
    pub fn missed(&self) -> u32 {
        self.missed
    }
}

/// Starts watching the UI thread. Idempotent. `post` sends one ping to the UI thread, which
/// must call [`answer_ping`] when it runs; `false` means the app is gone and the watchdog
/// ends. `describe` gives the GUI's state for a report without touching the UI thread.
pub fn start_ui(
    post: impl Fn() -> bool + Send + 'static,
    describe: impl Fn() -> String + Send + 'static,
) {
    // Stopped already (a start that failed and quit before this ran): stay stopped.
    if UI_STOP.load(Ordering::SeqCst) || UI_STARTED.swap(true, Ordering::SeqCst) {
        return;
    }
    MISSED.store(0, Ordering::SeqCst);
    PENDING.store(false, Ordering::SeqCst);
    mmcl_platform::single_instance::set_unresponsive_probe(is_unresponsive);
    let spawned = std::thread::Builder::new()
        .name("ui-watchdog".into())
        .spawn(move || run_ui(post, describe));
    if spawned.is_err() {
        UI_STARTED.store(false, Ordering::SeqCst);
    }
}

/// Called on the UI thread by the ping [`start_ui`] posted.
pub fn answer_ping() {
    PENDING.store(false, Ordering::SeqCst);
}

/// Stops the UI watchdog for good (the GUI is tearing down): a ping channel that dies with the
/// app must never read as a hang.
pub fn stop_ui() {
    UI_STOP.store(true, Ordering::SeqCst);
    MISSED.store(0, Ordering::SeqCst);
}

/// While alive, the UI watchdog counts nothing: a blocking native dialog is up on purpose.
#[must_use = "the pause ends when the guard is dropped"]
pub struct UiPause(());

/// Pauses the UI watchdog until the guard is dropped.
pub fn pause_ui() -> UiPause {
    PAUSED.fetch_add(1, Ordering::SeqCst);
    UiPause(())
}

impl Drop for UiPause {
    fn drop(&mut self) {
        PAUSED.fetch_sub(1, Ordering::SeqCst);
    }
}

fn run_ui(post: impl Fn() -> bool, describe: impl Fn() -> String) {
    let mut watch = UiWatch::default();
    loop {
        std::thread::sleep(Duration::from_millis(PING_MS));
        if UI_STOP.load(Ordering::SeqCst) {
            MISSED.store(0, Ordering::SeqCst);
            return;
        }
        let tick = watch.tick(
            PENDING.load(Ordering::SeqCst),
            PAUSED.load(Ordering::SeqCst) > 0,
        );
        MISSED.store(watch.missed(), Ordering::SeqCst);
        if tick.post_ping {
            PENDING.store(true, Ordering::SeqCst);
            if !post() {
                // The app has gone (shutting down): nothing left to watch.
                PENDING.store(false, Ordering::SeqCst);
                MISSED.store(0, Ordering::SeqCst);
                return;
            }
        }
        if tick.report {
            let ms = u64::from(watch.missed()) * PING_MS;
            write_report(
                "ui-hang-",
                &format!("UI thread unanswered for {ms} ms"),
                &format!("The UI thread has not answered for {ms} ms"),
                Some(describe()),
                true,
            );
        }
    }
}

/// Starts the countdown to a forced exit with `status`. Only the first call counts. Arm it only
/// on a quit that ends the process with nothing left to wait for. Does nothing in unit tests,
/// where a quit must not end the test binary.
pub fn arm_exit(status: i32) {
    if cfg!(test) || EXIT_ARMED.swap(true, Ordering::SeqCst) {
        return;
    }
    let _ = std::thread::Builder::new()
        .name("exit-watchdog".into())
        .spawn(move || {
            std::thread::sleep(EXIT_DEADLINE);
            let ms = EXIT_DEADLINE.as_millis();
            write_report(
                "exit-hang-",
                &format!("Launcher still running {ms} ms after it was asked to quit"),
                &format!(
                    "The launcher had not exited {ms} ms after it was asked to quit, so it was halted"
                ),
                None,
                // No minidump here: an in-process dump can deadlock, and the halt must happen.
                false,
            );
            halt(status);
        });
}

/// Ends the process at once, without exit handlers or destructors (they are what hung).
#[cfg(windows)]
fn halt(status: i32) -> ! {
    use windows_sys::Win32::System::Threading::{GetCurrentProcess, TerminateProcess};
    // SAFETY: the pseudo-handle of this process; TerminateProcess does not return on success.
    unsafe {
        TerminateProcess(GetCurrentProcess(), status as u32);
    }
    std::process::abort()
}

/// Ends the process at once, without exit handlers or destructors (they are what hung).
#[cfg(unix)]
fn halt(status: i32) -> ! {
    // SAFETY: `_exit` ends the process without running anything else.
    unsafe { libc::_exit(status) }
}

#[cfg(not(any(windows, unix)))]
fn halt(status: i32) -> ! {
    std::process::exit(status)
}

/// One child process of this launcher.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ChildProcess {
    pub pid: u32,
    pub name: String,
}

/// The live child processes of this process, by pid.
pub fn live_children() -> Vec<ChildProcess> {
    use sysinfo::{Pid, ProcessRefreshKind, ProcessesToUpdate, System};
    let me = Pid::from_u32(std::process::id());
    let mut sys = System::new();
    sys.refresh_processes_specifics(ProcessesToUpdate::All, ProcessRefreshKind::new());
    let mut out: Vec<ChildProcess> = sys
        .processes()
        .iter()
        // On Linux the list also holds this process's own threads.
        .filter(|(_, p)| p.parent() == Some(me) && p.thread_kind().is_none())
        .map(|(pid, p)| ChildProcess {
            pid: pid.as_u32(),
            name: p.name().to_string_lossy().into_owned(),
        })
        .collect();
    out.sort_by_key(|c| c.pid);
    out
}

/// The child processes as one `startup.log` clause.
pub fn children_clause(children: &[ChildProcess]) -> String {
    if children.is_empty() {
        return "; no child processes".into();
    }
    let list: Vec<String> = children
        .iter()
        .map(|c| format!("{} {}", c.pid, c.name))
        .collect();
    format!(
        "; {} child process(es) still running: {}",
        children.len(),
        list.join(", ")
    )
}

/// The report's text.
pub fn render_report(
    heading: &str,
    state: Option<&str>,
    children: &[ChildProcess],
    threads: &[String],
) -> String {
    let info = mmcl_core::build::info();
    let mut out = String::new();
    out.push_str(heading);
    out.push('\n');
    out.push_str(&format!(
        "{} {} ({}), {} {}, pid {}\n",
        info.app_name,
        info.version,
        info.compiler,
        std::env::consts::OS,
        std::env::consts::ARCH,
        std::process::id()
    ));
    if let Some(state) = state {
        out.push_str(&format!("State: {state}\n"));
    }
    out.push('\n');
    if children.is_empty() {
        out.push_str("Child processes: none\n");
    } else {
        out.push_str(&format!("Child processes ({}):\n", children.len()));
        for c in children {
            out.push_str(&format!("  {} {}\n", c.pid, c.name));
        }
    }
    if !threads.is_empty() {
        out.push_str(&format!("\nThreads ({}), id state name:\n", threads.len()));
        for t in threads {
            out.push_str(&format!("  {t}\n"));
        }
    }
    out.push_str(
        "\nThread stacks: on Windows, the minidump with this file's name (.dmp) next to it; \
         other platforms record none.\n",
    );
    out
}

/// The name and scheduler state in a `/proc/<pid>/task/<tid>/stat` line (`tid (name) S ...`;
/// the name may hold spaces and parentheses).
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub fn parse_task_stat(stat: &str) -> Option<(String, char)> {
    let open = stat.find('(')?;
    let close = stat.rfind(')')?;
    if close <= open {
        return None;
    }
    let state = stat[close + 1..].trim_start().chars().next()?;
    Some((stat[open + 1..close].to_string(), state))
}

/// Every thread of this process as `id state name` (Linux only; elsewhere empty).
fn thread_lines() -> Vec<String> {
    #[cfg(target_os = "linux")]
    {
        let Ok(dir) = std::fs::read_dir("/proc/self/task") else {
            return Vec::new();
        };
        let mut threads: Vec<(u32, String, char)> = dir
            .flatten()
            .filter_map(|e| {
                let tid: u32 = e.file_name().to_str()?.parse().ok()?;
                let stat = std::fs::read_to_string(e.path().join("stat")).ok()?;
                let (name, state) = parse_task_stat(&stat)?;
                Some((tid, name, state))
            })
            .collect();
        threads.sort_by_key(|t| t.0);
        threads
            .into_iter()
            .map(|(tid, name, state)| format!("{tid} {state} {name}"))
            .collect()
    }
    #[cfg(not(target_os = "linux"))]
    {
        Vec::new()
    }
}

/// `<client root>/logs`, next to `startup.log`.
fn logs_dir() -> PathBuf {
    let log = mmcl_log::startup_diag::log_path();
    log.parent().map(Path::to_path_buf).unwrap_or_default()
}

/// Writes `logs/<prefix><time>.log`, notes it in `startup.log` with the child processes, then
/// (Windows, when `minidump`) writes the minidump: last, because an in-process dump suspends the
/// other threads and can deadlock on a lock one of them holds. Never panics out.
fn write_report(prefix: &str, heading: &str, event: &str, state: Option<String>, minidump: bool) {
    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let dir = logs_dir();
        let stamp = chrono::Local::now().format("%Y%m%d-%H%M%S");
        let file = dir.join(format!("{prefix}{stamp}.log"));
        let children = live_children();
        let text = render_report(heading, state.as_deref(), &children, &thread_lines());
        let clause = children_clause(&children);
        let written = std::fs::create_dir_all(&dir).and_then(|_| std::fs::write(&file, text));
        let name = file
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        match written {
            Ok(()) => crate::startup_guard::record(&format!("{event}; report in {name}{clause}")),
            Err(e) => crate::startup_guard::record(&format!(
                "{event}, and the report could not be written ({e}){clause}"
            )),
        }
        #[cfg(not(windows))]
        let _ = minidump;
        #[cfg(windows)]
        if minidump {
            let dump = file.with_extension("dmp");
            match win::write_minidump(&dump) {
                Ok(()) => crate::startup_guard::record(&format!(
                    "Minidump of the launcher in {}",
                    dump.file_name()
                        .map(|n| n.to_string_lossy().into_owned())
                        .unwrap_or_default()
                )),
                Err(e) => {
                    let _ = std::fs::remove_file(&dump);
                    crate::startup_guard::record(&format!(
                        "The minidump could not be written ({e})"
                    ));
                }
            }
        }
    }));
}

/// Whether a takeover may end `pid`: never 0, never this process.
pub fn may_end(pid: u32) -> bool {
    pid != 0 && pid != std::process::id()
}

/// Whether `pid` is another copy of this launcher run by this OS user: the same executable as
/// this process, and the same user. Only such a process may be offered for ending when a
/// hand-off reports it frozen.
pub fn is_own_launcher_process(pid: u32) -> bool {
    if !may_end(pid) {
        return false;
    }
    use sysinfo::{Pid, ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};
    let me = Pid::from_u32(std::process::id());
    let other = Pid::from_u32(pid);
    let mut sys = System::new();
    sys.refresh_processes_specifics(
        ProcessesToUpdate::Some(&[me, other]),
        ProcessRefreshKind::new()
            .with_exe(UpdateKind::Always)
            .with_user(UpdateKind::Always),
    );
    let (Some(o), Some(s)) = (sys.process(other), sys.process(me)) else {
        return false;
    };
    same_program_and_user(o.exe(), s.exe(), o.user_id(), s.user_id())
}

/// Whether two processes run the same executable as the same user. A process whose details
/// the OS does not reveal (as for another user's process) never matches. Paths compare without
/// case on Windows.
pub fn same_program_and_user<U: PartialEq>(
    other_exe: Option<&Path>,
    self_exe: Option<&Path>,
    other_user: Option<&U>,
    self_user: Option<&U>,
) -> bool {
    let (Some(oe), Some(se), Some(ou), Some(su)) = (other_exe, self_exe, other_user, self_user)
    else {
        return false;
    };
    let same_exe = if cfg!(windows) {
        oe.to_string_lossy().to_lowercase() == se.to_string_lossy().to_lowercase()
    } else {
        oe == se
    };
    same_exe && ou == su
}

/// Ends the frozen launcher `pid` (forced at once: it cannot run its shutdown), waits for it to
/// go, then takes the single-instance lock with `take_lock`. Ends that process only, by that id.
/// `true` once this process holds the lock.
pub fn end_process_and_take_lock(pid: u32, take_lock: impl Fn() -> bool) -> bool {
    if !may_end(pid) {
        return false;
    }
    if !end_process(pid) {
        return false;
    }
    wait_until_gone(pid, END_WAIT);
    for attempt in 0..ACQUIRE_ATTEMPTS {
        if take_lock() {
            return true;
        }
        if attempt + 1 < ACQUIRE_ATTEMPTS {
            std::thread::sleep(ACQUIRE_INTERVAL);
        }
    }
    false
}

fn wait_until_gone(pid: u32, wait: Duration) {
    let deadline = Instant::now() + wait;
    while is_alive(pid) && Instant::now() < deadline {
        std::thread::sleep(Duration::from_millis(100));
    }
}

/// Forces `pid` to end. `true` when it was ended or was already gone.
#[cfg(windows)]
fn end_process(pid: u32) -> bool {
    use windows_sys::Win32::Foundation::{CloseHandle, ERROR_INVALID_PARAMETER, GetLastError};
    use windows_sys::Win32::System::Threading::{OpenProcess, PROCESS_TERMINATE, TerminateProcess};
    // SAFETY: plain Win32 calls; the handle is closed before returning.
    unsafe {
        let handle = OpenProcess(PROCESS_TERMINATE, 0, pid);
        if handle.is_null() {
            // No such process: it has gone already.
            return GetLastError() == ERROR_INVALID_PARAMETER;
        }
        let ended = TerminateProcess(handle, 1) != 0;
        CloseHandle(handle);
        ended
    }
}

#[cfg(windows)]
fn is_alive(pid: u32) -> bool {
    use windows_sys::Win32::Foundation::{CloseHandle, WAIT_TIMEOUT};
    use windows_sys::Win32::System::Threading::{
        OpenProcess, PROCESS_SYNCHRONIZE, WaitForSingleObject,
    };
    // SAFETY: plain Win32 calls; the handle is closed before returning.
    unsafe {
        let handle = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
        if handle.is_null() {
            return false;
        }
        let alive = WaitForSingleObject(handle, 0) == WAIT_TIMEOUT;
        CloseHandle(handle);
        alive
    }
}

/// Forces `pid` to end (`SIGKILL`). `true` when it was ended or was already gone.
#[cfg(unix)]
fn end_process(pid: u32) -> bool {
    let Ok(pid) = libc::pid_t::try_from(pid) else {
        return false;
    };
    // SAFETY: a signal to one positive process id.
    if unsafe { libc::kill(pid, libc::SIGKILL) } == 0 {
        return true;
    }
    std::io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
}

#[cfg(unix)]
fn is_alive(pid: u32) -> bool {
    let Ok(pid) = libc::pid_t::try_from(pid) else {
        return false;
    };
    // SAFETY: signal 0 only checks that the process exists.
    unsafe { libc::kill(pid, 0) == 0 }
}

#[cfg(not(any(windows, unix)))]
fn end_process(_pid: u32) -> bool {
    false
}

#[cfg(not(any(windows, unix)))]
fn is_alive(_pid: u32) -> bool {
    false
}

#[cfg(windows)]
mod win {
    use std::os::windows::io::AsRawHandle as _;
    use std::path::Path;

    use windows_sys::Win32::System::Diagnostics::Debug::{
        MiniDumpWithThreadInfo, MiniDumpWithUnloadedModules, MiniDumpWriteDump,
    };
    use windows_sys::Win32::System::Threading::{GetCurrentProcess, GetCurrentProcessId};

    /// A minidump of this process (every thread's stack, thread names and modules) at `path`.
    pub fn write_minidump(path: &Path) -> std::io::Result<()> {
        let file = std::fs::File::create(path)?;
        // SAFETY: this process's pseudo-handle and id, an open file handle that outlives the
        // call, and no optional streams.
        let ok = unsafe {
            MiniDumpWriteDump(
                GetCurrentProcess(),
                GetCurrentProcessId(),
                file.as_raw_handle() as _,
                MiniDumpWithThreadInfo | MiniDumpWithUnloadedModules,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
            )
        };
        if ok == 0 {
            return Err(std::io::Error::last_os_error());
        }
        file.sync_all()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Ticks with the ping never answered, returning the ticks that asked for a report.
    fn frozen_for(watch: &mut UiWatch, ticks: u32) -> Vec<u32> {
        (1..=ticks)
            .filter(|_| watch.tick(true, false).report)
            .collect()
    }

    // ---- FxWatchdogTest ----

    #[test]
    fn fewer_unanswered_ticks_than_the_threshold_is_no_stall() {
        assert!(!stalled_for(0, UNRESPONSIVE_MS));
        assert!(!stalled_for(4, UNRESPONSIVE_MS));
    }

    #[test]
    fn enough_unanswered_ticks_is_a_stall() {
        assert!(stalled_for(5, UNRESPONSIVE_MS));
        assert!(stalled_for(10, STALL_MS));
        assert!(!stalled_for(9, STALL_MS));
    }

    #[test]
    fn the_hand_off_threshold_is_shorter_than_the_report_threshold() {
        // A second launch should see "not responding" before the report is even written.
        const { assert!(UNRESPONSIVE_MS < STALL_MS) };
    }

    #[test]
    fn not_started_is_never_unresponsive() {
        assert!(!is_unresponsive());
    }

    #[test]
    fn the_report_names_the_hang_the_process_and_its_children() {
        let children = [
            ChildProcess {
                pid: 4242,
                name: "java.exe".into(),
            },
            ChildProcess {
                pid: 4343,
                name: "helper".into(),
            },
        ];
        let text = render_report(
            "UI thread unanswered for 12345 ms",
            Some("main window open, screen home"),
            &children,
            &["7 S main".to_string()],
        );
        assert!(
            text.starts_with("UI thread unanswered for 12345 ms\n"),
            "{text}"
        );
        assert!(
            text.contains(&format!("pid {}", std::process::id())),
            "{text}"
        );
        assert!(
            text.contains("State: main window open, screen home"),
            "{text}"
        );
        assert!(text.contains("Child processes (2):"), "{text}");
        assert!(text.contains("  4242 java.exe"), "{text}");
        assert!(text.contains("  7 S main"), "{text}");
        let none = render_report("x", None, &[], &[]);
        assert!(none.contains("Child processes: none"), "{none}");
        assert!(!none.contains("State:"), "{none}");
        assert!(!none.contains("Threads"), "{none}");
    }

    // ---- Rust-only ----

    #[test]
    fn a_frozen_ui_is_unresponsive_at_five_ticks_and_reported_at_ten() {
        let mut w = UiWatch::default();
        // The first tick posts the first ping.
        assert_eq!(
            w.tick(false, false),
            Tick {
                post_ping: true,
                report: false
            }
        );
        for n in 1..=4 {
            assert!(!w.tick(true, false).post_ping);
            assert_eq!(w.missed(), n);
            assert!(!stalled_for(w.missed(), UNRESPONSIVE_MS));
        }
        w.tick(true, false);
        assert!(stalled_for(w.missed(), UNRESPONSIVE_MS));
        let reports = frozen_for(&mut w, 5);
        assert_eq!(reports, vec![5], "one report, on the tenth tick");
        assert_eq!(w.missed(), 10);
        assert!(frozen_for(&mut w, 100).is_empty(), "one report per stall");
    }

    #[test]
    fn an_answer_resets_the_count_and_a_new_stall_gets_a_new_report() {
        let mut w = UiWatch::default();
        assert_eq!(frozen_for(&mut w, 12), vec![10]);
        assert_eq!(
            w.tick(false, false),
            Tick {
                post_ping: true,
                report: false
            }
        );
        assert_eq!(w.missed(), 0);
        assert_eq!(frozen_for(&mut w, 10), vec![10]);
    }

    #[test]
    fn reports_stop_at_the_cap() {
        let mut w = UiWatch::default();
        let mut total = 0;
        for _ in 0..(MAX_REPORTS + 3) {
            total += frozen_for(&mut w, 11).len() as u32;
            w.tick(false, false);
        }
        assert_eq!(total, MAX_REPORTS);
    }

    #[test]
    fn a_pause_counts_nothing() {
        let mut w = UiWatch::default();
        frozen_for(&mut w, 4);
        for _ in 0..30 {
            let t = w.tick(true, true);
            assert!(!t.report && !t.post_ping);
            assert_eq!(w.missed(), 0);
        }
        assert!(w.tick(false, true).post_ping);
    }

    #[test]
    fn a_pause_guard_ends_when_dropped() {
        // Other tests may hold pauses of their own at the same time: only this guard's own
        // count is checked.
        let guard = pause_ui();
        assert!(PAUSED.load(Ordering::SeqCst) >= 1);
        drop(guard);
        let p = pause_ui();
        let q = pause_ui();
        assert!(PAUSED.load(Ordering::SeqCst) >= 2);
        drop((p, q));
    }

    #[test]
    fn the_startup_line_lists_child_processes() {
        assert_eq!(children_clause(&[]), "; no child processes");
        let c = children_clause(&[ChildProcess {
            pid: 12,
            name: "java".into(),
        }]);
        assert_eq!(c, "; 1 child process(es) still running: 12 java");
    }

    #[test]
    fn task_stat_lines_give_the_name_and_state() {
        assert_eq!(
            parse_task_stat("1234 (main) S 1 2 3"),
            Some(("main".into(), 'S'))
        );
        assert_eq!(
            parse_task_stat("77 (tokio (rt) 1) D 0"),
            Some(("tokio (rt) 1".into(), 'D'))
        );
        assert_eq!(parse_task_stat("garbage"), None);
    }

    #[test]
    fn a_takeover_never_ends_nothing_or_itself() {
        assert!(!may_end(0));
        assert!(!may_end(std::process::id()));
        assert!(!end_process_and_take_lock(0, || true));
        assert!(!end_process_and_take_lock(std::process::id(), || true));
    }

    #[test]
    fn the_current_process_is_alive_and_lists_its_children() {
        assert!(is_alive(std::process::id()));
        // A process this test started shows up as a child.
        let child = if cfg!(windows) {
            std::process::Command::new("cmd")
                .args(["/c", "ping -n 3 127.0.0.1 > nul"])
                .spawn()
        } else {
            std::process::Command::new("sleep").arg("2").spawn()
        };
        if let Ok(mut child) = child {
            let pid = child.id();
            assert!(live_children().iter().any(|c| c.pid == pid));
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}
