// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! What an import will put in the pack folder, for its confirmation: every file it downloads
//! or copies out of the archive or folder, where it goes, and the hosts the downloads come
//! from. Each importer lists its files with the same rules it installs them by, so the
//! confirmation shows what is installed.

use std::collections::BTreeSet;
use std::fs::File;
use std::io;
use std::path::Path;

use mmcl_manifest::{ManifestFile, PackManifest};

/// The pack folder a file lands in.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum ContentKind {
    Mod,
    Config,
    ResourcePack,
    ShaderPack,
    Other,
}

impl ContentKind {
    /// The kind of a pack-relative path, by its first folder (any case).
    pub fn of_path(rel: &str) -> ContentKind {
        let rel = rel.replace('\\', "/");
        let first = rel.split('/').next().unwrap_or("");
        if !rel.contains('/') {
            return ContentKind::Other;
        }
        match first.to_ascii_lowercase().as_str() {
            "mods" => ContentKind::Mod,
            "config" => ContentKind::Config,
            "resourcepacks" => ContentKind::ResourcePack,
            "shaderpacks" => ContentKind::ShaderPack,
            _ => ContentKind::Other,
        }
    }
}

/// One file an import installs.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ContentFile {
    /// Where it goes, relative to the pack folder (`mods/sodium.jar`).
    pub path: String,
    /// The name it is installed under.
    pub file_name: String,
    /// Its size in bytes, when known (0 otherwise).
    pub size: u64,
    pub kind: ContentKind,
    /// `true` for a file copied out of the imported archive or folder (not downloaded, so no
    /// hash from an index vouches for it).
    pub from_archive: bool,
}

impl ContentFile {
    pub fn new(path: &str, size: u64, from_archive: bool) -> ContentFile {
        let path = path.replace('\\', "/");
        ContentFile {
            file_name: path.rsplit('/').next().unwrap_or(&path).to_string(),
            kind: ContentKind::of_path(&path),
            size,
            from_archive,
            path,
        }
    }
}

/// Everything an import installs, and where the downloads come from.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Contents {
    pub files: Vec<ContentFile>,
    /// The hosts files are downloaded from, lower case, sorted (`?` for a URL with no host).
    pub hosts: Vec<String>,
}

impl Contents {
    /// Adds `other` after this one's files, merging the hosts.
    pub fn extend(&mut self, other: Contents) {
        self.files.extend(other.files);
        let mut hosts: BTreeSet<String> = self.hosts.drain(..).collect();
        hosts.extend(other.hosts);
        self.hosts = hosts.into_iter().collect();
    }
}

/// The host of a download URL, lower case; `?` when it has none.
pub fn host_of(url: &str) -> String {
    url::Url::parse(url.trim())
        .ok()
        .and_then(|u| u.host_str().map(str::to_ascii_lowercase))
        .unwrap_or_else(|| "?".into())
}

/// The files a pack manifest downloads (mods, configs, resource and shader packs, and the
/// initial files a pack may write) and their hosts, with the host of the loader installer.
pub fn of_manifest(pm: &PackManifest) -> Contents {
    let mut files = Vec::new();
    let mut hosts = BTreeSet::new();
    for loader in [
        pm.pack_forge_url.as_deref(),
        pm.pack_mod_loader_url.as_deref(),
    ]
    .into_iter()
    .flatten()
    .filter(|u| !u.trim().is_empty())
    {
        hosts.insert(host_of(loader));
    }
    let mut add = |list: &[ManifestFile], folder: &str| {
        for f in list {
            let Some(local) = f.local.as_deref().or(f.name.as_deref()) else {
                continue;
            };
            let path = if folder.is_empty() {
                local.to_string()
            } else {
                format!("{folder}/{local}")
            };
            if folder.is_empty() && !crate::pack_path::is_pack_writable(&path) {
                continue;
            }
            if let Some(remote) = f.remote.as_deref().filter(|r| !r.trim().is_empty()) {
                hosts.insert(host_of(remote));
                files.push(ContentFile::new(&path, 0, false));
            } else {
                files.push(ContentFile::new(&path, 0, true));
            }
        }
    };
    add(pm.mods(), "mods");
    add(pm.configs(), "config");
    add(pm.resource_packs(), "resourcepacks");
    add(pm.shader_packs(), "shaderpacks");
    add(pm.initial_files(), "");
    Contents {
        files,
        hosts: hosts.into_iter().collect(),
    }
}

/// The files of the zip at `path` an importer extracts: those `extracted(name)` accepts, where
/// `name` uses `/` separators, mapped to their pack-relative path by `target(name)`.
pub fn of_zip(path: &Path, extracted: impl Fn(&str) -> Option<String>) -> io::Result<Contents> {
    let mut zip = zip::ZipArchive::new(File::open(path)?).map_err(io::Error::other)?;
    let mut files = Vec::new();
    for i in 0..zip.len() {
        let Ok(e) = zip.by_index_raw(i) else {
            continue;
        };
        let Ok(name) = e.name() else {
            continue;
        };
        let name = name.replace('\\', "/");
        if name.ends_with('/') || crate::ziputil::is_launcher_state_file(&name) {
            continue;
        }
        if let Some(rel) = extracted(&name) {
            files.push(ContentFile::new(&rel, e.size(), true));
        }
    }
    Ok(Contents {
        files,
        hosts: Vec::new(),
    })
}

/// The files of a folder an importer copies whole (Prism / MultiMC): what
/// [`crate::import::prism::copy_tree_skip_bin`] copies.
pub fn of_folder(dir: &Path) -> Contents {
    let mut files = Vec::new();
    let walker = walkdir::WalkDir::new(dir)
        .min_depth(1)
        .into_iter()
        .filter_entry(|e| {
            !(e.depth() == 1
                && crate::pack_path::is_launcher_owned_name(&e.file_name().to_string_lossy()))
        });
    for e in walker.flatten() {
        if !e.file_type().is_file()
            || crate::ziputil::is_launcher_state_file(&e.file_name().to_string_lossy())
        {
            continue;
        }
        let Ok(rel) = e.path().strip_prefix(dir) else {
            continue;
        };
        let rel: Vec<String> = rel
            .components()
            .map(|c| c.as_os_str().to_string_lossy().into_owned())
            .collect();
        let size = e.metadata().map(|m| m.len()).unwrap_or(0);
        files.push(ContentFile::new(&rel.join("/"), size, true));
    }
    Contents {
        files,
        hosts: Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kinds_and_hosts() {
        assert_eq!(ContentKind::of_path("Mods/a.jar"), ContentKind::Mod);
        assert_eq!(ContentKind::of_path("config\\x.cfg"), ContentKind::Config);
        assert_eq!(ContentKind::of_path("options.txt"), ContentKind::Other);
        assert_eq!(ContentKind::of_path("mods"), ContentKind::Other);
        assert_eq!(host_of("https://CDN.Modrinth.com/x"), "cdn.modrinth.com");
        assert_eq!(host_of("not a url"), "?");
    }

    #[test]
    fn a_manifest_lists_its_downloads_and_hosts() {
        let pm = PackManifest::parse(
            r#"{"packName":"P","packMods":[{"name":"A","remote":"https://b.example/a.jar","local":"a.jar"},
               {"name":"L","local":"local.jar"}],
               "packForgeURL":"https://Maven.Example/forge.jar",
               "packConfigs":[{"name":"c","remote":"https://a.example/c.cfg","local":"sub/c.cfg"}],
               "packInitialFiles":[{"name":"o","remote":"https://a.example/o","local":"options.txt"},
               {"name":"x","remote":"https://evil.example/x","local":"bin/minecraft.jar"}]}"#,
        )
        .unwrap();
        let c = of_manifest(&pm);
        let paths: Vec<(&str, bool)> = c
            .files
            .iter()
            .map(|f| (f.path.as_str(), f.from_archive))
            .collect();
        assert_eq!(
            paths,
            [
                ("mods/a.jar", false),
                ("mods/local.jar", true),
                ("config/sub/c.cfg", false),
                ("options.txt", false)
            ]
        );
        assert_eq!(c.hosts, ["a.example", "b.example", "maven.example"]);
    }
}
