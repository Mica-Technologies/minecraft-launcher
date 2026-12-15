// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Runs the programs the installers need (`pkexec`, `hdiutil`, `ditto`, the helpers), so tests
//! can replace them with a fake that records the commands (Java `ProcessRunner`).

use std::io;
use std::process::{Command, Stdio};

/// Runs external programs.
pub trait ProcessRunner: Send + Sync {
    /// Runs a command to completion, its output discarded; returns the exit code (`-1` when
    /// it ended without one, such as by a signal).
    fn run(&self, command: &[String]) -> io::Result<i32>;

    /// Starts a command that outlives the launcher: nothing waits for it, and it holds none of
    /// the launcher's standard streams.
    fn start_detached(&self, command: &[String]) -> io::Result<()>;
}

/// The runner backed by [`std::process::Command`].
#[derive(Debug, Default, Clone, Copy)]
pub struct SystemRunner;

fn command(parts: &[String]) -> io::Result<Command> {
    let (program, args) = parts
        .split_first()
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "empty command"))?;
    let mut cmd = Command::new(program);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    Ok(cmd)
}

impl ProcessRunner for SystemRunner {
    fn run(&self, parts: &[String]) -> io::Result<i32> {
        Ok(command(parts)?.status()?.code().unwrap_or(-1))
    }

    fn start_detached(&self, parts: &[String]) -> io::Result<()> {
        let mut cmd = command(parts)?;
        detach(&mut cmd);
        cmd.spawn().map(|_| ())
    }
}

/// Makes `cmd` independent of the launcher: its own process group (Unix), or a detached
/// process without a console (Windows).
pub fn detach(cmd: &mut Command) {
    #[cfg(unix)]
    {
        use std::os::unix::process::CommandExt as _;
        cmd.process_group(0);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt as _;
        const DETACHED_PROCESS: u32 = 0x0000_0008;
        const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
        cmd.creation_flags(DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP);
    }
    #[cfg(not(any(unix, windows)))]
    let _ = cmd;
}

/// Kills a child started with [`detach`] and waits for it. On Unix the whole process group goes:
/// the child leads its own group, and a starter such as the AppImage's `AppRun` script runs the
/// real program as its own child, which a kill of the script's PID alone would leave running
/// (SIGKILL cannot be passed on). On Windows, the child itself, by its handle.
pub fn kill_detached(child: &mut std::process::Child) {
    #[cfg(unix)]
    {
        if let Ok(pid) = libc::pid_t::try_from(child.id())
            && pid > 0
        {
            // SAFETY: plain syscall; a negative PID names the group this child leads.
            unsafe {
                libc::kill(-pid, libc::SIGKILL);
            }
        }
    }
    let _ = child.kill();
    let _ = child.wait();
}

/// A fake runner that records commands and answers `run` with a fixed exit code.
#[cfg(test)]
#[derive(Default)]
pub struct FakeRunner {
    pub code: i32,
    pub ran: parking_lot::Mutex<Vec<Vec<String>>>,
    pub started: parking_lot::Mutex<Vec<Vec<String>>>,
}

#[cfg(test)]
impl ProcessRunner for FakeRunner {
    fn run(&self, command: &[String]) -> io::Result<i32> {
        self.ran.lock().push(command.to_vec());
        Ok(self.code)
    }

    fn start_detached(&self, command: &[String]) -> io::Result<()> {
        self.started.lock().push(command.to_vec());
        Ok(())
    }
}

#[cfg(all(test, unix))]
mod group_kill_tests {
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    /// A detached starter that runs the real program as its own child: killing it ends both.
    #[test]
    fn killing_a_detached_child_ends_its_whole_group() {
        let dir = tempfile::tempdir().unwrap();
        let pid_file = dir.path().join("grandchild.pid");
        let mut cmd = Command::new("/bin/sh");
        cmd.arg("-c")
            .arg(format!(
                "sleep 30 & echo $! > '{}'; wait",
                pid_file.display()
            ))
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        super::detach(&mut cmd);
        let mut child = cmd.spawn().unwrap();
        let deadline = Instant::now() + Duration::from_secs(10);
        let grandchild: libc::pid_t = loop {
            if let Some(pid) = std::fs::read_to_string(&pid_file)
                .ok()
                .and_then(|s| s.trim().parse().ok())
            {
                break pid;
            }
            assert!(Instant::now() < deadline, "the starter never ran");
            std::thread::sleep(Duration::from_millis(20));
        };
        super::kill_detached(&mut child);
        let deadline = Instant::now() + Duration::from_secs(10);
        // SAFETY: signal 0 only checks that the process exists. A killed process waiting to be
        // reaped (state `Z`, Linux) counts as gone.
        let alive = || {
            let exists = unsafe { libc::kill(grandchild, 0) } == 0;
            exists
                && !std::fs::read_to_string(format!("/proc/{grandchild}/stat")).is_ok_and(|s| {
                    s.rsplit(')')
                        .next()
                        .is_some_and(|r| r.trim_start().starts_with('Z'))
                })
        };
        while alive() {
            assert!(
                Instant::now() < deadline,
                "the grandchild outlived the kill"
            );
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}
