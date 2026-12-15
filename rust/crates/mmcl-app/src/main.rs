// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The Mica Minecraft Launcher executable (core-config-i18n §5 and §6, packaging-ci §3.7).
//!
//! Order of `main`, each step before anything the next one needs:
//!
//! 1. Helper processes: `--apply-update` (the Windows MSI update helper, a temp copy of this
//!    executable), and those whose stdout is a protocol: `--rgb-helper` (vendor RGB SDKs) and
//!    `--mcp` (the MCP stdio relay). No logger, no startup record, nothing else on stdout.
//! 2. The startup guard: panic hook and the `startup.log` launch line.
//! 3. `--msa-signin` (the web-view sign-in helper) and `--diag-manifest`.
//! 4. Platform hardening, the TUI flag, the console attach for terminal modes, the console
//!    logger.
//! 5. The single-instance lock; a second launch hands its deep link to the first and exits,
//!    unless the first has frozen and the user chose to end it: then it starts in its place.
//! 6. The session: argument grammar, game mode, the engine, the locale, the session log file,
//!    then the GUI, the terminal UI or the headless server.

#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

mod bundled;
mod core_dumps;
mod deeplink;
mod detail_hooks;
mod dialogs;
mod gamepad;
mod gui;
mod lifecycle;
mod mcp_glue;
mod second_launch;
mod server;
mod services;
mod signals;
mod startup_failure;
mod startup_guard;
mod steam_play;
mod ui_sink;
mod watchdog;

#[cfg(test)]
mod smoke_test;

use mmcl_core::args::{binary_name, usage_synopsis};
use mmcl_core::{CommandLine, GameMode, ModeAction, PreSession};
use mmcl_engine::{Engine, EngineOptions};
use mmcl_i18n::{t, tf};

use crate::startup_guard::DialogLevel;

fn main() {
    std::process::exit(run());
}

fn run() -> i32 {
    // 0. DLL search hardening before anything else, helpers included: the RGB helper loads
    // vendor SDK DLLs by name, and every helper below runs in its own process.
    #[cfg(windows)]
    mmcl_platform::win::harden_dll_search();
    // No core dumps of this process on Linux and macOS (it will hold sign-in tokens); before
    // any helper or the session loads one. Best effort: startup never stops for it.
    let _ = core_dumps::disable();

    // Cold-start timing is opt-in (MMCL_PROFILE_OUTPUT) and only ever written once the main
    // window paints, so the helpers below never write a row.
    mmcl_util::profiler::anchor();
    mmcl_util::profiler::mark(mmcl_util::profiler::phase::MAIN_ENTRY);
    let cl = CommandLine::from_env();

    // 1. Protocol helpers. The Windows update helper is a copy of this executable in the temp
    // folder; it installs the MSI once the launcher has exited (packaging-ci §8.5).
    if mmcl_update::windows_msi::helper_requested(&cl.raw) {
        return mmcl_update::windows_msi::run_helper(&cl.raw);
    }
    if mmcl_rgb::helper::helper_requested(&cl.raw) {
        return mmcl_rgb::helper::run_helper(&cl.raw);
    }
    if cl.pre_session == PreSession::Mcp {
        let (stdin, stdout, stderr) = (std::io::stdin(), std::io::stdout(), std::io::stderr());
        return mmcl_mcp::relay::run(
            &mmcl_mcp::endpoint::default_path(),
            stdin.lock(),
            stdout.lock(),
            stderr.lock(),
        );
    }

    // 2. Startup guard.
    startup_guard::install(cl.raw.len(), cl.pre_session.records_launch());

    // 3. Other pre-session forms.
    match &cl.pre_session {
        PreSession::MsaSignin(args) => return mmcl_signin_webview::run_helper(args),
        PreSession::DiagManifest(url) => {
            startup_guard::attach_console();
            let stdout = std::io::stdout();
            let mut out = stdout.lock();
            return mmcl_engine::diag::run_manifest_diagnostic(url.as_str(), &mut out);
        }
        PreSession::Mcp | PreSession::Normal => {}
    }

    // 4. Hardening, terminal modes, console logger.
    mmcl_platform::early_init();
    mmcl_core::handheld::set_cli_flag(cl.gamepad_flag);
    if cl.tui {
        mmcl_tui::enable();
    }
    let terminal_mode = cl.tui || !cl.likely_client() || cl.session.invalid;
    if terminal_mode {
        startup_guard::attach_console_for(
            cl.tui,
            mmcl_core::mode::is_headless(&|k| std::env::var(k).ok()),
        );
    } else if !mmcl_core::mode::is_headless(&|k| std::env::var(k).ok()) {
        // A GUI start: a failure before the window shows the "couldn't start" dialog.
        startup_failure::allow();
    }
    let info = mmcl_core::build::info();
    mmcl_log::install_console(info.app_name, info.is_dev, cl.tui);

    // 5. Single instance, for the client only. An explicit server (`-s`) runs in its own
    // working directory and shares nothing with the client's data folder; taking the lock
    // turned it away whenever the GUI was open (it was handed over as a plain "open" and the
    // server never started), and it would also stop two servers in different folders.
    let explicit_server = cl.session.mode_action == ModeAction::Server;
    // A second launch that ended a frozen copy holds the lock now and starts in its place.
    if !explicit_server && !mmcl_platform::single_instance::try_acquire() {
        let headless = mmcl_core::mode::is_headless(&|k| std::env::var(k).ok());
        match second_launch::run(&cl.raw, cl.tui, headless || !cl.likely_client()) {
            second_launch::Outcome::Exit(code) => return code,
            second_launch::Outcome::TakeOver => {}
        }
    }

    // 6. The session.
    let code = session(&cl);
    if !explicit_server {
        mmcl_platform::single_instance::release();
    }
    code
}

/// The session (core-config-i18n §6.2) for an argv that passed the pre-session checks.
fn session(cl: &CommandLine) -> i32 {
    mmcl_util::profiler::mark(mmcl_util::profiler::phase::SESSION_START);
    let args = cl.session.clone();
    if args.invalid {
        let msg = format!(
            "{}\n{}: {}",
            t!("INVALID_ARGS_SPECIFIED_TEXT"),
            t!("USAGE_TEXT"),
            usage_synopsis(&binary_name())
        );
        mmcl_log::error_silent(&msg);
        return 1;
    }
    let (mode, inferred) = match args.mode_action {
        ModeAction::Client => (GameMode::Client, false),
        ModeAction::Server => (GameMode::Server, false),
        ModeAction::Infer | ModeAction::None => (mmcl_core::mode::infer(), true),
    };
    mmcl_core::mode::set(mode);
    let mode_name = format!("{mode:?}").to_uppercase();
    if inferred {
        mmcl_log::std(&tf!("log.app.gameModeInferred", mode_name));
    } else {
        mmcl_log::std(&tf!("log.app.gameModeSet", mode_name));
    }

    let mut options = EngineOptions::for_mode(mode);
    options.tui = cl.tui;
    // The engine follows the newest running game for RGB and Discord in every mode; the
    // terminal UI no longer runs a follower of its own.
    options.follow_running_games = true;
    options.web_view_supported = mmcl_signin_webview::is_supported();
    // A headless server needs none of the GUI's background work, and loads its pack list
    // itself (blocking on the revalidation).
    options.start_background_work = mode != GameMode::Server;
    // A GUI start plans the offer to bring things over from the side-by-side folder now:
    // whether the main folder had settings must be read before the engine writes defaults.
    if mode == GameMode::Client && !cl.tui {
        dialogs::side_by_side::snapshot();
    }
    let engine = match Engine::new(options) {
        Ok(e) => e,
        Err(e) => {
            let body = tf!("app.startup.failed", format!("{e:#}"));
            startup_guard::record(&format!("Engine start failed: {e:#}"));
            if !(cl.tui || mode == GameMode::Server)
                && startup_failure::show(&startup_failure::Failure::CouldNotStart {
                    message: body.clone(),
                })
            {
                return 1;
            }
            startup_guard::show_native_dialog(
                DialogLevel::Error,
                mmcl_core::AppIdentity::current().display_name,
                &body,
                cl.tui || mode == GameMode::Server,
            );
            return 1;
        }
    };

    // Locale, debug logging, the session log file.
    mmcl_i18n::init(mmcl_i18n::locale::resolve(
        &engine.config().locale_override(),
    ));
    mmcl_util::profiler::mark(mmcl_util::profiler::phase::LOCALE_READY);
    mmcl_log::enable_config_backed_debug(engine.config().debug_logging());
    let log_file = engine
        .paths()
        .session_log_file(&chrono::Local::now().naive_local());
    if let Err(e) = mmcl_log::init_file_sink(&log_file) {
        startup_guard::record(&format!("Session log unavailable: {e}"));
    }
    mmcl_util::profiler::mark(mmcl_util::profiler::phase::LOGGER_READY);
    // A client's data and logs folders are owner-only on macOS and Linux; a server's are left
    // as its admin set them up.
    engine.paths().restrict_client_folders();
    log_session_start(cl);

    if cl.tui {
        let code = mmcl_tui::run_engine(&engine).exit_code();
        lifecycle::cleanup(Some(&engine), None);
        return code;
    }
    if mode == GameMode::Server {
        let code = server::run(&engine, &args.modpack_selection);
        lifecycle::cleanup(Some(&engine), None);
        return code;
    }
    // A staged update this version already has, and old Windows update helpers, are removed.
    mmcl_update::updater::startup_housekeeping(mmcl_core::build::info().version);
    gui::run(engine, args, None)
}

fn log_session_start(cl: &CommandLine) {
    tracing::debug!("{}", t!("log.launcherSession.loggingConfigured"));
    for arg in &cl.raw {
        tracing::debug!("  {}", mmcl_log::redact(arg));
    }
    if mmcl_core::build::info().is_dev {
        tracing::debug!("{}", t!("log.launcherSession.devModeNotice"));
    }
}

#[cfg(test)]
mod tests {
    /// The manifest the packaging step embeds keeps GPUI's settings and adds ours.
    #[test]
    fn the_windows_manifest_has_every_setting() {
        let m = include_str!("../windows/app.manifest");
        for needle in [
            "PerMonitorV2",
            "<longPathAware",
            ">UTF-8</activeCodePage>",
            "Microsoft.Windows.Common-Controls",
            "asInvoker",
            "{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}",
        ] {
            assert!(m.contains(needle), "{needle}");
        }
        assert_eq!(m.matches("<assembly ").count(), 1);
        assert!(m.trim_end().ends_with("</assembly>"));
    }

    #[test]
    fn every_app_key_exists() {
        for k in [
            "app.startup.failed",
            "log.app.gameModeInferred",
            "log.app.gameModeSet",
            "log.gamepad.unavailable",
            "log.gamepad.connected",
            "INVALID_ARGS_SPECIFIED_TEXT",
            "USAGE_TEXT",
            "PACK_NOT_INSTALLED_WILL_DEFAULT_TO_FIRST_TEXT",
            "NO_MOD_PACKS_INSTALLED_CANT_LAUNCH_SERVER_TEXT",
            "PERFORMING_APP_CLEANUP_TEXT",
            "FINISHED_APP_CLEANUP_TEXT",
            "SEE_YOU_SOON_TEXT",
            "REMEMBERED_ACCOUNT_NOT_FOUND_SHOWING_LOGIN",
            "log.launcherSession.loggingConfigured",
            "log.launcherSession.devModeNotice",
            "log.launcherCore.cleanupStepFailed",
            "log.launcherCore.cleanupStepTimedOut",
            "log.launcherCore.lifecycleTransitionIgnored",
            "log.launcherCore.mainGuiLoadFailed",
            "log.launcherCore.relaunchingProcess",
            "log.launcherCore.relaunchUnavailable",
            "settings.resetLauncher.startAgain",
            "tui.alreadyRunning",
            "startup.alreadyRunning.noWindow",
            "startup.alreadyRunning.unreachable",
            "startup.alreadyRunning.notResponding",
            "startup.alreadyRunning.endAndStart",
            "startup.alreadyRunning.cancel",
            "startup.alreadyRunning.couldNotEnd",
            "startup.portUnavailable",
            "log.update.installedOnExit",
            "log.update.installFailed",
            "log.update.planFailed",
            "log.update.appImage.rolledBack",
            "update.dialog.title",
            "update.dialog.available.header",
            "update.dialog.available.body",
            "update.dialog.store.body",
            "update.dialog.notes.header",
            "update.dialog.downloading.header",
            "update.dialog.downloading.progress",
            "update.dialog.downloading.starting",
            "update.dialog.ready.header",
            "update.dialog.ready.gamesRunning",
            "update.dialog.installing",
            "update.dialog.failed.header",
            "update.dialog.failed.body",
            "update.dialog.failed.checksum",
            "update.dialog.failed.cancelled",
            "update.dialog.rolledBack.body",
            "update.dialog.button.later",
            "update.dialog.button.download",
            "update.dialog.button.close",
            "update.dialog.button.releasePage",
            "update.dialog.button.retry",
            "dialog.button.cancel",
            "dialog.update.available.title",
            "dialog.update.available.header",
            "dialog.update.available.body",
            "dialog.update.available.button.now",
            "dialog.update.available.button.later",
        ] {
            assert!(mmcl_i18n::contains(k), "{k}");
        }
    }
}
