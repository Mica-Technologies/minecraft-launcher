// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Downloads an update into the updates folder, checks it against the SHA-256 the release gave,
//! and records it in `staged-update.properties` for whatever installs it (Java `UpdateStager`).
//! At most one update is kept; staging another removes the first.
//!
//! The marker is Java's exact format: plain `key=value` lines (`version`, `kind`, `file`,
//! `sha256`), LF line ends. `file` is a bare name inside the updates folder, never a path, so
//! the marker cannot point outside the folder.

use std::future::Future;
use std::io;
use std::path::{Path, PathBuf};
use std::pin::Pin;
use std::sync::Arc;

use mmcl_core::DataPaths;
use mmcl_core::install::UpdateKind;
use mmcl_net::{CancelToken, DownloadOpts, DownloadTracker, ExpectedHash, ReleaseAsset};

use crate::error::UpdateError;

/// Name of the marker file in the updates folder.
pub const MARKER_NAME: &str = "staged-update.properties";

/// A downloaded, verified update waiting to be installed (Java `StagedUpdate`).
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StagedUpdate {
    /// The release it installs.
    pub version: String,
    /// The install kind it was downloaded for; installing it on another kind is refused.
    pub kind: UpdateKind,
    /// The downloaded file.
    pub file: PathBuf,
    /// The file's lowercase hex SHA-256.
    pub sha256: String,
}

/// A download in flight.
pub type DownloadFuture<'a> = Pin<Box<dyn Future<Output = Result<(), UpdateError>> + Send + 'a>>;

/// Downloads a URL to a file (the shared downloader in production, a fake in tests).
pub trait Downloader: Send + Sync {
    /// Downloads `url` to `dest`, reporting to `tracker`, stopping when `cancel` fires.
    fn download<'a>(
        &'a self,
        url: &'a str,
        dest: &'a Path,
        sha256: &'a str,
        tracker: Arc<DownloadTracker>,
        cancel: CancelToken,
    ) -> DownloadFuture<'a>;
}

/// The shared `mmcl-net` downloader: retries, stall watchdog, cancel, progress, and the SHA-256
/// checked before the file is published.
#[derive(Debug, Default, Clone, Copy)]
pub struct NetDownloader;

impl Downloader for NetDownloader {
    fn download<'a>(
        &'a self,
        url: &'a str,
        dest: &'a Path,
        sha256: &'a str,
        tracker: Arc<DownloadTracker>,
        cancel: CancelToken,
    ) -> DownloadFuture<'a> {
        Box::pin(async move {
            let opts = DownloadOpts::new()
                .tracker(tracker)
                .cancel(cancel)
                .expected(ExpectedHash::sha256(sha256));
            mmcl_net::download_file_url(url, dest, &opts)
                .await
                .map_err(UpdateError::from)
        })
    }
}

/// The updates folder and what is staged in it.
#[derive(Clone, Debug)]
pub struct UpdateStager {
    folder: PathBuf,
}

impl UpdateStager {
    /// A stager working in `folder`.
    pub fn new(folder: impl Into<PathBuf>) -> UpdateStager {
        UpdateStager {
            folder: folder.into(),
        }
    }

    /// The stager the launcher uses: `<client root>/updates`.
    pub fn standard() -> UpdateStager {
        UpdateStager::new(DataPaths::updates_dir())
    }

    /// The updates folder.
    pub fn folder(&self) -> &Path {
        &self.folder
    }

    /// Downloads and verifies the update, unless the same file is already staged and intact.
    ///
    /// # Errors
    /// [`UpdateError::NoChecksum`] when the asset has no SHA-256,
    /// [`UpdateError::ChecksumMismatch`] when the download does not match (nothing stays
    /// staged), [`UpdateError::Cancelled`], or a download / file error.
    pub async fn stage(
        &self,
        downloader: &dyn Downloader,
        version: &str,
        kind: UpdateKind,
        asset: &ReleaseAsset,
        tracker: Arc<DownloadTracker>,
        cancel: CancelToken,
    ) -> Result<StagedUpdate, UpdateError> {
        let Some(expected) = asset.sha256.as_deref() else {
            return Err(UpdateError::NoChecksum(asset.name.clone()));
        };
        let expected = expected.to_ascii_lowercase();
        let file = self.file_in(&asset.name)?;
        if let Some(existing) = self.staged()
            && existing.version == version
            && existing.kind == kind
            && existing.file == file
            && existing.sha256 == expected
            && self.verify(&existing)
        {
            return Ok(existing);
        }

        self.clear()?;
        std::fs::create_dir_all(&self.folder)?;
        downloader
            .download(&asset.url, &file, &expected, tracker, cancel)
            .await?;
        let actual = mmcl_util::hash::file_sha256(&file).unwrap_or_default();
        if !actual.eq_ignore_ascii_case(&expected) {
            let _ = std::fs::remove_file(&file);
            return Err(UpdateError::ChecksumMismatch {
                name: asset.name.clone(),
                expected,
                actual,
            });
        }
        let staged = StagedUpdate {
            version: version.to_string(),
            kind,
            file,
            sha256: expected,
        };
        self.write_marker(&staged)?;
        Ok(staged)
    }

    /// The update waiting in the folder, if the marker is present, well formed and its file
    /// exists. Does not hash the file again; see [`UpdateStager::verify`].
    pub fn staged(&self) -> Option<StagedUpdate> {
        let text = std::fs::read_to_string(self.folder.join(MARKER_NAME)).ok()?;
        let values = parse_properties(&text);
        let get = |k: &str| {
            values
                .iter()
                .find(|(key, _)| key == k)
                .map(|(_, v)| v.clone())
        };
        let version = get("version")?;
        let kind = UpdateKind::from_java_name(&get("kind")?)?;
        let file = self.file_in(&get("file")?).ok()?;
        let sha256 = get("sha256")?;
        if !file.is_file() {
            return None;
        }
        Some(StagedUpdate {
            version,
            kind,
            file,
            sha256,
        })
    }

    /// Whether the staged file still hashes to its recorded SHA-256.
    pub fn verify(&self, staged: &StagedUpdate) -> bool {
        mmcl_util::hash::file_sha256(&staged.file)
            .is_some_and(|actual| actual.eq_ignore_ascii_case(&staged.sha256))
    }

    /// Removes the staged update: the marker first, so an interrupted clear never leaves a
    /// marker pointing at a half-deleted file. The AppImage's record of an installed update
    /// ([`crate::appimage::APPLIED_MARKER`]) stays.
    pub fn clear(&self) -> io::Result<()> {
        if !self.folder.is_dir() {
            return Ok(());
        }
        remove_if_exists(&self.folder.join(MARKER_NAME))?;
        for entry in std::fs::read_dir(&self.folder)? {
            let entry = entry?;
            let path = entry.path();
            if path.is_file() && entry.file_name().to_str() != Some(crate::appimage::APPLIED_MARKER)
            {
                remove_if_exists(&path)?;
            }
        }
        Ok(())
    }

    /// Resolves a bare file name inside the folder.
    fn file_in(&self, name: &str) -> io::Result<PathBuf> {
        let bad = name.trim().is_empty()
            || name.contains(['/', '\\', '\n', '\r', ':'])
            || name == "."
            || name == ".."
            || name == MARKER_NAME
            || name == crate::appimage::APPLIED_MARKER;
        if bad {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("Not a usable file name: {name}"),
            ));
        }
        Ok(self.folder.join(name))
    }

    fn write_marker(&self, staged: &StagedUpdate) -> io::Result<()> {
        let name = staged
            .file
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        let text = format!(
            "version={}\nkind={}\nfile={}\nsha256={}\n",
            one_line(&staged.version)?,
            staged.kind.java_name(),
            name,
            staged.sha256
        );
        write_atomically(&self.folder.join(MARKER_NAME), &text)
    }
}

/// `key=value` lines, as Java's markers are written (the first `=` splits; other lines are
/// ignored).
pub(crate) fn parse_properties(text: &str) -> Vec<(String, String)> {
    text.lines()
        .filter_map(|line| {
            let line = line.strip_suffix('\r').unwrap_or(line);
            let eq = line.find('=')?;
            (eq > 0).then(|| (line[..eq].to_string(), line[eq + 1..].to_string()))
        })
        .collect()
}

/// Refuses values with line breaks, which would corrupt a `key=value` marker.
pub(crate) fn one_line(value: &str) -> io::Result<&str> {
    if value.contains(['\n', '\r']) {
        Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "A marker value must be one line",
        ))
    } else {
        Ok(value)
    }
}

/// Writes `<file>.tmp`, then renames it over `file`.
pub(crate) fn write_atomically(file: &Path, text: &str) -> io::Result<()> {
    if let Some(dir) = file.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let mut tmp = file.as_os_str().to_owned();
    tmp.push(".tmp");
    let tmp = PathBuf::from(tmp);
    std::fs::write(&tmp, text)?;
    std::fs::rename(&tmp, file)
}

pub(crate) fn remove_if_exists(path: &Path) -> io::Result<()> {
    match std::fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

/// Java `UpdateStagerTest`.
#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    /// Writes fixed bytes instead of downloading; counts calls.
    pub struct FakeDownloader {
        pub bytes: Vec<u8>,
        pub calls: parking_lot::Mutex<usize>,
    }

    impl FakeDownloader {
        pub fn new(bytes: &[u8]) -> Self {
            FakeDownloader {
                bytes: bytes.to_vec(),
                calls: parking_lot::Mutex::new(0),
            }
        }
    }

    impl Downloader for FakeDownloader {
        fn download<'a>(
            &'a self,
            _url: &'a str,
            dest: &'a Path,
            _sha256: &'a str,
            _tracker: Arc<DownloadTracker>,
            _cancel: CancelToken,
        ) -> DownloadFuture<'a> {
            *self.calls.lock() += 1;
            let result = std::fs::write(dest, &self.bytes).map_err(UpdateError::from);
            Box::pin(async move { result })
        }
    }

    pub fn asset(name: &str, bytes: &[u8]) -> ReleaseAsset {
        ReleaseAsset {
            name: name.into(),
            url: format!("https://g/{name}"),
            size: Some(bytes.len() as u64),
            sha256: Some(mmcl_util::hash::sha256_hex(bytes)),
        }
    }

    pub fn stage(
        stager: &UpdateStager,
        d: &FakeDownloader,
        version: &str,
        kind: UpdateKind,
        a: &ReleaseAsset,
    ) -> Result<StagedUpdate, UpdateError> {
        futures::executor::block_on(stager.stage(
            d,
            version,
            kind,
            a,
            Arc::new(DownloadTracker::new()),
            CancelToken::new(),
        ))
    }

    #[test]
    fn stages_and_records_in_javas_format() {
        let dir = tempfile::tempdir().unwrap();
        let stager = UpdateStager::new(dir.path());
        let d = FakeDownloader::new(b"new launcher");
        let a = asset("App-2026.11.20-user.msi", b"new launcher");
        let staged = stage(&stager, &d, "2026.11.20", UpdateKind::WindowsMsiUser, &a).unwrap();
        assert_eq!(staged.file, dir.path().join("App-2026.11.20-user.msi"));
        let marker = std::fs::read_to_string(dir.path().join(MARKER_NAME)).unwrap();
        assert_eq!(
            marker,
            format!(
                "version=2026.11.20\nkind=WINDOWS_MSI_USER\nfile=App-2026.11.20-user.msi\nsha256={}\n",
                a.sha256.clone().unwrap()
            )
        );
        assert_eq!(stager.staged(), Some(staged.clone()));
        assert!(stager.verify(&staged));
        // Staging the same file again reuses it.
        stage(&stager, &d, "2026.11.20", UpdateKind::WindowsMsiUser, &a).unwrap();
        assert_eq!(*d.calls.lock(), 1);
    }

    #[test]
    fn a_mismatch_leaves_nothing_staged() {
        let dir = tempfile::tempdir().unwrap();
        let stager = UpdateStager::new(dir.path());
        let d = FakeDownloader::new(b"tampered");
        let a = asset("x.AppImage", b"original");
        let err = stage(&stager, &d, "1.0", UpdateKind::LinuxAppImage, &a).unwrap_err();
        assert!(err.is_checksum());
        assert!(!dir.path().join("x.AppImage").exists());
        assert_eq!(stager.staged(), None);
    }

    #[test]
    fn an_asset_without_a_checksum_is_refused() {
        let dir = tempfile::tempdir().unwrap();
        let stager = UpdateStager::new(dir.path());
        let d = FakeDownloader::new(b"x");
        let mut a = asset("x.deb", b"x");
        a.sha256 = None;
        assert!(matches!(
            stage(&stager, &d, "1.0", UpdateKind::LinuxDeb, &a),
            Err(UpdateError::NoChecksum(_))
        ));
        assert_eq!(*d.calls.lock(), 0);
    }

    #[test]
    fn staging_another_replaces_the_first_and_keeps_the_applied_record() {
        let dir = tempfile::tempdir().unwrap();
        let stager = UpdateStager::new(dir.path());
        std::fs::write(dir.path().join(crate::appimage::APPLIED_MARKER), "x").unwrap();
        let d1 = FakeDownloader::new(b"one");
        stage(
            &stager,
            &d1,
            "1.0",
            UpdateKind::LinuxDeb,
            &asset("a.deb", b"one"),
        )
        .unwrap();
        let d2 = FakeDownloader::new(b"two");
        stage(
            &stager,
            &d2,
            "2.0",
            UpdateKind::LinuxDeb,
            &asset("b.deb", b"two"),
        )
        .unwrap();
        assert!(!dir.path().join("a.deb").exists());
        assert!(dir.path().join("b.deb").exists());
        assert!(dir.path().join(crate::appimage::APPLIED_MARKER).exists());
        assert_eq!(stager.staged().unwrap().version, "2.0");
    }

    #[test]
    fn markers_that_point_outside_or_are_broken_are_ignored() {
        let dir = tempfile::tempdir().unwrap();
        let stager = UpdateStager::new(dir.path());
        let write = |text: &str| std::fs::write(dir.path().join(MARKER_NAME), text).unwrap();
        std::fs::write(dir.path().join("ok.deb"), b"x").unwrap();
        write("version=1\nkind=LINUX_DEB\nfile=../evil.deb\nsha256=00\n");
        assert_eq!(stager.staged(), None);
        write("version=1\nkind=JAR\nfile=ok.deb\nsha256=00\n");
        assert_eq!(stager.staged(), None);
        write("version=1\nkind=LINUX_DEB\nsha256=00\n");
        assert_eq!(stager.staged(), None);
        write("version=1\nkind=LINUX_DEB\nfile=missing.deb\nsha256=00\n");
        assert_eq!(stager.staged(), None);
        write("version=1\r\nkind=LINUX_DEB\r\nfile=ok.deb\r\nsha256=00\r\n");
        assert_eq!(stager.staged().unwrap().kind, UpdateKind::LinuxDeb);
        // The staged file no longer hashes to its record.
        assert!(!stager.verify(&stager.staged().unwrap()));
    }

    #[test]
    fn clearing_a_missing_folder_is_fine() {
        let dir = tempfile::tempdir().unwrap();
        UpdateStager::new(dir.path().join("nope")).clear().unwrap();
    }
}
