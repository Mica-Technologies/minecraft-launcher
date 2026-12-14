// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Catches a Windows "delete at next reboot" that would wipe the launcher's own executable, while
//! the launcher can still say so (Java `system.PendingRebootDeleteGuard`, packaging-ci §9).
//!
//! An upgrade while the launcher runs can leave a path-keyed delete in
//! `PendingFileRenameOperations` for a file the new version has since written at the same path;
//! the next boot then deletes the new file and the launcher is gone without a word. This module
//! reads the pending operations, replays them in order and reports the install files that would
//! be gone afterwards. The parsing and replay are pure and compare paths as strings, so they
//! behave (and are tested) the same on every OS; only reading the registry and running the
//! elevated fix are Windows code ([`crate::win::pending_reboot`]).
//!
//! The at-risk set is the running executable alone (§9.3): the Rust install is that exe and
//! `LICENSE.txt`, neither name carries a version, so no upgrade leaves an obsolete file whose
//! deletion is intended, and only the exe's loss stops the launcher. A queued move onto the exe
//! path makes it present again, so a replacement queued for the boot is not flagged.
//!
//! Functions here return plain errors; the caller logs them.

use std::collections::HashMap;
use std::path::{Path, PathBuf};

/// Registry key (under `HKEY_LOCAL_MACHINE`) holding the pending operations.
pub const SESSION_MANAGER_KEY: &str = r"SYSTEM\CurrentControlSet\Control\Session Manager";

/// The values Windows reads at boot, in the order it processes them.
pub const PENDING_VALUES: [&str; 2] = [
    "PendingFileRenameOperations",
    "PendingFileRenameOperations2",
];

/// Prefix Windows puts on NT object paths in these values.
const NT_PREFIX: &str = r"\??\";

/// One queued boot-time operation: a delete when `target` is empty, otherwise a move of `source`
/// onto `target`. Both have their markers and NT prefix removed.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PendingOperation {
    /// The file the operation acts on.
    pub source: String,
    /// The destination, empty for a delete.
    pub target: String,
}

impl PendingOperation {
    /// An operation from its parts.
    pub fn new(source: impl Into<String>, target: impl Into<String>) -> Self {
        PendingOperation {
            source: source.into(),
            target: target.into(),
        }
    }

    /// Whether this is a delete (empty target).
    pub fn is_delete(&self) -> bool {
        self.target.is_empty()
    }
}

/// Splits a raw `REG_MULTI_SZ` string into its entries. Unlike the usual decoders this keeps
/// empty entries, which is what a delete's target is; dropping them would pair every later
/// source with the wrong target. Trailing terminators are trimmed, then an odd count gets its
/// missing final empty target back. Always returns an even number of entries.
pub fn decode_multi_string(raw: &str) -> Vec<String> {
    let trimmed = raw.trim_end_matches('\0');
    if trimmed.is_empty() {
        return Vec::new();
    }
    let mut entries: Vec<String> = trimmed.split('\0').map(str::to_string).collect();
    if !entries.len().is_multiple_of(2) {
        entries.push(String::new());
    }
    entries
}

/// Pairs decoded entries into operations, in order, stripping the markers and the NT prefix.
/// A pair with an empty source is skipped.
pub fn parse(entries: &[String]) -> Vec<PendingOperation> {
    entries
        .as_chunks::<2>()
        .0
        .iter()
        .filter_map(|[from, to]| {
            let source = strip_prefix(from);
            (!source.is_empty()).then(|| PendingOperation::new(source, strip_prefix(to)))
        })
        .collect()
}

/// Strips the markers in front of a path, `!` (replace existing) and, on current Windows 11
/// builds, a `*N` flag such as `*1\??\C:\...`, then the NT prefix. Missing the `*N` form would
/// make every entry look like it is outside the install.
pub fn strip_prefix(path: &str) -> &str {
    let mut rest = path;
    loop {
        if let Some(r) = rest.strip_prefix('!') {
            rest = r;
            continue;
        }
        if let Some(r) = rest.strip_prefix('*') {
            let digits = r.len() - r.trim_start_matches(|c: char| c.is_ascii_digit()).len();
            if digits > 0 {
                rest = &r[digits..];
                continue;
            }
        }
        break;
    }
    rest.strip_prefix(NT_PREFIX).unwrap_or(rest)
}

/// The comparison form of a path: lower case, `/` as `\`, no trailing `\`.
fn key(path: &str) -> String {
    let normalized = path.replace('/', "\\").to_lowercase();
    match normalized.strip_suffix('\\') {
        Some(s) => s.to_string(),
        None => normalized,
    }
}

/// Whether `path` lies strictly under `root` (both in [`key`] form).
fn is_under(path: &str, root: &str) -> bool {
    path.len() > root.len() + 1 && path.starts_with(root) && path[root.len()..].starts_with('\\')
}

/// Replays `operations` in order and returns the files under `install_dir` that exist now
/// (`exists`), are needed (`needed`) and would not exist afterwards, in the order first
/// touched. A source is absent afterwards, a move's target present; the last operation on a
/// path wins, so a delete followed by a move onto the same path is a replacement, not a loss.
/// Paths are compared as strings ignoring case and slash direction; the returned paths are the
/// ones the operations named.
pub fn threatened_files(
    operations: &[PendingOperation],
    install_dir: &str,
    exists: impl Fn(&str) -> bool,
    needed: impl Fn(&str) -> bool,
) -> Vec<String> {
    let root = key(install_dir);
    // (original path, present afterwards), in first-touched order.
    let mut touched: Vec<(String, bool)> = Vec::new();
    let mut index: HashMap<String, usize> = HashMap::new();
    let mut mark = |path: &str, present: bool| {
        let k = key(path);
        if !is_under(&k, &root) {
            return;
        }
        match index.get(&k) {
            Some(&i) => touched[i].1 = present,
            None => {
                index.insert(k, touched.len());
                touched.push((path.to_string(), present));
            }
        }
    };
    for op in operations {
        mark(&op.source, false);
        if !op.is_delete() {
            mark(&op.target, true);
        }
    }
    touched
        .into_iter()
        .filter(|(path, present)| !present && exists(path) && needed(path))
        .map(|(path, _)| path)
        .collect()
}

/// The installed launcher executable the guard protects: the running exe unless it is a cargo
/// build output (§9.1). `None` off Windows, where there is nothing to check.
pub fn install_exe() -> Option<PathBuf> {
    if !cfg!(windows) {
        return None;
    }
    mmcl_core::install::launcher_executable()
}

/// `exe` as the registry writes paths: without a `\\?\` verbatim prefix.
fn plain_path(exe: &Path) -> String {
    let s = exe.to_string_lossy();
    s.strip_prefix(r"\\?\").unwrap_or(&*s).to_string()
}

/// Reads the pending operations and returns the at-risk files they would delete: `exe` (the
/// running launcher executable) when it would be gone after the next boot. Empty when nothing
/// is at risk, and always empty off Windows.
pub fn find_threatened(exe: &Path) -> Result<Vec<String>, String> {
    let mut operations = Vec::new();
    for name in PENDING_VALUES {
        if let Some(raw) = read_raw_multi_string(name)? {
            operations.extend(parse(&decode_multi_string(&raw)));
        }
    }
    if operations.is_empty() {
        return Ok(Vec::new());
    }
    Ok(threatened_exe(&operations, &plain_path(exe), |p| {
        Path::new(p).is_file()
    }))
}

/// The shipped at-risk rule (§9.3) over parsed operations: `exe` (a plain path string) when it
/// exists now and would be gone after the replay, else nothing. The install folder is `exe`'s
/// folder, split off as a string so this behaves the same on every OS.
pub fn threatened_exe(
    operations: &[PendingOperation],
    exe: &str,
    exists: impl Fn(&str) -> bool,
) -> Vec<String> {
    let Some(split) = exe.rfind(['\\', '/']) else {
        return Vec::new();
    };
    let dir = &exe[..split];
    let exe_key = key(exe);
    threatened_files(operations, dir, exists, |p| key(p) == exe_key)
}

#[cfg(windows)]
fn read_raw_multi_string(value: &str) -> Result<Option<String>, String> {
    crate::win::pending_reboot::read_raw_multi_string(value)
}

#[cfg(not(windows))]
fn read_raw_multi_string(_value: &str) -> Result<Option<String>, String> {
    Ok(None)
}

/// Removes exactly the delete entries whose source is in `paths`, through an elevated
/// PowerShell that backs up the original values first. Returns the elevated script's exit code
/// (1223 when the UAC prompt was refused). Blocks for up to five minutes; call it off the GUI
/// thread. Always an error off Windows.
#[cfg(windows)]
pub fn remove_pending_deletes(paths: &[String]) -> Result<i32, String> {
    crate::win::pending_reboot::run_elevated_removal(&removal_script(paths)?)
}

/// Off Windows there is nothing to remove: always an error.
#[cfg(not(windows))]
pub fn remove_pending_deletes(_paths: &[String]) -> Result<i32, String> {
    Err("not supported on this OS".to_string())
}

/// The elevated script (Java's, verbatim apart from the prefix pattern). The list of `paths`
/// travels inside it (gzip, then base64), so the elevated side reads nothing from a folder the
/// user can write to. It reads each value as .NET does (empty entries kept), appends a backup
/// of the original to a file in Windows' own temp folder first, drops delete pairs whose source
/// (markers and NT prefix removed, as [`strip_prefix`] does) is listed, and writes the value
/// back, or removes it when nothing is left.
pub fn removal_script(paths: &[String]) -> Result<String, String> {
    use base64::Engine as _;
    use std::io::Write as _;
    const TEMPLATE: &str = r#"$ErrorActionPreference = 'Stop'
$zipped = New-Object System.IO.MemoryStream(,[Convert]::FromBase64String('@LIST@'))
$gz = New-Object System.IO.Compression.GZipStream($zipped, [System.IO.Compression.CompressionMode]::Decompress)
$reader = New-Object System.IO.StreamReader($gz, [System.Text.Encoding]::UTF8)
$targets = @($reader.ReadToEnd() -split "\n" | Where-Object { $_ -ne '' } | ForEach-Object { $_.ToLowerInvariant() })
$reader.Close()
$key = [Microsoft.Win32.Registry]::LocalMachine.OpenSubKey('@KEY@', $true)
$backup = Join-Path $env:SystemRoot ('Temp\mmcl-pending-deletes-backup-' + (Get-Date -Format 'yyyyMMddHHmmss') + '.txt')
foreach ($name in @(@VALUES@)) {
  $v = $key.GetValue($name, $null, 'DoNotExpandEnvironmentNames')
  if ($null -eq $v) { continue }
  Add-Content -LiteralPath $backup -Encoding UTF8 -Value (@("[$name]") + $v)
  $out = New-Object System.Collections.Generic.List[string]
  for ($i = 0; $i -lt $v.Count; $i += 2) {
    $src = $v[$i]
    $dst = if ($i + 1 -lt $v.Count) { $v[$i + 1] } else { '' }
    $plain = $src -replace '^(?:\*\d+|!)*(?:\\\?\?\\)?', ''
    if ($dst -eq '' -and $targets -contains $plain.ToLowerInvariant()) { continue }
    $out.Add($src); $out.Add($dst)
  }
  if ($out.Count -eq 0) { $key.DeleteValue($name) }
  else { $key.SetValue($name, [string[]]$out, [Microsoft.Win32.RegistryValueKind]::MultiString) }
}
$key.Close()
exit 0
"#;
    let values = PENDING_VALUES
        .iter()
        .map(|v| format!("'{v}'"))
        .collect::<Vec<_>>()
        .join(",");
    let mut gz = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
    gz.write_all(paths.join("\n").as_bytes())
        .map_err(|e| e.to_string())?;
    let zipped = gz.finish().map_err(|e| e.to_string())?;
    let list = base64::engine::general_purpose::STANDARD.encode(zipped);
    Ok(TEMPLATE
        .replace("@LIST@", &list)
        .replace("@KEY@", SESSION_MANAGER_KEY)
        .replace("@VALUES@", &values))
}

#[cfg(test)]
mod tests {
    use super::*;

    const INSTALL: &str = r"C:\Program Files\Mica Minecraft Launcher (Rust)";

    #[test]
    fn the_removal_script_carries_its_list_and_backs_up_under_windows() {
        use base64::Engine as _;
        use std::io::Read as _;
        let paths = strings(&[r"C:\Program Files\M\a.exe", r"C:\Users\O'Neil\b.dll"]);
        let script = removal_script(&paths).unwrap();
        assert!(!script.contains("ListFile") && !script.contains("param("));
        assert!(script.contains(r"Join-Path $env:SystemRoot ('Temp\mmcl-pending-deletes-backup-"));
        let start = script.find("FromBase64String('").unwrap() + "FromBase64String('".len();
        let end = start + script[start..].find('\'').unwrap();
        let zipped = base64::engine::general_purpose::STANDARD
            .decode(&script[start..end])
            .unwrap();
        let mut text = String::new();
        flate2::read::GzDecoder::new(&zipped[..])
            .read_to_string(&mut text)
            .unwrap();
        assert_eq!(text, paths.join("\n"));
    }

    fn exe() -> String {
        format!(r"{INSTALL}\Mica Minecraft Launcher (Rust).exe")
    }

    fn license() -> String {
        format!(r"{INSTALL}\LICENSE.txt")
    }

    fn op(source: &str, target: &str) -> PendingOperation {
        PendingOperation::new(source, target)
    }

    /// The shipped rule (§9.3) for the test exe, with every file existing.
    fn lost(ops: &[PendingOperation]) -> Vec<String> {
        threatened_exe(ops, &exe(), |_| true)
    }

    fn strings(v: &[&str]) -> Vec<String> {
        v.iter().map(|s| s.to_string()).collect()
    }

    #[test]
    fn decode_keeps_empty_delete_targets_so_pairs_stay_aligned() {
        // Two deletes then a move, as Windows stores them: each entry NUL-terminated, the list
        // ending in an extra NUL.
        let raw = "\\??\\C:\\a\0\0\\??\\C:\\b\0\0\\??\\C:\\c\0!\\??\\C:\\d\0\0";
        assert_eq!(
            decode_multi_string(raw),
            strings(&[r"\??\C:\a", "", r"\??\C:\b", "", r"\??\C:\c", r"!\??\C:\d"])
        );
    }

    #[test]
    fn decode_restores_a_trailing_delete_target() {
        assert_eq!(
            decode_multi_string("\\??\\C:\\a\0\0\0"),
            strings(&[r"\??\C:\a", ""])
        );
    }

    #[test]
    fn decode_of_empty_value_is_empty() {
        assert!(decode_multi_string("\0\0").is_empty());
        assert!(decode_multi_string("").is_empty());
    }

    #[test]
    fn parse_strips_nt_prefix_and_replace_marker() {
        let ops = parse(&strings(&[r"\??\C:\a", "", r"\??\C:\c", r"!\??\C:\d"]));
        assert_eq!(ops, vec![op(r"C:\a", ""), op(r"C:\c", r"C:\d")]);
        assert!(ops[0].is_delete());
        assert!(!ops[1].is_delete());
    }

    #[test]
    fn parse_skips_pairs_with_an_empty_source() {
        let ops = parse(&strings(&["", "", r"\??\C:\a", ""]));
        assert_eq!(ops, vec![op(r"C:\a", "")]);
    }

    #[test]
    fn parse_strips_the_windows11_flag_prefix() {
        // Seen on Windows 11 26100: entries carry a "*1" or "*2" flag in front of the NT prefix.
        assert_eq!(
            strip_prefix(r"*1\??\C:\Program Files\x"),
            r"C:\Program Files\x"
        );
        assert_eq!(
            strip_prefix(r"*2\??\C:\Program Files\Microsoft OneDrive\Update\OneDriveSetup.exe"),
            r"C:\Program Files\Microsoft OneDrive\Update\OneDriveSetup.exe"
        );
        assert_eq!(strip_prefix(r"!*1\??\C:\y"), r"C:\y");
        assert_eq!(strip_prefix(r"C:\z"), r"C:\z");
        // A lone "*" is not a flag.
        assert_eq!(strip_prefix(r"*\??\C:\w"), r"*\??\C:\w");
    }

    #[test]
    fn the_in_use_upgrade_flags_the_exe_but_not_the_licence_or_msi_temp_files() {
        // The incident's shape, for the Rust install: the old product's removal queued deletes
        // of its in-use files, plus a rollback file outside the install.
        let ops = vec![
            op(&exe(), ""),
            op(&license(), ""),
            op(&exe(), ""),
            op(r"C:\Config.Msi\84b6586.rbf", ""),
        ];
        assert_eq!(lost(&ops), vec![exe()]);
        // An exe that is already gone is not reported.
        assert!(threatened_exe(&ops, &exe(), |_| false).is_empty());
    }

    #[test]
    fn delete_followed_by_move_onto_the_same_path_is_a_replacement() {
        let ops = vec![op(&exe(), ""), op(r"C:\Config.Msi\new.tmp", &exe())];
        assert!(threatened_files(&ops, INSTALL, |_| true, |_| true).is_empty());
    }

    #[test]
    fn a_queued_move_onto_the_exe_counts_as_present() {
        // A replacement queued for the boot (the rule, not a claim about any one installer):
        // a delete elsewhere, a delete of the exe, then a move of a new file onto the exe path
        // with the replace-existing marker. The exe is present afterwards: not reported.
        let raw = format!(
            "*1\\??\\C:\\Config.Msi\\3f1a2.rbf\0\0*1\\??\\{exe}\0\0*1\\??\\{INSTALL}\\~mmcl1.tmp\0!*1\\??\\{exe}\0\0",
            exe = exe()
        );
        let ops = parse(&decode_multi_string(&raw));
        assert_eq!(ops.len(), 3);
        assert!(lost(&ops).is_empty());
    }

    #[test]
    fn moving_the_exe_away_is_a_loss() {
        let ops = vec![op(&exe(), r"C:\Config.Msi\old.rbf")];
        assert_eq!(lost(&ops), vec![exe()]);
    }

    #[test]
    fn the_exe_path_may_use_forward_slashes_and_a_bare_name_checks_nothing() {
        let ops = vec![op(&exe(), "")];
        assert_eq!(
            threatened_exe(&ops, &exe().replace('\\', "/"), |_| true).len(),
            1
        );
        assert!(threatened_exe(&ops, "launcher.exe", |_| true).is_empty());
    }

    #[test]
    fn comparison_ignores_case_and_slashes() {
        let ops = vec![op(
            "c:/program files/mica minecraft launcher (rust)/MICA minecraft launcher (rust).EXE",
            "",
        )];
        assert_eq!(lost(&ops).len(), 1);
        // A trailing separator on the install folder changes nothing.
        let dir = format!("{INSTALL}\\");
        assert_eq!(threatened_files(&ops, &dir, |_| true, |_| true).len(), 1);
    }

    #[test]
    fn files_that_no_longer_exist_or_sit_outside_the_install_are_ignored() {
        let ops = vec![
            op(&exe(), ""),
            op(
                r"C:\Program Files\Mica Minecraft Launcher (Rust) Other\x.exe",
                "",
            ),
            op(r"C:\Windows\Temp\y", ""),
            op(INSTALL, ""),
        ];
        assert!(threatened_files(&ops, INSTALL, |_| false, |_| true).is_empty());
        assert!(threatened_files(&ops[1..], INSTALL, |_| true, |_| true).is_empty());
    }

    #[test]
    fn the_first_touched_order_is_kept() {
        let a = format!(r"{INSTALL}\a");
        let b = format!(r"{INSTALL}\b");
        let ops = vec![op(&b, ""), op(&a, ""), op(&b, "")];
        assert_eq!(
            threatened_files(&ops, INSTALL, |_| true, |_| true),
            vec![b, a]
        );
    }

    #[test]
    fn only_the_running_exe_is_at_risk() {
        let ops = vec![op(&license(), ""), op(&format!(r"{INSTALL}\other.dll"), "")];
        assert!(lost(&ops).is_empty());
        assert_eq!(threatened_files(&ops, INSTALL, |_| true, |_| true).len(), 2);
    }

    #[test]
    fn verbatim_prefix_is_dropped_from_the_exe_path() {
        let p = PathBuf::from(format!(r"\\?\{}", exe()));
        assert_eq!(plain_path(&p), exe());
    }

    #[test]
    fn removal_script_targets_session_manager_and_both_values() {
        let script = removal_script(&[]).unwrap();
        assert!(
            script
                .contains(r"OpenSubKey('SYSTEM\CurrentControlSet\Control\Session Manager', $true)")
        );
        assert!(script.contains("@('PendingFileRenameOperations','PendingFileRenameOperations2')"));
        assert!(
            script.contains("$dst -eq ''"),
            "only delete entries may be dropped"
        );
        assert!(
            script.contains("mmcl-pending-deletes-backup-"),
            "the original is backed up first"
        );
        // The prefix pattern is PowerShell's form of strip_prefix.
        assert!(script.contains(r"'^(?:\*\d+|!)*(?:\\\?\?\\)?'"));
        assert!(!script.contains("@KEY@"));
        assert!(!script.contains("@VALUES@"));
        assert!(!script.contains("@LIST@"));
    }

    #[test]
    fn nothing_is_checked_off_windows() {
        if !cfg!(windows) {
            assert!(install_exe().is_none());
            assert_eq!(find_threatened(Path::new("/x/y")), Ok(Vec::new()));
            assert!(remove_pending_deletes(&[]).is_err());
        }
    }
}
