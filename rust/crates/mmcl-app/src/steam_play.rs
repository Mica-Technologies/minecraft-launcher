// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! A modpack started from its Steam library entry (`--steam "<pack>"`, Java `SteamPlaySession`):
//! the launcher starts the pack as soon as the main screen is up and quits when the game ends,
//! so Steam, which counts the game as running until every process it started has exited,
//! returns to the library with the game.
//!
//! In the Steam Deck's Game Mode, gamescope shows a single window, preferring the one mapped
//! last; a launcher window shown after the game (Running Games refreshing, a notification) would
//! cover it. So there the launcher's windows are closed while the game runs (GPUI has no
//! per-window hide, and gamescope has no window manager to minimise into), and the main window
//! is rebuilt if the launcher has to come back. If the launch fails or the game crashes, the
//! windows come back and the launcher stays open, so the error can be read.

use gpui::{App, AsyncApp};
use mmcl_engine::{Engine, EngineEvent, PackSummary, SessionInfo, SessionPhase};

/// What to do when the pack's session changes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Step {
    /// Nothing yet.
    None,
    /// The game is up in Game Mode: hide the launcher's windows.
    HideWindows,
    /// The game ended normally (or the launch was cancelled): quit, back to Steam.
    Quit,
    /// The launch failed or the game crashed: show the launcher and stop following.
    ShowWindows,
}

/// What the session's phase means for a Steam start. Pure (Java `SteamPlaySession.decide`).
pub fn decide(phase: SessionPhase, game_mode: bool, other_games_running: bool) -> Step {
    match phase {
        SessionPhase::Preparing => Step::None,
        SessionPhase::Running => {
            if game_mode {
                Step::HideWindows
            } else {
                Step::None
            }
        }
        SessionPhase::Exited | SessionPhase::Cancelled => {
            if other_games_running {
                Step::None
            } else {
                Step::Quit
            }
        }
        SessionPhase::Crashed | SessionPhase::Failed => Step::ShowWindows,
    }
}

/// The newest session of the pack.
fn latest_for(engine: &Engine, pack: &PackSummary) -> Option<SessionInfo> {
    engine
        .sessions()
        .into_iter()
        .filter(|s| s.pack == pack.id)
        .max_by_key(|s| s.id)
}

/// Starts the pack named on a `--steam "<pack>"` command line, once the main screen is up,
/// and follows its session. A pack that isn't installed leaves the launcher open on its main
/// screen (logged, no dialog).
pub fn start(cx: &mut App, engine: &Engine, selection: &str) {
    let Some(pack) = engine.find_installed_by_name(selection) else {
        tracing::warn!(
            "{}",
            mmcl_i18n::tf!("log.steam.packNotInstalled", selection)
        );
        return;
    };
    let game_mode = mmcl_core::handheld::in_steam_game_mode(&mmcl_core::handheld::process_env);
    // Subscribed before the launch, so no phase change is missed.
    let rx = engine.subscribe();
    mmcl_ui::screens::home_browse::start_play(cx, &pack);
    let engine = engine.clone();
    cx.spawn(async move |cx| follow(cx, engine, pack, game_mode, rx).await)
        .detach();
}

async fn follow(
    cx: &mut AsyncApp,
    engine: Engine,
    pack: PackSummary,
    game_mode: bool,
    mut rx: tokio::sync::broadcast::Receiver<EngineEvent>,
) {
    use tokio::sync::broadcast::error::RecvError;
    let mut hidden = false;
    // The pack's session as last announced on the bus, for when it has already left the
    // registry (dismissed, or pruned past the 20-entry limit) by the time it is re-read.
    let mut announced: Option<SessionInfo> = None;
    loop {
        let current = match (latest_for(&engine, &pack), announced.take()) {
            (Some(listed), Some(seen)) if seen.id > listed.id => Some(seen),
            (Some(listed), _) => Some(listed),
            (None, seen) => seen,
        };
        if let Some(session) = current {
            let others = engine.active_sessions().iter().any(|s| s.id != session.id);
            match decide(session.phase, game_mode, others) {
                Step::None => {}
                Step::HideWindows => {
                    if !hidden {
                        hidden = true;
                        cx.update(hide_windows);
                    }
                }
                Step::Quit => {
                    cx.update(crate::gui::close_app);
                    return;
                }
                Step::ShowWindows => {
                    let id = session.id;
                    cx.update(|cx| show_windows(cx, hidden, id));
                    return;
                }
            }
        }
        // Wait for the next session change (or a lag, after which the state is re-read). tokio's
        // broadcast channel needs no tokio runtime to be awaited.
        loop {
            match rx.recv().await {
                Ok(EngineEvent::SessionStarted(info) | EngineEvent::SessionChanged(info)) => {
                    if info.pack == pack.id {
                        announced = Some((*info).clone());
                    }
                    break;
                }
                Ok(EngineEvent::SessionRemoved(_)) | Err(RecvError::Lagged(_)) => break,
                Ok(_) => {}
                Err(RecvError::Closed) => return,
            }
        }
    }
}

/// Game Mode: the game gets the screen. The Running Games view goes unless a game is still
/// preparing, and the main window is closed (the app keeps running: quitting is explicit).
fn hide_windows(cx: &mut App) {
    mmcl_running_games::hide_unless_preparing(cx);
    mmcl_ui::shell::exit(cx);
}

/// The launch failed or the game crashed: bring the launcher back with the session's tab.
fn show_windows(cx: &mut App, hidden: bool, session: mmcl_engine::SessionId) {
    if hidden {
        crate::gui::reopen_main_window(cx);
    }
    mmcl_running_games::show_session(cx, session);
}

#[cfg(test)]
mod tests {
    //! Java `SteamPlaySessionTest`.
    use super::*;

    #[test]
    fn preparing_changes_nothing() {
        assert_eq!(decide(SessionPhase::Preparing, true, false), Step::None);
    }

    #[test]
    fn the_running_game_gets_the_screen_only_in_game_mode() {
        assert_eq!(
            decide(SessionPhase::Running, true, false),
            Step::HideWindows
        );
        assert_eq!(decide(SessionPhase::Running, false, false), Step::None);
    }

    #[test]
    fn a_normal_end_or_cancel_returns_to_steam() {
        assert_eq!(decide(SessionPhase::Exited, true, false), Step::Quit);
        assert_eq!(decide(SessionPhase::Cancelled, false, false), Step::Quit);
    }

    #[test]
    fn another_running_game_keeps_the_launcher_open() {
        assert_eq!(decide(SessionPhase::Exited, true, true), Step::None);
    }

    #[test]
    fn a_failure_stays_on_screen_to_be_read() {
        assert_eq!(
            decide(SessionPhase::Crashed, true, false),
            Step::ShowWindows
        );
        assert_eq!(decide(SessionPhase::Failed, false, true), Step::ShowWindows);
    }

    #[test]
    fn the_steam_log_key_exists() {
        assert!(mmcl_i18n::english("log.steam.packNotInstalled").is_some());
    }
}
