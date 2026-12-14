// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Modrinth `.mrpack` import (Java `MrpackImporter`).
//!
//! The pack is downloaded (HTTPS, 200 MiB cap), `modrinth.index.json` becomes a Mica manifest
//! (files sorted into the five lists by path prefix, loader installer URL and SHA-1, the project
//! icon staged into the shared image cache), and `overrides/` + `client-overrides/` are
//! extracted into the pack folder with Zip-Slip and size caps. Jars an override puts directly in
//! `mods/` become local-only `packMods` entries so the floating-mod sweep keeps them. (Java did
//! not extract overrides at all, so packs that ship their configs that way started broken.)

use std::fs::{self, File};
use std::io::{Read, Seek};
use std::path::{Path, PathBuf};
use std::sync::Arc;

use mmcl_core::DataPaths;
use mmcl_i18n::{t, tf};
use mmcl_manifest::pack::{BUNDLED_BACKGROUND_URL, BUNDLED_LOGO_URL};
use serde_json::{Map, Value};

use super::contents::{ContentFile, ContentKind, Contents, host_of};
use super::modrinth::{PublishedHashes, check_api_file, verify_download};
use super::{alnum, register, sanitize_file_part, write_imported_manifest};
use crate::error::{ModpackError, Result};
use crate::http::PackHttp;
use crate::manager::ModPackManager;

/// Largest accepted `.mrpack`.
pub const MAX_MRPACK_BYTES: u64 = 200 * 1024 * 1024;
/// Loader dependency keys this importer supports.
pub const SUPPORTED_LOADERS: [&str; 3] = ["forge", "neoforge", "fabric-loader"];

/// One `files[]` entry of `modrinth.index.json`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct IndexFile {
    pub path: Option<String>,
    pub sha1: Option<String>,
    pub sha512: Option<String>,
    pub env_client: Option<String>,
    pub env_server: Option<String>,
    pub downloads: Vec<String>,
    pub file_size: i64,
}

/// `modrinth.index.json`.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ModrinthIndex {
    pub format_version: i32,
    pub game: Option<String>,
    pub version_id: Option<String>,
    pub name: Option<String>,
    pub summary: Option<String>,
    pub files: Vec<IndexFile>,
    /// In file order.
    pub dependencies: Vec<(String, String)>,
}

fn s(o: &Map<String, Value>, k: &str) -> Option<String> {
    o.get(k).and_then(mmcl_manifest::lenient::coerce_string)
}

impl ModrinthIndex {
    /// Parses the index leniently (unknown keys ignored, bad elements skipped).
    pub fn parse(text: &str) -> Option<ModrinthIndex> {
        let (Value::Object(o), _) = mmcl_manifest::gson::parse_lenient(text).ok()? else {
            return None;
        };
        let files = o
            .get("files")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_object)
                    .map(|f| {
                        let hashes = f.get("hashes").and_then(Value::as_object);
                        let env = f.get("env").and_then(Value::as_object);
                        IndexFile {
                            path: s(f, "path"),
                            sha1: hashes.and_then(|h| s(h, "sha1")),
                            sha512: hashes.and_then(|h| s(h, "sha512")),
                            env_client: env.and_then(|e| s(e, "client")),
                            env_server: env.and_then(|e| s(e, "server")),
                            downloads: f
                                .get("downloads")
                                .and_then(Value::as_array)
                                .map(|d| {
                                    d.iter()
                                        .filter_map(mmcl_manifest::lenient::coerce_string)
                                        .collect()
                                })
                                .unwrap_or_default(),
                            file_size: f
                                .get("fileSize")
                                .and_then(mmcl_util::json::as_gson_i64)
                                .unwrap_or(0),
                        }
                    })
                    .collect()
            })
            .unwrap_or_default();
        let dependencies = o
            .get("dependencies")
            .and_then(Value::as_object)
            .map(|d| {
                d.iter()
                    .filter_map(|(k, v)| {
                        mmcl_manifest::lenient::coerce_string(v).map(|v| (k.clone(), v))
                    })
                    .collect()
            })
            .unwrap_or_default();
        Some(ModrinthIndex {
            format_version: o
                .get("formatVersion")
                .and_then(mmcl_manifest::lenient::coerce_i32)
                .unwrap_or(0),
            game: s(&o, "game"),
            version_id: s(&o, "versionId"),
            name: s(&o, "name"),
            summary: s(&o, "summary"),
            files,
            dependencies,
        })
    }

    fn dep(&self, k: &str) -> Option<&str> {
        self.dependencies
            .iter()
            .find(|(a, _)| a == k)
            .map(|(_, v)| v.as_str())
    }

    /// The first supported loader dependency key.
    pub fn pick_loader(&self) -> Option<&str> {
        self.dependencies
            .iter()
            .map(|(k, _)| k.as_str())
            .find(|k| SUPPORTED_LOADERS.contains(k))
    }

    /// Files whose path starts with `mods/`.
    pub fn mod_count(&self) -> usize {
        self.files
            .iter()
            .filter(|f| {
                f.path
                    .as_deref()
                    .is_some_and(|p| p.to_lowercase().starts_with("mods/"))
            })
            .count()
    }
}

/// What an import produced.
#[derive(Clone, Debug)]
pub struct MrpackResult {
    pub local_manifest_url: String,
    pub index: ModrinthIndex,
    pub mod_count: usize,
}

/// A leading `v`/`V` before a digit is dropped (the UI adds its own); blank is `1.0.0`.
pub fn normalize_imported_version(raw: Option<&str>) -> String {
    let Some(t) = raw.map(str::trim).filter(|t| !t.is_empty()) else {
        return "1.0.0".into();
    };
    let mut c = t.chars();
    match (c.next(), c.next()) {
        (Some('v' | 'V'), Some(d)) if d.is_ascii_digit() => t[1..].to_string(),
        _ => t.to_string(),
    }
}

/// `forge` / `neoforge` / `fabric` from the dependency key.
pub fn loader_key_to_type(key: &str) -> &'static str {
    match key {
        "neoforge" => "neoforge",
        "fabric-loader" => "fabric",
        _ => "forge",
    }
}

/// The installer (Forge, NeoForge) or profile (Fabric) URL.
pub fn loader_installer_url(loader_type: &str, mc: &str, loader_version: &str) -> String {
    use crate::catalog::loaders::{
        fabric_profile_url, forge_installer_url, neoforge_installer_url,
    };
    match loader_type {
        "neoforge" => neoforge_installer_url(loader_version),
        "fabric" => fabric_profile_url(mc, loader_version),
        _ => forge_installer_url(mc, loader_version),
    }
}

/// A version string safe to put in a URL path segment: letters, digits, `.`, `_`, `+`, `-`,
/// and not a `.`/`..` segment.
pub fn is_safe_version(v: &str) -> bool {
    !v.is_empty()
        && v != "."
        && v != ".."
        && v.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'+' | b'-'))
}

fn file_name_of(p: &str) -> &str {
    p.rsplit('/').next().unwrap_or(p)
}

fn entry(
    name: &str,
    remote: &str,
    local: &str,
    sha1: Option<&str>,
    client: bool,
    server: bool,
) -> Value {
    let mut n = Map::new();
    n.insert("name".into(), name.into());
    n.insert("remote".into(), remote.into());
    n.insert("local".into(), local.into());
    if let Some(h) = sha1 {
        n.insert("sha1".into(), h.into());
    }
    n.insert("clientReq".into(), client.into());
    n.insert("serverReq".into(), server.into());
    Value::Object(n)
}

/// An index path in the form it is classified by: `/` separators, without leading `./` or `/`.
pub fn normalize_index_path(path: &str) -> String {
    let mut p = path.replace('\\', "/");
    loop {
        if let Some(r) = p.strip_prefix("./") {
            p = r.to_string();
        } else if let Some(r) = p.strip_prefix('/') {
            p = r.to_string();
        } else {
            return p;
        }
    }
}

/// Where an index file with this path is installed: the manifest list (by its folder) and the
/// path below that folder. `config/`, `resourcepacks/` and `shaderpacks/` keep their sub-folders,
/// and so does `mods/`; any other path is installed as a mod under its file name. The import
/// confirmation lists files by this same rule.
pub fn index_target(path: &str) -> (ContentKind, String) {
    let p = normalize_index_path(path);
    for (prefix, kind) in [
        ("config/", ContentKind::Config),
        ("resourcepacks/", ContentKind::ResourcePack),
        ("shaderpacks/", ContentKind::ShaderPack),
        ("mods/", ContentKind::Mod),
    ] {
        if let Some(r) = strip_prefix_ci(&p, prefix) {
            return (kind, r.to_string());
        }
    }
    (ContentKind::Mod, file_name_of(&p).to_string())
}

/// The pack folder of a manifest list.
fn list_folder(kind: ContentKind) -> &'static str {
    match kind {
        ContentKind::Config => "config",
        ContentKind::ResourcePack => "resourcepacks",
        ContentKind::ShaderPack => "shaderpacks",
        ContentKind::Mod | ContentKind::Other => "mods",
    }
}

/// Whether the importer installs this index file at all: it has a path, a download and a
/// SHA-1, and is not marked unsupported on the client.
pub fn is_installed(f: &IndexFile) -> bool {
    f.path.is_some()
        && !f.downloads.is_empty()
        && !f
            .env_client
            .as_deref()
            .is_some_and(|c| c.eq_ignore_ascii_case("unsupported"))
        && f.sha1.as_deref().is_some_and(|h| !h.trim().is_empty())
}

/// What the index installs: every file [`is_installed`] accepts, at the pack path
/// [`index_target`] gives it, and the hosts the files download from.
pub fn index_contents(index: &ModrinthIndex) -> Contents {
    let mut c = Contents::default();
    let mut hosts = std::collections::BTreeSet::new();
    for f in index.files.iter().filter(|f| is_installed(f)) {
        let (kind, rel) = index_target(f.path.as_deref().unwrap_or_default());
        let mut file = ContentFile::new(
            &format!("{}/{rel}", list_folder(kind)),
            u64::try_from(f.file_size).unwrap_or(0),
            false,
        );
        file.kind = kind;
        c.files.push(file);
        hosts.insert(host_of(&f.downloads[0]));
    }
    c.hosts = hosts.into_iter().collect();
    c
}

/// The override files [`extract_overrides`] places, by their path in the pack folder.
pub fn override_contents<R: Read + Seek>(zip: &mut ::zip::ZipArchive<R>) -> Vec<ContentFile> {
    let mut out = Vec::new();
    for i in 0..zip.len() {
        let Ok(e) = zip.by_index_raw(i) else {
            continue;
        };
        // Matched as [`extract_overrides`] matches it: by the raw entry name.
        let Ok(name) = e.name() else {
            continue;
        };
        let name: &str = &name;
        if name.ends_with('/') || crate::ziputil::is_launcher_state_file(name) {
            continue;
        }
        let rest = ["overrides/", "client-overrides/"]
            .iter()
            .find_map(|p| name.strip_prefix(p));
        if let Some(rest) = rest.filter(|r| crate::pack_path::is_pack_writable(r)) {
            out.push(ContentFile::new(rest, e.size(), true));
        }
    }
    out
}

/// The file lists of the manifest, by [`index_target`]. Server-unsupported files are kept (the
/// launcher is a client) and the files [`is_installed`] refuses are skipped.
pub fn build_file_lists(index: &ModrinthIndex) -> [Vec<Value>; 4] {
    let (mut mods, mut configs, mut rps, mut shaders) =
        (Vec::new(), Vec::new(), Vec::new(), Vec::new());
    for f in &index.files {
        if !is_installed(f) {
            if f.path.is_some()
                && !f.downloads.is_empty()
                && f.sha1.as_deref().is_none_or(|h| h.trim().is_empty())
            {
                mmcl_log::warn_silent(&tf!(
                    "log.mrpackImporter.skipNoSha1",
                    normalize_index_path(f.path.as_deref().unwrap_or_default())
                ));
            }
            continue;
        }
        let path = normalize_index_path(f.path.as_deref().unwrap_or_default());
        let server = f
            .env_server
            .as_deref()
            .is_some_and(|s| s.eq_ignore_ascii_case("required"));
        // The entry's `local` keeps any sub-folder below the list's folder.
        let (kind, rel) = index_target(&path);
        let list = match kind {
            ContentKind::Config => &mut configs,
            ContentKind::ResourcePack => &mut rps,
            ContentKind::ShaderPack => &mut shaders,
            ContentKind::Mod | ContentKind::Other => &mut mods,
        };
        list.push(entry(
            file_name_of(&path),
            &f.downloads[0],
            &rel,
            f.sha1.as_deref(),
            true,
            server,
        ));
    }
    [mods, configs, rps, shaders]
}

/// `path` without the ASCII `prefix` (compared ignoring ASCII case). Slices `path` itself, so
/// a non-ASCII character whose lowercase form is ASCII (the Kelvin sign lowercases to `k`) can
/// neither shift the cut nor split a character.
fn strip_prefix_ci<'a>(path: &'a str, prefix: &str) -> Option<&'a str> {
    path.get(..prefix.len())
        .filter(|head| head.eq_ignore_ascii_case(prefix))
        .map(|_| &path[prefix.len()..])
        .filter(|r| !r.is_empty())
}

async fn installer_sha1(http: &dyn PackHttp, url: &str) -> Option<String> {
    let tmp =
        std::env::temp_dir().join(format!("mica-forge-installer-{}.jar", uuid::Uuid::new_v4()));
    let res: std::result::Result<String, String> = async {
        http.download(url, &tmp, None)
            .await
            .map_err(|e| e.to_string())?;
        let t = tmp.clone();
        crate::managed::blocking(move || {
            crate::managed::hash_file(&t, mmcl_manifest::HashAlgo::Sha1)
        })
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())
    }
    .await;
    let _ = fs::remove_file(&tmp);
    match res {
        Ok(h) => Some(h),
        Err(e) => {
            mmcl_log::warn_silent(&tf!("log.mrpackImporter.forgeHashFailed", url, &e));
            None
        }
    }
}

/// Downloads an `https` icon into the shared image cache; returns its SHA-1 name.
async fn stage_logo(paths: &DataPaths, http: &dyn PackHttp, icon: Option<&str>) -> Option<String> {
    let icon = icon.filter(|i| i.trim().to_lowercase().starts_with("https://"))?;
    let tmp = std::env::temp_dir().join(format!("mica-imported-logo-{}.png", uuid::Uuid::new_v4()));
    let res = async {
        http.download(icon, &tmp, None).await.ok()?;
        let t = tmp.clone();
        let sha = crate::managed::blocking(move || {
            if !mmcl_archive::image::ensure_decodable(&t) {
                return None;
            }
            crate::managed::hash_file(&t, mmcl_manifest::HashAlgo::Sha1).ok()
        })
        .await
        .ok()
        .flatten()?;
        let meta = paths.metadata_dir();
        fs::create_dir_all(&meta).ok()?;
        let dest = meta.join(format!("{sha}.png"));
        if !dest.exists() && fs::rename(&tmp, &dest).is_err() {
            fs::copy(&tmp, &dest).ok()?;
        }
        Some(sha)
    }
    .await;
    let _ = fs::remove_file(&tmp);
    match &res {
        Some(sha) => mmcl_log::std(&tf!("log.mrpackImporter.stagedIcon", sha)),
        None => mmcl_log::std(&tf!("log.mrpackImporter.noIconStaged", icon)),
    }
    res
}

/// Extracts `overrides/` then `client-overrides/` into `pack_root`; returns local-only mod
/// entries for jars placed directly in `mods/`.
pub fn extract_overrides<R: Read + Seek>(
    zip: &mut ::zip::ZipArchive<R>,
    pack_root: &Path,
) -> Result<Vec<Value>> {
    let mut entries = Vec::new();
    for (prefix, server) in [("overrides/", true), ("client-overrides/", false)] {
        let mut jars: Vec<String> = Vec::new();
        let tmp = pack_root.join(format!(".import-{}", uuid::Uuid::new_v4()));
        let res = crate::ziputil::extract_bounded(
            zip,
            &tmp,
            // Only the override folder, and within it only what a pack may place in the pack
            // root (no dot-names or launcher-filled folders such as bin or libraries).
            |n| {
                n.strip_prefix(prefix)
                    .is_none_or(|rest| !crate::pack_path::is_pack_writable(rest))
            },
            |n| {
                if let Some(rest) = n.strip_prefix(prefix).and_then(|r| r.strip_prefix("mods/"))
                    && !rest.contains('/')
                    && rest.to_lowercase().ends_with(".jar")
                {
                    jars.push(rest.to_string());
                }
            },
        );
        let moved =
            res.and_then(|_| merge_tree(&tmp.join(prefix.trim_end_matches('/')), pack_root));
        let _ = fs::remove_dir_all(&tmp);
        moved.map_err(|e| {
            ModpackError::Import(tf!(
                "mrpackImporter.error.failed",
                "overrides",
                e.to_string()
            ))
        })?;
        for j in jars {
            let name = j
                .strip_suffix(".jar")
                .or_else(|| j.strip_suffix(".JAR"))
                .unwrap_or(&j)
                .to_string();
            entries.push(entry(&name, "", &j, None, true, server));
        }
    }
    Ok(entries)
}

/// Moves every file under `src` into `dest` (replacing), creating folders.
fn merge_tree(src: &Path, dest: &Path) -> std::io::Result<()> {
    if !src.is_dir() {
        return Ok(());
    }
    for e in walkdir::WalkDir::new(src).min_depth(1) {
        let e = e.map_err(std::io::Error::other)?;
        let rel = e.path().strip_prefix(src).map_err(std::io::Error::other)?;
        let target = dest.join(rel);
        if e.file_type().is_dir() {
            fs::create_dir_all(&target)?;
        } else if e.file_type().is_file() {
            if let Some(p) = target.parent() {
                fs::create_dir_all(p)?;
            }
            if fs::rename(e.path(), &target).is_err() {
                fs::copy(e.path(), &target)?;
            }
        }
    }
    Ok(())
}

/// Builds the manifest object (no network: the installer hash and logo sha are passed in).
pub fn build_manifest(
    index: &ModrinthIndex,
    mc: &str,
    loader_key: &str,
    logo: Option<(&str, &str)>,
    installer_hash: &str,
    override_mods: Vec<Value>,
) -> Value {
    let loader_type = loader_key_to_type(loader_key);
    let loader_version = index.dep(loader_key).unwrap_or("");
    let installer_url = loader_installer_url(loader_type, mc, loader_version);
    let mut m = Map::new();
    m.insert("packName".into(), mrpack_pack_name(index).into());
    m.insert(
        "packVersion".into(),
        normalize_imported_version(index.version_id.as_deref()).into(),
    );
    m.insert("packURL".into(), "https://modrinth.com/".into());
    m.insert("packMinRAMGB".into(), "4".into());
    match logo {
        Some((url, sha)) => {
            m.insert("packLogoSha1".into(), sha.into());
            m.insert("packLogoURL".into(), url.into());
        }
        None => {
            m.insert("packLogoURL".into(), BUNDLED_LOGO_URL.into());
        }
    }
    m.insert("packBackgroundURL".into(), BUNDLED_BACKGROUND_URL.into());
    m.insert("packModLoader".into(), loader_type.into());
    m.insert("packModLoaderURL".into(), installer_url.into());
    m.insert("packModLoaderHash".into(), installer_hash.into());
    m.insert("packForgeURL".into(), "".into());
    m.insert("packForgeHash".into(), "".into());
    m.insert("packMinecraftVersion".into(), mc.into());
    m.insert("packScanExclusions".into(), Value::Array(Vec::new()));
    m.insert("packScanAcknowledgements".into(), Value::Array(Vec::new()));
    let [mut mods, configs, rps, shaders] = build_file_lists(index);
    mods.extend(override_mods);
    m.insert("packMods".into(), Value::Array(mods));
    m.insert("packConfigs".into(), Value::Array(configs));
    m.insert("packResourcePacks".into(), Value::Array(rps));
    m.insert("packShaderPacks".into(), Value::Array(shaders));
    m.insert("packInitialFiles".into(), Value::Array(Vec::new()));
    Value::Object(m)
}

/// A `.mrpack` read and checked but not written out yet: the import-confirm step between
/// [`prepare_mrpack`] / [`prepare_mrpack_file`] and [`finish_mrpack`] (Java's
/// `MCLauncherImportConfirmDialog` sat between `importMrpack` and the install). Nothing is in the
/// pack folder or the imported-manifests folder yet. Dropping it (or [`PreparedMrpack::discard`])
/// deletes a downloaded archive.
#[derive(Debug)]
pub struct PreparedMrpack {
    /// The parsed `modrinth.index.json` (the file list with sizes).
    pub index: ModrinthIndex,
    /// The Minecraft version (`dependencies.minecraft`).
    pub mc_version: String,
    /// The loader dependency key (`forge`, `neoforge`, `fabric-loader`).
    pub loader_key: String,
    /// `forge` / `neoforge` / `fabric`.
    pub loader_type: &'static str,
    /// The loader version.
    pub loader_version: String,
    installer_hash: String,
    logo_sha: Option<String>,
    icon_url: Option<String>,
    slug: Option<String>,
    mrpack: PathBuf,
    /// The archive is a download of ours and is deleted with this value.
    owned: bool,
    /// The override files the archive carries, as [`override_contents`] lists them.
    overrides: Vec<ContentFile>,
}

/// The pack name an imported `.mrpack` gets: the index's name, or `Imported Modrinth Pack` when
/// it has none or one that cannot name a pack.
fn mrpack_pack_name(index: &ModrinthIndex) -> String {
    index
        .name
        .clone()
        .filter(|n| mmcl_manifest::is_usable_pack_name(n))
        .unwrap_or_else(|| "Imported Modrinth Pack".into())
}

impl PreparedMrpack {
    /// The pack name the manifest will carry (`Imported Modrinth Pack` when the index has none).
    pub fn pack_name(&self) -> String {
        mrpack_pack_name(&self.index)
    }

    /// The pack version the manifest will carry ([`normalize_imported_version`]).
    pub fn pack_version(&self) -> String {
        normalize_imported_version(self.index.version_id.as_deref())
    }

    /// The file name under `imported-manifests/` this import's manifest is written to.
    pub fn manifest_file_name(&self) -> String {
        format!(
            "modrinth-{}-{}.json",
            sanitize_file_part(self.slug.as_deref(), "imported"),
            sanitize_file_part(self.index.version_id.as_deref(), "unknown")
        )
    }

    /// Everything finishing this import installs: the index's downloads, then the archive's
    /// override files, with the download hosts.
    pub fn contents(&self) -> Contents {
        let mut c = index_contents(&self.index);
        c.files.extend(self.overrides.iter().cloned());
        c
    }

    /// The `.mrpack` on disk.
    pub fn archive(&self) -> &Path {
        &self.mrpack
    }

    /// Throws the prepared import away (a downloaded archive is deleted).
    pub fn discard(self) {
        mmcl_log::std(&tf!("log.mrpackImporter.discarded", self.pack_name()));
    }
}

impl Drop for PreparedMrpack {
    fn drop(&mut self) {
        if self.owned {
            let _ = fs::remove_file(&self.mrpack);
        }
    }
}

/// Reads and checks a local `.mrpack` without writing anything into the launcher's folders:
/// the index, the supported loader, the versions, the loader installer's SHA-1 (downloaded for
/// Forge / NeoForge) and the staged project icon. `slug` names the manifest file later;
/// `icon_url` (https) becomes the logo.
pub async fn prepare_mrpack_file(
    paths: &DataPaths,
    http: &dyn PackHttp,
    mrpack: &Path,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<PreparedMrpack> {
    prepare_inner(paths, http, mrpack.to_path_buf(), false, slug, icon_url).await
}

async fn prepare_inner(
    paths: &DataPaths,
    http: &dyn PackHttp,
    mrpack: PathBuf,
    owned: bool,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<PreparedMrpack> {
    // Built first, so an owned download is deleted on every early return.
    let mut prepared = PreparedMrpack {
        index: ModrinthIndex::default(),
        mc_version: String::new(),
        loader_key: String::new(),
        loader_type: "forge",
        loader_version: String::new(),
        installer_hash: String::new(),
        logo_sha: None,
        icon_url: icon_url.map(str::to_string),
        slug: slug.map(str::to_string),
        mrpack,
        owned,
        overrides: Vec::new(),
    };
    let fail = |e: &dyn std::fmt::Display| {
        ModpackError::Import(tf!("mrpackImporter.error.readIndexFailed", e.to_string()))
    };
    let text = {
        let mut zip = ::zip::ZipArchive::new(File::open(&prepared.mrpack).map_err(|e| fail(&e))?)
            .map_err(|e| fail(&e))?;
        let mut f = zip
            .by_name("modrinth.index.json")
            .map_err(|_| ModpackError::Import(t!("mrpackImporter.error.notMrpack").into_owned()))?;
        let mut s = String::new();
        (&mut f)
            .take(mmcl_net::MANIFEST_MAX_BYTES)
            .read_to_string(&mut s)
            .map_err(|e| fail(&e))?;
        drop(f);
        prepared.overrides = override_contents(&mut zip);
        s
    };
    let index = ModrinthIndex::parse(&text)
        .ok_or_else(|| ModpackError::Import(t!("mrpackImporter.error.notMrpack").into_owned()))?;
    mmcl_log::std(&tf!(
        "log.mrpackImporter.parsed",
        index.name.clone().unwrap_or_default(),
        index.version_id.clone().unwrap_or_default(),
        index.files.len().to_string()
    ));
    let Some(loader_key) = index.pick_loader().map(str::to_string) else {
        mmcl_log::std(&tf!(
            "log.mrpackImporter.unsupportedLoader",
            format!("{:?}", index.dependencies)
        ));
        return Err(ModpackError::Import(
            t!("mrpackImporter.error.unsupportedLoader").into_owned(),
        ));
    };
    let mc = index
        .dep("minecraft")
        .filter(|v| is_safe_version(v))
        .map(str::to_string)
        .ok_or_else(|| ModpackError::Import(t!("mrpackImporter.error.noMcVersion").into_owned()))?;
    // Both versions are spliced into loader download URLs: only plain version text may reach
    // them (no `/`, `?`, `#` or `..` steering the request elsewhere on the host).
    if !index.dep(&loader_key).is_some_and(is_safe_version) {
        return Err(ModpackError::Import(
            t!("mrpackImporter.error.unsupportedLoader").into_owned(),
        ));
    }
    let loader_type = loader_key_to_type(&loader_key);
    let loader_version = index.dep(&loader_key).unwrap_or("").to_string();
    mmcl_log::std(&tf!(
        "log.mrpackImporter.target",
        &mc,
        loader_type,
        &loader_version
    ));
    let installer_hash = if loader_type == "fabric" {
        String::new()
    } else {
        let url = loader_installer_url(loader_type, &mc, &loader_version);
        installer_sha1(http, &url).await.ok_or_else(|| {
            ModpackError::Import(tf!(
                "mrpackImporter.error.installerFetchFailed",
                loader_type,
                &url
            ))
        })?
    };
    prepared.logo_sha = stage_logo(paths, http, icon_url).await;
    prepared.index = index;
    prepared.mc_version = mc;
    prepared.loader_key = loader_key;
    prepared.loader_type = loader_type;
    prepared.loader_version = loader_version;
    prepared.installer_hash = installer_hash;
    Ok(prepared)
}

/// Downloads a `.mrpack` (HTTPS, capped) into a temporary file and prepares it
/// ([`prepare_mrpack_file`]). The download is deleted with the result.
pub async fn prepare_mrpack(
    paths: &DataPaths,
    http: &dyn PackHttp,
    download_url: &str,
    hashes: &PublishedHashes,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<PreparedMrpack> {
    if download_url.trim().is_empty() {
        return Err(ModpackError::Import(
            t!("mrpackImporter.error.noUrl").into_owned(),
        ));
    }
    // Only from Modrinth's file host, and only with the digest the API published for it.
    check_api_file(download_url, hashes).map_err(ModpackError::Import)?;
    mmcl_log::std(&tf!(
        "log.mrpackImporter.starting",
        slug.unwrap_or(""),
        download_url
    ));
    let tmp = std::env::temp_dir().join(format!("mica-mrpack-{}.mrpack", uuid::Uuid::new_v4()));
    if let Err(e) = http
        .download_bounded(download_url, &tmp, MAX_MRPACK_BYTES)
        .await
    {
        let _ = fs::remove_file(&tmp);
        return Err(ModpackError::Import(tf!(
            "mrpackImporter.error.downloadFailed",
            e.to_string()
        )));
    }
    let (file, url, want) = (tmp.clone(), download_url.to_string(), hashes.clone());
    let checked = crate::managed::blocking(move || verify_download(&file, &url, &want))
        .await
        .unwrap_or_else(|e| Err(e.to_string()));
    if let Err(why) = checked {
        let _ = fs::remove_file(&tmp);
        mmcl_log::warn_silent(&why);
        return Err(ModpackError::Import(why));
    }
    prepare_inner(paths, http, tmp, true, slug, icon_url).await
}

/// Writes a prepared import out (no install): extracts `overrides/` and `client-overrides/`
/// into the pack folder and writes the translated manifest under `imported-manifests`.
pub async fn finish_mrpack(paths: &DataPaths, prepared: PreparedMrpack) -> Result<MrpackResult> {
    let pack_name = prepared.pack_name();
    let folder = alnum(&pack_name);
    // Extraction can be gigabytes of disk I/O: keep it off the async worker threads.
    let override_mods = if folder.is_empty() {
        Vec::new()
    } else {
        let root = paths.pack_install_dir(&folder);
        let archive = prepared.mrpack.clone();
        crate::managed::blocking(move || {
            let file = File::open(&archive).map_err(|e| {
                ModpackError::Import(tf!("mrpackImporter.error.readIndexFailed", e.to_string()))
            })?;
            let mut zip = ::zip::ZipArchive::new(file).map_err(|e| {
                ModpackError::Import(tf!("mrpackImporter.error.readIndexFailed", e.to_string()))
            })?;
            extract_overrides(&mut zip, &root)
        })
        .await??
    };
    let logo = match (&prepared.logo_sha, prepared.icon_url.as_deref()) {
        (Some(sha), Some(url)) => Some((url, sha.as_str())),
        _ => None,
    };
    let manifest = build_manifest(
        &prepared.index,
        &prepared.mc_version,
        &prepared.loader_key,
        logo,
        &prepared.installer_hash,
        override_mods,
    );
    let file = prepared.manifest_file_name();
    let path: PathBuf = write_imported_manifest(
        paths,
        &file,
        &mmcl_manifest::gson::to_compact_string(&manifest),
    )
    .map_err(|e| {
        ModpackError::Import(tf!(
            "mrpackImporter.error.writeManifestFailed",
            e.to_string()
        ))
    })?;
    mmcl_log::std(&tf!(
        "log.mrpackImporter.wroteManifest",
        path.display().to_string()
    ));
    let url = crate::fetch::path_to_file_url(&path);
    let mod_count = prepared.index.mod_count();
    mmcl_log::std(&tf!(
        "log.mrpackImporter.success",
        mod_count.to_string(),
        &url
    ));
    Ok(MrpackResult {
        local_manifest_url: url,
        index: prepared.index.clone(),
        mod_count,
    })
}

/// [`finish_mrpack`], then installs the result (the "Import" button of the confirm step).
pub async fn install_prepared_mrpack(
    manager: &Arc<ModPackManager>,
    prepared: PreparedMrpack,
) -> Result<MrpackResult> {
    super::ensure_folder_free(
        manager,
        &prepared.pack_name(),
        &prepared.manifest_file_name(),
    )?;
    let r = finish_mrpack(manager.paths(), prepared).await?;
    register(manager, &r.local_manifest_url).await?;
    Ok(r)
}

/// Imports a local `.mrpack` file (no install). `slug` names the manifest file; `icon_url`
/// (https) is staged as the logo.
pub async fn import_mrpack_file(
    paths: &DataPaths,
    http: &dyn PackHttp,
    mrpack: &Path,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<MrpackResult> {
    let prepared = prepare_mrpack_file(paths, http, mrpack, slug, icon_url).await?;
    finish_mrpack(paths, prepared).await
}

/// Downloads a `.mrpack` (from Modrinth's file host, capped, checked against `hashes`) and
/// imports it (no install).
pub async fn import_mrpack(
    paths: &DataPaths,
    http: &dyn PackHttp,
    download_url: &str,
    hashes: &PublishedHashes,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<MrpackResult> {
    let prepared = prepare_mrpack(paths, http, download_url, hashes, slug, icon_url).await?;
    finish_mrpack(paths, prepared).await
}

/// [`import_mrpack`], then installs the result.
pub async fn import_and_install_mrpack(
    manager: &Arc<ModPackManager>,
    download_url: &str,
    hashes: &PublishedHashes,
    slug: Option<&str>,
    icon_url: Option<&str>,
) -> Result<MrpackResult> {
    let http = manager.fetcher().http().clone();
    let prepared = prepare_mrpack(
        manager.paths(),
        http.as_ref(),
        download_url,
        hashes,
        slug,
        icon_url,
    )
    .await?;
    install_prepared_mrpack(manager, prepared).await
}

/// Imports a local `.mrpack` file and installs the result, refusing it before anything is
/// extracted when its folder belongs to another installed pack.
pub async fn import_and_install_mrpack_file(
    manager: &Arc<ModPackManager>,
    mrpack: &Path,
) -> Result<MrpackResult> {
    let http = manager.fetcher().http().clone();
    let prepared = prepare_mrpack_file(manager.paths(), http.as_ref(), mrpack, None, None).await?;
    install_prepared_mrpack(manager, prepared).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::http::fake::FakeHttp;
    use crate::import::test_support::write_zip;

    const INDEX: &str = r#"{
      "formatVersion": 1, "game": "minecraft", "versionId": "v2.1", "name": "Fab Pack",
      "files": [
        {"path": "mods/sodium.jar", "hashes": {"sha1": "s1", "sha512": "x"}, "env": {"client": "required", "server": "unsupported"},
         "downloads": ["https://cdn.modrinth.com/sodium.jar"], "fileSize": 10},
        {"path": "config/sub/a.toml", "hashes": {"sha1": "s2"}, "downloads": ["https://cdn/a.toml"]},
        {"path": "resourcepacks/rp.zip", "hashes": {"sha1": "s3"}, "env": {"client": "optional", "server": "required"}, "downloads": ["https://cdn/rp.zip"]},
        {"path": "shaderpacks/sh.zip", "hashes": {"sha1": "s4"}, "downloads": ["https://cdn/sh.zip"]},
        {"path": "mods/serveronly.jar", "hashes": {"sha1": "s5"}, "env": {"client": "unsupported"}, "downloads": ["https://cdn/so.jar"]},
        {"path": "mods/nosha.jar", "hashes": {}, "downloads": ["https://cdn/n.jar"]},
        {"path": "odd/thing.jar", "hashes": {"sha1": "s6"}, "downloads": ["https://cdn/t.jar"]},
        null
      ],
      "dependencies": {"minecraft": "1.21.5", "fabric-loader": "0.16.10"}
    }"#;

    #[test]
    fn only_plain_versions_reach_loader_urls() {
        for ok in [
            "1.21.5",
            "0.16.10",
            "47.3.0",
            "1.20.1-47.3.0",
            "21.1.0-beta",
            "1.0+build.3",
        ] {
            assert!(is_safe_version(ok), "{ok}");
        }
        for bad in [
            "",
            ".",
            "..",
            "../x",
            "1.0/../../a",
            "1.0?x=1",
            "1.0#f",
            "a b",
            "1.0%2f",
        ] {
            assert!(!is_safe_version(bad), "{bad}");
        }
    }

    #[test]
    fn prefix_match_never_splits_a_character() {
        // The Kelvin sign (3 bytes) lowercases to an ASCII `k`; slicing a lowercased copy's
        // offsets into the original used to panic on such a path.
        let tricky = "resourcepac\u{212A}s/x.zip";
        assert_eq!(strip_prefix_ci(tricky, "resourcepacks/"), None);
        assert_eq!(strip_prefix_ci("Mods/a.jar", "mods/"), Some("a.jar"));
        assert_eq!(strip_prefix_ci("mods/", "mods/"), None);
        assert_eq!(strip_prefix_ci("m\u{e9}", "mods/"), None);
        let idx = ModrinthIndex {
            files: vec![IndexFile {
                path: Some(tricky.into()),
                sha1: Some("aa".into()),
                downloads: vec!["https://cdn/x.zip".into()],
                ..Default::default()
            }],
            ..Default::default()
        };
        let [mods, ..] = build_file_lists(&idx);
        assert_eq!(mods.len(), 1, "falls back to a mod named by its file name");
    }

    #[test]
    fn version_normalisation() {
        assert_eq!(normalize_imported_version(Some("v43")), "43");
        assert_eq!(normalize_imported_version(Some("V2.1.0")), "2.1.0");
        assert_eq!(
            normalize_imported_version(Some("vintage-1.0")),
            "vintage-1.0"
        );
        assert_eq!(normalize_imported_version(None), "1.0.0");
    }

    #[test]
    fn index_to_manifest() {
        let idx = ModrinthIndex::parse(INDEX).unwrap();
        assert_eq!(idx.pick_loader(), Some("fabric-loader"));
        assert_eq!(idx.mod_count(), 3);
        let m = build_manifest(&idx, "1.21.5", "fabric-loader", None, "", vec![]);
        let pm = mmcl_manifest::PackManifest::from_value(&m).unwrap();
        assert_eq!(pm.pack_version.as_deref(), Some("2.1"));
        assert_eq!(pm.mod_loader_type(), "fabric");
        assert_eq!(
            pm.mod_loader_url(),
            Some("https://meta.fabricmc.net/v2/versions/loader/1.21.5/0.16.10/profile/json")
        );
        let mods: Vec<&str> = pm
            .mods()
            .iter()
            .map(|f| f.local.as_deref().unwrap())
            .collect();
        assert_eq!(mods, ["sodium.jar", "thing.jar"]);
        assert!(pm.mods()[0].client_req && !pm.mods()[0].server_req);
        assert_eq!(pm.configs()[0].local.as_deref(), Some("sub/a.toml"));
        assert!(pm.resource_packs()[0].server_req);
        assert_eq!(pm.shader_packs().len(), 1);
        assert!(!pm.has_custom_logo());
    }

    #[tokio::test]
    async fn imports_a_local_mrpack_with_overrides() {
        let d = tempfile::tempdir().unwrap();
        let paths = DataPaths::at_root(d.path().join("root"), mmcl_core::GameMode::Client);
        let f = d.path().join("p.mrpack");
        write_zip(
            &f,
            &[
                ("modrinth.index.json", INDEX.as_bytes()),
                ("overrides/config/extra.cfg", b"cfg"),
                ("overrides/mods/bundled.jar", b"jar"),
                ("client-overrides/options.txt", b"opts"),
                ("overrides/../../escape.txt", b"bad"),
            ],
        );
        let http = FakeHttp::new();
        let e = import_mrpack_file(&paths, http.as_ref(), &f, Some("fab"), None).await;
        // The escaping override entry is refused, and nothing is written.
        assert!(e.is_err());
        assert!(!d.path().join("root/installs/FabPack/escape.txt").exists());
        write_zip(
            &f,
            &[
                ("modrinth.index.json", INDEX.as_bytes()),
                ("overrides/config/extra.cfg", b"cfg"),
                ("overrides/mods/bundled.jar", b"jar"),
                ("client-overrides/options.txt", b"opts"),
                ("overrides/libraries/x/y.jar", b"lib"),
                ("overrides/bin/minecraft.jar", b"mc"),
                ("client-overrides/.verify_state.json", b"{}"),
                ("overrides/.Audit_Log.", b"x"),
            ],
        );
        let r = import_mrpack_file(&paths, http.as_ref(), &f, Some("fab"), None)
            .await
            .unwrap();
        let root = paths.pack_install_dir("FabPack");
        for owned in ["libraries", "bin", ".verify_state.json", ".audit_log"] {
            assert!(!root.join(owned).exists(), "{owned}");
        }
        assert_eq!(fs::read(root.join("config/extra.cfg")).unwrap(), b"cfg");
        assert_eq!(fs::read(root.join("options.txt")).unwrap(), b"opts");
        assert!(root.join("mods/bundled.jar").is_file());
        let path = crate::fetch::file_url_to_path(&r.local_manifest_url).unwrap();
        assert!(path.ends_with("modrinth-fab-v2.1.json"));
        let pm = mmcl_manifest::PackManifest::parse(&fs::read_to_string(&path).unwrap()).unwrap();
        let bundled = pm
            .mods()
            .iter()
            .find(|m| m.local.as_deref() == Some("bundled.jar"))
            .unwrap();
        assert!(bundled.is_local_only() && bundled.client_req && bundled.server_req);
    }

    #[tokio::test]
    async fn a_modrinth_download_must_come_from_its_file_host_and_match_the_api_hash() {
        let d = tempfile::tempdir().unwrap();
        let paths = DataPaths::at_root(d.path().join("root"), mmcl_core::GameMode::Client);
        let bytes =
            crate::import::test_support::zip_bytes(&[("modrinth.index.json", INDEX.as_bytes())]);
        let http = FakeHttp::new();
        let good = PublishedHashes {
            sha512: None,
            sha1: Some(mmcl_util::hash::sha1_hex(&bytes)),
        };
        let elsewhere = "https://files.example/fab.mrpack";
        http.body(elsewhere, bytes.clone());
        assert!(
            prepare_mrpack(&paths, http.as_ref(), elsewhere, &good, None, None)
                .await
                .is_err(),
            "only Modrinth's file host"
        );
        let url = "https://cdn.modrinth.com/data/x/fab.mrpack";
        http.body(url, bytes.clone());
        let none = PublishedHashes::default();
        assert!(
            prepare_mrpack(&paths, http.as_ref(), url, &none, None, None)
                .await
                .is_err(),
            "no published digest"
        );
        let wrong = PublishedHashes {
            sha512: Some("00".repeat(64)),
            sha1: good.sha1.clone(),
        };
        let e = prepare_mrpack(&paths, http.as_ref(), url, &wrong, None, None)
            .await
            .unwrap_err();
        assert!(e.to_string().contains(url), "{e}");
        assert!(
            prepare_mrpack(&paths, http.as_ref(), url, &good, None, None)
                .await
                .is_ok()
        );
    }

    #[test]
    fn only_the_modrinth_file_host_is_accepted() {
        use super::super::modrinth::is_file_host_url;
        assert!(is_file_host_url("https://cdn.modrinth.com/data/a/b.jar"));
        assert!(is_file_host_url("https://CDN.modrinth.com/x"));
        for bad in [
            "http://cdn.modrinth.com/x",
            "https://cdn.modrinth.com.evil.example/x",
            "https://user@cdn.modrinth.com/x",
            "https://cdn.modrinth.com:8443/x",
            "https://evil.example/cdn.modrinth.com/x",
            "not a url",
        ] {
            assert!(!is_file_host_url(bad), "{bad}");
        }
    }

    #[tokio::test]
    async fn a_prepared_import_writes_nothing_until_it_is_finished() {
        let d = tempfile::tempdir().unwrap();
        let paths = DataPaths::at_root(d.path().join("root"), mmcl_core::GameMode::Client);
        let bytes = crate::import::test_support::zip_bytes(&[
            ("modrinth.index.json", INDEX.as_bytes()),
            ("overrides/config/extra.cfg", b"cfg"),
            ("overrides/mods/bundled.jar", b"jar"),
            ("overrides/bin/minecraft.jar", b"mc"),
        ]);
        let http = FakeHttp::new();
        let url = "https://cdn.modrinth.com/data/x/fab.mrpack";
        let hashes = PublishedHashes {
            sha512: None,
            sha1: Some(mmcl_util::hash::sha1_hex(&bytes)),
        };
        http.body(url, bytes);
        let p = prepare_mrpack(&paths, http.as_ref(), url, &hashes, Some("fab"), None)
            .await
            .unwrap();
        assert_eq!(p.pack_name(), "Fab Pack");
        assert_eq!(p.pack_version(), "2.1");
        assert_eq!(p.mc_version, "1.21.5");
        assert_eq!(p.loader_type, "fabric");
        assert_eq!(p.loader_version, "0.16.10");
        assert_eq!(p.index.files.len(), 7);
        // The confirmation lists what finishing installs, by the importer's own rules.
        let c = p.contents();
        let listed: Vec<(&str, bool)> = c
            .files
            .iter()
            .map(|f| (f.path.as_str(), f.from_archive))
            .collect();
        assert_eq!(
            listed,
            [
                ("mods/sodium.jar", false),
                ("config/sub/a.toml", false),
                ("resourcepacks/rp.zip", false),
                ("shaderpacks/sh.zip", false),
                ("mods/thing.jar", false),
                ("config/extra.cfg", true),
                ("mods/bundled.jar", true),
            ]
        );
        assert_eq!(c.hosts, ["cdn", "cdn.modrinth.com"]);
        let archive = p.archive().to_path_buf();
        assert!(archive.is_file());
        let root = paths.pack_install_dir("FabPack");
        assert!(!root.exists(), "nothing extracted before the confirm");
        assert!(!paths.imported_manifests_dir().exists());
        p.discard();
        assert!(!archive.exists(), "a discarded download is deleted");

        let p = prepare_mrpack(&paths, http.as_ref(), url, &hashes, Some("fab"), None)
            .await
            .unwrap();
        let archive = p.archive().to_path_buf();
        let r = finish_mrpack(&paths, p).await.unwrap();
        assert_eq!(fs::read(root.join("config/extra.cfg")).unwrap(), b"cfg");
        assert!(r.local_manifest_url.ends_with("modrinth-fab-v2.1.json"));
        assert!(
            !archive.exists(),
            "the download goes once it is written out"
        );

        // A local file is the caller's: preparing and dropping it keeps it.
        let f = d.path().join("local.mrpack");
        write_zip(&f, &[("modrinth.index.json", INDEX.as_bytes())]);
        drop(
            prepare_mrpack_file(&paths, http.as_ref(), &f, None, None)
                .await
                .unwrap(),
        );
        assert!(f.is_file());
    }

    #[tokio::test]
    async fn forge_pack_needs_the_installer_hash() {
        let d = tempfile::tempdir().unwrap();
        let paths = DataPaths::at_root(d.path(), mmcl_core::GameMode::Client);
        let f = d.path().join("p.mrpack");
        let idx = r#"{"name":"F","versionId":"1","files":[],"dependencies":{"minecraft":"1.20.1","forge":"47.3.0"}}"#;
        write_zip(&f, &[("modrinth.index.json", idx.as_bytes())]);
        let http = FakeHttp::new();
        assert!(
            import_mrpack_file(&paths, http.as_ref(), &f, None, None)
                .await
                .is_err()
        );
        let url = loader_installer_url("forge", "1.20.1", "47.3.0");
        http.body(&url, b"installer".to_vec());
        let r = import_mrpack_file(&paths, http.as_ref(), &f, None, None)
            .await
            .unwrap();
        let body =
            fs::read_to_string(crate::fetch::file_url_to_path(&r.local_manifest_url).unwrap())
                .unwrap();
        assert!(body.contains(&mmcl_util::hash::sha1_hex(b"installer")));
        // Unsupported loader / missing MC version.
        write_zip(
            &f,
            &[(
                "modrinth.index.json",
                br#"{"dependencies":{"minecraft":"1.20.1","quilt-loader":"1"}}"#,
            )],
        );
        assert!(
            import_mrpack_file(&paths, http.as_ref(), &f, None, None)
                .await
                .is_err()
        );
        write_zip(&f, &[("other.json", b"{}")]);
        assert!(
            import_mrpack_file(&paths, http.as_ref(), &f, None, None)
                .await
                .is_err()
        );
    }
}
