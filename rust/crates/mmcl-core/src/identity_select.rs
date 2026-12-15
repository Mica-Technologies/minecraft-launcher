// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.
//
// Shared between the library (`identity`), mmcl-core's `build.rs` and mmcl-app's `build.rs`
// (through `include!`), so every reader of `MMCL_IDENTITY` parses it the same way. xtask reads
// the variable at run time through `IdentityKind::from_env_value`, which calls this too.
// Keep this file free of `use` statements and crate paths.

/// The build-time environment variable that picks the identity.
#[allow(dead_code)]
pub const IDENTITY_ENV: &str = "MMCL_IDENTITY";

/// `MMCL_IDENTITY` value for the Java launcher's identity (also the default).
#[allow(dead_code)]
pub const IDENTITY_VALUE_JAVA: &str = "java";

/// `MMCL_IDENTITY` value for the side-by-side Rust identity.
#[allow(dead_code)]
pub const IDENTITY_VALUE_RUST_SIDE_BY_SIDE: &str = "rust-side-by-side";

/// What a value of `MMCL_IDENTITY` selects: `Some(false)` for the Java identity (unset, empty,
/// or `java`), `Some(true)` for the side-by-side one (`rust-side-by-side`), `None` for anything
/// else, which must fail the build. Exact, case-sensitive match.
#[allow(dead_code)]
pub const fn identity_value_is_side_by_side(value: Option<&str>) -> Option<bool> {
    match value {
        None => Some(false),
        Some(v) => {
            if v.is_empty() || identity_bytes_eq(v.as_bytes(), IDENTITY_VALUE_JAVA.as_bytes()) {
                Some(false)
            } else if identity_bytes_eq(v.as_bytes(), IDENTITY_VALUE_RUST_SIDE_BY_SIDE.as_bytes())
            {
                Some(true)
            } else {
                None
            }
        }
    }
}

#[allow(dead_code)]
const fn identity_bytes_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut i = 0;
    while i < a.len() {
        if a[i] != b[i] {
            return false;
        }
        i += 1;
    }
    true
}
