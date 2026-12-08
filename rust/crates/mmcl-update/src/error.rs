// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! What can go wrong while updating, and the message a user sees for it.

use mmcl_i18n::{t, tf};

/// An update failure. The current version always stays in place.
#[derive(Debug, thiserror::Error)]
pub enum UpdateError {
    /// A file operation failed.
    #[error("{0}")]
    Io(#[from] std::io::Error),
    /// The download (or the staged file) does not match the checksum the release gave.
    #[error("{name}: expected SHA-256 {expected}, found {actual}")]
    ChecksumMismatch {
        name: String,
        expected: String,
        actual: String,
    },
    /// The release gives no checksum for the file, so it cannot be checked.
    #[error("The release gives no checksum for {0}")]
    NoChecksum(String),
    /// The user dismissed the administrator prompt (Java `UpdateCancelledException`).
    #[error("The administrator password prompt was dismissed")]
    PermissionDeclined,
    /// The download was cancelled.
    #[error("The download was cancelled")]
    Cancelled,
    /// The download failed.
    #[error(transparent)]
    Download(mmcl_net::DownloadError),
    /// The update cannot be installed this way: the localization key and its one argument.
    #[error("{0} ({1})")]
    NotApplicable(&'static str, String),
}

impl From<mmcl_net::DownloadError> for UpdateError {
    fn from(e: mmcl_net::DownloadError) -> Self {
        if e.is_cancelled() {
            UpdateError::Cancelled
        } else {
            UpdateError::Download(e)
        }
    }
}

impl UpdateError {
    /// `true` for a checksum failure (the dialog has its own text for it).
    pub fn is_checksum(&self) -> bool {
        matches!(self, UpdateError::ChecksumMismatch { .. })
            || matches!(
                self,
                UpdateError::Download(mmcl_net::DownloadError::HashMismatch { .. })
            )
    }

    /// The text a user sees, localized (the `{0}` of `update.dialog.failed.body`).
    pub fn message(&self) -> String {
        match self {
            UpdateError::Io(e) => e.to_string(),
            UpdateError::ChecksumMismatch { .. } => {
                t!("update.dialog.failed.checksum").into_owned()
            }
            UpdateError::NoChecksum(name) => tf!("update.error.noChecksum", name.as_str()),
            UpdateError::PermissionDeclined => t!("update.dialog.failed.cancelled").into_owned(),
            // The network texts are whole sentences; the dialog's template adds its own period.
            UpdateError::Cancelled => t!("network.error.cancelled")
                .trim_end_matches('.')
                .to_string(),
            UpdateError::Download(e) => {
                if matches!(e, mmcl_net::DownloadError::HashMismatch { .. }) {
                    t!("update.dialog.failed.checksum").into_owned()
                } else {
                    t!(e.message_key()).trim_end_matches('.').to_string()
                }
            }
            UpdateError::NotApplicable(key, arg) => tf!(key, arg.as_str()),
        }
    }
}
