// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Steam's binary KeyValues format, as used by `userdata/<account>/config/shortcuts.vdf`
//! (Java `BinaryVdf`).
//!
//! Each node is a type byte, a key ending in `0x00`, and a value: `0x00` a nested map (its
//! nodes, then `0x08`), `0x01` a string ending in `0x00`, `0x02` a little-endian signed 32-bit
//! integer. A map's `0x08` closes it; the file is one root node (normally the map `shortcuts`)
//! and a final `0x08`.
//!
//! A [`Node`] keeps its entries in order and finds keys ignoring (ASCII) case, because Steam
//! itself writes the same key with different casing (`appid` / `AppId`, `OpenVR` / `openvr`).
//! Keys and strings are kept as the raw bytes read, so entries this code doesn't know (and
//! strings that are not valid UTF-8) survive a read and write byte for byte: a newer Steam's
//! fields, and the user's other shortcuts, are never damaged.

const TYPE_MAP: u8 = 0x00;
const TYPE_STRING: u8 = 0x01;
const TYPE_INT: u8 = 0x02;
const TYPE_END: u8 = 0x08;

/// Why a `shortcuts.vdf` couldn't be read or written.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum VdfError {
    /// A type byte that isn't map, string, integer or end, at this byte.
    #[error("unknown VDF type {kind:#04x} at byte {at}")]
    UnknownType { kind: u8, at: usize },
    /// The data ends inside a node.
    #[error("the VDF data ends early at byte {at}")]
    Truncated { at: usize },
    /// Bytes after the root's closing `0x08`.
    #[error("unexpected data after the VDF root at byte {at}")]
    TrailingData { at: usize },
    /// A key or string to write contains a NUL character, which the format can't hold.
    #[error("a VDF string cannot contain a NUL character")]
    NulInString,
}

impl VdfError {
    /// The localized text, for error dialogs.
    pub fn localized(&self) -> String {
        match self {
            VdfError::UnknownType { at, .. }
            | VdfError::Truncated { at }
            | VdfError::TrailingData { at } => {
                mmcl_i18n::tf!("steam.error.damaged", at.to_string())
            }
            VdfError::NulInString => mmcl_i18n::t!("steam.error.nul").into_owned(),
        }
    }
}

/// One value: a map, a string or an integer.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Value {
    Map(Node),
    /// The string's bytes, without the terminating NUL (UTF-8 when Steam wrote it).
    Text(Vec<u8>),
    Int(i32),
}

impl Value {
    /// A string value from text.
    pub fn text(s: &str) -> Value {
        Value::Text(s.as_bytes().to_vec())
    }
}

/// A map entry: the key as read or written (casing kept), and its value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Entry {
    pub key: Vec<u8>,
    pub value: Value,
}

impl Entry {
    /// The key as text (lossy for keys that are not UTF-8).
    pub fn key_str(&self) -> String {
        String::from_utf8_lossy(&self.key).into_owned()
    }
}

/// A map: ordered entries, keys found ignoring ASCII case.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Node {
    entries: Vec<Entry>,
}

impl Node {
    /// An empty map.
    pub fn new() -> Node {
        Node::default()
    }

    /// The entries, in order.
    pub fn entries(&self) -> &[Entry] {
        &self.entries
    }

    /// The entries, for code that rearranges them (renumbering).
    pub fn entries_mut(&mut self) -> &mut Vec<Entry> {
        &mut self.entries
    }

    fn index_of(&self, key: &str) -> Option<usize> {
        let wanted = key.as_bytes();
        self.entries
            .iter()
            .position(|e| e.key.eq_ignore_ascii_case(wanted))
    }

    /// The value of a key, ignoring case.
    pub fn get(&self, key: &str) -> Option<&Value> {
        self.index_of(key).map(|i| &self.entries[i].value)
    }

    /// A string value as text (lossy for bytes that are not UTF-8), or `None` when absent or not
    /// a string.
    pub fn get_string(&self, key: &str) -> Option<String> {
        match self.get(key) {
            Some(Value::Text(bytes)) => Some(String::from_utf8_lossy(bytes).into_owned()),
            _ => None,
        }
    }

    /// An integer value; `fallback` when absent or not an integer.
    pub fn get_int(&self, key: &str, fallback: i32) -> i32 {
        match self.get(key) {
            Some(Value::Int(v)) => *v,
            _ => fallback,
        }
    }

    /// A nested map.
    pub fn get_node(&self, key: &str) -> Option<&Node> {
        match self.get(key) {
            Some(Value::Map(n)) => Some(n),
            _ => None,
        }
    }

    /// A nested map, mutable.
    pub fn get_node_mut(&mut self, key: &str) -> Option<&mut Node> {
        let i = self.index_of(key)?;
        match &mut self.entries[i].value {
            Value::Map(n) => Some(n),
            _ => None,
        }
    }

    /// Sets a key: replaces the value in place (keeping the existing key's casing and position)
    /// or appends a new entry.
    pub fn put(&mut self, key: &str, value: Value) -> &mut Node {
        match self.index_of(key) {
            Some(i) => self.entries[i].value = value,
            None => self.entries.push(Entry {
                key: key.as_bytes().to_vec(),
                value,
            }),
        }
        self
    }

    /// [`Node::put`] of a string.
    pub fn put_str(&mut self, key: &str, value: &str) -> &mut Node {
        self.put(key, Value::text(value))
    }

    /// [`Node::put`] of an integer.
    pub fn put_int(&mut self, key: &str, value: i32) -> &mut Node {
        self.put(key, Value::Int(value))
    }

    /// Builder form of [`Node::put`].
    pub fn with(mut self, key: &str, value: Value) -> Node {
        self.put(key, value);
        self
    }

    /// Builder form of [`Node::put_str`].
    pub fn with_str(self, key: &str, value: &str) -> Node {
        self.with(key, Value::text(value))
    }

    /// Builder form of [`Node::put_int`].
    pub fn with_int(self, key: &str, value: i32) -> Node {
        self.with(key, Value::Int(value))
    }

    /// Removes a key, ignoring case. `true` when it was there.
    pub fn remove(&mut self, key: &str) -> bool {
        match self.index_of(key) {
            Some(i) => {
                self.entries.remove(i);
                true
            }
            None => false,
        }
    }
}

/// Reads a file's root node: it holds the file's single top-level entry (normally `shortcuts`).
pub fn read(data: &[u8]) -> Result<Node, VdfError> {
    let mut reader = Reader { data, pos: 0 };
    let root = reader.read_map()?;
    if reader.pos != data.len() {
        return Err(VdfError::TrailingData { at: reader.pos });
    }
    Ok(root)
}

/// Writes a root node, as [`read`] returns it, to the file's bytes.
pub fn write(root: &Node) -> Result<Vec<u8>, VdfError> {
    let mut out = Vec::new();
    write_entries(&mut out, root)?;
    out.push(TYPE_END);
    Ok(out)
}

fn write_entries(out: &mut Vec<u8>, node: &Node) -> Result<(), VdfError> {
    for entry in &node.entries {
        match &entry.value {
            Value::Map(child) => {
                out.push(TYPE_MAP);
                write_cstring(out, &entry.key)?;
                write_entries(out, child)?;
                out.push(TYPE_END);
            }
            Value::Text(text) => {
                out.push(TYPE_STRING);
                write_cstring(out, &entry.key)?;
                write_cstring(out, text)?;
            }
            Value::Int(v) => {
                out.push(TYPE_INT);
                write_cstring(out, &entry.key)?;
                out.extend_from_slice(&v.to_le_bytes());
            }
        }
    }
    Ok(())
}

fn write_cstring(out: &mut Vec<u8>, bytes: &[u8]) -> Result<(), VdfError> {
    if bytes.contains(&0) {
        return Err(VdfError::NulInString);
    }
    out.extend_from_slice(bytes);
    out.push(0);
    Ok(())
}

/// A cursor over the bytes; every read checks bounds.
struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
}

impl Reader<'_> {
    /// Reads entries up to and including the closing `0x08`.
    fn read_map(&mut self) -> Result<Node, VdfError> {
        let mut node = Node::new();
        loop {
            let kind = self.next()?;
            if kind == TYPE_END {
                return Ok(node);
            }
            let at = self.pos - 1;
            let key = self.read_cstring()?;
            let value = match kind {
                TYPE_MAP => Value::Map(self.read_map()?),
                TYPE_STRING => Value::Text(self.read_cstring()?),
                TYPE_INT => Value::Int(self.read_int()?),
                _ => return Err(VdfError::UnknownType { kind, at }),
            };
            node.entries.push(Entry { key, value });
        }
    }

    fn next(&mut self) -> Result<u8, VdfError> {
        let b = *self
            .data
            .get(self.pos)
            .ok_or(VdfError::Truncated { at: self.pos })?;
        self.pos += 1;
        Ok(b)
    }

    fn read_cstring(&mut self) -> Result<Vec<u8>, VdfError> {
        let rest = &self.data[self.pos..];
        let len = rest
            .iter()
            .position(|b| *b == 0)
            .ok_or(VdfError::Truncated {
                at: self.data.len(),
            })?;
        let bytes = rest[..len].to_vec();
        self.pos += len + 1;
        Ok(bytes)
    }

    fn read_int(&mut self) -> Result<i32, VdfError> {
        let bytes: [u8; 4] = self
            .data
            .get(self.pos..self.pos + 4)
            .and_then(|s| s.try_into().ok())
            .ok_or(VdfError::Truncated { at: self.pos })?;
        self.pos += 4;
        Ok(i32::from_le_bytes(bytes))
    }
}

#[cfg(test)]
mod tests {
    //! Java `BinaryVdfTest`.
    use super::*;

    /// Builds bytes the way Steam lays out shortcuts.vdf, independently of the writer.
    #[derive(Default)]
    struct Bytes(Vec<u8>);

    impl Bytes {
        fn map(mut self, key: &str) -> Self {
            self.0.push(0x00);
            self.cstring(key)
        }
        fn string(mut self, key: &str, value: &str) -> Self {
            self.0.push(0x01);
            self.cstring(key).cstring(value)
        }
        fn integer(mut self, key: &str, value: i32) -> Self {
            self.0.push(0x02);
            let mut s = self.cstring(key);
            s.0.extend_from_slice(&value.to_le_bytes());
            s
        }
        fn end(mut self) -> Self {
            self.0.push(0x08);
            self
        }
        fn cstring(mut self, text: &str) -> Self {
            self.0.extend_from_slice(text.as_bytes());
            self.0.push(0);
            self
        }
    }

    /// One shortcut as a current Steam client writes it (field order and casing included).
    fn steam_file() -> Vec<u8> {
        Bytes::default()
            .map("shortcuts")
            .map("0")
            .integer("appid", -1_234_567_890)
            .string("AppName", "Some Game")
            .string("Exe", "\"/home/player/Games/some-game\"")
            .string("StartDir", "\"/home/player/Games/\"")
            .string("icon", "")
            .string("ShortcutPath", "")
            .string("LaunchOptions", "")
            .integer("IsHidden", 0)
            .integer("AllowDesktopConfig", 1)
            .integer("AllowOverlay", 1)
            .integer("openvr", 0)
            .integer("Devkit", 0)
            .string("DevkitGameID", "")
            .integer("DevkitOverrideAppID", 0)
            .integer("LastPlayTime", 1_700_000_000)
            .string("FlatpakAppID", "")
            .string("sortas", "")
            .map("tags")
            .string("0", "Favorite")
            .end()
            .end()
            .end()
            .end()
            .0
    }

    fn shortcut(root: &Node) -> &Node {
        root.get_node("shortcuts").unwrap().get_node("0").unwrap()
    }

    #[test]
    fn reads_a_shortcut_as_steam_writes_it() {
        let root = read(&steam_file()).unwrap();
        let s = shortcut(&root);
        assert_eq!(
            s.get_int("AppId", 0),
            -1_234_567_890,
            "keys match ignoring case"
        );
        assert_eq!(s.get_string("appname").as_deref(), Some("Some Game"));
        assert_eq!(
            s.get_string("Exe").as_deref(),
            Some("\"/home/player/Games/some-game\"")
        );
        assert_eq!(s.get_int("OpenVR", -1), 0);
        assert_eq!(
            s.get_node("tags").unwrap().get_string("0").as_deref(),
            Some("Favorite")
        );
        assert_eq!(s.get_string("missing"), None);
        assert_eq!(s.get_int("AppName", 7), 7, "wrong type falls back");
    }

    #[test]
    fn writes_back_the_exact_bytes_it_read() {
        let original = steam_file();
        assert_eq!(write(&read(&original).unwrap()).unwrap(), original);
    }

    #[test]
    fn strings_that_are_not_utf8_survive_unchanged() {
        let mut original = Bytes::default().map("shortcuts").map("0").0;
        original.push(0x01);
        original.extend_from_slice(b"AppName\0caf\xe9\0");
        let original = Bytes(original).end().end().end().0;
        assert_eq!(write(&read(&original).unwrap()).unwrap(), original);
    }

    #[test]
    fn put_replaces_in_place_keeping_casing_and_order() {
        let mut root = read(&steam_file()).unwrap();
        let s = root
            .get_node_mut("shortcuts")
            .unwrap()
            .get_node_mut("0")
            .unwrap();
        s.put_int("OPENVR", 1).put_str("NewField", "x");
        assert_eq!(s.entries()[10].key_str(), "openvr");
        assert_eq!(s.get_int("openvr", 0), 1);
        assert_eq!(s.entries().last().unwrap().key_str(), "NewField");
        assert!(s.remove("newfield"));
        assert!(!s.remove("newfield"));
    }

    #[test]
    fn an_empty_shortcuts_file_round_trips() {
        let empty = Bytes::default().map("shortcuts").end().end().0;
        let root = read(&empty).unwrap();
        assert!(root.get_node("shortcuts").unwrap().entries().is_empty());
        assert_eq!(write(&root).unwrap(), empty);
    }

    #[test]
    fn text_is_utf8() {
        let root = Node::new().with(
            "shortcuts",
            Value::Map(
                Node::new().with("0", Value::Map(Node::new().with_str("AppName", "Mïca ✓"))),
            ),
        );
        let back = read(&write(&root).unwrap()).unwrap();
        assert_eq!(
            shortcut(&back).get_string("AppName").as_deref(),
            Some("Mïca ✓")
        );
    }

    #[test]
    fn rejects_damaged_data() {
        let good = steam_file();
        let truncated = &good[..good.len() - 3];
        let mut trailing = good.clone();
        trailing.push(0);
        let mut unknown = Bytes::default().map("shortcuts").0;
        unknown.extend_from_slice(&[0x07, 0x00]);
        assert!(matches!(read(truncated), Err(VdfError::Truncated { .. })));
        assert!(matches!(
            read(&trailing),
            Err(VdfError::TrailingData { .. })
        ));
        assert!(matches!(
            read(&unknown),
            Err(VdfError::UnknownType { kind: 0x07, .. })
        ));
        assert!(read(&[]).is_err());
    }

    #[test]
    fn refuses_to_write_a_nul_inside_a_string() {
        let root = Node::new().with_str("shortcuts", "a\0b");
        assert_eq!(write(&root), Err(VdfError::NulInString));
    }
}
