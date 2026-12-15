// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Static checks of the WiX sources that need no WiX install: every file is well-formed XML,
//! every `$(var.X)` is passed by xtask (or defined in the file), every `!(loc.X)` / `#(loc.X)`
//! has a string, and the identity values that must never collide with the Java launcher are
//! the ones passed in.

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use mmcl_core::IdentityKind;

use crate::ctx::{Args, Ctx, workspace_dir};
use crate::windows::{self, Scope, Staged};

/// Strings the stock WixUI extension provides that our sources reference.
const STOCK_WIXUI_STRINGS: &[&str] = &[
    "WixUINext",
    "WixUIBack",
    "WixUICancel",
    "InstallDirDlgBannerBitmap",
];

fn win(path: &str) -> PathBuf {
    workspace_dir().join("packaging/windows").join(path)
}

fn read(path: &Path) -> String {
    std::fs::read_to_string(path).unwrap_or_else(|e| panic!("{}: {e}", path.display()))
}

fn assert_well_formed(path: &Path) {
    let text = read(path);
    let mut reader = quick_xml::Reader::from_str(&text);
    let mut depth = 0i32;
    loop {
        match reader.read_event() {
            Ok(quick_xml::events::Event::Start(_)) => depth += 1,
            Ok(quick_xml::events::Event::End(_)) => depth -= 1,
            Ok(quick_xml::events::Event::Eof) => break,
            Ok(_) => {}
            Err(e) => panic!("{} is not well-formed XML: {e}", path.display()),
        }
    }
    assert_eq!(depth, 0, "{} has unbalanced elements", path.display());
}

/// Names inside `open ... )` markers, e.g. `$(var.` -> `Version`.
fn refs(text: &str, open: &str) -> BTreeSet<String> {
    let mut out = BTreeSet::new();
    let mut rest = text;
    while let Some(i) = rest.find(open) {
        rest = &rest[i + open.len()..];
        if let Some(end) = rest.find(')') {
            out.insert(rest[..end].to_string());
        }
    }
    out
}

/// `<?define Name = ...?>` names.
fn in_file_defines(text: &str) -> BTreeSet<String> {
    let mut out = BTreeSet::new();
    for line in text.lines() {
        if let Some(rest) = line.trim().strip_prefix("<?define ") {
            let name: String = rest
                .chars()
                .take_while(|c| c.is_alphanumeric() || *c == '_')
                .collect();
            out.insert(name);
        }
    }
    out
}

/// `<String Id="X"` ids of a .wxl file.
fn wxl_ids(text: &str) -> BTreeSet<String> {
    let open = "<String Id=\"";
    let mut out = BTreeSet::new();
    let mut rest = text;
    while let Some(i) = rest.find(open) {
        rest = &rest[i + open.len()..];
        if let Some(end) = rest.find('"') {
            out.insert(rest[..end].to_string());
        }
    }
    out
}

fn test_ctx() -> Ctx {
    let args = Args::parse(&["--version".to_string(), "2026.05.12".to_string()], &[]).unwrap();
    Ctx::new(&args, windows::DEFAULT_TARGET).unwrap()
}

fn ctx_for(kind: IdentityKind) -> Ctx {
    test_ctx().with_identity(kind)
}

fn staged() -> Staged {
    Staged {
        exe: PathBuf::from("C:/stage/app.exe"),
        license_txt: PathBuf::from("C:/stage/LICENSE.txt"),
        license_rtf: PathBuf::from("C:/stage/LICENSE.rtf"),
    }
}

#[test]
fn every_packaging_xml_file_is_well_formed() {
    let root = workspace_dir().join("packaging");
    let mut count = 0;
    for entry in walkdir::WalkDir::new(&root) {
        let entry = entry.unwrap();
        let path = entry.path();
        let ext = path.extension().and_then(|e| e.to_str()).unwrap_or("");
        if matches!(ext, "wxs" | "wxl" | "xml" | "plist") {
            assert_well_formed(path);
            count += 1;
        }
    }
    assert!(
        count >= 8,
        "expected the WiX and plist sources, found {count}"
    );
}

#[test]
fn msi_variables_are_all_passed() {
    let ctx = test_ctx();
    let passed: BTreeSet<String> = windows::msi_defines(&ctx, &staged(), Scope::PerUser)
        .into_iter()
        .map(|(k, _)| k)
        .collect();
    for file in ["product.wxs", "ui.wxs", "ShortcutPromptDlg.wxs"] {
        let text = read(&win(file));
        let defined = in_file_defines(&text);
        for var in refs(&text, "$(var.") {
            assert!(
                passed.contains(&var) || defined.contains(&var),
                "{file} uses $(var.{var}) but xtask does not pass it"
            );
        }
    }
}

#[test]
fn only_the_per_user_msi_offers_a_folder_choice() {
    let ui = read(&win("ui.wxs"));
    let machine = ui
        .split("<?if $(var.Scope) = \"perMachine\" ?>")
        .skip(1)
        .map(|part| part.split("<?else?>").next().unwrap_or(""))
        .collect::<Vec<_>>()
        .join("\n");
    assert!(!machine.is_empty(), "ui.wxs has a per-machine flow");
    assert!(!machine.contains("InstallDirDlg"), "{machine}");
    // Outside the per-machine branches, no path reaches InstallDirDlg unconditionally.
    let mut outside = String::new();
    for (i, part) in ui
        .split("<?if $(var.Scope) = \"perMachine\" ?>")
        .enumerate()
    {
        if i == 0 {
            outside.push_str(part);
        } else if let Some(rest) = part.split_once("<?endif?>") {
            outside.push_str(rest.1);
        }
    }
    assert!(!outside.contains("Value=\"InstallDirDlg\""), "{outside}");
}

#[test]
fn bundle_variables_are_all_passed() {
    let ctx = test_ctx();
    let passed: BTreeSet<String> =
        windows::bundle_defines(&ctx, Path::new("u.msi"), Path::new("m.msi"))
            .into_iter()
            .map(|(k, _)| k)
            .collect();
    let text = read(&win("bundle/bundle.wxs"));
    for var in refs(&text, "$(var.") {
        assert!(
            passed.contains(&var),
            "bundle.wxs uses $(var.{var}) but xtask does not pass it"
        );
    }
}

#[test]
fn msi_loc_strings_exist() {
    let ids = wxl_ids(&read(&win("strings_en-us.wxl")));
    for file in ["product.wxs", "ui.wxs", "ShortcutPromptDlg.wxs"] {
        for id in refs(&read(&win(file)), "!(loc.") {
            assert!(
                ids.contains(&id) || STOCK_WIXUI_STRINGS.contains(&id.as_str()),
                "{file} uses !(loc.{id}) with no string"
            );
        }
    }
}

#[test]
fn theme_loc_strings_exist() {
    let ids = wxl_ids(&read(&win("bundle/theme.wxl")));
    for id in refs(&read(&win("bundle/theme.xml")), "#(loc.") {
        assert!(
            ids.contains(&id),
            "theme.xml uses #(loc.{id}) with no string in theme.wxl"
        );
    }
}

fn define(d: &[(String, String)], key: &str) -> String {
    d.iter()
        .find(|(n, _)| n == key)
        .map(|(_, v)| v.clone())
        .unwrap_or_else(|| panic!("no define {key}"))
}

/// The installer codes follow the identity: the Java identity uses exactly the Java launcher's
/// codes (so its installer upgrades a Java install in place and registers `mmcl://` and
/// `.mmcjson`), and the side-by-side one never reuses them and registers neither.
#[test]
fn installer_codes_follow_the_identity() {
    let ctx = test_ctx();
    assert_eq!(
        ctx.identity.kind,
        crate::ctx::identity_kind().unwrap(),
        "xtask packages the identity MMCL_IDENTITY names"
    );
    assert!(
        ctx.build_env().contains(&(
            "MMCL_IDENTITY".to_string(),
            ctx.identity.kind.env_value().to_string()
        )),
        "the launcher build is told the same identity"
    );
    let d = windows::msi_defines(&ctx, &staged(), Scope::PerMachine);
    let get = |k: &str| {
        d.iter()
            .find(|(n, _)| n == k)
            .map(|(_, v)| v.clone())
            .unwrap()
    };
    let java = mmcl_core::identity::JAVA_RELEASE;
    assert_eq!(get("Scope"), "perMachine");
    let b = windows::bundle_defines(&ctx, Path::new("u"), Path::new("m"));
    let bundle_code = b
        .iter()
        .find(|(k, _)| k == "BundleUpgradeCode")
        .unwrap()
        .1
        .clone();
    match ctx.identity.kind {
        mmcl_core::IdentityKind::Java => {
            assert_eq!(get("UpgradeCode"), java.win_upgrade_code);
            assert_eq!(bundle_code, java.win_bundle_upgrade_code);
            assert_eq!(get("Aumid"), java.win_aumid);
            assert_eq!(get("ExeName"), "Mica Minecraft Launcher.exe");
            assert_eq!(get("ProgId"), "MicaMinecraftLauncher.Modpack");
            assert_eq!(get("RegisterUrlScheme"), "1");
            assert_eq!(get("RegisterModpackType"), "1");
        }
        mmcl_core::IdentityKind::RustSideBySide => {
            assert_ne!(get("UpgradeCode"), java.win_upgrade_code);
            assert_ne!(bundle_code, java.win_bundle_upgrade_code);
            assert_ne!(get("Aumid"), java.win_aumid);
            assert!(get("ExeName").ends_with(" (Rust).exe"));
            // The side-by-side build registers neither mmcl:// nor .mmcjson.
            assert_eq!(get("RegisterUrlScheme"), "0");
            assert_eq!(get("RegisterModpackType"), "0");
        }
    }
    let version = b.iter().find(|(k, _)| k == "BundleVersion").unwrap();
    assert_eq!(version.1.split('.').count(), 4);
}

/// The side-by-side build never treats the Java launcher's process as its own.
#[test]
fn side_by_side_msi_ignores_the_java_process() {
    let ctx = ctx_for(IdentityKind::RustSideBySide);
    let d = windows::msi_defines(&ctx, &staged(), Scope::PerUser);
    assert_eq!(define(&d, "LegacyCoreExeName"), "");
    assert_eq!(define(&d, "GateLegacyCore"), "0");
}

/// Under the Java identity the MSIs and the bundle are the Java launcher's next version: its
/// UpgradeCodes (so they replace the Java install), its executable name (so its shortcuts,
/// Steam entries and the relaunch after an update still start the launcher), and the
/// registrations it made.
#[test]
fn java_identity_takes_over_the_java_install() {
    let ctx = ctx_for(IdentityKind::Java);
    let java = mmcl_core::identity::JAVA_RELEASE;
    for scope in [Scope::PerUser, Scope::PerMachine] {
        let d = windows::msi_defines(&ctx, &staged(), scope);
        let get = |k: &str| define(&d, k);
        assert_eq!(get("UpgradeCode"), java.win_upgrade_code);
        assert_eq!(get("AppName"), "Mica Minecraft Launcher");
        assert_eq!(get("ExeName"), "Mica Minecraft Launcher.exe");
        assert_eq!(get("LegacyCoreExeName"), "Mica Minecraft Launcher Core.exe");
        assert_eq!(get("GateLegacyCore"), "1");
        assert_eq!(get("Aumid"), java.win_aumid);
        assert_eq!(get("RegisterUrlScheme"), "1");
        assert_eq!(get("RegisterModpackType"), "1");
    }
    let b = windows::bundle_defines(&ctx, Path::new("u"), Path::new("m"));
    let code = b.iter().find(|(k, _)| k == "BundleUpgradeCode").unwrap();
    assert_eq!(code.1, java.win_bundle_upgrade_code);
}

/// The per-user MSI installs into the folder the previous install used: Java's jpackage MSI
/// put it in `%LOCALAPPDATA%\<name>` (or a folder the user chose), not under `Programs`.
#[test]
fn per_user_msi_reuses_the_previous_install_folder() {
    let text = read(&win("product.wxs"));
    // Looked up from the related product FindRelatedProducts found, in both hives.
    for root in ["HKCU", "HKLM"] {
        assert!(
            text.contains(&format!(
                "<RegistrySearch Id=\"MmclPreviousInstallDir{root}\" Root=\"{root}\" Key=\"Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\[WIX_UPGRADE_DETECTED]\" Name=\"InstallLocation\""
            )),
            "{root} search"
        );
    }
    // Our own remembered folder wins (it also covers repair and uninstall), then the previous
    // product's, and neither touches a folder the user picked in this run.
    assert!(text.contains("Name=\"InstallDir\" Type=\"string\" Value=\"[INSTALLDIR]\""));
    assert!(text.contains("Sequence=\"first\""));
}

#[test]
fn running_gate_is_wired_before_removal() {
    let text = read(&win("product.wxs"));
    assert!(text.contains("Property=\"MMCL_LAUNCHER_RUNNING\""));
    assert!(text.contains("CloseMessage=\"no\""));
    assert!(text.contains("RebootPrompt=\"no\""));
    assert!(text.contains("Action=\"override Wix4CloseApplications_$(sys.BUILDARCHSHORT)\" Before=\"MmclLauncherRunning\""));
    assert!(text.contains("Action=\"MmclLauncherRunning\" Before=\"RemoveExistingProducts\""));
    assert!(text.contains("NOT Installed OR REMOVE~=&quot;ALL&quot;"));
    // Replacing Java, the gate also waits for Java's JVM process ("<name> Core.exe").
    let legacy = text
        .split("<?if $(var.GateLegacyCore) = 1 ?>")
        .nth(1)
        .and_then(|rest| rest.split("<?endif?>").next())
        .expect("a GateLegacyCore block");
    assert!(legacy.contains("Target=\"$(var.LegacyCoreExeName)\""));
    assert!(legacy.contains("Property=\"MMCL_LAUNCHER_RUNNING\""));
}

#[test]
fn rust_releases_are_guarded_approved_and_pinned() {
    let path = workspace_dir().join("../.github/workflows/rust-build.yml");
    let text = read(&path);
    let doc: serde_yaml::Value = serde_yaml::from_str(&text).expect("valid YAML");
    let jobs = &doc["jobs"];
    for job in ["sign", "release"] {
        assert_eq!(jobs[job]["environment"].as_str(), Some("release"), "{job}");
        let needs: Vec<&str> = jobs[job]["needs"]
            .as_sequence()
            .unwrap()
            .iter()
            .filter_map(|n| n.as_str())
            .collect();
        assert!(
            needs.contains(&"branch-guard"),
            "{job} needs the branch guard"
        );
    }
    // Only signing and publishing wait for an approval.
    for job in ["prepare", "branch-guard", "test", "package"] {
        assert!(jobs[job]["environment"].is_null(), "{job}");
    }
    let steps = jobs["release"]["steps"].as_sequence().unwrap();
    let check = steps
        .iter()
        .position(|s| s["name"].as_str() == Some("Check every file has a signed manifest line"))
        .expect("the release checks the signed list");
    let publish = steps.len() - 1;
    assert!(check < publish);
    // Every action is pinned to a commit.
    for line in text.lines().filter(|l| l.contains("uses:")) {
        let at = line.split('@').nth(1).unwrap_or("");
        let pinned = at.len() >= 40 && at[..40].bytes().all(|b| b.is_ascii_hexdigit());
        assert!(pinned, "unpinned: {line}");
    }
}

#[test]
fn dependabot_watches_the_rust_crates() {
    let path = workspace_dir().join("../.github/dependabot.yml");
    let doc: serde_yaml::Value = serde_yaml::from_str(&read(&path)).expect("valid YAML");
    let updates = doc["updates"].as_sequence().unwrap();
    assert!(
        updates
            .iter()
            .any(|u| u["package-ecosystem"].as_str() == Some("cargo")
                && u["directory"].as_str() == Some("/rust"))
    );
    assert!(
        updates
            .iter()
            .any(|u| u["package-ecosystem"].as_str() == Some("github-actions"))
    );
}

#[test]
fn rust_workflow_parses_and_has_its_jobs() {
    let path = workspace_dir().join("../.github/workflows/rust-build.yml");
    let doc: serde_yaml::Value = serde_yaml::from_str(&read(&path)).expect("valid YAML");
    let jobs = doc.get("jobs").and_then(|j| j.as_mapping()).expect("jobs");
    for job in ["prepare", "test", "package", "release"] {
        assert!(jobs.contains_key(job), "missing job {job}");
    }
    let matrix = &doc["jobs"]["package"]["strategy"]["matrix"]["include"];
    let names: Vec<&str> = matrix
        .as_sequence()
        .unwrap()
        .iter()
        .map(|m| m["dist"].as_str().unwrap())
        .collect();
    assert_eq!(names, vec!["windows", "macos", "macos", "linux"]);
    let publish = &doc["jobs"]["release"]["steps"]
        .as_sequence()
        .unwrap()
        .last()
        .unwrap()["with"];
    // A pre-release exactly when the identity's releases are (rs-* tags), and Latest otherwise.
    assert_eq!(
        publish["prerelease"].as_str(),
        Some("${{ needs.prepare.outputs.prerelease == 'true' }}")
    );
    assert_eq!(
        publish["make_latest"].as_str(),
        Some("${{ needs.prepare.outputs.prerelease == 'true' && 'false' || 'true' }}")
    );
}

/// Plain date tags (the Java identity's releases) and rs-* tags (the side-by-side pre-releases)
/// start a release; the Java launcher's pre-release tags never do. Mirrors GitHub's filter
/// pattern rules for the patterns used ("[0-9]" one digit, "+" one or more of it, "*" any).
#[test]
fn release_tag_triggers() {
    let path = workspace_dir().join("../.github/workflows/rust-build.yml");
    let doc: serde_yaml::Value = serde_yaml::from_str(&read(&path)).expect("valid YAML");
    let on = &doc["on"]["push"]["tags"];
    let patterns: Vec<&str> = on
        .as_sequence()
        .unwrap()
        .iter()
        .filter_map(|p| p.as_str())
        .collect();
    assert_eq!(
        patterns,
        vec![
            "[0-9][0-9][0-9][0-9].[0-9][0-9].[0-9][0-9]",
            "[0-9][0-9][0-9][0-9].[0-9][0-9].[0-9][0-9].[0-9]+",
            "rs-*"
        ]
    );
    let matches = |tag: &str| patterns.iter().any(|p| filter_match(p, tag));
    for tag in [
        "2026.12.15",
        "2026.12.15.1",
        "2026.12.15.12",
        "rs-2026.12.15",
    ] {
        assert!(matches(tag), "{tag} must start a release");
    }
    for tag in [
        "2026.12.14-pre.2340.UTC+0000+abc1234",
        "2026.12.15.",
        "2026.12.15.1a",
        "v2026.12.15",
        "2026.12.5",
    ] {
        assert!(!matches(tag), "{tag} must not start a release");
    }
    // Every release job runs for both kinds of tag, and the sign job works from the
    // workspace root (its checkout has no rust/ folder).
    for job in ["branch-guard", "sign", "release"] {
        assert_eq!(
            doc["jobs"][job]["if"].as_str(),
            Some("startsWith(github.ref, 'refs/tags/')"),
            "{job}"
        );
    }
    assert_eq!(
        doc["jobs"]["sign"]["defaults"]["run"]["working-directory"].as_str(),
        Some(".")
    );
    assert!(
        doc["env"]["MMCL_IDENTITY"]
            .as_str()
            .unwrap()
            .contains("'refs/tags/rs-') && 'rust-side-by-side' || 'java'")
    );
}

/// The subset of GitHub's filter pattern syntax used above: `[0-9]` (optionally followed by
/// `+`), `*` (any run of characters) and literal characters; the whole tag must match.
fn filter_match(pattern: &str, text: &str) -> bool {
    fn go(p: &[u8], t: &[u8]) -> bool {
        match p {
            [] => t.is_empty(),
            [b'*', rest @ ..] => (0..=t.len()).any(|i| go(rest, &t[i..])),
            [b'[', b'0', b'-', b'9', b']', b'+', rest @ ..] => {
                let n = t.iter().take_while(|b| b.is_ascii_digit()).count();
                (1..=n).any(|i| go(rest, &t[i..]))
            }
            [b'[', b'0', b'-', b'9', b']', rest @ ..] => {
                t.first().is_some_and(u8::is_ascii_digit) && go(rest, &t[1..])
            }
            [c, rest @ ..] => t.first() == Some(c) && go(rest, &t[1..]),
        }
    }
    go(pattern.as_bytes(), text.as_bytes())
}
