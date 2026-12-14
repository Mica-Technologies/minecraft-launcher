// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! Keeps this process out of core dumps on Linux and macOS, so a crash never writes its memory
//! (sign-in tokens, the decrypted account store) to a core file another account or a crash
//! collector could read.
//!
//! - Linux: `prctl(PR_SET_DUMPABLE, 0)`. The flag goes back to 1 on `exec`, so the game and
//!   the other programs the launcher starts keep their normal core dumps.
//! - macOS and the other Unixes: `setrlimit(RLIMIT_CORE, 0/0)`. That limit is inherited by
//!   child processes.
//! - Windows: nothing (no core files; crash dumps go through Windows Error Reporting).
//!
//! Best effort: a failure is returned for the caller to note, never a reason to stop.

use std::io;

/// Turns core dumps off for this process. Call before any token is loaded.
///
/// # Errors
/// The OS error when the call was refused (startup goes on either way).
pub fn disable() -> io::Result<()> {
    #[cfg(target_os = "linux")]
    {
        // SAFETY: prctl with PR_SET_DUMPABLE takes a plain integer argument.
        let r = unsafe { libc::prctl(libc::PR_SET_DUMPABLE, 0, 0, 0, 0) };
        if r != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
    #[cfg(all(unix, not(target_os = "linux")))]
    {
        let zero = libc::rlimit {
            rlim_cur: 0,
            rlim_max: 0,
        };
        // SAFETY: `zero` is a valid rlimit that outlives the call.
        let r = unsafe { libc::setrlimit(libc::RLIMIT_CORE, &zero) };
        if r != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(())
    }
    #[cfg(not(unix))]
    {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn disabling_never_fails_startup() {
        assert!(super::disable().is_ok());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn this_process_is_no_longer_dumpable() {
        super::disable().unwrap();
        // SAFETY: PR_GET_DUMPABLE takes no further arguments.
        assert_eq!(unsafe { libc::prctl(libc::PR_GET_DUMPABLE, 0, 0, 0, 0) }, 0);
    }

    #[cfg(all(unix, not(target_os = "linux")))]
    #[test]
    fn the_core_limit_is_zero() {
        super::disable().unwrap();
        let mut lim = libc::rlimit {
            rlim_cur: 1,
            rlim_max: 1,
        };
        // SAFETY: `lim` is writable and outlives the call.
        assert_eq!(unsafe { libc::getrlimit(libc::RLIMIT_CORE, &mut lim) }, 0);
        assert_eq!((lim.rlim_cur, lim.rlim_max), (0, 0));
    }
}
