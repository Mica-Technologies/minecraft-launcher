// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Connect to Discord only when its pipe or socket belongs to this account (Java
//! `DiscordEndpointCheck`).
//!
//! Before Rich Presence connects, every Discord IPC endpoint the transport would try is
//! checked: on Windows the pipe's server process must run as the current user (same token user
//! SID); elsewhere the socket must be owned by the current effective uid. An endpoint whose
//! owner cannot be read is not trusted. A missing endpoint is fine: there is nothing to connect
//! to.

use std::io;

/// The first endpoint the transport would try that exists but does not belong to this account
/// (or whose owner cannot be told), or `None` when every existing one is this account's.
pub fn first_foreign_endpoint() -> Option<String> {
    #[cfg(windows)]
    {
        for name in crate::transport::windows_pipe_candidates() {
            if !windows_pipe_is_ours(&name).unwrap_or(false) {
                return Some(name);
            }
        }
        None
    }
    #[cfg(unix)]
    {
        for path in crate::transport::unix_socket_candidates(|k| std::env::var(k).ok()) {
            if !unix_socket_is_ours(&path).unwrap_or(false) {
                return Some(path.display().to_string());
            }
        }
        None
    }
    #[cfg(not(any(windows, unix)))]
    {
        None
    }
}

/// Whether a socket path is absent or owned by this account's effective uid. Links are not
/// followed.
///
/// # Errors
/// When the path's owner cannot be read.
#[cfg(unix)]
pub fn unix_socket_is_ours(socket: &std::path::Path) -> io::Result<bool> {
    use std::os::unix::fs::MetadataExt;
    match std::fs::symlink_metadata(socket) {
        Ok(m) => {
            // SAFETY: geteuid has no preconditions and cannot fail.
            let me = unsafe { libc::geteuid() };
            Ok(m.uid() == me)
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(true),
        Err(e) => Err(e),
    }
}

/// Whether a named pipe is absent or served by a process running as this account. The pipe is
/// only opened and closed: nothing is sent.
///
/// # Errors
/// When the server's account cannot be read.
#[cfg(windows)]
pub fn windows_pipe_is_ours(pipe: &str) -> io::Result<bool> {
    use windows_sys::Win32::Foundation::{
        CloseHandle, GENERIC_READ, GENERIC_WRITE, HANDLE, INVALID_HANDLE_VALUE,
    };
    use windows_sys::Win32::Storage::FileSystem::{CreateFileW, OPEN_EXISTING};
    use windows_sys::Win32::System::Pipes::GetNamedPipeServerProcessId;
    use windows_sys::Win32::System::Threading::{
        GetCurrentProcess, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION,
    };

    struct Owned(HANDLE);
    impl Drop for Owned {
        fn drop(&mut self) {
            // SAFETY: the handle was opened by this module and is closed once.
            unsafe { CloseHandle(self.0) };
        }
    }

    let wide: Vec<u16> = pipe.encode_utf16().chain(std::iter::once(0)).collect();
    // SAFETY: `wide` is NUL-terminated and outlives the call; no security attributes or
    // template handle are passed.
    let handle = unsafe {
        CreateFileW(
            wide.as_ptr(),
            GENERIC_READ | GENERIC_WRITE,
            0,
            std::ptr::null(),
            OPEN_EXISTING,
            0,
            std::ptr::null_mut(),
        )
    };
    if handle == INVALID_HANDLE_VALUE {
        // No such pipe. Busy (every instance taken) counts as absent too: the transport cannot
        // connect to it either.
        return Ok(true);
    }
    let pipe_handle = Owned(handle);
    let mut pid: u32 = 0;
    // SAFETY: a valid pipe handle and a writable u32.
    if unsafe { GetNamedPipeServerProcessId(pipe_handle.0, &mut pid) } == 0 {
        return Err(io::Error::last_os_error());
    }
    drop(pipe_handle);
    // SAFETY: plain call; a null result is checked.
    let process = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid) };
    if process.is_null() {
        return Err(io::Error::last_os_error());
    }
    let process = Owned(process);
    let theirs = token_user_sid(process.0)?;
    // SAFETY: the pseudo handle of the current process needs no closing.
    let ours = token_user_sid(unsafe { GetCurrentProcess() })?;
    Ok(theirs == ours)
}

/// The user SID of a process's token, as its raw bytes.
#[cfg(windows)]
fn token_user_sid(process: windows_sys::Win32::Foundation::HANDLE) -> io::Result<Vec<u8>> {
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
    use windows_sys::Win32::Security::{
        GetLengthSid, GetTokenInformation, TOKEN_QUERY, TOKEN_USER, TokenUser,
    };
    use windows_sys::Win32::System::Threading::OpenProcessToken;

    let mut token: HANDLE = std::ptr::null_mut();
    // SAFETY: `process` is a valid process handle; `token` is writable.
    if unsafe { OpenProcessToken(process, TOKEN_QUERY, &mut token) } == 0 {
        return Err(io::Error::last_os_error());
    }
    let result = (|| {
        let mut len: u32 = 0;
        // SAFETY: a size query with no buffer.
        unsafe { GetTokenInformation(token, TokenUser, std::ptr::null_mut(), 0, &mut len) };
        if len == 0 {
            return Err(io::Error::last_os_error());
        }
        // u64 storage keeps the TOKEN_USER header aligned.
        let mut buf = vec![0u64; (len as usize).div_ceil(8)];
        // SAFETY: `buf` holds at least `len` bytes.
        if unsafe { GetTokenInformation(token, TokenUser, buf.as_mut_ptr().cast(), len, &mut len) }
            == 0
        {
            return Err(io::Error::last_os_error());
        }
        // SAFETY: the call filled `buf` with a TOKEN_USER whose SID points inside `buf`.
        let sid = unsafe { (*(buf.as_ptr().cast::<TOKEN_USER>())).User.Sid };
        // SAFETY: `sid` is a valid SID inside `buf`, which is still alive.
        let sid_len = unsafe { GetLengthSid(sid) } as usize;
        // SAFETY: the SID is `sid_len` bytes long.
        Ok(unsafe { std::slice::from_raw_parts(sid.cast::<u8>(), sid_len) }.to_vec())
    })();
    // SAFETY: the token was opened above and is closed once.
    unsafe { CloseHandle(token) };
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(windows)]
    #[test]
    fn a_pipe_served_by_this_account_is_accepted() {
        use windows_sys::Win32::Foundation::{CloseHandle, INVALID_HANDLE_VALUE};
        use windows_sys::Win32::Storage::FileSystem::PIPE_ACCESS_DUPLEX;
        use windows_sys::Win32::System::Pipes::{CreateNamedPipeW, PIPE_TYPE_BYTE, PIPE_WAIT};
        let name = format!(r"\\.\pipe\mmcl-endpoint-test-{}", uuid::Uuid::new_v4());
        let wide: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
        // SAFETY: `wide` is NUL-terminated; default security.
        let server = unsafe {
            CreateNamedPipeW(
                wide.as_ptr(),
                PIPE_ACCESS_DUPLEX,
                PIPE_TYPE_BYTE | PIPE_WAIT,
                1,
                4096,
                4096,
                0,
                std::ptr::null(),
            )
        };
        assert_ne!(server, INVALID_HANDLE_VALUE);
        let ours = windows_pipe_is_ours(&name);
        // SAFETY: created above, closed once.
        unsafe { CloseHandle(server) };
        assert!(ours.unwrap());
    }

    #[cfg(windows)]
    #[test]
    fn a_missing_pipe_is_not_a_threat() {
        let name = format!(r"\\.\pipe\mmcl-missing-{}", uuid::Uuid::new_v4());
        assert!(windows_pipe_is_ours(&name).unwrap());
    }

    #[cfg(unix)]
    #[test]
    fn a_socket_this_account_created_is_accepted() {
        let dir = tempfile::tempdir().unwrap();
        let socket = dir.path().join("discord-ipc-0");
        std::fs::write(&socket, b"").unwrap();
        assert!(unix_socket_is_ours(&socket).unwrap());
        assert!(unix_socket_is_ours(&dir.path().join("discord-ipc-1")).unwrap());
    }

    /// Manual check against a running Discord: `cargo test -p mmcl-discord -- --ignored`.
    /// Opens and closes the real pipe; sends nothing.
    #[cfg(windows)]
    #[test]
    #[ignore = "needs a running Discord"]
    fn a_running_discord_is_ours() {
        assert!(windows_pipe_is_ours(r"\\.\pipe\discord-ipc-0").unwrap());
        assert_eq!(first_foreign_endpoint(), None);
    }
}
