// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Which release file updates an install (Java `UpdateAssetSelector`), by the end of its name,
//! which the release workflows keep stable. The identity decides the rest (packaging-ci §8.1):
//! the Rust build's Linux files must also start with its package name, and it may offer arm64
//! Linux files.

use mmcl_core::identity::{AppIdentity, IdentityKind};
use mmcl_core::install::UpdateKind;
use mmcl_net::ReleaseAsset;

/// The processor architectures a release is built for.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub enum Arch {
    X64,
    Arm64,
    Other,
}

impl Arch {
    /// From a `std::env::consts::ARCH` (or Java `os.arch`) value.
    pub fn of(arch: &str) -> Arch {
        match arch.to_ascii_lowercase().as_str() {
            "amd64" | "x86_64" | "x64" => Arch::X64,
            "aarch64" | "arm64" => Arch::Arm64,
            _ => Arch::Other,
        }
    }

    /// The running build's architecture.
    pub fn current() -> Arch {
        Arch::of(std::env::consts::ARCH)
    }
}

/// The required name start and end for a kind, or `None` when no release file fits.
pub fn pattern(
    kind: UpdateKind,
    arch: Arch,
    identity: &AppIdentity,
) -> Option<(Option<String>, &'static str)> {
    let rust = identity.kind == IdentityKind::RustSideBySide;
    let pkg = identity.linux_package_name;
    let mac = |dmg: bool| match (arch, dmg) {
        (Arch::Arm64, true) => Some("-arm64.dmg"),
        (Arch::X64, true) => Some("-intel.dmg"),
        (Arch::Arm64, false) => Some("-arm64.pkg"),
        (Arch::X64, false) => Some("-intel.pkg"),
        (Arch::Other, _) => None,
    };
    // Java ships x64 Linux files only; the Rust packaging can also build arm64.
    let linux = |x64: &'static str, arm64: &'static str| match arch {
        Arch::X64 => Some(x64),
        Arch::Arm64 if rust => Some(arm64),
        _ => None,
    };
    let (prefix, suffix) = match kind {
        // One x64 MSI for every Windows machine: Windows on Arm runs it emulated.
        UpdateKind::WindowsMsiUser => (None, "-user.msi"),
        UpdateKind::WindowsMsiSystem => (None, "-system.msi"),
        UpdateKind::MacAppDmg => (None, mac(true)?),
        UpdateKind::MacAppPkg => (None, mac(false)?),
        UpdateKind::LinuxAppImage => (
            rust.then(|| format!("{pkg}-")),
            linux("-x86_64.AppImage", "-aarch64.AppImage")?,
        ),
        UpdateKind::LinuxDeb => (
            rust.then(|| format!("{pkg}_")),
            linux("_amd64.deb", "_arm64.deb")?,
        ),
        UpdateKind::LinuxRpm => (
            rust.then(|| format!("{pkg}-")),
            linux(".x86_64.rpm", ".aarch64.rpm")?,
        ),
        UpdateKind::Flatpak | UpdateKind::Unsupported => return None,
    };
    Some((prefix, suffix))
}

/// The release file that updates the install, if the release has one. Only files with a
/// SHA-256 are offered: without one the download cannot be checked.
pub fn select<'a>(
    kind: UpdateKind,
    arch: Arch,
    identity: &AppIdentity,
    assets: &'a [ReleaseAsset],
) -> Option<&'a ReleaseAsset> {
    let (prefix, suffix) = pattern(kind, arch, identity)?;
    assets.iter().find(|a| {
        a.sha256.is_some()
            && a.name_ends_with(suffix)
            && prefix.as_deref().is_none_or(|p| a.name_starts_with(p))
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use mmcl_core::identity::{JAVA_RELEASE, RUST_RELEASE};

    fn asset(name: &str, sha: bool) -> ReleaseAsset {
        ReleaseAsset {
            name: name.into(),
            url: format!("https://g/{name}"),
            size: Some(1),
            sha256: sha.then(|| "a".repeat(64)),
        }
    }

    fn java_assets() -> Vec<ReleaseAsset> {
        [
            "Mica.Minecraft.Launcher-2026.11.20-user.msi",
            "Mica.Minecraft.Launcher-2026.11.20-system.msi",
            "Mica.Minecraft.Launcher-2026.11.20-arm64.dmg",
            "Mica.Minecraft.Launcher-2026.11.20-intel.dmg",
            "Mica.Minecraft.Launcher-2026.11.20-arm64.pkg",
            "Mica.Minecraft.Launcher-2026.11.20-intel.pkg",
            "Mica-Minecraft-Launcher-2026.11.20-x86_64.AppImage",
            "mica-minecraft-launcher_2026.11.20-1_amd64.deb",
            "mica-minecraft-launcher-2026.11.20-1.x86_64.rpm",
        ]
        .iter()
        .map(|n| asset(n, true))
        .collect()
    }

    fn rust_assets() -> Vec<ReleaseAsset> {
        [
            "Mica.Minecraft.Launcher.(Rust)-26.12.1-user.msi",
            "Mica.Minecraft.Launcher.(Rust)-26.12.1-system.msi",
            "Mica.Minecraft.Launcher.(Rust)-26.12.1-portable-x64.zip",
            "Mica.Minecraft.Launcher.(Rust)-26.12.1-arm64.dmg",
            "Mica.Minecraft.Launcher.(Rust)-26.12.1-intel.pkg",
            "mica-minecraft-launcher-rs-26.12.1-x86_64.AppImage",
            "mica-minecraft-launcher-rs_26.12.1-1_amd64.deb",
            "mica-minecraft-launcher-rs-26.12.1-1.x86_64.rpm",
            "mica-minecraft-launcher-rs-26.12.1-linux-x86_64.tar.gz",
        ]
        .iter()
        .map(|n| asset(n, true))
        .collect()
    }

    fn pick(kind: UpdateKind, arch: Arch, id: &AppIdentity, a: &[ReleaseAsset]) -> Option<String> {
        select(kind, arch, id, a).map(|a| a.name.clone())
    }

    #[test]
    fn java_identity_picks_java_names() {
        let a = java_assets();
        let j = &JAVA_RELEASE;
        for (kind, arch, end) in [
            (UpdateKind::WindowsMsiUser, Arch::X64, "-user.msi"),
            (UpdateKind::WindowsMsiUser, Arch::Arm64, "-user.msi"),
            (UpdateKind::WindowsMsiSystem, Arch::X64, "-system.msi"),
            (UpdateKind::MacAppDmg, Arch::Arm64, "-arm64.dmg"),
            (UpdateKind::MacAppDmg, Arch::X64, "-intel.dmg"),
            (UpdateKind::MacAppPkg, Arch::Arm64, "-arm64.pkg"),
            (UpdateKind::MacAppPkg, Arch::X64, "-intel.pkg"),
            (UpdateKind::LinuxAppImage, Arch::X64, "-x86_64.AppImage"),
            (UpdateKind::LinuxDeb, Arch::X64, "_amd64.deb"),
            (UpdateKind::LinuxRpm, Arch::X64, ".x86_64.rpm"),
        ] {
            let name = pick(kind, arch, j, &a).unwrap_or_default();
            assert!(name.ends_with(end), "{kind:?} {arch:?}: {name}");
        }
        assert_eq!(pick(UpdateKind::LinuxDeb, Arch::Arm64, j, &a), None);
        assert_eq!(pick(UpdateKind::MacAppDmg, Arch::Other, j, &a), None);
        assert_eq!(pick(UpdateKind::Flatpak, Arch::X64, j, &a), None);
        assert_eq!(pick(UpdateKind::Unsupported, Arch::X64, j, &a), None);
    }

    #[test]
    fn rust_identity_picks_rust_names_and_its_own_package() {
        let a = rust_assets();
        let r = &RUST_RELEASE;
        assert_eq!(
            pick(UpdateKind::LinuxDeb, Arch::X64, r, &a).as_deref(),
            Some("mica-minecraft-launcher-rs_26.12.1-1_amd64.deb")
        );
        assert_eq!(
            pick(UpdateKind::LinuxRpm, Arch::X64, r, &a).as_deref(),
            Some("mica-minecraft-launcher-rs-26.12.1-1.x86_64.rpm")
        );
        assert_eq!(
            pick(UpdateKind::LinuxAppImage, Arch::X64, r, &a).as_deref(),
            Some("mica-minecraft-launcher-rs-26.12.1-x86_64.AppImage")
        );
        assert!(
            pick(UpdateKind::WindowsMsiSystem, Arch::X64, r, &a)
                .unwrap()
                .ends_with("-system.msi")
        );
        // The Java package's files are never picked by the Rust build.
        assert_eq!(
            pick(UpdateKind::LinuxDeb, Arch::X64, r, &java_assets()),
            None
        );
        assert_eq!(
            pick(UpdateKind::LinuxRpm, Arch::X64, r, &java_assets()),
            None
        );
        // Files the release lacks give the release page.
        assert_eq!(pick(UpdateKind::MacAppDmg, Arch::X64, r, &a), None);
    }

    #[test]
    fn files_without_a_checksum_are_never_offered() {
        let a = vec![asset("x-user.msi", false), asset("y-system.msi", true)];
        assert_eq!(
            pick(UpdateKind::WindowsMsiUser, Arch::X64, &JAVA_RELEASE, &a),
            None
        );
        assert!(pick(UpdateKind::WindowsMsiSystem, Arch::X64, &JAVA_RELEASE, &a).is_some());
    }

    #[test]
    fn arch_names() {
        assert_eq!(Arch::of("AMD64"), Arch::X64);
        assert_eq!(Arch::of("x86_64"), Arch::X64);
        assert_eq!(Arch::of("aarch64"), Arch::Arm64);
        assert_eq!(Arch::of("riscv64"), Arch::Other);
    }
}
