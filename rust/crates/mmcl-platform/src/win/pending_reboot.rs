// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The Windows half of [`crate::pending_reboot`]: reading `PendingFileRenameOperations` raw and
//! running the elevated removal script (Java `readRawMultiString`, `runElevatedRemoval`).

use std::io;
use std::os::windows::process::CommandExt;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use crate::pending_reboot::SESSION_MANAGER_KEY;

/// `HRESULT_FROM_WIN32(ERROR_FILE_NOT_FOUND)`: the value does not exist.
const HRESULT_FILE_NOT_FOUND: u32 = 0x8007_0002;

/// `CREATE_NO_WINDOW`: the outer PowerShell must not flash a console from a GUI process.
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// The exit code reported when the UAC prompt is refused (`ERROR_CANCELLED`).
pub const UAC_REFUSED: i32 = 1223;

/// How long to wait for the elevated fix.
const FIX_TIMEOUT: Duration = Duration::from_secs(5 * 60);

/// Reads a `REG_MULTI_SZ` value under `HKLM\`[`SESSION_MANAGER_KEY`] as raw characters,
/// terminators and empty entries included (`get_multi_string` would drop every delete's empty
/// target). `None` when the value does not exist or has another type. Needs read access only.
pub fn read_raw_multi_string(value: &str) -> Result<Option<String>, String> {
    let key = windows_registry::LOCAL_MACHINE
        .open(SESSION_MANAGER_KEY)
        .map_err(|e| format!("{SESSION_MANAGER_KEY}: {e}"))?;
    match key.get_value(value) {
        Ok(v) if v.ty() == windows_registry::Type::MultiString => {
            Ok(Some(String::from_utf16_lossy(v.as_wide())))
        }
        Ok(_) => Ok(None),
        Err(e) if e.code().0 as u32 == HRESULT_FILE_NOT_FOUND => Ok(None),
        Err(e) => Err(format!("{value}: {e}")),
    }
}

/// Writes `script` and the list of `paths` to a new temp folder and runs the script elevated
/// (UAC), hidden, waiting up to five minutes. The script backs up the original values beside
/// itself before changing them. Returns the elevated script's exit code ([`UAC_REFUSED`] when
/// the prompt was refused).
pub fn run_elevated_removal(paths: &[String], script: &str) -> Result<i32, String> {
    let work = std::env::temp_dir().join(format!("mmcl-pfro-{:016x}", rand::random::<u64>()));
    std::fs::create_dir_all(&work).map_err(|e| format!("{}: {e}", work.display()))?;
    let list = work.join("paths.txt");
    let script_file = work.join("remove-pending-deletes.ps1");
    let mut list_text = paths.join("\r\n");
    list_text.push_str("\r\n");
    std::fs::write(&list, list_text).map_err(|e| format!("{}: {e}", list.display()))?;
    std::fs::write(&script_file, script).map_err(|e| format!("{}: {e}", script_file.display()))?;
    run_elevated(&script_file, &list).map_err(|e| e.to_string())
}

/// PowerShell single-quoted string content: `'` doubled.
fn ps_quote(value: &str) -> String {
    value.replace('\'', "''")
}

/// The outer PowerShell command: starts the script elevated and hidden, waits, and passes its
/// exit code back (1223 when `Start-Process` throws, i.e. the UAC prompt was refused).
pub(crate) fn launcher_command(script: &Path, list: &Path) -> String {
    let inner = format!(
        "'-NoProfile','-ExecutionPolicy','Bypass','-File','\"{}\"','\"{}\"'",
        ps_quote(&script.to_string_lossy()),
        ps_quote(&list.to_string_lossy())
    );
    format!(
        "try {{ $p = Start-Process powershell.exe -Verb RunAs -Wait -PassThru -WindowStyle Hidden \
         -ArgumentList {inner}; exit $p.ExitCode }} catch {{ exit {UAC_REFUSED} }}"
    )
}

/// `-EncodedCommand` form of `command`: base64 of its UTF-16LE bytes. Avoids every layer of
/// command-line quoting between this process and PowerShell's parser.
pub(crate) fn encode_command(command: &str) -> String {
    let bytes: Vec<u8> = command.encode_utf16().flat_map(u16::to_le_bytes).collect();
    base64(&bytes)
}

/// Standard base64 with padding.
fn base64(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b = [
            chunk[0],
            chunk.get(1).copied().unwrap_or(0),
            chunk.get(2).copied().unwrap_or(0),
        ];
        let n = (u32::from(b[0]) << 16) | (u32::from(b[1]) << 8) | u32::from(b[2]);
        out.push(ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            ALPHABET[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            ALPHABET[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

fn run_elevated(script: &Path, list: &Path) -> io::Result<i32> {
    let mut child = Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-EncodedCommand"])
        .arg(encode_command(&launcher_command(script, list)))
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()?;
    let deadline = Instant::now() + FIX_TIMEOUT;
    loop {
        if let Some(status) = child.try_wait()? {
            return Ok(status.code().unwrap_or(-1));
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "timed out waiting for the elevated fix",
            ));
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_matches_the_standard_alphabet_and_padding() {
        assert_eq!(base64(b""), "");
        assert_eq!(base64(b"f"), "Zg==");
        assert_eq!(base64(b"fo"), "Zm8=");
        assert_eq!(base64(b"foo"), "Zm9v");
        assert_eq!(base64(b"foobar"), "Zm9vYmFy");
        // PowerShell's own example: "dir" as UTF-16LE.
        assert_eq!(encode_command("dir"), "ZABpAHIA");
    }

    #[test]
    fn launcher_command_quotes_paths_and_maps_a_refused_prompt() {
        let cmd = launcher_command(
            Path::new(r"C:\Users\O'Neil\AppData\Local\Temp\mmcl-pfro-1\remove-pending-deletes.ps1"),
            Path::new(r"C:\Users\O'Neil\AppData\Local\Temp\mmcl-pfro-1\paths.txt"),
        );
        assert!(cmd.contains("-Verb RunAs -Wait -PassThru -WindowStyle Hidden"));
        assert!(cmd.contains(r#"'"C:\Users\O''Neil\AppData\Local\Temp\mmcl-pfro-1\paths.txt"'"#));
        assert!(cmd.contains("'-ExecutionPolicy','Bypass','-File'"));
        assert!(cmd.ends_with("catch { exit 1223 }"));
    }

    /// Reads the real values (read-only): never fails on a normal machine, whatever is queued.
    #[test]
    fn reading_the_live_values_does_not_fail() {
        for name in crate::pending_reboot::PENDING_VALUES {
            assert!(read_raw_multi_string(name).is_ok());
        }
        assert_eq!(read_raw_multi_string("MmclNoSuchValue"), Ok(None));
    }
}
