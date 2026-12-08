// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Gamepad / handheld mode (Rust only).
//!
//! On a Steam Deck or another handheld the launcher favours controller-friendly behaviour: the
//! device-code sign-in (enter a code at microsoft.com/link on a phone) is the default instead of
//! the web view, and the UI can use larger targets and focus navigation. The mode is decided
//! from, highest priority first: the command line (`--gamepad`/`--handheld`/`--no-gamepad`), the
//! saved setting, then auto-detection from the environment Steam sets up.

/// What auto-detection recognised.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub enum HandheldKind {
    /// `SteamDeck=1`: launched by Steam on a Steam Deck.
    SteamDeck,
    /// `SteamOS=1`: running under SteamOS (Deck or another SteamOS handheld/console).
    SteamOs,
    /// `SteamGamepadUI=1`: launched from Steam's gamepad UI (Big Picture / Game Mode).
    SteamGamepadUi,
    /// Running inside the gamescope compositor (`XDG_CURRENT_DESKTOP=gamescope` or
    /// `GAMESCOPE_WAYLAND_DISPLAY` set).
    Gamescope,
}

impl HandheldKind {
    /// A stable lowercase name for logs and diagnostics.
    pub const fn as_str(self) -> &'static str {
        match self {
            HandheldKind::SteamDeck => "steam-deck",
            HandheldKind::SteamOs => "steamos",
            HandheldKind::SteamGamepadUi => "steam-gamepad-ui",
            HandheldKind::Gamescope => "gamescope",
        }
    }
}

/// Where the gamepad decision came from.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub enum GamepadSource {
    /// An explicit command-line switch.
    CommandLine,
    /// The saved setting.
    Config,
    /// Environment auto-detection.
    Detected(HandheldKind),
    /// Nothing said so; the desktop default (off).
    Default,
}

/// The resolved gamepad/handheld mode.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub struct GamepadMode {
    pub enabled: bool,
    pub source: GamepadSource,
}

impl GamepadMode {
    /// Resolves the mode: command line, then config, then detection, else off.
    pub fn resolve(
        flag: Option<bool>,
        config: Option<bool>,
        detected: Option<HandheldKind>,
    ) -> GamepadMode {
        if let Some(enabled) = flag {
            return GamepadMode {
                enabled,
                source: GamepadSource::CommandLine,
            };
        }
        if let Some(enabled) = config {
            return GamepadMode {
                enabled,
                source: GamepadSource::Config,
            };
        }
        match detected {
            Some(kind) => GamepadMode {
                enabled: true,
                source: GamepadSource::Detected(kind),
            },
            None => GamepadMode {
                enabled: false,
                source: GamepadSource::Default,
            },
        }
    }

    /// Whether the device-code sign-in should be the default flow (it is in gamepad mode).
    pub fn prefers_device_code_sign_in(&self) -> bool {
        self.enabled
    }
}

fn truthy(value: Option<String>) -> bool {
    value.is_some_and(|v| {
        let v = v.trim();
        v == "1" || v.eq_ignore_ascii_case("true") || v.eq_ignore_ascii_case("yes")
    })
}

/// Detects a handheld / gamepad environment from environment variables. Pure over `env`.
pub fn detect(env: &dyn Fn(&str) -> Option<String>) -> Option<HandheldKind> {
    if truthy(env("SteamDeck")) {
        return Some(HandheldKind::SteamDeck);
    }
    if truthy(env("SteamOS")) {
        return Some(HandheldKind::SteamOs);
    }
    if truthy(env("SteamGamepadUI")) {
        return Some(HandheldKind::SteamGamepadUi);
    }
    let desktop_is_gamescope = env("XDG_CURRENT_DESKTOP").is_some_and(|d| {
        d.split(':')
            .any(|part| part.trim().eq_ignore_ascii_case("gamescope"))
    });
    if desktop_is_gamescope || env("GAMESCOPE_WAYLAND_DISPLAY").is_some_and(|v| !v.is_empty()) {
        return Some(HandheldKind::Gamescope);
    }
    None
}

/// [`detect`], falling back to the hardware: a Steam Deck ([`is_steam_deck`]) counts as one even
/// when Steam did not start the launcher (Desktop Mode), as Java's `SteamDeck.isSteamDeck()`
/// makes the sign-in start with a code there. Pure over `env` and `steam_deck`.
pub fn detect_with_hardware(
    env: &dyn Fn(&str) -> Option<String>,
    steam_deck: bool,
) -> Option<HandheldKind> {
    detect(env).or(steam_deck.then_some(HandheldKind::SteamDeck))
}

/// [`detect_with_hardware`] over this process's environment and this computer.
pub fn detect_from_process_env() -> Option<HandheldKind> {
    detect_with_hardware(&process_env, is_steam_deck())
}

/// Reads one variable of this process's environment (lossy), the `env` the pure functions take.
pub fn process_env(name: &str) -> Option<String> {
    std::env::var_os(name).map(|v| v.to_string_lossy().into_owned())
}

// ---------------------------------------------------------------------------------------------
// Steam Deck hardware and Steam's Game Mode (Java `SteamDeck`, `SteamProcess.inGameMode` /
// `underGamescope`)

/// Whether DMI vendor and product name are a Steam Deck's: vendor `Valve`, product `Jupiter`
/// (LCD model) or `Galileo` (OLED model), ignoring case and surrounding whitespace (sysfs values
/// end in a newline). Pure (Java `SteamDeck.matches`).
pub fn steam_deck_dmi_matches(vendor: Option<&str>, product: Option<&str>) -> bool {
    let (Some(vendor), Some(product)) = (vendor, product) else {
        return false;
    };
    if !vendor.trim().eq_ignore_ascii_case("Valve") {
        return false;
    }
    let name = product.trim();
    name.eq_ignore_ascii_case("Jupiter") || name.eq_ignore_ascii_case("Galileo")
}

/// Whether this computer is a Steam Deck, from the firmware's DMI fields
/// (`/sys/devices/virtual/dmi/id/{sys_vendor,product_name}`). Read once; `false` off Linux and
/// whenever the files can't be read.
pub fn is_steam_deck() -> bool {
    static CACHED: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *CACHED.get_or_init(read_steam_deck)
}

#[cfg(target_os = "linux")]
fn read_steam_deck() -> bool {
    let read = |field: &str| {
        std::fs::read_to_string(std::path::Path::new("/sys/devices/virtual/dmi/id").join(field))
            .ok()
    };
    steam_deck_dmi_matches(
        read("sys_vendor").as_deref(),
        read("product_name").as_deref(),
    )
}

#[cfg(not(target_os = "linux"))]
fn read_steam_deck() -> bool {
    false
}

/// Whether this is the Steam Deck's Game Mode (`XDG_CURRENT_DESKTOP=gamescope`), where Steam is
/// the whole interface and can't be closed, and gamescope shows only the most recently mapped
/// window. Pure over `env` (Java `SteamProcess.inGameMode`).
pub fn in_steam_game_mode(env: &dyn Fn(&str) -> Option<String>) -> bool {
    env("XDG_CURRENT_DESKTOP").is_some_and(|d| d.eq_ignore_ascii_case("gamescope"))
}

/// Whether the launcher's windows are shown by gamescope: Game Mode, or a gamescope session
/// started some other way (`GAMESCOPE_WAYLAND_DISPLAY` set and not blank). Pure over `env`
/// (Java `SteamProcess.underGamescope`).
pub fn under_gamescope(env: &dyn Fn(&str) -> Option<String>) -> bool {
    in_steam_game_mode(env)
        || env("GAMESCOPE_WAYLAND_DISPLAY").is_some_and(|v| !v.trim().is_empty())
}

/// The `--gamepad` / `--no-gamepad` switch of this process: 0 unset, 1 on, 2 off.
static CLI_FLAG: std::sync::atomic::AtomicU8 = std::sync::atomic::AtomicU8::new(0);

/// Records the command-line gamepad switch ([`crate::args::gamepad_flag`]) for this process.
/// It wins over the saved setting and is never saved.
pub fn set_cli_flag(flag: Option<bool>) {
    let v = match flag {
        None => 0,
        Some(true) => 1,
        Some(false) => 2,
    };
    CLI_FLAG.store(v, std::sync::atomic::Ordering::Relaxed);
}

/// The command-line gamepad switch recorded with [`set_cli_flag`].
pub fn cli_flag() -> Option<bool> {
    match CLI_FLAG.load(std::sync::atomic::Ordering::Relaxed) {
        1 => Some(true),
        2 => Some(false),
        _ => None,
    }
}

/// The effective mode for this process: the command-line switch, the saved setting, then
/// detection from the process environment.
pub fn effective(config: Option<bool>) -> GamepadMode {
    GamepadMode::resolve(cli_flag(), config, detect_from_process_env())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env_of(pairs: &'static [(&'static str, &'static str)]) -> impl Fn(&str) -> Option<String> {
        move |name| {
            pairs
                .iter()
                .find(|(k, _)| *k == name)
                .map(|(_, v)| v.to_string())
        }
    }

    #[test]
    fn detects_steam_variables() {
        assert_eq!(
            detect(&env_of(&[("SteamDeck", "1")])),
            Some(HandheldKind::SteamDeck)
        );
        assert_eq!(
            detect(&env_of(&[("SteamOS", "1")])),
            Some(HandheldKind::SteamOs)
        );
        assert_eq!(
            detect(&env_of(&[("SteamGamepadUI", "1")])),
            Some(HandheldKind::SteamGamepadUi)
        );
        assert_eq!(
            detect(&env_of(&[("XDG_CURRENT_DESKTOP", "gamescope")])),
            Some(HandheldKind::Gamescope)
        );
        assert_eq!(
            detect(&env_of(&[("GAMESCOPE_WAYLAND_DISPLAY", "gamescope-0")])),
            Some(HandheldKind::Gamescope)
        );
        assert_eq!(
            detect(&env_of(&[("SteamOS", "1"), ("SteamDeck", "1")])),
            Some(HandheldKind::SteamDeck)
        );
    }

    #[test]
    fn ignores_false_and_unrelated_values() {
        assert_eq!(detect(&env_of(&[])), None);
        assert_eq!(detect(&env_of(&[("SteamDeck", "0")])), None);
        assert_eq!(detect(&env_of(&[("SteamOS", "")])), None);
        assert_eq!(detect(&env_of(&[("XDG_CURRENT_DESKTOP", "KDE")])), None);
        assert_eq!(detect(&env_of(&[("GAMESCOPE_WAYLAND_DISPLAY", "")])), None);
        assert_eq!(
            detect(&env_of(&[("SteamDeck", "true")])),
            Some(HandheldKind::SteamDeck)
        );
    }

    // Java `SteamDeckTest`.
    #[test]
    fn both_deck_models_are_recognised() {
        assert!(steam_deck_dmi_matches(Some("Valve\n"), Some("Jupiter\n")));
        assert!(steam_deck_dmi_matches(Some("Valve"), Some("Galileo")));
    }

    #[test]
    fn other_machines_are_not_decks() {
        assert!(!steam_deck_dmi_matches(
            Some("Valve"),
            Some("Some Future Device")
        ));
        assert!(!steam_deck_dmi_matches(
            Some("Other Vendor"),
            Some("Jupiter")
        ));
        assert!(!steam_deck_dmi_matches(None, Some("Jupiter")));
        assert!(!steam_deck_dmi_matches(Some("Valve"), None));
    }

    #[test]
    fn deck_detection_never_fails_off_a_deck() {
        // The test machines are not Decks; missing sysfs files must just say so.
        if !cfg!(target_os = "linux") {
            assert!(!is_steam_deck());
        }
    }

    #[test]
    fn a_deck_counts_as_a_handheld_without_steams_variables() {
        assert_eq!(
            detect_with_hardware(&env_of(&[]), true),
            Some(HandheldKind::SteamDeck)
        );
        assert_eq!(detect_with_hardware(&env_of(&[]), false), None);
        assert_eq!(
            detect_with_hardware(&env_of(&[("SteamGamepadUI", "1")]), true),
            Some(HandheldKind::SteamGamepadUi)
        );
    }

    // Java `SteamLibraryTest.gameModeAlwaysCountsAsRunning` and `SteamProcessGamescopeTest`.
    #[test]
    fn game_mode_is_gamescope_as_the_desktop() {
        assert!(in_steam_game_mode(&env_of(&[(
            "XDG_CURRENT_DESKTOP",
            "gamescope"
        )])));
        assert!(!in_steam_game_mode(&env_of(&[(
            "XDG_CURRENT_DESKTOP",
            "KDE"
        )])));
        assert!(!in_steam_game_mode(&env_of(&[])));
        assert!(under_gamescope(&env_of(&[(
            "XDG_CURRENT_DESKTOP",
            "gamescope"
        )])));
    }

    #[test]
    fn a_gamescope_display_is_gamescope_even_outside_game_mode() {
        let env = env_of(&[
            ("XDG_CURRENT_DESKTOP", "KDE"),
            ("GAMESCOPE_WAYLAND_DISPLAY", "gamescope-0"),
        ]);
        assert!(under_gamescope(&env));
        assert!(!in_steam_game_mode(&env), "Steam can still be closed there");
    }

    #[test]
    fn a_desktop_is_not_gamescope() {
        assert!(!under_gamescope(&env_of(&[("XDG_CURRENT_DESKTOP", "KDE")])));
        assert!(!under_gamescope(&env_of(&[(
            "GAMESCOPE_WAYLAND_DISPLAY",
            " "
        )])));
        assert!(!under_gamescope(&env_of(&[])));
    }

    #[test]
    fn resolution_precedence() {
        let deck = Some(HandheldKind::SteamDeck);
        let m = GamepadMode::resolve(Some(false), Some(true), deck);
        assert_eq!((m.enabled, m.source), (false, GamepadSource::CommandLine));
        let m = GamepadMode::resolve(None, Some(false), deck);
        assert_eq!((m.enabled, m.source), (false, GamepadSource::Config));
        let m = GamepadMode::resolve(None, None, deck);
        assert_eq!(
            (m.enabled, m.source),
            (true, GamepadSource::Detected(HandheldKind::SteamDeck))
        );
        assert!(m.prefers_device_code_sign_in());
        let m = GamepadMode::resolve(None, None, None);
        assert_eq!((m.enabled, m.source), (false, GamepadSource::Default));
        assert!(!m.prefers_device_code_sign_in());
        let m = GamepadMode::resolve(Some(true), None, None);
        assert!(m.enabled);
    }
}
