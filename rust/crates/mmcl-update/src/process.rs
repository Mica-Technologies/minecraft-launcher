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
