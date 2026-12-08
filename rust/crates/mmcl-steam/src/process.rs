// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Tells whether Steam is running, and closes and starts it (Java `SteamProcess`). Steam reads
//! its shortcut list only when it starts and writes it back when it exits, so entries can only
//! be added while it is closed.
//!
//! In the Steam Deck's Game Mode Steam is the whole interface and can't be closed from here:
//! there the user is asked to do it once from Desktop Mode
//! ([`mmcl_core::handheld::in_steam_game_mode`]).

use std::path::Path;
use std::time::{Duration, Instant};

use crate::locator::{FLATPAK_ID, SteamInstall};

/// Environment the launcher's own runtimes set, which Steam must not inherit.
const LAUNCHER_ONLY_ENV: [&str; 6] = [
    "APPIMAGE",
    "APPDIR",
    "ARGV0",
    "OWD",
    "MMCL_STARTER_PATH",
    "MMCL_STARTER_STATE",
];

/// Whether a Steam client process is running for this user (always in Game Mode).
pub fn is_running() -> bool {
    if mmcl_core::handheld::in_steam_game_mode(&mmcl_core::handheld::process_env) {
        return true;
    }
    use sysinfo::{ProcessRefreshKind, ProcessesToUpdate, System, UpdateKind};
    let mut sys = System::new();
    sys.refresh_processes_specifics(
        ProcessesToUpdate::All,
        ProcessRefreshKind::new().with_exe(UpdateKind::Always),
    );
    sys.processes().values().any(|p| {
        let command = match p.exe() {
            Some(exe) => exe.to_string_lossy().into_owned(),
            None => p.name().to_string_lossy().into_owned(),
        };
        is_steam_client(&command)
    })
}

/// Whether a process's executable is the Steam client: `steam` (Linux, also the Flatpak's inside
/// its sandbox), `steam.exe` (Windows) or `steam_osx` (macOS). Helpers such as `steamwebhelper`
/// don't count: they exit with the client.
pub fn is_steam_client(command: &str) -> bool {
    let name = command.replace('\\', "/");
    let name = name.rsplit('/').next().unwrap_or("").to_lowercase();
    name == "steam" || name == "steam.exe" || name == "steam_osx"
}

/// The command that asks Steam to close itself cleanly (saving its files). `os` is a
/// `std::env::consts::OS` value.
pub fn shutdown_command(os: &str, install: &SteamInstall) -> Vec<String> {
    match os {
        "windows" => vec![steam_exe(&install.root), "-shutdown".into()],
        "macos" => vec!["osascript".into(), "-e".into(), "quit app \"Steam\"".into()],
        _ if install.flatpak => vec![
            "flatpak".into(),
            "run".into(),
            FLATPAK_ID.into(),
            "-shutdown".into(),
        ],
        _ => vec!["steam".into(), "-shutdown".into()],
    }
}

/// The command that starts Steam again.
pub fn start_command(os: &str, install: &SteamInstall) -> Vec<String> {
    match os {
        "windows" => vec![steam_exe(&install.root)],
        "macos" => vec!["open".into(), "-a".into(), "Steam".into()],
        _ if install.flatpak => vec!["flatpak".into(), "run".into(), FLATPAK_ID.into()],
        _ => vec!["steam".into()],
    }
}

fn steam_exe(root: &Path) -> String {
    root.join("steam.exe").display().to_string()
}

/// Asks Steam to close and waits until it has, up to `timeout`. `true` once no Steam client
/// runs. Blocking: call it off the UI thread.
pub fn shutdown(install: &SteamInstall, timeout: Duration) -> bool {
    if spawn(&shutdown_command(std::env::consts::OS, install)).is_err() {
        return false;
    }
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if !is_running() {
            // Steam writes its files on the way out; give the last write a moment.
            std::thread::sleep(Duration::from_secs(1));
            return true;
        }
        std::thread::sleep(Duration::from_millis(500));
    }
    !is_running()
}

/// Starts Steam, without the launcher's own environment.
pub fn start(install: &SteamInstall) -> std::io::Result<()> {
    spawn(&start_command(std::env::consts::OS, install))
}

fn spawn(command: &[String]) -> std::io::Result<()> {
    let (program, args) = command
        .split_first()
        .ok_or_else(|| std::io::Error::from(std::io::ErrorKind::InvalidInput))?;
    let mut builder = std::process::Command::new(program);
    builder
        .args(args)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    for var in LAUNCHER_ONLY_ENV {
        builder.env_remove(var);
    }
    if let Some(home) = dirs::home_dir() {
        builder.current_dir(home);
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        builder.creation_flags(CREATE_NO_WINDOW);
    }
    // Detached: Steam outlives the launcher; the child handle is dropped without waiting.
    builder.spawn().map(drop)
}

#[cfg(test)]
mod tests {
    //! Java `SteamLibraryTest` (process part).
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn recognises_the_steam_client_on_every_platform() {
        assert!(is_steam_client(
            "/home/player/.local/share/Steam/ubuntu12_32/steam"
        ));
        assert!(is_steam_client(r"C:\Program Files (x86)\Steam\steam.exe"));
        assert!(is_steam_client(
            "/Applications/Steam.app/Contents/MacOS/steam_osx"
        ));
        assert!(!is_steam_client(
            "/home/player/.local/share/Steam/ubuntu12_64/steamwebhelper"
        ));
        assert!(!is_steam_client("/usr/bin/steam-runtime-launcher-service"));
    }

    #[test]
    fn closes_and_starts_steam_with_the_platforms_command() {
        let native = SteamInstall {
            root: PathBuf::from("/home/player/.steam/steam"),
            flatpak: false,
        };
        let flatpak = SteamInstall {
            root: PathBuf::from("/x"),
            flatpak: true,
        };
        assert_eq!(
            shutdown_command("linux", &native),
            vec!["steam", "-shutdown"]
        );
        assert_eq!(
            shutdown_command("linux", &flatpak),
            vec!["flatpak", "run", FLATPAK_ID, "-shutdown"]
        );
        assert_eq!(
            shutdown_command("macos", &native),
            vec!["osascript", "-e", "quit app \"Steam\""]
        );
        let windows = shutdown_command("windows", &native);
        assert_eq!(windows[1], "-shutdown");
        assert!(windows[0].ends_with("steam.exe"));
        assert_eq!(start_command("linux", &native), vec!["steam"]);
        assert_eq!(start_command("macos", &native), vec!["open", "-a", "Steam"]);
    }
}
