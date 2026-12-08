// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Steam's text KeyValues (Java `SteamLocator.TextVdf`): `"key" "value"` pairs and
//! `"key" { ... }` blocks, with `//` comments and backslash escapes in strings. Enough for
//! `loginusers.vdf`. Malformed input yields what was read up to the problem.

/// A parsed value: a string or a nested block.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TextValue {
    Str(String),
    Map(TextMap),
}

/// A block: keys to values, in order.
pub type TextMap = Vec<(String, TextValue)>;

/// Parses the text.
pub fn parse(text: &str) -> TextMap {
    let chars: Vec<char> = text.chars().collect();
    Parser {
        text: chars,
        pos: 0,
    }
    .block()
}

/// The value of `key` in a block, compared exactly (the first one wins).
pub fn get<'a>(map: &'a TextMap, key: &str) -> Option<&'a TextValue> {
    map.iter().find(|(k, _)| k == key).map(|(_, v)| v)
}

/// The string value of `key`, ignoring case; `""` when absent or a block.
pub fn string_ignore_case<'a>(map: &'a TextMap, key: &str) -> &'a str {
    map.iter()
        .find_map(|(k, v)| match v {
            TextValue::Str(s) if k.eq_ignore_ascii_case(key) => Some(s.as_str()),
            _ => None,
        })
        .unwrap_or("")
}

struct Parser {
    text: Vec<char>,
    pos: usize,
}

impl Parser {
    fn block(&mut self) -> TextMap {
        let mut map = TextMap::new();
        loop {
            self.skip();
            if self.pos >= self.text.len() || self.text[self.pos] == '}' {
                self.pos += 1;
                return map;
            }
            let Some(key) = self.token() else {
                return map;
            };
            self.skip();
            if self.pos < self.text.len() && self.text[self.pos] == '{' {
                self.pos += 1;
                let inner = self.block();
                map.push((key, TextValue::Map(inner)));
            } else {
                let Some(value) = self.token() else {
                    return map;
                };
                map.push((key, TextValue::Str(value)));
            }
        }
    }

    fn token(&mut self) -> Option<String> {
        self.skip();
        if self.pos >= self.text.len() {
            return None;
        }
        let mut out = String::new();
        if self.text[self.pos] == '"' {
            self.pos += 1;
            while self.pos < self.text.len() && self.text[self.pos] != '"' {
                let c = self.text[self.pos];
                self.pos += 1;
                if c == '\\' && self.pos < self.text.len() {
                    let next = self.text[self.pos];
                    self.pos += 1;
                    out.push(match next {
                        'n' => '\n',
                        't' => '\t',
                        other => other,
                    });
                } else {
                    out.push(c);
                }
            }
            self.pos += 1;
            return Some(out);
        }
        while self.pos < self.text.len()
            && !self.text[self.pos].is_whitespace()
            && !"{}\"".contains(self.text[self.pos])
        {
            out.push(self.text[self.pos]);
            self.pos += 1;
        }
        (!out.is_empty()).then_some(out)
    }

    fn skip(&mut self) {
        while self.pos < self.text.len() {
            let c = self.text[self.pos];
            if c.is_whitespace() {
                self.pos += 1;
            } else if c == '/' && self.text.get(self.pos + 1) == Some(&'/') {
                while self.pos < self.text.len() && self.text[self.pos] != '\n' {
                    self.pos += 1;
                }
            } else {
                return;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handles_unquoted_tokens_and_empty_input() {
        let parsed = parse("a b\n\"c\" { d \"e\" }");
        assert_eq!(get(&parsed, "a"), Some(&TextValue::Str("b".into())));
        assert_eq!(
            get(&parsed, "c"),
            Some(&TextValue::Map(vec![(
                "d".into(),
                TextValue::Str("e".into())
            )]))
        );
        assert!(parse("").is_empty());
    }

    #[test]
    fn a_lone_brace_ends_without_looping() {
        // An unquoted "{" as a key is not a token: parsing stops instead of spinning.
        assert!(parse("{").is_empty());
        assert_eq!(parse("\"users\" { \"broken").len(), 1);
    }
}
