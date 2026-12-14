// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! A pack's saved servers and the auto-join switch of its default server (Java
//! `ServerFavoritesStore`, driven from `ModpackContentBrowser.buildServersSection`). Everything
//! is stored in the pack's `server-favorites.json` in the shape both launchers read.

use mmcl_manifest::ServerFavorite;
use mmcl_modpack::sidecar::servers;

use super::Engine;
use crate::error::EngineResult;
use crate::model::{PackId, ServerView};

/// Parses a server the player typed (Java `ServerFavorite.parse`): `address` is `host` or
/// `host:port`. `None` when the address is blank, its host is blank or its port is not a
/// number in 1..=65535. A blank `name` becomes the host.
pub fn parse_server(name: &str, address: &str) -> Option<ServerView> {
    ServerFavorite::parse(Some(name), Some(address)).map(|f| to_view(&f))
}

pub(crate) fn to_view(f: &ServerFavorite) -> ServerView {
    ServerView {
        name: f.name.clone(),
        host: f.host.clone(),
        port: Some(i32::from(f.port)),
    }
}

fn to_favorite(s: &ServerView) -> ServerFavorite {
    let port = s
        .port
        .filter(|p| (1..=65535).contains(p))
        .map_or(ServerFavorite::DEFAULT_PORT, |p| p as u16);
    ServerFavorite::new(s.name.clone(), s.host.clone(), port)
}

impl Engine {
    /// Adds `server` to the end of the pack's saved servers and returns the new list. Reads and
    /// writes a small file: call it off the UI thread.
    pub fn add_server_favorite(
        &self,
        id: &PackId,
        server: &ServerView,
    ) -> EngineResult<Vec<ServerView>> {
        let pack = self.require_installed(id)?;
        let root = pack.pack_root();
        let mut list = servers::load(&root, &pack.name());
        list.push(to_favorite(server));
        servers::save(&root, &list)?;
        Ok(list.iter().map(to_view).collect())
    }

    /// Removes the first saved server equal to `server` (same name, host and port) and returns
    /// the new list; a server that is no longer saved changes nothing. Call it off the UI
    /// thread.
    pub fn remove_server_favorite(
        &self,
        id: &PackId,
        server: &ServerView,
    ) -> EngineResult<Vec<ServerView>> {
        let pack = self.require_installed(id)?;
        let root = pack.pack_root();
        let mut list = servers::load(&root, &pack.name());
        let target = to_favorite(server);
        if let Some(at) = list.iter().position(|f| *f == target) {
            list.remove(at);
            servers::save(&root, &list)?;
        }
        Ok(list.iter().map(to_view).collect())
    }

    /// Whether launching the pack joins the manifest's default server (the "Auto-join" box).
    /// Off is stored as `disableDefaultServer` next to the saved servers. Call it off the UI
    /// thread.
    pub fn set_default_server_auto_join(&self, id: &PackId, auto_join: bool) -> EngineResult<()> {
        let pack = self.require_installed(id)?;
        servers::set_default_server_disabled(&pack.pack_root(), !auto_join)?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn typed_servers_parse_like_java() {
        let s = parse_server("  ", "play.example.com:25570").unwrap();
        assert_eq!(s.name, "play.example.com");
        assert_eq!(s.host, "play.example.com");
        assert_eq!(s.port, Some(25570));
        assert_eq!(
            parse_server("Alto", "alto.example").unwrap().port,
            Some(25565)
        );
        assert!(parse_server("x", "").is_none());
        assert!(parse_server("x", "host:abc").is_none());
        assert!(parse_server("x", "host:70000").is_none());
        assert!(parse_server("x", ":25565").is_none());
    }

    #[test]
    fn views_round_trip_to_favourites() {
        let v = parse_server("Alto", "alto.example:8585").unwrap();
        assert_eq!(to_view(&to_favorite(&v)), v);
        let odd = ServerView {
            name: "n".into(),
            host: "h".into(),
            port: Some(0),
        };
        assert_eq!(to_favorite(&odd).port, ServerFavorite::DEFAULT_PORT);
    }
}
