// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The launcher update dialog (Java `MCLauncherUpdateDialog` and the routing half of
//! `UpdateCheckManager.promptAndOpenUpdate`; packaging-ci §8.6).
//!
//! The Home update glyph opens it through `home_browse::set_launcher_update_handler`. It works
//! out the route first: an install the launcher updates itself gets the dialog (available →
//! downloading → ready → installing, or failed), a Flatpak gets the software-store notice, and
//! everything else (no file for this install, unknown install, the check failed) keeps the
//! "Update now / Later" prompt that opens the release page. Restart stays disabled while games
//! run; "Later" leaves the update staged, and it is installed when the launcher quits where
//! that needs no permission prompt. Closing the dialog cancels a download in flight.

use mmcl_ui_kit::rtl::Direction as _;
use std::sync::Arc;
use std::time::Duration;

use gpui::{
    AppContext as _, AsyncApp, Context, FontWeight, InteractiveElement as _, IntoElement,
    ParentElement, Render, StatefulInteractiveElement as _, Styled, Window, div,
    prelude::FluentBuilder as _, relative,
};
use gpui_component::WindowExt as _;
use mmcl_engine::{Engine, TaskAborted};
use mmcl_i18n::{t, tf};
use mmcl_net::{CancelToken, DownloadTracker};
use mmcl_ui::Question;
use mmcl_ui_kit::focus::nav_scope;
use mmcl_ui_kit::scale::{scaled_px, u};
use mmcl_ui_kit::{Answer, ThemeExt as _, hsla};
use mmcl_update::updater::{self, Route, UpdatePlan};
use mmcl_update::{StagedUpdate, UpdateError, UpdateKind};

use super::widgets::{Pill, Tone, body, hint, title};

/// The dialog width (px at 100 %).
pub const WIDTH: f32 = 520.0;

/// How often the progress and the games-running state are read.
const POLL: Duration = Duration::from_millis(250);

const BYTES_PER_MB: f64 = 1024.0 * 1024.0;

/// Where the dialog is.
enum Stage {
    /// The update can be downloaded.
    Available,
    /// Downloading and verifying.
    Downloading {
        tracker: Arc<DownloadTracker>,
        cancel: CancelToken,
    },
    /// Downloaded and verified: restart to install.
    Ready(StagedUpdate),
    /// Installing; the launcher restarts or quits next.
    Installing,
    /// Something failed; the message to show.
    Failed(String),
    /// A Flatpak: its software store updates it.
    Store,
}

/// Whole megabytes, as the Java dialog shows them.
pub fn mb(bytes: i64) -> String {
    format!("{:.0}", bytes.max(0) as f64 / BYTES_PER_MB)
}

/// The download's fraction (0..1), or `None` while the size is unknown.
pub fn fraction(done: i64, expected: i64) -> Option<f32> {
    (expected > 0 && done > 0).then(|| (done as f64 / expected as f64).min(1.0) as f32)
}

/// The failed-state text for an error.
pub fn failed_text(e: &UpdateError) -> String {
    if e.is_checksum() {
        t!("update.dialog.failed.checksum").into_owned()
    } else if matches!(e, UpdateError::PermissionDeclined) {
        t!("update.dialog.failed.cancelled").into_owned()
    } else {
        tf!("update.dialog.failed.body", e.message())
    }
}

/// The dialog's content view.
pub struct UpdateView {
    engine: Engine,
    plan: UpdatePlan,
    stage: Stage,
    games_running: bool,
}

impl UpdateView {
    fn kind(&self) -> UpdateKind {
        self.plan.kind
    }

    fn version(&self) -> &str {
        &self.plan.release.version
    }

    /// The dialog closed: cancel a download in flight.
    fn stop(&mut self) {
        if let Stage::Downloading { cancel, .. } = &self.stage {
            cancel.cancel();
        }
    }

    fn start_download(&mut self, cx: &mut Context<Self>) {
        let tracker = Arc::new(DownloadTracker::new());
        let cancel = CancelToken::new();
        self.stage = Stage::Downloading {
            tracker: tracker.clone(),
            cancel: cancel.clone(),
        };
        let e = self.engine.clone();
        let plan = self.plan.clone();
        let task = self
            .engine
            .spawn(async move { e.stage_launcher_update(plan, tracker, cancel).await });
        cx.spawn(async move |this, cx| {
            let result = task.await;
            let _ = this.update(cx, |v, cx| v.download_done(result, cx));
        })
        .detach();
        cx.notify();
    }

    fn download_done(
        &mut self,
        result: Result<Result<StagedUpdate, UpdateError>, TaskAborted>,
        cx: &mut Context<Self>,
    ) {
        self.stage = match result {
            Ok(Ok(staged)) => {
                self.games_running = self.engine.has_active_sessions();
                Stage::Ready(staged)
            }
            // Cancelled from the dialog: it is closing (or closed) already.
            Ok(Err(UpdateError::Cancelled)) => Stage::Available,
            Ok(Err(e)) => {
                tracing::warn!("{}", tf!("log.update.installFailed", e.to_string()));
                Stage::Failed(failed_text(&e))
            }
            Err(TaskAborted) => Stage::Failed(failed_text(&UpdateError::Cancelled)),
        };
        cx.notify();
    }

    /// Restart (or Close and install): no restart while games run (Java decision D5).
    fn install(&mut self, cx: &mut Context<Self>) {
        if self.engine.has_active_sessions() {
            self.games_running = true;
            cx.notify();
            return;
        }
        let Stage::Ready(staged) = &self.stage else {
            return;
        };
        let staged = staged.clone();
        self.stage = Stage::Installing;
        let e = self.engine.clone();
        let task = self
            .engine
            .spawn(async move { e.install_launcher_update(staged).await });
        cx.spawn(async move |this, cx| {
            let failure = match task.await {
                Ok(Ok(after)) => {
                    cx.update(|cx| crate::gui::finish_launcher_update(after, cx));
                    return;
                }
                Ok(Err(e)) => {
                    tracing::warn!("{}", tf!("log.update.installFailed", e.to_string()));
                    failed_text(&e)
                }
                Err(TaskAborted) => failed_text(&UpdateError::Cancelled),
            };
            let _ = this.update(cx, |v, cx| {
                v.stage = Stage::Failed(failure);
                cx.notify();
            });
        })
        .detach();
        cx.notify();
    }

    /// Runs every [`POLL`]: progress while downloading, the games-running state while ready.
    fn tick(&mut self, cx: &mut Context<Self>) {
        match &self.stage {
            Stage::Downloading { .. } => cx.notify(),
            Stage::Ready(_) => {
                let running = self.engine.has_active_sessions();
                if running != self.games_running {
                    self.games_running = running;
                    cx.notify();
                }
            }
            _ => {}
        }
    }

    fn header(&self) -> String {
        header_text(&self.stage, self.version())
    }

    fn progress(&self, cx: &mut Context<Self>) -> Option<gpui::Div> {
        let Stage::Downloading { tracker, .. } = &self.stage else {
            return None;
        };
        let t = cx.tokens();
        let expected = match tracker.total_bytes_expected() {
            n if n > 0 => n,
            _ => self
                .plan
                .asset
                .as_ref()
                .and_then(|a| a.size)
                .map_or(0, |s| i64::try_from(s).unwrap_or(i64::MAX)),
        };
        let done = tracker.total_bytes_downloaded();
        let f = fraction(done, expected);
        let status = match f {
            Some(_) => tf!("update.dialog.downloading.progress", mb(done), mb(expected)),
            None => t!("update.dialog.downloading.starting").into_owned(),
        };
        Some(
            div()
                .flex()
                .flex_col()
                .gap(u(6.0))
                .child(
                    div()
                        .h(u(6.0))
                        .w_full()
                        .rounded(u(3.0))
                        .bg(hsla(t.md_surface_container_highest))
                        .child(
                            div()
                                .h_full()
                                .rounded(u(3.0))
                                .w(relative(f.unwrap_or(0.0)))
                                .bg(hsla(t.md_primary)),
                        ),
                )
                .child(hint(status, cx)),
        )
    }
}

impl Render for UpdateView {
    fn render(&mut self, _window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let t = cx.tokens();
        let kind = self.kind();
        let notes = self
            .plan
            .release
            .notes
            .clone()
            .filter(|n| !n.trim().is_empty());
        let show_notes = matches!(self.stage, Stage::Available | Stage::Store);
        let text = match &self.stage {
            Stage::Available => t!("update.dialog.available.body").into_owned(),
            Stage::Store => t!("update.dialog.store.body").into_owned(),
            Stage::Ready(_) => t!(updater::ready_body_key(kind)).into_owned(),
            Stage::Installing => t!("update.dialog.installing").into_owned(),
            Stage::Failed(message) => message.clone(),
            Stage::Downloading { .. } => String::new(),
        };
        let gate = matches!(self.stage, Stage::Ready(_)) && self.games_running;
        let progress = self.progress(cx);

        let close = |id: &'static str, label: String, tone: Tone| {
            Pill::new(id, label, tone).on_click(|window, cx| window.close_dialog(cx))
        };
        let weak = cx.entity().downgrade();
        let mut buttons: Vec<Pill> = Vec::new();
        match &self.stage {
            Stage::Available => {
                buttons.push(close(
                    "update-later",
                    t!("update.dialog.button.later").into_owned(),
                    Tone::Text,
                ));
                let w = weak.clone();
                buttons.push(
                    Pill::new(
                        "update-download",
                        t!("update.dialog.button.download").into_owned(),
                        Tone::Primary,
                    )
                    .on_click(move |_, cx| {
                        let _ = w.update(cx, |v, cx| v.start_download(cx));
                    }),
                );
            }
            Stage::Downloading { .. } => {
                // Cancel stops the download itself; `on_close` covers Escape.
                let w = weak.clone();
                buttons.push(
                    Pill::new(
                        "update-cancel",
                        t!("dialog.button.cancel").into_owned(),
                        Tone::Text,
                    )
                    .on_click(move |window, cx| {
                        let _ = w.update(cx, |v, _| v.stop());
                        window.close_dialog(cx);
                    }),
                );
            }
            Stage::Ready(_) => {
                buttons.push(close(
                    "update-later",
                    t!("update.dialog.button.later").into_owned(),
                    Tone::Text,
                ));
                let w = weak.clone();
                buttons.push(
                    Pill::new(
                        "update-restart",
                        t!(updater::restart_button_key(kind)).into_owned(),
                        Tone::Primary,
                    )
                    .disabled(gate)
                    .on_click(move |_, cx| {
                        let _ = w.update(cx, |v, cx| v.install(cx));
                    }),
                );
            }
            Stage::Installing => {}
            Stage::Failed(_) => {
                buttons.push(close(
                    "update-close",
                    t!("update.dialog.button.close").into_owned(),
                    Tone::Text,
                ));
                let page = self.plan.release.url.clone();
                buttons.push(
                    Pill::new(
                        "update-page",
                        t!("update.dialog.button.releasePage").into_owned(),
                        Tone::Tonal,
                    )
                    .on_click(move |_, cx| open_release_page(&page, cx)),
                );
                let w = weak.clone();
                buttons.push(
                    Pill::new(
                        "update-retry",
                        t!("update.dialog.button.retry").into_owned(),
                        Tone::Primary,
                    )
                    .on_click(move |_, cx| {
                        let _ = w.update(cx, |v, cx| v.start_download(cx));
                    }),
                );
            }
            Stage::Store => {
                buttons.push(close(
                    "update-close",
                    t!("update.dialog.button.close").into_owned(),
                    Tone::Primary,
                ));
            }
        }

        nav_scope("launcher-update")
            .flex()
            .flex_col()
            .text_start()
            .gap(u(10.0))
            .child(
                div()
                    .text_size(u(15.0))
                    .font_weight(FontWeight::SEMIBOLD)
                    .text_color(hsla(t.md_on_surface))
                    .child(self.header()),
            )
            .when(!text.is_empty(), |el| el.child(body(text, cx)))
            .when_some(notes.filter(|_| show_notes), |el, notes| {
                el.child(title(t!("update.dialog.notes.header").into_owned(), cx))
                    .child(
                        div()
                            .id("update-notes")
                            .max_h(u(220.0))
                            .overflow_y_scroll()
                            .p(u(8.0))
                            .rounded(u(8.0))
                            .bg(hsla(t.md_surface_container))
                            .child(body(notes, cx)),
                    )
            })
            .when_some(progress, |el, p| el.child(p))
            .when(gate, |el| {
                el.child(hint(
                    t!("update.dialog.ready.gamesRunning").into_owned(),
                    cx,
                ))
            })
            .child(
                div()
                    .pt(u(6.0))
                    .flex()
                    .dir_row()
                    .flex_wrap()
                    .justify_end()
                    .gap(u(8.0))
                    .children(buttons),
            )
    }
}

/// Opens the release page (http(s) only; `is_openable_update_url` logs a refusal).
fn open_release_page(url: &str, cx: &mut gpui::App) {
    if mmcl_net::update::is_openable_update_url(url) {
        mmcl_ui_kit::open_external_url(cx, url);
    }
}

/// The plain prompt for installs the launcher cannot update itself: "Update now / Later", then
/// the release page.
async fn release_page_prompt(url: String, cx: &mut AsyncApp) {
    let q = Question::new(
        t!("dialog.update.available.title"),
        t!("dialog.update.available.header"),
        t!("dialog.update.available.body"),
        t!("dialog.update.available.button.now"),
        t!("dialog.update.available.button.later"),
    );
    if mmcl_ui::dialogs::ask(cx, &q, None).await == Answer::Primary {
        cx.update(|cx| open_release_page(&url, cx));
    }
}

/// Shows the dialog for `plan` on the main window; `false` when there is no window that can
/// host it.
fn present(engine: Engine, plan: UpdatePlan, cx: &mut gpui::App) -> bool {
    let Some(host) = super::host_window(cx, None) else {
        return false;
    };
    host.update(cx, |_, window, cx| {
        if !super::has_root(window) {
            return false;
        }
        let stage = if plan.route == Route::SoftwareStore {
            Stage::Store
        } else {
            Stage::Available
        };
        let view = cx.new(|_| UpdateView {
            engine,
            plan,
            stage,
            games_running: false,
        });
        let weak = view.downgrade();
        cx.spawn(async move |cx| {
            loop {
                cx.background_executor().timer(POLL).await;
                if weak.update(cx, |v, cx| v.tick(cx)).is_err() {
                    break;
                }
            }
        })
        .detach();
        let on_close = view.downgrade();
        window.open_dialog(cx, move |dialog, _, cx| {
            let on_close = on_close.clone();
            dialog
                .title(t!("update.dialog.title").into_owned())
                .bg(cx.launcher_theme().solid_bg(true))
                .w(scaled_px(cx, WIDTH))
                .keyboard(true)
                .overlay_closable(false)
                .child(view.clone())
                .on_close(move |_, _, cx| {
                    let _ = on_close.update(cx, |v, _| v.stop());
                })
        });
        true
    })
    .unwrap_or(false)
}

/// The update glyph's action: works out the route for this install, then shows the dialog,
/// the software-store notice, or the release-page prompt.
pub fn open(engine: Engine, page_url: String, cx: &mut gpui::App) {
    cx.spawn(async move |cx| {
        let e = engine.clone();
        let plan = match engine
            .spawn(async move { e.launcher_update_plan().await })
            .await
        {
            Ok(Ok(plan)) => plan,
            Ok(Err(err)) => {
                tracing::warn!("{}", tf!("log.update.planFailed", err.to_string()));
                None
            }
            Err(TaskAborted) => None,
        };
        if let Some(plan) = plan
            && matches!(plan.route, Route::InApp | Route::SoftwareStore)
        {
            let page = plan.release.url.clone();
            if cx.update(|cx| present(engine, plan, cx)) {
                return;
            }
            release_page_prompt(page, cx).await;
            return;
        }
        release_page_prompt(page_url, cx).await;
    })
    .detach();
}

/// The dialog's header for a stage (`MCLauncherUpdateDialog`; a Flatpak's store notice has its
/// own header).
fn header_text(stage: &Stage, v: &str) -> String {
    match stage {
        Stage::Available => tf!("update.dialog.available.header", v),
        Stage::Store => tf!("update.dialog.store.header", v),
        Stage::Downloading { .. } => tf!("update.dialog.downloading.header", v),
        Stage::Ready(_) | Stage::Installing => tf!("update.dialog.ready.header", v),
        Stage::Failed(_) => t!("update.dialog.failed.header").into_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_store_install_gets_the_store_notice_header() {
        let store = header_text(&Stage::Store, "2026.12.20");
        assert_eq!(store, tf!("update.dialog.store.header", "2026.12.20"));
        assert!(store.contains("2026.12.20"), "{store}");
        assert_eq!(
            header_text(&Stage::Available, "1"),
            tf!("update.dialog.available.header", "1")
        );
    }

    #[test]
    fn megabytes_and_fractions() {
        assert_eq!(mb(0), "0");
        assert_eq!(mb(5 * 1024 * 1024), "5");
        assert_eq!(mb(-3), "0");
        assert_eq!(fraction(0, 100), None);
        assert_eq!(fraction(50, 0), None);
        assert_eq!(fraction(50, 100), Some(0.5));
        assert_eq!(fraction(150, 100), Some(1.0));
    }

    #[test]
    fn failure_texts() {
        let checksum = UpdateError::ChecksumMismatch {
            name: "x".into(),
            expected: "a".into(),
            actual: "b".into(),
        };
        assert_eq!(failed_text(&checksum), t!("update.dialog.failed.checksum"));
        assert_eq!(
            failed_text(&UpdateError::PermissionDeclined),
            t!("update.dialog.failed.cancelled")
        );
        let io = UpdateError::Io(std::io::Error::other("disk full"));
        assert!(failed_text(&io).contains("disk full"));
    }
}
