// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Steam library integration (Java `steam/`): adds the launcher and its modpacks to a Steam
//! library as non-Steam games, with artwork, and removes them again.
//!
//! | Module | Java | Owns |
//! |---|---|---|
//! | [`vdf`] | `BinaryVdf` | Steam's binary KeyValues (`shortcuts.vdf`), byte-exact round trip |
//! | [`text_vdf`] | `SteamLocator.TextVdf` | text KeyValues (`loginusers.vdf`) |
//! | [`shortcuts`] | `SteamShortcuts` | the entries the launcher writes, app IDs, finding its own entries |
//! | [`locator`] | `SteamLocator` | Steam installations and accounts on every OS |
//! | [`artwork`] | `SteamArtwork` | grid, hero, logo and icon images |
//! | [`library`] | `SteamLibrary` | add / update / remove entries of one account |
//! | [`process`] | `SteamProcess` | is Steam running, close it, start it |
//!
//! Steam reads its shortcut list only when it starts and writes it back when it exits, so
//! entries are changed while Steam is closed; the GUI's flow (`mmcl-ui` `steam`) arranges that.
//! The Steam Deck hardware check and the Game Mode / gamescope predicates live in
//! [`mmcl_core::handheld`], because the config default and the sign-in need them too.
//!
//! **Own entries:** an entry is the launcher's when its `LaunchOptions` start with `--steam` and
//! equal the wanted options. With the Java identity that is all, so entries the Java launcher
//! wrote are this launcher's too. The side-by-side build (`IdentityKind::RustSideBySide`) writes
//! the same options as the Java launcher beside it, so it also requires the entry's `Exe` to be
//! its own program ([`shortcuts::Owner`]) and never changes or removes Java's entries.

pub mod artwork;
pub mod library;
pub mod locator;
pub mod process;
pub mod shortcuts;
pub mod text_vdf;
pub mod vdf;

pub use library::{Request, Target};
pub use locator::{Account, SteamInstall};
pub use shortcuts::Owner;

/// What can go wrong while changing a Steam library.
#[derive(Debug, thiserror::Error)]
pub enum SteamError {
    /// `shortcuts.vdf` is not valid binary VDF; it is never overwritten.
    #[error(transparent)]
    Vdf(#[from] vdf::VdfError),
    /// A file couldn't be read or written.
    #[error("{0}")]
    Io(#[from] std::io::Error),
    /// An artwork image couldn't be made or written.
    #[error("{0}")]
    Image(#[from] image::ImageError),
}

impl SteamError {
    /// The localized text for the `{0}` slot of `steam.add.error.failed` /
    /// `steam.remove.error.failed`.
    pub fn localized(&self) -> String {
        match self {
            SteamError::Vdf(e) => e.localized(),
            SteamError::Io(e) => mmcl_i18n::tf!("steam.error.io", e.to_string()),
            SteamError::Image(e) => mmcl_i18n::tf!("steam.error.image", e.to_string()),
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn every_steam_key_exists() {
        for k in [
            "steam.error.io",
            "steam.error.image",
            "steam.error.damaged",
            "steam.error.nul",
        ] {
            assert!(mmcl_i18n::contains(k), "{k}");
        }
    }
}
