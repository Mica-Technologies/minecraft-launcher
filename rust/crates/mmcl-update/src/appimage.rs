// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Installs an update over the running AppImage and keeps the previous one until the new
//! version has shown a window (Java `AppImageUpdateInstaller`), plus the rollback that Java's
//! Linux C starter did (packaging-ci §8.5).
//!
//! Linux lets a running AppImage be replaced: the running copy keeps reading its own mounted
//! image. The swap never leaves a moment without a launcher file: the current file is kept as
//! `<file>.previous` (a hard link, or a copy where the file system has none), then the new file
//! is renamed over the old name in one step.
//!
//! Each swap is recorded in [`APPLIED_MARKER`] in the updates folder, in Java's format:
//! `version` (the new one), `from`, `appimage` and `previous` (absolute paths). The new version
//! deletes the record and `.previous` once it shows a window ([`confirm_started_once`]).
//!
//! There is no starter process: the old process starts the new AppImage itself and waits for
//! that confirmation ([`start_and_supervise`]); the panic hook covers a crash on a later start
//! ([`rollback_if_unconfirmed`]).

use std::io;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use mmcl_core::install::UpdateKind;

use crate::error::UpdateError;
use crate::stager::{
    StagedUpdate, UpdateStager, one_line, parse_properties, remove_if_exists, write_atomically,
};

/// The record of an installed but not yet confirmed update, in the updates folder.
pub const APPLIED_MARKER: &str = "applied-update.properties";

/// How long the old process waits for the new version to show a window.
pub const ROLLBACK_WAIT: Duration = Duration::from_secs(30);

/// How often it looks.
pub const ROLLBACK_POLL: Duration = Duration::from_millis(250);

/// What [`AppImageInstaller::install`] recorded.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AppliedUpdate {
    /// The version installed.
    pub version: String,
    /// The version it replaced.
    pub from: String,
    /// The AppImage the user starts.
    pub appimage: PathBuf,
    /// The kept previous file.
    pub previous: PathBuf,
}

/// The AppImage installer over an updates folder.
#[derive(Clone, Debug)]
pub struct AppImageInstaller {
    updates: PathBuf,
}

impl AppImageInstaller {
    /// An installer working with `updates` (where the staged update and the record live).
    pub fn new(updates: impl Into<PathBuf>) -> AppImageInstaller {
        AppImageInstaller {
            updates: updates.into(),
        }
    }

    /// The installer the launcher uses.
    pub fn standard() -> AppImageInstaller {
        AppImageInstaller::new(mmcl_core::DataPaths::updates_dir())
    }

    fn marker(&self) -> PathBuf {
        self.updates.join(APPLIED_MARKER)
    }

    /// Replaces `appimage` with the staged update, keeping the current file as
    /// `<file>.previous`. The running launcher is unaffected; on any failure the current file
    /// stays in place.
    ///
    /// # Errors
    /// When the update is for another kind, no longer verifies, or a file operation fails.
    pub fn install(
        &self,
        staged: &StagedUpdate,
        stager: &UpdateStager,
        appimage: &Path,
        running_version: &str,
    ) -> Result<(), UpdateError> {
        if staged.kind != UpdateKind::LinuxAppImage {
            return Err(UpdateError::NotApplicable(
                "update.error.wrongKind",
                staged.kind.java_name().to_string(),
            ));
        }
        if !stager.verify(staged) {
            return Err(UpdateError::ChecksumMismatch {
                name: staged.file.display().to_string(),
                expected: staged.sha256.clone(),
                actual: String::new(),
            });
        }
        let target = std::path::absolute(appimage)?;
        let (Some(_), Some(name)) = (target.parent(), target.file_name()) else {
            return Err(UpdateError::NotApplicable(
                "update.error.notAppImage",
                target.display().to_string(),
            ));
        };
        if !target.is_file() {
            return Err(UpdateError::NotApplicable(
                "update.error.notAppImage",
                target.display().to_string(),
            ));
        }
        let name = name.to_string_lossy().into_owned();
        let incoming = target.with_file_name(format!("{name}.new"));
        let previous = target.with_file_name(format!("{name}.previous"));

        std::fs::copy(&staged.file, &incoming)?;
        let swapped = (|| -> io::Result<()> {
            make_executable(&incoming)?;
            keep_previous(&target, &previous)?;
            self.write_record(&AppliedUpdate {
                version: staged.version.clone(),
                from: running_version.to_string(),
                appimage: target.clone(),
                previous: previous.clone(),
            })?;
            std::fs::rename(&incoming, &target)
        })();
        if let Err(e) = swapped {
            let _ = remove_if_exists(&incoming);
            let _ = remove_if_exists(&self.marker());
            return Err(e.into());
        }
        stager.clear()?;
        Ok(())
    }

    /// Called once a version has shown a window: when it is the recorded update, the update
    /// worked, so `.previous` and the record are deleted. Returns whether one was confirmed.
    pub fn confirm_started(&self, running_version: &str) -> bool {
        let Some(applied) = self.applied() else {
            return false;
        };
        if applied.version != running_version {
            return false;
        }
        remove_if_exists(&applied.previous).is_ok() && remove_if_exists(&self.marker()).is_ok()
    }

    /// The installed but not yet confirmed update, if one is recorded.
    pub fn applied(&self) -> Option<AppliedUpdate> {
        let text = std::fs::read_to_string(self.marker()).ok()?;
        let values = parse_properties(&text);
        let get = |k: &str| {
            values
                .iter()
                .find(|(key, _)| key == k)
                .map(|(_, v)| v.clone())
        };
        Some(AppliedUpdate {
            version: get("version")?,
            from: get("from")?,
            appimage: PathBuf::from(get("appimage")?),
            previous: PathBuf::from(get("previous")?),
        })
    }

    /// Puts `.previous` back over the AppImage and deletes the record. Returns the restored
    /// record, or `None` when nothing was recorded.
    ///
    /// # Errors
    /// When the previous file is gone or cannot be renamed (the record is then kept).
    pub fn rollback(&self) -> io::Result<Option<AppliedUpdate>> {
        let Some(applied) = self.applied() else {
            return Ok(None);
        };
        std::fs::rename(&applied.previous, &applied.appimage)?;
        remove_if_exists(&self.marker())?;
        Ok(Some(applied))
    }

    fn write_record(&self, applied: &AppliedUpdate) -> io::Result<()> {
        let text = format!(
            "version={}\nfrom={}\nappimage={}\nprevious={}\n",
            one_line(&applied.version)?,
            one_line(&applied.from)?,
            one_line(&applied.appimage.to_string_lossy())?,
            one_line(&applied.previous.to_string_lossy())?,
        );
        write_atomically(&self.marker(), &text)
    }
}

/// Keeps `current` under `previous` without ever removing `current`: a hard link where the file
/// system supports it (instant, no extra space), else a copy (exFAT, common on SD cards, has no
/// hard links).
fn keep_previous(current: &Path, previous: &Path) -> io::Result<()> {
    remove_if_exists(previous)?;
    if std::fs::hard_link(current, previous).is_err() {
        std::fs::copy(current, previous)?;
    }
    Ok(())
}

fn make_executable(file: &Path) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        std::fs::set_permissions(file, std::fs::Permissions::from_mode(0o755))?;
    }
    #[cfg(not(unix))]
    let _ = file;
    Ok(())
}

/// The AppImage this process runs from (`$APPIMAGE`), if any.
pub fn running_appimage() -> Option<PathBuf> {
    std::env::var_os("APPIMAGE")
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)
}

static CONFIRM_REQUESTED: AtomicBool = AtomicBool::new(false);

/// [`AppImageInstaller::confirm_started`] for the running launcher, once per process and off
/// the calling thread; does nothing outside an AppImage. Called whenever a launcher window
/// shows.
pub fn confirm_started_once(running_version: &str) {
    if running_appimage().is_none() || CONFIRM_REQUESTED.swap(true, Ordering::SeqCst) {
        return;
    }
    let version = running_version.to_string();
    let _ = std::thread::Builder::new()
        .name("AppImage-Update-Confirm".into())
        .spawn(move || {
            if AppImageInstaller::standard().confirm_started(&version) {
                mmcl_log::std(&mmcl_i18n::tf!(
                    "log.update.appImage.confirmed",
                    version.as_str()
                ));
            }
        });
}

/// How the first start of a swapped-in version went.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum FirstStart {
    /// It showed a window (the record is gone).
    Confirmed,
    /// It exited with success before showing a window (a deliberate exit): left alone.
    ExitedCleanly,
    /// It exited with a failure before showing a window.
    Failed,
    /// It never confirmed within the wait.
    TimedOut,
}

/// Watches a first start. `exited` returns `Some(success)` once the process has ended;
/// `confirmed` tells whether the new version confirmed. Pure over its inputs (tests pass
/// closures and a zero poll).
pub fn watch_first_start(
    mut exited: impl FnMut() -> Option<bool>,
    confirmed: impl Fn() -> bool,
    timeout: Duration,
    poll: Duration,
) -> FirstStart {
    let start = Instant::now();
    loop {
        if confirmed() {
            return FirstStart::Confirmed;
        }
        if let Some(success) = exited() {
            return if confirmed() {
                FirstStart::Confirmed
            } else if success {
                FirstStart::ExitedCleanly
            } else {
                FirstStart::Failed
            };
        }
        if start.elapsed() >= timeout {
            return FirstStart::TimedOut;
        }
        std::thread::sleep(poll);
    }
}

/// What [`start_and_supervise`] did.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Supervised {
    /// No swap was recorded: the AppImage was simply started.
    Started,
    /// The new version came up (or chose to exit).
    Confirmed,
    /// The new version failed; the previous one was restored and started.
    RolledBack(AppliedUpdate),
}

/// A command that starts an AppImage cleanly, without the running image's runtime variables.
fn appimage_command(file: &Path) -> Command {
    let mut cmd = Command::new(file);
    for var in ["APPIMAGE", "APPDIR", "ARGV0", "OWD"] {
        cmd.env_remove(var);
    }
    if let Some(dir) = file.parent() {
        cmd.current_dir(dir);
    }
    cmd.stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    crate::process::detach(&mut cmd);
    cmd
}

/// Restart after an AppImage install, run by the old process once its windows are gone and its
/// instance lock is released: starts the new AppImage and waits up to [`ROLLBACK_WAIT`] for it
/// to confirm. If it fails first or never confirms (it is then killed), the previous AppImage
/// is put back and started. Blocks; call it off the UI thread.
///
/// # Errors
/// When nothing could be started.
pub fn start_and_supervise(installer: &AppImageInstaller) -> io::Result<Supervised> {
    let Some(applied) = installer.applied() else {
        let file = running_appimage()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "not an AppImage"))?;
        appimage_command(&file).spawn()?;
        return Ok(Supervised::Started);
    };
    let mut child = appimage_command(&applied.appimage).spawn()?;
    let outcome = watch_first_start(
        || match child.try_wait() {
            Ok(Some(status)) => Some(status.success()),
            Ok(None) => None,
            Err(_) => Some(false),
        },
        || installer.applied().is_none(),
        ROLLBACK_WAIT,
        ROLLBACK_POLL,
    );
    match outcome {
        FirstStart::Confirmed | FirstStart::ExitedCleanly => Ok(Supervised::Confirmed),
        FirstStart::Failed | FirstStart::TimedOut => {
            if outcome == FirstStart::TimedOut {
                // Our own child and, through its process group, the launcher that AppRun
                // starts as its child.
                crate::process::kill_detached(&mut child);
            }
            match installer.rollback()? {
                Some(restored) => {
                    note_rollback(&restored);
                    appimage_command(&restored.appimage).spawn()?;
                    Ok(Supervised::RolledBack(restored))
                }
                None => Ok(Supervised::Confirmed),
            }
        }
    }
}

fn note_rollback(restored: &AppliedUpdate) {
    let text = mmcl_i18n::tf!(
        "log.update.appImage.rolledBack",
        restored.version.as_str(),
        restored.from.as_str()
    );
    mmcl_log::warn_silent(&text);
    crate::note(&mmcl_core::DataPaths::update_install_log_file(), &text);
}

/// For the panic hook: when this process is an unconfirmed swapped-in version, puts the previous
/// AppImage back, deletes the record and starts it. Returns the restored record.
pub fn rollback_if_unconfirmed(running_version: &str) -> Option<AppliedUpdate> {
    running_appimage()?;
    let installer = AppImageInstaller::standard();
    let applied = installer.applied()?;
    if applied.version != running_version {
        return None;
    }
    let restored = installer.rollback().ok()??;
    note_rollback(&restored);
    let _ = appimage_command(&restored.appimage).spawn();
    Some(restored)
}

/// Java `AppImageUpdateInstallerTest`.
#[cfg(test)]
mod tests {
    use super::*;
    use crate::stager::tests::{FakeDownloader, asset, stage};

    struct Setup {
        _dir: tempfile::TempDir,
        updates: PathBuf,
        appimage: PathBuf,
        stager: UpdateStager,
        installer: AppImageInstaller,
    }

    fn setup() -> Setup {
        let dir = tempfile::tempdir().unwrap();
        let updates = dir.path().join("updates");
        let apps = dir.path().join("Applications");
        std::fs::create_dir_all(&apps).unwrap();
        let appimage = apps.join("Mica.AppImage");
        std::fs::write(&appimage, b"old").unwrap();
        Setup {
            stager: UpdateStager::new(&updates),
            installer: AppImageInstaller::new(&updates),
            updates,
            appimage,
            _dir: dir,
        }
    }

    fn staged(s: &Setup, kind: UpdateKind) -> StagedUpdate {
        let d = FakeDownloader::new(b"new");
        stage(
            &s.stager,
            &d,
            "2.0",
            kind,
            &asset("m-x86_64.AppImage", b"new"),
        )
        .unwrap()
    }

    #[test]
    fn swaps_keeps_previous_and_records() {
        let s = setup();
        let st = staged(&s, UpdateKind::LinuxAppImage);
        s.installer
            .install(&st, &s.stager, &s.appimage, "1.0")
            .unwrap();
        assert_eq!(std::fs::read(&s.appimage).unwrap(), b"new");
        let applied = s.installer.applied().unwrap();
        assert_eq!(applied.version, "2.0");
        assert_eq!(applied.from, "1.0");
        assert_eq!(std::fs::read(&applied.previous).unwrap(), b"old");
        assert!(!s.appimage.with_file_name("Mica.AppImage.new").exists());
        // The staged file is gone, the record stays.
        assert!(s.stager.staged().is_none());
        assert!(s.updates.join(APPLIED_MARKER).exists());
        let text = std::fs::read_to_string(s.updates.join(APPLIED_MARKER)).unwrap();
        assert!(text.starts_with("version=2.0\nfrom=1.0\nappimage="));
    }

    #[test]
    fn confirm_only_for_the_recorded_version() {
        let s = setup();
        let st = staged(&s, UpdateKind::LinuxAppImage);
        s.installer
            .install(&st, &s.stager, &s.appimage, "1.0")
            .unwrap();
        let previous = s.installer.applied().unwrap().previous;
        assert!(!s.installer.confirm_started("1.0"));
        assert!(previous.exists());
        assert!(s.installer.confirm_started("2.0"));
        assert!(!previous.exists());
        assert!(s.installer.applied().is_none());
        assert!(!s.installer.confirm_started("2.0"));
    }

    #[test]
    fn rollback_restores_the_previous_file() {
        let s = setup();
        let st = staged(&s, UpdateKind::LinuxAppImage);
        s.installer
            .install(&st, &s.stager, &s.appimage, "1.0")
            .unwrap();
        let restored = s.installer.rollback().unwrap().unwrap();
        assert_eq!(restored.from, "1.0");
        assert_eq!(std::fs::read(&s.appimage).unwrap(), b"old");
        assert!(s.installer.applied().is_none());
        assert_eq!(s.installer.rollback().unwrap(), None);
    }

    #[test]
    fn refuses_another_kind_and_a_missing_file() {
        let s = setup();
        let st = staged(&s, UpdateKind::LinuxDeb);
        assert!(
            s.installer
                .install(&st, &s.stager, &s.appimage, "1.0")
                .is_err()
        );
        let st = staged(&s, UpdateKind::LinuxAppImage);
        let missing = s.appimage.with_file_name("gone.AppImage");
        assert!(
            s.installer
                .install(&st, &s.stager, &missing, "1.0")
                .is_err()
        );
        assert_eq!(std::fs::read(&s.appimage).unwrap(), b"old");
        assert!(s.installer.applied().is_none());
    }

    #[test]
    fn first_start_outcomes() {
        let zero = Duration::ZERO;
        assert_eq!(
            watch_first_start(|| None, || true, ROLLBACK_WAIT, zero),
            FirstStart::Confirmed
        );
        assert_eq!(
            watch_first_start(|| Some(false), || false, ROLLBACK_WAIT, zero),
            FirstStart::Failed
        );
        assert_eq!(
            watch_first_start(|| Some(true), || false, ROLLBACK_WAIT, zero),
            FirstStart::ExitedCleanly
        );
        assert_eq!(
            watch_first_start(|| None, || false, Duration::from_millis(5), zero),
            FirstStart::TimedOut
        );
        // Confirmed just before it exited with an error: still confirmed.
        let calls = std::cell::Cell::new(0);
        assert_eq!(
            watch_first_start(
                || Some(false),
                || {
                    calls.set(calls.get() + 1);
                    calls.get() > 1
                },
                ROLLBACK_WAIT,
                zero
            ),
            FirstStart::Confirmed
        );
    }
}
