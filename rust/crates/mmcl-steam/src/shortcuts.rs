// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The non-Steam-game entries in a `shortcuts.vdf` tree (Java `SteamShortcuts`): what the
//! launcher adds, how Steam derives their IDs, and how the launcher finds its own entries again.
//!
//! An entry is the launcher's when its `LaunchOptions` start with `--steam` and equal the wanted
//! options, and (for the side-by-side Rust build) its `Exe` is this launcher's program; see
//! [`Owner`]. Every other entry is the user's (or the other launcher's) and is never changed.

use std::path::Path;

use mmcl_core::args::ARG_STEAM;

use crate::vdf::{Node, Value};

/// One entry the launcher wants in the Steam library.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    /// The title Steam shows.
    pub app_name: String,
    /// The program to run, unquoted.
    pub exe: String,
    /// Its working folder, unquoted.
    pub start_dir: String,
    /// An absolute path to an icon image, or `""`.
    pub icon: String,
    /// The arguments, starting with `--steam`.
    pub launch_options: String,
}

/// Which `--steam` entries are this launcher's.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Owner {
    /// Every entry with the wanted launch options (Java's rule; the Java identity).
    AnyProgram,
    /// Only entries whose `Exe` is this program. The side-by-side Rust build writes the same
    /// launch options as the Java launcher, so this keeps it off the Java launcher's entries.
    Program {
        /// The program, unquoted.
        exe: String,
        /// Compare ignoring case (Windows and macOS file systems).
        ignore_case: bool,
    },
}

impl Owner {
    /// The owner rule for the running build: [`Owner::AnyProgram`] under the Java identity,
    /// else [`Owner::Program`] for `program`.
    pub fn for_identity(kind: mmcl_core::IdentityKind, program: &Path) -> Owner {
        match kind {
            mmcl_core::IdentityKind::Java => Owner::AnyProgram,
            _ => Owner::Program {
                exe: program.display().to_string(),
                ignore_case: cfg!(any(windows, target_os = "macos")),
            },
        }
    }

    /// Whether a stored `Exe` (quoted or not) is this owner's program.
    fn owns_exe(&self, stored_exe: Option<&str>) -> bool {
        match self {
            Owner::AnyProgram => true,
            Owner::Program { exe, ignore_case } => {
                let Some(stored) = stored_exe else {
                    return false;
                };
                let a = normalize(unquote(stored), *ignore_case);
                let b = normalize(exe, *ignore_case);
                a == b
            }
        }
    }
}

fn unquote(s: &str) -> &str {
    let t = s.trim();
    t.strip_prefix('"')
        .and_then(|r| r.strip_suffix('"'))
        .unwrap_or(t)
}

fn normalize(path: &str, ignore_case: bool) -> String {
    let p = if ignore_case {
        // Windows paths: one separator, case folded.
        path.replace('/', "\\").to_lowercase()
    } else {
        path.to_string()
    };
    p.trim_end_matches(['\\', '/']).to_string()
}

/// The launch options for the launcher's own entry: `--steam`.
pub fn launcher_options() -> String {
    ARG_STEAM.to_string()
}

/// The launch options for a modpack's entry: `--steam "<name>"`, quoted for the platform Steam
/// runs it on (a shell on Linux and macOS, a Windows command line on Windows). Line breaks and
/// NULs are dropped.
pub fn pack_options(pack_name: &str, windows: bool) -> String {
    let mut quoted = String::from("\"");
    // Windows command-line rule: a run of backslashes is literal unless a quote follows it, so
    // the run is doubled before an escaped quote and before the closing quote.
    let mut backslashes = 0usize;
    for c in pack_name.chars() {
        if c == '\n' || c == '\r' || c == '\0' {
            continue;
        }
        if windows {
            if c == '\\' {
                backslashes += 1;
                quoted.push(c);
                continue;
            }
            if c == '"' {
                quoted.push_str(&"\\".repeat(backslashes + 1));
            }
            backslashes = 0;
            quoted.push(c);
            continue;
        }
        if matches!(c, '"' | '\\' | '$' | '`') {
            quoted.push('\\');
        }
        quoted.push(c);
    }
    if windows {
        quoted.push_str(&"\\".repeat(backslashes));
    }
    quoted.push('"');
    format!("{ARG_STEAM} {quoted}")
}

/// Steam's quoting of `Exe` and `StartDir`.
pub fn quoted(path: &str) -> String {
    format!("\"{path}\"")
}

/// The 32-bit app ID Steam derives for a shortcut: CRC-32 of the stored (quoted) `Exe` followed
/// by `AppName`, with the top bit set. Stored as a signed integer in the file.
pub fn app_id(stored_exe: &str, app_name: &str) -> i32 {
    let mut h = crc32fast::Hasher::new();
    h.update(stored_exe.as_bytes());
    h.update(app_name.as_bytes());
    (h.finalize() | 0x8000_0000) as i32
}

/// The ID used in the artwork file names in `config/grid`: the app ID, unsigned.
pub fn grid_id(app_id: i32) -> u32 {
    app_id as u32
}

/// The 64-bit ID `steam://rungameid/` takes for a shortcut.
pub fn game_id(app_id: i32) -> u64 {
    ((grid_id(app_id) as u64) << 32) | 0x0200_0000
}

/// An empty `shortcuts.vdf` tree, for an account that has none yet.
pub fn empty_root() -> Node {
    Node::new().with("shortcuts", Value::Map(Node::new()))
}

/// The `shortcuts` map of a root, created when missing.
fn shortcuts_mut(root: &mut Node) -> &mut Node {
    if root.get_node("shortcuts").is_none() {
        root.put("shortcuts", Value::Map(Node::new()));
    }
    root.get_node_mut("shortcuts")
        .expect("the shortcuts map was just ensured")
}

fn is_ours(shortcut: &Node, launch_options: &str, owner: &Owner) -> bool {
    shortcut
        .get_string("LaunchOptions")
        .is_some_and(|o| o.starts_with(ARG_STEAM) && o == launch_options)
        && owner.owns_exe(shortcut.get_string("Exe").as_deref())
}

fn position(shortcuts: &Node, launch_options: &str, owner: &Owner) -> Option<usize> {
    shortcuts.entries().iter().position(|e| match &e.value {
        Value::Map(s) => is_ours(s, launch_options, owner),
        _ => false,
    })
}

/// Adds the entry, or updates this launcher's existing entry with the same launch options. An
/// existing entry keeps its app ID (and so its artwork and play time) and every field the
/// launcher does not set. Returns the entry's app ID, as stored.
pub fn upsert(root: &mut Node, entry: &Entry, owner: &Owner) -> i32 {
    let shortcuts = shortcuts_mut(root);
    let exe = quoted(&entry.exe);
    if let Some(i) = position(shortcuts, &entry.launch_options, owner) {
        let Value::Map(existing) = &mut shortcuts.entries_mut()[i].value else {
            unreachable!("position only matches maps");
        };
        existing
            .put_str("AppName", &entry.app_name)
            .put_str("Exe", &exe)
            .put_str("StartDir", &quoted(&entry.start_dir))
            .put_str("icon", &entry.icon);
        let mut id = existing.get_int("appid", 0);
        if id == 0 {
            id = app_id(&exe, &entry.app_name);
            existing.put_int("appid", id);
        }
        return id;
    }
    let id = app_id(&exe, &entry.app_name);
    let shortcut = Node::new()
        .with_int("appid", id)
        .with_str("AppName", &entry.app_name)
        .with_str("Exe", &exe)
        .with_str("StartDir", &quoted(&entry.start_dir))
        .with_str("icon", &entry.icon)
        .with_str("ShortcutPath", "")
        .with_str("LaunchOptions", &entry.launch_options)
        .with_int("IsHidden", 0)
        .with_int("AllowDesktopConfig", 1)
        .with_int("AllowOverlay", 1)
        .with_int("OpenVR", 0)
        .with_int("Devkit", 0)
        .with_str("DevkitGameID", "")
        .with_int("DevkitOverrideAppID", 0)
        .with_int("LastPlayTime", 0)
        .with_str("FlatpakAppID", "")
        .with("tags", Value::Map(Node::new()));
    // Appended under a key no entry uses, then numbered: a file whose keys have gaps ("0", "2")
    // must not have an entry overwritten.
    shortcuts.put("mmcl-new", Value::Map(shortcut));
    renumber(shortcuts);
    id
}

/// Removes this launcher's entry with these launch options. Returns the removed entry's app ID,
/// or `None` when there was none.
pub fn remove(root: &mut Node, launch_options: &str, owner: &Owner) -> Option<i32> {
    let shortcuts = root.get_node_mut("shortcuts")?;
    let i = position(shortcuts, launch_options, owner)?;
    let removed = shortcuts.entries_mut().remove(i);
    renumber(shortcuts);
    match removed.value {
        Value::Map(s) => Some(s.get_int("appid", 0)),
        _ => Some(0),
    }
}

/// This launcher's entry with these launch options, if present.
pub fn find<'a>(root: &'a Node, launch_options: &str, owner: &Owner) -> Option<&'a Node> {
    let shortcuts = root.get_node("shortcuts").unwrap_or(root);
    shortcuts.entries().iter().find_map(|e| match &e.value {
        Value::Map(s) if is_ours(s, launch_options, owner) => Some(s),
        _ => None,
    })
}

/// Steam keys entries "0", "1", ... in order; keeps that true after an add or remove.
fn renumber(shortcuts: &mut Node) {
    for (i, entry) in shortcuts.entries_mut().iter_mut().enumerate() {
        entry.key = i.to_string().into_bytes();
    }
}

#[cfg(test)]
mod tests {
    //! Java `SteamShortcutsTest`, plus the side-by-side owner rule.
    use super::*;
    use crate::vdf;

    const APPIMAGE: &str = "/home/player/Applications/Mica-Minecraft-Launcher.AppImage";

    fn launcher() -> Entry {
        Entry {
            app_name: "Mica Minecraft Launcher".into(),
            exe: APPIMAGE.into(),
            start_dir: "/home/player".into(),
            icon: String::new(),
            launch_options: launcher_options(),
        }
    }

    fn pack(name: &str) -> Entry {
        Entry {
            app_name: name.into(),
            exe: APPIMAGE.into(),
            start_dir: "/home/player".into(),
            icon: String::new(),
            launch_options: pack_options(name, false),
        }
    }

    /// A user's own shortcut, which must never change.
    fn user_shortcut() -> Node {
        Node::new()
            .with_int("appid", -5)
            .with_str("AppName", "Other Game")
            .with_str("Exe", "\"/usr/bin/other\"")
            .with_str("LaunchOptions", "--fullscreen")
    }

    const ANY: Owner = Owner::AnyProgram;

    fn shortcuts(root: &Node) -> &Node {
        root.get_node("shortcuts").unwrap()
    }

    #[test]
    fn app_ids_match_steams_formula() {
        // Reference values from an independent CRC-32 (Python zlib) of quoted Exe + AppName.
        let id = app_id(&quoted(APPIMAGE), "Mica Minecraft Launcher");
        assert_eq!(id, -1_088_579_415);
        assert_eq!(grid_id(id), 3_206_387_881);
        assert_eq!(game_id(id), 13_771_331_087_219_294_208);
        let windows = app_id(
            "\"C:\\Program Files\\Mica Minecraft Launcher\\Mica Minecraft Launcher.exe\"",
            "Skyward Isles",
        );
        assert_eq!(grid_id(windows), 3_892_403_335);
        assert_eq!(game_id(windows), 16_717_745_026_699_886_592);
    }

    #[test]
    fn adds_an_entry_with_every_field_steam_writes() {
        let mut root = empty_root();
        let id = upsert(&mut root, &launcher(), &ANY);
        let entry = shortcuts(&root).get_node("0").unwrap();
        assert_eq!(entry.get_int("appid", 0), id);
        assert_eq!(entry.get_string("Exe"), Some(quoted(APPIMAGE)));
        assert_eq!(
            entry.get_string("StartDir").as_deref(),
            Some("\"/home/player\"")
        );
        assert_eq!(
            entry.get_string("LaunchOptions").as_deref(),
            Some("--steam")
        );
        assert_eq!(entry.get_int("AllowOverlay", 0), 1);
        assert!(entry.get_node("tags").is_some());
        assert_eq!(entry.entries().len(), 17);
    }

    #[test]
    fn updating_keeps_the_id_and_the_fields_steam_owns() {
        let mut root = empty_root();
        let id = upsert(&mut root, &pack("Skyward Isles"), &ANY);
        root.get_node_mut("shortcuts")
            .unwrap()
            .get_node_mut("0")
            .unwrap()
            .put_int("LastPlayTime", 1_700_000_000);
        let moved = Entry {
            exe: "/home/player/Moved.AppImage".into(),
            icon: "/icon.png".into(),
            ..pack("Skyward Isles")
        };
        let again = upsert(&mut root, &moved, &ANY);
        assert_eq!(id, again, "the entry keeps its ID, art and play time");
        assert_eq!(shortcuts(&root).entries().len(), 1);
        let entry = shortcuts(&root).get_node("0").unwrap();
        assert_eq!(
            entry.get_string("Exe").as_deref(),
            Some("\"/home/player/Moved.AppImage\"")
        );
        assert_eq!(entry.get_string("icon").as_deref(), Some("/icon.png"));
        assert_eq!(entry.get_int("LastPlayTime", 0), 1_700_000_000);
    }

    #[test]
    fn the_users_own_shortcuts_are_left_alone() {
        let mut root = empty_root();
        root.get_node_mut("shortcuts")
            .unwrap()
            .put("0", Value::Map(user_shortcut()));
        let before = vdf::write(&root).unwrap();
        upsert(&mut root, &launcher(), &ANY);
        remove(&mut root, &launcher_options(), &ANY);
        assert_eq!(vdf::write(&root).unwrap(), before);
        assert_eq!(
            remove(&mut root, "--fullscreen", &ANY),
            None,
            "only --steam entries are ours"
        );
    }

    #[test]
    fn a_gap_in_the_numbering_never_costs_an_entry() {
        let mut root = empty_root();
        root.get_node_mut("shortcuts")
            .unwrap()
            .put("0", Value::Map(user_shortcut()))
            .put("2", Value::Map(user_shortcut().with_str("AppName", "Two")));
        upsert(&mut root, &launcher(), &ANY);
        let s = shortcuts(&root);
        assert_eq!(s.entries().len(), 3);
        let name = |k: &str| s.get_node(k).unwrap().get_string("AppName").unwrap();
        assert_eq!(name("0"), "Other Game");
        assert_eq!(name("1"), "Two");
        assert_eq!(name("2"), "Mica Minecraft Launcher");
    }

    #[test]
    fn removing_renumbers_the_rest() {
        let mut root = empty_root();
        let alto = upsert(&mut root, &pack("Alto"), &ANY);
        upsert(&mut root, &pack("Skyward Isles"), &ANY);
        assert_eq!(
            remove(&mut root, &pack_options("Alto", false), &ANY),
            Some(alto)
        );
        let s = shortcuts(&root);
        assert_eq!(s.entries().len(), 1);
        assert_eq!(
            s.get_node("0").unwrap().get_string("AppName").as_deref(),
            Some("Skyward Isles")
        );
        assert!(find(&root, &pack_options("Alto", false), &ANY).is_none());
    }

    #[test]
    fn pack_names_are_quoted_for_their_platform() {
        assert_eq!(
            pack_options("Skyward Isles", false),
            "--steam \"Skyward Isles\""
        );
        assert_eq!(
            pack_options("A \"B\" $HOME `x` \\", false),
            "--steam \"A \\\"B\\\" \\$HOME \\`x\\` \\\\\"",
            "shell"
        );
        assert_eq!(
            pack_options("A \"B\" $HOME", true),
            "--steam \"A \\\"B\\\" $HOME\"",
            "Windows command line"
        );
        assert_eq!(
            pack_options("A\nB", false),
            "--steam \"AB\"",
            "line breaks dropped"
        );
    }

    /// Splits a command line by the Windows (`CommandLineToArgvW`) rules.
    fn windows_argv(line: &str) -> Vec<String> {
        let chars: Vec<char> = line.chars().collect();
        let (mut out, mut cur) = (Vec::new(), String::new());
        let (mut in_quotes, mut any, mut i) = (false, false, 0);
        while i < chars.len() {
            let c = chars[i];
            if c == '\\' {
                let mut n = 0;
                while i < chars.len() && chars[i] == '\\' {
                    n += 1;
                    i += 1;
                }
                if i < chars.len() && chars[i] == '"' {
                    cur.push_str(&"\\".repeat(n / 2));
                    if n % 2 == 1 {
                        cur.push('"');
                        i += 1;
                    }
                } else {
                    cur.push_str(&"\\".repeat(n));
                }
                any = true;
                continue;
            }
            if c == '"' {
                in_quotes = !in_quotes;
                any = true;
                i += 1;
                continue;
            }
            if c == ' ' && !in_quotes {
                if any {
                    out.push(std::mem::take(&mut cur));
                    any = false;
                }
                i += 1;
                continue;
            }
            cur.push(c);
            any = true;
            i += 1;
        }
        if any {
            out.push(cur);
        }
        out
    }

    #[test]
    fn windows_options_round_trip_backslashes_and_quotes() {
        for name in [
            "Alto",
            "a\\\"b",
            "a\\",
            "a\\\\",
            "x\" --mcp \"",
            "C:\\Packs\\",
            "q\"\\\"",
            "Skyward Isles",
        ] {
            let options = pack_options(name, true);
            assert_eq!(
                windows_argv(&options),
                ["--steam", name],
                "for {name}: {options}"
            );
        }
    }

    // ---- side by side with the Java launcher -------------------------------------------

    const JAVA_EXE: &str = r"C:\Program Files\Mica Minecraft Launcher\Mica Minecraft Launcher.exe";
    const RUST_EXE: &str =
        r"C:\Program Files\Mica Minecraft Launcher (Rust)\Mica Minecraft Launcher.exe";

    fn rust_owner() -> Owner {
        Owner::Program {
            exe: RUST_EXE.into(),
            ignore_case: true,
        }
    }

    fn java_entry(name: &str) -> Node {
        Node::new()
            .with_int("appid", app_id(&quoted(JAVA_EXE), name))
            .with_str("AppName", name)
            .with_str("Exe", &quoted(JAVA_EXE))
            .with_str("LaunchOptions", &pack_options(name, true))
    }

    #[test]
    fn the_rust_build_never_touches_the_java_launchers_entries() {
        let mut root = empty_root();
        root.get_node_mut("shortcuts")
            .unwrap()
            .put("0", Value::Map(java_entry("Alto")));
        let before = vdf::write(&root).unwrap();
        let options = pack_options("Alto", true);
        assert!(find(&root, &options, &rust_owner()).is_none());
        assert_eq!(remove(&mut root, &options, &rust_owner()), None);
        assert_eq!(vdf::write(&root).unwrap(), before);

        // Adding its own entry for the same pack adds a second one beside Java's.
        let entry = Entry {
            app_name: "Alto".into(),
            exe: RUST_EXE.into(),
            start_dir: r"C:\Program Files\Mica Minecraft Launcher (Rust)".into(),
            icon: String::new(),
            launch_options: options.clone(),
        };
        let id = upsert(&mut root, &entry, &rust_owner());
        let s = shortcuts(&root);
        assert_eq!(s.entries().len(), 2);
        assert_eq!(s.get_node("0").unwrap(), &java_entry("Alto"));
        assert_ne!(id, s.get_node("0").unwrap().get_int("appid", 0));
        // Its own entry is found with a differently-cased, slash-separated stored path.
        root.get_node_mut("shortcuts")
            .unwrap()
            .get_node_mut("1")
            .unwrap()
            .put_str("Exe", &quoted(&RUST_EXE.to_uppercase().replace('\\', "/")));
        assert!(find(&root, &options, &rust_owner()).is_some());
        assert_eq!(remove(&mut root, &options, &rust_owner()), Some(id));
        assert_eq!(vdf::write(&root).unwrap(), before);
    }

    #[test]
    fn the_java_identity_keeps_javas_rule() {
        assert_eq!(
            Owner::for_identity(mmcl_core::IdentityKind::Java, Path::new(RUST_EXE)),
            Owner::AnyProgram
        );
        assert!(matches!(
            Owner::for_identity(mmcl_core::IdentityKind::RustSideBySide, Path::new(RUST_EXE)),
            Owner::Program { .. }
        ));
    }
}
