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

/// The command that installs `file` as root, or `None` for a kind that is no Linux package.
pub fn command(
    kind: UpdateKind,
    file: &Path,
    exists: &dyn Fn(&Path) -> bool,
) -> Option<Vec<String>> {
    let path = std::path::absolute(file)
        .unwrap_or_else(|_| file.to_path_buf())
        .to_string_lossy()
        .into_owned();
    let parts: [&str; 4] = match kind {
        UpdateKind::LinuxDeb if exists(Path::new("/usr/bin/apt-get")) => {
            ["pkexec", "/usr/bin/apt-get", "install", "-y"]
        }
        UpdateKind::LinuxDeb => ["pkexec", "/usr/bin/dpkg", "-i", ""],
        UpdateKind::LinuxRpm if exists(Path::new("/usr/bin/dnf")) => {
            ["pkexec", "/usr/bin/dnf", "install", "-y"]
        }
        UpdateKind::LinuxRpm => ["pkexec", "/usr/bin/rpm", "-U", ""],
        _ => return None,
    };
    let mut out: Vec<String> = parts
        .iter()
        .filter(|p| !p.is_empty())
        .map(|p| (*p).to_string())
        .collect();
    out.push(path);
    Some(out)
}

/// Installs the staged package, waiting for the password prompt and the package manager.
///
/// # Errors
/// [`UpdateError::PermissionDeclined`] when the prompt was dismissed, or a failure.
pub fn install(staged: &StagedUpdate, runner: &dyn ProcessRunner) -> Result<(), UpdateError> {
    let Some(cmd) = command(staged.kind, &staged.file, &|p: &Path| p.exists()) else {
        return Err(UpdateError::NotApplicable(
            "update.error.wrongKind",
            staged.kind.java_name().to_string(),
        ));
    };
    match runner.run(&cmd)? {
        0 => Ok(()),
        PKEXEC_DISMISSED | PKEXEC_NOT_AUTHORIZED => Err(UpdateError::PermissionDeclined),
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
    fn prefers_apt_get_and_dnf() {
        let all = |_: &Path| true;
        let none = |_: &Path| false;
        let f = Path::new("/home/u/.M/updates/x.deb");
        assert_eq!(
            command(UpdateKind::LinuxDeb, f, &all).unwrap()[..4],
            ["pkexec", "/usr/bin/apt-get", "install", "-y"]
        );
        assert_eq!(
            command(UpdateKind::LinuxDeb, f, &none).unwrap()[..3],
            ["pkexec", "/usr/bin/dpkg", "-i"]
        );
        assert_eq!(
            command(UpdateKind::LinuxRpm, f, &all).unwrap()[..4],
            ["pkexec", "/usr/bin/dnf", "install", "-y"]
        );
        assert_eq!(
            command(UpdateKind::LinuxRpm, f, &none).unwrap()[..3],
            ["pkexec", "/usr/bin/rpm", "-U"]
        );
        assert_eq!(command(UpdateKind::LinuxDeb, f, &none).unwrap().len(), 4);
        assert!(command(UpdateKind::LinuxAppImage, f, &all).is_none());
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
            assert_eq!(runner.ran.lock()[0][0], "pkexec");
        }
    }
}
