// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Installs a macOS update (Java `MacUpdateInstaller`).
//!
//! A bundle the user can replace (dragged in from the DMG): while the launcher still runs, the
//! DMG is mounted and the new bundle copied with `ditto` beside the old one as a hidden
//! `.<name>.app.new`. A small helper script then waits for the launcher to exit, moves the old
//! bundle aside, moves the new one into its place (putting the old one back if that fails), and
//! opens it again: two renames in the same folder, so it is quick and never leaves a half-copied
//! bundle.
//!
//! A bundle the PKG installed as root: the helper waits for the launcher to exit and opens the
//! package in Installer, which asks for the administrator password; the user starts the launcher
//! again once it is done.
//!
//! The helper outlives the launcher, so it is a `/bin/sh` script ([`HELPER`]); every path
//! reaches it as a separate argument, never inside the script text. It appends what it did to
//! the given log file.

use std::io;
use std::path::{Path, PathBuf};

use crate::process::ProcessRunner;

/// The helper script. Modes:
///
/// ```text
/// swap <pid> <new bundle> <bundle> <previous> <relaunch 1|0> <log>
/// pkg  <pid> <package> <log>
/// ```
///
/// It waits up to five minutes for `pid` to exit, then deletes itself when done.
pub const HELPER: &str = r#"#!/bin/sh
# Finishes a Mica Minecraft Launcher update once the launcher has exited.
# Written by the launcher's update installer; deletes itself when done.
trap '' HUP
waitfor() {
    n=0
    while kill -0 "$1" 2>/dev/null; do
        sleep 0.5
        n=$((n + 1))
        if [ "$n" -gt 600 ]; then
            return 1
        fi
    done
    return 0
}
note() {
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$LOG"
}
mode="$1"
pid="$2"
case "$mode" in
swap)
    new="$3"; app="$4"; old="$5"; relaunch="$6"; LOG="$7"
    if ! waitfor "$pid"; then
        note "The launcher (process $pid) did not exit; the update was not installed"
        rm -rf "$new"
    else
        rm -rf "$old"
        if mv "$app" "$old"; then
            if mv "$new" "$app"; then
                rm -rf "$old"
                note "Installed the update into $app"
            else
                mv "$old" "$app"
                rm -rf "$new"
                note "Could not move the update into place; kept the current version"
            fi
        else
            rm -rf "$new"
            note "Could not move $app aside; the update was not installed"
        fi
    fi
    if [ "$relaunch" = 1 ]; then
        open "$app"
    fi
    ;;
pkg)
    pkg="$3"; LOG="$4"
    if ! waitfor "$pid"; then
        note "The launcher (process $pid) did not exit; the installer was not opened"
    elif open "$pkg"; then
        note "Opened the installer package $pkg"
    else
        note "Could not open the installer package $pkg"
    fi
    ;;
esac
rm -f "$0"
"#;

/// Where the new bundle waits beside the old one until the swap: `.<name>.app.new`.
pub fn incoming_for(bundle: &Path) -> PathBuf {
    hidden_sibling(bundle, "new")
}

/// Where the old bundle goes during the swap: `.<name>.app.previous`.
pub fn previous_for(bundle: &Path) -> PathBuf {
    hidden_sibling(bundle, "previous")
}

fn hidden_sibling(bundle: &Path, suffix: &str) -> PathBuf {
    let name = bundle
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_default();
    bundle.with_file_name(format!(".{name}.{suffix}"))
}

fn s(p: &Path) -> String {
    p.to_string_lossy().into_owned()
}

fn strings(parts: &[&str]) -> Vec<String> {
    parts.iter().map(|p| (*p).to_string()).collect()
}

/// `hdiutil` attaching a DMG read-only, unseen, at a chosen mount point.
pub fn attach_command(dmg: &Path, mount_point: &Path) -> Vec<String> {
    let mut c = strings(&[
        "/usr/bin/hdiutil",
        "attach",
        "-nobrowse",
        "-readonly",
        "-noautoopen",
        "-mountpoint",
    ]);
    c.push(s(mount_point));
    c.push(s(dmg));
    c
}

/// `hdiutil` detaching a mount point, forcing it if something still holds it.
pub fn detach_command(mount_point: &Path, force: bool) -> Vec<String> {
    let mut c = strings(&["/usr/bin/hdiutil", "detach"]);
    if force {
        c.push("-force".into());
    }
    c.push(s(mount_point));
    c
}

/// `ditto` copying a bundle with its attributes and signature intact.
pub fn ditto_command(from: &Path, to: &Path) -> Vec<String> {
    vec!["/usr/bin/ditto".into(), s(from), s(to)]
}

/// The helper's swap invocation.
pub fn swap_command(
    script: &Path,
    pid: u32,
    incoming: &Path,
    bundle: &Path,
    relaunch: bool,
    log: &Path,
) -> Vec<String> {
    vec![
        "/bin/sh".into(),
        s(script),
        "swap".into(),
        pid.to_string(),
        s(incoming),
        s(bundle),
        s(&previous_for(bundle)),
        if relaunch { "1" } else { "0" }.into(),
        s(log),
    ]
}

/// The helper's installer-package invocation.
pub fn pkg_command(script: &Path, pid: u32, pkg: &Path, log: &Path) -> Vec<String> {
    vec![
        "/bin/sh".into(),
        s(script),
        "pkg".into(),
        pid.to_string(),
        s(pkg),
        s(log),
    ]
}

/// The app in a mounted DMG: the one named like the installed bundle, else the only one.
///
/// # Errors
/// When there is none, or several and none matches.
pub fn find_app(mount_point: &Path, bundle_name: &str) -> io::Result<PathBuf> {
    let mut apps = Vec::new();
    for entry in std::fs::read_dir(mount_point)? {
        let path = entry?.path();
        if path.is_dir() && path.extension().is_some_and(|e| e == "app") {
            if path.file_name().is_some_and(|n| n == bundle_name) {
                return Ok(path);
            }
            apps.push(path);
        }
    }
    if apps.len() == 1 {
        Ok(apps.remove(0))
    } else {
        Err(io::Error::other(
            "The update's disk image does not hold one launcher app",
        ))
    }
}

/// A fresh temporary path with a unique name (`mmcl-update-<uuid><ext>`).
fn temp_path(ext: &str) -> PathBuf {
    std::env::temp_dir().join(format!("mmcl-update-{}{ext}", uuid::Uuid::new_v4()))
}

/// Copies the new bundle out of the staged DMG next to the installed one, ready for the swap.
///
/// # Errors
/// When the DMG cannot be mounted, holds no app, or the copy fails.
pub fn copy_from_dmg(dmg: &Path, bundle: &Path, runner: &dyn ProcessRunner) -> io::Result<PathBuf> {
    let incoming = incoming_for(bundle);
    delete_tree(&incoming)?;
    let mount_point = temp_path("");
    std::fs::create_dir_all(&mount_point)?;
    let result = (|| -> io::Result<PathBuf> {
        if runner.run(&attach_command(dmg, &mount_point))? != 0 {
            return Err(io::Error::other("Could not open the update's disk image"));
        }
        let copied = (|| -> io::Result<PathBuf> {
            let name = bundle
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            let app = find_app(&mount_point, &name)?;
            if runner.run(&ditto_command(&app, &incoming))? != 0 || !incoming.is_dir() {
                delete_tree(&incoming)?;
                return Err(io::Error::other(
                    "Could not copy the new version out of the disk image",
                ));
            }
            Ok(incoming.clone())
        })();
        if runner
            .run(&detach_command(&mount_point, false))
            .unwrap_or(1)
            != 0
        {
            let _ = runner.run(&detach_command(&mount_point, true));
        }
        copied
    })();
    // Still mounted after a forced detach: macOS removes it on the next restart.
    let _ = std::fs::remove_dir(&mount_point);
    result
}

/// Writes the helper script to a new temporary file (owner-only, executable).
///
/// # Errors
/// When it cannot be written.
pub fn write_helper() -> io::Result<PathBuf> {
    let script = temp_path(".sh");
    std::fs::write(&script, HELPER)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o700))?;
    }
    Ok(script)
}

/// Prepares a DMG update and starts the helper that swaps it in once the launcher has exited.
///
/// # Errors
/// When preparing or starting the helper fails; nothing was changed.
pub fn install_dmg(
    dmg: &Path,
    bundle: &Path,
    pid: u32,
    relaunch: bool,
    log: &Path,
    runner: &dyn ProcessRunner,
) -> io::Result<()> {
    let incoming = copy_from_dmg(dmg, bundle, runner)?;
    let started = write_helper().and_then(|script| {
        runner.start_detached(&swap_command(
            &script, pid, &incoming, bundle, relaunch, log,
        ))
    });
    if started.is_err() {
        let _ = delete_tree(&incoming);
    }
    started
}

/// Starts the helper that opens the staged installer package once the launcher has exited.
///
/// # Errors
/// When the helper cannot be started.
pub fn schedule_pkg(
    pkg: &Path,
    pid: u32,
    log: &Path,
    runner: &dyn ProcessRunner,
) -> io::Result<()> {
    let script = write_helper()?;
    runner.start_detached(&pkg_command(&script, pid, pkg, log))
}

/// Deletes a folder tree if there is one; symbolic links are removed, never followed.
pub fn delete_tree(root: &Path) -> io::Result<()> {
    match std::fs::symlink_metadata(root) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
        Ok(m) if m.is_dir() => std::fs::remove_dir_all(root),
        Ok(_) => std::fs::remove_file(root),
    }
}

/// Java `MacUpdateInstallerTest`.
#[cfg(test)]
mod tests {
    use super::*;
    use crate::process::FakeRunner;

    #[test]
    fn hidden_siblings() {
        let b = Path::new("/Applications/Mica Minecraft Launcher.app");
        assert_eq!(
            incoming_for(b),
            Path::new("/Applications/.Mica Minecraft Launcher.app.new")
        );
        assert_eq!(
            previous_for(b),
            Path::new("/Applications/.Mica Minecraft Launcher.app.previous")
        );
    }

    #[test]
    fn commands_keep_every_path_a_separate_argument() {
        let script = Path::new("/tmp/h.sh");
        let b = Path::new("/Applications/A b.app");
        let c = swap_command(script, 42, &incoming_for(b), b, true, Path::new("/l o g"));
        assert_eq!(c[0], "/bin/sh");
        assert_eq!(c[2], "swap");
        assert_eq!(c[3], "42");
        assert_eq!(c[5], "/Applications/A b.app");
        assert_eq!(c[7], "1");
        assert_eq!(c[8], "/l o g");
        let p = pkg_command(script, 7, Path::new("/u/x.pkg"), Path::new("/l"));
        assert_eq!(p[2..], ["pkg", "7", "/u/x.pkg", "/l"]);
        assert_eq!(
            detach_command(Path::new("/m"), true),
            ["/usr/bin/hdiutil", "detach", "-force", "/m"]
        );
        let a = attach_command(Path::new("/d.dmg"), Path::new("/m"));
        assert_eq!(a.last().unwrap(), "/d.dmg");
        assert!(a.contains(&"-readonly".to_string()));
    }

    #[test]
    fn helper_script_has_both_modes() {
        assert!(HELPER.starts_with("#!/bin/sh\n"));
        assert!(HELPER.contains("swap)"));
        assert!(HELPER.contains("pkg)"));
        assert!(HELPER.contains("printf '%s %s\\n'"));
        assert!(HELPER.trim_end().ends_with("rm -f \"$0\""));
    }

    #[test]
    fn finds_the_matching_or_only_app() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::create_dir(dir.path().join("Other.app")).unwrap();
        assert_eq!(
            find_app(dir.path(), "Mica.app").unwrap(),
            dir.path().join("Other.app")
        );
        std::fs::create_dir(dir.path().join("Mica.app")).unwrap();
        assert_eq!(
            find_app(dir.path(), "Mica.app").unwrap(),
            dir.path().join("Mica.app")
        );
        assert!(find_app(dir.path(), "Third.app").is_err());
    }

    #[test]
    fn a_dmg_that_does_not_mount_changes_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let bundle = dir.path().join("Mica.app");
        std::fs::create_dir(&bundle).unwrap();
        let runner = FakeRunner {
            code: 1,
            ..FakeRunner::default()
        };
        assert!(copy_from_dmg(Path::new("/x.dmg"), &bundle, &runner).is_err());
        assert_eq!(runner.ran.lock().len(), 1);
        assert!(runner.started.lock().is_empty());
        assert!(!incoming_for(&bundle).exists());
    }

    #[test]
    fn delete_tree_handles_missing_files_and_folders() {
        let dir = tempfile::tempdir().unwrap();
        delete_tree(&dir.path().join("missing")).unwrap();
        let tree = dir.path().join("a");
        std::fs::create_dir_all(tree.join("b")).unwrap();
        std::fs::write(tree.join("b/c"), b"x").unwrap();
        delete_tree(&tree).unwrap();
        assert!(!tree.exists());
    }
}
