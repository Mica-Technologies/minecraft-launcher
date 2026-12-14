// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Scrubs credentials out of text before it reaches a log (Java `SensitiveDataRedactor`).
//!
//! [`redact`] runs on every launcher log line. It first replaces every live secret the launcher
//! holds ([`register_secret`]: each signed-in account's access token, the MCP token and the
//! single-instance token) wherever it occurs; then removes the values of `--accessToken` and
//! `--clientToken` (space or `=` separated) and the token in a legacy `token:<token>:<uuid>`
//! session string, keeping the trailing UUID on purpose so the line stays recognisable; and as a
//! backstop JSON Web Tokens, `Bearer` and Xbox authorization values, OAuth token fields in
//! JSON, authorization codes in URLs and passwords inside URLs.
//!
//! [`redact_strict`] is for text that leaves the machine or reaches another process (MCP output,
//! shared crash reports): it does everything [`redact`] does and also removes dashed UUIDs and
//! bare 32-hex runs. MD5 hashes are an accepted false positive; SHA-1s (40 hex) survive because
//! the pattern is word-boundary anchored.

use std::borrow::Cow;
use std::sync::LazyLock;

use regex::Regex;

/// What a removed secret is replaced with.
pub const REDACTED: &str = "[REDACTED]";

static ACCESS_TOKEN: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(--accessToken)([=\s]+)\S+").expect("access token pattern"));

static CLIENT_TOKEN: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(--clientToken)([=\s]+)\S+").expect("client token pattern"));

static LEGACY_SESSION: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"token:[A-Za-z0-9._-]+:([0-9a-fA-F-]{32,36})").expect("legacy session pattern")
});

static JWT: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"(?-u:\b)eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]+")
        .expect("jwt pattern")
});

static BEARER: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(?i)((?-u:\b)Bearer\s+)[^\s"',;]+"#).expect("bearer pattern"));

static XBL: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"(XBL3\.0 x=)[^;\s]+;[^\s"',]+"#).expect("xbl pattern"));

static JSON_TOKEN: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r#"("(?:access|refresh|id)_token"\s*:\s*")[^"]+(")"#).expect("json token pattern")
});

static AUTH_CODE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"([?&]code=)[^&\s"']+"#).expect("auth code pattern"));

static URL_USERINFO: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(://)[^/\s:@]+:[^/\s@]+@").expect("url userinfo pattern"));

/// Shortest secret that is registered: shorter values would replace ordinary words.
pub const MIN_SECRET_LENGTH: usize = 12;

static LIVE_SECRETS: LazyLock<parking_lot::RwLock<Vec<String>>> =
    LazyLock::new(|| parking_lot::RwLock::new(Vec::new()));

/// Registers a secret the launcher holds (an access token, the MCP token, the single-instance
/// token) so [`redact`] replaces it wherever it occurs. Values shorter than
/// [`MIN_SECRET_LENGTH`] characters are ignored.
pub fn register_secret(secret: &str) {
    if secret.chars().count() < MIN_SECRET_LENGTH {
        return;
    }
    let mut set = LIVE_SECRETS.write();
    if !set.iter().any(|s| s == secret) {
        set.push(secret.to_string());
    }
}

/// Forgets a registered secret.
pub fn forget_secret(secret: &str) {
    LIVE_SECRETS.write().retain(|s| s != secret);
}

static UUID_DASHED: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b")
        .expect("dashed uuid pattern")
});

static UUID_UNDASHED: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\b[0-9a-fA-F]{32}\b").expect("undashed uuid pattern"));

/// Applies `re` to `input`, keeping the borrow when nothing matched.
fn replace<'a>(input: Cow<'a, str>, re: &Regex, with: &str) -> Cow<'a, str> {
    match input {
        Cow::Borrowed(s) => re.replace_all(s, with),
        Cow::Owned(s) => match re.replace_all(&s, with) {
            Cow::Borrowed(_) => Cow::Owned(s),
            Cow::Owned(changed) => Cow::Owned(changed),
        },
    }
}

/// Removes launch tokens from `input`. Text without secrets comes back borrowed.
pub fn redact(input: &str) -> Cow<'_, str> {
    if input.is_empty() {
        return Cow::Borrowed(input);
    }
    let mut out = Cow::Borrowed(input);
    for secret in LIVE_SECRETS.read().iter() {
        if out.contains(secret.as_str()) {
            out = Cow::Owned(out.replace(secret.as_str(), REDACTED));
        }
    }
    let out = replace(out, &ACCESS_TOKEN, "${1}${2}[REDACTED]");
    let out = replace(out, &CLIENT_TOKEN, "${1}${2}[REDACTED]");
    let out = replace(out, &LEGACY_SESSION, "token:[REDACTED]:${1}");
    let out = replace(out, &JWT, REDACTED);
    let out = replace(out, &BEARER, "${1}[REDACTED]");
    let out = replace(out, &XBL, "${1}[REDACTED]");
    let out = replace(out, &JSON_TOKEN, "${1}[REDACTED]${2}");
    let out = replace(out, &AUTH_CODE, "${1}[REDACTED]");
    replace(out, &URL_USERINFO, "${1}[REDACTED]@")
}

/// [`redact`] plus every dashed UUID and bare 32-hex run, and the user's home folder shown
/// as `~` (it usually holds the account name).
pub fn redact_strict(input: &str) -> Cow<'_, str> {
    if input.is_empty() {
        return Cow::Borrowed(input);
    }
    let out = redact(input);
    let out = replace(out, &UUID_DASHED, REDACTED);
    let out = replace(out, &UUID_UNDASHED, REDACTED);
    match &*HOME {
        Some(re) => replace(out, re, "~${after}"),
        None => out,
    }
}

static HOME: LazyLock<Option<Regex>> =
    LazyLock::new(|| std::env::home_dir().and_then(|h| home_pattern(&h.to_string_lossy())));

/// A pattern for `home` in its plain, forward-slash, backslash and JSON-escaped (doubled
/// backslash) spellings, any case, when followed by a separator, white space, a quote, other
/// punctuation or the end (so `/home/al` never matches inside `/home/alice`). `None` for a
/// home shorter than 4 characters or a bare drive.
fn home_pattern(home: &str) -> Option<Regex> {
    let home = home.trim_end_matches(['/', '\\']);
    let bare_drive = home.len() == 2 && home.ends_with(':');
    if home.chars().count() < 4 || bare_drive {
        return None;
    }
    let mut spellings = vec![
        home.to_string(),
        home.replace('\\', "/"),
        home.replace('/', "\\"),
        home.replace('/', "\\").replace('\\', "\\\\"),
    ];
    // Longest first, so the doubled spelling wins over its single-backslash prefix.
    spellings.sort_by_key(|s| std::cmp::Reverse(s.len()));
    spellings.dedup();
    let alternatives: Vec<String> = spellings.iter().map(|s| regex::escape(s)).collect();
    Regex::new(&format!(
        r"(?i)(?:{})(?P<after>[^\p{{L}}\p{{N}}_]|$)",
        alternatives.join("|")
    ))
    .ok()
}

/// [`redact_strict`]'s home masking against a given home folder (for tests).
pub fn mask_home<'a>(input: &'a str, home: &str) -> Cow<'a, str> {
    match home_pattern(home) {
        Some(re) => re.replace_all(input, "~${after}"),
        None => Cow::Borrowed(input),
    }
}

#[cfg(test)]
mod tests {
    //! Port of `SensitiveDataRedactorTest`.
    use super::*;

    fn r(s: String) -> String {
        redact(&s).into_owned()
    }

    fn rs(s: String) -> String {
        redact_strict(&s).into_owned()
    }

    #[test]
    fn a_live_secret_is_removed_wherever_it_appears() {
        let token = "live-token-0123456789-abcdef";
        register_secret(token);
        register_secret("short");
        for line in [
            format!("java -Dfoo={token} -jar x.jar"),
            format!("java -cp x.jar Main {token} --demo"),
            format!("{{\"t\":\"{token}\"}}"),
        ] {
            let out = r(line);
            assert!(!out.contains(token), "{out}");
            assert!(out.contains(REDACTED));
        }
        assert_eq!(r("a short word".into()), "a short word");
        forget_secret(token);
        assert_eq!(r(format!("x {token}")), format!("x {token}"));
    }

    #[test]
    fn backstop_patterns_catch_token_shapes() {
        let jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJlLXBhcnQ";
        assert_eq!(r(format!("got {jwt} ok")), "got [REDACTED] ok");
        assert_eq!(
            r("Authorization: Bearer abc.def-123, next".into()),
            "Authorization: Bearer [REDACTED], next"
        );
        assert_eq!(
            r("Authorization: XBL3.0 x=1234567;eyJsecret-token-value".into()),
            "Authorization: XBL3.0 x=[REDACTED]"
        );
        assert_eq!(
            r(r#"{"access_token" : "abc", "refresh_token":"def", "id_token":"ghi"}"#.into()),
            r#"{"access_token" : "[REDACTED]", "refresh_token":"[REDACTED]", "id_token":"[REDACTED]"}"#
        );
        assert_eq!(
            r("https://login.live.com/oauth20_desktop.srf?code=M.C123_abc&lc=1033".into()),
            "https://login.live.com/oauth20_desktop.srf?code=[REDACTED]&lc=1033"
        );
        assert_eq!(
            r("proxy http://user:pa55@proxy.example:8080/".into()),
            "proxy http://[REDACTED]@proxy.example:8080/"
        );
        assert_eq!(r("an ordinary line".into()), "an ordinary line");
    }

    #[test]
    fn the_home_folder_is_masked_in_every_spelling_but_not_a_longer_name() {
        let home = "C:\\Users\\Al";
        assert_eq!(
            mask_home(r"at C:\Users\Al\mods\x.jar", home),
            r"at ~\mods\x.jar"
        );
        assert_eq!(mask_home("at c:/users/al/mods", home), "at ~/mods");
        assert_eq!(
            mask_home(r#"{"p":"C:\\Users\\Al\\x"}"#, home),
            r#"{"p":"~\\x"}"#
        );
        assert_eq!(mask_home(r"C:\Users\Al", home), "~");
        assert_eq!(mask_home(r"C:\Users\Alice\x", home), r"C:\Users\Alice\x");
        assert_eq!(
            mask_home("/home/al/x and /home/alice", "/home/al/"),
            "~/x and /home/alice"
        );
        assert_eq!(mask_home("C:/x", "C:"), "C:/x");
        assert_eq!(mask_home("/a/b", "/a"), "/a/b");
    }

    const FAKE_TOKEN: &str = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.Zm9vYmFyYmF6cXV4";
    const FAKE_UUID_DASHED: &str = "069a79f4-44e9-4726-a5be-fca90e38aaf5";
    const FAKE_UUID_UNDASHED: &str = "069a79f444e94726a5befca90e38aaf5";

    #[test]
    fn redact_passes_empty_string_through() {
        assert_eq!(redact(""), "");
        assert_eq!(redact_strict(""), "");
    }

    #[test]
    fn redact_leaves_ordinary_log_lines_untouched_and_borrowed() {
        let line = "[12:04:11] [main/INFO]: Loaded 412 mods in 8.2s";
        let out = redact(line);
        assert_eq!(out, line);
        assert!(matches!(out, Cow::Borrowed(_)));
    }

    #[test]
    fn redact_strips_space_separated_access_token() {
        let out = r(format!("--accessToken {FAKE_TOKEN} --version 1.20.1"));
        assert!(!out.contains(FAKE_TOKEN));
        assert!(out.contains("--accessToken"));
        assert!(out.contains("--version 1.20.1"));
        assert_eq!(out, "--accessToken [REDACTED] --version 1.20.1");
    }

    #[test]
    fn redact_strips_equals_separated_access_token() {
        let out = r(format!("--accessToken={FAKE_TOKEN}"));
        assert!(!out.contains(FAKE_TOKEN));
        assert_eq!(out, "--accessToken=[REDACTED]");
    }

    #[test]
    fn redact_strips_client_token_in_both_separator_forms() {
        let spaced = r(format!("--clientToken {FAKE_TOKEN}"));
        let equals = r(format!("--clientToken={FAKE_TOKEN}"));
        assert!(!spaced.contains(FAKE_TOKEN));
        assert!(!equals.contains(FAKE_TOKEN));
    }

    #[test]
    fn redact_strips_legacy_session_token_but_keeps_trailing_uuid() {
        let out = r(format!("--session token:{FAKE_TOKEN}:{FAKE_UUID_UNDASHED}"));
        assert!(!out.contains(FAKE_TOKEN));
        assert!(out.contains(FAKE_UUID_UNDASHED));
        assert_eq!(
            out,
            format!("--session token:[REDACTED]:{FAKE_UUID_UNDASHED}")
        );
    }

    #[test]
    fn redact_strips_every_secret_on_a_line_not_just_the_first() {
        let out = r(format!(
            "java --accessToken {FAKE_TOKEN} --clientToken {FAKE_TOKEN} -Xmx8G"
        ));
        assert!(!out.contains(FAKE_TOKEN));
        assert!(out.contains("-Xmx8G"));
    }

    #[test]
    fn redact_strict_strips_dashed_uuid() {
        let out = rs(format!("--uuid {FAKE_UUID_DASHED}"));
        assert!(!out.contains(FAKE_UUID_DASHED));
    }

    #[test]
    fn redact_strict_strips_undashed_uuid() {
        let out = rs(format!("--uuid {FAKE_UUID_UNDASHED}"));
        assert!(!out.contains(FAKE_UUID_UNDASHED));
    }

    #[test]
    fn redact_strict_also_strips_the_legacy_session_tail_that_redact_preserves() {
        let input = format!("--session token:{FAKE_TOKEN}:{FAKE_UUID_UNDASHED}");
        assert!(redact(&input).contains(FAKE_UUID_UNDASHED));
        let strict = redact_strict(&input);
        assert!(!strict.contains(FAKE_TOKEN));
        assert!(!strict.contains(FAKE_UUID_UNDASHED));
    }

    #[test]
    fn redact_strict_still_strips_tokens_like_redact_does() {
        let out = rs(format!("--accessToken={FAKE_TOKEN}"));
        assert!(!out.contains(FAKE_TOKEN));
    }

    #[test]
    fn redact_strict_leaves_sha1_hashes_alone() {
        let sha1 = "da39a3ee5e6b4b0d3255bfef95601890afd80709";
        let out = rs(format!("Verifying artifact {sha1}"));
        assert!(out.contains(sha1));
    }

    #[test]
    fn redact_strict_does_not_touch_short_hex_runs() {
        let line = "exit code 0x1F, chunk a3f9c2";
        assert_eq!(redact_strict(line), line);
    }

    #[test]
    fn redact_strict_leaves_ordinary_log_lines_untouched() {
        let line = "[12:04:11] [main/INFO]: Loaded 412 mods in 8.2s";
        assert_eq!(redact_strict(line), line);
    }

    #[test]
    fn redact_strict_redacts_bare_md5_as_an_accepted_false_positive() {
        let md5 = "d41d8cd98f00b204e9800998ecf8427e";
        let out = rs(format!("md5 {md5}"));
        assert!(!out.contains(md5));
    }

    #[test]
    fn redact_strict_scrubs_a_realistic_launch_command_line() {
        let cmd = format!(
            "java -Xmx8G -cp forge.jar net.minecraft.client.main.Main --username Steve --uuid \
             {FAKE_UUID_UNDASHED} --accessToken {FAKE_TOKEN} --userType msa --versionType release"
        );
        let out = redact_strict(&cmd);
        assert!(!out.contains(FAKE_TOKEN));
        assert!(!out.contains(FAKE_UUID_UNDASHED));
        assert!(out.contains("--username Steve"));
        assert!(out.contains("-Xmx8G"));
        assert!(out.contains("--userType msa"));
    }
}
