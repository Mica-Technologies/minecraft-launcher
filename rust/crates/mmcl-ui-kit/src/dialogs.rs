// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The dialogs service (`GUIUtilities` show* methods), async and never blocking the UI thread.
//!
//! - Every call is `async` and answers through a oneshot; callers `.await` inside a `cx.spawn`
//!   task. Without a GUI this session (server, TUI, or [`init`] never called) every call returns
//!   its "no answer" default immediately: `Answer::Closed`, `false`, `None` (the Java latch that
//!   was never released, and the headless `Platform.startup()` that hung, cannot happen).
//! - Dialogs are **queued**: a second dialog waits for the first instead of re-entering (GPUI's
//!   native `window.prompt` panics on re-entry).
//! - In a window whose root is gpui-component's `Root` the dialog is an in-window, themed
//!   gpui-component `Dialog` (solid launcher surface, Esc = the cancel role). Any other window
//!   falls back to the platform prompt (`window.prompt`), which is native and unthemed.
//! - Caller text is sanitized ([`sanitize_single_line`] / [`sanitize_multiline`]): controls,
//!   direction overrides and invisible format characters removed, redacted,
//!   whitespace-normalised and length-capped. Titles and headers of every dialog are cleaned
//!   the same way and kept on one line ([`with_clean_title_and_header`]).

use crate::rtl::Direction as _;
use std::cell::RefCell;
use std::rc::Rc;

use futures::channel::oneshot;
use futures::lock::Mutex as AsyncMutex;
use gpui::{
    AnyWindowHandle, App, AppContext as _, AsyncApp, ClickEvent, Entity, Global,
    InteractiveElement, IntoElement, ParentElement, PromptButton, PromptLevel, SharedString,
    StatefulInteractiveElement, Styled, Window, div, prelude::FluentBuilder as _,
};
use gpui_component::WindowExt as _;
use gpui_component::button::{Button, ButtonVariants as _};
use gpui_component::dialog::Dialog;
use gpui_component::input::{Input, InputState};
use mmcl_i18n::{t, tf};

use crate::scale::{scaled_px, u};
use crate::sys;
use crate::theme::{ThemeExt, TypeStyleExt, hsla};
use mmcl_util::untrusted;

/// Single-line content cap (characters).
pub const MAX_SINGLE_LINE: usize = 600;
/// Multi-line content cap (characters).
pub const MAX_MULTILINE: usize = 4000;
/// Width of a single-line dialog (px).
pub const WIDTH: f32 = 480.0;
/// Preferred width of a multi-line dialog (px).
pub const WIDTH_MULTILINE: f32 = 640.0;
/// Minimum width of a multi-line dialog (px).
pub const MIN_WIDTH_MULTILINE: f32 = 560.0;

/// How serious a dialog is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum DialogLevel {
    /// Informational.
    Info,
    /// A question with choices.
    Question,
    /// A warning.
    Warning,
    /// An error.
    Error,
}

impl DialogLevel {
    fn prompt_level(self) -> PromptLevel {
        match self {
            DialogLevel::Info | DialogLevel::Question => PromptLevel::Info,
            DialogLevel::Warning => PromptLevel::Warning,
            DialogLevel::Error => PromptLevel::Critical,
        }
    }
}

/// A button's role.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum ButtonRole {
    /// The default action (filled).
    Primary,
    /// Another action (tonal).
    Secondary,
    /// Cancels: Esc and closing the dialog choose it.
    Cancel,
}

/// One dialog button.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DialogButton {
    /// The label.
    pub label: SharedString,
    /// The role.
    pub role: ButtonRole,
}

impl DialogButton {
    /// A button.
    pub fn new(label: impl Into<SharedString>, role: ButtonRole) -> Self {
        DialogButton {
            label: label.into(),
            role,
        }
    }
}

/// A complete dialog description.
#[derive(Debug, Clone)]
pub struct DialogSpec {
    /// Level (icon / native prompt level).
    pub level: DialogLevel,
    /// Window or card title.
    pub title: SharedString,
    /// Optional header line above the body.
    pub header: Option<SharedString>,
    /// Body text (already sanitized by the convenience methods).
    pub body: SharedString,
    /// Whether the body keeps line breaks (wider dialog).
    pub multiline: bool,
    /// Buttons, left to right in reading order of importance.
    pub buttons: Vec<DialogButton>,
}

/// The answer to a two-choice question (`showQuestionMessage`'s 0/1/2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Answer {
    /// Closed or cancelled (0).
    Closed = 0,
    /// The first button (1).
    Primary = 1,
    /// The second button (2).
    Secondary = 2,
}

impl Answer {
    /// The Java integer code.
    pub fn code(self) -> u8 {
        self as u8
    }
}

/// `GUIUtilities.sanitizeDialogText`: redact; `\n`/`\r` to spaces; collapse whitespace runs to
/// one space; trim; over 600 characters keeps the first 599 plus `…`.
pub fn sanitize_single_line(s: &str) -> String {
    if s.is_empty() {
        return String::new();
    }
    let redacted = sys::redact(&untrusted::display_line(s, usize::MAX));
    let one_line = redacted.split_whitespace().collect::<Vec<_>>().join(" ");
    cap(one_line, MAX_SINGLE_LINE)
}

/// `GUIUtilities.sanitizeDialogTextMultiline`: redact; CRLF and lone CR to LF; strip trailing
/// spaces/tabs per line; collapse 3+ newlines to 2; trim; over 4000 characters keeps the first
/// 3999 plus `…`.
pub fn sanitize_multiline(s: &str) -> String {
    if s.is_empty() {
        return String::new();
    }
    let redacted = sys::redact(&untrusted::display_multi_line(s, usize::MAX));
    let normalized = redacted.replace("\r\n", "\n").replace('\r', "\n");
    let trimmed_lines = normalized
        .split('\n')
        .map(|line| line.trim_end_matches([' ', '\t']))
        .collect::<Vec<_>>()
        .join("\n");
    let mut out = String::with_capacity(trimmed_lines.len());
    let mut run = 0usize;
    for c in trimmed_lines.chars() {
        if c == '\n' {
            run += 1;
            if run <= 2 {
                out.push(c);
            }
        } else {
            run = 0;
            out.push(c);
        }
    }
    cap(out.trim().to_string(), MAX_MULTILINE)
}

fn cap(s: String, max: usize) -> String {
    if s.chars().count() > max {
        let mut out: String = s.chars().take(max - 1).collect();
        out.push('…');
        out
    } else {
        s
    }
}

/// Whether a label is a cancel label (`"Cancel"` or the localized `dialog.button.cancel`,
/// trimmed, case-insensitive).
pub fn is_cancel_label(label: &str) -> bool {
    let label = label.trim();
    label.eq_ignore_ascii_case("Cancel")
        || label.to_lowercase() == t!("dialog.button.cancel").trim().to_lowercase()
}

/// The buttons of a two-choice question: `b1`, `b2`, plus a separate Cancel - unless `b2` is
/// itself a cancel label, in which case it becomes the cancel-role button and no extra Cancel
/// is added (no two Cancel buttons).
pub fn question_buttons(b1: &str, b2: &str) -> Vec<DialogButton> {
    if is_cancel_label(b2) {
        vec![
            DialogButton::new(b1.to_string(), ButtonRole::Primary),
            DialogButton::new(b2.to_string(), ButtonRole::Cancel),
        ]
    } else {
        vec![
            DialogButton::new(b1.to_string(), ButtonRole::Primary),
            DialogButton::new(b2.to_string(), ButtonRole::Secondary),
            DialogButton::new(t!("dialog.button.cancel").into_owned(), ButtonRole::Cancel),
        ]
    }
}

/// Maps a clicked button index of [`question_buttons`] to an [`Answer`]: the first button is
/// 1, a non-cancel second button is 2, anything else (cancel, close, dropped) is 0.
pub fn answer_for(buttons: &[DialogButton], index: Option<usize>) -> Answer {
    match index {
        Some(i) if i < buttons.len() && buttons[i].role != ButtonRole::Cancel => match i {
            0 => Answer::Primary,
            1 => Answer::Secondary,
            _ => Answer::Closed,
        },
        _ => Answer::Closed,
    }
}

/// The dialogs service global: the queue lock. Installed by [`init`] in GUI sessions only.
pub struct Dialogs {
    queue: Rc<AsyncMutex<()>>,
}

impl Global for Dialogs {}

/// Enables dialogs for this session (GUI mode). Without it every dialog answers "no answer".
pub fn init(cx: &mut App) {
    cx.set_global(Dialogs {
        queue: Rc::new(AsyncMutex::new(())),
    });
}

/// Whether dialogs are enabled.
pub fn is_enabled(cx: &App) -> bool {
    cx.has_global::<Dialogs>()
}

type Reply<T> = Rc<RefCell<Option<oneshot::Sender<T>>>>;

fn reply<T>(slot: &Reply<T>, value: T) {
    if let Some(tx) = slot.borrow_mut().take() {
        let _ = tx.send(value);
    }
}

fn pick_window(cx: &App, owner: Option<AnyWindowHandle>) -> Option<AnyWindowHandle> {
    let windows = cx.windows();
    owner
        .filter(|o| windows.contains(o))
        .or_else(|| cx.active_window())
        .or_else(|| windows.first().copied())
}

fn has_component_root(window: &Window) -> bool {
    matches!(window.root::<gpui_component::Root>(), Some(Some(_)))
}

/// Runs one dialog: waits its turn, presents it in the chosen window, awaits the answer.
async fn run<T: 'static>(
    cx: &AsyncApp,
    owner: Option<AnyWindowHandle>,
    default: T,
    present: impl FnOnce(&mut Window, &mut App, Reply<T>) + 'static,
) -> T {
    let Some(queue) = cx.try_read_global::<Dialogs, _>(|d, _| d.queue.clone()) else {
        tracing::debug!("{}", t!("log.guiUtilities.fxTaskSkippedNoToolkit"));
        return default;
    };
    let _turn = queue.lock().await;
    let Some(window) = cx.update(|cx| pick_window(cx, owner)) else {
        return default;
    };
    let (tx, rx) = oneshot::channel::<T>();
    let slot: Reply<T> = Rc::new(RefCell::new(Some(tx)));
    let presented = cx.update(|cx| {
        window
            .update(cx, |_, window, cx| present(window, cx, slot))
            .is_ok()
    });
    if !presented {
        return default;
    }
    match rx.await {
        Ok(v) => v,
        Err(_) => {
            // The window went away mid-dialog: treat as cancel.
            tracing::warn!("{}", t!("log.guiUtilities.fxTaskWaitInterrupted"));
            default
        }
    }
}

fn body_element(spec: &DialogSpec, cx: &App) -> impl IntoElement {
    let t = cx.tokens();
    div()
        .flex()
        .flex_col()
        .text_start()
        .gap(u(8.0))
        .when_some(spec.header.clone(), |el, header| {
            el.child(
                div()
                    .type_role(mmcl_theme::typography::TypeRole::TitleMedium)
                    .text_color(hsla(t.md_on_surface))
                    .child(header),
            )
        })
        .child(
            div()
                .text_color(hsla(t.md_on_surface_variant))
                .when(spec.multiline, |el| el.max_w(u(600.0)))
                .child(spec.body.clone()),
        )
}

fn styled_button(id: usize, button: &DialogButton) -> Button {
    let b = Button::new(("mmcl-dialog-button", id)).label(button.label.clone());
    match button.role {
        ButtonRole::Primary => b.primary(),
        ButtonRole::Secondary => b,
        ButtonRole::Cancel => b.ghost(),
    }
}

/// What the Enter key does in a dialog.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default)]
pub enum EnterKey {
    /// Enter chooses the first button (the usual default).
    #[default]
    FirstButton,
    /// Enter cancels: for a question raised from outside the launcher (a link), where a key
    /// pressed for another window must never confirm it.
    Cancel,
}

/// The button index Enter answers with: the first button, or with [`EnterKey::Cancel`] the
/// cancel button (`None`, a plain close, when there is none).
pub fn enter_answer(buttons: &[DialogButton], enter: EnterKey) -> Option<usize> {
    match enter {
        EnterKey::FirstButton => (!buttons.is_empty()).then_some(0),
        EnterKey::Cancel => buttons.iter().position(|b| b.role == ButtonRole::Cancel),
    }
}

/// The order the platform prompt lists the buttons in, as indexes into `buttons`. The prompt
/// makes its first button the default, so with [`EnterKey::Cancel`] the cancel buttons go
/// first.
pub fn native_order(buttons: &[DialogButton], enter: EnterKey) -> Vec<usize> {
    let mut order: Vec<usize> = (0..buttons.len()).collect();
    if enter == EnterKey::Cancel {
        order.sort_by_key(|&i| buttons[i].role != ButtonRole::Cancel);
    }
    order
}

fn present_component(
    window: &mut Window,
    cx: &mut App,
    spec: DialogSpec,
    enter: EnterKey,
    slot: Reply<Option<usize>>,
) {
    let cancel = spec
        .buttons
        .iter()
        .position(|b| b.role == ButtonRole::Cancel);
    let enter_answer = enter_answer(&spec.buttons, enter);
    window.open_dialog(cx, move |dialog: Dialog, _window, cx| {
        let footer = div().flex().dir_row().justify_end().gap(u(8.0)).children(
            spec.buttons.iter().enumerate().map(|(i, b)| {
                let slot = slot.clone();
                styled_button(i, b).on_click(move |_: &ClickEvent, window, cx| {
                    reply(&slot, Some(i));
                    window.close_dialog(cx);
                })
            }),
        );
        let on_close = slot.clone();
        let on_enter = slot.clone();
        dialog
            // Enter (the `Confirm` action) chooses the first button, or cancels when the
            // question asks for that; Esc closes (cancel role).
            .on_ok(move |_, _, _| {
                if let Some(i) = enter_answer {
                    reply(&on_enter, Some(i));
                }
                true
            })
            .title(spec.title.clone())
            // Solid surface: the native sheets' translucent background would vanish in a popup.
            .bg(cx.launcher_theme().solid_bg(true))
            .w(scaled_px(
                cx,
                if spec.multiline {
                    WIDTH_MULTILINE
                } else {
                    WIDTH
                },
            ))
            .when(spec.multiline, |d| {
                d.max_w(scaled_px(cx, WIDTH_MULTILINE.max(MIN_WIDTH_MULTILINE)))
            })
            .keyboard(true)
            .overlay_closable(false)
            .child(body_element(&spec, cx))
            .footer(footer)
            .on_close(move |_, _, _| reply(&on_close, cancel))
    });
}

fn present_native(
    window: &mut Window,
    cx: &mut App,
    spec: DialogSpec,
    enter: EnterKey,
    slot: Reply<Option<usize>>,
) {
    let order = native_order(&spec.buttons, enter);
    let answers: Vec<PromptButton> = order
        .iter()
        .map(|&i| &spec.buttons[i])
        .map(|b| match b.role {
            ButtonRole::Cancel => PromptButton::Cancel(b.label.clone()),
            ButtonRole::Primary => PromptButton::Ok(b.label.clone()),
            ButtonRole::Secondary => PromptButton::Other(b.label.clone()),
        })
        .collect();
    let message = spec.header.clone().unwrap_or_else(|| spec.title.clone());
    let detail = spec.body.to_string();
    let rx = window.prompt(
        spec.level.prompt_level(),
        &message,
        Some(&detail),
        &answers,
        cx,
    );
    cx.spawn(async move |_| {
        let index = rx.await.ok().and_then(|shown| order.get(shown).copied());
        reply(&slot, index);
    })
    .detach();
}

/// A dialog title: one line, controls and direction overrides removed, at most
/// [`untrusted::TITLE_CAP`] characters.
pub fn clean_title(title: &str) -> String {
    untrusted::display_line(title, untrusted::TITLE_CAP)
}

/// A dialog header: one line, controls and direction overrides removed, at most
/// [`untrusted::HEADER_CAP`] characters.
pub fn clean_header(header: &str) -> String {
    untrusted::display_line(header, untrusted::HEADER_CAP)
}

/// `spec` with its title and header cleaned ([`clean_title`], [`clean_header`]); a header
/// left empty is dropped. Every dialog goes through this, so a pack name or a link's text in a
/// title or header cannot start new lines, reorder the text around it or run on without end.
pub fn with_clean_title_and_header(mut spec: DialogSpec) -> DialogSpec {
    spec.title = clean_title(&spec.title).into();
    spec.header = spec
        .header
        .map(|h| clean_header(&h))
        .filter(|h| !h.is_empty())
        .map(Into::into);
    spec
}

/// Shows any dialog; the clicked button's index, or `None` when closed/cancelled by Esc.
/// (Cancel-role buttons report their index too; use [`answer_for`] to fold them.)
pub async fn show(
    cx: &AsyncApp,
    spec: DialogSpec,
    owner: Option<AnyWindowHandle>,
) -> Option<usize> {
    show_with(cx, spec, owner, EnterKey::FirstButton).await
}

/// [`show`] with a choice of what Enter does.
pub async fn show_with(
    cx: &AsyncApp,
    spec: DialogSpec,
    owner: Option<AnyWindowHandle>,
    enter: EnterKey,
) -> Option<usize> {
    let spec = with_clean_title_and_header(spec);
    run(cx, owner, None, move |window, cx, slot| {
        if has_component_root(window) {
            present_component(window, cx, spec, enter, slot);
        } else {
            present_native(window, cx, spec, enter, slot);
        }
    })
    .await
}

/// `showQuestionMessage`: a two-choice question (single-line body).
pub async fn ask(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: &str,
    b1: &str,
    b2: &str,
    owner: Option<AnyWindowHandle>,
) -> Answer {
    ask_with(
        cx,
        title,
        header,
        body,
        b1,
        b2,
        owner,
        EnterKey::FirstButton,
    )
    .await
}

/// [`ask`] with a choice of what Enter does.
#[allow(clippy::too_many_arguments)]
pub async fn ask_with(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: &str,
    b1: &str,
    b2: &str,
    owner: Option<AnyWindowHandle>,
    enter: EnterKey,
) -> Answer {
    ask_inner(
        cx,
        title,
        header,
        sanitize_single_line(body),
        false,
        (b1, b2),
        owner,
        enter,
    )
    .await
}

/// `showQuestionMessageMultiline`: a two-choice question keeping line breaks (wider dialog).
pub async fn ask_multiline(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: &str,
    b1: &str,
    b2: &str,
    owner: Option<AnyWindowHandle>,
) -> Answer {
    ask_multiline_with(
        cx,
        title,
        header,
        body,
        b1,
        b2,
        owner,
        EnterKey::FirstButton,
    )
    .await
}

/// [`ask_multiline`] with a choice of what Enter does.
#[allow(clippy::too_many_arguments)]
pub async fn ask_multiline_with(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: &str,
    b1: &str,
    b2: &str,
    owner: Option<AnyWindowHandle>,
    enter: EnterKey,
) -> Answer {
    ask_inner(
        cx,
        title,
        header,
        sanitize_multiline(body),
        true,
        (b1, b2),
        owner,
        enter,
    )
    .await
}

#[allow(clippy::too_many_arguments)]
async fn ask_inner(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: String,
    multiline: bool,
    (b1, b2): (&str, &str),
    owner: Option<AnyWindowHandle>,
    enter: EnterKey,
) -> Answer {
    let buttons = question_buttons(b1, b2);
    let spec = DialogSpec {
        level: DialogLevel::Question,
        title: title.to_string().into(),
        header: (!header.is_empty()).then(|| header.to_string().into()),
        body: body.into(),
        multiline,
        buttons: buttons.clone(),
    };
    answer_for(&buttons, show_with(cx, spec, owner, enter).await)
}

fn alert_spec(level: DialogLevel, body: String, multiline: bool) -> DialogSpec {
    let (title, header) = match level {
        DialogLevel::Warning => (
            t!("dialog.alert.warning.title"),
            t!("dialog.alert.warning.header"),
        ),
        _ => (
            t!("dialog.alert.error.title"),
            t!("dialog.alert.error.header"),
        ),
    };
    DialogSpec {
        level,
        title: title.into_owned().into(),
        header: Some(header.into_owned().into()),
        body: body.into(),
        multiline,
        buttons: vec![DialogButton::new(
            t!("dialog.button.ok").into_owned(),
            ButtonRole::Primary,
        )],
    }
}

/// `showErrorMessage`.
pub async fn error(cx: &AsyncApp, body: &str, owner: Option<AnyWindowHandle>) {
    show(
        cx,
        alert_spec(DialogLevel::Error, sanitize_single_line(body), false),
        owner,
    )
    .await;
}

/// `showErrorMessageMultiline`.
pub async fn error_multiline(cx: &AsyncApp, body: &str, owner: Option<AnyWindowHandle>) {
    show(
        cx,
        alert_spec(DialogLevel::Error, sanitize_multiline(body), true),
        owner,
    )
    .await;
}

/// An informational alert with its own title and header and a multi-line body (the About
/// dialog, `Alert(INFORMATION)`), closed with OK.
pub async fn info(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    body: &str,
    owner: Option<AnyWindowHandle>,
) {
    show(cx, info_spec(title, header, body), owner).await;
}

/// The [`info`] dialog's description (pure, for tests).
pub fn info_spec(title: &str, header: &str, body: &str) -> DialogSpec {
    DialogSpec {
        level: DialogLevel::Info,
        title: sanitize_single_line(title).into(),
        header: (!header.trim().is_empty()).then(|| sanitize_single_line(header).into()),
        body: sanitize_multiline(body).into(),
        multiline: true,
        buttons: vec![DialogButton::new(
            t!("dialog.button.ok").into_owned(),
            ButtonRole::Primary,
        )],
    }
}

/// `showWarningMessage`.
pub async fn warning(cx: &AsyncApp, body: &str, owner: Option<AnyWindowHandle>) {
    show(
        cx,
        alert_spec(DialogLevel::Warning, sanitize_single_line(body), false),
        owner,
    )
    .await;
}

/// `showErrorMessageRetry`: `true` only when the user chose `retry_label`. With no owner (or a
/// hidden one) it is shown in the active window instead of forcing a hidden owner to show.
pub async fn error_retry(
    cx: &AsyncApp,
    body: &str,
    owner: Option<AnyWindowHandle>,
    retry_label: &str,
) -> bool {
    let mut spec = alert_spec(DialogLevel::Error, sanitize_single_line(body), false);
    spec.buttons = vec![
        DialogButton::new(retry_label.to_string(), ButtonRole::Primary),
        DialogButton::new(t!("dialog.button.cancel").into_owned(), ButtonRole::Cancel),
    ];
    show(cx, spec, owner).await == Some(0)
}

/// A text prompt: `Some(text)` on OK, `None` on cancel/close or when no themed window exists.
pub async fn input(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    label: &str,
    initial: &str,
    owner: Option<AnyWindowHandle>,
) -> Option<String> {
    let title: SharedString = clean_title(title).into();
    let header: SharedString = clean_header(header).into();
    let label: SharedString = clean_header(label).into();
    let initial = initial.to_string();
    run(cx, owner, None, move |window, cx, slot| {
        if !has_component_root(window) {
            tracing::warn!("{}", tf!("log.uiKit.dialogNeedsRoot", title.as_ref()));
            reply(&slot, None);
            return;
        }
        let state = cx.new(|cx| InputState::new(window, cx).default_value(initial));
        state.update(cx, |s, cx| s.focus(window, cx));
        window.open_dialog(cx, move |dialog: Dialog, _window, cx| {
            let tokens = cx.tokens();
            let ok_slot = slot.clone();
            let ok_state = state.clone();
            let cancel_slot = slot.clone();
            let close_slot = slot.clone();
            dialog
                .title(title.clone())
                .bg(cx.launcher_theme().solid_bg(true))
                .w(scaled_px(cx, WIDTH))
                .keyboard(true)
                .overlay_closable(false)
                .child(
                    div()
                        .flex()
                        .flex_col()
                        .gap(u(8.0))
                        .when(!header.is_empty(), |el| {
                            el.child(
                                div()
                                    .text_color(hsla(tokens.md_on_surface_variant))
                                    .child(header.clone()),
                            )
                        })
                        .child(
                            div()
                                .type_role(mmcl_theme::typography::TypeRole::LabelLarge)
                                .text_color(hsla(tokens.md_on_surface))
                                .child(label.clone()),
                        )
                        .child(Input::new(&state)),
                )
                .footer(
                    div()
                        .flex()
                        .dir_row()
                        .justify_end()
                        .gap(u(8.0))
                        .child(
                            Button::new("mmcl-input-cancel")
                                .ghost()
                                .label(t!("dialog.button.cancel").into_owned())
                                .on_click(move |_, window, cx| {
                                    reply(&cancel_slot, None);
                                    window.close_dialog(cx);
                                }),
                        )
                        .child(
                            Button::new("mmcl-input-ok")
                                .primary()
                                .label(t!("dialog.button.ok").into_owned())
                                .on_click(move |_, window, cx| {
                                    let value = ok_state.read(cx).value().to_string();
                                    reply(&ok_slot, Some(value));
                                    window.close_dialog(cx);
                                }),
                        ),
                )
                .on_close(move |_, _, _| reply(&close_slot, None))
        });
    })
    .await
}

/// Indices of `items` matching `filter` (case-insensitive substring on every whitespace-split
/// token), in their original order.
pub fn filter_items(items: &[SharedString], filter: &str) -> Vec<usize> {
    let tokens: Vec<String> = filter
        .split_whitespace()
        .map(|t| t.to_lowercase())
        .collect();
    items
        .iter()
        .enumerate()
        .filter(|(_, item)| {
            let hay = item.to_lowercase();
            tokens.iter().all(|t| hay.contains(t.as_str()))
        })
        .map(|(i, _)| i)
        .collect()
}

/// A filterable list picker (the editor's loader-version pickers): the chosen item's index.
pub async fn choose(
    cx: &AsyncApp,
    title: &str,
    header: &str,
    label: &str,
    items: Vec<SharedString>,
    owner: Option<AnyWindowHandle>,
) -> Option<usize> {
    let title: SharedString = clean_title(title).into();
    let header: SharedString = clean_header(header).into();
    let label: SharedString = clean_header(label).into();
    let items: Vec<SharedString> = items
        .iter()
        .map(|i| untrusted::display_line(i, untrusted::HEADER_CAP).into())
        .collect();
    let items = Rc::new(items);
    run(cx, owner, None, move |window, cx, slot| {
        if !has_component_root(window) {
            tracing::warn!("{}", tf!("log.uiKit.dialogNeedsRoot", title.as_ref()));
            reply(&slot, None);
            return;
        }
        let filter: Entity<InputState> = cx.new(|cx| {
            InputState::new(window, cx).placeholder(t!("filter.search.prompt").into_owned())
        });
        filter.update(cx, |s, cx| s.focus(window, cx));
        window.open_dialog(cx, move |dialog: Dialog, _window, cx| {
            let tokens = cx.tokens();
            let query = filter.read(cx).value().to_string();
            let shown = filter_items(&items, &query);
            let rows = shown.into_iter().map(|i| {
                let slot = slot.clone();
                div()
                    .id(("mmcl-choose-row", i))
                    .px(u(12.0))
                    .py(u(6.0))
                    .rounded(u(mmcl_theme::shape::SMALL))
                    .cursor_pointer()
                    .text_color(hsla(tokens.md_on_surface))
                    .hover(|s| s.bg(hsla(tokens.md_state_hover_on_surface)))
                    .child(items[i].clone())
                    .on_click(move |_, window, cx| {
                        reply(&slot, Some(i));
                        window.close_dialog(cx);
                    })
            });
            let cancel_slot = slot.clone();
            let close_slot = slot.clone();
            dialog
                .title(title.clone())
                .bg(cx.launcher_theme().solid_bg(true))
                .w(scaled_px(cx, WIDTH))
                .keyboard(true)
                .overlay_closable(false)
                .child(
                    div()
                        .flex()
                        .flex_col()
                        .gap(u(8.0))
                        .when(!header.is_empty(), |el| {
                            el.child(
                                div()
                                    .text_color(hsla(tokens.md_on_surface_variant))
                                    .child(header.clone()),
                            )
                        })
                        .child(
                            div()
                                .text_color(hsla(tokens.md_on_surface))
                                .child(label.clone()),
                        )
                        .child(Input::new(&filter))
                        .child(
                            div()
                                .id("mmcl-choose-list")
                                .max_h(u(320.0))
                                .overflow_y_scroll()
                                .flex()
                                .flex_col()
                                .children(rows),
                        ),
                )
                .footer(
                    div().flex().dir_row().justify_end().child(
                        Button::new("mmcl-choose-cancel")
                            .ghost()
                            .label(t!("dialog.button.cancel").into_owned())
                            .on_click(move |_, window, cx| {
                                reply(&cancel_slot, None);
                                window.close_dialog(cx);
                            }),
                    ),
                )
                .on_close(move |_, _, _| reply(&close_slot, None))
        });
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn info_keeps_line_breaks_and_drops_a_blank_header() {
        let spec = info_spec("About", "  ", "Version 1\nline two");
        assert_eq!(spec.level, DialogLevel::Info);
        assert!(spec.header.is_none());
        assert!(spec.multiline);
        assert_eq!(spec.body.as_ref(), "Version 1\nline two");
        assert_eq!(spec.buttons.len(), 1);
        let named = info_spec("About", "Mica", "x");
        assert_eq!(named.header.as_deref(), Some("Mica"));
    }

    #[test]
    fn single_line_collapses_and_caps() {
        assert_eq!(sanitize_single_line(""), "");
        assert_eq!(sanitize_single_line("  a\nb\r\n  c\t d  "), "a b c d");
        let long = "x".repeat(700);
        let out = sanitize_single_line(&long);
        assert_eq!(out.chars().count(), MAX_SINGLE_LINE);
        assert!(out.ends_with('…'));
        assert_eq!(out.chars().filter(|c| *c == 'x').count(), 599);
        let exact = "y".repeat(600);
        assert_eq!(sanitize_single_line(&exact), exact);
    }

    #[test]
    fn titles_and_headers_are_cleaned_onto_one_line() {
        let spec = with_clean_title_and_header(DialogSpec {
            level: DialogLevel::Question,
            title: "Launch\n\u{202e}gpj.exe".into(),
            header: Some(format!("a\n\n\u{202E}b{}", "h".repeat(500)).into()),
            body: "body".into(),
            multiline: false,
            buttons: Vec::new(),
        });
        assert_eq!(spec.title.as_ref(), "Launch gpj.exe");
        let header = spec.header.unwrap();
        assert!(header.starts_with("a b"), "{header}");
        assert!(!header.contains(['\n', '\u{202e}']));
        assert_eq!(header.chars().count(), untrusted::HEADER_CAP);
        let empty = with_clean_title_and_header(DialogSpec {
            level: DialogLevel::Info,
            title: "x".repeat(500).into(),
            header: Some("\u{2066}\u{7}".into()),
            body: "".into(),
            multiline: false,
            buttons: Vec::new(),
        });
        assert_eq!(empty.header, None);
        assert_eq!(empty.title.chars().count(), untrusted::TITLE_CAP);
        // A translation's own direction marks stay.
        assert_eq!(
            clean_header("\u{200f}مرحبا \u{200e}1.20"),
            "\u{200f}مرحبا \u{200e}1.20"
        );
    }

    #[test]
    fn bodies_lose_controls_and_overrides() {
        assert_eq!(sanitize_single_line("a\u{202e}b\u{1b}c"), "abc");
        assert_eq!(sanitize_multiline("a\u{2067}\nb\u{feff}"), "a\nb");
    }

    #[test]
    fn single_line_redacts() {
        assert_eq!(
            sanitize_single_line("failed: --accessToken abc.def\nretry"),
            "failed: --accessToken [REDACTED] retry"
        );
    }

    #[test]
    fn multiline_keeps_paragraphs() {
        assert_eq!(sanitize_multiline("a  \r\nb\t\rc"), "a\nb\nc");
        assert_eq!(sanitize_multiline("a\n\n\n\n\nb"), "a\n\nb");
        assert_eq!(sanitize_multiline("\n\n  a\n  "), "a");
        let long = "z".repeat(5000);
        let out = sanitize_multiline(&long);
        assert_eq!(out.chars().count(), MAX_MULTILINE);
        assert!(out.ends_with('…'));
        // Non-ASCII is capped by characters, never split mid-codepoint.
        let wide = "é".repeat(4500);
        assert_eq!(sanitize_multiline(&wide).chars().count(), MAX_MULTILINE);
    }

    #[test]
    fn cancel_is_folded_into_b2() {
        let folded = question_buttons("Delete", "  cancel ");
        assert_eq!(folded.len(), 2);
        assert_eq!(folded[1].role, ButtonRole::Cancel);
        let three = question_buttons("Leave running", "Stop games");
        assert_eq!(three.len(), 3);
        assert_eq!(three[1].role, ButtonRole::Secondary);
        assert_eq!(three[2].role, ButtonRole::Cancel);
        assert_eq!(three[2].label.as_ref(), t!("dialog.button.cancel"));
    }

    #[test]
    fn enter_can_be_made_to_cancel() {
        let two = question_buttons("Launch", "Cancel");
        assert_eq!(enter_answer(&two, EnterKey::FirstButton), Some(0));
        assert_eq!(enter_answer(&two, EnterKey::Cancel), Some(1));
        assert_eq!(
            answer_for(&two, enter_answer(&two, EnterKey::Cancel)),
            Answer::Closed
        );
        let three = question_buttons("A", "B");
        assert_eq!(enter_answer(&three, EnterKey::Cancel), Some(2));
        assert_eq!(enter_answer(&[], EnterKey::FirstButton), None);
        let ok_only = [DialogButton::new("OK".to_string(), ButtonRole::Primary)];
        assert_eq!(enter_answer(&ok_only, EnterKey::Cancel), None);
    }

    #[test]
    fn the_platform_prompt_lists_cancel_first_when_enter_cancels() {
        let three = question_buttons("A", "B");
        assert_eq!(native_order(&three, EnterKey::FirstButton), [0, 1, 2]);
        assert_eq!(native_order(&three, EnterKey::Cancel), [2, 0, 1]);
    }

    #[test]
    fn answers_map_to_java_codes() {
        let three = question_buttons("A", "B");
        assert_eq!(answer_for(&three, Some(0)), Answer::Primary);
        assert_eq!(answer_for(&three, Some(1)), Answer::Secondary);
        assert_eq!(answer_for(&three, Some(2)), Answer::Closed);
        assert_eq!(answer_for(&three, None), Answer::Closed);
        assert_eq!(answer_for(&three, Some(9)), Answer::Closed);
        let two = question_buttons("A", "Cancel");
        assert_eq!(answer_for(&two, Some(1)), Answer::Closed);
        assert_eq!(Answer::Secondary.code(), 2);
    }

    #[test]
    fn filtering_is_token_and_case_insensitive() {
        let items: Vec<SharedString> = vec![
            "47.1.0 (recommended)".into(),
            "47.0.3".into(),
            "46.0.1 (latest)".into(),
        ];
        assert_eq!(filter_items(&items, ""), vec![0, 1, 2]);
        assert_eq!(filter_items(&items, "47"), vec![0, 1]);
        assert_eq!(filter_items(&items, "RECOMMENDED 47"), vec![0]);
        assert!(filter_items(&items, "nope").is_empty());
    }
}
