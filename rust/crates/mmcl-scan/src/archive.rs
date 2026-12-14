// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! What both scanners open, and how they read inside it (Java `NestedArchives`).
//!
//! * A pack file is scanned when it is a `.jar` or `.litemod` anywhere, or a `.zip` under
//!   `mods/` (any depth), which older Forge loads as a mod.
//! * Inside an archive, a `.jar`, `.zip` or `.litemod` entry (any case) is opened and its
//!   entries get the same checks (jar in jar), down to [`MAX_NESTING_DEPTH`] levels. Everything
//!   read out of nested archives counts against [`MAX_NESTED_BYTES`] per top-level file, and each
//!   such read stops at [`crate::supplemental::MAX_SCAN_ENTRY_BYTES`]; past either limit the
//!   content is not scanned and the scanners report it (an incomplete scan in the signature
//!   pass, a finding of its own in the supplemental pass).
//! * A top-level entry is read up to the same per-entry limit. A larger one has its first part
//!   scanned, and one whose data fails its checksum is still scanned as read; the signature
//!   pass reports both as not fully read.

use std::io::{self, Cursor, Read, Seek};
use std::path::Path;

use zip::ZipArchive;

use crate::supplemental::MAX_SCAN_ENTRY_BYTES;

/// How many archives deep the scanners open archives inside a scanned file.
pub const MAX_NESTING_DEPTH: usize = 4;

/// The bytes read out of nested archives for one top-level file, all levels together.
pub const MAX_NESTED_BYTES: u64 = 1024 * 1024 * 1024;

/// The first bytes of a zip file (a local file header, or the end record of an empty zip).
const ZIP_MAGIC: [&[u8; 4]; 2] = [b"PK\x03\x04", b"PK\x05\x06"];

/// `true` for an entry name the scanners open as an archive: `.jar`, `.zip` or `.litemod`, any
/// case.
pub fn is_archive_name(name: &str) -> bool {
    let l = name.to_lowercase();
    l.ends_with(".jar") || l.ends_with(".zip") || l.ends_with(".litemod")
}

/// Whether a file found under the pack folder `root` is scanned: a `.jar` or `.litemod`
/// anywhere, or a `.zip` inside `mods/` (any case, any depth).
pub fn is_scan_target(root: &Path, path: &Path) -> bool {
    let name = path
        .file_name()
        .map(|n| n.to_string_lossy().to_lowercase())
        .unwrap_or_default();
    if name.ends_with(".jar") || name.ends_with(".litemod") {
        return true;
    }
    if !name.ends_with(".zip") {
        return false;
    }
    let Ok(rel) = path.strip_prefix(root) else {
        return false;
    };
    let mut parts = rel.components();
    let first = parts.next();
    parts.next().is_some()
        && first.is_some_and(|c| c.as_os_str().to_string_lossy().eq_ignore_ascii_case("mods"))
}

/// One entry's bytes, and why they are not the whole entry when they are not.
pub(crate) struct EntryBytes {
    pub bytes: Vec<u8>,
    /// `Some(reason)` when the entry was larger than the cap (the first part is in `bytes`) or
    /// its data failed to read to the end (what was read is in `bytes`).
    pub partial: Option<String>,
}

/// Reads entry `i` up to [`MAX_SCAN_ENTRY_BYTES`]. `Err` only when the entry cannot be opened
/// at all (encrypted, unsupported method, bad header).
pub(crate) fn read_entry<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    i: usize,
) -> io::Result<EntryBytes> {
    let entry = zip.by_index(i).map_err(zip_to_io)?;
    let mut bytes = Vec::with_capacity(entry.size().min(1 << 20) as usize);
    let mut limited = entry.take(MAX_SCAN_ENTRY_BYTES + 1);
    let mut buf = [0u8; 16384];
    loop {
        match limited.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => bytes.extend_from_slice(&buf[..n]),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => {
                return Ok(EntryBytes {
                    bytes,
                    partial: Some(e.to_string()),
                });
            }
        }
    }
    if bytes.len() as u64 > MAX_SCAN_ENTRY_BYTES {
        bytes.truncate(MAX_SCAN_ENTRY_BYTES as usize);
        return Ok(EntryBytes {
            bytes,
            partial: Some(mmcl_i18n::tf!(
                "scan.error.entryTruncated",
                MAX_SCAN_ENTRY_BYTES.to_string()
            )),
        });
    }
    Ok(EntryBytes {
        bytes,
        partial: None,
    })
}

pub(crate) fn zip_to_io(e: zip::result::ZipError) -> io::Error {
    match e {
        zip::result::ZipError::Io(io) => io,
        other => io::Error::new(io::ErrorKind::InvalidData, other.to_string()),
    }
}

/// The nesting state of one top-level file's scan.
pub(crate) struct Nesting {
    /// How deep the archive being read is (the top-level file is 0).
    pub depth: usize,
    /// Nested bytes still allowed for this top-level file.
    pub budget: u64,
}

impl Nesting {
    pub fn top() -> Self {
        Nesting {
            depth: 0,
            budget: MAX_NESTED_BYTES,
        }
    }

    /// `true` inside a nested archive, where every read counts against the budget.
    pub fn nested(&self) -> bool {
        self.depth > 0
    }
}

/// Reads entry `i` for the nested scan (an archive entry, or any entry of a nested archive),
/// charging what was read to `nest`'s budget. `None` when the entry is over the per-entry limit
/// or the budget left, or cannot be read in full: its content is then not scanned.
pub(crate) fn read_charged<R: Read + Seek>(
    zip: &mut ZipArchive<R>,
    i: usize,
    nest: &mut Nesting,
) -> Option<Vec<u8>> {
    let read = read_entry(zip, i).ok()?;
    let n = read.bytes.len() as u64;
    if read.partial.is_some() || n > nest.budget {
        nest.budget = nest.budget.saturating_sub(n);
        return None;
    }
    nest.budget -= n;
    Some(read.bytes)
}

/// What a nested archive's bytes open as.
pub(crate) enum Opened {
    /// A zip, ready to scan.
    Zip(Box<ZipArchive<Cursor<Vec<u8>>>>),
    /// No zip header: as a stream it holds no entries, so there is nothing to scan.
    Empty,
    /// It starts like a zip but does not open as one.
    Unreadable(String),
}

/// Opens bytes read by [`read_charged`] as an archive.
pub(crate) fn open_bytes(bytes: Vec<u8>) -> Opened {
    if !ZIP_MAGIC.iter().any(|m| bytes.starts_with(*m)) {
        return Opened::Empty;
    }
    match ZipArchive::new(Cursor::new(bytes)) {
        Ok(z) => Opened::Zip(Box::new(z)),
        Err(e) => Opened::Unreadable(e.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scan_targets() {
        let root = Path::new("/pack");
        assert!(is_scan_target(root, &root.join("config/x.JAR")));
        assert!(is_scan_target(root, &root.join("x.litemod")));
        assert!(is_scan_target(root, &root.join("Mods/x.zip")));
        assert!(is_scan_target(root, &root.join("mods/sub/x.ZIP")));
        assert!(!is_scan_target(root, &root.join("mods/b.txt")));
        assert!(!is_scan_target(root, &root.join("mods.zip")));
        assert!(!is_scan_target(root, &root.join("resourcepacks/r.zip")));
        assert!(is_archive_name("META-INF/jars/A.Litemod"));
        assert!(!is_archive_name("a.class"));
    }
}
