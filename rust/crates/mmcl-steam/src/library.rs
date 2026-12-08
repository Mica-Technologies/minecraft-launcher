// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Adds the launcher and its modpacks to a Steam library as non-Steam games, with artwork, and
//! removes them again (Java `SteamLibrary`). Steam must be closed while this runs (see
//! [`crate::process`]); the GUI arranges that.

use std::path::{Path, PathBuf};

use image::RgbaImage;

use crate::locator::{self, Account, SteamInstall};
use crate::shortcuts::{self, Owner};
use crate::{SteamError, artwork, vdf};

/// The launcher's icon, the logo of its own entry.
const LAUNCHER_ICON: &[u8] =
    include_bytes!("../../../../src/main/resources/micaminecraftlauncher.png");
/// The default background, the background of its own entry.
const DEFAULT_BACKGROUND: &[u8] =
    include_bytes!("../../../../src/main/resources/default_background.png");

/// Where entries go: one account of one Steam installation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Target {
    pub install: SteamInstall,
    pub account: Account,
}

impl Target {
    /// `userdata/<account>/config/shortcuts.vdf`.
    pub fn shortcuts_file(&self) -> PathBuf {
        self.install
            .config(self.account.account_id)
            .join("shortcuts.vdf")
    }

    /// `userdata/<account>/config/grid`.
    pub fn grid_folder(&self) -> PathBuf {
        self.install.config(self.account.account_id).join("grid")
    }

    /// The account's label in the account picker: its Steam name, else
    /// `steam.add.account.unnamed` with its ID.
    pub fn label(&self) -> String {
        if self.account.persona_name.trim().is_empty() {
            mmcl_i18n::tf!(
                "steam.add.account.unnamed",
                self.account.account_id.to_string()
            )
        } else {
            self.account.persona_name.clone()
        }
    }
}

/// One entry to add.
#[derive(Debug, Clone)]
pub struct Request {
    /// The title in the library.
    pub app_name: String,
    /// [`shortcuts::launcher_options`] or [`shortcuts::pack_options`].
    pub launch_options: String,
    /// The logo for the artwork.
    pub logo: Option<RgbaImage>,
    /// The background for the artwork.
    pub background: Option<RgbaImage>,
}

/// Every account of every Steam installation that entries can be added to, the most recently
/// used first. Flatpak Steam is left out for now: its entries run inside Steam's sandbox and
/// need a `flatpak-spawn --host` wrapper that isn't built yet.
pub fn targets() -> Vec<Target> {
    targets_from(locator::find(), locator::accounts)
}

/// [`targets`] over given installations. Pure apart from `accounts_of`, for tests.
pub fn targets_from(
    installs: Vec<SteamInstall>,
    accounts_of: impl Fn(&SteamInstall) -> Vec<Account>,
) -> Vec<Target> {
    let mut targets: Vec<Target> = installs
        .into_iter()
        .filter(|i| !i.flatpak)
        .flat_map(|install| {
            accounts_of(&install)
                .into_iter()
                .map(move |account| Target {
                    install: install.clone(),
                    account,
                })
                .collect::<Vec<_>>()
        })
        .collect();
    targets.sort_by(|a, b| {
        b.account
            .most_recent
            .cmp(&a.account.most_recent)
            .then(b.account.timestamp.cmp(&a.account.timestamp))
    });
    targets
}

/// The launcher's own entry, titled `app_name`, with the launcher's icon as its logo and the
/// default background.
pub fn launcher_request(app_name: &str) -> Request {
    Request {
        app_name: app_name.to_string(),
        launch_options: shortcuts::launcher_options(),
        logo: artwork::decode(LAUNCHER_ICON),
        background: artwork::decode(DEFAULT_BACKGROUND),
    }
}

/// A modpack's entry: titled with the pack's name, started with `--steam "<name>"`, quoted for
/// the platform Steam runs on.
pub fn pack_request(pack_name: &str, logo: Option<&Path>, background: Option<&Path>) -> Request {
    Request {
        app_name: pack_name.to_string(),
        launch_options: shortcuts::pack_options(pack_name, cfg!(windows)),
        logo: artwork::read(logo),
        background: artwork::read(background),
    }
}

/// Adds (or updates) entries in the target's library. Steam must be closed. A damaged list is
/// never overwritten.
pub fn add(
    target: &Target,
    program: &Path,
    requests: &[Request],
    owner: &Owner,
) -> Result<(), SteamError> {
    let mut root = read_shortcuts(target)?;
    let exe = program.display().to_string();
    let start_dir = program
        .parent()
        .map(|p| p.display().to_string())
        .unwrap_or_else(|| exe.clone());
    for request in requests {
        let mut entry = shortcuts::Entry {
            app_name: request.app_name.clone(),
            exe: exe.clone(),
            start_dir: start_dir.clone(),
            icon: String::new(),
            launch_options: request.launch_options.clone(),
        };
        let app_id = shortcuts::upsert(&mut root, &entry, owner);
        let icon = artwork::write(
            &target.grid_folder(),
            shortcuts::grid_id(app_id),
            request.logo.as_ref(),
            request.background.as_ref(),
        )?;
        entry.icon = icon.display().to_string();
        shortcuts::upsert(&mut root, &entry, owner);
    }
    write_shortcuts(target, &root)
}

/// Removes this launcher's entry with these launch options, and its artwork. Steam must be
/// closed. `true` when there was such an entry.
pub fn remove(target: &Target, launch_options: &str, owner: &Owner) -> Result<bool, SteamError> {
    let mut root = read_shortcuts(target)?;
    let Some(app_id) = shortcuts::remove(&mut root, launch_options, owner) else {
        return Ok(false);
    };
    write_shortcuts(target, &root)?;
    if app_id != 0 {
        for file in artwork::files(&target.grid_folder(), shortcuts::grid_id(app_id)) {
            match std::fs::remove_file(&file) {
                Err(e) if e.kind() != std::io::ErrorKind::NotFound => return Err(e.into()),
                _ => {}
            }
        }
    }
    Ok(true)
}

/// Whether the target's library has this launcher's entry with these launch options.
pub fn has(target: &Target, launch_options: &str, owner: &Owner) -> bool {
    read_shortcuts(target)
        .map(|root| shortcuts::find(&root, launch_options, owner).is_some())
        .unwrap_or(false)
}

fn read_shortcuts(target: &Target) -> Result<vdf::Node, SteamError> {
    let file = target.shortcuts_file();
    match std::fs::read(&file) {
        Ok(data) if data.is_empty() => Ok(shortcuts::empty_root()),
        Ok(data) => Ok(vdf::read(&data)?),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(shortcuts::empty_root()),
        Err(e) => Err(e.into()),
    }
}

/// Writes through a temporary file, keeping the previous list as `shortcuts.vdf.bak`.
fn write_shortcuts(target: &Target, root: &vdf::Node) -> Result<(), SteamError> {
    let bytes = vdf::write(root)?;
    let file = target.shortcuts_file();
    let dir = file.parent().expect("shortcuts.vdf has a folder");
    std::fs::create_dir_all(dir)?;
    if file.exists() {
        std::fs::copy(&file, dir.join("shortcuts.vdf.bak"))?;
    }
    let temp = dir.join("shortcuts.vdf.tmp");
    std::fs::write(&temp, bytes)?;
    std::fs::rename(&temp, &file)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    //! Java `SteamLibraryTest` (library part).
    use super::*;

    const PROGRAM: &str = "/home/player/Applications/Mica-Minecraft-Launcher.AppImage";

    fn target(root: &Path) -> Target {
        Target {
            install: SteamInstall {
                root: root.to_path_buf(),
                flatpak: false,
            },
            account: Account {
                account_id: 101,
                persona_name: String::new(),
                timestamp: 0,
                most_recent: true,
            },
        }
    }

    fn pack(name: &str) -> Request {
        Request {
            app_name: name.into(),
            launch_options: shortcuts::pack_options(name, false),
            logo: Some(RgbaImage::new(400, 200)),
            background: Some(RgbaImage::new(1280, 720)),
        }
    }

    fn shortcuts_of(target: &Target) -> vdf::Node {
        vdf::read(&std::fs::read(target.shortcuts_file()).unwrap()).unwrap()
    }

    const ANY: Owner = Owner::AnyProgram;

    #[test]
    fn adds_entries_with_artwork_to_an_account_without_shortcuts_yet() {
        let dir = tempfile::tempdir().unwrap();
        let target = target(dir.path());
        let program = Path::new(PROGRAM);
        add(&target, program, &[pack("Skyward Isles")], &ANY).unwrap();
        let root = shortcuts_of(&target);
        let s = root.get_node("shortcuts").unwrap().get_node("0").unwrap();
        let grid = shortcuts::grid_id(s.get_int("appid", 0));
        assert_eq!(
            s.get_string("Exe"),
            Some(shortcuts::quoted(&program.display().to_string()))
        );
        assert_eq!(
            s.get_string("StartDir"),
            Some(shortcuts::quoted(
                &program.parent().unwrap().display().to_string()
            ))
        );
        assert_eq!(
            s.get_string("icon"),
            Some(
                target
                    .grid_folder()
                    .join(format!("{grid}_icon.png"))
                    .display()
                    .to_string()
            )
        );
        for file in artwork::files(&target.grid_folder(), grid) {
            assert!(file.exists(), "{}", file.display());
        }
        let portrait = image::open(target.grid_folder().join(format!("{grid}p.png"))).unwrap();
        assert_eq!(portrait.width(), 600);
        let hero = image::open(target.grid_folder().join(format!("{grid}_hero.png"))).unwrap();
        assert_eq!(hero.height(), 620);
        assert_eq!(
            std::fs::read_to_string(target.grid_folder().join(format!("{grid}.json"))).unwrap(),
            artwork::LOGO_POSITION_JSON
        );
        assert!(has(
            &target,
            &shortcuts::pack_options("Skyward Isles", false),
            &ANY
        ));
    }

    #[test]
    fn adding_again_updates_and_removing_cleans_up() {
        let dir = tempfile::tempdir().unwrap();
        let target = target(dir.path());
        let program = Path::new(PROGRAM);
        add(
            &target,
            program,
            &[pack("Alto"), launcher_request("Mica Minecraft Launcher")],
            &ANY,
        )
        .unwrap();
        add(&target, program, &[pack("Alto")], &ANY).unwrap();
        let root = shortcuts_of(&target);
        let list = root.get_node("shortcuts").unwrap();
        assert_eq!(list.entries().len(), 2);
        let grid = shortcuts::grid_id(list.get_node("0").unwrap().get_int("appid", 0));
        let alto = shortcuts::pack_options("Alto", false);
        assert!(remove(&target, &alto, &ANY).unwrap());
        assert!(!remove(&target, &alto, &ANY).unwrap());
        assert!(!target.grid_folder().join(format!("{grid}p.png")).exists());
        assert!(has(&target, &shortcuts::launcher_options(), &ANY));
        assert!(
            target
                .shortcuts_file()
                .with_file_name("shortcuts.vdf.bak")
                .exists()
        );
    }

    #[test]
    fn a_damaged_shortcut_list_is_never_overwritten() {
        let dir = tempfile::tempdir().unwrap();
        let target = target(dir.path());
        std::fs::create_dir_all(target.shortcuts_file().parent().unwrap()).unwrap();
        let damaged = [0x00u8, b's', b'h'];
        std::fs::write(target.shortcuts_file(), damaged).unwrap();
        assert!(matches!(
            add(&target, Path::new(PROGRAM), &[pack("Alto")], &ANY),
            Err(SteamError::Vdf(_))
        ));
        assert_eq!(std::fs::read(target.shortcuts_file()).unwrap(), damaged);
    }

    #[test]
    fn flatpak_steam_is_left_out_and_the_latest_account_comes_first() {
        let install = |root: &str, flatpak| SteamInstall {
            root: PathBuf::from(root),
            flatpak,
        };
        let account = |id, ts, recent| Account {
            account_id: id,
            persona_name: String::new(),
            timestamp: ts,
            most_recent: recent,
        };
        let targets = targets_from(
            vec![
                install("/a", false),
                install("/flatpak", true),
                install("/b", false),
            ],
            |i| {
                if i.root == Path::new("/a") {
                    vec![account(1, 10, false)]
                } else {
                    vec![account(2, 5, true), account(3, 20, false)]
                }
            },
        );
        let ids: Vec<u64> = targets.iter().map(|t| t.account.account_id).collect();
        assert_eq!(ids, vec![2, 3, 1]);
        assert!(targets.iter().all(|t| !t.install.flatpak));
    }

    #[test]
    fn the_launcher_entry_has_its_own_art() {
        let r = launcher_request("Mica Minecraft Launcher (Rust)");
        assert_eq!(r.launch_options, "--steam");
        assert!(r.logo.is_some());
        assert!(r.background.is_some());
    }
}
