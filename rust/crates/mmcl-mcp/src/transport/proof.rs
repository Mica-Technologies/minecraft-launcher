// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The launcher proof the `--mcp` relay asks for before it sends the bearer token (shared with
//! the Java launcher: either launcher's relay may talk to either launcher).
//!
//! The relay sends a random challenge with no token; the launcher answers with
//! `hex(HMAC-SHA256(key = token, msg = "mmcl-mcp-proof-v1\n" + challenge))`. Only a program
//! that knows the token can answer, so a program that took the port cannot learn the token
//! from the relay.

/// The relay's challenge header (32 to 128 lower-case hex characters).
pub const CHALLENGE_HEADER: &str = "Mmcl-Launcher-Challenge";
/// The launcher's answer header.
pub const PROOF_HEADER: &str = "Mmcl-Launcher-Proof";

const PROOF_LABEL: &str = "mmcl-mcp-proof-v1\n";

/// Whether `s` is a well-formed challenge: `^[0-9a-f]{32,128}$`.
pub fn is_challenge(s: &str) -> bool {
    (32..=128).contains(&s.len()) && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// The proof for `challenge` under `token` (lower-case hex).
pub fn proof(token: &str, challenge: &str) -> String {
    let msg = format!("{PROOF_LABEL}{challenge}");
    mmcl_util::hash::hmac_sha256_hex(token.as_bytes(), msg.as_bytes())
}

/// The proof to send back for a request's challenge header; `None` when there is no
/// well-formed challenge or no token.
pub fn answer(token: &str, challenge: Option<&str>) -> Option<String> {
    let c = challenge?.trim();
    (!token.is_empty() && is_challenge(c)).then(|| proof(token, c))
}

/// A fresh challenge: 16 random bytes as lower-case hex.
pub fn new_challenge() -> String {
    let bytes: [u8; 16] = rand::random();
    hex::encode(bytes)
}

/// Whether `presented` is the right proof for `challenge` under `token` (constant time,
/// hex case ignored).
pub fn is_valid(token: &str, challenge: &str, presented: Option<&str>) -> bool {
    presented
        .is_some_and(|p| mmcl_util::hash::constant_time_hex_eq(p.trim(), &proof(token, challenge)))
}

#[cfg(test)]
mod tests {
    use super::*;

    const TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    #[test]
    fn matches_the_shared_test_vector() {
        assert_eq!(
            proof(TOKEN, "00112233445566778899aabbccddeeff"),
            "98df78c39f3361ae2df0566da885247044806855b6d9eec537730f901d40ef10"
        );
    }

    #[test]
    fn only_a_well_formed_challenge_is_answered() {
        let c = new_challenge();
        assert_eq!(c.len(), 32);
        assert!(is_challenge(&c));
        assert!(answer(TOKEN, Some(&c)).is_some());
        assert!(answer("", Some(&c)).is_none());
        assert!(answer(TOKEN, None).is_none());
        for bad in [
            "00112233445566778899AABBCCDDEEFF",
            "0011223344556677",
            "zz112233445566778899aabbccddeeff",
            &"a".repeat(129),
        ] {
            assert!(!is_challenge(bad), "{bad}");
        }
        assert!(is_challenge(&"a".repeat(128)));
    }

    #[test]
    fn a_proof_is_checked_against_the_token() {
        let c = new_challenge();
        let p = proof(TOKEN, &c);
        assert!(is_valid(TOKEN, &c, Some(&p)));
        assert!(is_valid(TOKEN, &c, Some(&p.to_uppercase())));
        assert!(!is_valid("other-token", &c, Some(&p)));
        assert!(!is_valid(TOKEN, &c, None));
        assert!(!is_valid(TOKEN, &c, Some("")));
    }
}
