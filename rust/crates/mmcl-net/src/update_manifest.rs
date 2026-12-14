// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The signed file list every launcher release carries (Java `UpdateManifest`).
//!
//! A release lists its files in `SHA256SUMS` and signs that list with Ed25519 in
//! `SHA256SUMS.sig`. The expected SHA-256 of an update comes only from a list that one of
//! [`PRODUCTION_KEYS`] signed and that names the release being installed; a file the list does
//! not name, or a release without a valid list, keeps no hash and so is never installed in-app
//! (the selector offers only hashed files), only linked.
//!
//! `SHA256SUMS` is exactly: `mmcl-update-manifest 1`, `key <16 hex>`, `tag <tag>`, then one
//! `<64 lower hex>  <name>` line per file, LF line ends, ending with one LF.

use std::collections::HashSet;

use mmcl_i18n::t;

use crate::update::{ReleaseAsset, ReleaseInfo};

/// The list's asset name.
pub const MANIFEST_NAME: &str = "SHA256SUMS";
/// The signature's asset name.
pub const SIGNATURE_NAME: &str = "SHA256SUMS.sig";
/// Largest list read.
pub const MAX_MANIFEST_BYTES: u64 = 64 * 1024;
/// Largest signature file read.
pub const MAX_SIGNATURE_BYTES: u64 = 1024;

/// The keys update lists are signed with: key id to raw 32-byte Ed25519 public key (base64).
/// The private half lives only in the release environment's `UPDATE_SIGNING_KEY` secret. To
/// rotate, add the new key here in one release and sign later releases with it.
pub const PRODUCTION_KEYS: &[(&str, &str)] = &[(
    "0182f06a5028f10b",
    "zFP/rbZf1FHqAQpFebgF0DZrl0XrF0w+v0/ZwcLOjrs=",
)];

const HEADER: &str = "mmcl-update-manifest 1";

/// Why a release's files cannot be installed in-app. [`Unverified::message`] is localized.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Unverified {
    /// The release has no list or no signature.
    Missing,
    /// The list is malformed, too large, signed with an unknown key, or the signature fails.
    Invalid,
    /// The signed list names another release.
    OtherRelease,
    /// Fetching the list or signature failed.
    Fetch(String),
}

impl Unverified {
    /// The localized reason.
    pub fn message(&self) -> String {
        match self {
            Unverified::Missing => t!("update.manifest.missing").into_owned(),
            Unverified::Invalid => t!("update.manifest.invalid").into_owned(),
            Unverified::OtherRelease => t!("update.manifest.otherRelease").into_owned(),
            Unverified::Fetch(m) => m.clone(),
        }
    }
}

/// The id of a raw Ed25519 public key: the first 16 hex digits of its SHA-256.
pub fn key_id(raw_key: &[u8]) -> String {
    use sha2::{Digest, Sha256};
    hex::encode(Sha256::digest(raw_key))[..16].to_string()
}

fn is_lower_hex(s: &str, len: usize) -> bool {
    s.len() == len
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn is_tag(s: &str) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'+' | b'-'))
}

fn is_file_name(s: &str) -> bool {
    !s.is_empty()
        && s == s.trim()
        && !s
            .chars()
            .any(|c| c == '/' || c == '\\' || (c as u32) < 0x20 || c == '\u{7f}')
}

/// Checks a list and its signature and returns the files it names (name, lower-case SHA-256),
/// in list order.
pub fn verify(
    manifest: &[u8],
    signature_file: &[u8],
    tag: &str,
    keys: &[(&str, &str)],
) -> Result<Vec<(String, String)>, Unverified> {
    use base64::Engine as _;
    if manifest.len() as u64 > MAX_MANIFEST_BYTES {
        return Err(Unverified::Invalid);
    }
    let text = std::str::from_utf8(manifest).map_err(|_| Unverified::Invalid)?;
    let Some(body) = text.strip_suffix('\n') else {
        return Err(Unverified::Invalid);
    };
    if text.contains('\r') {
        return Err(Unverified::Invalid);
    }
    let lines: Vec<&str> = body.split('\n').collect();
    if lines.len() < 4 || lines[0] != HEADER {
        return Err(Unverified::Invalid);
    }
    let key = lines[1]
        .strip_prefix("key ")
        .filter(|k| is_lower_hex(k, 16))
        .ok_or(Unverified::Invalid)?;
    let listed_tag = lines[2]
        .strip_prefix("tag ")
        .filter(|t| is_tag(t))
        .ok_or(Unverified::Invalid)?;

    let raw_key = keys
        .iter()
        .find(|(id, _)| *id == key)
        .map(|(_, k)| *k)
        .ok_or(Unverified::Invalid)?;
    let engine = base64::engine::general_purpose::STANDARD;
    let raw_key = engine.decode(raw_key).map_err(|_| Unverified::Invalid)?;
    let signature_text = std::str::from_utf8(signature_file).map_err(|_| Unverified::Invalid)?;
    let signature = engine
        .decode(signature_text.trim())
        .map_err(|_| Unverified::Invalid)?;
    if signature.len() != 64 {
        return Err(Unverified::Invalid);
    }
    ring::signature::UnparsedPublicKey::new(&ring::signature::ED25519, &raw_key)
        .verify(manifest, &signature)
        .map_err(|_| Unverified::Invalid)?;

    // Only after the signature holds is the content trusted.
    if listed_tag != tag {
        return Err(Unverified::OtherRelease);
    }
    let mut seen = HashSet::new();
    let mut files = Vec::new();
    for line in &lines[3..] {
        let (hash, name) = line.split_once("  ").ok_or(Unverified::Invalid)?;
        if !is_lower_hex(hash, 64) || !is_file_name(name) || !seen.insert(name) {
            return Err(Unverified::Invalid);
        }
        files.push((name.to_string(), hash.to_string()));
    }
    Ok(files)
}

/// The release with every file's hash removed: offered as a page link only.
pub fn without_hashes(mut release: ReleaseInfo) -> ReleaseInfo {
    for a in &mut release.assets {
        a.sha256 = None;
    }
    release
}

fn asset<'a>(release: &'a ReleaseInfo, name: &str) -> Option<&'a ReleaseAsset> {
    release.assets.iter().find(|a| a.name == name)
}

/// The release with each file's SHA-256 taken from its signed list, fetching the list and
/// signature with `fetch(url, max_bytes)`. Files the list does not name keep no hash.
pub async fn with_verified_hashes<F, Fut>(
    mut release: ReleaseInfo,
    fetch: F,
    keys: &[(&str, &str)],
) -> Result<ReleaseInfo, Unverified>
where
    F: Fn(String, u64) -> Fut,
    Fut: Future<Output = Result<Vec<u8>, String>>,
{
    let (Some(list), Some(sig)) = (
        asset(&release, MANIFEST_NAME).map(|a| a.url.clone()),
        asset(&release, SIGNATURE_NAME).map(|a| a.url.clone()),
    ) else {
        return Err(Unverified::Missing);
    };
    let manifest = fetch(list, MAX_MANIFEST_BYTES)
        .await
        .map_err(Unverified::Fetch)?;
    let signature = fetch(sig, MAX_SIGNATURE_BYTES)
        .await
        .map_err(Unverified::Fetch)?;
    let hashes = verify(&manifest, &signature, &release.tag, keys)?;
    for a in &mut release.assets {
        a.sha256 = hashes
            .iter()
            .find(|(name, _)| *name == a.name)
            .map(|(_, h)| h.clone());
    }
    Ok(release)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_production_key_id_derives_from_its_key() {
        assert!(!PRODUCTION_KEYS.is_empty());
        use base64::Engine;
        for (id, key) in PRODUCTION_KEYS {
            let raw = base64::engine::general_purpose::STANDARD
                .decode(key)
                .unwrap();
            assert_eq!(raw.len(), 32, "{id}");
            assert_eq!(key_id(&raw), *id);
        }
    }
    use base64::Engine as _;
    use ring::signature::{Ed25519KeyPair, KeyPair};

    const B64: base64::engine::GeneralPurpose = base64::engine::general_purpose::STANDARD;

    struct Signer {
        pair: Ed25519KeyPair,
        id: String,
        public: String,
    }

    fn signer(seed: u8) -> Signer {
        let pair = Ed25519KeyPair::from_seed_unchecked(&[seed; 32]).unwrap();
        let raw = pair.public_key().as_ref().to_vec();
        Signer {
            id: key_id(&raw),
            public: B64.encode(&raw),
            pair,
        }
    }

    fn list(s: &Signer, tag: &str, files: &[(&str, &str)]) -> Vec<u8> {
        let mut m = format!("mmcl-update-manifest 1\nkey {}\ntag {tag}\n", s.id);
        for (name, hash) in files {
            m.push_str(&format!("{hash}  {name}\n"));
        }
        m.into_bytes()
    }

    fn sign(s: &Signer, bytes: &[u8]) -> Vec<u8> {
        format!("{}\n", B64.encode(s.pair.sign(bytes).as_ref())).into_bytes()
    }

    fn keys(s: &Signer) -> Vec<(&str, &str)> {
        vec![(s.id.as_str(), s.public.as_str())]
    }

    #[test]
    fn a_signed_list_for_the_release_gives_its_hashes() {
        let s = signer(7);
        let h = "a".repeat(64);
        let m = list(
            &s,
            "rs-2026.12.1",
            &[("x.msi", &h), ("y.deb", &"b".repeat(64))],
        );
        let got = verify(&m, &sign(&s, &m), "rs-2026.12.1", &keys(&s)).unwrap();
        assert_eq!(got[0], ("x.msi".to_string(), h));
        assert_eq!(got.len(), 2);
    }

    #[test]
    fn anything_unsigned_altered_foreign_or_malformed_is_refused() {
        let s = signer(7);
        let other = signer(9);
        let h = "a".repeat(64);
        let m = list(&s, "rs-1", &[("x.msi", &h)]);
        let sig = sign(&s, &m);
        // Wrong release.
        assert_eq!(
            verify(&m, &sig, "rs-2", &keys(&s)),
            Err(Unverified::OtherRelease)
        );
        // Unknown key, altered content, a signature from another key.
        assert_eq!(
            verify(&m, &sig, "rs-1", &keys(&other)),
            Err(Unverified::Invalid)
        );
        let mut altered = m.clone();
        let at = altered.len() - 2;
        altered[at] = b'x';
        assert_eq!(
            verify(&altered, &sig, "rs-1", &keys(&s)),
            Err(Unverified::Invalid)
        );
        assert_eq!(
            verify(&m, &sign(&other, &m), "rs-1", &keys(&s)),
            Err(Unverified::Invalid)
        );
        // Malformed, even when correctly signed.
        for bad in [
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n", s.id),
            format!("mmcl-update-manifest 2\nkey {}\ntag rs-1\n{h}  x\n", s.id),
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n{h}  x", s.id),
            format!("mmcl-update-manifest 1\r\nkey {}\ntag rs-1\n{h}  x\n", s.id),
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n{h} x\n", s.id),
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n{h}  a/x\n", s.id),
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n{h}  x \n", s.id),
            format!(
                "mmcl-update-manifest 1\nkey {}\ntag rs-1\n{h}  x\n{h}  x\n",
                s.id
            ),
            format!(
                "mmcl-update-manifest 1\nkey {}\ntag rs-1\n{}  x\n",
                s.id,
                "A".repeat(64)
            ),
            format!("mmcl-update-manifest 1\nkey {}\ntag rs-1\n\n{h}  x\n", s.id),
        ] {
            let b = bad.into_bytes();
            assert_eq!(
                verify(&b, &sign(&s, &b), "rs-1", &keys(&s)),
                Err(Unverified::Invalid),
                "{}",
                String::from_utf8_lossy(&b)
            );
        }
        assert_eq!(
            verify(&m, b"not base64", "rs-1", &keys(&s)),
            Err(Unverified::Invalid)
        );
    }

    #[test]
    fn the_key_id_is_the_start_of_the_keys_sha256() {
        // SHA-256 of 32 zero bytes starts with 66687aadf862bd77.
        assert_eq!(key_id(&[0u8; 32]), "66687aadf862bd77");
    }

    fn release(names: &[&str]) -> ReleaseInfo {
        ReleaseInfo {
            tag: "rs-1".into(),
            version: "1".into(),
            url: "https://github.com/x".into(),
            notes: None,
            assets: names
                .iter()
                .map(|n| ReleaseAsset {
                    name: (*n).into(),
                    url: format!("u/{n}"),
                    size: None,
                    sha256: Some("f".repeat(64)),
                })
                .collect(),
        }
    }

    #[test]
    fn hashes_come_only_from_the_signed_list() {
        let s = signer(3);
        let h = "c".repeat(64);
        let m = list(&s, "rs-1", &[("a.msi", &h)]);
        let sig = sign(&s, &m);
        let fetch = |url: String, _max: u64| {
            let (m, sig) = (m.clone(), sig.clone());
            async move {
                match url.as_str() {
                    "u/SHA256SUMS" => Ok(m),
                    "u/SHA256SUMS.sig" => Ok(sig),
                    _ => Err("no".to_string()),
                }
            }
        };
        let r = futures_lite_block_on(with_verified_hashes(
            release(&["a.msi", "b.deb", MANIFEST_NAME, SIGNATURE_NAME]),
            fetch,
            &keys(&s),
        ))
        .unwrap();
        assert_eq!(r.assets[0].sha256.as_deref(), Some(h.as_str()));
        assert_eq!(r.assets[1].sha256, None, "unlisted files keep no hash");
        let missing =
            futures_lite_block_on(with_verified_hashes(release(&["a.msi"]), fetch, &keys(&s)));
        assert_eq!(missing, Err(Unverified::Missing));
        assert!(
            without_hashes(release(&["a.msi"])).assets[0]
                .sha256
                .is_none()
        );
    }

    fn futures_lite_block_on<F: Future>(f: F) -> F::Output {
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(f)
    }
}
