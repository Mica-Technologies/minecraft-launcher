// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

use super::*;
use mmcl_auth::User;
use mmcl_secure::CipherError;

/// A stand-in for one data folder's machine cipher: envelopes carry the folder's tag and only
/// that tag decrypts them, as only the folder's own key decrypts real ones.
struct TagCipher(u8);

impl Cipher for TagCipher {
    fn encrypt(&self, plaintext: &[u8]) -> Result<Vec<u8>, CipherError> {
        let mut out = vec![self.0];
        out.extend(plaintext.iter().map(|b| b ^ self.0));
        Ok(out)
    }
    fn decrypt(&self, envelope: &[u8]) -> Result<Option<Vec<u8>>, CipherError> {
        match envelope.split_first() {
            None => Ok(None),
            Some((tag, rest)) if *tag == self.0 => {
                Ok(Some(rest.iter().map(|b| b ^ self.0).collect()))
            }
            Some(_) => Err(CipherError::Authentication),
        }
    }
}

fn rs_cipher() -> Arc<dyn Cipher> {
    Arc::new(TagCipher(0xA1))
}
fn main_cipher() -> Arc<dyn Cipher> {
    Arc::new(TagCipher(0xB2))
}

const UUID_A: &str = "aaaaaaaa-0000-0000-0000-000000000001";
const UUID_B: &str = "bbbbbbbb-0000-0000-0000-000000000002";

struct Folders {
    _dir: tempfile::TempDir,
    rs: PathBuf,
    main: PathBuf,
}

fn folders() -> Folders {
    let dir = tempfile::tempdir().unwrap();
    let rs = dir.path().join(".MicaMinecraftLauncherRS");
    let main = dir.path().join(".MicaMinecraftLauncher");
    fs::create_dir_all(rs.join("config")).unwrap();
    fs::create_dir_all(main.join("config")).unwrap();
    // The side-by-side folder's key (its contents do not matter to the fake cipher).
    fs::write(machine_key_file(&rs), [7u8; 32]).unwrap();
    Folders {
        _dir: dir,
        rs,
        main,
    }
}

fn store(root: &Path, cipher: Arc<dyn Cipher>) -> AccountStore {
    AccountStore::new(root.join("config").join("profiles"), cipher)
}

fn user(uuid: &str, name: &str) -> User {
    User {
        uuid: uuid.into(),
        name: name.into(),
        access_token: Some(format!("token-{name}")),
        user_type: Some("msa".into()),
        xuid: None,
        client_id: None,
    }
}

fn sign_in(root: &Path, cipher: Arc<dyn Cipher>, uuid: &str, name: &str) {
    let s = store(root, cipher);
    s.write_auth_file(uuid, format!("auth-{name}").as_bytes())
        .unwrap();
    s.write_cached_user(&user(uuid, name)).unwrap();
    s.write_renewal_ms(uuid, 1_700_000_000_000).unwrap();
    s.write_meta(uuid, name, 42).unwrap();
}

fn write_config(root: &Path, json: serde_json::Value) {
    fs::write(config_file(root), serde_json::to_vec(&json).unwrap()).unwrap();
}

fn read_config(root: &Path) -> serde_json::Value {
    serde_json::from_slice(&fs::read(config_file(root)).unwrap()).unwrap()
}

fn install(root: &Path, url: &str, name: &str, files: &[(&str, &str)]) {
    let folder = installs_dir(root).join(alnum(name));
    for (rel, body) in files {
        let p = folder.join(rel);
        fs::create_dir_all(p.parent().unwrap()).unwrap();
        fs::write(p, body).unwrap();
    }
    let mut index = InstallIndex::load(&index_file(root));
    index.packs.insert(
        url.to_string(),
        mmcl_modpack::IndexEntry {
            pack_name: Some(name.to_string()),
            ..Default::default()
        },
    );
    index.save(&index_file(root));
}

fn run(f: &Folders, target_had_config: bool) -> (Plan, Report) {
    let plan = plan(&f.rs, &f.main, target_had_config);
    let copied = copy_items(&plan, Some(rs_cipher()), main_cipher());
    let report = commit(&plan, copied, Some(rs_cipher()), main_cipher());
    (plan, report)
}

#[test]
fn the_source_folder_is_the_side_by_side_identitys() {
    let home = Path::new("/home/u");
    assert_eq!(
        source_root_in(home, Flavor::Release),
        home.join(".MicaMinecraftLauncherRS")
    );
    assert_eq!(
        source_root_in(home, Flavor::Dev),
        home.join(".MicaMinecraftLauncherRSDEV")
    );
}

#[test]
fn accounts_come_over_encrypted_for_the_main_folder() {
    let f = folders();
    sign_in(&f.rs, rs_cipher(), UUID_A, "Alex");
    sign_in(&f.rs, rs_cipher(), UUID_B, "Sam");
    // The main folder already has Sam: its copy stays.
    sign_in(&f.main, main_cipher(), UUID_B, "SamMain");
    write_config(&f.main, serde_json::json!({"modpacks": []}));
    let main_key_before = fs::read(machine_key_file(&f.main)).ok();

    let (plan, report) = run(&f, true);
    assert_eq!(
        plan.accounts
            .iter()
            .map(|a| a.uuid.as_str())
            .collect::<Vec<_>>(),
        vec![UUID_A]
    );
    assert_eq!(report.accounts, 1);
    assert!(report.complete(), "{:?}", report.failures);

    let main = store(&f.main, main_cipher());
    assert_eq!(main.read_auth_file(UUID_A).unwrap(), b"auth-Alex");
    assert_eq!(main.read_cached_user(UUID_A), Some(user(UUID_A, "Alex")));
    assert_eq!(main.read_renewal_ms(UUID_A), 1_700_000_000_000);
    let listed = main.list();
    let alex = listed.iter().find(|e| e.uuid == UUID_A).unwrap();
    assert_eq!(
        (alex.display_name.as_str(), alex.last_used_ms),
        ("Alex", 42)
    );
    // Re-encrypted: the side-by-side cipher cannot read the copy.
    assert_eq!(store(&f.main, rs_cipher()).read_auth_file(UUID_A), None);
    // The main folder's own account and key are untouched.
    assert_eq!(main.read_cached_user(UUID_B).unwrap().name, "SamMain");
    assert_eq!(fs::read(machine_key_file(&f.main)).ok(), main_key_before);
    // Nothing staged is left behind, and the source still has both accounts.
    assert!(!f.main.join("config").join(".profiles.mmcl-import").exists());
    assert_eq!(store(&f.rs, rs_cipher()).list().len(), 2);
    assert!(is_handled(&f.rs));
}

/// The real host ciphers of two folders with different machine keys: what the side-by-side
/// folder's key encrypted reads back under the main folder's key, and neither key file changes.
#[test]
fn accounts_come_over_between_real_machine_keys() {
    let f = folders();
    fs::write(machine_key_file(&f.main), [9u8; 32]).unwrap();
    let rs_key = fs::read(machine_key_file(&f.rs)).unwrap();
    let main_key = fs::read(machine_key_file(&f.main)).unwrap();
    let rs: Arc<dyn Cipher> = source_cipher(&f.rs).expect("the side-by-side folder has a key");
    let main: Arc<dyn Cipher> = Arc::new(mmcl_secure::MachineCipher::new(f.main.join("config")));
    sign_in(&f.rs, rs.clone(), UUID_A, "Alex");
    write_config(&f.main, serde_json::json!({"modpacks": []}));

    let plan = plan(&f.rs, &f.main, true);
    let copied = copy_items(&plan, source_cipher(&f.rs), main.clone());
    let report = commit(&plan, copied, source_cipher(&f.rs), main.clone());
    assert!(report.complete(), "{:?}", report.failures);
    assert_eq!(report.accounts, 1);

    let copy = store(&f.main, main);
    assert_eq!(copy.read_auth_file(UUID_A).unwrap(), b"auth-Alex");
    assert_eq!(copy.read_cached_user(UUID_A), Some(user(UUID_A, "Alex")));
    // Re-encrypted: the side-by-side key cannot read the copy.
    assert_eq!(store(&f.main, rs).read_auth_file(UUID_A), None);
    assert_eq!(fs::read(machine_key_file(&f.rs)).unwrap(), rs_key);
    assert_eq!(fs::read(machine_key_file(&f.main)).unwrap(), main_key);
}

#[test]
fn without_a_key_accounts_stay_behind_and_no_key_is_made() {
    let f = folders();
    sign_in(&f.rs, rs_cipher(), UUID_A, "Alex");
    fs::remove_file(machine_key_file(&f.rs)).unwrap();
    write_config(&f.main, serde_json::json!({}));
    let p = plan(&f.rs, &f.main, true);
    assert!(p.accounts.is_empty() && p.accounts_unreadable);
    assert!(source_cipher(&f.rs).is_none());
    assert!(
        !machine_key_file(&f.rs).exists(),
        "never creates a key there"
    );
}

#[test]
fn packs_the_main_folder_lacks_come_over_with_their_folders() {
    let f = folders();
    write_config(
        &f.rs,
        serde_json::json!({
            "modpacks": ["https://x/a.json", "https://x/b.json", "https://x/c.json"],
            "vanillaVersions": ["1.20.1"],
            "theme": "Dark"
        }),
    );
    install(
        &f.rs,
        "https://x/a.json",
        "Pack A",
        &[("mods/a.jar", "AAAA"), ("options.txt", "x")],
    );
    install(
        &f.rs,
        "https://x/b.json",
        "Pack B",
        &[("mods/b.jar", "rs copy")],
    );
    fs::create_dir_all(installs_dir(&f.rs).join("Minecraft1201")).unwrap();
    fs::write(installs_dir(&f.rs).join("Minecraft1201").join("v.txt"), "v").unwrap();
    // The main folder already has B (its own copy stays) and a pack whose folder C would use.
    write_config(
        &f.main,
        serde_json::json!({"modpacks": ["https://x/b.json", "https://y/other.json"], "theme": "Light"}),
    );
    install(
        &f.main,
        "https://x/b.json",
        "Pack B",
        &[("mods/b.jar", "main copy")],
    );
    install(&f.rs, "https://x/c.json", "Same Name", &[("c.txt", "c")]);
    install(
        &f.main,
        "https://y/other.json",
        "SameName",
        &[("o.txt", "o")],
    );

    let (plan, report) = run(&f, true);
    assert_eq!(
        plan.packs
            .iter()
            .map(|p| p.source_entry.as_str())
            .collect::<Vec<_>>(),
        vec!["https://x/a.json"]
    );
    assert!(report.complete(), "{:?}", report.failures);
    assert_eq!(report.packs, 2, "one pack and one vanilla version");

    let installs = installs_dir(&f.main);
    assert_eq!(
        fs::read_to_string(installs.join("PackA/mods/a.jar")).unwrap(),
        "AAAA"
    );
    assert_eq!(
        fs::read_to_string(installs.join("PackB/mods/b.jar")).unwrap(),
        "main copy"
    );
    assert_eq!(
        fs::read_to_string(installs.join("Minecraft1201/v.txt")).unwrap(),
        "v"
    );
    assert_eq!(
        fs::read_to_string(installs.join("SameName/o.txt")).unwrap(),
        "o"
    );

    let config = read_config(&f.main);
    assert_eq!(
        config["modpacks"],
        serde_json::json!([
            "https://x/b.json",
            "https://y/other.json",
            "https://x/a.json"
        ])
    );
    assert_eq!(config["vanillaVersions"], serde_json::json!(["1.20.1"]));
    assert_eq!(config["theme"], "Light", "settings are never merged");
    let index = InstallIndex::load(&index_file(&f.main));
    assert_eq!(
        index
            .get("https://x/a.json")
            .and_then(|e| e.pack_name.clone()),
        Some("Pack A".into())
    );
    // The side-by-side folder is unchanged apart from its marker.
    assert_eq!(
        fs::read_to_string(installs_dir(&f.rs).join("PackA/mods/a.jar")).unwrap(),
        "AAAA"
    );
    assert!(is_handled(&f.rs));
    // Nothing is left to bring over.
    assert!(plan_after(&f).is_empty());
}

fn plan_after(f: &Folders) -> Plan {
    super::plan(&f.rs, &f.main, true)
}

#[test]
fn settings_come_over_only_when_the_main_folder_had_none() {
    let f = folders();
    let envelope = encode_base64(&rs_cipher().encrypt(b"cf-key").unwrap());
    write_config(
        &f.rs,
        serde_json::json!({
            "modpacks": ["https://x/a.json"],
            "theme": "Dark",
            "curseForgeApiKey": envelope,
            "defaultAccountUuid": UUID_A
        }),
    );
    install(&f.rs, "https://x/a.json", "Pack A", &[("a.txt", "a")]);
    // The launcher wrote a default config at its first start; the snapshot says there was none.
    write_config(&f.main, serde_json::json!({"theme": "Native (Mica)"}));

    let (plan, report) = run(&f, false);
    assert!(plan.settings);
    assert!(
        report.settings && report.complete(),
        "{:?}",
        report.failures
    );
    let config = read_config(&f.main);
    assert_eq!(config["theme"], "Dark");
    assert_eq!(config["defaultAccountUuid"], UUID_A);
    assert_eq!(config["modpacks"], serde_json::json!(["https://x/a.json"]));
    // The CurseForge key now opens with the main folder's cipher.
    let stored = config["curseForgeApiKey"].as_str().unwrap();
    let plain = main_cipher()
        .decrypt(&decode_base64(stored).unwrap())
        .unwrap()
        .unwrap();
    assert_eq!(plain, b"cf-key");

    // With a config of its own, the main folder keeps its settings.
    let g = folders();
    write_config(&g.rs, serde_json::json!({"theme": "Dark"}));
    write_config(&g.main, serde_json::json!({"theme": "Light"}));
    let (plan, _) = run(&g, true);
    assert!(!plan.settings && plan.is_empty());
    assert_eq!(read_config(&g.main)["theme"], "Light");
}

#[test]
fn an_unreadable_curseforge_key_is_dropped_not_copied() {
    let f = folders();
    let foreign = encode_base64(&TagCipher(0xC3).encrypt(b"k").unwrap());
    write_config(
        &f.rs,
        serde_json::json!({"curseForgeApiKey": foreign, "theme": "Dark"}),
    );
    let (_, report) = run(&f, false);
    assert!(report.complete());
    let config = read_config(&f.main);
    assert!(config.get("curseForgeApiKey").is_none());
    assert_eq!(config["theme"], "Dark");
}

#[test]
fn an_imported_manifest_moves_with_its_pack() {
    let f = folders();
    let manifest = f.rs.join("config/imported-manifests/local.mmcjson");
    fs::create_dir_all(manifest.parent().unwrap()).unwrap();
    fs::write(&manifest, r#"{"packName":"Local Pack","packVersion":"1"}"#).unwrap();
    let url = mmcl_modpack::fetch::path_to_file_url(&manifest);
    write_config(&f.rs, serde_json::json!({"modpacks": [url]}));
    fs::create_dir_all(installs_dir(&f.rs).join("LocalPack")).unwrap();
    fs::write(installs_dir(&f.rs).join("LocalPack/x.txt"), "x").unwrap();
    write_config(&f.main, serde_json::json!({"modpacks": []}));

    let (plan, report) = run(&f, true);
    assert!(report.complete(), "{:?}", report.failures);
    let moved = f.main.join("config/imported-manifests/local.mmcjson");
    assert_eq!(
        plan.packs[0].target_entry,
        mmcl_modpack::fetch::path_to_file_url(&moved)
    );
    assert!(moved.is_file());
    assert!(installs_dir(&f.main).join("LocalPack/x.txt").is_file());
    assert_eq!(
        read_config(&f.main)["modpacks"],
        serde_json::json!([plan.packs[0].target_entry])
    );
}

#[test]
fn a_failed_copy_leaves_no_folder_and_no_marker() {
    let f = folders();
    write_config(&f.rs, serde_json::json!({"modpacks": ["https://x/a.json"]}));
    install(&f.rs, "https://x/a.json", "Pack A", &[("a.txt", "a")]);
    write_config(&f.main, serde_json::json!({"modpacks": []}));
    let plan = plan(&f.rs, &f.main, true);
    assert!(plan.packs[0].copy_folder);
    // A file where the installs folder should be makes the copy fail.
    fs::write(installs_dir(&f.main), "not a folder").unwrap();
    let copied = copy_items(&plan, Some(rs_cipher()), main_cipher());
    assert!(copied.packs.is_empty() && !copied.failures.is_empty());
    let report = commit(&plan, copied, Some(rs_cipher()), main_cipher());
    assert!(!report.complete());
    assert!(!is_handled(&f.rs), "offered again at the next start");
    assert_eq!(read_config(&f.main)["modpacks"], serde_json::json!([]));

    // A staged copy an interrupted run left is replaced, never taken as complete.
    fs::remove_file(installs_dir(&f.main)).unwrap();
    let staged = installs_dir(&f.main).join(".PackA.mmcl-import");
    fs::create_dir_all(&staged).unwrap();
    fs::write(staged.join("partial.txt"), "half").unwrap();
    let (_, report) = run(&f, true);
    assert!(report.complete(), "{:?}", report.failures);
    assert!(!staged.exists());
    assert!(installs_dir(&f.main).join("PackA/a.txt").is_file());
    assert!(!installs_dir(&f.main).join("PackA/partial.txt").exists());
}

#[test]
fn the_marker_records_the_outcome() {
    let f = folders();
    assert!(!is_handled(&f.rs));
    record(&f.rs, "declined").unwrap();
    assert!(is_handled(&f.rs));
    assert!(
        fs::read_to_string(f.rs.join(MARKER_FILE))
            .unwrap()
            .starts_with("declined ")
    );
}

#[test]
fn every_key_exists() {
    for key in [
        "dialog.sideBySideImport.title",
        "dialog.sideBySideImport.header",
        "dialog.sideBySideImport.body",
        "dialog.sideBySideImport.item.accounts",
        "dialog.sideBySideImport.item.packs",
        "dialog.sideBySideImport.item.settings",
        "dialog.sideBySideImport.footer",
        "dialog.sideBySideImport.button.import",
        "dialog.sideBySideImport.button.skip",
        "dialog.sideBySideImport.failed",
        "dialog.sideBySideImport.gamesRunning",
        "notification.sideBySideImport.title",
        "notification.sideBySideImport.body",
        "log.sideBySideImport.found",
        "log.sideBySideImport.nothing",
        "log.sideBySideImport.declined",
        "log.sideBySideImport.noKey",
        "log.sideBySideImport.account",
        "log.sideBySideImport.pack",
        "log.sideBySideImport.packFolderKept",
        "log.sideBySideImport.packNameTaken",
        "log.sideBySideImport.settings",
        "log.sideBySideImport.cfKeyDropped",
        "log.sideBySideImport.itemFailed",
        "log.sideBySideImport.done",
        "log.sideBySideImport.incomplete",
        "log.sideBySideImport.markerFailed",
    ] {
        assert!(mmcl_i18n::english(key).is_some(), "missing {key}");
    }
}
