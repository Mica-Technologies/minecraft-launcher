// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The Windows half of [`crate::pending_reboot`]: reading `PendingFileRenameOperations` raw and
//! running the elevated removal script (Java `readRawMultiString`, `runElevatedRemoval`).

use std::io;
use std::os::windows::process::CommandExt;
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

/// Runs `script` elevated (UAC), hidden, waiting up to five minutes. The script, with its list
/// of paths inside, travels in the command itself (`-EncodedCommand`), so the elevated side
/// reads nothing from a folder the user can write to. Returns the elevated script's exit code
/// ([`UAC_REFUSED`] when the prompt was refused).
pub fn run_elevated_removal(script: &str) -> Result<i32, String> {
    let powershell = system_powershell().ok_or_else(|| "System32".to_string())?;
    let outer = elevation_command(&powershell, script)?;
    run_elevated(&powershell, &outer).map_err(|e| e.to_string())
}

/// Longest outer command; Windows' own limit is 32767 characters.
pub(crate) const MAX_COMMAND_CHARS: usize = 30_000;

/// Windows PowerShell by its full path in System32 (from Windows itself), never looked up by
/// name.
pub(crate) fn system_powershell() -> Option<String> {
    let mut buf = [0u16; 512];
    // SAFETY: the buffer outlives the call and its length is passed.
    let n =
        unsafe { windows::Win32::System::SystemInformation::GetSystemDirectoryW(Some(&mut buf)) }
            as usize;
    if n == 0 || n >= buf.len() {
        return None;
    }
    let dir = std::path::PathBuf::from(String::from_utf16_lossy(&buf[..n]));
    Some(
        dir.join(r"WindowsPowerShell\v1.0\powershell.exe")
            .to_string_lossy()
            .into_owned(),
    )
}

/// PowerShell single-quoted string content: `'` doubled.
fn ps_quote(value: &str) -> String {
    value.replace('\'', "''")
}

/// The non-elevated command that starts `script` elevated and hidden, passed whole as an
/// encoded command, waits, and passes its exit code back (1223 when `Start-Process` throws,
/// i.e. the UAC prompt was refused). Refused when longer than [`MAX_COMMAND_CHARS`].
pub(crate) fn elevation_command(powershell: &str, script: &str) -> Result<String, String> {
    let outer = format!(
        "try {{ $p = Start-Process -FilePath '{}' -Verb RunAs -Wait -PassThru -WindowStyle Hidden \
         -ArgumentList '-NoProfile','-NonInteractive','-EncodedCommand','{}'; exit $p.ExitCode }} \
         catch {{ exit {UAC_REFUSED} }}",
        ps_quote(powershell),
        encode_command(script)
    );
    if outer.chars().count() > MAX_COMMAND_CHARS {
        return Err("Too many files to fix in one step".to_string());
    }
    Ok(outer)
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

fn run_elevated(powershell: &str, outer: &str) -> io::Result<i32> {
    let mut child = Command::new(powershell)
        .args(["-NoProfile", "-NonInteractive", "-Command"])
        .arg(outer)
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
    use std::path::Path;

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
    fn the_elevated_step_gets_its_script_inside_the_command() {
        let ps = r"C:\Win'dows\System32\WindowsPowerShell\v1.0\powershell.exe";
        let cmd = elevation_command(ps, "exit 0").unwrap();
        assert!(cmd.starts_with(r"try { $p = Start-Process -FilePath 'C:\Win''dows\System32\"));
        assert!(cmd.contains("-Verb RunAs -Wait -PassThru -WindowStyle Hidden"));
        assert!(cmd.contains(&format!(
            "'-NoProfile','-NonInteractive','-EncodedCommand','{}'",
            encode_command("exit 0")
        )));
        assert!(cmd.ends_with("catch { exit 1223 }"));
        assert!(elevation_command(ps, &"x".repeat(MAX_COMMAND_CHARS / 2)).is_err());
        let real = system_powershell().unwrap();
        assert!(
            real.to_ascii_lowercase()
                .ends_with(r"\system32\windowspowershell\v1.0\powershell.exe")
        );
        assert!(Path::new(&real).is_absolute());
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
