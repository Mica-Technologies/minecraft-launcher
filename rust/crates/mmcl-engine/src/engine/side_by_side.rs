// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Bringing accounts, modpacks and settings over from the side-by-side folder.
//!
//! Before this launcher took the Java launcher's identity it ran beside it with its own data
//! folder, `~/.MicaMinecraftLauncherRS` (dev `~/.MicaMinecraftLauncherRSDEV`). With the Java
//! identity the launcher offers once, on its first start, to bring over what the main folder
//! lacks:
//!
//! - **Signed-in accounts** (`config/profiles/<uuid>/`) the main folder does not have. Their
//!   files are encrypted with a key derived from the side-by-side folder's own
//!   `config/machine-key.bin`, so each is decrypted with that folder's cipher and encrypted
//!   again with the main folder's; neither key file is copied or changed. Without a key file
//!   in the side-by-side folder its accounts cannot be read and stay behind.
//! - **Installed modpacks** in its `modpacks` list (and `vanillaVersions`) that the main list
//!   lacks, with their `installs/<folder>`. A pack whose folder the main folder already has
//!   keeps the main folder's copy, and one whose folder name another installed pack uses is
//!   left out. A `file:` manifest inside the side-by-side folder (an imported pack) is copied
//!   to the same place in the main folder and the pack's URL follows it.
//! - **Settings**: only when the main folder had no `configuration.json` at all, the whole file
//!   (its CurseForge API key encrypted again for the main folder, or dropped if unreadable).
//!   Settings are never merged key by key.
//!
//! Every copy goes to a staging name first, is checked, and is then renamed into place, so an
//! interrupted run never leaves a half-copied folder that later looks complete. Nothing in the
//! side-by-side folder is changed or deleted, except the marker file [`MARKER_FILE`] written at
//! its root once the offer was declined or everything came over; while it is missing (an
//! incomplete run) the offer comes back for whatever is still missing.
//!
//! [`plan`], [`copy_items`] and [`commit`] are pure over the two folders and two ciphers;
//! [`Engine::import_side_by_side`] runs them around shutting the engine down.

use std::collections::HashSet;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Arc;

use mmcl_auth::store::{self as account_store, AccountStore};
use mmcl_core::paths::{CONFIG_FILE_NAME, CONFIG_FOLDER, MODPACK_FOLDER};
use mmcl_core::{AppIdentity, Flavor, IdentityKind};
use mmcl_i18n::tf;
use mmcl_modpack::InstallIndex;
use mmcl_secure::Cipher;
use mmcl_secure::cipher::{decode_base64, encode_base64};
use serde_json::{Map, Value};

use super::Engine;
use crate::error::{EngineError, EngineResult};

/// The marker at the root of the side-by-side folder that says the offer was handled.
pub const MARKER_FILE: &str = ".migrated";
/// Suffix of the staging names copies are made under before they are renamed into place.
const STAGING_SUFFIX: &str = ".mmcl-import";
/// The account folder under `config`.
const PROFILES_FOLDER: &str = account_store::PROFILES_DIR;
/// The config keys this module reads and writes.
const KEY_MODPACKS: &str = mmcl_config::keys::MOD_PACKS_INSTALLED_KEY;
const KEY_VANILLA: &str = mmcl_config::keys::VANILLA_VERSIONS_INSTALLED_KEY;
const KEY_CURSEFORGE: &str = mmcl_config::keys::CURSEFORGE_API_KEY_KEY;

/// The side-by-side folder for a home folder and flavour.
pub fn source_root_in(home: &Path, flavor: Flavor) -> PathBuf {
    home.join(AppIdentity::of(IdentityKind::RustSideBySide, flavor).data_dir_name)
}

/// The side-by-side folder this launcher may bring things over from: only with the Java
/// identity, only for the real data folder (not with `MMCL_DATA_DIR`), and only when it exists
/// and has no [`MARKER_FILE`].
pub fn pending_source() -> Option<PathBuf> {
    let identity = AppIdentity::current();
    if identity.kind != IdentityKind::Java {
        return None;
    }
    if std::env::var_os(mmcl_core::paths::DATA_DIR_ENV).is_some_and(|v| !v.is_empty()) {
        return None;
    }
    let source = source_root_in(&dirs::home_dir()?, identity.flavor);
    (source.is_dir() && !is_handled(&source)).then_some(source)
}

/// Whether the offer for `source` was handled (its marker exists).
pub fn is_handled(source: &Path) -> bool {
    source.join(MARKER_FILE).exists()
}

/// Records that the offer for `source` was handled, with a one-word outcome.
pub fn record(source: &Path, outcome: &str) -> io::Result<()> {
    let text = format!(
        "{outcome} {}\n",
        chrono::Utc::now().format("%Y-%m-%dT%H:%M:%SZ")
    );
    fs::write(source.join(MARKER_FILE), text)
}

/// One account to bring over.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AccountItem {
    pub uuid: String,
    /// The name in its `profile.json`, `""` when unknown.
    pub display_name: String,
    pub last_used_ms: i64,
    /// Whether it had a `profile.json` to carry over.
    pub has_meta: bool,
}

/// One modpack (or vanilla version) to bring over.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PackItem {
    /// Its entry in the side-by-side list (a URL, or a vanilla version id).
    pub source_entry: String,
    /// Its entry in the main list: the same, except for a `file:` manifest that moves.
    pub target_entry: String,
    /// A manifest file to copy along (`source`, `target`), for a `file:` pack.
    pub manifest_file: Option<(PathBuf, PathBuf)>,
    /// Its folder under `installs`, when known.
    pub folder: Option<String>,
    /// Whether that folder is copied (it exists in the side-by-side folder and not in the main).
    pub copy_folder: bool,
}

/// What [`plan`] found to bring over.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Plan {
    pub source: PathBuf,
    pub target: PathBuf,
    pub accounts: Vec<AccountItem>,
    pub packs: Vec<PackItem>,
    pub vanilla: Vec<PackItem>,
    /// Whether `configuration.json` is copied whole (the main folder had none).
    pub settings: bool,
    /// The side-by-side folder has accounts but no key to read them with.
    pub accounts_unreadable: bool,
    /// Modpack URLs left behind because an installed pack uses the same folder name. Logged by
    /// the front end: a plan is made before the log is set up.
    pub name_taken: Vec<String>,
}

impl Plan {
    /// `true` when there is nothing to bring over.
    pub fn is_empty(&self) -> bool {
        self.accounts.is_empty()
            && self.packs.is_empty()
            && self.vanilla.is_empty()
            && !self.settings
    }
}

/// What [`copy_items`] managed (indices into the plan's lists) and what failed.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Copied {
    pub accounts: Vec<String>,
    pub packs: Vec<usize>,
    pub vanilla: Vec<usize>,
    /// One line per failure, for the log and the dialog.
    pub failures: Vec<String>,
}

/// The outcome of a run.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Report {
    pub accounts: usize,
    pub packs: usize,
    pub settings: bool,
    pub failures: Vec<String>,
}

impl Report {
    /// `true` when everything in the plan came over.
    pub fn complete(&self) -> bool {
        self.failures.is_empty()
    }
}

// ---- planning -------------------------------------------------------------------------------

fn config_file(root: &Path) -> PathBuf {
    root.join(CONFIG_FOLDER).join(CONFIG_FILE_NAME)
}

fn installs_dir(root: &Path) -> PathBuf {
    root.join(MODPACK_FOLDER)
}

fn index_file(root: &Path) -> PathBuf {
    installs_dir(root).join(mmcl_core::paths::INSTALL_INDEX_FILE_NAME)
}

fn manifest_cache(root: &Path, url: &str) -> (PathBuf, PathBuf) {
    let dir = installs_dir(root).join(mmcl_core::paths::MANIFEST_CACHE_FOLDER);
    let sha = mmcl_util::hash::sha256_hex(url.as_bytes());
    (
        dir.join(format!("{sha}.json")),
        dir.join(format!("{sha}.meta.json")),
    )
}

/// The `config/machine-key.bin` of a data folder.
pub fn machine_key_file(root: &Path) -> PathBuf {
    mmcl_secure::install_secret::path_in(&root.join(CONFIG_FOLDER))
}

/// Whether a data folder has a usable machine key (a regular file of at least 32 bytes).
pub fn has_machine_key(root: &Path) -> bool {
    fs::metadata(machine_key_file(root))
        .is_ok_and(|m| m.is_file() && m.len() >= mmcl_secure::install_secret::SECRET_BYTES as u64)
}

fn read_json_object(path: &Path) -> Option<Map<String, Value>> {
    let text = fs::read_to_string(path).ok()?;
    match serde_json::from_str::<Value>(&text).ok()? {
        Value::Object(map) => Some(map),
        _ => None,
    }
}

fn string_list(doc: Option<&Map<String, Value>>, key: &str) -> Vec<String> {
    doc.and_then(|d| d.get(key))
        .and_then(Value::as_array)
        .map(|a| {
            a.iter()
                .filter_map(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string)
                .collect()
        })
        .unwrap_or_default()
}

fn alnum(s: &str) -> String {
    s.chars().filter(char::is_ascii_alphanumeric).collect()
}

/// The folder names under `installs`, lowercased (folder names keep only ASCII letters and
/// digits, and the pack manager compares them without regard to case).
fn existing_folders(root: &Path) -> HashSet<String> {
    fs::read_dir(installs_dir(root))
        .map(|rd| {
            rd.flatten()
                .filter(|e| e.path().is_dir())
                .filter_map(|e| e.file_name().to_str().map(str::to_ascii_lowercase))
                .collect()
        })
        .unwrap_or_default()
}

fn pack_name_in(json: Option<Map<String, Value>>) -> Option<String> {
    json?
        .get("packName")
        .and_then(Value::as_str)
        .map(alnum)
        .filter(|n| !n.is_empty())
}

/// A pack's folder name in a data folder: from its install index entry, else its cached
/// manifest, else (a local pack) the manifest file itself.
fn pack_folder(root: &Path, index: &InstallIndex, url: &str) -> Option<String> {
    if let Some(name) = index
        .get(url)
        .and_then(|e| e.pack_name.as_deref())
        .map(alnum)
        .filter(|n| !n.is_empty())
    {
        return Some(name);
    }
    if let Some(name) = pack_name_in(read_json_object(&manifest_cache(root, url).0)) {
        return Some(name);
    }
    mmcl_modpack::fetch::file_url_to_path(url).and_then(|p| pack_name_in(read_json_object(&p)))
}

/// Where a `file:` manifest inside `source` goes in `target`, with its new URL.
fn moved_manifest(source: &Path, target: &Path, url: &str) -> Option<(PathBuf, PathBuf, String)> {
    let path = mmcl_modpack::fetch::file_url_to_path(url)?;
    let normalized = mmcl_core::paths::normalize_lexical(&path);
    let rel = normalized
        .strip_prefix(mmcl_core::paths::normalize_lexical(source))
        .ok()?
        .to_path_buf();
    let to = target.join(&rel);
    let new_url = mmcl_modpack::fetch::path_to_file_url(&to);
    Some((path, to, new_url))
}

/// What there is to bring over from `source` into `target`. `target_had_config` is whether the
/// main folder had a `configuration.json` before this launcher first started (the launcher
/// writes one with defaults at start, so that is snapshotted before the engine starts).
pub fn plan(source: &Path, target: &Path, target_had_config: bool) -> Plan {
    let mut plan = Plan {
        source: source.to_path_buf(),
        target: target.to_path_buf(),
        ..Plan::default()
    };

    // Accounts.
    let source_profiles = source.join(CONFIG_FOLDER).join(PROFILES_FOLDER);
    let target_profiles = target.join(CONFIG_FOLDER).join(PROFILES_FOLDER);
    let listing = AccountStore::new(&source_profiles, Arc::new(NoCipher)).list();
    if !listing.is_empty() {
        if has_machine_key(source) {
            let existing: HashSet<String> = AccountStore::new(&target_profiles, Arc::new(NoCipher))
                .list()
                .into_iter()
                .map(|e| e.uuid.to_ascii_lowercase())
                .collect();
            for e in listing {
                let lower = e.uuid.to_ascii_lowercase();
                if existing.contains(&lower) || target_profiles.join(&e.uuid).exists() {
                    continue;
                }
                plan.accounts.push(AccountItem {
                    has_meta: source_profiles
                        .join(&e.uuid)
                        .join(account_store::META_FILE)
                        .is_file(),
                    uuid: e.uuid,
                    display_name: e.display_name,
                    last_used_ms: e.last_used_ms,
                });
            }
        } else {
            plan.accounts_unreadable = true;
        }
    }

    // Settings.
    let source_config = read_json_object(&config_file(source));
    plan.settings = !target_had_config && source_config.is_some();

    // Packs and vanilla versions.
    let target_config = if target_had_config {
        read_json_object(&config_file(target))
    } else {
        None
    };
    let target_urls: HashSet<String> = string_list(target_config.as_ref(), KEY_MODPACKS)
        .into_iter()
        .collect();
    let target_vanilla: HashSet<String> = string_list(target_config.as_ref(), KEY_VANILLA)
        .into_iter()
        .collect();
    let source_index = InstallIndex::load(&index_file(source));
    let target_index = InstallIndex::load(&index_file(target));
    // Folder names that packs installed in the main folder use.
    let mut taken: HashSet<String> = target_urls
        .iter()
        .filter_map(|u| pack_folder(target, &target_index, u))
        .map(|n| n.to_ascii_lowercase())
        .collect();
    taken.extend(
        target_vanilla
            .iter()
            .map(|v| alnum(&format!("Minecraft{v}")).to_ascii_lowercase()),
    );
    let on_disk = existing_folders(target);

    for url in string_list(source_config.as_ref(), KEY_MODPACKS) {
        let moved = moved_manifest(source, target, &url);
        let target_url = moved
            .as_ref()
            .map_or_else(|| url.clone(), |(_, _, u)| u.clone());
        if target_urls.contains(&url) || target_urls.contains(&target_url) {
            continue;
        }
        let folder = pack_folder(source, &source_index, &url);
        if let Some(f) = &folder {
            if taken.contains(&f.to_ascii_lowercase()) {
                plan.name_taken.push(url.clone());
                continue;
            }
            taken.insert(f.to_ascii_lowercase());
        }
        let copy_folder = folder.as_ref().is_some_and(|f| {
            installs_dir(source).join(f).is_dir() && !on_disk.contains(&f.to_ascii_lowercase())
        });
        plan.packs.push(PackItem {
            source_entry: url,
            target_entry: target_url,
            manifest_file: moved.map(|(from, to, _)| (from, to)),
            folder,
            copy_folder,
        });
    }
    for id in string_list(source_config.as_ref(), KEY_VANILLA) {
        if target_vanilla.contains(&id) {
            continue;
        }
        let folder = alnum(&format!("Minecraft{id}"));
        let copy_folder = installs_dir(source).join(&folder).is_dir()
            && !on_disk.contains(&folder.to_ascii_lowercase());
        plan.vanilla.push(PackItem {
            source_entry: id.clone(),
            target_entry: id,
            manifest_file: None,
            folder: Some(folder),
            copy_folder,
        });
    }
    plan
}

/// A cipher that can neither encrypt nor decrypt: listing accounts reads only plaintext.
struct NoCipher;

impl Cipher for NoCipher {
    fn encrypt(&self, _: &[u8]) -> Result<Vec<u8>, mmcl_secure::CipherError> {
        Err(mmcl_secure::CipherError::NotInitialized)
    }
    fn decrypt(&self, _: &[u8]) -> Result<Option<Vec<u8>>, mmcl_secure::CipherError> {
        Err(mmcl_secure::CipherError::NotInitialized)
    }
}

// ---- copying --------------------------------------------------------------------------------

/// A staging name next to `final_path`, removed first if an interrupted run left it.
fn fresh_staging(final_path: &Path) -> io::Result<PathBuf> {
    let name = final_path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    let staging = final_path.with_file_name(format!(".{name}{STAGING_SUFFIX}"));
    if fs::symlink_metadata(&staging).is_ok() {
        fs::remove_dir_all(&staging)?;
    }
    Ok(staging)
}

/// Files and bytes under a folder (symbolic links are not followed and not counted).
fn tree_size(dir: &Path) -> io::Result<(u64, u64)> {
    let mut files = 0;
    let mut bytes = 0;
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let kind = entry.file_type()?;
        if kind.is_dir() {
            let (f, b) = tree_size(&entry.path())?;
            files += f;
            bytes += b;
        } else if kind.is_file() {
            files += 1;
            bytes += entry.metadata()?.len();
        }
    }
    Ok((files, bytes))
}

/// Copies a folder tree (regular files and folders; symbolic links are skipped).
fn copy_tree(from: &Path, to: &Path) -> io::Result<()> {
    fs::create_dir_all(to)?;
    for entry in fs::read_dir(from)? {
        let entry = entry?;
        let kind = entry.file_type()?;
        let dest = to.join(entry.file_name());
        if kind.is_dir() {
            copy_tree(&entry.path(), &dest)?;
        } else if kind.is_file() {
            fs::copy(entry.path(), &dest)?;
        }
    }
    Ok(())
}

/// Copies `from` to `to` through a staging folder: copy, check the file count and size, then
/// rename into place. `Ok(false)` when `to` appeared meanwhile (it is kept).
fn copy_folder_checked(from: &Path, to: &Path) -> io::Result<bool> {
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)?;
    }
    let staging = fresh_staging(to)?;
    let result = (|| {
        copy_tree(from, &staging)?;
        let (want, got) = (tree_size(from)?, tree_size(&staging)?);
        if want != got {
            return Err(io::Error::other(format!(
                "copied {} files ({} bytes), expected {} ({} bytes)",
                got.0, got.1, want.0, want.1
            )));
        }
        if to.exists() {
            fs::remove_dir_all(&staging)?;
            return Ok(false);
        }
        fs::rename(&staging, to)?;
        Ok(true)
    })();
    if result.is_err() {
        let _ = fs::remove_dir_all(&staging);
    }
    result
}

/// Copies one file unless the target exists, through a staging name; `Ok(false)` when it was
/// already there.
fn copy_file_checked(from: &Path, to: &Path) -> io::Result<bool> {
    if to.exists() {
        return Ok(false);
    }
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)?;
    }
    let staging = to.with_file_name(format!(
        ".{}{STAGING_SUFFIX}",
        to.file_name()
            .map(|n| n.to_string_lossy())
            .unwrap_or_default()
    ));
    fs::copy(from, &staging)?;
    if fs::read(from)? != fs::read(&staging)? {
        let _ = fs::remove_file(&staging);
        return Err(io::Error::other("the copy differs from the original"));
    }
    fs::rename(&staging, to)?;
    Ok(true)
}

/// Re-encrypts one account into `staging` and checks it reads back the same.
fn stage_account(
    item: &AccountItem,
    source: &AccountStore,
    staging: &AccountStore,
) -> io::Result<()> {
    let uuid = item.uuid.as_str();
    let auth = source
        .read_auth_file(uuid)
        .ok_or_else(|| io::Error::other("its sign-in file could not be read"))?;
    let user = source.read_cached_user(uuid);
    let renewal_file = source.root().join(uuid).join(account_store::RENEWAL_FILE);
    let renewal = renewal_file
        .is_file()
        .then(|| source.read_renewal_ms(uuid))
        .filter(|ms| *ms > 0);
    staging.write_auth_file(uuid, &auth)?;
    if let Some(u) = &user {
        staging.write_cached_user(u)?;
    }
    if let Some(ms) = renewal {
        staging.write_renewal_ms(uuid, ms)?;
    }
    if item.has_meta {
        staging.write_meta(uuid, &item.display_name, item.last_used_ms)?;
    }
    // Read back with the main folder's cipher.
    let ok = staging.read_auth_file(uuid).as_deref() == Some(auth.as_slice())
        && staging.read_cached_user(uuid) == user
        && renewal.is_none_or(|ms| staging.read_renewal_ms(uuid) == ms);
    if ok {
        Ok(())
    } else {
        Err(io::Error::other("the copy did not read back the same"))
    }
}

/// Copies the accounts, manifest files and install folders of `plan` into the main folder.
/// Safe while the engine runs: it only creates folders and files the running launcher does
/// not know yet. The main folder's config is not touched (see [`commit`]).
pub fn copy_items(
    plan: &Plan,
    source_cipher: Option<Arc<dyn Cipher>>,
    target_cipher: Arc<dyn Cipher>,
) -> Copied {
    let mut copied = Copied::default();
    let fail = |copied: &mut Copied, what: &str, e: &dyn std::fmt::Display| {
        let line = format!("{what}: {e}");
        mmcl_log::warn_silent(&tf!("log.sideBySideImport.itemFailed", what, e.to_string()));
        copied.failures.push(line);
    };

    // Accounts.
    if !plan.accounts.is_empty() {
        match source_cipher {
            None => {
                for a in &plan.accounts {
                    fail(&mut copied, &a.uuid, &"no machine key");
                }
            }
            Some(source_cipher) => {
                let profiles = plan.target.join(CONFIG_FOLDER).join(PROFILES_FOLDER);
                let source = AccountStore::new(
                    plan.source.join(CONFIG_FOLDER).join(PROFILES_FOLDER),
                    source_cipher,
                );
                match fresh_staging(&profiles) {
                    Err(e) => {
                        for a in &plan.accounts {
                            fail(&mut copied, &a.uuid, &e);
                        }
                    }
                    Ok(staging_root) => {
                        let staging = AccountStore::new(&staging_root, target_cipher.clone());
                        for a in &plan.accounts {
                            let moved = stage_account(a, &source, &staging).and_then(|()| {
                                fs::create_dir_all(&profiles)?;
                                mmcl_secure::perms::owner_only_dir(&profiles);
                                let to = profiles.join(&a.uuid);
                                if to.exists() {
                                    return Ok(());
                                }
                                fs::rename(staging_root.join(&a.uuid), &to)
                            });
                            match moved {
                                Ok(()) => {
                                    mmcl_log::std(&tf!(
                                        "log.sideBySideImport.account",
                                        a.uuid.as_str()
                                    ));
                                    copied.accounts.push(a.uuid.clone());
                                }
                                Err(e) => fail(&mut copied, &a.uuid, &e),
                            }
                        }
                        let _ = fs::remove_dir_all(&staging_root);
                    }
                }
            }
        }
    }

    // Packs, then vanilla versions.
    for (list, out) in [(&plan.packs, 0usize), (&plan.vanilla, 1usize)] {
        for (i, item) in list.iter().enumerate() {
            let result = (|| -> io::Result<()> {
                if let Some((from, to)) = &item.manifest_file {
                    copy_file_checked(from, to)?;
                }
                if item.copy_folder
                    && let Some(folder) = &item.folder
                {
                    let from = installs_dir(&plan.source).join(folder);
                    let to = installs_dir(&plan.target).join(folder);
                    if !copy_folder_checked(&from, &to)? {
                        mmcl_log::std(&tf!("log.sideBySideImport.packFolderKept", folder.as_str()));
                    }
                } else if let Some(folder) = &item.folder
                    && installs_dir(&plan.target).join(folder).is_dir()
                {
                    mmcl_log::std(&tf!("log.sideBySideImport.packFolderKept", folder.as_str()));
                }
                Ok(())
            })();
            match result {
                Ok(()) => {
                    if out == 0 {
                        copied.packs.push(i);
                    } else {
                        copied.vanilla.push(i);
                    }
                }
                Err(e) => fail(&mut copied, &item.source_entry, &e),
            }
        }
    }
    copied
}

// ---- committing -----------------------------------------------------------------------------

/// Re-encrypts the CurseForge key of a copied config for the main folder; drops it when it
/// cannot be read.
fn reencrypt_curseforge_key(
    doc: &mut Map<String, Value>,
    source_cipher: Option<&Arc<dyn Cipher>>,
    target_cipher: &Arc<dyn Cipher>,
) {
    let Some(envelope) = doc.get(KEY_CURSEFORGE).and_then(Value::as_str) else {
        return;
    };
    if envelope.trim().is_empty() {
        return;
    }
    let again = source_cipher
        .and_then(|c| {
            decode_base64(envelope)
                .ok()
                .and_then(|e| c.decrypt(&e).ok().flatten())
        })
        .and_then(|plain| target_cipher.encrypt(&plain).ok())
        .map(|e| encode_base64(&e));
    match again {
        Some(e) => {
            doc.insert(KEY_CURSEFORGE.into(), Value::from(e));
        }
        None => {
            mmcl_log::warn_silent(&mmcl_i18n::t!("log.sideBySideImport.cfKeyDropped"));
            doc.shift_remove(KEY_CURSEFORGE);
        }
    }
}

fn append_missing(doc: &mut Map<String, Value>, key: &str, entries: &[String]) {
    let mut list: Vec<Value> = doc
        .get(key)
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    for e in entries {
        if !list.iter().any(|v| v.as_str() == Some(e)) {
            list.push(Value::from(e.as_str()));
        }
    }
    doc.insert(key.into(), Value::Array(list));
}

fn write_config(root: &Path, doc: &Map<String, Value>) -> io::Result<()> {
    let bytes = serde_json::to_vec(doc).map_err(io::Error::other)?;
    let path = config_file(root);
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    mmcl_core::fsx::atomic_write(&path, &bytes, true)?;
    if fs::read(&path)? != bytes {
        return Err(io::Error::other(
            "the settings file did not read back the same",
        ));
    }
    Ok(())
}

/// Adds what [`copy_items`] brought over to the main folder's config, install index and
/// manifest cache, copies the settings when the plan says so, and writes the marker when
/// everything came over. Run it with the engine shut down: it rewrites `configuration.json`.
pub fn commit(
    plan: &Plan,
    copied: Copied,
    source_cipher: Option<Arc<dyn Cipher>>,
    target_cipher: Arc<dyn Cipher>,
) -> Report {
    let mut report = Report {
        accounts: copied.accounts.len(),
        failures: copied.failures,
        ..Report::default()
    };
    let packs: Vec<&PackItem> = copied.packs.iter().map(|i| &plan.packs[*i]).collect();
    let vanilla: Vec<&PackItem> = copied.vanilla.iter().map(|i| &plan.vanilla[*i]).collect();

    // The config: the copied settings, or the main one with the new entries added.
    let config = if plan.settings {
        read_json_object(&config_file(&plan.source)).map(|mut doc| {
            reencrypt_curseforge_key(&mut doc, source_cipher.as_ref(), &target_cipher);
            // Packs that did not come over leave the list; moved manifests follow their URL.
            let keep: Vec<String> = packs.iter().map(|p| p.target_entry.clone()).collect();
            let keep_vanilla: Vec<String> =
                vanilla.iter().map(|p| p.target_entry.clone()).collect();
            doc.insert(KEY_MODPACKS.into(), Value::Array(Vec::new()));
            doc.insert(KEY_VANILLA.into(), Value::Array(Vec::new()));
            append_missing(&mut doc, KEY_MODPACKS, &keep);
            append_missing(&mut doc, KEY_VANILLA, &keep_vanilla);
            doc
        })
    } else if packs.is_empty() && vanilla.is_empty() {
        None
    } else {
        match read_json_object(&config_file(&plan.target)) {
            Some(mut doc) => {
                let urls: Vec<String> = packs.iter().map(|p| p.target_entry.clone()).collect();
                let ids: Vec<String> = vanilla.iter().map(|p| p.target_entry.clone()).collect();
                append_missing(&mut doc, KEY_MODPACKS, &urls);
                append_missing(&mut doc, KEY_VANILLA, &ids);
                Some(doc)
            }
            None => {
                let e = "the main settings file could not be read";
                mmcl_log::warn_silent(&tf!("log.sideBySideImport.itemFailed", CONFIG_FILE_NAME, e));
                report.failures.push(format!("{CONFIG_FILE_NAME}: {e}"));
                None
            }
        }
    };
    if let Some(doc) = config {
        match write_config(&plan.target, &doc) {
            Ok(()) => {
                report.settings = plan.settings;
                report.packs = packs.len() + vanilla.len();
                if plan.settings {
                    mmcl_log::std(&mmcl_i18n::t!("log.sideBySideImport.settings"));
                }
                for p in packs.iter().chain(vanilla.iter()) {
                    mmcl_log::std(&tf!("log.sideBySideImport.pack", p.target_entry.as_str()));
                }
            }
            Err(e) => {
                mmcl_log::warn_silent(&tf!(
                    "log.sideBySideImport.itemFailed",
                    CONFIG_FILE_NAME,
                    e.to_string()
                ));
                report.failures.push(format!("{CONFIG_FILE_NAME}: {e}"));
            }
        }
    }

    // The library cards and cached manifests of the packs that came over (best effort: the
    // launcher rebuilds both from the manifests).
    if report.packs > 0 && !packs.is_empty() {
        let source_index = InstallIndex::load(&index_file(&plan.source));
        let mut target_index = InstallIndex::load(&index_file(&plan.target));
        let mut changed = false;
        for p in &packs {
            if target_index.get(&p.target_entry).is_none()
                && let Some(entry) = source_index.get(&p.source_entry)
            {
                target_index
                    .packs
                    .insert(p.target_entry.clone(), entry.clone());
                changed = true;
            }
            let (from_json, from_meta) = manifest_cache(&plan.source, &p.source_entry);
            let (to_json, to_meta) = manifest_cache(&plan.target, &p.target_entry);
            if from_json.is_file() && !to_json.exists() {
                let _ = copy_file_checked(&from_json, &to_json);
                if from_meta.is_file() {
                    let _ = copy_file_checked(&from_meta, &to_meta);
                }
            }
        }
        if changed {
            target_index.save(&index_file(&plan.target));
        }
    }

    let source = plan.source.display().to_string();
    if report.complete() {
        if let Err(e) = record(&plan.source, "imported") {
            mmcl_log::warn_silent(&tf!("log.sideBySideImport.markerFailed", e.to_string()));
        }
        mmcl_log::std(&tf!("log.sideBySideImport.done", source.as_str()));
    } else {
        mmcl_log::warn_silent(&tf!(
            "log.sideBySideImport.incomplete",
            source.as_str(),
            report.failures.len().to_string()
        ));
    }
    report
}

/// The cipher of the side-by-side folder, when it has a key to read its accounts with. Never
/// creates a key there.
pub fn source_cipher(source: &Path) -> Option<Arc<dyn Cipher>> {
    has_machine_key(source).then(|| {
        Arc::new(mmcl_secure::MachineCipher::new(source.join(CONFIG_FOLDER))) as Arc<dyn Cipher>
    })
}

impl Engine {
    /// Brings `plan` over from the side-by-side folder (see the module docs): copies accounts
    /// and modpack folders while the engine runs, then shuts the engine down and updates the
    /// main config. The front end must then relaunch the process (the shell's restart does,
    /// since the engine is shut down), never restart in-process. Refused while games run.
    pub async fn import_side_by_side(&self, plan: Plan) -> EngineResult<Report> {
        if self.has_active_sessions() {
            return Err(EngineError::Other(
                mmcl_i18n::t!("dialog.sideBySideImport.gamesRunning").into_owned(),
            ));
        }
        let source_cipher = source_cipher(&plan.source);
        let target_cipher: Arc<dyn Cipher> = Arc::new(mmcl_secure::MachineCipher::new(
            plan.target.join(CONFIG_FOLDER),
        ));
        let plan = Arc::new(plan);
        let copied = {
            let (plan, sc, tc) = (plan.clone(), source_cipher.clone(), target_cipher.clone());
            tokio::task::spawn_blocking(move || copy_items(&plan, sc, tc))
                .await
                .map_err(|e| EngineError::Other(e.to_string()))?
        };
        self.shutdown().await;
        let report = tokio::task::spawn_blocking(move || {
            commit(&plan, copied, source_cipher, target_cipher)
        })
        .await
        .map_err(|e| EngineError::Other(e.to_string()))?;
        // The live config still holds the document from before: load the one just written, so
        // a later write on the way out (the exit flush, the window bounds) keeps what came over.
        if let Some(doc) = fs::read(config_file(self.inner.paths.root()))
            .ok()
            .and_then(|b| mmcl_config::store::parse_document(&b).ok())
        {
            let config = self.inner.config.clone();
            let _ = tokio::task::spawn_blocking(move || {
                config.store().replace(doc);
            })
            .await;
        }
        Ok(report)
    }
}

#[cfg(test)]
mod tests;
