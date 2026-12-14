// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! "Add to Steam" / "Remove from Steam" for the launcher and for a modpack (Java
//! `SteamEntryFlow`): picks the Steam account, closes Steam when it is running (Steam overwrites
//! its shortcut list on exit), writes the entry and its artwork, and starts Steam again if it
//! was running. The work runs on the engine; the dialogs are the shared themed ones.
//!
//! Called from the pack context menu ([`crate::screens::home_browse::pack_actions`]), the detail
//! dialog's quick actions (`mmcl-app`), Settings → Third-party integrations, and after an
//! uninstall ([`offer_removal_after_uninstall`]). Nothing here reads Steam's files until the user
//! asks for an action.

use gpui::{App, AsyncApp, SharedString};
use mmcl_engine::engine::steam::SteamTarget;
use mmcl_engine::{Engine, EngineResult, PackId, PackSummary};
use mmcl_i18n::{t, tf};
use mmcl_ui_kit::notify;

use crate::dialogs::{self, Answer, Question};

/// One change to a Steam library, made while Steam is closed.
#[derive(Debug, Clone)]
enum Change {
    AddLauncher,
    AddPack(PackId),
    RemovePack(String),
}

/// The messages a change uses, by localization key.
struct Texts {
    close_body: &'static str,
    close_button: &'static str,
    done_title: &'static str,
    done_body: &'static str,
    failed: &'static str,
}

const ADD: Texts = Texts {
    close_body: "steam.add.closeSteam.body",
    close_button: "steam.add.closeSteam.button",
    done_title: "steam.add.done.title",
    done_body: "steam.add.done.body",
    failed: "steam.add.error.failed",
};

const REMOVE: Texts = Texts {
    close_body: "steam.remove.closeSteam.body",
    close_button: "steam.remove.closeSteam.button",
    done_title: "steam.remove.done.title",
    done_body: "steam.remove.done.body",
    failed: "steam.remove.error.failed",
};

impl Change {
    fn texts(&self) -> &'static Texts {
        match self {
            Change::AddLauncher | Change::AddPack(_) => &ADD,
            Change::RemovePack(_) => &REMOVE,
        }
    }
}

/// Runs an engine operation and waits for it on the GPUI executor.
async fn on_engine<T, F>(engine: &Engine, op: impl FnOnce(Engine) -> F) -> EngineResult<T>
where
    F: std::future::Future<Output = EngineResult<T>> + Send + 'static,
    T: Send + 'static,
{
    match engine.spawn(op(engine.clone())).await {
        Ok(r) => r,
        Err(_) => Err(mmcl_engine::EngineError::Other(
            t!("engine.error.cancelled").into_owned(),
        )),
    }
}

/// Adds a modpack to the Steam library; starting it there goes straight into the pack.
pub fn add_pack(cx: &mut App, pack: &PackSummary) {
    let Some(engine) = crate::try_engine(cx) else {
        return;
    };
    let name = pack.name.clone();
    let id = pack.id.clone();
    cx.spawn(async move |cx| {
        let targets = on_engine(&engine, |e| async move { e.steam_targets().await })
            .await
            .unwrap_or_default();
        run(cx, &engine, &name, targets, Change::AddPack(id)).await;
    })
    .detach();
}

/// Adds the launcher itself to the Steam library (Settings → Third-party integrations).
pub fn add_launcher(cx: &mut App) {
    let Some(engine) = crate::try_engine(cx) else {
        return;
    };
    let name = mmcl_core::AppIdentity::current().display_name.to_string();
    cx.spawn(async move |cx| {
        let targets = on_engine(&engine, |e| async move { e.steam_targets().await })
            .await
            .unwrap_or_default();
        run(cx, &engine, &name, targets, Change::AddLauncher).await;
    })
    .detach();
}

/// Removes a modpack's entry (and its artwork) from the Steam library; a toast when no library
/// has one.
pub fn remove_pack(cx: &mut App, pack: &PackSummary) {
    let Some(engine) = crate::try_engine(cx) else {
        return;
    };
    let name = pack.name.clone();
    cx.spawn(async move |cx| {
        let holding = targets_with(&engine, &name).await;
        if holding.is_empty() {
            notify::info(
                &t!("steam.remove.done.title"),
                &tf!("steam.remove.notFound", name.as_str()),
            );
            return;
        }
        run(
            cx,
            &engine,
            &name.clone(),
            holding,
            Change::RemovePack(name),
        )
        .await;
    })
    .detach();
}

/// After a modpack is uninstalled: if a Steam library still has its entry, offers to remove it
/// there too. Does nothing when no library has it.
pub fn offer_removal_after_uninstall(cx: &mut App, pack_name: String) {
    let Some(engine) = crate::try_engine(cx) else {
        return;
    };
    cx.spawn(async move |cx| {
        let holding = targets_with(&engine, &pack_name).await;
        if holding.is_empty() {
            return;
        }
        let q = Question::new(
            t!("steam.remove.title"),
            tf!(
                "steam.remove.afterUninstall.header",
                mmcl_util::untrusted::value(&pack_name).as_str()
            ),
            t!("steam.remove.afterUninstall.body"),
            t!("steam.remove.afterUninstall.remove"),
            t!("steam.remove.afterUninstall.keep"),
        );
        if dialogs::ask(cx, &q, None).await == Answer::Primary {
            let change = Change::RemovePack(pack_name.clone());
            run(cx, &engine, &pack_name, holding, change).await;
        }
    })
    .detach();
}

/// The libraries that hold this launcher's entry for the pack.
async fn targets_with(engine: &Engine, pack_name: &str) -> Vec<SteamTarget> {
    let name = pack_name.to_string();
    on_engine(
        engine,
        |e| async move { e.steam_targets_with_pack(&name).await },
    )
    .await
    .unwrap_or_default()
}

/// Picks the account, closes Steam if it runs, applies the change, reports, and starts Steam
/// again.
async fn run(
    cx: &mut AsyncApp,
    engine: &Engine,
    name: &str,
    targets: Vec<SteamTarget>,
    change: Change,
) {
    let texts = change.texts();
    if engine.steam_program().is_none() {
        dialogs::error(cx, &t!("steam.add.error.notInstalled"), None).await;
        return;
    }
    if targets.is_empty() {
        dialogs::error(cx, &t!("steam.add.error.noSteam"), None).await;
        return;
    }
    let target = if targets.len() == 1 {
        targets[0].clone()
    } else {
        match choose_account(cx, &targets).await {
            Some(t) => t,
            None => return,
        }
    };

    let running = on_engine(engine, |e| async move { e.steam_is_running().await })
        .await
        .unwrap_or(false);
    let mut closed_steam = false;
    if running {
        if engine.steam_in_game_mode() {
            dialogs::error(cx, &t!("steam.add.error.gameMode"), None).await;
            return;
        }
        let q = Question::new(
            t!("steam.add.title"),
            t!("steam.add.closeSteam.header"),
            tf!(texts.close_body, name),
            t!(texts.close_button),
            t!("dialog.button.cancel"),
        );
        if dialogs::ask(cx, &q, None).await != Answer::Primary {
            return;
        }
        let install = target.install.clone();
        let closed = on_engine(engine, |e| async move { e.steam_shutdown(install).await })
            .await
            .unwrap_or(false);
        if !closed {
            dialogs::error(cx, &t!("steam.add.error.closeFailed"), None).await;
            return;
        }
        closed_steam = true;
    }

    let applied = {
        let target = target.clone();
        on_engine(engine, |e| async move {
            match change {
                Change::AddLauncher => e.steam_add_launcher(target).await,
                Change::AddPack(id) => e.steam_add_pack(target, &id).await,
                Change::RemovePack(pack) => e.steam_remove_pack(target, &pack).await.map(|_| ()),
            }
        })
        .await
    };
    match applied {
        Ok(()) => notify::success(&t!(texts.done_title), &tf!(texts.done_body, name)),
        Err(e) => {
            let message = e.message();
            tracing::warn!("{}", tf!("log.steam.addFailed", message.as_str()));
            dialogs::error(cx, &tf!(texts.failed, message.as_str()), None).await;
        }
    }
    if closed_steam {
        engine.steam_start(&target.install);
    }
}

/// Several accounts: asks which, the most recent first.
async fn choose_account(cx: &mut AsyncApp, targets: &[SteamTarget]) -> Option<SteamTarget> {
    let labels: Vec<SharedString> = targets.iter().map(|t| t.label().into()).collect();
    let owner = cx.update(|cx| dialogs::main_owner(cx));
    let picked = mmcl_ui_kit::dialogs::choose(
        cx,
        &t!("steam.add.title"),
        &t!("steam.add.account.header"),
        &t!("steam.add.account.label"),
        labels,
        owner,
    )
    .await?;
    targets.get(picked).cloned()
}

#[cfg(test)]
mod tests {
    #[test]
    fn every_steam_flow_key_exists() {
        for k in [
            "steam.add.title",
            "steam.add.closeSteam.header",
            "steam.add.closeSteam.body",
            "steam.add.closeSteam.button",
            "steam.add.account.header",
            "steam.add.account.label",
            "steam.add.account.unnamed",
            "steam.add.done.title",
            "steam.add.done.body",
            "steam.add.error.notInstalled",
            "steam.add.error.noSteam",
            "steam.add.error.gameMode",
            "steam.add.error.closeFailed",
            "steam.add.error.failed",
            "steam.remove.title",
            "steam.remove.closeSteam.body",
            "steam.remove.closeSteam.button",
            "steam.remove.done.title",
            "steam.remove.done.body",
            "steam.remove.notFound",
            "steam.remove.error.failed",
            "steam.remove.afterUninstall.header",
            "steam.remove.afterUninstall.body",
            "steam.remove.afterUninstall.remove",
            "steam.remove.afterUninstall.keep",
            "log.steam.addFailed",
            "main.contextMenu.addToSteam",
            "main.contextMenu.removeFromSteam",
            "settings.steam.hint",
            "settings.steam.addLauncher",
            "engine.error.cancelled",
        ] {
            assert!(mmcl_i18n::english(k).is_some(), "{k}");
        }
    }
}
