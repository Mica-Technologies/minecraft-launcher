// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! In-app launcher updates (the Java launcher's `update/` package; packaging-ci §8).
//!
//! - [`selector`]: which release file updates this install (`UpdateAssetSelector`).
//! - [`stager`]: the verified download and `staged-update.properties` (`UpdateStager`).
//! - [`updater`]: the route, the install per kind, the install on quit (`LauncherUpdater`).
//! - [`appimage`]: the AppImage swap, its confirmation and the rollback (`AppImageUpdateInstaller`
//!   plus what the Linux C starter did).
//! - [`mac`]: the DMG bundle swap and the PKG hand-off (`MacUpdateInstaller`).
//! - [`windows_msi`]: the `--apply-update` helper mode that runs the MSI once the launcher has
//!   exited (`WindowsMsiInstaller`).
//! - [`linux_pkg`]: `.deb` / `.rpm` through `pkexec` (`LinuxPackageInstaller`).
//! - [`process`]: the program runner the installers use, replaceable in tests (`ProcessRunner`).
//!
//! Updates are **not signed**: the SHA-256 GitHub reports for each file catches a corrupt or
//! truncated download, not a tampered release.

pub mod appimage;
pub mod error;
pub mod linux_pkg;
pub mod mac;
pub mod process;
pub mod selector;
pub mod stager;
pub mod updater;
pub mod windows_msi;

pub use error::UpdateError;
pub use mmcl_core::install::UpdateKind;
pub use stager::{StagedUpdate, UpdateStager};
pub use updater::{AfterInstall, Route};

use std::io::Write as _;
use std::path::Path;

/// Appends one timestamped line to the helpers' log (`logs/update-install.log`). Best effort:
/// a helper has nowhere else to report.
pub fn note(log: &Path, text: &str) {
    if let Some(dir) = log.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(log)
    {
        let stamp = chrono::Local::now().format("%Y-%m-%d %H:%M:%S");
        let _ = writeln!(f, "{stamp} {text}");
    }
}
