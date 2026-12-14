// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Installs a `.deb` or `.rpm` update through the system package manager, asking for the
//! administrator password with `pkexec` (Java `LinuxPackageInstaller`).
//!
//! The launcher keeps running while the package installs: package managers rename new files
//! into place, so the running copy keeps the files it has open, and the new version runs from
//! the restart that follows. `apt-get` and `dnf` resolve any new dependency; `dpkg` and `rpm`
//! are the fallbacks every system of that family has.

use std::path::Path;

use mmcl_core::install::UpdateKind;

use crate::error::UpdateError;
use crate::process::ProcessRunner;
use crate::stager::StagedUpdate;

/// pkexec's exit code when the user dismissed the password prompt.
pub const PKEXEC_DISMISSED: i32 = 126;
/// pkexec's exit code when the user could not be authorized.
pub const PKEXEC_NOT_AUTHORIZED: i32 = 127;

/// The script's exit code when the copy root made does not match the verified hash.
pub const CHECKSUM_MISMATCH: i32 = 90;

/// Runs as root. Copies the package from the user's folder into a new folder only root can
/// write, checks the copy against the verified hash, and installs the copy, so the package
/// manager never reads a file the user (or anything running as the user) can still change.
/// Arguments: the package, its SHA-256, the copy's file name, then the package manager command.
/// The same script as the Java launcher's, byte for byte (its printf format holds a newline).
pub const ROOT_SCRIPT: &str = "set -eu
PATH=/usr/sbin:/usr/bin:/sbin:/bin
src=$1; sum=$2; name=$3; shift 3
dir=$(mktemp -d /var/tmp/mmcl-update.XXXXXX)
trap 'rm -rf \"$dir\"' EXIT
cp -- \"$src\" \"$dir/$name\"
printf '%s  %s\n' \"$sum\" \"$dir/$name\" | sha256sum -c --status - || exit 90
\"$@\" \"$dir/$name\"
";

/// The command that installs `file` as root after checking root's own copy against `sha256`,
/// or `None` for a kind that is no Linux package.
pub fn command(
    kind: UpdateKind,
    file: &Path,
    sha256: &str,
    exists: &dyn Fn(&Path) -> bool,
) -> Option<Vec<String>> {
    let path = std::path::absolute(file)
        .unwrap_or_else(|_| file.to_path_buf())
        .to_string_lossy()
        .into_owned();
    let manager: &[&str] = match kind {
        UpdateKind::LinuxDeb if exists(Path::new("/usr/bin/apt-get")) => {
            &["/usr/bin/apt-get", "install", "-y"]
        }
        UpdateKind::LinuxDeb => &["/usr/bin/dpkg", "-i"],
        UpdateKind::LinuxRpm if exists(Path::new("/usr/bin/dnf")) => {
            &["/usr/bin/dnf", "install", "-y"]
        }
        UpdateKind::LinuxRpm => &["/usr/bin/rpm", "-U"],
        _ => return None,
    };
    // apt and dnf pick the handler by the file's extension.
    let name = if kind == UpdateKind::LinuxDeb {
        "update.deb"
    } else {
        "update.rpm"
    };
    let mut out: Vec<String> = [
        "/usr/bin/pkexec",
        "/bin/sh",
        "-c",
        ROOT_SCRIPT,
        "sh",
        &path,
        sha256,
        name,
    ]
    .iter()
    .map(|p| (*p).to_string())
    .collect();
    out.extend(manager.iter().map(|p| (*p).to_string()));
    Some(out)
}

/// Installs the staged package, waiting for the password prompt and the package manager.
///
/// # Errors
/// [`UpdateError::PermissionDeclined`] when the prompt was dismissed, or a failure.
pub fn install(staged: &StagedUpdate, runner: &dyn ProcessRunner) -> Result<(), UpdateError> {
    let Some(cmd) = command(staged.kind, &staged.file, &staged.sha256, &|p: &Path| {
        p.exists()
    }) else {
        return Err(UpdateError::NotApplicable(
            "update.error.wrongKind",
            staged.kind.java_name().to_string(),
        ));
    };
    match runner.run(&cmd)? {
        0 => Ok(()),
        PKEXEC_DISMISSED | PKEXEC_NOT_AUTHORIZED => Err(UpdateError::PermissionDeclined),
        CHECKSUM_MISMATCH => Err(UpdateError::ChecksumMismatch {
            name: staged
                .file
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default(),
            expected: staged.sha256.clone(),
            actual: String::new(),
        }),
        code => Err(UpdateError::NotApplicable(
            "update.error.packageManager",
            code.to_string(),
        )),
    }
}

/// Java `LinuxPackageInstallerTest`.
#[cfg(test)]
mod tests {
    use super::*;
    use crate::process::FakeRunner;
    use std::path::PathBuf;

    #[test]
    fn prefers_apt_get_and_dnf_and_installs_roots_checked_copy() {
        let all = |_: &Path| true;
        let none = |_: &Path| false;
        let f = Path::new("/home/u/.M/updates/x.deb");
        let sum = "ab".repeat(32);
        let path = std::path::absolute(f)
            .unwrap()
            .to_string_lossy()
            .into_owned();
        let deb = command(UpdateKind::LinuxDeb, f, &sum, &all).unwrap();
        assert_eq!(
            deb[..8],
            [
                "/usr/bin/pkexec",
                "/bin/sh",
                "-c",
                ROOT_SCRIPT,
                "sh",
                path.as_str(),
                sum.as_str(),
                "update.deb"
            ]
        );
        assert_eq!(deb[8..], ["/usr/bin/apt-get", "install", "-y"]);
        assert_eq!(
            command(UpdateKind::LinuxDeb, f, &sum, &none).unwrap()[8..],
            ["/usr/bin/dpkg", "-i"]
        );
        let rpm = command(UpdateKind::LinuxRpm, f, &sum, &all).unwrap();
        assert_eq!(rpm[7], "update.rpm");
        assert_eq!(rpm[8..], ["/usr/bin/dnf", "install", "-y"]);
        assert_eq!(
            command(UpdateKind::LinuxRpm, f, &sum, &none).unwrap()[8..],
            ["/usr/bin/rpm", "-U"]
        );
        assert!(command(UpdateKind::LinuxAppImage, f, &sum, &all).is_none());
        // The script checks root's own copy and installs only that.
        assert!(ROOT_SCRIPT.contains("mktemp -d /var/tmp/mmcl-update.XXXXXX"));
        assert!(ROOT_SCRIPT.contains("sha256sum -c --status - || exit 90"));
        assert!(ROOT_SCRIPT.ends_with("\"$@\" \"$dir/$name\"\n"));
    }

    fn staged() -> StagedUpdate {
        StagedUpdate {
            version: "2".into(),
            kind: UpdateKind::LinuxDeb,
            file: PathBuf::from("/u/x.deb"),
            sha256: "0".into(),
        }
    }

    #[test]
    fn exit_codes() {
        for (code, ok, declined) in [
            (0, true, false),
            (126, false, true),
            (127, false, true),
            (1, false, false),
            (90, false, false),
        ] {
            let runner = FakeRunner {
                code,
                ..FakeRunner::default()
            };
            let r = install(&staged(), &runner);
            assert_eq!(r.is_ok(), ok, "{code}");
            assert_eq!(
                matches!(r, Err(UpdateError::PermissionDeclined)),
                declined,
                "{code}"
            );
            assert_eq!(runner.ran.lock()[0][0], "/usr/bin/pkexec");
            assert_eq!(
                matches!(r, Err(UpdateError::ChecksumMismatch { .. })),
                code == 90,
                "{code}"
            );
        }
    }
}
