// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The hosted modpack manifest (`.mmcjson`) as pure data.
//!
//! * [`PackManifest`] is the runtime view of a manifest, parsed with the same leniency Gson
//!   gives the Java launcher: type coercion on primitives, last duplicate key wins, `null`
//!   means absent, `null` list elements are dropped, and a `json5` fallback for manifests
//!   written with comments or single quotes (reported through [`Syntax::Lenient`]).
//! * [`document::ModPackDocument`] is the editor model: a raw, order-preserving JSON object
//!   so unknown keys survive an edit, printed exactly the way Gson pretty-prints so editor
//!   diffs stay minimal ([`gson::to_pretty_string`]).
//! * Small pure helpers the pack runtime and the UI share: news and links, scan
//!   acknowledgements, server addresses, play-time labels, version comparison, mod conflict
//!   rules and the pending-update diff.
//!
//! The crate does no network or async work. The only file I/O is
//! [`document::ModPackDocument::write_local_manifest`].

pub mod conflicts;
pub mod diff;
pub mod document;
pub mod error;
pub mod files;
pub mod gson;
pub mod lenient;
pub mod news;
pub mod optional;
pub mod pack;
pub mod play_time;
pub mod scan;
pub mod server;
pub mod string_or_array;
pub mod url_validation;
pub mod version;

pub use error::ManifestParseError;
pub use files::{HashAlgo, ManifestFile, Side, usable_hash};
pub use gson::Syntax;
pub use news::{LinkItem, NewsItem, NewsKind};
pub use optional::OptionalMod;
pub use pack::{ModLoaderKind, PackManifest, ParsedManifest};
pub use scan::{FindingKey, ScanAcknowledgement};
pub use server::ServerFavorite;
pub use string_or_array::StringOrArray;

/// Localization key for the warning a caller logs when a manifest only parsed through the
/// lenient (`json5`) fallback. Argument `{0}` is the manifest URL or path.
pub const LOG_KEY_LENIENT_SYNTAX: &str = "log.manifest.lenientSyntax";

/// Every character outside ASCII `[A-Za-z0-9]` removed, as Java's `replaceAll("[^a-zA-Z0-9]", "")`.
pub(crate) fn ascii_alnum_only(s: &str) -> String {
    s.chars().filter(|c| c.is_ascii_alphanumeric()).collect()
}

/// Whether a pack name holds a control character (C0, DEL or C1) or a double quote. A pack name
/// ends up in folder names, shortcuts and Steam launch options, where neither belongs.
pub fn has_forbidden_name_chars(name: &str) -> bool {
    name.chars()
        .any(|c| c < '\u{20}' || c == '\u{7f}' || ('\u{80}'..='\u{9f}').contains(&c) || c == '"')
}

/// Whether a pack name can name a pack: at least one ASCII letter or digit (a name made only of
/// other characters has no folder of its own), and no [`has_forbidden_name_chars`] character
/// (Java `GameModPackMetadata.isUsablePackName`).
pub fn is_usable_pack_name(name: &str) -> bool {
    !ascii_alnum_only(name).is_empty() && !has_forbidden_name_chars(name)
}

/// Case-insensitive equality in the spirit of Java's `equalsIgnoreCase`.
pub(crate) fn eq_ignore_case(a: &str, b: &str) -> bool {
    a == b || a.to_lowercase() == b.to_lowercase()
}

/// `Some(trimmed)` when the value has non-whitespace content.
pub(crate) fn non_blank(s: Option<&str>) -> Option<&str> {
    s.map(str::trim).filter(|t| !t.is_empty())
}

#[cfg(test)]
mod name_tests {
    #[test]
    fn names_with_control_characters_or_quotes_are_refused() {
        use super::is_usable_pack_name as ok;
        assert!(ok("Paddington's Dream"));
        assert!(ok("Forge 1.12.2"));
        assert!(ok("Caf\u{e9} \u{4e16}\u{754c} 2"));
        assert!(!ok("Alto\" --mcp"));
        assert!(!ok("Alto\nline"));
        assert!(!ok("Alto\tTab"));
        assert!(!ok("Alto\u{7f}"));
        assert!(!ok("Alto\u{9b}"));
        assert!(!ok("Alto\u{80}"));
        assert!(ok("Alto\u{a0}"));
        assert!(!ok("\u{4e16}\u{754c}"), "no ASCII letter or digit");
        assert!(!ok(""));
    }
}
