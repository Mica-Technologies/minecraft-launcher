// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! How this copy of the launcher was installed, and the executable to relaunch or register.
//!
//! Java used the `jpackage.app-path` property, which is unset for IDE runs. The Rust equivalent
//! is "the current executable, unless it is a cargo build output": an executable under a
//! `target` folder that sits next to a `Cargo.toml` is a dev run, which never registers itself
//! with the OS and restarts in-process instead of relaunching.

use std::path::{Path, PathBuf};

/// Set to any non-empty value to make relaunches fall back to an in-process restart.
pub const NO_RELAUNCH_ENV: &str = "MMCL_DEV_NO_RELAUNCH";

/// The kind of install the running executable belongs to.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub enum InstallKind {
    WindowsPerUser,
    WindowsPerMachine,
    MacAppBundle,
    LinuxSystemPackage,
    /// An AppImage, tarball, zip or other unpacked copy.
    Portable,
    /// A cargo build output (`cargo run`, tests).
    DevRun,
}

/// `true` when `exe` lives in a cargo `target` folder (a `target` ancestor whose parent holds a
/// `Cargo.toml`).
pub fn is_cargo_build_output(exe: &Path) -> bool {
    exe.ancestors().skip(1).any(|dir| {
        dir.file_name().is_some_and(|n| n == "target")
            && dir.parent().is_some_and(|p| p.join("Cargo.toml").is_file())
    })
}

/// The installed launcher executable, or `None` for a cargo build output.
pub fn launcher_executable() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    if is_cargo_build_output(&exe) {
        None
    } else {
        Some(exe)
    }
}

/// The executable to spawn for a relaunch, or `None` when the caller should restart in-process
/// (dev run, or [`NO_RELAUNCH_ENV`] set).
pub fn relaunch_executable() -> Option<PathBuf> {
    if std::env::var_os(NO_RELAUNCH_ENV).is_some_and(|v| !v.is_empty()) {
        return None;
    }
    launcher_executable()
}

/// Classifies an executable path. Pure over its inputs: `env` reads environment variables
/// (`ProgramFiles`, `ProgramFiles(x86)`, `LOCALAPPDATA`, `APPIMAGE`) and `os` is a
/// `std::env::consts::OS` value.
pub fn classify(exe: Option<&Path>, os: &str, env: &dyn Fn(&str) -> Option<String>) -> InstallKind {
    let Some(exe) = exe else {
        return InstallKind::DevRun;
    };
    if is_cargo_build_output(exe) {
        return InstallKind::DevRun;
    }
    let under = |var: &str| {
        env(var)
            .filter(|v| !v.is_empty())
            .is_some_and(|base| starts_with_ignore_case(exe, Path::new(&base)))
    };
    match os {
        "windows" => {
            if under("ProgramFiles") || under("ProgramFiles(x86)") || under("ProgramW6432") {
                InstallKind::WindowsPerMachine
            } else if under("LOCALAPPDATA") {
                InstallKind::WindowsPerUser
            } else {
                InstallKind::Portable
            }
        }
        "macos" => {
            let in_bundle = exe
                .ancestors()
                .any(|a| a.extension().is_some_and(|e| e.eq_ignore_ascii_case("app")));
            if in_bundle {
                InstallKind::MacAppBundle
            } else {
                InstallKind::Portable
            }
        }
        _ => {
            if env("APPIMAGE").is_some_and(|v| !v.is_empty()) {
                InstallKind::Portable
            } else if exe.starts_with("/usr") || exe.starts_with("/opt") {
                InstallKind::LinuxSystemPackage
            } else {
                InstallKind::Portable
            }
        }
    }
}

/// The install kind of the running executable.
pub fn install_kind() -> InstallKind {
    let exe = std::env::current_exe().ok();
    classify(exe.as_deref(), std::env::consts::OS, &|name| {
        std::env::var_os(name).map(|v| v.to_string_lossy().into_owned())
    })
}

/// How a launcher update reaches this install (Java `update.InstallKind`): a refinement of
/// [`InstallKind`] that tells the installer packages apart. Each kind maps to one release file.
#[derive(Copy, Clone, Debug, PartialEq, Eq, Hash)]
pub enum UpdateKind {
    /// The per-user MSI, under `%LOCALAPPDATA%`; installs without UAC.
    WindowsMsiUser,
    /// The per-machine MSI, under Program Files; installing needs UAC.
    WindowsMsiSystem,
    /// A macOS bundle the user can replace (dragged in from the DMG).
    MacAppDmg,
    /// A macOS bundle the user cannot replace (installed by the PKG as root).
    MacAppPkg,
    /// The Linux AppImage, one file in the home folder.
    LinuxAppImage,
    /// The Debian / Ubuntu package under `/opt`.
    LinuxDeb,
    /// The RPM package under `/opt`.
    LinuxRpm,
    /// A Flatpak: its software store updates it, never the launcher.
    Flatpak,
    /// A dev build, a cargo run, a portable copy, or anything not recognised: never updated.
    Unsupported,
}

impl UpdateKind {
    /// Every kind.
    pub const ALL: [UpdateKind; 9] = [
        UpdateKind::WindowsMsiUser,
        UpdateKind::WindowsMsiSystem,
        UpdateKind::MacAppDmg,
        UpdateKind::MacAppPkg,
        UpdateKind::LinuxAppImage,
        UpdateKind::LinuxDeb,
        UpdateKind::LinuxRpm,
        UpdateKind::Flatpak,
        UpdateKind::Unsupported,
    ];

    /// The Java enum constant's name, as `staged-update.properties` records it.
    pub const fn java_name(self) -> &'static str {
        match self {
            UpdateKind::WindowsMsiUser => "WINDOWS_MSI_USER",
            UpdateKind::WindowsMsiSystem => "WINDOWS_MSI_SYSTEM",
            UpdateKind::MacAppDmg => "MAC_APP_DMG",
            UpdateKind::MacAppPkg => "MAC_APP_PKG",
            UpdateKind::LinuxAppImage => "LINUX_APPIMAGE",
            UpdateKind::LinuxDeb => "LINUX_DEB",
            UpdateKind::LinuxRpm => "LINUX_RPM",
            UpdateKind::Flatpak => "FLATPAK",
            UpdateKind::Unsupported => "UNSUPPORTED",
        }
    }

    /// The kind a Java enum name stands for (`JAR`, which the Rust build has no form of, and
    /// unknown names give `None`).
    pub fn from_java_name(name: &str) -> Option<UpdateKind> {
        UpdateKind::ALL.into_iter().find(|k| k.java_name() == name)
    }

    /// Whether the launcher may download updates for this kind (Java `selfUpdating`).
    pub const fn self_updating(self) -> bool {
        !matches!(self, UpdateKind::Flatpak | UpdateKind::Unsupported)
    }
}

/// What [`classify_update`] needs to know about the running launcher, so detection is pure and
/// testable on any OS (Java `InstallKind.Facts`).
pub struct UpdateFacts<'a> {
    /// The executable, or `None` when unknown.
    pub exe: Option<&'a Path>,
    /// A `std::env::consts::OS` value.
    pub os: &'a str,
    /// Environment lookup (`FLATPAK_ID`, `APPIMAGE`, `LOCALAPPDATA`, `ProgramFiles`, ...).
    pub env: &'a dyn Fn(&str) -> Option<String>,
    /// Whether this is the dev flavour, which never updates.
    pub dev: bool,
    /// Whether a path exists.
    pub exists: &'a dyn Fn(&Path) -> bool,
    /// Whether the user can write a path.
    pub writable: &'a dyn Fn(&Path) -> bool,
    /// The identity's Linux package name (its dpkg file list tells a `.deb` from an `.rpm`).
    pub linux_package_name: &'a str,
}

/// The macOS app bundle containing `exe` (`<name>.app` before `/Contents/`), if any.
pub fn mac_bundle_of(exe: &Path) -> Option<PathBuf> {
    let text = exe.to_string_lossy();
    let end = text.find(".app/Contents/")?;
    Some(PathBuf::from(&text[..end + ".app".len()]))
}

/// The dpkg file lists that mark a `.deb` install of `package`.
pub fn dpkg_lists(package: &str) -> [PathBuf; 3] {
    let base = Path::new("/var/lib/dpkg/info");
    [
        base.join(format!("{package}.list")),
        base.join(format!("{package}:amd64.list")),
        base.join(format!("{package}:arm64.list")),
    ]
}

/// Works out the update kind (Java `InstallKind.detect`), refining [`classify`].
pub fn classify_update(facts: &UpdateFacts<'_>) -> UpdateKind {
    if facts.dev {
        return UpdateKind::Unsupported;
    }
    let base = classify(facts.exe, facts.os, facts.env);
    if base == InstallKind::DevRun {
        return UpdateKind::Unsupported;
    }
    let present = |k: &str| (facts.env)(k).is_some_and(|v| !v.trim().is_empty());
    if facts.os == "linux" {
        // Both wrap an app image, so they are checked before the package layout.
        if present("FLATPAK_ID") {
            return UpdateKind::Flatpak;
        }
        if present("APPIMAGE") {
            return UpdateKind::LinuxAppImage;
        }
    }
    let Some(exe) = facts.exe else {
        return UpdateKind::Unsupported;
    };
    match base {
        InstallKind::WindowsPerUser => UpdateKind::WindowsMsiUser,
        InstallKind::WindowsPerMachine => UpdateKind::WindowsMsiSystem,
        InstallKind::MacAppBundle => {
            let Some(bundle) = mac_bundle_of(exe) else {
                return UpdateKind::Unsupported;
            };
            // Replacing a bundle means writing the folder it sits in, not just the bundle.
            let parent_writable = bundle.parent().is_some_and(|p| (facts.writable)(p));
            if (facts.writable)(&bundle) && parent_writable {
                UpdateKind::MacAppDmg
            } else {
                UpdateKind::MacAppPkg
            }
        }
        InstallKind::LinuxSystemPackage if facts.os == "linux" => {
            if !exe.starts_with("/opt") {
                return UpdateKind::Unsupported;
            }
            if dpkg_lists(facts.linux_package_name)
                .iter()
                .any(|l| (facts.exists)(l))
            {
                UpdateKind::LinuxDeb
            } else {
                UpdateKind::LinuxRpm
            }
        }
        _ => UpdateKind::Unsupported,
    }
}

/// Whether this process can create files in `dir` (probed: std has no `access(W_OK)`).
pub fn is_writable_dir(dir: &Path) -> bool {
    let probe = dir.join(format!(".mmcl-write-probe-{}", std::process::id()));
    match std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&probe)
    {
        Ok(_) => {
            let _ = std::fs::remove_file(&probe);
            true
        }
        Err(_) => false,
    }
}

/// The update kind of the running launcher.
pub fn update_kind() -> UpdateKind {
    let exe = std::env::current_exe().ok();
    let identity = crate::identity::AppIdentity::current();
    let env = |name: &str| std::env::var_os(name).map(|v| v.to_string_lossy().into_owned());
    let exists = |p: &Path| p.exists();
    let writable = |p: &Path| is_writable_dir(p);
    classify_update(&UpdateFacts {
        exe: exe.as_deref(),
        os: std::env::consts::OS,
        env: &env,
        dev: identity.is_dev(),
        exists: &exists,
        writable: &writable,
        linux_package_name: identity.linux_package_name,
    })
}

fn starts_with_ignore_case(path: &Path, base: &Path) -> bool {
    let p = path.to_string_lossy().to_lowercase().replace('/', "\\");
    let b = base.to_string_lossy().to_lowercase().replace('/', "\\");
    let b = b.trim_end_matches('\\');
    p.starts_with(b) && p[b.len()..].starts_with('\\')
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cargo_output_is_a_dev_run() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("Cargo.toml"), "").unwrap();
        let exe = dir.path().join("target").join("debug").join("app.exe");
        assert!(is_cargo_build_output(&exe));
        assert_eq!(
            classify(Some(&exe), "windows", &|_| None),
            InstallKind::DevRun
        );
        let other = dir.path().join("dist").join("app.exe");
        assert!(!is_cargo_build_output(&other));
        assert_eq!(classify(None, "linux", &|_| None), InstallKind::DevRun);
    }

    #[test]
    fn windows_scopes() {
        let env = |n: &str| match n {
            "ProgramFiles" => Some(r"C:\Program Files".to_string()),
            "LOCALAPPDATA" => Some(r"C:\Users\u\AppData\Local".to_string()),
            _ => None,
        };
        let machine = Path::new(r"C:\Program Files\Mica Minecraft Launcher\app.exe");
        let user = Path::new(r"C:\Users\u\AppData\Local\Programs\Mica\app.exe");
        let portable = Path::new(r"D:\Games\Mica\app.exe");
        let lookalike = Path::new(r"C:\Program Files Extra\app.exe");
        assert_eq!(
            classify(Some(machine), "windows", &env),
            InstallKind::WindowsPerMachine
        );
        assert_eq!(
            classify(Some(user), "windows", &env),
            InstallKind::WindowsPerUser
        );
        assert_eq!(
            classify(Some(portable), "windows", &env),
            InstallKind::Portable
        );
        assert_eq!(
            classify(Some(lookalike), "windows", &env),
            InstallKind::Portable
        );
    }

    #[test]
    fn unix_kinds() {
        let none = |_: &str| None;
        let app = Path::new("/Applications/Mica.app/Contents/MacOS/mica");
        assert_eq!(
            classify(Some(app), "macos", &none),
            InstallKind::MacAppBundle
        );
        let pkg = Path::new("/usr/bin/mica-minecraft-launcher-rs");
        assert_eq!(
            classify(Some(pkg), "linux", &none),
            InstallKind::LinuxSystemPackage
        );
        let appimage = |n: &str| (n == "APPIMAGE").then(|| "/home/u/Mica.AppImage".to_string());
        assert_eq!(
            classify(Some(pkg), "linux", &appimage),
            InstallKind::Portable
        );
        let home = Path::new("/home/u/mica/mica-minecraft-launcher");
        assert_eq!(classify(Some(home), "linux", &none), InstallKind::Portable);
    }

    // ---- UpdateKind (Java InstallKindTest) ----

    fn facts<'a>(
        exe: Option<&'a Path>,
        os: &'a str,
        env: &'a dyn Fn(&str) -> Option<String>,
        exists: &'a dyn Fn(&Path) -> bool,
        writable: &'a dyn Fn(&Path) -> bool,
    ) -> UpdateFacts<'a> {
        UpdateFacts {
            exe,
            os,
            env,
            dev: false,
            exists,
            writable,
            linux_package_name: "mica-minecraft-launcher-rs",
        }
    }

    #[test]
    fn update_kind_windows_scopes() {
        let env = |n: &str| match n {
            "ProgramFiles" => Some(r"C:\Program Files".to_string()),
            "LOCALAPPDATA" => Some(r"C:\Users\u\AppData\Local".to_string()),
            _ => None,
        };
        let no = |_: &Path| false;
        let user = Path::new(r"C:\Users\u\AppData\Local\Programs\Mica\app.exe");
        let machine = Path::new(r"C:\Program Files\Mica\app.exe");
        let portable = Path::new(r"D:\Mica\app.exe");
        assert_eq!(
            classify_update(&facts(Some(user), "windows", &env, &no, &no)),
            UpdateKind::WindowsMsiUser
        );
        assert_eq!(
            classify_update(&facts(Some(machine), "windows", &env, &no, &no)),
            UpdateKind::WindowsMsiSystem
        );
        assert_eq!(
            classify_update(&facts(Some(portable), "windows", &env, &no, &no)),
            UpdateKind::Unsupported
        );
    }

    #[test]
    fn update_kind_dev_and_unknown_never_update() {
        let env = |_: &str| None;
        let no = |_: &Path| false;
        let mut f = facts(
            Some(Path::new(r"C:\Program Files\Mica\app.exe")),
            "windows",
            &env,
            &no,
            &no,
        );
        f.dev = true;
        assert_eq!(classify_update(&f), UpdateKind::Unsupported);
        assert_eq!(
            classify_update(&facts(None, "linux", &env, &no, &no)),
            UpdateKind::Unsupported
        );
    }

    #[test]
    fn update_kind_linux() {
        let none = |_: &str| None;
        let flatpak = |n: &str| (n == "FLATPAK_ID").then(|| "com.mica".to_string());
        let appimage = |n: &str| (n == "APPIMAGE").then(|| "/home/u/Mica.AppImage".to_string());
        let deb_list =
            |p: &Path| p == Path::new("/var/lib/dpkg/info/mica-minecraft-launcher-rs.list");
        let no = |_: &Path| false;
        let opt = Path::new("/opt/mica-minecraft-launcher-rs/bin/mica-minecraft-launcher-rs");
        let tmp = Path::new("/tmp/.mount_x/usr/bin/mica");
        assert_eq!(
            classify_update(&facts(Some(tmp), "linux", &flatpak, &no, &no)),
            UpdateKind::Flatpak
        );
        assert_eq!(
            classify_update(&facts(Some(tmp), "linux", &appimage, &no, &no)),
            UpdateKind::LinuxAppImage
        );
        assert_eq!(
            classify_update(&facts(Some(opt), "linux", &none, &deb_list, &no)),
            UpdateKind::LinuxDeb
        );
        assert_eq!(
            classify_update(&facts(Some(opt), "linux", &none, &no, &no)),
            UpdateKind::LinuxRpm
        );
        let usr = Path::new("/usr/bin/mica-minecraft-launcher-rs");
        assert_eq!(
            classify_update(&facts(Some(usr), "linux", &none, &no, &no)),
            UpdateKind::Unsupported
        );
        let home = Path::new("/home/u/mica/mica");
        assert_eq!(
            classify_update(&facts(Some(home), "linux", &none, &no, &no)),
            UpdateKind::Unsupported
        );
    }

    #[test]
    fn update_kind_mac_depends_on_writability() {
        let none = |_: &str| None;
        let no = |_: &Path| false;
        let yes = |_: &Path| true;
        let only_bundle = |p: &Path| p.extension().is_some_and(|e| e == "app");
        let exe = Path::new("/Applications/Mica.app/Contents/MacOS/mica");
        assert_eq!(
            classify_update(&facts(Some(exe), "macos", &none, &no, &yes)),
            UpdateKind::MacAppDmg
        );
        assert_eq!(
            classify_update(&facts(Some(exe), "macos", &none, &no, &only_bundle)),
            UpdateKind::MacAppPkg
        );
        assert_eq!(
            mac_bundle_of(exe),
            Some(PathBuf::from("/Applications/Mica.app"))
        );
        assert_eq!(mac_bundle_of(Path::new("/usr/bin/x")), None);
    }

    #[test]
    fn update_kind_java_names_round_trip() {
        for k in UpdateKind::ALL {
            assert_eq!(UpdateKind::from_java_name(k.java_name()), Some(k));
        }
        assert_eq!(UpdateKind::from_java_name("JAR"), None);
        assert!(!UpdateKind::Flatpak.self_updating());
        assert!(UpdateKind::LinuxAppImage.self_updating());
    }

    #[test]
    fn writable_probe() {
        let dir = tempfile::tempdir().unwrap();
        assert!(is_writable_dir(dir.path()));
        assert!(!is_writable_dir(&dir.path().join("missing")));
    }
}
