// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The consent prompt seam (Java `FxConsentPrompt`).
//!
//! [`ConsentPrompt`] is what the authorizer calls on the `mcp-dispatch` thread; the GUI
//! implements it. Most GUIs want [`DeadlineConsentPrompt`]: it hands a [`ConsentTicket`] to a
//! [`ConsentPresenter`] (which posts a dialog to the UI thread and must not block), waits up to
//! [`CONSENT_TIMEOUT`] for the answer, and on timeout denies and asks the presenter to close the
//! dialog (the Java dialog stayed on screen after its answer no longer mattered).
//!
//! Model-chosen strings are untrusted display text: render them as plain text, never markup.
//! Every displayed string here is already passed through the base redactor and bounded.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc;
use std::time::Duration;

use super::Answer;

/// How long the dispatch thread waits for the user.
pub const CONSENT_TIMEOUT: Duration = Duration::from_secs(120);
/// A longer argument value is shortened in the middle to this many characters, so the end of
/// a URL stays visible.
pub const MAX_SHOWN_VALUE_CHARS: usize = 160;
/// The client's name is cut to this many characters.
pub const MAX_CLIENT_NAME_CHARS: usize = 64;
/// The single-line body is cut to this many characters (599 plus `…`).
pub const MAX_BODY_CHARS: usize = 600;

/// What the user is asked about.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ConsentRequest {
    /// The client's self-reported name (redacted, untrusted).
    pub client_name: String,
    /// The tool's wire name.
    pub tool_name: String,
    /// The localized tool title.
    pub tool_title: String,
    /// The localized tool description.
    pub tool_description: String,
    /// [`summarize_arguments`] of the call's declared arguments: one line each (redacted).
    pub arguments_summary: String,
    /// The tool's extra line (for example what an uninstall deletes), redacted.
    pub consent_detail: Option<String>,
    /// Whether the second button is "Allow for this session" (otherwise it is Cancel).
    pub offer_session_grant: bool,
}

impl ConsentRequest {
    /// Builds a request, redacting, cleaning and bounding every displayed string.
    /// `arguments` are the call's declared arguments in schema order
    /// ([`crate::tools::arguments::present`]).
    pub fn new(
        client_name: &str,
        tool_name: &str,
        tool_title: &str,
        tool_description: &str,
        arguments: &[(String, String)],
        consent_detail: Option<String>,
        offer_session_grant: bool,
    ) -> ConsentRequest {
        let clean = |s: &str| mmcl_log::redact(s).into_owned();
        let client = single_line(&clean(client_name), MAX_CLIENT_NAME_CHARS);
        ConsentRequest {
            client_name: if client.is_empty() {
                "?".into()
            } else {
                client
            },
            tool_name: tool_name.to_string(),
            tool_title: clean(tool_title),
            tool_description: clean(tool_description),
            arguments_summary: clean(&summarize_arguments(arguments)),
            consent_detail: consent_detail
                .map(|d| single_line(&clean(&d), MAX_BODY_CHARS))
                .filter(|d| !d.is_empty()),
            offer_session_grant,
        }
    }

    /// `dialog.mcp.consent.title`.
    pub fn title(&self) -> String {
        mmcl_i18n::t!("dialog.mcp.consent.title").into_owned()
    }

    /// `{client} wants to use "{title}"`, single line.
    pub fn header(&self) -> String {
        sanitize_single_line(&mmcl_i18n::tf!(
            "dialog.mcp.consent.header",
            self.client_name.as_str(),
            self.tool_title.as_str()
        ))
    }

    /// The arguments summary plus, when present, the consent detail.
    pub fn detailed_arguments(&self) -> String {
        match &self.consent_detail {
            Some(d) => format!("{}\n\n{}", self.arguments_summary, d),
            None => self.arguments_summary.clone(),
        }
    }

    /// The Java dialog body as one bounded line.
    pub fn body(&self) -> String {
        sanitize_single_line(&mmcl_i18n::tf!(
            "dialog.mcp.consent.body",
            self.client_name.as_str(),
            self.tool_name.as_str(),
            self.tool_description.as_str(),
            self.detailed_arguments()
        ))
    }

    /// The first button: `Allow once`.
    pub fn allow_once_label(&self) -> String {
        mmcl_i18n::t!("dialog.mcp.consent.button.allowOnce").into_owned()
    }

    /// The second button: `Allow for this session` when offered, otherwise `Cancel`.
    pub fn second_button_label(&self) -> String {
        if self.offer_session_grant {
            mmcl_i18n::t!("dialog.mcp.consent.button.allowSession").into_owned()
        } else {
            mmcl_i18n::t!("dialog.button.cancel").into_owned()
        }
    }

    /// The answer the second button means.
    pub fn second_button_answer(&self) -> Answer {
        if self.offer_session_grant {
            Answer::AllowForSession
        } else {
            Answer::Deny
        }
    }
}

/// Asks the user. Called on the `mcp-dispatch` thread; must return within [`CONSENT_TIMEOUT`]
/// and answer [`Answer::Deny`] on any failure (fail closed).
pub trait ConsentPrompt: Send + Sync {
    /// `true` while a top-level launcher window exists; any doubt means `false`.
    fn is_available(&self) -> bool;
    /// Shows the question and waits for the answer.
    fn ask(&self, request: ConsentRequest) -> Answer;
}

/// The GUI side of [`DeadlineConsentPrompt`].
pub trait ConsentPresenter: Send + Sync {
    /// `true` while a top-level launcher window exists.
    fn is_available(&self) -> bool;
    /// Posts the dialog to the UI thread (window-modal to the top launcher window) and returns
    /// at once. The dialog answers through [`ConsentTicket::answer`]; dropping the ticket
    /// unanswered (close, Escape) denies.
    fn present(&self, ticket: ConsentTicket);
    /// The ticket expired: close its dialog if it is still showing.
    fn dismiss(&self, _ticket_id: u64) {}
}

/// One pending question.
pub struct ConsentTicket {
    id: u64,
    request: ConsentRequest,
    tx: mpsc::SyncSender<Answer>,
    expired: Arc<AtomicBool>,
}

impl std::fmt::Debug for ConsentTicket {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ConsentTicket")
            .field("id", &self.id)
            .field("tool", &self.request.tool_name)
            .finish_non_exhaustive()
    }
}

impl ConsentTicket {
    pub fn id(&self) -> u64 {
        self.id
    }

    pub fn request(&self) -> &ConsentRequest {
        &self.request
    }

    /// Whether the waiting side already gave up (the answer would be ignored).
    pub fn is_expired(&self) -> bool {
        self.expired.load(Ordering::SeqCst)
    }

    /// Delivers the answer; `false` when the question had already expired. An
    /// `AllowForSession` that was not offered counts as allow-once upstream.
    pub fn answer(&self, answer: Answer) -> bool {
        if self.is_expired() {
            return false;
        }
        self.tx.try_send(answer).is_ok()
    }
}

static NEXT_TICKET: AtomicU64 = AtomicU64::new(1);

/// A [`ConsentPrompt`] that enforces the deadline around a non-blocking presenter.
pub struct DeadlineConsentPrompt {
    presenter: Arc<dyn ConsentPresenter>,
    timeout: Duration,
}

impl DeadlineConsentPrompt {
    pub fn new(presenter: Arc<dyn ConsentPresenter>) -> DeadlineConsentPrompt {
        DeadlineConsentPrompt {
            presenter,
            timeout: CONSENT_TIMEOUT,
        }
    }

    /// A shorter deadline (tests).
    pub fn with_timeout(mut self, timeout: Duration) -> DeadlineConsentPrompt {
        self.timeout = timeout;
        self
    }
}

impl ConsentPrompt for DeadlineConsentPrompt {
    fn is_available(&self) -> bool {
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            self.presenter.is_available()
        }))
        .unwrap_or(false)
    }

    fn ask(&self, request: ConsentRequest) -> Answer {
        if !self.is_available() {
            return Answer::Deny;
        }
        let tool = request.tool_name.clone();
        let (tx, rx) = mpsc::sync_channel(1);
        let expired = Arc::new(AtomicBool::new(false));
        let id = NEXT_TICKET.fetch_add(1, Ordering::Relaxed);
        let ticket = ConsentTicket {
            id,
            request,
            tx,
            expired: expired.clone(),
        };
        let presented = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            self.presenter.present(ticket)
        }));
        if presented.is_err() {
            crate::logging::error("log.mcpConsent.promptFailed", &[&tool]);
            return Answer::Deny;
        }
        match rx.recv_timeout(self.timeout) {
            Ok(a) => a,
            Err(mpsc::RecvTimeoutError::Timeout) => {
                expired.store(true, Ordering::SeqCst);
                crate::logging::warn("log.mcpConsent.promptTimedOut", &[&tool]);
                self.presenter.dismiss(id);
                // An answer that raced the deadline still wins; otherwise deny.
                rx.try_recv().unwrap_or(Answer::Deny)
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => Answer::Deny,
        }
    }
}

use mmcl_util::untrusted::single_line;

/// `s` shortened in the middle to `max` characters (start, `…`, end).
fn middle_cut(s: &str, max: usize) -> String {
    let n = s.chars().count();
    if n <= max || max < 3 {
        return s.to_string();
    }
    let head = (max - 1) / 2;
    let tail = max - 1 - head;
    let mut out: String = s.chars().take(head).collect();
    out.push('\u{2026}');
    out.extend(s.chars().skip(n - tail));
    out
}

fn host_of(value: &str) -> String {
    url::Url::parse(value.trim())
        .ok()
        .and_then(|u| u.host_str().map(str::to_ascii_lowercase))
        .filter(|h| !h.is_empty())
        .unwrap_or_else(|| "?".into())
}

/// One line per declared argument, `  name: value` (the value cleaned to one line and
/// shortened in the middle to [`MAX_SHOWN_VALUE_CHARS`]); an argument whose name ends in
/// `url` is preceded by a line with its host. No arguments → `(none)`.
pub fn summarize_arguments(arguments: &[(String, String)]) -> String {
    if arguments.is_empty() {
        return mmcl_i18n::t!("dialog.mcp.consent.noArguments").into_owned();
    }
    let mut lines = Vec::new();
    for (name, value) in arguments {
        if name.to_ascii_lowercase().ends_with("url") {
            lines.push(format!(
                "  {}: {}",
                mmcl_i18n::tf!("dialog.mcp.consent.argumentHost", name.as_str()),
                host_of(value)
            ));
        }
        let shown = single_line(value, usize::MAX);
        lines.push(format!(
            "  {name}: {}",
            middle_cut(&shown, MAX_SHOWN_VALUE_CHARS)
        ));
    }
    lines.join("\n")
}

/// The Java dialog sanitizer: controls, direction overrides and invisible format characters
/// removed, base redaction, line breaks to spaces, whitespace runs squeezed, trimmed, cut to
/// [`MAX_BODY_CHARS`].
pub fn sanitize_single_line(s: &str) -> String {
    let cleaned = mmcl_util::untrusted::display_line(s, usize::MAX);
    let redacted = mmcl_log::redact(&cleaned);
    let squeezed = redacted.split_whitespace().collect::<Vec<_>>().join(" ");
    if squeezed.chars().count() > MAX_BODY_CHARS {
        let mut out: String = squeezed.chars().take(MAX_BODY_CHARS - 1).collect();
        out.push('\u{2026}');
        out
    } else {
        squeezed
    }
}

#[cfg(test)]
mod tests {
    //! Port of `FxConsentPromptTest` (argument summaries) plus the deadline bridge.
    use super::*;
    use parking_lot::Mutex;

    fn pairs(v: &[(&str, &str)]) -> Vec<(String, String)> {
        v.iter()
            .map(|(a, b)| (a.to_string(), b.to_string()))
            .collect()
    }

    #[test]
    fn no_arguments_is_none() {
        assert_eq!(summarize_arguments(&[]), "(none)");
    }

    #[test]
    fn one_line_per_argument_with_the_host_of_a_url() {
        let s = summarize_arguments(&pairs(&[
            ("friendlyName", "Alto\u{202e}\nPack"),
            ("modLoaderUrl", "https://Maven.Example/x.jar"),
            ("url", "not a url"),
        ]));
        let lines: Vec<&str> = s.lines().collect();
        assert_eq!(lines[0], "  friendlyName: Alto Pack");
        assert_eq!(
            lines[1],
            format!(
                "  {}: maven.example",
                mmcl_i18n::tf!("dialog.mcp.consent.argumentHost", "modLoaderUrl")
            )
        );
        assert_eq!(lines[2], "  modLoaderUrl: https://Maven.Example/x.jar");
        assert!(lines[3].ends_with(": ?"));
        assert_eq!(lines[4], "  url: not a url");
    }

    #[test]
    fn a_long_value_keeps_its_start_and_end() {
        let long = format!("https://a.example/{}/payload.jar", "x".repeat(500));
        let s = summarize_arguments(&pairs(&[("v", &long)]));
        let shown = s.strip_prefix("  v: ").unwrap();
        assert_eq!(shown.chars().count(), MAX_SHOWN_VALUE_CHARS);
        assert!(shown.starts_with("https://a.example/"));
        assert!(shown.ends_with("/payload.jar"));
        assert!(shown.contains('\u{2026}'));
    }

    #[test]
    fn sanitizer_redacts_squeezes_and_bounds() {
        let s = sanitize_single_line("a\r\n\n  b\t--accessToken abc.def");
        assert_eq!(s, "a b --accessToken [REDACTED]");
        assert_eq!(
            sanitize_single_line("tool\u{202e}gpj.exe\u{2066}x"),
            "toolgpj.exex"
        );
        let long = sanitize_single_line(&"z ".repeat(1000));
        assert_eq!(long.chars().count(), MAX_BODY_CHARS);
        assert!(long.ends_with('\u{2026}'));
    }

    #[test]
    fn the_request_body_and_buttons() {
        let r = ConsentRequest::new(
            "Claude",
            "uninstall_modpack",
            "Uninstall modpack",
            "Removes it.",
            &pairs(&[("friendlyName", "Alto")]),
            Some("This permanently deletes 1.0 GB.".into()),
            true,
        );
        assert_eq!(r.header(), "Claude wants to use \"Uninstall modpack\"");
        let body = r.body();
        assert!(body.contains("uninstall_modpack"));
        assert!(body.contains("friendlyName: Alto This permanently deletes 1.0 GB."));
        assert!(!body.contains('\n'));
        assert_eq!(r.second_button_answer(), Answer::AllowForSession);
        let r2 = ConsentRequest {
            offer_session_grant: false,
            ..r
        };
        assert_eq!(r2.second_button_answer(), Answer::Deny);
        assert_eq!(
            r2.second_button_label(),
            mmcl_i18n::t!("dialog.button.cancel")
        );
    }

    struct Presenter {
        available: bool,
        reply: Option<Answer>,
        drop_ticket: bool,
        dismissed: Mutex<Vec<u64>>,
        held: Mutex<Vec<ConsentTicket>>,
    }

    impl ConsentPresenter for Presenter {
        fn is_available(&self) -> bool {
            self.available
        }
        fn present(&self, ticket: ConsentTicket) {
            if let Some(a) = self.reply {
                ticket.answer(a);
            }
            if !self.drop_ticket {
                self.held.lock().push(ticket);
            }
        }
        fn dismiss(&self, id: u64) {
            self.dismissed.lock().push(id);
        }
    }

    fn presenter(available: bool, reply: Option<Answer>, drop_ticket: bool) -> Arc<Presenter> {
        Arc::new(Presenter {
            available,
            reply,
            drop_ticket,
            dismissed: Mutex::new(Vec::new()),
            held: Mutex::new(Vec::new()),
        })
    }

    fn req() -> ConsentRequest {
        ConsentRequest::new("c", "t", "T", "d", &[], None, true)
    }

    #[test]
    fn the_deadline_prompt_returns_the_answer() {
        let p = presenter(true, Some(Answer::AllowOnce), false);
        let prompt = DeadlineConsentPrompt::new(p);
        assert_eq!(prompt.ask(req()), Answer::AllowOnce);
    }

    #[test]
    fn no_window_denies_without_presenting() {
        let p = presenter(false, Some(Answer::AllowOnce), false);
        let prompt = DeadlineConsentPrompt::new(p.clone());
        assert!(!prompt.is_available());
        assert_eq!(prompt.ask(req()), Answer::Deny);
        assert!(p.held.lock().is_empty());
    }

    #[test]
    fn closing_the_dialog_denies() {
        let p = presenter(true, None, true);
        let prompt = DeadlineConsentPrompt::new(p);
        assert_eq!(prompt.ask(req()), Answer::Deny);
    }

    #[test]
    fn a_timeout_denies_and_dismisses_the_dialog() {
        let p = presenter(true, None, false);
        let prompt = DeadlineConsentPrompt::new(p.clone()).with_timeout(Duration::from_millis(30));
        assert_eq!(prompt.ask(req()), Answer::Deny);
        let held = p.held.lock();
        assert_eq!(p.dismissed.lock().as_slice(), &[held[0].id()]);
        assert!(held[0].is_expired());
        assert!(!held[0].answer(Answer::AllowOnce));
    }
}
