// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Import with confirmation (Java `MCLauncherGameLibraryGui.runModrinthImportFlow` +
//! `MCLauncherImportConfirmDialog`): prepare (download and read the archive, nothing installed),
//! show the preview, then commit (write out and install) or discard.

use std::path::Path;
use std::sync::atomic::Ordering;

use mmcl_modpack::import::contents::{ContentKind, Contents};
use mmcl_modpack::import::mrpack::PreparedMrpack;

use super::Engine;
use crate::error::{EngineError, EngineResult};
use crate::event::EngineEvent;
use crate::model::{
    ImportFileCategory, ImportFileView, ImportOutcome, ImportPreview, ImportPreviewSource,
    ImportRequest, ImportToken, ImportTotals, ModrinthProjectView, PackId,
};

/// How many prepared imports are kept; preparing one more drops the oldest.
pub(crate) const MAX_PREPARED_IMPORTS: usize = 8;

/// An import waiting for its confirmation.
pub(crate) enum PendingImport {
    /// A read `.mrpack` (Modrinth project or local file).
    Mrpack(Box<PreparedMrpack>),
    /// A source installed only on confirm (Mica URL, zip, manifest file, instance folder), with
    /// the SHA-256 of the manifest or file the confirmation was built from: the install is
    /// refused if what it reads then is different.
    Deferred(ImportRequest, Option<String>),
}

/// The rows of what an import installs, in the order the importer lists them.
pub(crate) fn file_views(contents: &Contents) -> Vec<ImportFileView> {
    contents
        .files
        .iter()
        .map(|f| ImportFileView {
            path: f.path.clone(),
            file_name: f.file_name.clone(),
            size: f.size,
            category: match f.kind {
                ContentKind::Mod => ImportFileCategory::Mod,
                ContentKind::Config => ImportFileCategory::Config,
                ContentKind::ResourcePack => ImportFileCategory::ResourcePack,
                ContentKind::ShaderPack => ImportFileCategory::ShaderPack,
                ContentKind::Other => ImportFileCategory::Other,
            },
            from_archive: f.from_archive,
        })
        .collect()
}

/// The preview of a prepared `.mrpack`.
pub(crate) fn mrpack_preview(
    token: ImportToken,
    source: ImportPreviewSource,
    p: &PreparedMrpack,
    icon_url: Option<&str>,
    source_label: String,
) -> ImportPreview {
    let contents = p.contents();
    let files = file_views(&contents);
    let totals = ImportTotals::of(&files);
    let some = |s: &str| Some(s.to_string()).filter(|s| !s.trim().is_empty());
    ImportPreview {
        token,
        source,
        has_details: true,
        pack_name: p.index.name.as_deref().and_then(some),
        pack_version: Some(p.pack_version()),
        minecraft_version: some(&p.mc_version),
        loader_type: some(p.loader_type),
        loader_version: some(&p.loader_version),
        summary: p.index.summary.as_deref().and_then(some),
        icon_url: icon_url.and_then(some),
        files,
        totals,
        hosts: contents.hosts,
        source_label,
    }
}

/// What was read of a source that is installed only on confirm: the files it installs and,
/// for a pack manifest, its name and versions.
#[derive(Default)]
pub(crate) struct DeferredDetails {
    pub contents: Contents,
    pub pack_name: Option<String>,
    pub pack_version: Option<String>,
    pub minecraft_version: Option<String>,
    /// The SHA-256 of what was read (the manifest, or the archive or manifest file).
    pub fingerprint: Option<String>,
}

impl DeferredDetails {
    /// The details of a pack manifest.
    pub fn of_manifest(pm: &mmcl_manifest::PackManifest) -> DeferredDetails {
        let some = |s: &Option<String>| s.clone().filter(|v| !v.trim().is_empty());
        DeferredDetails {
            contents: mmcl_modpack::import::contents::of_manifest(pm),
            pack_name: some(&pm.pack_name),
            pack_version: some(&pm.pack_version),
            minecraft_version: some(&pm.pack_minecraft_version),
            fingerprint: None,
        }
    }
}

/// The preview of a source installed only on confirm; `details` is what could be read of it
/// beforehand (`None`: nothing, and the dialog shows the source alone).
pub(crate) fn deferred_preview(
    token: ImportToken,
    request: &ImportRequest,
    details: Option<DeferredDetails>,
) -> ImportPreview {
    let (source, label) = match request {
        ImportRequest::Url(u) => (ImportPreviewSource::MicaUrl, u.trim().to_string()),
        ImportRequest::MrpackFile(p) => (ImportPreviewSource::MrpackFile, file_label(p)),
        ImportRequest::ZipFile(p) => (ImportPreviewSource::ZipFile, file_label(p)),
        ImportRequest::ManifestFile(p) => (ImportPreviewSource::ManifestFile, file_label(p)),
        ImportRequest::PrismInstance(p) => (ImportPreviewSource::PrismInstance, file_label(p)),
    };
    let has_details = details.is_some();
    let d = details.unwrap_or_default();
    let files = file_views(&d.contents);
    ImportPreview {
        token,
        source,
        has_details,
        pack_name: d.pack_name,
        pack_version: d.pack_version,
        minecraft_version: d.minecraft_version,
        loader_type: None,
        loader_version: None,
        summary: None,
        icon_url: None,
        totals: ImportTotals::of(&files),
        files,
        hosts: d.contents.hosts,
        source_label: label,
    }
}

fn file_label(p: &Path) -> String {
    p.file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| p.display().to_string())
}

impl Engine {
    fn store_prepared(&self, pending: PendingImport) -> ImportToken {
        let token = ImportToken(self.inner.next_import.fetch_add(1, Ordering::Relaxed));
        let mut map = self.inner.prepared_imports.lock();
        map.insert(token.0, pending);
        while map.len() > MAX_PREPARED_IMPORTS {
            let Some(oldest) = map.keys().next().copied() else {
                break;
            };
            // Dropping a prepared `.mrpack` deletes its download.
            map.remove(&oldest);
        }
        token
    }

    fn next_import_token(&self) -> ImportToken {
        ImportToken(self.inner.next_import.load(Ordering::Relaxed))
    }

    /// Step one of a Modrinth import with confirmation: downloads the project's `.mrpack`,
    /// reads its index, checks the loader and versions and fetches the loader installer's
    /// hash, without installing or writing into the library. Show the returned preview, then
    /// [`Engine::commit_import`] or [`Engine::discard_import`].
    pub async fn prepare_modrinth(
        &self,
        project: &ModrinthProjectView,
    ) -> EngineResult<ImportPreview> {
        let dl = project.mrpack_url.as_deref().ok_or_else(|| {
            EngineError::Other(mmcl_i18n::tf!(
                "engine.error.modrinthProjectNotFound",
                project.slug.as_str()
            ))
        })?;
        let slug = Some(project.slug.as_str()).filter(|s| !s.trim().is_empty());
        let http = self.inner.http.clone();
        let prepared = mmcl_modpack::import::mrpack::prepare_mrpack(
            &self.inner.paths,
            http.as_ref(),
            dl,
            &project.mrpack_hashes(),
            slug,
            project.icon_url.as_deref(),
        )
        .await?;
        let label = project
            .title
            .clone()
            .filter(|t| !t.trim().is_empty())
            .unwrap_or_else(|| project.slug.clone());
        Ok(self.keep_mrpack(
            ImportPreviewSource::ModrinthProject,
            prepared,
            project.icon_url.as_deref(),
            label,
        ))
    }

    fn keep_mrpack(
        &self,
        source: ImportPreviewSource,
        prepared: PreparedMrpack,
        icon_url: Option<&str>,
        label: String,
    ) -> ImportPreview {
        let mut preview =
            mrpack_preview(self.next_import_token(), source, &prepared, icon_url, label);
        mmcl_log::std(&mmcl_i18n::tf!(
            "log.engine.import.prepared",
            prepared.pack_name(),
            preview.totals.file_count().to_string()
        ));
        preview.token = self.store_prepared(PendingImport::Mrpack(Box::new(prepared)));
        preview
    }

    /// Step one of any import with confirmation. A Modrinth URL is previewed and prepared
    /// ([`Engine::preview_modrinth`] + [`Engine::prepare_modrinth`]) and a `.mrpack` file is
    /// read, both with the full file list; CurseForge / Technic URLs are refused as in
    /// [`Engine::import`]; other sources (a Mica URL, zip, manifest file, instance folder) are
    /// only read on confirm, so their preview has `has_details == false`.
    pub async fn prepare_import(&self, request: ImportRequest) -> EngineResult<ImportPreview> {
        use mmcl_modpack::import;
        match &request {
            ImportRequest::Url(u) => {
                let c = import::classify(Some(u));
                match c.source {
                    import::ImportSource::Modrinth => {
                        let project = self.preview_modrinth(u).await?.ok_or_else(|| {
                            EngineError::Other(mmcl_i18n::tf!(
                                "engine.error.modrinthProjectNotFound",
                                c.slug.as_deref().unwrap_or_default()
                            ))
                        })?;
                        return self.prepare_modrinth(&project).await;
                    }
                    import::ImportSource::CurseForge => {
                        return Err(EngineError::Other(
                            mmcl_i18n::t!("dialog.import.curseforge.header").into_owned(),
                        ));
                    }
                    import::ImportSource::Technic => {
                        return Err(EngineError::Other(
                            mmcl_i18n::t!("dialog.import.technic.header").into_owned(),
                        ));
                    }
                    import::ImportSource::Mica | import::ImportSource::Unknown => {}
                }
            }
            ImportRequest::MrpackFile(p) => {
                let http = self.inner.http.clone();
                let prepared = import::mrpack::prepare_mrpack_file(
                    &self.inner.paths,
                    http.as_ref(),
                    p,
                    None,
                    None,
                )
                .await?;
                return Ok(self.keep_mrpack(
                    ImportPreviewSource::MrpackFile,
                    prepared,
                    None,
                    file_label(p),
                ));
            }
            _ => {}
        }
        let details = self.read_deferred(&request).await;
        let fingerprint = details.as_ref().and_then(|d| d.fingerprint.clone());
        let preview = deferred_preview(self.next_import_token(), &request, details);
        let token = self.store_prepared(PendingImport::Deferred(request, fingerprint));
        Ok(ImportPreview { token, ..preview })
    }

    /// What can be read of a source installed only on confirm, without installing it: a pack
    /// manifest's downloads and name, an archive's or instance folder's files. `None` when it
    /// cannot be read (the import itself then reports why).
    async fn read_deferred(&self, request: &ImportRequest) -> Option<DeferredDetails> {
        use mmcl_modpack::import;
        let request = request.clone();
        match request {
            ImportRequest::Url(u) => {
                let pack = self.inner.packs.fetcher().get(u.trim(), false).await;
                (!pack.is_failed_load()).then(|| DeferredDetails {
                    fingerprint: pack.manifest_sha256().map(str::to_string),
                    ..DeferredDetails::of_manifest(pack.manifest())
                })
            }
            ImportRequest::MrpackFile(_) => None,
            other => tokio::task::spawn_blocking(move || match other {
                ImportRequest::ZipFile(p) => {
                    import::zip::zip_contents(&p)
                        .ok()
                        .map(|contents| DeferredDetails {
                            contents,
                            fingerprint: mmcl_util::hash::file_sha256(&p),
                            ..Default::default()
                        })
                }
                ImportRequest::ManifestFile(p) => {
                    import::mmcjson::read_mmcjson(&p).map(|pm| DeferredDetails {
                        fingerprint: mmcl_util::hash::file_sha256(&p),
                        ..DeferredDetails::of_manifest(&pm)
                    })
                }
                ImportRequest::PrismInstance(p) => Some(DeferredDetails {
                    contents: import::prism::instance_contents(&p),
                    ..Default::default()
                }),
                ImportRequest::Url(_) | ImportRequest::MrpackFile(_) => None,
            })
            .await
            .ok()
            .flatten(),
        }
    }

    /// Installs a source read only on confirm, refusing it when the manifest or file is no
    /// longer the one the confirmation was built from.
    async fn commit_deferred(
        &self,
        request: ImportRequest,
        fingerprint: Option<String>,
    ) -> EngineResult<ImportOutcome> {
        let Some(want) = fingerprint else {
            return self.import(request).await;
        };
        match &request {
            ImportRequest::Url(u) => {
                let pack = self
                    .inner
                    .packs
                    .install_by_url_expecting(u.trim(), Some(&want))
                    .await?;
                self.emit(EngineEvent::PacksChanged);
                Ok(ImportOutcome {
                    pack: PackId::of(&pack),
                    mod_count: None,
                })
            }
            ImportRequest::ZipFile(p) | ImportRequest::ManifestFile(p) => {
                let path = p.clone();
                let now = tokio::task::spawn_blocking(move || mmcl_util::hash::file_sha256(&path))
                    .await
                    .ok()
                    .flatten();
                if !now.is_some_and(|h| h.eq_ignore_ascii_case(&want)) {
                    return Err(EngineError::Other(
                        mmcl_i18n::t!("modpack.error.fileChangedSinceConfirm").into_owned(),
                    ));
                }
                self.import(request).await
            }
            _ => self.import(request).await,
        }
    }

    /// Step two: installs a prepared import (the confirm dialog's Import button). A prepared
    /// `.mrpack` has its overrides extracted and its manifest written, then installs; a deferred
    /// source runs [`Engine::import`]. The token is used up either way.
    /// [`EngineError::ImportNotPrepared`] when it names nothing (already committed, discarded,
    /// or dropped because more than eight were waiting).
    pub async fn commit_import(&self, token: ImportToken) -> EngineResult<ImportOutcome> {
        let pending = self
            .inner
            .prepared_imports
            .lock()
            .remove(&token.0)
            .ok_or(EngineError::ImportNotPrepared(token.0))?;
        match pending {
            PendingImport::Deferred(request, fingerprint) => {
                self.commit_deferred(request, fingerprint).await
            }
            PendingImport::Mrpack(prepared) => {
                mmcl_log::std(&mmcl_i18n::tf!(
                    "log.gameLibrary.modrinthConfirmedModList",
                    prepared.pack_name()
                ));
                let r = mmcl_modpack::import::mrpack::install_prepared_mrpack(
                    &self.inner.packs,
                    *prepared,
                )
                .await?;
                self.emit(EngineEvent::PacksChanged);
                let pack = self
                    .inner
                    .packs
                    .installed_by_url(&r.local_manifest_url)
                    .map(|p| PackId::of(&p))
                    .unwrap_or_else(|| PackId::new(r.local_manifest_url.clone()));
                Ok(ImportOutcome {
                    pack,
                    mod_count: Some(r.mod_count),
                })
            }
        }
    }

    /// Cancels a prepared import (the confirm dialog's Cancel): its download is deleted and
    /// nothing was installed. `false` when the token names nothing.
    pub fn discard_import(&self, token: ImportToken) -> bool {
        let pending = self.inner.prepared_imports.lock().remove(&token.0);
        match pending {
            Some(PendingImport::Mrpack(p)) => {
                (*p).discard();
                true
            }
            Some(PendingImport::Deferred(..)) => true,
            None => false,
        }
    }

    /// The tokens of the imports waiting for confirmation, oldest first.
    pub fn prepared_imports(&self) -> Vec<ImportToken> {
        self.inner
            .prepared_imports
            .lock()
            .keys()
            .map(|k| ImportToken(*k))
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    use mmcl_modpack::import::mrpack::{IndexFile, ModrinthIndex, index_contents};

    fn file(path: &str, size: i64, client: Option<&str>, url: &str) -> IndexFile {
        IndexFile {
            path: Some(path.into()),
            file_size: size,
            env_client: client.map(str::to_string),
            sha1: Some("0".repeat(40)),
            downloads: vec![url.to_string()],
            ..Default::default()
        }
    }

    #[test]
    fn the_rows_are_the_files_the_importer_installs_and_where() {
        let cdn = "https://cdn.modrinth.com/x";
        let mut no_sha = file("mods/unhashed.jar", 1, None, cdn);
        no_sha.sha1 = None;
        let index = ModrinthIndex {
            files: vec![
                file("mods/sodium.jar", 1_000, Some("required"), cdn),
                file("Mods\\Lithium.jar", 500, None, "https://Other.example/l"),
                file("mods/server.jar", 10, Some("unsupported"), cdn),
                file("config/a.toml", 20, None, cdn),
                file("resourcepacks/r.zip", 30, None, cdn),
                file("shaderpacks/s.zip", 40, None, cdn),
                // Installed as a mod under its file name, as the importer does.
                file("./options.txt", -5, None, cdn),
                no_sha,
                IndexFile::default(),
            ],
            ..Default::default()
        };
        let contents = index_contents(&index);
        let rows = file_views(&contents);
        let paths: Vec<&str> = rows.iter().map(|r| r.path.as_str()).collect();
        assert_eq!(
            paths,
            [
                "mods/sodium.jar",
                "mods/Lithium.jar",
                "config/a.toml",
                "resourcepacks/r.zip",
                "shaderpacks/s.zip",
                "mods/options.txt"
            ],
            "server-only, unhashed and path-less files are not installed, so not listed"
        );
        assert_eq!(rows[1].file_name, "Lithium.jar");
        assert_eq!(rows[5].category, ImportFileCategory::Mod);
        assert_eq!(rows[5].size, 0, "a negative size reads as unknown");
        assert!(rows.iter().all(|r| !r.from_archive));
        assert_eq!(contents.hosts, ["cdn.modrinth.com", "other.example"]);
        let t = ImportTotals::of(&rows);
        assert_eq!(
            (t.mods, t.configs, t.resource_packs, t.shader_packs, t.other),
            (3, 1, 1, 1, 0)
        );
        assert_eq!(t.total_bytes, 1_590);
    }

    #[test]
    fn categories_ignore_case_and_never_split_a_character() {
        assert_eq!(
            ImportFileCategory::of_path("SHADERPACKS/x.zip"),
            ImportFileCategory::ShaderPack
        );
        assert_eq!(
            ImportFileCategory::of_path("mod\u{e9}s/x.jar"),
            ImportFileCategory::Other
        );
        assert_eq!(ImportFileCategory::of_path("m"), ImportFileCategory::Other);
    }

    #[test]
    fn deferred_sources_name_what_will_be_read() {
        let p = deferred_preview(
            ImportToken(4),
            &ImportRequest::ZipFile(PathBuf::from("/x/My Pack.zip")),
            None,
        );
        assert_eq!(p.source, ImportPreviewSource::ZipFile);
        assert!(!p.has_details);
        assert_eq!(p.source_label, "My Pack.zip");
        let p = deferred_preview(
            ImportToken(5),
            &ImportRequest::Url(" https://example.test/p.json ".into()),
            None,
        );
        assert_eq!(p.source, ImportPreviewSource::MicaUrl);
        assert_eq!(p.source_label, "https://example.test/p.json");
        assert_eq!(p.mods().count(), 0);
    }
}
