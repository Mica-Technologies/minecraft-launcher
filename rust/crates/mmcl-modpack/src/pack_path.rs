// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Which paths, relative to a pack's root folder, a pack may place files at (Java
//! `PackPathPolicy`; the two must agree).
//!
//! The pack root holds two kinds of content: what the pack supplies (mods, configs,
//! `options.txt`, resource packs) and what the launcher keeps for itself. The launcher's own
//! files are the dot-named sidecars (`.verify_state.json`, `.audit_log`, `.installed_version`,
//! `.backups` and the rest) and the folders it fills from Mojang and the mod loader (`bin`,
//! `libraries`, `runtime`, `assets`, `versions`, `natives`). A pack never writes those: the
//! sidecars steer verification and scan decisions, and the managed folders are trusted as
//! launcher-verified.
//!
//! The rule looks at the **first** segment of a pack-relative path, compared without regard to
//! ASCII case and with trailing dots and spaces removed, because Windows treats
//! `.Verify_State.json.` and `BIN ` as the plain names.

/// Top-level folders the launcher fills itself.
pub const MANAGED_TOP_LEVEL_FOLDERS: [&str; 6] = [
    "bin",
    "libraries",
    "runtime",
    "assets",
    "versions",
    "natives",
];

/// Whether a pack-supplied path (either separator), relative to the pack root, is one the pack
/// may write. `false` for a blank path, one with a NUL or a `:`, a rooted path, one whose first
/// segment is `..`, and one whose first segment is launcher-owned.
pub fn is_pack_writable(relative_path: &str) -> bool {
    if relative_path.trim().is_empty() || relative_path.contains(['\0', ':']) {
        return false;
    }
    let normalized = relative_path.replace('\\', "/");
    if normalized.starts_with('/') {
        return false;
    }
    match normalized.split('/').find(|s| !s.is_empty() && *s != ".") {
        None | Some("..") => false,
        Some(first) => !is_launcher_owned_name(first),
    }
}

/// Whether a top-level name in the pack root belongs to the launcher: dot-names and the
/// managed folders (and a name that is nothing but dots and spaces).
pub fn is_launcher_owned_name(name: &str) -> bool {
    let key = name.trim_end_matches(['.', ' ']).to_ascii_lowercase();
    key.is_empty() || key.starts_with('.') || MANAGED_TOP_LEVEL_FOLDERS.contains(&key.as_str())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pack_content_is_writable() {
        for p in [
            "mods/a.jar",
            "config/x.cfg",
            "options.txt",
            "./options.txt",
            "config\\sub\\y.cfg",
            "servers.dat",
            "saves/World/level.dat",
            "config/.hidden",
            "mods/bin/x.jar",
            "binary/x",
            "libs/x.jar",
        ] {
            assert!(is_pack_writable(p), "{p}");
        }
    }

    #[test]
    fn launcher_files_and_folders_are_not() {
        for p in [
            "",
            "   ",
            ".verify_state.json",
            ".VERIFY_STATE.JSON",
            ".verify_state.json.",
            ".verify_state.json .",
            ".audit_log",
            ".installed_version",
            ".backups/x.zip",
            "./.verify_state.json",
            "bin/minecraft.jar",
            "BIN/minecraft.jar.verified",
            "bin ./minecraft.jar",
            "bin\\natives\\x.dll",
            "libraries/com/x/1/x-1.jar",
            "runtime/java",
            "assets/indexes/24.json",
            "versions/x.json",
            "natives/x.dll",
            "/etc/passwd",
            "\\x",
            "C:/x",
            "c:x",
            "mods/a:b.jar",
            "mods/a\0.jar",
            "../x",
            "./../x",
            "...",
            ". /x",
        ] {
            assert!(!is_pack_writable(p), "{p:?}");
        }
    }

    #[test]
    fn owned_names() {
        assert!(is_launcher_owned_name(".image_cache"));
        assert!(is_launcher_owned_name("Libraries"));
        assert!(is_launcher_owned_name("natives. "));
        assert!(!is_launcher_owned_name("mods"));
        assert!(!is_launcher_owned_name("config"));
    }
}
