// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! End-to-end engine tests over a temporary data folder, with no network: authored packs,
//! manifest edits, backups, refusals, server-mode guard, settings helpers and reset.

use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use futures::future::BoxFuture;
use mmcl_core::{DataPaths, GameMode};
use mmcl_engine::{
    Engine, EngineError, EngineEvent, EngineOptions, LaunchOptions, OfflineHttp, PackId, Setting,
};

struct Harness {
    _rt: tokio::runtime::Runtime,
    engine: Engine,
    _dir: tempfile::TempDir,
}

/// Offline for everything except a capped download, which writes [`JAR_BYTES`]: enough for
/// `add_mod` to hash a "jar" without touching the network.
struct JarHttp;

const JAR_BYTES: &[u8] = b"pretend jar";

impl mmcl_engine::PackHttp for JarHttp {
    fn is_offline(&self) -> bool {
        OfflineHttp.is_offline()
    }
    fn refresh_network_availability(&self) -> BoxFuture<'_, bool> {
        OfflineHttp.refresh_network_availability()
    }
    fn get_conditional<'a>(
        &'a self,
        url: &'a str,
        max_bytes: u64,
        etag: Option<&'a str>,
        last_modified: Option<&'a str>,
    ) -> BoxFuture<'a, Result<mmcl_net::BoundedFetchResult, mmcl_net::DownloadError>> {
        OfflineHttp.get_conditional(url, max_bytes, etag, last_modified)
    }
    fn get_bounded<'a>(
        &'a self,
        url: &'a str,
        max_bytes: u64,
    ) -> BoxFuture<'a, Result<String, mmcl_net::DownloadError>> {
        OfflineHttp.get_bounded(url, max_bytes)
    }
    fn get_string<'a>(
        &'a self,
        url: &'a str,
    ) -> BoxFuture<'a, Result<String, mmcl_net::DownloadError>> {
        OfflineHttp.get_string(url)
    }
    fn download<'a>(
        &'a self,
        url: &'a str,
        dest: &'a Path,
        tracker: Option<Arc<mmcl_net::DownloadTracker>>,
    ) -> BoxFuture<'a, Result<(), mmcl_net::DownloadError>> {
        OfflineHttp.download(url, dest, tracker)
    }
    fn download_bounded<'a>(
        &'a self,
        _url: &'a str,
        dest: &'a Path,
        _max_bytes: u64,
    ) -> BoxFuture<'a, Result<(), mmcl_net::DownloadError>> {
        Box::pin(async move {
            std::fs::write(dest, JAR_BYTES).expect("write the fake jar");
            Ok(())
        })
    }
}

fn harness(mode: GameMode) -> Harness {
    harness_with(mode, None)
}

fn harness_with(mode: GameMode, http: Option<Arc<dyn mmcl_engine::PackHttp>>) -> Harness {
    let dir = tempfile::tempdir().unwrap();
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .unwrap();
    // Network-free: OfflineHttp answers every request (and the connectivity probe) at once.
    let mut o = EngineOptions::offline_for_tests(
        DataPaths::at_root(dir.path().join("data"), mode),
        rt.handle().clone(),
    );
    if http.is_some() {
        o.http = http;
    }
    let engine = Engine::new(o).unwrap();
    Harness {
        _rt: rt,
        engine,
        _dir: dir,
    }
}

impl Harness {
    fn run<T: Send + 'static>(
        &self,
        f: impl FnOnce(Engine) -> futures::future::BoxFuture<'static, T>,
    ) -> T {
        let fut = f(self.engine.clone());
        futures::executor::block_on(self.engine.spawn(fut)).unwrap()
    }
}

fn create(h: &Harness, name: &str) -> PackId {
    let n = name.to_string();
    h.run(move |e| Box::pin(async move { e.create_pack(&n, Some("fabric"), None).await }))
        .unwrap()
}

#[test]
fn an_authored_pack_can_be_created_edited_and_forked() {
    let h = harness_with(GameMode::Client, Some(Arc::new(JarHttp)));
    let id = create(&h, "Test Pack");
    let e = &h.engine;
    let summary = e.pack(&id).expect("installed");
    assert_eq!(summary.name, "Test Pack");
    assert!(e.is_authored_pack(&id));
    let authored = e.paths().mcp_manifests_dir().join("created-testpack.json");
    assert!(authored.is_file());

    // Folders squatting on the temp names an earlier build used for the download do not get
    // in the way: each download gets its own fresh folder.
    let squatted: Vec<_> = (0..4)
        .map(|n| std::env::temp_dir().join(format!("mmcl-mcp-mod-{}-{n}.jar", std::process::id())))
        .collect();
    for s in &squatted {
        let _ = std::fs::create_dir_all(s);
    }

    // Add a mod. A leading mods/ is dropped (issue 101: it would land in mods/mods/), and the
    // jar's hashes are recorded so the sync can verify it.
    let id2 = id.clone();
    let added = h
        .run(move |e| {
            Box::pin(async move {
                e.add_mod(
                    &id2,
                    "JEI",
                    "https://example.com/jei.jar",
                    "mods/jei.jar",
                    None,
                    None,
                )
                .await
            })
        })
        .unwrap();
    let jar_sha256 = mmcl_util::hash::sha256_hex(JAR_BYTES);
    assert_eq!(added.sha256, jar_sha256);
    assert!(
        added
            .install_path
            .ends_with(Path::new("mods").join("jei.jar")),
        "{added:?}"
    );
    let on_disk = std::fs::read_to_string(&authored).unwrap();
    assert!(on_disk.contains("\"jei.jar\""), "{on_disk}");
    assert!(!on_disk.contains("mods/jei.jar"), "{on_disk}");
    assert!(on_disk.contains(&jar_sha256), "{on_disk}");
    for s in &squatted {
        let _ = std::fs::remove_dir(s);
    }

    // A second one naming the same file, in either form, is refused without writing.
    let id2 = id.clone();
    let dup = h.run(move |e| {
        Box::pin(async move {
            e.add_mod(
                &id2,
                "JEI 2",
                "https://example.com/jei2.jar",
                "JEI.JAR",
                None,
                None,
            )
            .await
        })
    });
    assert!(
        matches!(&dup, Err(EngineError::ModPathTaken { local_path, .. }) if local_path == "JEI.JAR"),
        "{dup:?}"
    );
    for refused in ["../x.jar", "mods/mods/x.jar", "sub/x.jar"] {
        let id2 = id.clone();
        let r = h.run(move |e| {
            Box::pin(async move {
                e.add_mod(&id2, "x", "https://example.com/x.jar", refused, None, None)
                    .await
            })
        });
        assert!(r.is_err(), "{refused}: {r:?}");
    }

    // An expected hash that the jar does not have refuses the add.
    let id2 = id.clone();
    let wrong = "0".repeat(64);
    let mismatch = h.run(move |e| {
        Box::pin(async move {
            e.add_mod(
                &id2,
                "y",
                "https://example.com/y.jar",
                "y.jar",
                None,
                Some(&wrong),
            )
            .await
        })
    });
    assert!(
        matches!(&mismatch, Err(EngineError::Other(why)) if why.contains("SHA-256")),
        "{mismatch:?}"
    );
    assert!(
        !std::fs::read_to_string(&authored)
            .unwrap()
            .contains("y.jar")
    );

    // Remove it by name; removing again finds nothing.
    let id2 = id.clone();
    h.run(move |e| Box::pin(async move { e.remove_mod(&id2, "jei").await }))
        .unwrap();
    assert!(
        !std::fs::read_to_string(&authored)
            .unwrap()
            .contains("jei.jar")
    );
    let id2 = id.clone();
    assert!(matches!(
        h.run(move |e| Box::pin(async move { e.remove_mod(&id2, "jei").await })),
        Err(EngineError::ModNotFound { identifier, .. }) if identifier == "jei"
    ));

    // Fork: a second authored pack with the minor version bumped.
    let id2 = id.clone();
    let fork = h
        .run(move |e| Box::pin(async move { e.fork_pack(&id2, "Test Pack Copy").await }))
        .unwrap();
    assert_ne!(fork, id);
    assert!(e.is_authored_pack(&fork));
    assert_eq!(e.installed_packs().len(), 2);

    // A name whose file key is taken by an installed pack is refused.
    let clash = h.run(|e| Box::pin(async move { e.create_pack("test-pack", None, None).await }));
    assert!(clash.is_err());
    // Unknown loaders and blank names are refused.
    assert!(
        h.run(|e| Box::pin(async move { e.create_pack("Other", Some("quilt"), None).await }))
            .is_err()
    );
    assert!(
        h.run(|e| Box::pin(async move { e.create_pack("  ", None, None).await }))
            .is_err()
    );
    // Cleanroom is a valid loader; its installer goes in packForgeURL as well.
    let url = "https://github.com/CleanroomMC/Cleanroom/releases/download/0.7.14-alpha/cleanroom-0.7.14-alpha-installer.jar";
    let cr = h
        .run(move |e| {
            Box::pin(async move {
                e.create_pack("Cleanroom Pack", Some("Cleanroom"), Some(url))
                    .await
            })
        })
        .unwrap();
    let doc: serde_json::Value = serde_json::from_slice(
        &std::fs::read(
            e.paths()
                .mcp_manifests_dir()
                .join("created-cleanroompack.json"),
        )
        .unwrap(),
    )
    .unwrap();
    assert_eq!(doc["packModLoader"], "cleanroom");
    assert_eq!(doc["packForgeURL"], url);
    assert_eq!(doc["packModLoaderURL"], url);
    assert!(e.is_authored_pack(&cr));
}

#[test]
fn an_edited_manifest_saves_back_to_its_file() {
    let h = harness(GameMode::Client);
    let id = create(&h, "Saver");
    let file = h
        .engine
        .paths()
        .mcp_manifests_dir()
        .join("created-saver.json");
    let mut doc: serde_json::Value =
        serde_json::from_str(&std::fs::read_to_string(&file).unwrap()).unwrap();
    doc["packVersion"] = serde_json::Value::from("2.0.0");
    let json = doc.to_string();
    let id2 = id.clone();
    h.run(move |e| Box::pin(async move { e.save_manifest(&id2, &json).await }))
        .unwrap();
    assert!(std::fs::read_to_string(&file).unwrap().contains("2.0.0"));
    let id2 = id.clone();
    assert!(
        h.run(move |e| Box::pin(async move { e.save_manifest(&id2, "not json").await }))
            .is_err()
    );
}

#[test]
fn launching_without_an_account_is_refused() {
    let h = harness(GameMode::Client);
    let id = create(&h, "No Account");
    let id2 = id.clone();
    let err = h
        .run(move |e| Box::pin(async move { e.launch(&id2, LaunchOptions::default()).await }))
        .unwrap_err();
    assert!(
        matches!(err, EngineError::Account(mmcl_auth::Problem::NoAccount)),
        "{err:?}"
    );
    assert!(h.engine.sessions().is_empty());
    assert!(h.engine.why_launch_blocked(&id, None).is_some());
}

#[test]
fn run_server_needs_server_mode() {
    let h = harness(GameMode::Client);
    let id = create(&h, "Not A Server");
    let err = h
        .run(move |e| Box::pin(async move { e.run_server(&id).await }))
        .unwrap_err();
    assert!(matches!(err, EngineError::Other(_)));
    let err = h
        .run(|e| Box::pin(async move { e.run_server(&PackId::new("nope")).await }))
        .unwrap_err();
    assert!(matches!(
        err,
        EngineError::Other(_) | EngineError::PackNotInstalled(_)
    ));
}

#[test]
fn a_backup_can_be_taken_and_restored() {
    let h = harness(GameMode::Client);
    let id = create(&h, "Backed Up");
    let root = h
        .engine
        .pack_folder(&id, mmcl_engine::PackFolder::Root)
        .unwrap();
    std::fs::create_dir_all(root.join("config")).unwrap();
    std::fs::write(root.join("config/a.cfg"), "original").unwrap();
    let id2 = id.clone();
    let zip = h
        .run(move |e| Box::pin(async move { e.backup_now(&id2).await }))
        .unwrap()
        .expect("a backup");
    std::fs::write(root.join("config/a.cfg"), "changed").unwrap();
    let id2 = id.clone();
    let listed = h
        .run(move |e| Box::pin(async move { e.backups(&id2).await }))
        .unwrap();
    assert_eq!(listed.len(), 1);
    let id2 = id.clone();
    let z = zip.clone();
    h.run(move |e| Box::pin(async move { e.restore_backup(&id2, &z).await }))
        .unwrap();
    assert_eq!(
        std::fs::read_to_string(root.join("config/a.cfg")).unwrap(),
        "original"
    );
    // A zip outside the pack's backups folder is refused.
    let outside = root.join("elsewhere.zip");
    std::fs::copy(&zip, &outside).unwrap();
    let id2 = id.clone();
    assert!(
        h.run(move |e| Box::pin(async move { e.restore_backup(&id2, &outside).await }))
            .is_err()
    );
}

#[test]
fn verifying_and_updating_unknown_packs_report_not_installed() {
    let h = harness(GameMode::Client);
    let bad = PackId::new("https://example.invalid/none.json");
    let b = bad.clone();
    assert!(matches!(
        h.run(move |e| Box::pin(async move { e.verify_pack(&b).await })),
        Err(EngineError::PackNotInstalled(_))
    ));
    let b = bad.clone();
    assert!(matches!(
        h.run(move |e| Box::pin(async move { e.update_pack(&b).await })),
        Err(EngineError::PackNotInstalled(_))
    ));
    // Nothing installed: verify-all is a no-op that says so.
    let mut rx = h.engine.subscribe();
    h.run(|e| Box::pin(async move { e.verify_all_packs().await }))
        .unwrap();
    let mut saw_info = false;
    while let Ok(ev) = rx.try_recv() {
        if matches!(ev, EngineEvent::Notification(_)) {
            saw_info = true;
        }
    }
    assert!(saw_info);
}

#[test]
fn settings_helpers_work_offline() {
    let h = harness(GameMode::Client);
    let args = h.engine.hardware_tuned_jvm_args(6.0).unwrap();
    assert!(args.contains("-XX:+UseG1GC"));
    assert!(h.engine.hardware_tuned_jvm_args(0.0).is_err());
    assert!(!h.engine.hardware_tuning_summary(6.0).is_empty());
    let mem = h
        .run(|e| Box::pin(async move { e.system_memory().await }))
        .unwrap();
    assert!(mem.total_gb > 0.0);
    assert!(mem.used_gb <= mem.total_gb);
    h.engine.set(Setting::UiScalePercent(125)).unwrap();
    assert_eq!(h.engine.settings().ui_scale_percent, 125);
}

#[test]
fn a_clean_folder_scans_clean() {
    let h = harness(GameMode::Client);
    let folder = tempfile::tempdir().unwrap();
    std::fs::write(folder.path().join("readme.txt"), "hello").unwrap();
    let p = folder.path().to_path_buf();
    let summary = h
        .run(move |e| Box::pin(async move { e.scan_folder(&p).await }))
        .unwrap();
    assert_eq!(summary.stage1, 0);
    assert_eq!(summary.high, 0);
    assert!(!summary.cancelled);
}

#[test]
fn curseforge_urls_are_not_imported_directly() {
    let h = harness(GameMode::Client);
    let err = h
        .run(|e| {
            Box::pin(async move {
                e.import(mmcl_engine::ImportRequest::Url(
                    "https://www.curseforge.com/minecraft/modpacks/some-pack".into(),
                ))
                .await
            })
        })
        .unwrap_err();
    assert!(matches!(err, EngineError::Other(_)));
}

#[test]
fn reset_deletes_the_data_folder_and_asks_for_a_restart() {
    let h = harness(GameMode::Client);
    let _ = create(&h, "Doomed");
    let root = h.engine.paths().root().to_path_buf();
    assert!(root.is_dir());
    let mut rx = h.engine.subscribe();
    h.run(|e| Box::pin(async move { e.reset_launcher().await }))
        .unwrap();
    assert!(!root.exists());
    assert!(h.engine.is_shut_down());
    let mut restart = false;
    let deadline = std::time::Instant::now() + Duration::from_secs(2);
    while std::time::Instant::now() < deadline {
        match rx.try_recv() {
            Ok(EngineEvent::RestartRequested) => {
                restart = true;
                break;
            }
            Ok(_) => {}
            Err(_) => break,
        }
    }
    assert!(restart);
    let parent = root.parent().unwrap();
    let leftovers: Vec<_> = std::fs::read_dir(parent)
        .unwrap()
        .flatten()
        .filter(|e| e.file_name().to_string_lossy().contains(".reset-"))
        .collect();
    assert!(leftovers.is_empty());
    let _ = Path::new("");
}

/// Seeds the manifest cache with `body` for `url`, so an offline engine can load it.
fn seed_cache(h: &Harness, url: &str, body: &str) {
    let dir = h.engine.paths().manifest_cache_dir();
    std::fs::create_dir_all(&dir).unwrap();
    let name = format!("{}.json", mmcl_util::hash::sha256_hex(url.as_bytes()));
    std::fs::write(dir.join(name), body).unwrap();
}

const SITE_URL: &str = "https://packs.example/site/manifest.json";
const SITE_MANIFEST: &str = r#"{"packName":"Site Pack","packVersion":"1.0","packURL":"https://site.example/pack","packCustomDiscordRpc":true,"packModLoader":"fabric","packMods":[]}"#;

#[test]
fn summaries_carry_the_website_and_the_discord_flag() {
    let h = harness(GameMode::Client);
    seed_cache(&h, SITE_URL, SITE_MANIFEST);
    let id = h
        .run(|e| Box::pin(async move { e.install_pack_by_url(SITE_URL).await }))
        .unwrap();
    let s = h.engine.pack(&id).expect("installed");
    assert_eq!(s.website.as_deref(), Some("https://site.example/pack"));
    assert!(s.custom_discord_rpc);
    // No image was cached offline, so there is no logo file and no image to cycle.
    assert_eq!(s.logo_path, None);
    let images = h.engine.pack_images(&id);
    assert!(images.logos.is_empty() && !images.cached);
    let id2 = id.clone();
    let cached = h
        .run(move |e| Box::pin(async move { e.cache_pack_images(&id2).await }))
        .unwrap();
    assert!(!cached.cached);
    assert!(
        h.engine
            .pack_images(&PackId::new("https://nope.example/x.json"))
            .logos
            .is_empty()
    );
}

#[test]
fn manifest_text_reads_installed_and_cached_remote_manifests_only() {
    let h = harness(GameMode::Client);
    // A remote manifest that is only in the cache (an available pack's fetch leaves this).
    seed_cache(&h, SITE_URL, SITE_MANIFEST);
    assert_eq!(
        h.engine
            .pack_manifest_text(&PackId::new(SITE_URL))
            .as_deref(),
        Some(SITE_MANIFEST)
    );
    let async_text =
        h.run(|e| Box::pin(async move { e.manifest_text(&PackId::new(SITE_URL)).await }));
    assert_eq!(async_text.as_deref(), Some(SITE_MANIFEST));
    // A raw local file id is never read (MCP passes ids through).
    let secret = h.engine.paths().root().join("secret.json");
    std::fs::create_dir_all(secret.parent().unwrap()).unwrap();
    std::fs::write(&secret, "{}").unwrap();
    let file_id = PackId::new(mmcl_modpack::fetch::path_to_file_url(&secret));
    assert_eq!(h.engine.pack_manifest_text(&file_id), None);
    assert_eq!(
        h.engine.pack_manifest_text(&PackId::vanilla("1.20.1")),
        None
    );
    // An installed authored pack reads its own file.
    let id = create(&h, "Texty");
    assert!(h.engine.pack_manifest_text(&id).unwrap().contains("Texty"));
}

#[test]
fn vanilla_versions_are_packs() {
    let h = harness(GameMode::Client);
    let id = h
        .run(|e| Box::pin(async move { e.install_vanilla("1.20.1").await }))
        .unwrap();
    assert_eq!(id, PackId::vanilla("1.20.1"));
    let all = h.engine.installed_packs();
    let v = all.iter().find(|p| p.id == id).expect("vanilla listed");
    assert!(v.is_vanilla && v.installed);
    assert_eq!(v.minecraft_version.as_deref(), Some("1.20.1"));
    assert!(h.engine.installed_modpacks().iter().all(|p| !p.is_vanilla));
    assert!(h.engine.pack(&id).is_some());
    let id2 = id.clone();
    let details = h
        .run(move |e| Box::pin(async move { e.pack_details(&id2).await }))
        .unwrap();
    assert!(details.summary.is_vanilla);
    // Launching now reaches the account check instead of "not installed".
    let id2 = id.clone();
    let err = h
        .run(move |e| Box::pin(async move { e.launch(&id2, LaunchOptions::default()).await }))
        .unwrap_err();
    assert!(
        matches!(err, EngineError::Account(mmcl_auth::Problem::NoAccount)),
        "{err:?}"
    );
    // The official export status of a vanilla pack needs no loader.
    let id2 = id.clone();
    let status = h
        .run(move |e| Box::pin(async move { e.official_export_status(&id2).await }))
        .unwrap();
    assert!(status.vanilla && status.loader_installed);
    assert_eq!(status.version_id, "1.20.1");
    // Uninstall removes it from the library and the config, and deletes its folder.
    let root = h
        .engine
        .pack_folder(&id, mmcl_engine::PackFolder::Root)
        .unwrap();
    std::fs::create_dir_all(root.join("saves")).unwrap();
    let id2 = id.clone();
    h.run(move |e| Box::pin(async move { e.uninstall_pack(&id2, true).await }))
        .unwrap();
    assert!(h.engine.pack(&id).is_none());
    assert!(!root.exists());
    assert!(h.engine.config().installed_vanilla_versions().is_empty());
}

#[test]
fn a_loader_version_installs_as_an_empty_pack() {
    let h = harness(GameMode::Client);
    let v = mmcl_engine::LoaderVersionView {
        loader_type: "fabric".into(),
        minecraft_version: "1.21.5".into(),
        loader_version: "0.16.10".into(),
        display_name: "Fabric 1.21.5 (0.16.10)".into(),
        installed: false,
    };
    let v2 = v.clone();
    let id = h
        .run(move |e| Box::pin(async move { e.install_loader_version(&v2).await }))
        .unwrap();
    let s = h.engine.pack(&id).expect("installed");
    assert_eq!(s.name, "Fabric 1.21.5 (0.16.10)");
    assert_eq!(s.mod_loader.as_deref(), Some("fabric"));
    assert!(
        h.engine
            .paths()
            .imported_manifests_dir()
            .join("loader-fabric-1.21.5-0.16.10.json")
            .is_file()
    );
    let mut bad = v;
    bad.loader_type = "quilt".into();
    assert!(
        h.run(move |e| Box::pin(async move { e.install_loader_version(&bad).await }))
            .is_err()
    );
}

#[test]
fn a_modrinth_preview_needs_a_modrinth_url_and_finds_nothing_offline() {
    let h = harness(GameMode::Client);
    assert!(
        h.run(|e| Box::pin(async move { e.preview_modrinth("https://example.com/x").await }))
            .is_err()
    );
    let found = h
        .run(|e| {
            Box::pin(async move {
                e.preview_modrinth("https://modrinth.com/modpack/fabulously-optimized")
                    .await
            })
        })
        .unwrap();
    assert_eq!(found, None);
    let no_file = mmcl_engine::ModrinthProjectView {
        slug: "x".into(),
        ..Default::default()
    };
    assert!(
        h.run(move |e| Box::pin(async move { e.install_modrinth(&no_file).await }))
            .is_err()
    );
}

#[test]
fn operations_report_under_a_caller_supplied_id() {
    let h = harness(GameMode::Client);
    let op = h.engine.next_operation_id();
    let mut rx = h.engine.subscribe();
    let bad = PackId::new("https://example.invalid/none.json");
    let res = h.run(move |e| Box::pin(async move { e.verify_pack_with(&bad, op).await }));
    assert!(matches!(res, Err(EngineError::PackNotInstalled(_))));
    let mut finished = false;
    while let Ok(ev) = rx.try_recv() {
        if matches!(ev, EngineEvent::OperationFinished(o) if o == op) {
            finished = true;
        }
    }
    assert!(finished, "a refused operation still ends its id");

    // The malware scan reports progress under the id it was given.
    let folder = tempfile::tempdir().unwrap();
    std::fs::write(folder.path().join("a.txt"), "x").unwrap();
    let p = folder.path().to_path_buf();
    let op = h.engine.next_operation_id();
    let mut rx = h.engine.subscribe();
    let summary = h
        .run(move |e| Box::pin(async move { e.scan_folder_with(&p, op).await }))
        .unwrap();
    assert!(!summary.cancelled);
    let (mut progress, mut done) = (false, false);
    while let Ok(ev) = rx.try_recv() {
        match ev {
            EngineEvent::Progress(p) if p.operation == op => progress = true,
            EngineEvent::OperationFinished(o) if o == op => done = true,
            _ => {}
        }
    }
    assert!(progress && done);
}

fn write_mrpack(path: &Path, index: &str, extra: &[(&str, &[u8])]) {
    use std::io::Write;
    let mut z = zip::ZipWriter::new(std::fs::File::create(path).unwrap());
    let opts = zip::write::SimpleFileOptions::default();
    z.start_file("modrinth.index.json", opts).unwrap();
    z.write_all(index.as_bytes()).unwrap();
    for (name, body) in extra {
        z.start_file(*name, opts).unwrap();
        z.write_all(body).unwrap();
    }
    z.finish().unwrap();
}

const FABRIC_INDEX: &str = r#"{"formatVersion":1,"game":"minecraft","versionId":"v3.0","name":"Confirm Pack",
  "summary":"A pack to confirm",
  "files":[
    {"path":"mods/sodium.jar","hashes":{"sha1":"aa"},"downloads":["https://cdn.modrinth.com/sodium.jar"],"fileSize":2048},
    {"path":"mods/server.jar","hashes":{"sha1":"bb"},"env":{"client":"unsupported"},"downloads":["https://cdn.modrinth.com/s.jar"],"fileSize":10},
    {"path":"config/a.toml","hashes":{"sha1":"cc"},"downloads":["https://cdn.modrinth.com/a.toml"],"fileSize":5}
  ],
  "dependencies":{"minecraft":"1.21.5","fabric-loader":"0.16.10"}}"#;

#[test]
fn an_import_waits_for_its_confirmation() {
    use mmcl_engine::{ImportFileCategory, ImportPreviewSource, ImportRequest};
    let h = harness(GameMode::Client);
    let dir = tempfile::tempdir().unwrap();
    let file = dir.path().join("confirm.mrpack");
    write_mrpack(&file, FABRIC_INDEX, &[("overrides/config/extra.cfg", b"x")]);

    let f = file.clone();
    let preview = h
        .run(move |e| Box::pin(async move { e.prepare_import(ImportRequest::MrpackFile(f)).await }))
        .unwrap();
    assert_eq!(preview.source, ImportPreviewSource::MrpackFile);
    assert!(preview.has_details);
    assert_eq!(preview.pack_name.as_deref(), Some("Confirm Pack"));
    assert_eq!(preview.pack_version.as_deref(), Some("3.0"));
    assert_eq!(preview.minecraft_version.as_deref(), Some("1.21.5"));
    assert_eq!(preview.loader_type.as_deref(), Some("fabric"));
    assert_eq!(preview.loader_version.as_deref(), Some("0.16.10"));
    assert_eq!(preview.summary.as_deref(), Some("A pack to confirm"));
    // What finishing installs: the client files of the index, then the overrides.
    assert_eq!(preview.totals.mods, 1);
    assert_eq!(preview.totals.configs, 2);
    assert_eq!(preview.totals.total_bytes, 2054);
    assert_eq!(preview.mods().count(), 1);
    assert_eq!(preview.files[1].category, ImportFileCategory::Config);
    assert_eq!(preview.files[2].path, "config/extra.cfg");
    assert!(preview.files[2].from_archive && !preview.files[0].from_archive);
    assert_eq!(preview.hosts, ["cdn.modrinth.com"]);
    // Nothing is in the library yet.
    assert!(h.engine.installed_modpacks().is_empty());
    assert_eq!(h.engine.prepared_imports(), [preview.token]);

    // Cancel: nothing installed, the token is gone, the local file stays.
    assert!(h.engine.discard_import(preview.token));
    assert!(!h.engine.discard_import(preview.token));
    assert!(file.is_file());
    let t = preview.token;
    assert!(matches!(
        h.run(move |e| Box::pin(async move { e.commit_import(t).await })),
        Err(EngineError::ImportNotPrepared(_))
    ));

    // Prepare again and confirm: the pack installs with its overrides.
    let f = file.clone();
    let preview = h
        .run(move |e| Box::pin(async move { e.prepare_import(ImportRequest::MrpackFile(f)).await }))
        .unwrap();
    let t = preview.token;
    let outcome = h
        .run(move |e| Box::pin(async move { e.commit_import(t).await }))
        .unwrap();
    assert_eq!(outcome.mod_count, Some(2));
    let installed = h.engine.installed_modpacks();
    assert_eq!(installed.len(), 1);
    assert_eq!(installed[0].id, outcome.pack);
    assert!(h.engine.prepared_imports().is_empty());

    // Sources read only on confirm have no details; CurseForge is still refused.
    let zip = dir.path().join("x.zip");
    let preview = h
        .run(move |e| Box::pin(async move { e.prepare_import(ImportRequest::ZipFile(zip)).await }))
        .unwrap();
    assert!(!preview.has_details);
    assert_eq!(preview.source_label, "x.zip");
    assert!(h.engine.discard_import(preview.token));

    // A manifest file lists its downloads and their hosts before anything is installed.
    let mm = dir.path().join("p.mmcjson");
    let mm_path = mm.clone();
    std::fs::write(
        &mm,
        r#"{"packName":"Listed","packMods":[{"name":"A","remote":"https://Files.Example/a.jar","local":"a.jar"}]}"#,
    )
    .unwrap();
    let preview = h
        .run(move |e| {
            Box::pin(async move { e.prepare_import(ImportRequest::ManifestFile(mm)).await })
        })
        .unwrap();
    assert!(preview.has_details);
    assert_eq!(preview.pack_name.as_deref(), Some("Listed"));
    assert_eq!(preview.files.len(), 1);
    assert_eq!(preview.files[0].path, "mods/a.jar");
    assert_eq!(preview.hosts, ["files.example"]);
    // A file changed after the preview is refused on confirm; nothing is installed.
    std::fs::write(&mm_path, r#"{"packName":"Swapped","packMods":[]}"#).unwrap();
    let token = preview.token;
    let refused = h.run(move |e| Box::pin(async move { e.commit_import(token).await }));
    assert!(refused.is_err());
    assert_eq!(h.engine.installed_modpacks().len(), 1);
    assert!(
        h.run(move |e| Box::pin(async move {
            e.prepare_import(ImportRequest::Url(
                "https://www.curseforge.com/minecraft/modpacks/x".into(),
            ))
            .await
        }))
        .is_err()
    );
}

#[test]
fn operations_can_be_looked_up_and_cancelled() {
    let h = harness(GameMode::Client);
    let op = h.engine.next_operation_id();
    assert!(!h.engine.cancel_operation(op), "nothing runs under it");
    assert!(!h.engine.is_operation_running(op));
    assert!(h.engine.operation_steps(op).is_none());
    assert!(h.engine.session_for_operation(op).is_none());

    // A refused launch under a chosen id still ends that id.
    let mut rx = h.engine.subscribe();
    let bad = PackId::new("https://example.invalid/none.json");
    let res = h.run(move |e| {
        Box::pin(async move { e.launch_with(&bad, LaunchOptions::default(), op).await })
    });
    assert!(res.is_err());
    let mut finished = false;
    while let Ok(ev) = rx.try_recv() {
        if matches!(ev, EngineEvent::OperationFinished(o) if o == op) {
            finished = true;
        }
    }
    assert!(finished);
}

#[test]
fn idle_prefetch_and_page_retry_are_quiet_without_work() {
    let h = harness(GameMode::Client);
    assert!(h.engine.last_played_pack().is_none());
    assert!(
        h.run(|e| Box::pin(async move { e.prefetch_last_played().await }))
            .is_none()
    );
    let id = PackId::new("https://example.invalid/none.json");
    assert!(!h.run(move |e| Box::pin(async move { e.prefetch_client_json(&id).await })));
    assert!(!h.engine.retry_sign_in_page(), "no web view sign-in runs");
}

#[test]
fn pack_details_carry_the_pending_update_only_while_an_update_is_pending() {
    let h = harness_with(GameMode::Client, Some(Arc::new(JarHttp)));
    let id = create(&h, "Pending Pack");
    let e = h.engine.clone();
    let root = e
        .pack_folder(&id, mmcl_engine::PackFolder::Root)
        .expect("installed");
    std::fs::create_dir_all(root.join("mods")).unwrap();
    std::fs::write(root.join("mods").join("oldmod-1.0.jar"), "x").unwrap();
    std::fs::write(root.join(".installed_version"), "1.0").unwrap();
    let manifest = e.pack_manifest_text(&id).expect("authored manifest");
    let mut doc: serde_json::Value = serde_json::from_str(&manifest).unwrap();
    doc["packVersion"] = serde_json::json!("2.0");
    doc["packMods"] = serde_json::json!([
        {"name": "New", "remote": "https://example.invalid/newmod-1.0.jar",
         "local": "newmod-1.0.jar", "clientReq": true}
    ]);
    doc["packOptionalMods"] = serde_json::json!([
        {"name": "AUSM", "remote": "https://example.invalid/ausm.jar", "local": "ausm.jar"}
    ]);
    let (i, text) = (id.clone(), doc.to_string());
    h.run(move |e| Box::pin(async move { e.save_manifest(&i, &text).await }))
        .unwrap();

    let i = id.clone();
    let details = h
        .run(move |e| Box::pin(async move { e.pack_details(&i).await }))
        .unwrap();
    assert!(details.summary.update_available);
    let p = details.pending_update.expect("an update is pending");
    assert_eq!(p.added, ["newmod"]);
    assert_eq!(p.removed, ["oldmod"]);
    assert_eq!(p.new_optional_names, ["AUSM"]);

    // Once the installed version catches up there is nothing to show.
    std::fs::write(root.join(".installed_version"), "2.0").unwrap();
    let (i, text) = (id.clone(), doc.to_string());
    h.run(move |e| Box::pin(async move { e.save_manifest(&i, &text).await }))
        .unwrap();
    let i = id.clone();
    let details = h
        .run(move |e| Box::pin(async move { e.pack_details(&i).await }))
        .unwrap();
    assert!(!details.summary.update_available);
    assert_eq!(details.pending_update, None);
}

#[test]
fn optional_mods_are_switched_in_the_players_config_and_survive_mod_edits() {
    let h = harness_with(GameMode::Client, Some(Arc::new(JarHttp)));
    let id = create(&h, "Optional Pack");
    let e = h.engine.clone();
    let manifest = e.pack_manifest_text(&id).expect("authored manifest");
    let mut doc: serde_json::Value = serde_json::from_str(&manifest).unwrap();
    doc["packOptionalMods"] = serde_json::json!([
        {"name": "AUSM", "remote": "https://example.invalid/ausm.jar", "local": "AUSM.jar",
         "description": "Shaders", "requires": ["lib.jar"], "conflictsWith": ["fast.jar"]},
        {"name": "Lib", "remote": "https://example.invalid/lib.jar", "local": "lib.jar"},
        {"name": "Fast", "remote": "https://example.invalid/fast.jar", "local": "fast.jar",
         "defaultEnabled": true}
    ]);
    let (i, text) = (id.clone(), doc.to_string());
    h.run(move |e| Box::pin(async move { e.save_manifest(&i, &text).await }))
        .unwrap();

    let view = e.optional_mods(&id).expect("installed");
    assert_eq!(view.mods.len(), 3);
    assert_eq!(view.enabled.iter().collect::<Vec<_>>(), ["fast.jar"]);
    assert_eq!(view.player_choice("ausm.jar"), None);

    let r = e.set_optional_mod(&id, "mods/ausm.jar", true).unwrap();
    assert!(r.applied);
    assert_eq!(r.changes.len(), 2, "Lib on, Fast off");
    // Stored under the pack's settings key, in the manifest's spelling: the player's pick and
    // the mod it forced off, but not Lib, which is on only while AUSM needs it.
    let stored = e.config().optional_mod_choices(id.as_str());
    assert_eq!(
        stored
            .iter()
            .map(|(k, v)| (k.as_str(), *v))
            .collect::<Vec<_>>(),
        [("AUSM.jar", true), ("fast.jar", false)]
    );
    let view = e.optional_mods(&id).unwrap();
    assert_eq!(
        view.enabled.iter().collect::<Vec<_>>(),
        ["ausm.jar", "lib.jar"]
    );
    assert_eq!(view.player_choice("fast.jar"), Some(false));
    assert!(
        e.set_optional_mod(&id, "ghost.jar", true)
            .unwrap()
            .refusal
            .is_some()
    );

    // add_mod refuses an optional mod's file; add/remove of other mods keep the list.
    let i = id.clone();
    let refused = h.run(move |e| {
        Box::pin(async move {
            e.add_mod(
                &i,
                "AUSM",
                "https://example.invalid/a.jar",
                "ausm.jar",
                None,
                None,
            )
            .await
        })
    });
    assert!(matches!(refused, Err(EngineError::ModPathTaken { .. })));
    let i = id.clone();
    h.run(move |e| {
        Box::pin(async move {
            e.add_mod(
                &i,
                "Other",
                "https://example.invalid/o.jar",
                "o.jar",
                None,
                None,
            )
            .await
        })
    })
    .unwrap();
    let i = id.clone();
    h.run(move |e| Box::pin(async move { e.remove_mod(&i, "o.jar").await }))
        .unwrap();
    assert_eq!(e.optional_mods(&id).unwrap().mods.len(), 3);
}

#[test]
fn saved_servers_and_the_auto_join_switch_are_stored_beside_the_pack() {
    let h = harness(GameMode::Client);
    let id = create(&h, "Server Pack");
    let e = h.engine.clone();
    let root = e
        .pack_folder(&id, mmcl_engine::PackFolder::Root)
        .expect("installed");

    let alto = mmcl_engine::parse_server("Alto", "alto.example:8585").unwrap();
    let beta = mmcl_engine::parse_server("", "beta.example").unwrap();
    assert_eq!(
        e.add_server_favorite(&id, &alto).unwrap(),
        std::slice::from_ref(&alto)
    );
    assert_eq!(
        e.add_server_favorite(&id, &beta).unwrap(),
        [alto.clone(), beta.clone()]
    );
    let text = std::fs::read_to_string(root.join("server-favorites.json")).unwrap();
    assert_eq!(
        text,
        r#"{"favorites":[{"name":"Alto","host":"alto.example","port":8585},{"name":"beta.example","host":"beta.example","port":25565}]}"#
    );

    e.set_default_server_auto_join(&id, false).unwrap();
    let i = id.clone();
    let details = h
        .run(move |e| Box::pin(async move { e.pack_details(&i).await }))
        .unwrap();
    assert!(details.default_server_disabled);
    assert_eq!(details.servers, [alto.clone(), beta.clone()]);

    // Removing keeps the switch, and an unknown server changes nothing.
    assert_eq!(
        e.remove_server_favorite(&id, &alto).unwrap(),
        std::slice::from_ref(&beta)
    );
    assert_eq!(
        e.remove_server_favorite(&id, &alto).unwrap(),
        std::slice::from_ref(&beta)
    );
    let text = std::fs::read_to_string(root.join("server-favorites.json")).unwrap();
    assert!(text.contains(r#""disableDefaultServer":true"#), "{text}");

    e.set_default_server_auto_join(&id, true).unwrap();
    let text = std::fs::read_to_string(root.join("server-favorites.json")).unwrap();
    assert!(!text.contains("disableDefaultServer"), "{text}");

    let unknown = PackId::new("nope");
    assert!(matches!(
        e.add_server_favorite(&unknown, &beta),
        Err(EngineError::PackNotInstalled(_))
    ));
}

/// Online; every manifest URL answers with the body currently set for it (404 otherwise).
#[derive(Default)]
struct ServedHttp {
    bodies: parking_lot::Mutex<std::collections::HashMap<String, String>>,
}

impl ServedHttp {
    fn serve(&self, url: &str, body: &str) {
        self.bodies.lock().insert(url.to_string(), body.to_string());
    }
    fn body(&self, url: &str) -> Result<String, mmcl_net::DownloadError> {
        self.bodies
            .lock()
            .get(url)
            .cloned()
            .ok_or_else(|| mmcl_net::DownloadError::Http {
                status: 404,
                url: url.to_string(),
            })
    }
}

impl mmcl_engine::PackHttp for ServedHttp {
    fn is_offline(&self) -> bool {
        false
    }
    fn refresh_network_availability(&self) -> BoxFuture<'_, bool> {
        Box::pin(async { true })
    }
    fn get_conditional<'a>(
        &'a self,
        url: &'a str,
        _max_bytes: u64,
        _etag: Option<&'a str>,
        _last_modified: Option<&'a str>,
    ) -> BoxFuture<'a, Result<mmcl_net::BoundedFetchResult, mmcl_net::DownloadError>> {
        Box::pin(async move {
            Ok(mmcl_net::BoundedFetchResult {
                body: Some(self.body(url)?),
                etag: None,
                last_modified: None,
                not_modified: false,
            })
        })
    }
    fn get_bounded<'a>(
        &'a self,
        url: &'a str,
        _max_bytes: u64,
    ) -> BoxFuture<'a, Result<String, mmcl_net::DownloadError>> {
        Box::pin(async move { self.body(url) })
    }
    fn get_string<'a>(
        &'a self,
        url: &'a str,
    ) -> BoxFuture<'a, Result<String, mmcl_net::DownloadError>> {
        Box::pin(async move { self.body(url) })
    }
    fn download<'a>(
        &'a self,
        url: &'a str,
        dest: &'a Path,
        tracker: Option<Arc<mmcl_net::DownloadTracker>>,
    ) -> BoxFuture<'a, Result<(), mmcl_net::DownloadError>> {
        OfflineHttp.download(url, dest, tracker)
    }
    fn download_bounded<'a>(
        &'a self,
        url: &'a str,
        dest: &'a Path,
        max_bytes: u64,
    ) -> BoxFuture<'a, Result<(), mmcl_net::DownloadError>> {
        OfflineHttp.download_bounded(url, dest, max_bytes)
    }
}

#[test]
fn a_newly_published_version_shows_once_refresh_returns() {
    const URL: &str = "https://packs.example/served.mmcjson";
    let manifest =
        |v: &str| format!(r#"{{"packName":"Served","packVersion":"{v}","packMods":[]}}"#);
    let http = Arc::new(ServedHttp::default());
    http.serve(URL, &manifest("1.0"));
    let h = harness_with(GameMode::Client, Some(http.clone()));
    let id = h
        .run(|e| Box::pin(async move { e.install_pack_by_url(URL).await }))
        .unwrap();
    // Let any re-check the install started finish before the new version is published.
    h.run(|e| Box::pin(async move { e.refresh_packs().await }));
    assert_eq!(h.engine.pack(&id).unwrap().version, "1.0");

    http.serve(URL, &manifest("2.0"));
    let mut events = h.engine.subscribe();
    h.run(|e| Box::pin(async move { e.refresh_packs().await }));
    assert_eq!(
        h.engine.pack(&id).expect("still installed").version,
        "2.0",
        "the re-checked manifest is in place when refresh returns"
    );
    let mut changed = 0;
    while let Ok(ev) = events.try_recv() {
        if matches!(ev, EngineEvent::PacksChanged) {
            changed += 1;
        }
    }
    assert!(
        changed >= 2,
        "announced before and after the re-check ({changed})"
    );
}
