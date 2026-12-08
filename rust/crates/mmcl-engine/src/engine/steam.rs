// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! "Add to Steam" (Java `SteamLibrary` as `SteamEntryFlow` uses it): the engine side of adding
//! the launcher and its modpacks to a Steam library, removing them again, and closing and
//! starting Steam around the change. The dialogs live in `mmcl-ui` (`steam`); the file formats
//! and Steam process control in `mmcl-steam`.
//!
//! Entries run this launcher's program (the AppImage file on Linux) with `--steam` or
//! `--steam "<pack>"`. Which existing entries count as this launcher's follows the identity:
//! the side-by-side Rust build only touches entries whose `Exe` is its own program, so the Java
//! launcher's entries (same launch options) are left alone ([`mmcl_steam::Owner`]).

use std::path::PathBuf;
use std::time::Duration;

use mmcl_steam::{Owner, library, shortcuts};
pub use mmcl_steam::{SteamInstall, Target as SteamTarget};

use super::Engine;
use crate::error::{EngineError, EngineResult};
use crate::model::PackId;

/// How long Steam gets to close itself.
const STEAM_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(30);

fn owner(program: &std::path::Path) -> Owner {
    Owner::for_identity(mmcl_core::AppIdentity::current().kind, program)
}

fn failed(e: mmcl_steam::SteamError) -> EngineError {
    EngineError::Other(e.localized())
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> EngineResult<T> {
    tokio::task::spawn_blocking(f)
        .await
        .map_err(|e| EngineError::Other(e.to_string()))
}

impl Engine {
    /// The program Steam entries run: the installed launcher executable, or the AppImage file.
    /// `None` outside an installed copy (a cargo build), where there is nothing stable for Steam
    /// to start.
    pub fn steam_program(&self) -> Option<PathBuf> {
        mmcl_platform::register::launcher_exe_path()
    }

    /// Whether this is the Steam Deck's Game Mode, where Steam can't be closed.
    pub fn steam_in_game_mode(&self) -> bool {
        mmcl_core::handheld::in_steam_game_mode(&mmcl_core::handheld::process_env)
    }

    /// Every account of every (non-Flatpak) Steam installation, the most recently used first.
    pub async fn steam_targets(&self) -> EngineResult<Vec<SteamTarget>> {
        blocking(library::targets).await
    }

    /// The Steam libraries that hold this launcher's entry for a pack.
    pub async fn steam_targets_with_pack(&self, pack_name: &str) -> EngineResult<Vec<SteamTarget>> {
        let Some(program) = self.steam_program() else {
            return Ok(Vec::new());
        };
        let options = shortcuts::pack_options(pack_name, cfg!(windows));
        blocking(move || {
            let owner = owner(&program);
            library::targets()
                .into_iter()
                .filter(|t| library::has(t, &options, &owner))
                .collect()
        })
        .await
    }

    /// Whether a Steam client runs for this user (always in Game Mode).
    pub async fn steam_is_running(&self) -> EngineResult<bool> {
        blocking(mmcl_steam::process::is_running).await
    }

    /// Asks Steam to close and waits (up to 30 s). `true` once it has.
    pub async fn steam_shutdown(&self, install: SteamInstall) -> EngineResult<bool> {
        blocking(move || mmcl_steam::process::shutdown(&install, STEAM_SHUTDOWN_TIMEOUT)).await
    }

    /// Starts Steam again (logged, never fails the caller).
    pub fn steam_start(&self, install: &SteamInstall) {
        if let Err(e) = mmcl_steam::process::start(install) {
            mmcl_log::warn_silent(&mmcl_i18n::tf!("log.steam.restartFailed", e.to_string()));
        }
    }

    /// Adds (or updates) the launcher's own entry. Steam must be closed.
    pub async fn steam_add_launcher(&self, target: SteamTarget) -> EngineResult<()> {
        let program = self.require_steam_program()?;
        let name = mmcl_core::AppIdentity::current().display_name;
        blocking(move || {
            library::add(
                &target,
                &program,
                &[library::launcher_request(name)],
                &owner(&program),
            )
        })
        .await?
        .map_err(failed)
    }

    /// Adds (or updates) a pack's entry, with art from its first logo and background. Steam
    /// must be closed.
    pub async fn steam_add_pack(&self, target: SteamTarget, id: &PackId) -> EngineResult<()> {
        let program = self.require_steam_program()?;
        let name = self.require_installed(id)?.name();
        let (logo, background) = {
            let images = self.pack_images(id);
            (
                images.logos.into_iter().next(),
                images.backgrounds.into_iter().next(),
            )
        };
        blocking(move || {
            let request = library::pack_request(&name, logo.as_deref(), background.as_deref());
            library::add(&target, &program, &[request], &owner(&program))
        })
        .await?
        .map_err(failed)
    }

    /// Removes this launcher's entry for a pack, and its artwork. Steam must be closed. `true`
    /// when there was one.
    pub async fn steam_remove_pack(
        &self,
        target: SteamTarget,
        pack_name: &str,
    ) -> EngineResult<bool> {
        let program = self.require_steam_program()?;
        let options = shortcuts::pack_options(pack_name, cfg!(windows));
        blocking(move || library::remove(&target, &options, &owner(&program)))
            .await?
            .map_err(failed)
    }

    fn require_steam_program(&self) -> EngineResult<PathBuf> {
        self.steam_program().ok_or_else(|| {
            EngineError::Other(mmcl_i18n::t!("steam.add.error.notInstalled").into_owned())
        })
    }
}
