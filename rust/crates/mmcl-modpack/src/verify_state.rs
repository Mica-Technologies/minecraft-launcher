// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! A pack's verify and scan record (Java `VerifyState`) and the verify-mode and scan-frequency
//! decisions built on it.
//!
//! The record lives under the launcher's metadata folder, in
//! `verify_state/<sha256 of the pack folder path>.json`: not in the pack folder, which the game
//! and the pack can write to. (Before 2026.12 it was `<packRoot>/.verify_state.json`; such a
//! file is ignored, so each pack is verified and scanned once more.)

use std::fs;
use std::path::{Component, Path, PathBuf};

use mmcl_i18n::tf;
use serde::{Deserialize, Serialize};

use crate::context::VerifyMode;
pub use mmcl_config::ScanFrequency;

/// The old in-pack record's file name. It is no longer read or written; imports still refuse
/// an archive-supplied copy.
pub const VERIFY_STATE_FILE: &str = ".verify_state.json";
/// The folder under the launcher's metadata folder that holds every pack's record.
pub const VERIFY_STATE_FOLDER: &str = "verify_state";
/// The most files counted in a `mods/` listing; past this the digest marks it changed.
pub const MAX_LISTED_MOD_FILES: usize = 20_000;
/// A full verify stays good for 24 hours.
pub const DEFAULT_TTL_MS: i64 = 24 * 60 * 60 * 1000;

/// The last successful full verify and the last scan of a pack.
///
/// Serialised like Gson: compact, null strings omitted, zero numbers written.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(default)]
pub struct VerifyState {
    #[serde(
        rename = "manifestSha256",
        skip_serializing_if = "Option::is_none",
        deserialize_with = "mmcl_manifest::lenient::string"
    )]
    pub manifest_sha256: Option<String>,
    #[serde(rename = "verifiedAt", deserialize_with = "lenient_i64")]
    pub verified_at: i64,
    #[serde(
        rename = "launcherVersion",
        skip_serializing_if = "Option::is_none",
        deserialize_with = "mmcl_manifest::lenient::string"
    )]
    pub launcher_version: Option<String>,
    #[serde(rename = "lastScannedAt", deserialize_with = "lenient_i64")]
    pub last_scanned_at: i64,
    #[serde(
        rename = "lastScannedManifestSha256",
        skip_serializing_if = "Option::is_none",
        deserialize_with = "mmcl_manifest::lenient::string"
    )]
    pub last_scanned_manifest_sha256: Option<String>,
    /// [`mods_listing_digest`] of the `mods/` folder when it was last scanned.
    #[serde(
        rename = "lastScannedModsDigest",
        skip_serializing_if = "Option::is_none",
        deserialize_with = "mmcl_manifest::lenient::string"
    )]
    pub last_scanned_mods_digest: Option<String>,
}

/// The record's path for the pack in `pack_root`: under `metadata_dir`, named by the SHA-256
/// of the pack folder's lowercased absolute normalized path, so two packs never share a record
/// and neither the game nor the pack can mark the pack as already verified or scanned.
pub fn record_path(metadata_dir: &Path, pack_root: &Path) -> PathBuf {
    let abs = std::path::absolute(pack_root).unwrap_or_else(|_| pack_root.to_path_buf());
    let mut normal = PathBuf::new();
    for c in abs.components() {
        match c {
            Component::CurDir => {}
            Component::ParentDir => {
                normal.pop();
            }
            other => normal.push(other.as_os_str()),
        }
    }
    let key = compute_manifest_sha256(&normal.to_string_lossy().to_lowercase());
    metadata_dir
        .join(VERIFY_STATE_FOLDER)
        .join(format!("{key}.json"))
}

/// A digest of what is in a pack's `mods/` folder: every file's relative path (forward
/// slashes), size and modified time, sorted. A jar added, removed or replaced without a
/// manifest change changes it, so the scan runs again. Links are listed, never followed. A
/// missing `mods/` folder (or a plain file in its place) has a fixed digest; `None` when the
/// folder cannot be read, is itself a link (its contents are not followed, so a change there
/// could not be seen), or holds
/// more than [`MAX_LISTED_MOD_FILES`] files (treated as changed).
pub fn mods_listing_digest(pack_root: &Path) -> Option<String> {
    let mods = pack_root.join("mods");
    match fs::symlink_metadata(&mods) {
        Ok(m) if m.is_dir() => {}
        Ok(m) if m.is_file() => return Some(compute_manifest_sha256("no-mods-folder")),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            return Some(compute_manifest_sha256("no-mods-folder"));
        }
        // A link (or junction) to a folder, or an unreadable entry: treat as changed.
        _ => return None,
    }
    let mut lines = Vec::new();
    let mut stack = vec![mods.clone()];
    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir).ok()? {
            let entry = entry.ok()?;
            let path = entry.path();
            let meta = fs::symlink_metadata(&path).ok()?;
            if meta.is_dir() {
                stack.push(path);
                continue;
            }
            if lines.len() >= MAX_LISTED_MOD_FILES {
                return None;
            }
            let rel = path
                .strip_prefix(&mods)
                .ok()?
                .to_string_lossy()
                .replace('\\', "/");
            let mtime =
                meta.modified()
                    .ok()
                    .map_or(0, |t| match t.duration_since(std::time::UNIX_EPOCH) {
                        Ok(d) => i64::try_from(d.as_millis()).unwrap_or(i64::MAX),
                        Err(e) => -i64::try_from(e.duration().as_millis()).unwrap_or(i64::MAX),
                    });
            lines.push(format!("{rel}|{}|{mtime}", meta.len()));
        }
    }
    lines.sort();
    Some(compute_manifest_sha256(&lines.join("\n")))
}

fn lenient_i64<'de, D: serde::Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
    let v = serde_json::Value::deserialize(d)?;
    Ok(mmcl_util::json::as_gson_i64(&v).unwrap_or(0))
}

fn eq_ic(a: &str, b: &str) -> bool {
    a.eq_ignore_ascii_case(b)
}

fn now_ms() -> i64 {
    chrono::Utc::now().timestamp_millis()
}

impl VerifyState {
    /// The pack's state, or `None` when missing, unreadable or unparseable (forcing a full
    /// verify). `pack_name` labels the warning.
    /// `record` is [`record_path`].
    pub fn load(record: &Path, pack_name: &str) -> Option<VerifyState> {
        let p = record;
        if !p.is_file() {
            return None;
        }
        let parsed = fs::read_to_string(p)
            .map_err(|e| e.to_string())
            .and_then(|t| serde_json::from_str::<VerifyState>(&t).map_err(|e| e.to_string()));
        match parsed {
            Ok(s) => Some(s),
            Err(e) => {
                mmcl_log::warn_silent(&tf!("log.verifyState.readFailed", pack_name, e));
                None
            }
        }
    }

    /// Writes the state through a temp file and a rename. Failures are logged.
    /// `record` is [`record_path`]; its folder is created when missing.
    pub fn save(&self, record: &Path, pack_name: &str) {
        let p = record;
        if let Some(parent) = p.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let json = serde_json::to_value(self)
            .map(|v| mmcl_manifest::gson::to_compact_string(&v))
            .unwrap_or_default();
        if let Err(e) = mmcl_core::fsx::atomic_write(p, json.as_bytes(), false) {
            mmcl_log::warn_silent(&tf!(
                "log.verifyState.writeFailed",
                pack_name,
                e.to_string()
            ));
        }
    }

    /// After a successful full verify: new manifest hash and time, scan fields kept.
    pub fn successful_verify(existing: Option<VerifyState>, sha: Option<&str>) -> VerifyState {
        let mut s = existing.unwrap_or_default();
        s.manifest_sha256 = sha.map(str::to_string);
        s.verified_at = now_ms();
        s.launcher_version = Some(mmcl_core::build::VERSION.to_string());
        s
    }

    /// After a successful scan: new scan time, hash and `mods/` digest, verify fields kept.
    pub fn successful_scan(
        existing: Option<VerifyState>,
        sha: Option<&str>,
        mods_digest: Option<&str>,
    ) -> VerifyState {
        let mut s = existing.unwrap_or_default();
        s.last_scanned_at = now_ms();
        s.last_scanned_manifest_sha256 = sha.map(str::to_string);
        s.last_scanned_mods_digest = mods_digest.map(str::to_string);
        s.launcher_version = Some(mmcl_core::build::VERSION.to_string());
        s
    }
}

/// Lowercase hex SHA-256 of the manifest body's UTF-8 bytes.
pub fn compute_manifest_sha256(body: &str) -> String {
    mmcl_util::hash::sha256_hex(body.as_bytes())
}

/// Full or fast-path verify for this launch.
pub fn decide_mode(
    state: Option<&VerifyState>,
    current_sha: Option<&str>,
    ttl_ms: i64,
    always_verify: bool,
    global_force: bool,
    now_ms: i64,
) -> VerifyMode {
    if global_force || always_verify {
        return VerifyMode::Full;
    }
    let (Some(cur), Some(s)) = (current_sha, state) else {
        return VerifyMode::Full;
    };
    match &s.manifest_sha256 {
        Some(h) if eq_ic(h, cur) => {}
        _ => return VerifyMode::Full,
    }
    let age = now_ms - s.verified_at;
    if age < 0 || age > ttl_ms {
        VerifyMode::Full
    } else {
        VerifyMode::FastPath
    }
}

/// [`should_scan`] that also scans whenever the `mods/` folder differs from what the last
/// scan covered, for the frequencies that would otherwise skip: a jar added without a manifest
/// change is scanned at the next launch. `current_mods_digest` is [`mods_listing_digest`] now.
pub fn should_scan_with_mods(
    frequency: ScanFrequency,
    state: Option<&VerifyState>,
    current_sha: Option<&str>,
    current_mods_digest: Option<&str>,
    now_ms: i64,
) -> bool {
    if !matches!(
        frequency,
        ScanFrequency::Disabled | ScanFrequency::EveryTime
    ) {
        let stored = state.and_then(|s| s.last_scanned_mods_digest.as_deref());
        match (current_mods_digest, stored) {
            (Some(cur), Some(last)) if cur == last => {}
            _ => return true,
        }
    }
    should_scan(frequency, state, current_sha, now_ms)
}

/// Whether the pre-launch scan is due, by the manifest fingerprint and the scan's age.
pub fn should_scan(
    frequency: ScanFrequency,
    state: Option<&VerifyState>,
    current_sha: Option<&str>,
    now_ms: i64,
) -> bool {
    match frequency {
        ScanFrequency::Disabled => false,
        ScanFrequency::EveryTime => true,
        ScanFrequency::OnChangesOnly => {
            let Some(last) = state.and_then(|s| s.last_scanned_manifest_sha256.as_deref()) else {
                return true;
            };
            match current_sha {
                None => true,
                Some(cur) => !eq_ic(cur, last),
            }
        }
        ScanFrequency::Daily => {
            let Some(s) = state else {
                return true;
            };
            if let Some(cur) = current_sha {
                match s.last_scanned_manifest_sha256.as_deref() {
                    Some(last) if eq_ic(cur, last) => {}
                    _ => return true,
                }
            }
            let age = now_ms - s.last_scanned_at;
            !(0..=DEFAULT_TTL_MS).contains(&age)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn st(sha: &str, at: i64) -> VerifyState {
        VerifyState {
            manifest_sha256: Some(sha.into()),
            verified_at: at,
            last_scanned_at: at,
            last_scanned_manifest_sha256: Some(sha.into()),
            ..Default::default()
        }
    }

    #[test]
    fn decide_mode_rules() {
        let now = 10 * DEFAULT_TTL_MS;
        let s = st("AB", now - 1000);
        assert_eq!(
            decide_mode(Some(&s), Some("ab"), DEFAULT_TTL_MS, false, false, now),
            VerifyMode::FastPath
        );
        assert_eq!(
            decide_mode(Some(&s), Some("ab"), DEFAULT_TTL_MS, false, true, now),
            VerifyMode::Full
        );
        assert_eq!(
            decide_mode(Some(&s), Some("ab"), DEFAULT_TTL_MS, true, false, now),
            VerifyMode::Full
        );
        assert_eq!(
            decide_mode(Some(&s), None, DEFAULT_TTL_MS, false, false, now),
            VerifyMode::Full
        );
        assert_eq!(
            decide_mode(None, Some("ab"), DEFAULT_TTL_MS, false, false, now),
            VerifyMode::Full
        );
        assert_eq!(
            decide_mode(Some(&s), Some("cd"), DEFAULT_TTL_MS, false, false, now),
            VerifyMode::Full
        );
        let old = st("ab", now - DEFAULT_TTL_MS - 1);
        assert_eq!(
            decide_mode(Some(&old), Some("ab"), DEFAULT_TTL_MS, false, false, now),
            VerifyMode::Full
        );
        let future = st("ab", now + 5);
        assert_eq!(
            decide_mode(Some(&future), Some("ab"), DEFAULT_TTL_MS, false, false, now),
            VerifyMode::Full
        );
        let no_hash = VerifyState {
            verified_at: now,
            ..Default::default()
        };
        assert_eq!(
            decide_mode(
                Some(&no_hash),
                Some("ab"),
                DEFAULT_TTL_MS,
                false,
                false,
                now
            ),
            VerifyMode::Full
        );
    }

    #[test]
    fn should_scan_rules() {
        let now = 10 * DEFAULT_TTL_MS;
        let s = st("ab", now - 1000);
        use ScanFrequency::*;
        assert!(!should_scan(Disabled, None, None, now));
        assert!(should_scan(EveryTime, Some(&s), Some("ab"), now));
        assert!(should_scan(OnChangesOnly, None, Some("ab"), now));
        assert!(should_scan(OnChangesOnly, Some(&s), None, now));
        assert!(!should_scan(OnChangesOnly, Some(&s), Some("AB"), now));
        assert!(should_scan(OnChangesOnly, Some(&s), Some("cd"), now));
        assert!(should_scan(Daily, None, None, now));
        assert!(!should_scan(Daily, Some(&s), Some("ab"), now));
        assert!(!should_scan(Daily, Some(&s), None, now));
        assert!(should_scan(Daily, Some(&s), Some("cd"), now));
        let old = st("ab", now - DEFAULT_TTL_MS - 1);
        assert!(should_scan(Daily, Some(&old), Some("ab"), now));
        let unscanned = VerifyState {
            last_scanned_at: now,
            ..Default::default()
        };
        assert!(should_scan(Daily, Some(&unscanned), Some("ab"), now));
    }

    #[test]
    fn save_load_round_trip_in_gson_shape() {
        let d = tempfile::tempdir().unwrap();
        let s = VerifyState::successful_verify(None, Some("ab12"));
        let s = VerifyState::successful_scan(Some(s), Some("ab12"), Some("m1"));
        let rec = d.path().join("verify_state").join("x.json");
        s.save(&rec, "P");
        let text = fs::read_to_string(&rec).unwrap();
        assert!(text.starts_with("{\"manifestSha256\":\"ab12\",\"verifiedAt\":"));
        assert!(
            text.ends_with(",\"lastScannedModsDigest\":\"m1\"}"),
            "{text}"
        );
        assert_eq!(VerifyState::load(&rec, "P"), Some(s));
        // Missing / corrupt: None.
        let e = tempfile::tempdir().unwrap();
        let rec = e.path().join("r.json");
        assert!(VerifyState::load(&rec, "P").is_none());
        fs::write(&rec, "{bad").unwrap();
        assert!(VerifyState::load(&rec, "P").is_none());
        // Null strings omitted, zeros written.
        let blank = VerifyState::default();
        blank.save(&rec, "P");
        assert_eq!(
            fs::read_to_string(&rec).unwrap(),
            r#"{"verifiedAt":0,"lastScannedAt":0}"#
        );
    }

    #[test]
    fn the_record_lives_outside_the_pack_and_is_keyed_by_its_folder() {
        let meta = Path::new("/data/metadata");
        let a = record_path(meta, Path::new("/data/installs/Alto"));
        assert!(a.starts_with(meta.join(VERIFY_STATE_FOLDER)));
        assert_eq!(a.extension().unwrap(), "json");
        assert_eq!(a.file_stem().unwrap().len(), 64);
        // Same folder however it is written; another folder gets another record.
        assert_eq!(
            a,
            record_path(meta, Path::new("/data/installs/./x/../ALTO"))
        );
        assert_ne!(a, record_path(meta, Path::new("/data/installs/Beta")));
    }

    #[test]
    fn adding_a_jar_changes_the_digest() {
        let root = tempfile::tempdir().unwrap();
        let root = root.path();
        fs::create_dir_all(root.join("mods/1.12.2")).unwrap();
        fs::write(root.join("mods/a.jar"), "a").unwrap();
        let before = mods_listing_digest(root);
        assert!(before.is_some());
        assert_eq!(before, mods_listing_digest(root), "the digest is stable");
        fs::write(root.join("mods/1.12.2/b.jar"), "b").unwrap();
        assert_ne!(before, mods_listing_digest(root));
        // No mods folder: a fixed digest.
        let empty = tempfile::tempdir().unwrap();
        assert_eq!(
            mods_listing_digest(empty.path()),
            Some(compute_manifest_sha256("no-mods-folder"))
        );
    }

    #[test]
    fn the_digest_hashes_sorted_forward_slash_lines() {
        let root = tempfile::tempdir().unwrap();
        let root = root.path();
        fs::create_dir_all(root.join("mods/sub")).unwrap();
        fs::write(root.join("mods/sub/b.jar"), "bb").unwrap();
        fs::write(root.join("mods/a.jar"), "a").unwrap();
        let line = |rel: &str| {
            let m = fs::symlink_metadata(root.join("mods").join(rel)).unwrap();
            let ms = m
                .modified()
                .unwrap()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_millis();
            format!("{rel}|{}|{ms}", m.len())
        };
        let expected = format!("{}\n{}", line("a.jar"), line("sub/b.jar"));
        assert_eq!(
            mods_listing_digest(root),
            Some(compute_manifest_sha256(&expected))
        );
    }

    #[test]
    fn a_changed_mods_folder_scans_even_when_the_frequency_would_skip() {
        use ScanFrequency::*;
        let root = tempfile::tempdir().unwrap();
        let root = root.path();
        fs::create_dir_all(root.join("mods")).unwrap();
        let digest = mods_listing_digest(root);
        let scanned = VerifyState::successful_scan(None, Some("fp"), digest.as_deref());
        let now = now_ms();
        let d = digest.as_deref();
        assert!(!should_scan_with_mods(
            OnChangesOnly,
            Some(&scanned),
            Some("fp"),
            d,
            now
        ));
        assert!(!should_scan_with_mods(
            Daily,
            Some(&scanned),
            Some("fp"),
            d,
            now
        ));

        fs::write(root.join("mods/new.jar"), "x").unwrap();
        let changed = mods_listing_digest(root);
        let c = changed.as_deref();
        assert!(should_scan_with_mods(
            OnChangesOnly,
            Some(&scanned),
            Some("fp"),
            c,
            now
        ));
        assert!(should_scan_with_mods(
            Daily,
            Some(&scanned),
            Some("fp"),
            c,
            now
        ));
        assert!(!should_scan_with_mods(
            Disabled,
            Some(&scanned),
            Some("fp"),
            c,
            now
        ));
        // An unreadable folder counts as changed.
        assert!(should_scan_with_mods(
            Daily,
            Some(&scanned),
            Some("fp"),
            None,
            now
        ));
        // A record from before the digest existed scans once.
        let old = VerifyState::successful_scan(None, Some("fp"), None);
        assert!(should_scan_with_mods(Daily, Some(&old), Some("fp"), c, now));
    }

    #[test]
    fn a_linked_mods_folder_reads_as_changed() {
        let root = tempfile::tempdir().unwrap();
        let real = root.path().join("elsewhere");
        fs::create_dir_all(&real).unwrap();
        fs::write(real.join("a.jar"), "a").unwrap();
        #[cfg(unix)]
        let linked = std::os::unix::fs::symlink(&real, root.path().join("mods")).is_ok();
        #[cfg(windows)]
        let linked = std::os::windows::fs::symlink_dir(&real, root.path().join("mods")).is_ok();
        #[cfg(not(any(unix, windows)))]
        let linked = false;
        if !linked {
            // Creating links needs a privilege on Windows without developer mode.
            return;
        }
        assert_eq!(mods_listing_digest(root.path()), None);
    }

    #[test]
    fn a_listing_past_the_cap_reads_as_changed() {
        let root = tempfile::tempdir().unwrap();
        let mods = root.path().join("mods");
        fs::create_dir_all(&mods).unwrap();
        for i in 0..=MAX_LISTED_MOD_FILES {
            fs::write(mods.join(format!("{i}.jar")), "").unwrap();
        }
        assert_eq!(mods_listing_digest(root.path()), None);
    }

    #[test]
    fn sha_is_lowercase_hex() {
        assert_eq!(
            compute_manifest_sha256(""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
    }
}
