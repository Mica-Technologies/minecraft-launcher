// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Finds Steam on this computer and the Steam accounts that have signed in to it (Java
//! `SteamLocator`).
//!
//! Locations: Windows reads `SteamPath` from `HKCU\Software\Valve\Steam` (falling back to
//! `Program Files (x86)\Steam`); macOS uses `~/Library/Application Support/Steam`; Linux and the
//! Steam Deck use `~/.steam/steam` (usually a link to `~/.local/share/Steam`), Debian's and
//! Snap's folders, and the Flatpak's under `~/.var/app/com.valvesoftware.Steam`. A folder counts
//! when it holds `userdata`.
//!
//! Accounts are the numeric folders in `userdata` (32-bit account IDs; `0` is not one), with
//! names and sign-in times from `config/loginusers.vdf` where it lists them.

use std::collections::HashSet;
use std::path::{Path, PathBuf};

use crate::text_vdf::{self, TextValue};

/// The Steam Flatpak's application ID.
pub const FLATPAK_ID: &str = "com.valvesoftware.Steam";
/// SteamID64 of account ID 0; an account ID is a SteamID64 minus this.
const STEAM_ID64_BASE: u64 = 76_561_197_960_265_728;

/// A Steam installation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SteamInstall {
    /// The folder holding `userdata`.
    pub root: PathBuf,
    /// Whether it is the Steam Flatpak (its shortcuts run inside its sandbox).
    pub flatpak: bool,
}

impl SteamInstall {
    /// The folder of one account's configuration: `userdata/<id>/config`.
    pub fn config(&self, account_id: u64) -> PathBuf {
        self.root
            .join("userdata")
            .join(account_id.to_string())
            .join("config")
    }
}

/// A Steam account that has used this Steam.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Account {
    /// The 32-bit account ID (the `userdata` folder's name).
    pub account_id: u64,
    /// The display name, or `""` when unknown.
    pub persona_name: String,
    /// The last sign-in time (Unix seconds), or 0 when unknown.
    pub timestamp: i64,
    /// Whether Steam marked it as the most recent.
    pub most_recent: bool,
}

/// The Steam installations on this computer, without duplicates (links resolved). Empty when
/// Steam is not installed.
pub fn find() -> Vec<SteamInstall> {
    let Some(home) = dirs::home_dir() else {
        return Vec::new();
    };
    let windows_steam_path = read_windows_steam_path();
    let mut found = Vec::new();
    let mut seen = HashSet::new();
    for candidate in candidates(
        std::env::consts::OS,
        &home,
        &mmcl_core::handheld::process_env,
        windows_steam_path.as_deref(),
    ) {
        if !candidate.root.join("userdata").is_dir() {
            continue;
        }
        let real = std::fs::canonicalize(&candidate.root).unwrap_or(candidate.root.clone());
        if seen.insert(real.clone()) {
            found.push(SteamInstall {
                root: strip_verbatim(real),
                flatpak: candidate.flatpak,
            });
        }
    }
    found
}

/// `canonicalize` on Windows returns `\\?\C:\...`; Steam and the user know `C:\...`.
fn strip_verbatim(path: PathBuf) -> PathBuf {
    let s = path.to_string_lossy();
    match s.strip_prefix(r"\\?\") {
        Some(rest) if !rest.starts_with("UNC\\") => PathBuf::from(rest),
        _ => path,
    }
}

/// Where Steam may be installed, most likely first. Pure, for tests.
///
/// `os` is a `std::env::consts::OS` value; `env` reads environment variables;
/// `windows_steam_path` is the registry's `SteamPath`.
pub fn candidates(
    os: &str,
    home: &Path,
    env: &dyn Fn(&str) -> Option<String>,
    windows_steam_path: Option<&str>,
) -> Vec<SteamInstall> {
    let native = |root: PathBuf| SteamInstall {
        root,
        flatpak: false,
    };
    let mut list = Vec::new();
    match os {
        "windows" => {
            let mut add = |path: Option<String>| {
                if let Some(p) = path.map(|p| p.trim().to_string()).filter(|p| !p.is_empty()) {
                    list.push(native(PathBuf::from(p)));
                }
            };
            add(windows_steam_path.map(str::to_string));
            add(env("ProgramFiles(x86)").map(|pf| format!("{pf}\\Steam")));
        }
        "macos" => list.push(native(
            home.join("Library")
                .join("Application Support")
                .join("Steam"),
        )),
        _ => {
            list.push(native(home.join(".steam").join("steam")));
            list.push(native(home.join(".local").join("share").join("Steam")));
            list.push(native(home.join(".steam").join("debian-installation")));
            list.push(native(
                home.join("snap")
                    .join("steam")
                    .join("common")
                    .join(".local")
                    .join("share")
                    .join("Steam"),
            ));
            let flatpak = home.join(".var").join("app").join(FLATPAK_ID);
            for root in [
                flatpak.join(".local").join("share").join("Steam"),
                flatpak.join(".steam").join("steam"),
                flatpak.join("data").join("Steam"),
            ] {
                list.push(SteamInstall {
                    root,
                    flatpak: true,
                });
            }
        }
    }
    list
}

/// The accounts of a Steam installation, the most recent first. Empty when none has signed in.
pub fn accounts(install: &SteamInstall) -> Vec<Account> {
    let Ok(dir) = std::fs::read_dir(install.root.join("userdata")) else {
        return Vec::new();
    };
    let mut ids = Vec::new();
    for entry in dir.flatten() {
        let name = entry.file_name().to_string_lossy().into_owned();
        let numeric =
            !name.is_empty() && name.len() <= 10 && name.bytes().all(|b| b.is_ascii_digit());
        if numeric
            && name != "0"
            && entry.path().is_dir()
            && let Ok(id) = name.parse::<u64>()
        {
            ids.push(id);
        }
    }
    ids.sort_unstable();
    // Accounts are still known from userdata without it, just without names.
    let login_users = std::fs::read_to_string(install.root.join("config").join("loginusers.vdf"))
        .unwrap_or_default();
    accounts_from(&ids, &login_users)
}

/// Combines the `userdata` account IDs with what `loginusers.vdf` says, the most recent first
/// (Steam's mark, then the latest sign-in). Pure, for tests.
pub fn accounts_from(account_ids: &[u64], login_users: &str) -> Vec<Account> {
    let parsed = text_vdf::parse(login_users);
    let users = match text_vdf::get(&parsed, "users") {
        Some(TextValue::Map(m)) => m.clone(),
        _ => Vec::new(),
    };
    let mut accounts: Vec<Account> = account_ids
        .iter()
        .map(|&id| {
            let key = (id + STEAM_ID64_BASE).to_string();
            let empty: text_vdf::TextMap = Vec::new();
            let user = match text_vdf::get(&users, &key) {
                Some(TextValue::Map(m)) => m,
                _ => &empty,
            };
            Account {
                account_id: id,
                persona_name: text_vdf::string_ignore_case(user, "PersonaName").to_string(),
                timestamp: text_vdf::string_ignore_case(user, "Timestamp")
                    .parse()
                    .unwrap_or(0),
                most_recent: text_vdf::string_ignore_case(user, "MostRecent") == "1",
            }
        })
        .collect();
    // Stable: ties keep the userdata order.
    accounts.sort_by(|a, b| {
        b.most_recent
            .cmp(&a.most_recent)
            .then(b.timestamp.cmp(&a.timestamp))
    });
    accounts
}

/// The account to add entries for by default: the one Steam marked most recent, else the one
/// that signed in last.
pub fn most_recent(accounts: &[Account]) -> Option<&Account> {
    accounts.first()
}

/// The `SteamPath` value in `reg query` output, with Windows separators. Pure, for tests.
pub fn parse_reg_steam_path(output: &str) -> Option<String> {
    output.lines().find_map(|line| {
        let mut parts = line.split_whitespace();
        if parts.next()? != "SteamPath" {
            return None;
        }
        let kind = parts.next()?;
        if kind != "REG_SZ" && kind != "REG_EXPAND_SZ" {
            return None;
        }
        // The value is the rest of the line after the type, spaces inside it kept.
        let (_, after) = line.trim().split_once(kind)?;
        let after = after.trim();
        (!after.is_empty()).then(|| after.replace('/', "\\"))
    })
}

/// The Windows registry's `SteamPath`, via `reg query` (no console window).
#[cfg(windows)]
fn read_windows_steam_path() -> Option<String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let output = std::process::Command::new("reg")
        .args(["query", r"HKCU\Software\Valve\Steam", "/v", "SteamPath"])
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(std::process::Stdio::null())
        .output()
        .ok()?;
    parse_reg_steam_path(&String::from_utf8_lossy(&output.stdout))
}

#[cfg(not(windows))]
fn read_windows_steam_path() -> Option<String> {
    None
}

#[cfg(test)]
mod tests {
    //! Java `SteamLocatorTest`.
    use super::*;

    /// A made-up loginusers.vdf in Steam's layout: two accounts, the second signed in last.
    const LOGIN_USERS: &str = "\"users\"\n{\n\t\"76561197960265829\"\n\t{\n\t\t\"AccountName\"\t\t\"first_account\"\n\t\t\"PersonaName\"\t\t\"First \\\"Player\\\"\"\n\t\t\"MostRecent\"\t\t\"0\"\n\t\t\"Timestamp\"\t\t\"1700000000\"\n\t}\n\t// a comment\n\t\"76561197960265930\"\n\t{\n\t\t\"AccountName\"\t\t\"second_account\"\n\t\t\"PersonaName\"\t\t\"Second\"\n\t\t\"Timestamp\"\t\t\"1710000000\"\n\t}\n}\n";

    #[test]
    fn accounts_come_from_userdata_with_names_from_login_users() {
        let accounts = accounts_from(&[101, 202, 303], LOGIN_USERS);
        assert_eq!(accounts.len(), 3);
        assert_eq!(accounts[0].account_id, 202, "the latest sign-in first");
        assert_eq!(accounts[0].persona_name, "Second");
        assert_eq!(accounts[1].persona_name, "First \"Player\"");
        assert_eq!(accounts[2].account_id, 303, "known only from userdata");
        assert_eq!(accounts[2].persona_name, "");
        assert_eq!(most_recent(&accounts).unwrap().account_id, 202);
    }

    #[test]
    fn steams_most_recent_mark_wins_over_the_timestamp() {
        let marked = LOGIN_USERS.replace("\"MostRecent\"\t\t\"0\"", "\"MostRecent\"\t\t\"1\"");
        let accounts = accounts_from(&[101, 202], &marked);
        assert_eq!(most_recent(&accounts).unwrap().account_id, 101);
    }

    #[test]
    fn without_login_users_accounts_are_still_listed() {
        assert_eq!(accounts_from(&[101], "").len(), 1);
        assert_eq!(accounts_from(&[101], "\"users\" { \"broken").len(), 1);
        assert!(most_recent(&[]).is_none());
    }

    #[test]
    fn reads_accounts_from_an_install() {
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path();
        for sub in ["userdata/101/config", "userdata/0", "userdata/ac", "config"] {
            std::fs::create_dir_all(root.join(sub)).unwrap();
        }
        std::fs::write(root.join("config/loginusers.vdf"), LOGIN_USERS).unwrap();
        let install = SteamInstall {
            root: root.to_path_buf(),
            flatpak: false,
        };
        let accounts = accounts(&install);
        assert_eq!(
            accounts.len(),
            1,
            "0 and non-numeric folders are not accounts"
        );
        assert_eq!(accounts[0].persona_name, "First \"Player\"");
        assert_eq!(
            install.config(101),
            root.join("userdata").join("101").join("config")
        );
    }

    #[test]
    fn candidate_folders_per_platform() {
        let home = Path::new("/home/player");
        let none = |_: &str| None::<String>;
        let linux = candidates("linux", home, &none, None);
        assert_eq!(linux[0].root, home.join(".steam").join("steam"));
        assert!(
            linux
                .iter()
                .any(|i| i.flatpak && i.root.to_string_lossy().contains(FLATPAK_ID))
        );
        let mac = &candidates("macos", home, &none, None)[0].root;
        assert_eq!(
            *mac,
            home.join("Library")
                .join("Application Support")
                .join("Steam")
        );
        let env =
            |k: &str| (k == "ProgramFiles(x86)").then(|| r"C:\Program Files (x86)".to_string());
        let windows = candidates("windows", home, &env, Some(r"D:\Games\Steam"));
        assert_eq!(windows.len(), 2);
        assert_eq!(windows[0].root, PathBuf::from(r"D:\Games\Steam"));
        assert_eq!(
            windows[1].root,
            PathBuf::from(r"C:\Program Files (x86)\Steam")
        );
    }

    #[test]
    fn parses_the_registrys_steam_path() {
        let output = "\r\nHKEY_CURRENT_USER\\Software\\Valve\\Steam\r\n    SteamPath    REG_SZ    c:/program files (x86)/steam\r\n\r\n";
        assert_eq!(
            parse_reg_steam_path(output).as_deref(),
            Some(r"c:\program files (x86)\steam")
        );
        assert_eq!(
            parse_reg_steam_path("ERROR: The system was unable to find the specified key"),
            None
        );
    }
}
