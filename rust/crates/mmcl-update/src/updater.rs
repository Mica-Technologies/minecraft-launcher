// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! How an available update reaches this install, and installing a staged one (Java
//! `LauncherUpdater`). The GUI drives the download; this module decides and installs.

use std::sync::atomic::{AtomicBool, Ordering};

use mmcl_core::DataPaths;
use mmcl_core::identity::AppIdentity;
use mmcl_core::install::UpdateKind;
use mmcl_net::{ReleaseAsset, ReleaseInfo};

use crate::appimage::{self, AppImageInstaller};
use crate::error::UpdateError;
use crate::process::SystemRunner;
use crate::selector::{self, Arch};
use crate::stager::{StagedUpdate, UpdateStager};
use crate::{linux_pkg, mac, windows_msi};

/// How an update reaches an install.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum Route {
    /// The launcher downloads the update and installs it on restart or quit.
    InApp,
    /// A Flatpak: its software store updates it.
    SoftwareStore,
    /// Open the release page; the user downloads and installs it.
    ReleasePage,
}

/// The route for a kind, given whether the release has a file (with a checksum) for it.
pub fn route_for(kind: UpdateKind, has_asset: bool) -> Route {
    if kind == UpdateKind::Flatpak {
        Route::SoftwareStore
    } else if has_asset && installs_in_app(kind) {
        Route::InApp
    } else {
        Route::ReleasePage
    }
}

/// Whether the launcher installs updates itself for this kind.
pub fn installs_in_app(kind: UpdateKind) -> bool {
    matches!(
        kind,
        UpdateKind::LinuxAppImage
            | UpdateKind::LinuxDeb
            | UpdateKind::LinuxRpm
            | UpdateKind::MacAppDmg
            | UpdateKind::MacAppPkg
            | UpdateKind::WindowsMsiUser
            | UpdateKind::WindowsMsiSystem
    )
}

/// Whether installing asks for an administrator's permission. Such updates are never installed
/// on quit, where a password prompt would appear out of nowhere.
pub fn needs_permission(kind: UpdateKind) -> bool {
    matches!(
        kind,
        UpdateKind::LinuxDeb
            | UpdateKind::LinuxRpm
            | UpdateKind::MacAppPkg
            | UpdateKind::WindowsMsiSystem
    )
}

/// Whether quitting installs a staged update ("Later"): kinds that install without asking.
pub fn installs_on_quit(kind: UpdateKind) -> bool {
    installs_in_app(kind) && !needs_permission(kind)
}

/// Whether a staged update is no longer needed: not newer than what runs.
pub fn is_stale(staged: &StagedUpdate, running_version: &str) -> bool {
    mmcl_util::compare_versions(running_version, &staged.version) != std::cmp::Ordering::Less
}

/// Whether a staged update belongs on this install: same kind, and newer than what runs.
pub fn should_install(staged: &StagedUpdate, kind: UpdateKind, running_version: &str) -> bool {
    staged.kind == kind && !is_stale(staged, running_version)
}

/// The "ready" explanation for a kind (Java `MCLauncherUpdateDialog.readyBodyKey`).
pub fn ready_body_key(kind: UpdateKind) -> &'static str {
    if kind == UpdateKind::MacAppPkg {
        "update.dialog.ready.bodyPkg"
    } else if installs_on_quit(kind) {
        "update.dialog.ready.body"
    } else {
        "update.dialog.ready.bodyPermission"
    }
}

/// The install button: "Restart now", or "Close and install" where the launcher does not start
/// again by itself (the macOS installer package).
pub fn restart_button_key(kind: UpdateKind) -> &'static str {
    if kind == UpdateKind::MacAppPkg {
        "update.dialog.button.closeAndInstall"
    } else {
        "update.dialog.button.restart"
    }
}

/// An available update and how it reaches this install.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct UpdatePlan {
    pub release: ReleaseInfo,
    pub kind: UpdateKind,
    /// The release file for this install (only with a checksum).
    pub asset: Option<ReleaseAsset>,
    pub route: Route,
}

/// The plan for a release (pure over its inputs).
pub fn plan(
    release: ReleaseInfo,
    kind: UpdateKind,
    arch: Arch,
    identity: &AppIdentity,
) -> UpdatePlan {
    let asset = selector::select(kind, arch, identity, &release.assets).cloned();
    let route = route_for(kind, asset.is_some());
    UpdatePlan {
        release,
        kind,
        asset,
        route,
    }
}

/// The plan for this install.
pub fn plan_current(release: ReleaseInfo) -> UpdatePlan {
    plan(
        release,
        mmcl_core::install::update_kind(),
        Arch::current(),
        AppIdentity::current(),
    )
}

/// What the launcher does once [`install`] returns.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum AfterInstall {
    /// The update is in place: start the launcher again.
    Relaunch,
    /// The AppImage was swapped: start it under [`appimage::start_and_supervise`].
    RelaunchAppImage,
    /// A helper installs it once the launcher has exited (and restarts it if it can): quit.
    Exit,
}

static HANDOFF_SCHEDULED: AtomicBool = AtomicBool::new(false);

/// Whether a helper that installs after exit was already started (quitting then installs
/// nothing more).
pub fn handoff_scheduled() -> bool {
    HANDOFF_SCHEDULED.load(Ordering::SeqCst)
}

fn verify(stager: &UpdateStager, staged: &StagedUpdate) -> Result<(), UpdateError> {
    if stager.verify(staged) {
        Ok(())
    } else {
        Err(UpdateError::ChecksumMismatch {
            name: staged.file.display().to_string(),
            expected: staged.sha256.clone(),
            actual: String::new(),
        })
    }
}

/// Installs the staged update. `relaunch`: whether an after-exit helper starts the launcher
/// again (the dialog's Restart) or not (on quit).
///
/// # Errors
/// [`UpdateError::PermissionDeclined`] when the user declined the prompt; any other failure
/// leaves the current version in place.
pub fn install(
    staged: &StagedUpdate,
    relaunch: bool,
    running_version: &str,
) -> Result<AfterInstall, UpdateError> {
    let stager = UpdateStager::standard();
    let log = DataPaths::update_install_log_file();
    let runner = SystemRunner;
    let pid = std::process::id();
    match staged.kind {
        UpdateKind::LinuxAppImage => {
            let Some(file) = appimage::running_appimage() else {
                return Err(UpdateError::NotApplicable(
                    "update.error.notAppImage",
                    String::new(),
                ));
            };
            AppImageInstaller::standard().install(staged, &stager, &file, running_version)?;
            Ok(AfterInstall::RelaunchAppImage)
        }
        UpdateKind::LinuxDeb | UpdateKind::LinuxRpm => {
            verify(&stager, staged)?;
            linux_pkg::install(staged, &runner)?;
            stager.clear()?;
            Ok(AfterInstall::Relaunch)
        }
        UpdateKind::MacAppDmg => {
            verify(&stager, staged)?;
            let exe = std::env::current_exe()?;
            let Some(bundle) = mmcl_core::install::mac_bundle_of(&exe) else {
                return Err(UpdateError::NotApplicable(
                    "update.error.notBundle",
                    exe.display().to_string(),
                ));
            };
            mac::install_dmg(&staged.file, &bundle, pid, relaunch, &log, &runner)?;
            HANDOFF_SCHEDULED.store(true, Ordering::SeqCst);
            // The new bundle is copied out; the disk image is no longer needed.
            stager.clear()?;
            Ok(AfterInstall::Exit)
        }
        UpdateKind::MacAppPkg => {
            verify(&stager, staged)?;
            // The package stays staged until Installer has read it; the next start removes it.
            mac::schedule_pkg(&staged.file, pid, &log, &runner)?;
            HANDOFF_SCHEDULED.store(true, Ordering::SeqCst);
            Ok(AfterInstall::Exit)
        }
        UpdateKind::WindowsMsiUser | UpdateKind::WindowsMsiSystem => {
            verify(&stager, staged)?;
            let exe = std::env::current_exe()?;
            let args = windows_msi::HelperArgs {
                msi: staged.file.clone(),
                sha256: staged.sha256.clone(),
                wait_pids: vec![pid],
                elevate: staged.kind == UpdateKind::WindowsMsiSystem,
                log,
                relaunch: relaunch
                    .then(mmcl_core::install::launcher_executable)
                    .flatten(),
            };
            // The MSI stays staged until msiexec has read it; the next start removes it.
            windows_msi::schedule(&exe, &args)?;
            HANDOFF_SCHEDULED.store(true, Ordering::SeqCst);
            Ok(AfterInstall::Exit)
        }
        UpdateKind::Flatpak | UpdateKind::Unsupported => Err(UpdateError::NotApplicable(
            "update.error.wrongKind",
            staged.kind.java_name().to_string(),
        )),
    }
}

/// Run as the launcher quits: installs a staged update that is newer than the running version
/// and was downloaded for this kind, where that needs no permission prompt, so "Later" still
/// updates by the next start. A staged update not newer than what runs is removed. Returns the
/// version installed.
///
/// # Errors
/// When installing failed (the staged file stays for the next attempt).
pub fn install_staged_on_exit(running_version: &str) -> Result<Option<String>, UpdateError> {
    if handoff_scheduled() {
        return Ok(None);
    }
    let kind = mmcl_core::install::update_kind();
    if !installs_in_app(kind) {
        return Ok(None);
    }
    let stager = UpdateStager::standard();
    let Some(staged) = stager.staged() else {
        return Ok(None);
    };
    if is_stale(&staged, running_version) {
        stager.clear()?;
        return Ok(None);
    }
    if !installs_on_quit(kind) || !should_install(&staged, kind, running_version) {
        return Ok(None);
    }
    install(&staged, false, running_version)?;
    Ok(Some(staged.version))
}

/// Startup housekeeping: removes a staged update the running version already has (an MSI or
/// PKG installed after the last exit, or a leftover), and the Windows helper copies earlier
/// updates left in the temp folder.
pub fn startup_housekeeping(running_version: &str) {
    if mmcl_core::build::is_unstamped(running_version) {
        return;
    }
    let stager = UpdateStager::standard();
    if let Some(staged) = stager.staged()
        && is_stale(&staged, running_version)
    {
        let _ = stager.clear();
    }
    #[cfg(windows)]
    windows_msi::sweep_old_helpers();
}

/// Java `LauncherUpdaterTest` and `MCLauncherUpdateDialogTest`.
#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_core::identity::RUST_RELEASE;
    use std::path::PathBuf;

    fn staged(version: &str, kind: UpdateKind) -> StagedUpdate {
        StagedUpdate {
            version: version.into(),
            kind,
            file: PathBuf::from("x"),
            sha256: "0".into(),
        }
    }

    #[test]
    fn routes() {
        assert_eq!(route_for(UpdateKind::Flatpak, true), Route::SoftwareStore);
        assert_eq!(route_for(UpdateKind::Flatpak, false), Route::SoftwareStore);
        assert_eq!(route_for(UpdateKind::LinuxAppImage, true), Route::InApp);
        assert_eq!(
            route_for(UpdateKind::LinuxAppImage, false),
            Route::ReleasePage
        );
        assert_eq!(route_for(UpdateKind::Unsupported, true), Route::ReleasePage);
        for k in UpdateKind::ALL {
            assert_eq!(installs_in_app(k), k.self_updating(), "{k:?}");
        }
    }

    #[test]
    fn permission_and_quit() {
        assert!(installs_on_quit(UpdateKind::LinuxAppImage));
        assert!(installs_on_quit(UpdateKind::WindowsMsiUser));
        assert!(installs_on_quit(UpdateKind::MacAppDmg));
        for k in [
            UpdateKind::LinuxDeb,
            UpdateKind::LinuxRpm,
            UpdateKind::MacAppPkg,
            UpdateKind::WindowsMsiSystem,
        ] {
            assert!(needs_permission(k));
            assert!(!installs_on_quit(k));
        }
        assert!(!installs_on_quit(UpdateKind::Flatpak));
    }

    #[test]
    fn stale_and_should_install() {
        let s = staged("2026.11.20", UpdateKind::LinuxAppImage);
        assert!(!is_stale(&s, "2026.11.10"));
        assert!(is_stale(&s, "2026.11.20"));
        assert!(is_stale(&s, "2026.12.1"));
        assert!(should_install(&s, UpdateKind::LinuxAppImage, "2026.11.10"));
        assert!(!should_install(&s, UpdateKind::LinuxDeb, "2026.11.10"));
        assert!(!should_install(&s, UpdateKind::LinuxAppImage, "2026.11.20"));
    }

    #[test]
    fn dialog_keys() {
        assert_eq!(
            ready_body_key(UpdateKind::MacAppPkg),
            "update.dialog.ready.bodyPkg"
        );
        assert_eq!(
            ready_body_key(UpdateKind::LinuxAppImage),
            "update.dialog.ready.body"
        );
        assert_eq!(
            ready_body_key(UpdateKind::WindowsMsiUser),
            "update.dialog.ready.body"
        );
        assert_eq!(
            ready_body_key(UpdateKind::WindowsMsiSystem),
            "update.dialog.ready.bodyPermission"
        );
        assert_eq!(
            ready_body_key(UpdateKind::LinuxDeb),
            "update.dialog.ready.bodyPermission"
        );
        assert_eq!(
            restart_button_key(UpdateKind::MacAppPkg),
            "update.dialog.button.closeAndInstall"
        );
        assert_eq!(
            restart_button_key(UpdateKind::LinuxDeb),
            "update.dialog.button.restart"
        );
    }

    #[test]
    fn plans_follow_the_identity() {
        let asset = ReleaseAsset {
            name: "mica-minecraft-launcher-rs_26.12.1-1_amd64.deb".into(),
            url: "https://g/x".into(),
            size: Some(10),
            sha256: Some("b".repeat(64)),
        };
        let release = ReleaseInfo {
            tag: "rs-26.12.1".into(),
            version: "26.12.1".into(),
            url: "https://g/r".into(),
            notes: None,
            assets: vec![asset.clone()],
        };
        let p = plan(
            release.clone(),
            UpdateKind::LinuxDeb,
            Arch::X64,
            &RUST_RELEASE,
        );
        assert_eq!(p.route, Route::InApp);
        assert_eq!(p.asset, Some(asset));
        let p = plan(
            release.clone(),
            UpdateKind::LinuxRpm,
            Arch::X64,
            &RUST_RELEASE,
        );
        assert_eq!(p.route, Route::ReleasePage);
        let p = plan(release, UpdateKind::Flatpak, Arch::X64, &RUST_RELEASE);
        assert_eq!(p.route, Route::SoftwareStore);
    }

    #[test]
    fn every_key_resolves() {
        for k in [
            "update.dialog.ready.bodyPkg",
            "update.dialog.ready.body",
            "update.dialog.ready.bodyPermission",
            "update.dialog.button.closeAndInstall",
            "update.dialog.button.restart",
            "update.dialog.failed.checksum",
            "update.dialog.failed.cancelled",
            "update.error.noChecksum",
            "update.error.wrongKind",
            "update.error.notAppImage",
            "update.error.notBundle",
            "update.error.packageManager",
            "log.update.appImage.confirmed",
            "log.update.appImage.rolledBack",
            "log.update.helper.notExited",
            "log.update.helper.installed",
            "log.update.helper.cancelled",
            "log.update.helper.failedCode",
            "log.update.helper.notStarted",
            "log.update.helper.relaunchFailed",
            "network.error.cancelled",
        ] {
            assert!(mmcl_i18n::contains(k), "{k}");
        }
    }
}
