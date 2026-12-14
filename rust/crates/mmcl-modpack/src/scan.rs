// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The pack side of the pre-launch security scan (Java `GameModPack.scanModPackRootFolder`).
//!
//! The scanners live in `mmcl-scan`; this module filters the manifest's (untrusted) exclusions,
//! applies scan acknowledgements to heuristic findings, logs paste-ready acknowledgement
//! snippets, and decides what blocks the launch: Nekodetector stage-1 and stage-2 hits and
//! supplemental HIGH findings. Supplemental MEDIUM findings never block, and Nekodetector hits
//! can never be acknowledged.

use std::path::Path;
use std::sync::Arc;

use futures::future::BoxFuture;
use mmcl_i18n::{t, tf};
use mmcl_manifest::{FindingKey, ScanAcknowledgement};
use mmcl_net::CancelToken;
use mmcl_progress::ProgressSink;
use mmcl_scan::neko::Stage2Env;
use mmcl_scan::{Finding, Results, ScanBlocked, Severity};

use crate::error::{ModpackError, Result};
use crate::pack::GameModPack;

/// Scan threads: half the cores, at least one.
pub fn scan_threads() -> usize {
    let cores = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(2);
    (cores / 2).max(1)
}

fn key_of(f: &Finding) -> FindingKey<'_> {
    FindingKey {
        kind: Some(f.kind.as_str()),
        file_sha256: f.file_sha256.as_deref(),
        inner_sha256: f.inner_sha256.as_deref(),
        locator: Some(f.locator.as_str()),
    }
}

/// The acknowledgement matching `f`, if any.
pub fn acknowledgement_for<'a>(
    acks: &'a [ScanAcknowledgement],
    f: &Finding,
) -> Option<&'a ScanAcknowledgement> {
    acks.iter().find(|a| a.matches(Some(&key_of(f))))
}

fn json_escape(s: &str) -> String {
    s.replace('\\', "\\\\").replace('"', "\\\"")
}

/// The paste-ready acknowledgement lines for a finding (empty `Vec` plus the "no signature"
/// line when neither hash is known).
pub fn acknowledgement_hint(f: &Finding) -> Vec<String> {
    let file_sha = f.file_sha256.as_deref().filter(|s| !s.trim().is_empty());
    let inner_sha = f.inner_sha256.as_deref().filter(|s| !s.trim().is_empty());
    if file_sha.is_none() && inner_sha.is_none() {
        return vec![t!("log.gameModPack.noAckSignature").into_owned()];
    }
    let mut out = vec![
        t!("log.gameModPack.silenceHintHeader").into_owned(),
        "  {".into(),
    ];
    match inner_sha {
        Some(i) => {
            out.push(format!(
                "    // {}",
                t!("log.gameModPack.silenceHintRecommended")
            ));
            out.push(format!("    \"innerSha256\": \"{}\",", json_escape(i)));
        }
        None => out.push(format!(
            "    // {}",
            t!("log.gameModPack.silenceHintInnerUnavailable")
        )),
    }
    if let Some(fs) = file_sha {
        out.push(format!(
            "    // {}",
            t!("log.gameModPack.silenceHintAlternative")
        ));
        out.push(format!("    // \"fileSha256\": \"{}\",", json_escape(fs)));
    }
    out.push(format!(
        "    \"kind\":        \"{}\",",
        json_escape(f.kind.as_str())
    ));
    out.push(format!(
        "    \"locator\":     \"{}\",",
        json_escape(&f.locator)
    ));
    out.push("    \"reason\":      \"\"".into());
    out.push("  }".into());
    out
}

/// The string a player's approval of `f` is stored under (`scanAckApprovalsByPack`, shared with
/// the Java launcher): `KIND|fileSha256|innerSha256|locator`, built from the finding itself,
/// hashes trimmed and lower-case and empty when absent, the locator trimmed.
pub fn approval_key(f: &Finding) -> String {
    let lower = |h: &Option<String>| h.as_deref().unwrap_or("").trim().to_ascii_lowercase();
    format!(
        "{}|{}|{}|{}",
        f.kind.as_str(),
        lower(&f.file_sha256),
        lower(&f.inner_sha256),
        f.locator.trim()
    )
}

/// A finding and the pack acknowledgement that matched it.
#[derive(Debug, Clone)]
pub struct Matched {
    pub finding: Finding,
    pub ack: ScanAcknowledgement,
}

/// Which supplemental findings a pack's acknowledgements silence. An acknowledgement is the
/// pack author's word that a finding is expected, so it silences the finding only for a pack
/// from a trusted host, or once the player approved that exact finding for that pack.
#[derive(Debug, Clone, Default)]
pub struct AckDecision {
    /// Silenced, each with the acknowledgement that matched it.
    pub silenced: Vec<Matched>,
    /// Matched by an acknowledgement, not approved yet: the player is asked about these.
    pub pending: Vec<Matched>,
    /// Matched by no acknowledgement.
    pub remaining: Vec<Finding>,
}

/// Sorts `findings` into silenced, pending and remaining. `approved` answers for an
/// [`approval_key`].
pub fn decide(
    findings: Vec<Finding>,
    acks: &[ScanAcknowledgement],
    trusted_pack: bool,
    approved: &dyn Fn(&str) -> bool,
) -> AckDecision {
    let mut d = AckDecision::default();
    for f in findings {
        match acknowledgement_for(acks, &f) {
            None => d.remaining.push(f),
            Some(a) => {
                let m = Matched {
                    ack: a.clone(),
                    finding: f,
                };
                if trusted_pack || approved(&approval_key(&m.finding)) {
                    d.silenced.push(m);
                } else {
                    d.pending.push(m);
                }
            }
        }
    }
    d
}

/// Whether a pack's acknowledgements are trusted without asking: its manifest is https on a
/// trusted install host (the hosts an `mmcl://add` link installs from without asking).
pub fn is_trusted_pack_url(manifest_url: Option<&str>) -> bool {
    manifest_url.is_some_and(|u| {
        mmcl_util::deeplink::classify_install_url(Some(u))
            == mmcl_util::deeplink::InstallUrlVerdict::AcceptTrusted
    })
}

/// A Unicode format character (general category Cf), as Java's `Character.FORMAT`: soft
/// hyphen, Arabic and Syriac marks, zero-width and bidi controls, BOM, interlinear annotation
/// and tag characters.
fn is_format_char(c: char) -> bool {
    matches!(c as u32,
        0x00AD | 0x0600..=0x0605 | 0x061C | 0x06DD | 0x070F | 0x0890..=0x0891 | 0x08E2
        | 0x180E | 0x200B..=0x200F | 0x202A..=0x202E | 0x2060..=0x2064 | 0x2066..=0x206F
        | 0xFEFF | 0xFFF9..=0xFFFB | 0x110BD | 0x110CD | 0x13430..=0x1343F
        | 0x1BCA0..=0x1BCA3 | 0x1D173..=0x1D17A | 0xE0001 | 0xE0020..=0xE007F)
}

/// Pack-supplied text for a dialog (Java `GameModPack.cleanPackText`): control and format
/// (bidi, zero-width) characters removed, a newline, tab or carriage return read as a space,
/// trimmed, and cut to `max` characters with `…` appended.
pub fn clean_pack_text(text: &str, max: usize) -> String {
    let cleaned: String = text
        .chars()
        .filter_map(|c| match c {
            '\n' | '\t' | '\r' => Some(' '),
            c if c.is_control() || is_format_char(c) => None,
            c => Some(c),
        })
        .collect();
    let out = cleaned.trim();
    if out.chars().count() > max {
        let mut cut: String = out.chars().take(max).collect();
        cut.push('\u{2026}');
        cut
    } else {
        out.to_string()
    }
}

/// One finding the player is asked about: the jar's file name, the finding kind and the pack
/// author's reason, each already cleaned for display.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AckPromptItem {
    pub file_name: String,
    pub kind: String,
    pub reason: String,
}

/// The question put to the player before a pack's acknowledgements silence findings.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AckPrompt {
    /// The pack name, cleaned.
    pub pack_name: String,
    pub items: Vec<AckPromptItem>,
}

impl AckPrompt {
    /// The prompt for `pending` (file name capped at 120 characters, reason at 300, pack name
    /// at 80).
    pub fn new(pack_name: &str, pending: &[Matched]) -> AckPrompt {
        AckPrompt {
            pack_name: clean_pack_text(pack_name, 80),
            items: pending
                .iter()
                .map(|m| AckPromptItem {
                    file_name: clean_pack_text(
                        &m.finding
                            .file
                            .file_name()
                            .map(|n| n.to_string_lossy().into_owned())
                            .unwrap_or_default(),
                        120,
                    ),
                    kind: m.finding.kind.as_str().to_string(),
                    reason: clean_pack_text(m.ack.reason.as_deref().unwrap_or(""), 300),
                })
                .collect(),
        }
    }

    /// The prompt's body: one `scan.ack.prompt.item` line per finding.
    pub fn body(&self) -> String {
        self.items
            .iter()
            .map(|i| {
                tf!(
                    "scan.ack.prompt.item",
                    i.file_name.as_str(),
                    i.kind.as_str(),
                    i.reason.as_str()
                )
            })
            .collect::<Vec<_>>()
            .join("\n")
    }
}

/// Where the player's approvals of acknowledged findings are kept, and how the player is
/// asked.
pub trait AckApprovals: Send + Sync {
    /// Whether the player approved the finding with this [`approval_key`] for the pack.
    fn is_approved(&self, pack_url: &str, approval: &str) -> bool;
    /// Stores the player's approval of these findings for the pack.
    fn record(&self, pack_url: &str, approvals: &[String]);
    /// Asks the player; `true` only for "Allow and launch". With no one to ask (server mode,
    /// no window) the answer is `false`.
    fn ask(&self, prompt: AckPrompt) -> BoxFuture<'_, bool>;
}

/// No approvals and no one to ask: acknowledgements of untrusted packs silence nothing.
#[derive(Debug, Clone, Copy, Default)]
pub struct NoAckApprovals;

impl AckApprovals for NoAckApprovals {
    fn is_approved(&self, _pack_url: &str, _approval: &str) -> bool {
        false
    }
    fn record(&self, _pack_url: &str, _approvals: &[String]) {}
    fn ask(&self, _prompt: AckPrompt) -> BoxFuture<'_, bool> {
        Box::pin(async { false })
    }
}

/// Applies the pack's acknowledgements to `findings`: silences what [`decide`] allows, asks
/// the player about the rest once, stores an "Allow" and returns the silenced findings and
/// those that still count.
pub async fn apply_acknowledgements(
    pack_name: &str,
    manifest_url: Option<&str>,
    findings: Vec<Finding>,
    acks: &[ScanAcknowledgement],
    approvals: &dyn AckApprovals,
) -> (Vec<Matched>, Vec<Finding>) {
    let url = manifest_url.unwrap_or("").to_string();
    let mut d = decide(findings, acks, is_trusted_pack_url(manifest_url), &|k| {
        approvals.is_approved(&url, k)
    });
    if !d.pending.is_empty() {
        let pending = std::mem::take(&mut d.pending);
        if approvals.ask(AckPrompt::new(pack_name, &pending)).await {
            let keys: Vec<String> = pending.iter().map(|m| approval_key(&m.finding)).collect();
            approvals.record(&url, &keys);
            d.silenced.extend(pending);
        } else {
            d.remaining.extend(pending.into_iter().map(|m| m.finding));
        }
    }
    (d.silenced, d.remaining)
}

/// Decides the outcome from finished scanner results (pure apart from logging): `silenced`
/// are the supplemental findings acknowledgements silenced ([`apply_acknowledgements`]),
/// `remaining` the ones that still count.
pub fn evaluate(
    pack_name: &str,
    pack_root: &Path,
    neko: &Results,
    silenced: &[Matched],
    remaining: Vec<Finding>,
    sink: &dyn ProgressSink,
) -> Result<()> {
    for m in silenced {
        let suffix = m
            .ack
            .reason
            .as_deref()
            .filter(|r| !r.trim().is_empty())
            .map(|r| tf!("log.gameModPack.ackReasonSuffix", r))
            .unwrap_or_default();
        let line = tf!(
            "log.gameModPack.acknowledgedFinding",
            m.finding.to_string(),
            suffix
        );
        sink.set_curr_text(&line);
        mmcl_log::std(&line);
    }
    for hit in neko.stage1.iter().chain(neko.stage2.iter()) {
        mmcl_log::warn_silent(&tf!("log.gameModPack.scanFlagged", hit));
        mmcl_log::std(&t!("log.gameModPack.nekoCannotAckHint"));
    }
    for f in &remaining {
        let key = if f.severity == Severity::High {
            "log.gameModPack.supplementalInfection"
        } else {
            "log.gameModPack.supplementalWarning"
        };
        sink.set_curr_text(&tf!(key, f.to_string()));
        mmcl_log::warn_silent(&tf!(
            "log.gameModPack.supplementalScanFlagged",
            f.to_string()
        ));
        for line in acknowledgement_hint(f) {
            mmcl_log::std(&line);
        }
    }
    match ScanBlocked::from_results(
        neko,
        &remaining,
        Some(pack_name.to_string()),
        Some(pack_root.to_path_buf()),
    ) {
        None => Ok(()),
        Some(b) => {
            let total = b.stage1_and_high.len() + b.stage2.len();
            let key = if total == 1 {
                "log.gameModPack.scanBlockedLaunchOne"
            } else {
                "log.gameModPack.scanBlockedLaunchMany"
            };
            sink.set_curr_text(&tf!(key, total.to_string()));
            Err(ModpackError::ScanDetection(Box::new(b)))
        }
    }
}

/// A scan that did not block the launch.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ScanReport {
    /// What the scan could not read, so did not cover (files, or `file!entry`).
    pub unreadable: Vec<String>,
}

impl ScanReport {
    /// `true` when the scan covered everything: only then is it recorded as done.
    pub fn is_complete(&self) -> bool {
        self.unreadable.is_empty()
    }
}

/// Logs what the scan could not read, one silent line each, then one warning the user sees.
/// Such a scan does not block the launch, but it is not recorded, so the next launch scans
/// again.
pub fn report_unreadable(pack_name: &str, unreadable: &[String]) {
    if unreadable.is_empty() {
        return;
    }
    for u in unreadable {
        mmcl_log::warn_silent(&tf!("log.gameModPack.scanUnreadable", u));
    }
    mmcl_log::warn(&tf!(
        "log.gameModPack.scanIncomplete",
        pack_name,
        unreadable.len().to_string()
    ));
}

/// Scans the pack folder with both scanners and applies the pack's acknowledgements (see
/// [`apply_acknowledgements`]; `approvals` holds and asks for the player's approvals). A
/// cancelled or failed pass is an error; files or classes that could not be read are listed
/// in the report (and logged) instead.
pub async fn scan_pack_root(
    pack: &GameModPack,
    sink: Arc<dyn ProgressSink>,
    cancel: CancelToken,
    approvals: &dyn AckApprovals,
) -> Result<ScanReport> {
    let root = pack.checked_pack_root()?;
    // Allowed exclusions, minus folders that hold archives right now; both passes use them.
    let exclusions =
        mmcl_scan::exclusion::filter_for_scan(&root, pack.manifest().scan_exclusions());
    let threads = scan_threads();
    let (r, ex, s, c) = (
        root.clone(),
        exclusions.clone(),
        sink.clone(),
        cancel.clone(),
    );
    let neko = crate::managed::blocking(move || {
        let log = |line: &str| s.set_curr_text(&mmcl_scan::strip_ansi(line));
        mmcl_scan::neko::run_with_env(
            threads,
            &r,
            true,
            &ex,
            &log,
            None,
            &c,
            &Stage2Env::from_system(),
        )
    })
    .await?
    .map_err(|e| ModpackError::Scan(e.to_string()))?;
    let (r, ex) = (root.clone(), exclusions);
    let supplemental = crate::managed::blocking(move || {
        mmcl_scan::supplemental::scan_folder_report(&r, &ex, threads, &cancel)
    })
    .await?
    .map_err(|e| {
        ModpackError::Scan(tf!(
            "log.gameModPack.supplementalScanIoError",
            e.to_string()
        ))
    })?;
    let (silenced, remaining) = apply_acknowledgements(
        &pack.name(),
        pack.manifest_url(),
        supplemental.findings,
        pack.manifest().scan_acknowledgements(),
        approvals,
    )
    .await;
    evaluate(
        &pack.name(),
        &root,
        &neko,
        &silenced,
        remaining,
        sink.as_ref(),
    )?;
    let mut unreadable = neko.unreadable;
    unreadable.extend(supplemental.not_scanned);
    report_unreadable(&pack.name(), &unreadable);
    Ok(ScanReport { unreadable })
}

#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_progress::NullSink;
    use mmcl_scan::Kind;
    use std::path::PathBuf;

    fn finding(sev: Severity, inner: Option<&str>, file: Option<&str>) -> Finding {
        Finding {
            severity: sev,
            kind: Kind::LauncherCredentialFileRef,
            file: PathBuf::from("/p/mods/x.jar"),
            file_sha256: file.map(str::to_string),
            inner_sha256: inner.map(str::to_string),
            locator: "optifine/Installer.updateLauncherJson".into(),
            message: "m".into(),
        }
    }

    fn ack() -> ScanAcknowledgement {
        ScanAcknowledgement {
            inner_sha256: Some("AA".into()),
            kind: Some("launcher_credential_file_ref".into()),
            locator: Some("optifine/Installer.updateLauncherJson".into()),
            reason: Some("ok".into()),
            ..Default::default()
        }
    }

    /// Records what it is asked and answers with `allow`.
    struct Approvals {
        approved: parking_lot::Mutex<Vec<(String, String)>>,
        asked: parking_lot::Mutex<Vec<AckPrompt>>,
        allow: bool,
    }

    impl Approvals {
        fn new(allow: bool) -> Approvals {
            Approvals {
                approved: Default::default(),
                asked: Default::default(),
                allow,
            }
        }
    }

    impl AckApprovals for Approvals {
        fn is_approved(&self, pack_url: &str, approval: &str) -> bool {
            self.approved
                .lock()
                .iter()
                .any(|(u, a)| u == pack_url && a == approval)
        }
        fn record(&self, pack_url: &str, approvals: &[String]) {
            for a in approvals {
                self.approved.lock().push((pack_url.into(), a.clone()));
            }
        }
        fn ask(&self, prompt: AckPrompt) -> BoxFuture<'_, bool> {
            self.asked.lock().push(prompt);
            let allow = self.allow;
            Box::pin(async move { allow })
        }
    }

    #[test]
    fn acknowledged_high_does_not_block() {
        let silenced = [Matched {
            finding: finding(Severity::High, Some("aa"), None),
            ack: ack(),
        }];
        let r = evaluate(
            "P",
            Path::new("/p"),
            &Results::default(),
            &silenced,
            vec![],
            &NullSink,
        );
        assert!(r.is_ok());
    }

    #[test]
    fn the_approval_key_is_the_shared_format() {
        let mut f = finding(Severity::High, Some(" AA "), None);
        f.locator = "  a/B.c  ".into();
        assert_eq!(approval_key(&f), "LAUNCHER_CREDENTIAL_FILE_REF||aa|a/B.c");
    }

    #[tokio::test]
    async fn acknowledgements_silence_only_for_a_trusted_pack_or_after_the_player_allows() {
        let flagged = || vec![finding(Severity::High, Some("aa"), None)];
        let trusted = "https://micauseaststorage.blob.core.windows.net/mc-launcher-api/p.json";
        let other = "https://example.com/p.json";

        // A trusted host: silenced without asking.
        let a = Approvals::new(false);
        let (s, r) = apply_acknowledgements("P", Some(trusted), flagged(), &[ack()], &a).await;
        assert_eq!((s.len(), r.len()), (1, 0));
        assert!(a.asked.lock().is_empty());

        // Another host, "Don't allow": asked once, still counts, nothing stored.
        let a = Approvals::new(false);
        let (s, r) = apply_acknowledgements("P", Some(other), flagged(), &[ack()], &a).await;
        assert_eq!((s.len(), r.len()), (0, 1));
        assert_eq!(a.asked.lock().len(), 1);
        assert!(a.approved.lock().is_empty());

        // "Allow and launch": silenced and stored, so the next launch does not ask.
        let a = Approvals::new(true);
        let (s, _) = apply_acknowledgements("P", Some(other), flagged(), &[ack()], &a).await;
        assert_eq!(s.len(), 1);
        assert_eq!(
            a.approved.lock().as_slice(),
            [(
                other.to_string(),
                "LAUNCHER_CREDENTIAL_FILE_REF||aa|optifine/Installer.updateLauncherJson"
                    .to_string()
            )]
        );
        let (s, r) = apply_acknowledgements("P", Some(other), flagged(), &[ack()], &a).await;
        assert_eq!((s.len(), r.len()), (1, 0));
        assert_eq!(a.asked.lock().len(), 1, "asked once");

        // No one to ask (server mode): nothing silenced.
        let (s, r) =
            apply_acknowledgements("P", Some(other), flagged(), &[ack()], &NoAckApprovals).await;
        assert_eq!((s.len(), r.len()), (0, 1));
        // An unacknowledged finding is never asked about.
        let a = Approvals::new(true);
        let (s, r) = apply_acknowledgements("P", Some(other), flagged(), &[], &a).await;
        assert_eq!((s.len(), r.len()), (0, 1));
        assert!(a.asked.lock().is_empty());
    }

    #[test]
    fn the_prompt_shows_pack_text_cleaned_and_capped() {
        assert_eq!(
            clean_pack_text("  a\u{202E}b\nc\u{7}d\u{200B} ", 10),
            "ab cd"
        );
        assert_eq!(clean_pack_text("abcdef", 3), "abc\u{2026}");
        assert_eq!(clean_pack_text("\u{200F}x", 3), "x");
        let mut f = finding(Severity::High, None, None);
        f.file = PathBuf::from("/p/mods/\u{202E}evil.jar");
        let mut a = ack();
        a.reason = Some("r".repeat(400));
        let p = AckPrompt::new(&"N".repeat(100), &[Matched { finding: f, ack: a }]);
        assert_eq!(p.pack_name.chars().count(), 81);
        assert_eq!(p.items[0].file_name, "evil.jar");
        assert_eq!(p.items[0].kind, "LAUNCHER_CREDENTIAL_FILE_REF");
        assert_eq!(p.items[0].reason.chars().count(), 301);
        assert!(p.body().contains("evil.jar"));
    }

    #[test]
    fn unacknowledged_high_blocks_medium_does_not() {
        let r = evaluate(
            "P",
            Path::new("/p"),
            &Results::default(),
            &[],
            vec![finding(Severity::Medium, None, None)],
            &NullSink,
        );
        assert!(r.is_ok());
        let r = evaluate(
            "P",
            Path::new("/p"),
            &Results::default(),
            &[],
            vec![finding(Severity::High, Some("aa"), Some("bb"))],
            &NullSink,
        );
        assert!(matches!(r, Err(ModpackError::ScanDetection(_))));
    }

    #[test]
    fn neko_hits_always_block() {
        let neko = Results {
            stage1: vec!["/p/mods/evil.jar".into()],
            ..Default::default()
        };
        let r = evaluate("P", Path::new("/p"), &neko, &[], vec![], &NullSink);
        let Err(ModpackError::ScanDetection(b)) = r else {
            panic!("blocked expected")
        };
        assert_eq!(b.stage1_and_high, ["/p/mods/evil.jar"]);
    }

    #[test]
    fn hint_prefers_inner_hash() {
        let h = acknowledgement_hint(&finding(Severity::High, Some("in\"ner"), Some("outer")));
        assert!(h.iter().any(|l| l == "    \"innerSha256\": \"in\\\"ner\","));
        assert!(h.iter().any(|l| l == "    // \"fileSha256\": \"outer\","));
        let none = acknowledgement_hint(&finding(Severity::High, None, None));
        assert_eq!(none.len(), 1);
    }

    #[tokio::test]
    async fn scans_a_clean_folder() {
        let d = tempfile::tempdir().unwrap();
        let paths = Arc::new(mmcl_core::DataPaths::at_root(
            d.path(),
            mmcl_core::GameMode::Client,
        ));
        let p = GameModPack::from_manifest(
            paths,
            mmcl_manifest::PackManifest {
                pack_name: Some("Clean".into()),
                ..Default::default()
            },
            None,
            None,
        );
        p.prepare_environment().unwrap();
        std::fs::write(p.mods_dir().join("notajar.txt"), "x").unwrap();
        let r = scan_pack_root(&p, Arc::new(NullSink), CancelToken::new(), &NoAckApprovals)
            .await
            .unwrap();
        assert!(r.is_complete());
        // A jar the scanner cannot open does not block, but the scan is incomplete.
        std::fs::write(p.mods_dir().join("broken.jar"), "not a zip").unwrap();
        let r = scan_pack_root(&p, Arc::new(NullSink), CancelToken::new(), &NoAckApprovals)
            .await
            .unwrap();
        assert!(!r.is_complete());
        assert!(r.unreadable[0].ends_with("broken.jar"));
    }
}
