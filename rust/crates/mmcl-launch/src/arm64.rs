// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! LWJGL2 on ARM64 macOS and Linux (Java `Lwjgl2ArmPatcher`): Minecraft 1.12 and older ship
//! x86-64 natives only, so they are swapped for community ARM64 builds, JNA is replaced, and
//! `text2speech` becomes a no-op stub. Every failure here is non-fatal.
//!
//! Fix over Java (B-5): only `1.x` versions with `x <= 12` are LWJGL2; a year-based `26.1`
//! is not.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};

use mmcl_i18n::{t, tf};
use mmcl_modpack::PackHttp;
use mmcl_mojang::Os;
use mmcl_progress::ProgressSink;

use crate::env::LaunchEnv;

/// The replacement-jar cache under `<pack>/libraries`.
pub const CACHE_DIR: &str = "arm64-natives";

/// A replacement jar: where it comes from (pinned to one commit or release) and its SHA-256.
#[derive(Clone, Copy, Debug)]
pub struct Pinned {
    pub url: &'static str,
    pub sha256: &'static str,
}

const MAC_LWJGL: Pinned = Pinned {
    url: "https://github.com/MinecraftMachina/lwjgl/releases/download/2.9.4-20150209-mmachina.2/lwjgl-platform-2.9.4-nightly-20150209-natives-osx.jar",
    sha256: "a14379458c749872a1e183e88edceaab87c762328fb031481d98d0aaed5e6311",
};
const MAC_JINPUT: Pinned = Pinned {
    url: "https://github.com/r58Playz/jinput-m1/raw/8b2c3a10b4853923efc92f29cbad8e0f304dbd6d/plugins/OSX/bin/jinput-platform-2.0.5.jar",
    sha256: "571bdd9e576025f2a3d112da96e3152397bc6d95aa1788ea58164892010b4c6f",
};
const LINUX_LWJGL: Pinned = Pinned {
    url: "https://github.com/theofficialgman/lwjgl3-binaries-arm64/raw/9d58d749d73815b29150c84d28e73b5d7dae15ab/lwjgl-platform-2.9.4-nightly-20150209-natives-linux.jar",
    sha256: "a0d5fc125b5c662d46e7af0987efe5cd30a4d123a73deb38b4676dca84a72837",
};
const LINUX_JINPUT: Pinned = Pinned {
    url: "https://github.com/theofficialgman/lwjgl3-binaries-arm64/raw/9d58d749d73815b29150c84d28e73b5d7dae15ab/jinput-platform-2.0.5-natives-linux.jar",
    sha256: "71b9325a0cd4a16682e0c18d2ac388843202cfef0d9f1830cec48e15c8a9307f",
};
const JNA: Pinned = Pinned {
    url: "https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.15.0/jna-5.15.0.jar",
    sha256: "a564158d28ab5127fc6a958028ed54279fe0999662c46425b6a3b09a2a52094d",
};

/// The LWJGL, jinput and JNA replacements for `os`.
pub fn pins_for(os: Os) -> [Pinned; 3] {
    match os {
        Os::MacOs => [MAC_LWJGL, MAC_JINPUT, JNA],
        _ => [LINUX_LWJGL, LINUX_JINPUT, JNA],
    }
}

/// Whether `file` exists and has SHA-256 `sha256`.
fn has_sha256(file: &Path, sha256: &str) -> bool {
    file.is_file() && mmcl_util::hash::verify_sha256(file, sha256)
}

/// Makes `cache` hold the pinned file: a cached copy is used only when it still matches
/// (checked on every use); otherwise the file is downloaded to `<cache>.part` and moved into
/// place only when it matches. A mismatch fails with `lwjgl2Patcher.error.checksum`.
async fn ensure_pinned(http: &dyn PackHttp, pin: Pinned, cache: &Path) -> io::Result<()> {
    if has_sha256(cache, pin.sha256) {
        return Ok(());
    }
    let _ = fs::remove_file(cache);
    let mut part = cache.as_os_str().to_owned();
    part.push(".part");
    let part = PathBuf::from(part);
    let _ = fs::remove_file(&part);
    http.download(pin.url, &part, None)
        .await
        .map_err(|e| io::Error::other(e.to_string()))?;
    if !has_sha256(&part, pin.sha256) {
        let _ = fs::remove_file(&part);
        return Err(io::Error::other(tf!(
            "lwjgl2Patcher.error.checksum",
            crate::batch::file_name_of(cache)
        )));
    }
    fs::rename(&part, cache)
}

const LWJGL_CACHE: &str = "lwjgl-arm64-natives.jar";
const JINPUT_CACHE: &str = "jinput-arm64-natives.jar";
const JNA_CACHE: &str = "jna-arm64.jar";

/// `true` for `1.x` with `x <= 12` (LWJGL2). Anything else, including `26.1` and snapshots,
/// is not.
pub fn is_lwjgl2_version(mc: &str) -> bool {
    let parts: Vec<&str> = mc.split('.').collect();
    if parts.len() < 2 || parts[0] != "1" {
        return false;
    }
    match parts[1].trim().parse::<u32>() {
        Ok(minor) => minor <= 12,
        Err(_) => {
            mmcl_log::debug(&tf!("log.lwjgl2Patcher.couldNotParseMcVersion", mc));
            false
        }
    }
}

/// Whether patching applies: enabled in settings, ARM64 host, not Windows, LWJGL2 version.
pub fn is_needed_for(enabled: bool, os: Os, arm64: bool, mc: &str) -> bool {
    enabled && arm64 && os != Os::Windows && is_lwjgl2_version(mc)
}

/// [`is_needed_for`] for a launch environment.
pub fn is_needed(env: &LaunchEnv, mc: &str) -> bool {
    is_needed_for(
        env.config.lwjgl_arm_patch_enabled(),
        env.host.os,
        env.host.is_arm64(),
        mc,
    )
}

/// The JVM flags patched natives need.
pub fn jvm_flags(natives: &str) -> Vec<String> {
    vec![
        format!("-Dorg.lwjgl.librarypath={natives}"),
        format!("-Dnet.java.games.input.librarypath={natives}"),
        "-Djna.nosys=false".into(),
        "-Djna.boot.library.path=".into(),
        "-Dmojang.text2speech.enabled=false".into(),
    ]
}

/// The generated no-op `text2speech` jar.
pub fn text2speech_stub_jar() -> io::Result<Vec<u8>> {
    crate::jar::build_jar(&[
        (
            crate::jar::MANIFEST_ENTRY,
            b"Manifest-Version: 1.0\r\nCreated-By: Mica Minecraft Launcher\r\n\r\n",
        ),
        (
            "com/mojang/text2speech/Narrator.class",
            &crate::classfile::narrator_class(),
        ),
        (
            "com/mojang/text2speech/NarratorNoop.class",
            &crate::classfile::narrator_noop_class(),
        ),
    ])
}

/// Renames `controllable.jar` to `controllable.jar.arm64disabled` (it crashes on ARM64).
pub fn disable_incompatible_mods(mods_dir: &Path) {
    let jar = mods_dir.join("controllable.jar");
    if !jar.is_file() {
        return;
    }
    let to = mods_dir.join("controllable.jar.arm64disabled");
    match fs::rename(&jar, &to) {
        Ok(()) => mmcl_log::std(&tf!(
            "log.lwjgl2Patcher.disabledIncompatibleMod",
            "controllable.jar",
            "controllable.jar.arm64disabled"
        )),
        Err(_) => mmcl_log::warn_silent(&tf!(
            "log.lwjgl2Patcher.failedToDisableIncompatibleMod",
            "controllable.jar"
        )),
    }
}

/// Which jars a library file gets replaced with.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Replacement {
    Lwjgl,
    Jinput,
    Jna,
    Text2Speech,
}

/// What `file_name` is replaced with on this OS (`suffix` is the OS's natives suffix).
pub fn replacement_for(file_name: &str, suffix: &str) -> Option<Replacement> {
    if file_name.ends_with(suffix) && file_name.contains("lwjgl-platform") {
        return Some(Replacement::Lwjgl);
    }
    if file_name.ends_with(suffix) && file_name.contains("jinput-platform") {
        return Some(Replacement::Jinput);
    }
    if file_name.starts_with("jna-")
        && file_name.ends_with(".jar")
        && !file_name.contains("platform")
    {
        return Some(Replacement::Jna);
    }
    if file_name.starts_with("text2speech-") && file_name.ends_with(".jar") {
        return Some(Replacement::Text2Speech);
    }
    None
}

/// Patches `natives_dir` and `libraries_dir` in place. Never fails the launch: on an I/O
/// error the cache is dropped so the next launch fetches it again.
pub async fn patch_natives(
    http: &dyn PackHttp,
    natives_dir: &Path,
    libraries_dir: &Path,
    cache_dir: &Path,
    sink: &dyn ProgressSink,
) {
    let os = mmcl_mojang::HostInfo::detect().os;
    patch_natives_for(http, os, natives_dir, libraries_dir, cache_dir, sink).await
}

/// [`patch_natives`] for an explicit OS (tests). Each stage shows on the launch progress as
/// Java's patcher shows it (`lwjgl2Patcher.progress.*`).
pub async fn patch_natives_for(
    http: &dyn PackHttp,
    os: Os,
    natives_dir: &Path,
    libraries_dir: &Path,
    cache_dir: &Path,
    sink: &dyn ProgressSink,
) {
    patch_natives_pinned(
        http,
        os,
        pins_for(os),
        natives_dir,
        libraries_dir,
        cache_dir,
        sink,
    )
    .await
}

/// [`patch_natives_for`] with explicit pins (tests).
async fn patch_natives_pinned(
    http: &dyn PackHttp,
    os: Os,
    [lwjgl, jinput, jna]: [Pinned; 3],
    natives_dir: &Path,
    libraries_dir: &Path,
    cache_dir: &Path,
    sink: &dyn ProgressSink,
) {
    mmcl_log::std(&t!("log.lwjgl2Patcher.replacingNatives"));
    let suffix = match os {
        Os::MacOs => "-natives-osx.jar",
        _ => "-natives-linux.jar",
    };
    let cache = |n: &str| cache_dir.join(n);
    let res: io::Result<()> = async {
        fs::create_dir_all(cache_dir)?;
        for (pin, name, key, stage) in [
            (
                lwjgl,
                LWJGL_CACHE,
                "log.lwjgl2Patcher.downloadingLwjglFrom",
                "lwjgl2Patcher.progress.downloadingLwjgl",
            ),
            (
                jinput,
                JINPUT_CACHE,
                "log.lwjgl2Patcher.downloadingJinputFrom",
                "lwjgl2Patcher.progress.downloadingJinput",
            ),
            (
                jna,
                JNA_CACHE,
                "log.lwjgl2Patcher.downloadingJnaFrom",
                "lwjgl2Patcher.progress.downloadingJna",
            ),
        ] {
            let dest = cache(name);
            // A cached copy that still matches is used as it is; only a download is a stage.
            if !has_sha256(&dest, pin.sha256) {
                sink.submit_progress(&t!(stage), 0.0);
                mmcl_log::std(&tf!(key, pin.url));
            }
            ensure_pinned(http, pin, &dest).await?;
        }
        sink.submit_progress(&t!("lwjgl2Patcher.progress.replacingNativeJars"), 0.0);
        let (libs, cache_owned, suffix) = (
            libraries_dir.to_path_buf(),
            cache_dir.to_path_buf(),
            suffix.to_string(),
        );
        crate::batch::blocking(move || replace_native_jars(&libs, &cache_owned, &suffix)).await??;
        sink.submit_progress(&t!("lwjgl2Patcher.progress.extractingNatives"), 0.0);
        let (cache_owned, natives) = (cache_dir.to_path_buf(), natives_dir.to_path_buf());
        crate::batch::blocking(move || extract_natives(&cache_owned, &natives)).await??;
        Ok(())
    }
    .await;
    match res {
        Ok(()) => mmcl_log::std(&t!("log.lwjgl2Patcher.completedSuccessfully")),
        Err(e) => {
            mmcl_log::warn_silent(&tf!("log.lwjgl2Patcher.patchingFailed", e.to_string()));
            for n in [LWJGL_CACHE, JINPUT_CACHE, JNA_CACHE] {
                let _ = fs::remove_file(cache(n));
            }
        }
    }
}

fn replace_native_jars(libs: &Path, cache_dir: &Path, suffix: &str) -> io::Result<()> {
    let stub = text2speech_stub_jar()?;
    let files: Vec<PathBuf> = walkdir::WalkDir::new(libs)
        .into_iter()
        .filter_entry(|e| e.path() != cache_dir)
        .filter_map(|e| e.ok())
        .filter(|e| e.file_type().is_file())
        .map(|e| e.into_path())
        .collect();
    for f in files {
        let name = crate::batch::file_name_of(&f);
        let Some(r) = replacement_for(&name, suffix) else {
            continue;
        };
        let res = match r {
            Replacement::Lwjgl => fs::copy(cache_dir.join(LWJGL_CACHE), &f).map(|_| ()),
            Replacement::Jinput => fs::copy(cache_dir.join(JINPUT_CACHE), &f).map(|_| ()),
            Replacement::Jna => fs::copy(cache_dir.join(JNA_CACHE), &f).map(|_| ()),
            Replacement::Text2Speech => {
                mmcl_log::std(&tf!(
                    "log.lwjgl2Patcher.replacingText2speech",
                    f.display().to_string()
                ));
                crate::jar::write_atomic(&f, &stub)
            }
        };
        match res {
            Ok(()) => mmcl_log::debug(&tf!("log.lwjgl2Patcher.replacingFile", name)),
            Err(e) => {
                mmcl_log::warn_silent(&tf!(
                    "log.lwjgl2Patcher.failedToReplace",
                    name,
                    e.to_string()
                ));
                return Err(e);
            }
        }
    }
    Ok(())
}

fn extract_natives(cache_dir: &Path, natives: &Path) -> io::Result<()> {
    mmcl_log::std(&tf!(
        "log.lwjgl2Patcher.extractingNativesTo",
        natives.display().to_string()
    ));
    fs::create_dir_all(natives)?;
    for n in [LWJGL_CACHE, JINPUT_CACHE] {
        mmcl_archive::extract_jar(&cache_dir.join(n), natives)
            .map_err(|e| io::Error::other(e.to_string()))?;
    }
    set_native_permissions(natives);
    Ok(())
}

#[cfg(unix)]
fn set_native_permissions(natives: &Path) {
    use std::os::unix::fs::PermissionsExt;
    for e in walkdir::WalkDir::new(natives)
        .into_iter()
        .filter_map(|e| e.ok())
    {
        let n = e.file_name().to_string_lossy();
        if (n.ends_with(".dylib") || n.ends_with(".so") || n.ends_with(".jnilib"))
            && let Ok(m) = e.metadata()
        {
            let mut p = m.permissions();
            p.set_mode(p.mode() | 0o555);
            let _ = fs::set_permissions(e.path(), p);
        }
    }
}

#[cfg(not(unix))]
fn set_native_permissions(_natives: &Path) {}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::test_support::FakeHttp;

    /// Records the detail text of each progress step.
    #[derive(Default)]
    struct Stages(parking_lot::Mutex<Vec<String>>);

    impl ProgressSink for Stages {
        fn submit_progress(&self, detail: &str, _section_delta: f64) {
            self.0.lock().push(detail.to_string());
        }
        fn set_curr_text(&self, _detail: &str) {}
        fn start_section(&self, _title: &str, _size: f64) {}
        fn end_section(&self, _text: &str) {}
    }

    #[test]
    fn lwjgl2_versions() {
        assert!(is_lwjgl2_version("1.12.2"));
        assert!(is_lwjgl2_version("1.7.10"));
        assert!(!is_lwjgl2_version("1.13"));
        assert!(!is_lwjgl2_version("26.1"));
        assert!(!is_lwjgl2_version("1"));
        assert!(!is_lwjgl2_version("20w14a"));
        assert!(!is_lwjgl2_version("1.x"));
    }

    #[test]
    fn is_needed_matrix() {
        assert!(is_needed_for(true, Os::MacOs, true, "1.12.2"));
        assert!(is_needed_for(true, Os::Linux, true, "1.7.10"));
        assert!(!is_needed_for(true, Os::Windows, true, "1.12.2"));
        assert!(!is_needed_for(false, Os::MacOs, true, "1.12.2"));
        assert!(!is_needed_for(true, Os::MacOs, false, "1.12.2"));
        assert!(!is_needed_for(true, Os::MacOs, true, "1.20.1"));
    }

    #[test]
    fn replacement_rules() {
        let s = "-natives-osx.jar";
        assert_eq!(
            replacement_for("lwjgl-platform-2.9.4-nightly-20150209-natives-osx.jar", s),
            Some(Replacement::Lwjgl)
        );
        assert_eq!(
            replacement_for("jinput-platform-2.0.5-natives-osx.jar", s),
            Some(Replacement::Jinput)
        );
        assert_eq!(replacement_for("jna-4.4.0.jar", s), Some(Replacement::Jna));
        assert_eq!(replacement_for("jna-platform-4.4.0.jar", s), None);
        assert_eq!(
            replacement_for("text2speech-1.10.3.jar", s),
            Some(Replacement::Text2Speech)
        );
        assert_eq!(
            replacement_for("lwjgl-platform-2.9.4-natives-linux.jar", s),
            None
        );
    }

    #[test]
    fn stub_jar_has_both_classes() {
        let d = tempfile::tempdir().unwrap();
        let p = d.path().join("t.jar");
        fs::write(&p, text2speech_stub_jar().unwrap()).unwrap();
        let names = crate::jar::entry_names(&p).unwrap();
        assert!(names.contains("com/mojang/text2speech/Narrator.class"));
        assert!(names.contains("com/mojang/text2speech/NarratorNoop.class"));
        assert_eq!(
            text2speech_stub_jar().unwrap(),
            text2speech_stub_jar().unwrap()
        );
    }

    #[test]
    fn controllable_is_disabled() {
        let d = tempfile::tempdir().unwrap();
        fs::write(d.path().join("controllable.jar"), b"x").unwrap();
        disable_incompatible_mods(d.path());
        assert!(d.path().join("controllable.jar.arm64disabled").is_file());
        assert!(!d.path().join("controllable.jar").exists());
        disable_incompatible_mods(d.path());
    }

    #[tokio::test]
    async fn patch_replaces_and_extracts_and_is_non_fatal() {
        let d = tempfile::tempdir().unwrap();
        let libs = d.path().join("libraries");
        let natives = d.path().join("natives");
        let cache = libs.join(CACHE_DIR);
        let lwjgl_dir = libs.join("org/lwjgl/lwjgl/lwjgl-platform/2.9.4");
        fs::create_dir_all(&lwjgl_dir).unwrap();
        let target = lwjgl_dir.join("lwjgl-platform-2.9.4-nightly-20150209-natives-osx.jar");
        fs::write(&target, b"x86").unwrap();
        let t2s = libs.join("com/mojang/text2speech/1.10.3/text2speech-1.10.3.jar");
        fs::create_dir_all(t2s.parent().unwrap()).unwrap();
        fs::write(&t2s, b"old").unwrap();

        let http = FakeHttp::new();
        let arm_lwjgl = crate::jar::build_jar(&[("liblwjgl.dylib", b"arm")]).unwrap();
        let arm_jinput = crate::jar::build_jar(&[("libjinput-osx.jnilib", b"j")]).unwrap();
        http.body(MAC_LWJGL.url, arm_lwjgl.clone());
        http.body(MAC_JINPUT.url, arm_jinput.clone());
        http.body(JNA.url, b"jna".to_vec());
        let pins = pins_matching(&arm_lwjgl, &arm_jinput, b"jna");
        let stages = Stages::default();
        patch_natives_pinned(
            http.as_ref(),
            Os::MacOs,
            pins,
            &natives,
            &libs,
            &cache,
            &stages,
        )
        .await;
        // The launch progress names each stage, as Java's patcher does.
        assert_eq!(
            *stages.0.lock(),
            [
                "lwjgl2Patcher.progress.downloadingLwjgl",
                "lwjgl2Patcher.progress.downloadingJinput",
                "lwjgl2Patcher.progress.downloadingJna",
                "lwjgl2Patcher.progress.replacingNativeJars",
                "lwjgl2Patcher.progress.extractingNatives",
            ]
            .map(|k| t!(k).into_owned())
        );
        assert_eq!(fs::read(&target).unwrap(), arm_lwjgl);
        assert!(natives.join("liblwjgl.dylib").is_file());
        assert!(natives.join("libjinput-osx.jnilib").is_file());
        assert_ne!(fs::read(&t2s).unwrap(), b"old");

        // A failing download is non-fatal and drops the cache.
        let d2 = tempfile::tempdir().unwrap();
        let http = FakeHttp::new();
        let cache2 = d2.path().join("c");
        patch_natives_for(
            http.as_ref(),
            Os::Linux,
            &d2.path().join("n"),
            d2.path(),
            &cache2,
            &mmcl_progress::NullSink,
        )
        .await;
        assert!(!cache2.join(LWJGL_CACHE).exists());
    }

    /// The pins with the real URLs and the hashes of the given test bodies.
    fn pins_matching(lwjgl: &[u8], jinput: &[u8], jna: &[u8]) -> [Pinned; 3] {
        let leak = |b: &[u8]| -> &'static str {
            Box::leak(mmcl_util::hash::sha256_hex(b).into_boxed_str())
        };
        [
            Pinned {
                url: MAC_LWJGL.url,
                sha256: leak(lwjgl),
            },
            Pinned {
                url: MAC_JINPUT.url,
                sha256: leak(jinput),
            },
            Pinned {
                url: JNA.url,
                sha256: leak(jna),
            },
        ]
    }

    #[tokio::test]
    async fn only_files_matching_their_pins_are_used() {
        let d = tempfile::tempdir().unwrap();
        let libs = d.path().join("libraries");
        let cache = libs.join(CACHE_DIR);
        let lwjgl_dir = libs.join("org/lwjgl/lwjgl/lwjgl-platform/2.9.4");
        fs::create_dir_all(&lwjgl_dir).unwrap();
        let target = lwjgl_dir.join("lwjgl-platform-2.9.4-nightly-20150209-natives-osx.jar");
        fs::write(&target, b"x86").unwrap();
        let good = crate::jar::build_jar(&[("liblwjgl.dylib", b"arm")]).unwrap();
        let jinput = crate::jar::build_jar(&[("libjinput-osx.jnilib", b"j")]).unwrap();
        let pins = pins_matching(&good, &jinput, b"jna");

        // A download that does not match is never used or kept.
        let http = FakeHttp::new();
        http.body(MAC_LWJGL.url, b"tampered".to_vec());
        http.body(MAC_JINPUT.url, jinput.clone());
        http.body(JNA.url, b"jna".to_vec());
        let natives = d.path().join("natives");
        patch_natives_pinned(
            http.as_ref(),
            Os::MacOs,
            pins,
            &natives,
            &libs,
            &cache,
            &mmcl_progress::NullSink,
        )
        .await;
        assert_eq!(fs::read(&target).unwrap(), b"x86");
        assert!(!cache.join(LWJGL_CACHE).exists());
        assert!(!cache.join(format!("{LWJGL_CACHE}.part")).exists());

        // A cached copy that changed is fetched again before use.
        fs::create_dir_all(&cache).unwrap();
        fs::write(cache.join(LWJGL_CACHE), b"swapped").unwrap();
        let http = FakeHttp::new();
        http.body(MAC_LWJGL.url, good.clone());
        http.body(MAC_JINPUT.url, jinput);
        http.body(JNA.url, b"jna".to_vec());
        patch_natives_pinned(
            http.as_ref(),
            Os::MacOs,
            pins,
            &natives,
            &libs,
            &cache,
            &mmcl_progress::NullSink,
        )
        .await;
        assert_eq!(fs::read(&target).unwrap(), good);
        assert_eq!(fs::read(cache.join(LWJGL_CACHE)).unwrap(), good);

        // The real pins are the shared ones, at fixed commits.
        for pin in pins_for(Os::MacOs).iter().chain(pins_for(Os::Linux).iter()) {
            assert_eq!(pin.sha256.len(), 64);
            assert!(!pin.url.contains("/raw/main/") && !pin.url.contains("/raw/lwjgl-2.9.4/"));
        }
    }
}
