// Copyright (c) Mica Technologies. Licensed under the GNU GPL v3.

//! The single-instance lock and its IPC (`SingleInstanceLock`, `WindowsForeground`).
//!
//! The lock is a TCP listener on `127.0.0.1:<port>` (this identity's
//! [`single_instance_port`](mmcl_core::AppIdentity::single_instance_port): 47821, dev 47822,
//! the Java launcher's ports; the side-by-side build uses 47831/47832). The OS frees the port
//! on any exit, so there are no stale lock files. On Windows the socket is bound with
//! `SO_EXCLUSIVEADDRUSE` like Java's `ServerSocket`, so no other process can co-bind with
//! `SO_REUSEADDR`.
//!
//! The wire format is exactly the Java launcher's (`SingleInstanceLock`, 2026.12.14), so a Java
//! and a Rust launcher on one machine hand off to each other. Every line is UTF-8 ended by
//! `\n`. A second launch forwards its request (`mmcl://open` for a plain launch, or a deep link)
//! to the holder. The shared secret is a token of 32 random bytes in lowercase hex (no line
//! break) that the holder wrote to `<client data folder>/config/single-instance.token`
//! (owner-only). Before sending anything else, the second launch makes whatever listens on the
//! port prove it holds that token:
//!
//! 1. second launch: `PROVE <nonce>` (32 random bytes, 64 lowercase hex characters);
//! 2. holder: `PROOF <hex(HMAC-SHA256(key = token, msg = "mmcl-single-instance-proof-v1|" + nonce))>`
//!    in lowercase, or `REJECTED` for a nonce that is not 64 lowercase hex characters (and a
//!    launcher from before the proof reads the `PROVE` line as a wrong token: `REJECTED` too);
//! 3. only when the proof checks out: `<token>\n<payload>\n`, line breaks in the payload
//!    replaced by spaces;
//! 4. holder: `OK WINDOW`, `OK NOWINDOW` or `REJECTED` (wrong token); nothing for a blank
//!    payload. While its UI thread has stopped answering (the app's watchdog, through
//!    [`set_unresponsive_probe`]) it answers `OK HUNG <pid>` instead and acts on nothing, so
//!    the second launch can offer to end it (utilities-platform §6.17).
//!
//! A listener that cannot prove it ([`ForwardResult::NotVerified`], Java's `UNREACHABLE`) gets
//! neither the token nor the payload, and nothing it says is believed: a program that took the
//! port while no launcher ran cannot read deep links or have a process of its choosing offered
//! for ending. The holder still takes the old `<token>\n<payload>\n` form from a launcher from
//! before the proof. There is no other message (no ping).
//!
//! The holder acts on `mmcl://` payloads; this launcher also opens a `file:` URL payload (a
//! `.mmcjson` a second launch was opened with), which a Java holder logs and ignores.
//!
//! **Guard (issue #92):** a second launch whose request was not delivered must tell the user
//! why ([`ForwardResult::user_message_key`]) instead of exiting silently.

use std::io::{self, BufRead, BufReader, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use parking_lot::Mutex;
use rand::RngCore;
use socket2::{Domain, Protocol, Socket, Type};

use crate::host::{self, PlatformHost};

/// Read timeout on both ends of the IPC.
pub const IPC_TIMEOUT: Duration = Duration::from_secs(2);

/// Longest line read from a hand-off connection (8 KiB); a longer one ends the connection.
pub const MAX_LINE_BYTES: usize = 8 * 1024;

/// Longest a hand-off connection may take in all, however slowly it sends.
pub const CONNECTION_DEADLINE: Duration = Duration::from_secs(3);

/// Hand-off connections handled at once; more are closed straight away.
pub const MAX_CONNECTIONS: usize = 8;

/// Hand-off connections being handled now.
static OPEN_CONNECTIONS: AtomicUsize = AtomicUsize::new(0);

/// Listen backlog of the lock socket.
pub const BACKLOG: i32 = 8;

/// The payload a plain second launch sends.
pub const OPEN_PAYLOAD: &str = "mmcl://open";

const REPLY_OK: &str = "OK";
const REPLY_WINDOW: &str = "WINDOW";
const REPLY_NO_WINDOW: &str = "NOWINDOW";
const REPLY_REJECTED: &str = "REJECTED";
/// First word of a second launch's opening line, followed by a space and its nonce (Java
/// `PROVE`).
const PROVE: &str = "PROVE";
/// First word of the holder's answer to `PROVE`, followed by its proof (Java `PROOF`).
const PROOF: &str = "PROOF";
/// The fixed label in front of the nonce in the proven message (Java `PROOF_LABEL`), bound into
/// every proof so it cannot be reused by another protocol keyed on the same token.
const PROOF_LABEL: &str = "mmcl-single-instance-proof-v1|";
/// Characters in a nonce: 32 random bytes as lowercase hex.
const NONCE_HEX_LEN: usize = 64;
/// Second word of the reply: the holder's windows have stopped responding. A third word gives
/// its process id. Launchers from before this word read the three-word reply as unconfirmed.
const REPLY_HUNG: &str = "HUNG";

/// Whether the UI is frozen, as the holder reports it to a second launch.
pub type UnresponsiveProbe = Arc<dyn Fn() -> bool + Send + Sync>;

/// The process-wide probe, installed by the app's UI watchdog.
static UNRESPONSIVE_PROBE: parking_lot::RwLock<Option<UnresponsiveProbe>> =
    parking_lot::RwLock::new(None);

/// Installs the process-wide probe the holder asks before answering a second launch. It must
/// answer at once from any thread (read atomics, never wait on the UI thread).
pub fn set_unresponsive_probe(probe: fn() -> bool) {
    let probe: UnresponsiveProbe = Arc::new(probe);
    *UNRESPONSIVE_PROBE.write() = Some(probe);
}

fn global_probe() -> Option<UnresponsiveProbe> {
    UNRESPONSIVE_PROBE.read().clone()
}

/// How the accept loop polls for shutdown.
const ACCEPT_POLL: Duration = Duration::from_millis(50);

/// What happened to a forwarded request.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ForwardResult {
    /// The holder accepted it and has a window.
    Delivered,
    /// The holder accepted it but its window has not opened yet.
    DeliveredNoWindow,
    /// The holder hung up without replying (an older launcher) or replied something unknown.
    Unconfirmed,
    /// No token file: nothing to authenticate with.
    NoToken,
    /// Nothing answered on the port, or it stayed silent past the timeout.
    Unreachable,
    /// The holder refused the token (a stale token file), or a launcher from before the proof
    /// refused the opening line.
    Rejected,
    /// The holder took the connection, but its windows have stopped responding, so it cannot
    /// act on the request. Carries its process id when the reply named a valid one.
    HolderNotResponding(Option<u32>),
    /// What listens on the port did not prove it holds the token: it is not this launcher, so
    /// nothing was sent to it and nothing it said is acted on.
    NotVerified,
}

impl ForwardResult {
    /// `true` when the second launch may exit quietly: `Delivered` and `Unconfirmed`.
    pub fn delivered(self) -> bool {
        matches!(self, ForwardResult::Delivered | ForwardResult::Unconfirmed)
    }

    /// The localization key of the message a second launch shows for a result that was not
    /// delivered, or `None` when it was. For a frozen holder this is the message shown when it
    /// could not be ended (the question that offers to end it comes first).
    pub fn user_message_key(self) -> Option<&'static str> {
        match self {
            ForwardResult::Delivered | ForwardResult::Unconfirmed => None,
            ForwardResult::DeliveredNoWindow => Some("startup.alreadyRunning.noWindow"),
            ForwardResult::NoToken
            | ForwardResult::Unreachable
            | ForwardResult::Rejected
            | ForwardResult::NotVerified => Some("startup.alreadyRunning.unreachable"),
            ForwardResult::HolderNotResponding(_) => Some("startup.alreadyRunning.couldNotEnd"),
        }
    }
}

/// The process id in an `OK HUNG <pid>` reply: `None` when the reply is not a well-formed hung
/// reply or the id is not a positive integer that fits in `u32`.
pub fn parse_hung_pid(reply: Option<&str>) -> Option<u32> {
    let words: Vec<&str> = reply?.trim().split(' ').collect();
    if words.len() != 3 || words[0] != REPLY_OK || words[1] != REPLY_HUNG {
        return None;
    }
    let pid: i64 = words[2].parse().ok()?;
    u32::try_from(pid).ok().filter(|p| *p > 0)
}

/// Interprets the holder's one-line reply (`None` = hang-up without a reply).
pub fn parse_reply(reply: Option<&str>) -> ForwardResult {
    let Some(reply) = reply else {
        return ForwardResult::Unconfirmed;
    };
    let words: Vec<&str> = reply.trim().split(' ').collect();
    if words.len() == 1 && words[0] == REPLY_REJECTED {
        return ForwardResult::Rejected;
    }
    if words.len() == 3 && words[0] == REPLY_OK && words[1] == REPLY_HUNG {
        return ForwardResult::HolderNotResponding(parse_hung_pid(Some(reply)));
    }
    if words.len() == 2 && words[0] == REPLY_OK {
        return if words[1] == REPLY_NO_WINDOW {
            ForwardResult::DeliveredNoWindow
        } else {
            ForwardResult::Delivered
        };
    }
    ForwardResult::Unconfirmed
}

/// Constant-time comparison of two tokens over their UTF-8 bytes. `None` on either side is
/// never equal. Case-sensitive.
pub fn slow_equals(a: Option<&str>, b: Option<&str>) -> bool {
    let (Some(a), Some(b)) = (a, b) else {
        return false;
    };
    let (a, b) = (a.as_bytes(), b.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b) {
        diff |= x ^ y;
    }
    diff == 0
}

/// The proof that a holder knows `token`, for a second launch's `nonce` (Java `proofFor`):
/// lowercase hex of HMAC-SHA256 keyed with the token's UTF-8 bytes over
/// `"mmcl-single-instance-proof-v1|" + nonce`.
pub fn hand_off_proof(token: &str, nonce: &str) -> String {
    let msg = format!("{PROOF_LABEL}{nonce}");
    mmcl_util::hash::hmac_sha256_hex(token.as_bytes(), msg.as_bytes())
}

/// Whether `s` is a well-formed nonce: exactly 64 lowercase hex characters (Java checks
/// `[0-9a-f]{64}`).
pub fn is_nonce(s: &str) -> bool {
    s.len() == NONCE_HEX_LEN && s.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// Whether `reply` is `PROOF <p>` with the right proof for `nonce` under `token` (Java
/// `isValidProof`): the trimmed reply split at single spaces must be exactly those two words,
/// and the proof must equal the expected lowercase hex (constant time, case-sensitive).
/// Anything else, an empty token included, is not.
pub fn proof_is_valid(token: &str, nonce: &str, reply: Option<&str>) -> bool {
    let Some(reply) = reply else {
        return false;
    };
    let words: Vec<&str> = reply.trim().split(' ').collect();
    words.len() == 2
        && words[0] == PROOF
        && !token.is_empty()
        && slow_equals(Some(&hand_off_proof(token, nonce)), Some(words[1]))
}

/// A fresh IPC token: 32 random bytes as lowercase hex.
pub fn new_token() -> String {
    let mut bytes = [0u8; 32];
    rand::rng().fill_bytes(&mut bytes);
    hex::encode(bytes)
}

struct Held {
    port: u16,
    stop: Arc<AtomicBool>,
    accept: Option<JoinHandle<()>>,
    token: Arc<str>,
}

/// One single-instance lock: a port and a token file. The process-wide lock is
/// [`SingleInstance::global`]; tests make their own on an ephemeral port.
pub struct SingleInstance {
    port: u16,
    token_file: PathBuf,
    host_override: Option<Arc<dyn PlatformHost>>,
    probe_override: Option<UnresponsiveProbe>,
    held: Mutex<Option<Held>>,
    last_failure: Mutex<Option<io::Error>>,
}

impl SingleInstance {
    /// A lock on `port` (0 picks an ephemeral port, for tests) with its token at `token_file`.
    pub fn new(port: u16, token_file: impl Into<PathBuf>) -> Self {
        SingleInstance {
            port,
            token_file: token_file.into(),
            host_override: None,
            probe_override: None,
            held: Mutex::new(None),
            last_failure: Mutex::new(None),
        }
    }

    /// Uses `host` for incoming requests instead of the global [`host::host`].
    pub fn with_host(mut self, host: Arc<dyn PlatformHost>) -> Self {
        self.host_override = Some(host);
        self
    }

    /// Asks `probe` whether the UI is frozen instead of the probe installed with
    /// [`set_unresponsive_probe`].
    pub fn with_unresponsive_probe(mut self, probe: UnresponsiveProbe) -> Self {
        self.probe_override = Some(probe);
        self
    }

    /// The process-wide lock for this identity: its port, and the token under the *client*
    /// config folder whatever the game mode (so a forwarder started from another working
    /// directory finds it).
    pub fn global() -> &'static SingleInstance {
        static GLOBAL: std::sync::OnceLock<SingleInstance> = std::sync::OnceLock::new();
        GLOBAL.get_or_init(|| {
            SingleInstance::new(
                mmcl_core::AppIdentity::current().single_instance_port,
                mmcl_core::DataPaths::single_instance_token_file(),
            )
        })
    }

    /// The token file.
    pub fn token_file(&self) -> &Path {
        &self.token_file
    }

    /// The port this lock listens on: the bound port while held (useful with port 0), else
    /// the configured one.
    pub fn port(&self) -> u16 {
        self.held.lock().as_ref().map_or(self.port, |h| h.port)
    }

    /// Whether this process holds the lock.
    pub fn is_held(&self) -> bool {
        self.held.lock().is_some()
    }

    /// Takes the lock. Idempotent: `true` when this process already holds it (the restart loop
    /// calls it again). On success writes the token and starts the accept thread. On failure
    /// keeps the error for [`last_acquire_failure`](Self::last_acquire_failure); on Windows an
    /// access error usually means a Hyper-V/WSL reserved port range.
    pub fn try_acquire(&self) -> bool {
        let mut held = self.held.lock();
        if held.is_some() {
            return true;
        }
        let listener = match bind_exclusive(self.port) {
            Ok(l) => l,
            Err(e) => {
                *self.last_failure.lock() = Some(e);
                return false;
            }
        };
        let port = listener.local_addr().map(|a| a.port()).unwrap_or(self.port);
        let token: Arc<str> = write_token(&self.token_file).into();
        let stop = Arc::new(AtomicBool::new(false));
        let accept = {
            let stop = stop.clone();
            let token = token.clone();
            let host_override = self.host_override.clone();
            let probe_override = self.probe_override.clone();
            std::thread::Builder::new()
                .name("single-instance-ipc".into())
                .spawn(move || accept_loop(listener, stop, token, host_override, probe_override))
        };
        let accept = match accept {
            Ok(h) => Some(h),
            Err(e) => {
                *self.last_failure.lock() = Some(e);
                let _ = std::fs::remove_file(&self.token_file);
                return false;
            }
        };
        tracing::debug!(
            "{}",
            mmcl_i18n::tf!("log.singleInstance.lockAcquired", port.to_string())
        );
        *held = Some(Held {
            port,
            stop,
            accept,
            token,
        });
        true
    }

    /// The bind error of the last failed [`try_acquire`](Self::try_acquire), as text.
    pub fn last_acquire_failure(&self) -> Option<String> {
        self.last_failure.lock().as_ref().map(|e| e.to_string())
    }

    /// The raw OS error kind of the last failed bind.
    pub fn last_acquire_failure_kind(&self) -> Option<io::ErrorKind> {
        self.last_failure.lock().as_ref().map(io::Error::kind)
    }

    /// Releases the lock: closes the listener (the accept loop ends and the port is free when
    /// this returns), forgets the token and deletes the token file.
    pub fn release(&self) {
        let held = self.held.lock().take();
        if let Some(mut h) = held {
            h.stop.store(true, Ordering::SeqCst);
            if let Some(t) = h.accept.take() {
                let _ = t.join();
            }
            drop(h.token);
            let _ = std::fs::remove_file(&self.token_file);
        }
    }

    /// Forwards `payload` to the process holding this lock. See [`ForwardResult`].
    pub fn forward(&self, payload: Option<&str>) -> ForwardResult {
        forward_to(self.port, &self.token_file, payload)
    }
}

/// Takes the process-wide lock ([`SingleInstance::try_acquire`]).
pub fn try_acquire() -> bool {
    SingleInstance::global().try_acquire()
}

/// Forwards `payload` to the running instance ([`SingleInstance::forward`]).
pub fn forward(payload: &str) -> ForwardResult {
    SingleInstance::global().forward(Some(payload))
}

/// Releases the process-wide lock.
pub fn release() {
    SingleInstance::global().release()
}

fn bind_exclusive(port: u16) -> io::Result<TcpListener> {
    let socket = Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP))?;
    #[cfg(windows)]
    crate::win::set_exclusive_addr_use(&socket)?;
    let addr = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port));
    socket.bind(&addr.into())?;
    socket.listen(BACKLOG)?;
    let listener: TcpListener = socket.into();
    listener.set_nonblocking(true)?;
    Ok(listener)
}

fn write_token(file: &Path) -> String {
    let token = new_token();
    mmcl_log::redact::register_secret(&token);
    let write = || -> io::Result<()> {
        if let Some(parent) = file.parent() {
            std::fs::create_dir_all(parent)?;
        }
        // Owner-only from the moment it exists; whatever was at the path is replaced.
        let mut f = mmcl_core::fsx::create_owner_only(file)?;
        std::io::Write::write_all(&mut f, token.as_bytes())?;
        Ok(())
    };
    if let Err(e) = write() {
        tracing::warn!(
            "{}",
            mmcl_i18n::tf!(
                "log.singleInstance.tokenPersistFailed",
                format!("{:?}", e.kind())
            )
        );
    }
    token
}

fn read_token(file: &Path) -> Option<String> {
    if !file.is_file() {
        return None;
    }
    let token = std::fs::read_to_string(file).ok()?.trim().to_string();
    mmcl_log::redact::register_secret(&token);
    Some(token)
}

fn accept_loop(
    listener: TcpListener,
    stop: Arc<AtomicBool>,
    token: Arc<str>,
    host_override: Option<Arc<dyn PlatformHost>>,
    probe_override: Option<UnresponsiveProbe>,
) {
    while !stop.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, _)) => {
                // At most MAX_CONNECTIONS at once: a flood of connections cannot pile up
                // handler threads.
                if OPEN_CONNECTIONS.fetch_add(1, Ordering::SeqCst) >= MAX_CONNECTIONS {
                    OPEN_CONNECTIONS.fetch_sub(1, Ordering::SeqCst);
                    drop(stream);
                    continue;
                }
                let token = token.clone();
                let host = host_override.clone();
                let probe = probe_override.clone();
                mmcl_util::tasks::spawn(move || {
                    crate::guard(|| {
                        handle_incoming(
                            stream,
                            &token,
                            host.or_else(host::host),
                            probe.or_else(global_probe),
                        )
                    });
                    OPEN_CONNECTIONS.fetch_sub(1, Ordering::SeqCst);
                });
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => std::thread::sleep(ACCEPT_POLL),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => {}
            Err(_) => break,
        }
    }
    // Dropping the listener closes the port.
}

fn handle_incoming(
    stream: TcpStream,
    expected: &str,
    host: Option<Arc<dyn PlatformHost>>,
    unresponsive: Option<UnresponsiveProbe>,
) {
    let _ = stream.set_nonblocking(false);
    let _ = stream.set_read_timeout(Some(IPC_TIMEOUT));
    let Ok(read_half) = stream.try_clone() else {
        return;
    };
    let mut reader = BufReader::new(read_half);
    let mut writer = stream;
    let deadline = Instant::now() + CONNECTION_DEADLINE;

    let first = read_capped_line(&mut reader, MAX_LINE_BYTES, deadline);
    // A second launch first asks for the proof that this process holds the token; one from
    // before the proof sends the token straight away. As in Java: the raw line must start with
    // `PROVE `, and the rest, trimmed, must be 64 lowercase hex characters.
    let prove = first
        .as_deref()
        .filter(|_| !expected.is_empty())
        .and_then(|l| l.strip_prefix(PROVE))
        .and_then(|l| l.strip_prefix(' '));
    let token_line = match prove {
        Some(rest) => {
            let nonce = rest.trim();
            if !is_nonce(nonce) {
                reply(&mut writer, REPLY_REJECTED);
                return;
            }
            reply(
                &mut writer,
                &format!("{PROOF} {}", hand_off_proof(expected, nonce)),
            );
            read_capped_line(&mut reader, MAX_LINE_BYTES, deadline)
        }
        None => first,
    };
    let token_ok = token_line
        .as_deref()
        .is_some_and(|t| !expected.is_empty() && slow_equals(Some(expected), Some(t.trim())));
    if !token_ok {
        tracing::warn!("{}", mmcl_i18n::t!("log.singleInstance.badToken"));
        reply(&mut writer, REPLY_REJECTED);
        return;
    }

    let Some(line) = read_capped_line(&mut reader, MAX_LINE_BYTES, deadline) else {
        return;
    };
    let line = line.trim();
    if line.is_empty() {
        return;
    }

    // A frozen launcher can't bring a window forward or act on a deep link. Say so, with this
    // process's id, so the second launch can offer to end it rather than exit silently and
    // leave the user with a launcher that never opens.
    if unresponsive.as_ref().is_some_and(|probe| probe()) {
        reply(
            &mut writer,
            &format!("{REPLY_OK} {REPLY_HUNG} {}", std::process::id()),
        );
        return;
    }

    let has_window = host.as_ref().is_some_and(|h| h.has_main_window());
    reply(
        &mut writer,
        &format!(
            "{REPLY_OK} {}",
            if has_window {
                REPLY_WINDOW
            } else {
                REPLY_NO_WINDOW
            }
        ),
    );

    if let Some(h) = &host {
        h.focus_window();
    }
    if mmcl_util::deeplink::is_launcher_uri(Some(line)) {
        tracing::debug!(
            "{}",
            mmcl_i18n::tf!("log.singleInstance.dispatchDeepLink", line)
        );
        if let Some(h) = &host {
            h.handle_deep_link(line);
        }
    } else if is_file_url(line) {
        // A file the other launch was opened with; the host opens only what it handles.
        if let Some(h) = &host {
            h.handle_opened_file(line);
        }
    } else {
        tracing::warn!(
            "{}",
            mmcl_i18n::tf!("log.singleInstance.unrecognizedPayload", line)
        );
    }
}

/// Whether a forwarded line is a `file:` URL (ASCII case-insensitive scheme).
pub fn is_file_url(line: &str) -> bool {
    line.get(..5)
        .is_some_and(|s| s.eq_ignore_ascii_case("file:"))
}

/// One line of at most `max` bytes, without its terminator, read before `deadline`. `None` at
/// EOF, on an error, for a longer line or once the deadline passes: a peer that sends without
/// end, or one byte at a time, cannot hold the connection.
pub fn read_capped_line(
    reader: &mut impl BufRead,
    max: usize,
    deadline: Instant,
) -> Option<String> {
    let mut line: Vec<u8> = Vec::new();
    loop {
        if Instant::now() > deadline {
            return None;
        }
        let available = match reader.fill_buf() {
            Ok(b) => b,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(_) => return None,
        };
        if available.is_empty() {
            break;
        }
        let (taken, done) = match available.iter().position(|b| *b == b'\n') {
            Some(pos) => (pos + 1, true),
            None => (available.len(), false),
        };
        let content = if done { taken - 1 } else { taken };
        if line.len() + content > max {
            return None;
        }
        line.extend_from_slice(&available[..content]);
        reader.consume(taken);
        if done {
            return Some(trim_cr(line));
        }
    }
    (!line.is_empty()).then(|| trim_cr(line))
}

fn trim_cr(mut line: Vec<u8>) -> String {
    if line.last() == Some(&b'\r') {
        line.pop();
    }
    String::from_utf8_lossy(&line).into_owned()
}

/// Writes one reply line. Errors are ignored: an older sender hangs up early, and its request
/// must still run.
fn reply(writer: &mut impl Write, line: &str) {
    let _ = writer.write_all(format!("{line}\n").as_bytes());
    let _ = writer.flush();
}

fn forward_to(port: u16, token_file: &Path, payload: Option<&str>) -> ForwardResult {
    let Some(payload) = payload else {
        return ForwardResult::Unreachable;
    };
    let token = match read_token(token_file) {
        Some(t) if !t.trim().is_empty() => t,
        _ => return ForwardResult::NoToken,
    };
    let safe_payload = payload.replace(['\n', '\r'], " ");

    // The holder runs in the background and could only flash its taskbar button; this process
    // was started by the user's click and may pass on the right to take the foreground.
    #[cfg(windows)]
    crate::win::allow_any_foreground();

    let addr = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port));
    let Ok(mut stream) = TcpStream::connect_timeout(&addr, IPC_TIMEOUT) else {
        return ForwardResult::Unreachable;
    };
    let _ = stream.set_read_timeout(Some(IPC_TIMEOUT));
    let Ok(read_half) = stream.try_clone() else {
        return ForwardResult::Unreachable;
    };
    let mut reader = BufReader::new(read_half.take(2 * MAX_LINE_BYTES as u64));

    // The listener proves it holds the token before it is sent anything else.
    let nonce = new_token();
    if stream
        .write_all(format!("{PROVE} {nonce}\n").as_bytes())
        .and_then(|_| stream.flush())
        .is_err()
    {
        return ForwardResult::Unreachable;
    }
    let answer = match read_reply_line(&mut reader) {
        Ok(a) => a,
        Err(r) => return r,
    };
    if answer.as_deref().map(str::trim) == Some(REPLY_REJECTED) {
        // A launcher from before the proof read the nonce as a wrong token.
        return ForwardResult::Rejected;
    }
    if !proof_is_valid(&token, &nonce, answer.as_deref()) {
        tracing::warn!("{}", mmcl_i18n::t!("log.singleInstance.proofFailed"));
        return ForwardResult::NotVerified;
    }

    if stream
        .write_all(format!("{token}\n{safe_payload}\n").as_bytes())
        .and_then(|_| stream.flush())
        .is_err()
    {
        return ForwardResult::Unreachable;
    }
    match read_reply_line(&mut reader) {
        Ok(reply) => parse_reply(reply.as_deref()),
        Err(r) => r,
    }
}

/// One reply line: `Ok(None)` when the peer hung up without one, `Err(Unreachable)` when it
/// stayed silent past the timeout (something that stays silent is not a launcher).
fn read_reply_line(reader: &mut impl BufRead) -> Result<Option<String>, ForwardResult> {
    let mut line = String::new();
    match reader.read_line(&mut line) {
        Ok(0) => Ok(None),
        Ok(_) => Ok(Some(line)),
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
            ) =>
        {
            Err(ForwardResult::Unreachable)
        }
        Err(_) => Ok(None),
    }
}

#[cfg(test)]
mod tests {
    use super::ForwardResult::*;
    use super::*;

    // ---- SingleInstanceLockReplyTest ----

    #[test]
    fn hand_off_lines_are_bounded_in_length_and_time() {
        let far = Instant::now() + Duration::from_secs(60);
        let mut r = io::Cursor::new(b"token\r\nmmcl://open\n".to_vec());
        assert_eq!(read_capped_line(&mut r, 64, far).as_deref(), Some("token"));
        assert_eq!(
            read_capped_line(&mut r, 64, far).as_deref(),
            Some("mmcl://open")
        );
        assert_eq!(read_capped_line(&mut r, 64, far), None);
        let mut r = io::Cursor::new(vec![b'a'; 65]);
        assert_eq!(read_capped_line(&mut r, 64, far), None, "too long");
        let mut r = io::Cursor::new(b"exactly8\n".to_vec());
        assert_eq!(
            read_capped_line(&mut r, 8, far).as_deref(),
            Some("exactly8")
        );
        let past = Instant::now() - Duration::from_millis(1);
        let mut r = io::Cursor::new(b"late\n".to_vec());
        assert_eq!(read_capped_line(&mut r, 64, past), None, "deadline passed");
    }

    #[test]
    fn a_holder_with_a_window_is_delivered() {
        assert_eq!(parse_reply(Some("OK WINDOW")), Delivered);
    }

    #[test]
    fn a_holder_without_a_window_is_reported() {
        assert_eq!(parse_reply(Some("OK NOWINDOW")), DeliveredNoWindow);
    }

    #[test]
    fn trailing_whitespace_is_tolerated() {
        assert_eq!(parse_reply(Some("OK NOWINDOW \r")), DeliveredNoWindow);
    }

    #[test]
    fn no_reply_means_an_older_launcher_and_counts_as_delivered() {
        assert_eq!(parse_reply(None), Unconfirmed);
        assert!(Unconfirmed.delivered());
    }

    #[test]
    fn a_rejected_token_is_reported_not_treated_as_delivered() {
        assert_eq!(parse_reply(Some("REJECTED")), Rejected);
        assert!(!Rejected.delivered());
    }

    #[test]
    fn an_unknown_reply_is_unconfirmed() {
        assert_eq!(parse_reply(Some("PROVE")), Unconfirmed);
        assert_eq!(parse_reply(Some("")), Unconfirmed);
    }

    #[test]
    fn only_delivered_results_let_the_second_launch_exit_quietly() {
        assert!(Delivered.delivered());
        assert!(!DeliveredNoWindow.delivered());
        assert!(!NoToken.delivered());
        assert!(!Unreachable.delivered());
        for r in [DeliveredNoWindow, NoToken, Unreachable, Rejected] {
            let key = r.user_message_key().unwrap();
            assert!(mmcl_i18n::contains(key), "{key}");
        }
        assert_eq!(Delivered.user_message_key(), None);
        assert!(!HolderNotResponding(Some(1)).delivered());
        assert!(!HolderNotResponding(None).delivered());
        let key = HolderNotResponding(Some(1)).user_message_key().unwrap();
        assert!(mmcl_i18n::contains(key), "{key}");
        assert!(!NotVerified.delivered());
        assert!(mmcl_i18n::contains(NotVerified.user_message_key().unwrap()));
        assert!(mmcl_i18n::contains("log.singleInstance.proofFailed"));
    }

    // ---- the holder's proof ----

    const TOKEN: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    /// A fixed nonce for the byte-exact tests.
    const NONCE: &str = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff";
    /// HMAC-SHA256(key = TOKEN, msg = "mmcl-single-instance-proof-v1|" + NONCE), computed outside
    /// this code base (Python `hmac.new(...).hexdigest()` and `openssl dgst -sha256 -hmac`
    /// agree): what Java's `proofFor(TOKEN, NONCE)` returns.
    const JAVA_PROOF: &str = "5a8ced1f23d417d94ef458ff78f9ac86f21f1d50d161f6886c3ca2687e12c03e";

    #[test]
    fn the_proof_matches_javas_proof_for() {
        assert_eq!(hand_off_proof(TOKEN, NONCE), JAVA_PROOF);
        assert!(is_nonce(NONCE));
        assert!(proof_is_valid(
            TOKEN,
            NONCE,
            Some(&format!("PROOF {JAVA_PROOF}\n"))
        ));
    }

    #[test]
    fn the_proof_is_checked_like_javas_is_valid_proof() {
        let nonce = NONCE;
        let p = hand_off_proof(TOKEN, nonce);
        assert!(proof_is_valid(
            TOKEN,
            nonce,
            Some(&format!("PROOF {p}\r\n"))
        ));
        // Java compares the hex case-sensitively, on exactly two words.
        assert!(!proof_is_valid(
            TOKEN,
            nonce,
            Some(&format!("PROOF {}", p.to_uppercase()))
        ));
        assert!(!proof_is_valid(TOKEN, nonce, Some(&format!("PROOF  {p}"))));
        assert!(!proof_is_valid(TOKEN, nonce, Some(&format!("PROOF {p} x"))));
        assert!(!proof_is_valid("other", nonce, Some(&format!("PROOF {p}"))));
        assert!(!proof_is_valid(
            TOKEN,
            &format!("ff{}", &nonce[2..]),
            Some(&format!("PROOF {p}"))
        ));
        assert!(!proof_is_valid(
            "",
            nonce,
            Some(&format!("PROOF {}", hand_off_proof("", nonce)))
        ));
        for bad in [
            None,
            Some(""),
            Some("OK WINDOW"),
            Some("PROOF"),
            Some(p.as_str()),
            Some("PROOFx"),
        ] {
            assert!(!proof_is_valid(TOKEN, nonce, bad), "{bad:?}");
        }
        assert!(is_nonce(&new_token()));
        assert!(!is_nonce("0011"));
        assert!(!is_nonce(&"a".repeat(32)), "Java takes exactly 64");
        assert!(!is_nonce(&"a".repeat(128)));
        assert!(!is_nonce(&"A".repeat(64)));
    }

    /// Reads one `\n`-ended line from a raw socket, line break included.
    fn raw_line(r: &mut impl BufRead) -> String {
        let mut line = String::new();
        r.read_line(&mut line).unwrap();
        line
    }

    #[test]
    fn as_holder_it_answers_javas_exact_bytes() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder {
            window: true,
            ..Default::default()
        });
        let lock = SingleInstance::new(0, dir.path().join("config").join("single-instance.token"))
            .with_host(rec.clone());
        assert!(lock.try_acquire());
        // The token file: 64 lowercase hex characters, no line break, as Java writes it.
        let token = std::fs::read_to_string(lock.token_file()).unwrap();
        assert_eq!(token.len(), 64);
        assert!(
            token
                .bytes()
                .all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
        );

        // What Java's forwardToRunningInstance sends, byte for byte.
        let s = TcpStream::connect(("127.0.0.1", lock.port())).unwrap();
        s.set_read_timeout(Some(IPC_TIMEOUT)).unwrap();
        let mut w = s.try_clone().unwrap();
        let mut r = BufReader::new(s);
        w.write_all(format!("PROVE {NONCE}\n").as_bytes()).unwrap();
        // The expected proof, built here from the message layout rather than hand_off_proof.
        let mut msg = b"mmcl-single-instance-proof-v1|".to_vec();
        msg.extend_from_slice(NONCE.as_bytes());
        let expected = hex::encode(mmcl_util::hash::hmac_sha256(token.as_bytes(), &msg));
        assert_eq!(raw_line(&mut r), format!("PROOF {expected}\n"));
        w.write_all(format!("{token}\nmmcl://play?name=Pack\n").as_bytes())
            .unwrap();
        assert_eq!(raw_line(&mut r), "OK WINDOW\n");
        assert!(wait_for(|| !rec.links.lock().is_empty()));
        assert_eq!(rec.links.lock()[0], "mmcl://play?name=Pack");

        // A nonce Java would refuse: REJECTED, and nothing else is read.
        for bad in [
            format!("PROVE {}\n", &NONCE[..32]),
            format!("PROVE {}\n", NONCE.to_uppercase()),
            format!(" PROVE {NONCE}\n"),
        ] {
            let s = TcpStream::connect(("127.0.0.1", lock.port())).unwrap();
            s.set_read_timeout(Some(IPC_TIMEOUT)).unwrap();
            let mut w = s.try_clone().unwrap();
            w.write_all(bad.as_bytes()).unwrap();
            assert_eq!(raw_line(&mut BufReader::new(s)), "REJECTED\n", "{bad:?}");
        }
        lock.release();
    }

    #[test]
    fn as_client_it_sends_javas_exact_bytes() {
        let dir = tempfile::tempdir().unwrap();
        let tok = dir.path().join("single-instance.token");
        std::fs::write(&tok, TOKEN).unwrap();
        // A scripted Java holder: proves itself the way SingleInstanceLock.handleIncoming does.
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let holder = std::thread::spawn(move || {
            let (s, _) = l.accept().unwrap();
            s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            let mut w = s.try_clone().unwrap();
            let mut r = BufReader::new(s);
            let first = raw_line(&mut r);
            let nonce = first
                .strip_prefix("PROVE ")
                .and_then(|n| n.strip_suffix('\n'))
                .unwrap()
                .to_string();
            let mut msg = b"mmcl-single-instance-proof-v1|".to_vec();
            msg.extend_from_slice(nonce.as_bytes());
            let proof = hex::encode(mmcl_util::hash::hmac_sha256(TOKEN.as_bytes(), &msg));
            w.write_all(format!("PROOF {proof}\n").as_bytes()).unwrap();
            let token = raw_line(&mut r);
            let payload = raw_line(&mut r);
            w.write_all(b"OK NOWINDOW\n").unwrap();
            (first, nonce, token, payload)
        });
        let result =
            SingleInstance::new(port, tok).forward(Some("mmcl://add?url=https://x/p.json\r\nX"));
        assert_eq!(result, DeliveredNoWindow);
        let (first, nonce, token, payload) = holder.join().unwrap();
        assert_eq!(first, format!("PROVE {nonce}\n"));
        assert!(is_nonce(&nonce), "{nonce}");
        assert_eq!(token, format!("{TOKEN}\n"));
        assert_eq!(payload, "mmcl://add?url=https://x/p.json  X\n");
    }

    /// A program on the port that does not hold the token: it records every byte it is sent
    /// and answers each line with `answer(line)`.
    fn impostor(answer: fn(&str) -> String) -> (u16, std::thread::JoinHandle<Vec<u8>>) {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = l.local_addr().unwrap().port();
        let h = std::thread::spawn(move || {
            let (s, _) = l.accept().unwrap();
            s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
            let mut w = s.try_clone().unwrap();
            let mut r = BufReader::new(s);
            let mut got = Vec::new();
            let mut line = String::new();
            while r.read_line(&mut line).is_ok_and(|n| n > 0) {
                got.extend_from_slice(line.as_bytes());
                let _ = w.write_all(answer(line.trim()).as_bytes());
                line.clear();
            }
            got
        });
        (port, h)
    }

    #[test]
    fn a_listener_without_the_secret_gets_neither_token_nor_payload() {
        let dir = tempfile::tempdir().unwrap();
        let tok = dir.path().join("t.token");
        std::fs::write(&tok, TOKEN).unwrap();
        let answers: [fn(&str) -> String; 4] = [
            // A made-up proof.
            |_| format!("PROOF {}\n", "ab".repeat(32)),
            // Straight to a frozen-launcher reply, naming a process of its choosing.
            |_| "OK HUNG 4242\n".into(),
            // "Delivered".
            |_| "OK WINDOW\n".into(),
            // A proof for another token.
            |l| {
                format!(
                    "PROOF {}\n",
                    hand_off_proof("not-the-token", l.trim_start_matches("PROVE "))
                )
            },
        ];
        for answer in answers {
            let (port, h) = impostor(answer);
            let r = SingleInstance::new(port, tok.clone()).forward(Some("mmcl://play?name=Secret"));
            assert_eq!(r, NotVerified);
            let got = String::from_utf8(h.join().unwrap()).unwrap();
            assert!(got.starts_with("PROVE "), "{got}");
            assert!(!got.contains(TOKEN), "{got}");
            assert!(!got.contains("Secret"), "{got}");
            assert_eq!(got.lines().count(), 1, "{got}");
        }
        // Silent impostor: unreachable, nothing sent past the PROVE line.
        let (port, h) = impostor(|_| String::new());
        assert_eq!(
            SingleInstance::new(port, tok.clone()).forward(Some("mmcl://open")),
            Unreachable
        );
        assert!(
            !String::from_utf8(h.join().unwrap())
                .unwrap()
                .contains(TOKEN)
        );
    }

    #[test]
    fn a_launcher_from_before_the_proof_is_reported_not_trusted() {
        let dir = tempfile::tempdir().unwrap();
        let tok = dir.path().join("t.token");
        std::fs::write(&tok, TOKEN).unwrap();
        // An older holder reads the PROVE line as a wrong token.
        let (port, h) = impostor(|_| "REJECTED\n".into());
        assert_eq!(
            SingleInstance::new(port, tok).forward(Some("mmcl://open")),
            Rejected
        );
        assert!(
            !String::from_utf8(h.join().unwrap())
                .unwrap()
                .contains(TOKEN)
        );
    }

    #[test]
    fn the_holder_still_takes_a_hand_off_from_a_launcher_from_before_the_proof() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder {
            window: true,
            ..Default::default()
        });
        let lock = SingleInstance::new(0, dir.path().join("t.token")).with_host(rec.clone());
        assert!(lock.try_acquire());
        let token = std::fs::read_to_string(lock.token_file()).unwrap();
        let mut s = TcpStream::connect(("127.0.0.1", lock.port())).unwrap();
        s.set_read_timeout(Some(IPC_TIMEOUT)).unwrap();
        s.write_all(format!("{token}\nmmcl://open\n").as_bytes())
            .unwrap();
        let mut line = String::new();
        BufReader::new(s).read_line(&mut line).unwrap();
        assert_eq!(line.trim(), "OK WINDOW");
        // A malformed PROVE is refused.
        let mut s = TcpStream::connect(("127.0.0.1", lock.port())).unwrap();
        s.set_read_timeout(Some(IPC_TIMEOUT)).unwrap();
        s.write_all(b"PROVE nope\n").unwrap();
        let mut line = String::new();
        BufReader::new(s).read_line(&mut line).unwrap();
        assert_eq!(line.trim(), "REJECTED");
        lock.release();
    }

    #[test]
    fn a_frozen_holder_is_reported_with_its_process_id() {
        // Exiting quietly into a frozen launcher left every later start doing nothing.
        assert_eq!(
            parse_reply(Some("OK HUNG 4242")),
            HolderNotResponding(Some(4242))
        );
        assert_eq!(parse_hung_pid(Some("OK HUNG 4242\r")), Some(4242));
        assert_eq!(
            parse_reply(Some("OK HUNG 4242\r\n")),
            HolderNotResponding(Some(4242))
        );
    }

    #[test]
    fn a_malformed_hung_reply_names_no_process() {
        assert_eq!(parse_hung_pid(Some("OK HUNG")), None);
        assert_eq!(parse_hung_pid(Some("OK HUNG abc")), None);
        assert_eq!(parse_hung_pid(Some("OK HUNG -5")), None);
        assert_eq!(parse_hung_pid(Some("OK HUNG 0")), None);
        assert_eq!(parse_hung_pid(Some("OK HUNG 99999999999")), None);
        assert_eq!(parse_hung_pid(Some("OK WINDOW")), None);
        assert_eq!(parse_hung_pid(None), None);
        // Still a frozen holder: the user is told, not left with a silent exit.
        assert_eq!(parse_reply(Some("OK HUNG abc")), HolderNotResponding(None));
        // Two words stay what they were.
        assert_eq!(parse_reply(Some("OK HUNG")), Delivered);
    }

    // ---- SingleInstanceLockSlowEqualsTest ----

    #[test]
    fn accepts_identical_tokens() {
        assert!(slow_equals(Some("abc123"), Some("abc123")));
    }

    #[test]
    fn rejects_different_tokens_of_same_length() {
        assert!(!slow_equals(Some("abc123"), Some("abc124")));
    }

    #[test]
    fn rejects_tokens_of_different_length() {
        assert!(!slow_equals(Some("abc123"), Some("abc1234")));
        assert!(!slow_equals(Some("abc1234"), Some("abc123")));
    }

    #[test]
    fn rejects_when_either_argument_is_null() {
        assert!(!slow_equals(None, Some("abc123")));
        assert!(!slow_equals(Some("abc123"), None));
        assert!(!slow_equals(None, None));
    }

    #[test]
    fn is_case_sensitive() {
        assert!(!slow_equals(Some("ABC123"), Some("abc123")));
    }

    #[test]
    fn empty_strings_are_equal_to_each_other() {
        assert!(slow_equals(Some(""), Some("")));
    }

    #[test]
    fn compares_full_utf8_byte_length_not_just_char_length() {
        assert!(slow_equals(Some("café"), Some("café")));
        assert!(!slow_equals(Some("café"), Some("cafe")));
    }

    #[test]
    fn tokens_are_64_lowercase_hex_chars() {
        let t = new_token();
        assert_eq!(t.len(), 64);
        assert!(
            t.chars()
                .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
        );
        assert_ne!(t, new_token());
    }

    // ---- loopback round trips ----

    #[derive(Default)]
    struct Recorder {
        window: bool,
        links: Mutex<Vec<String>>,
        files: Mutex<Vec<String>>,
        focused: AtomicBool,
    }

    impl PlatformHost for Recorder {
        fn has_main_window(&self) -> bool {
            self.window
        }
        fn focus_window(&self) {
            self.focused.store(true, Ordering::SeqCst);
        }
        fn handle_deep_link(&self, uri: &str) {
            self.links.lock().push(uri.to_string());
        }
        fn handle_opened_file(&self, url: &str) {
            self.files.lock().push(url.to_string());
        }
    }

    fn wait_for(cond: impl Fn() -> bool) -> bool {
        for _ in 0..100 {
            if cond() {
                return true;
            }
            std::thread::sleep(Duration::from_millis(20));
        }
        false
    }

    #[test]
    fn a_forwarded_file_url_reaches_the_holders_file_handler() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder {
            window: true,
            ..Default::default()
        });
        let lock = SingleInstance::new(0, dir.path().join("config").join("single-instance.token"))
            .with_host(rec.clone());
        assert!(lock.try_acquire());
        let forwarder = SingleInstance::new(lock.port(), lock.token_file().to_path_buf());
        assert_eq!(
            forwarder.forward(Some("file:///home/me/Pack.mmcjson")),
            Delivered
        );
        assert!(wait_for(|| !rec.files.lock().is_empty()));
        assert_eq!(rec.files.lock()[0], "file:///home/me/Pack.mmcjson");
        assert!(rec.links.lock().is_empty(), "not a deep link");
        assert!(is_file_url("FILE:///x") && !is_file_url("mmcl://open") && !is_file_url("fil"));
        lock.release();
    }
    #[test]
    fn forwarding_reaches_the_holder_and_dispatches_the_link() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder {
            window: true,
            ..Default::default()
        });
        let lock = SingleInstance::new(0, dir.path().join("config").join("single-instance.token"))
            .with_host(rec.clone());
        assert!(lock.try_acquire());
        assert!(lock.try_acquire(), "idempotent");
        assert!(lock.token_file().is_file());

        let forwarder = SingleInstance::new(lock.port(), lock.token_file().to_path_buf());
        let result = forwarder.forward(Some("mmcl://play?name=Pack\nX"));
        assert_eq!(result, Delivered);
        assert!(wait_for(|| !rec.links.lock().is_empty()));
        assert_eq!(rec.links.lock()[0], "mmcl://play?name=Pack X");
        assert!(rec.focused.load(Ordering::SeqCst));

        lock.release();
        assert!(!lock.token_file().exists());
        assert!(!lock.is_held());
    }

    #[test]
    fn a_holder_without_a_window_says_so() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder::default());
        let lock = SingleInstance::new(0, dir.path().join("t.token")).with_host(rec.clone());
        assert!(lock.try_acquire());
        let fwd = SingleInstance::new(lock.port(), lock.token_file().to_path_buf());
        assert_eq!(fwd.forward(Some(OPEN_PAYLOAD)), DeliveredNoWindow);
        lock.release();
    }

    #[test]
    fn a_frozen_holder_replies_hung_with_its_pid_and_runs_nothing() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder {
            window: true,
            ..Default::default()
        });
        let hung = Arc::new(AtomicBool::new(true));
        let probe = {
            let hung = hung.clone();
            Arc::new(move || hung.load(Ordering::SeqCst)) as UnresponsiveProbe
        };
        let lock = SingleInstance::new(0, dir.path().join("t.token"))
            .with_host(rec.clone())
            .with_unresponsive_probe(probe);
        assert!(lock.try_acquire());
        let fwd = SingleInstance::new(lock.port(), lock.token_file().to_path_buf());
        assert_eq!(
            fwd.forward(Some("mmcl://play?name=Pack")),
            HolderNotResponding(Some(std::process::id()))
        );
        std::thread::sleep(Duration::from_millis(100));
        assert!(rec.links.lock().is_empty());
        assert!(!rec.focused.load(Ordering::SeqCst));

        // Once it answers again, requests go through as before.
        hung.store(false, Ordering::SeqCst);
        assert_eq!(fwd.forward(Some("mmcl://open")), Delivered);
        lock.release();
    }

    #[test]
    fn a_stale_token_cannot_verify_the_holder_and_nothing_runs() {
        let dir = tempfile::tempdir().unwrap();
        let rec = Arc::new(Recorder::default());
        let lock = SingleInstance::new(0, dir.path().join("t.token")).with_host(rec.clone());
        assert!(lock.try_acquire());
        let stale = dir.path().join("stale.token");
        std::fs::write(&stale, "0000").unwrap();
        let fwd = SingleInstance::new(lock.port(), stale);
        assert_eq!(fwd.forward(Some("mmcl://open")), NotVerified);
        std::thread::sleep(Duration::from_millis(100));
        assert!(rec.links.lock().is_empty());
        lock.release();
    }

    #[test]
    fn missing_tokens_and_payloads_and_dead_ports_are_reported() {
        let dir = tempfile::tempdir().unwrap();
        let fwd = SingleInstance::new(1, dir.path().join("none.token"));
        assert_eq!(fwd.forward(Some("mmcl://open")), NoToken);
        assert_eq!(fwd.forward(None), Unreachable);

        // A port that was just freed: nothing listens there.
        let port = {
            let l = TcpListener::bind("127.0.0.1:0").unwrap();
            l.local_addr().unwrap().port()
        };
        let tok = dir.path().join("t.token");
        std::fs::write(&tok, "abc").unwrap();
        assert_eq!(
            SingleInstance::new(port, tok).forward(Some("mmcl://open")),
            Unreachable
        );
    }

    #[test]
    fn a_second_lock_on_the_same_port_fails_and_release_frees_it() {
        let dir = tempfile::tempdir().unwrap();
        let first = SingleInstance::new(0, dir.path().join("a.token"));
        assert!(first.try_acquire());
        let second = SingleInstance::new(first.port(), dir.path().join("b.token"));
        assert!(!second.try_acquire());
        assert!(second.last_acquire_failure().is_some());
        let port = first.port();
        first.release();
        let third = SingleInstance::new(port, dir.path().join("c.token"));
        assert!(third.try_acquire(), "the port is free once release returns");
        third.release();
    }

    #[test]
    fn a_silent_listener_is_unreachable() {
        let dir = tempfile::tempdir().unwrap();
        let silent = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = silent.local_addr().unwrap().port();
        let keep = std::thread::spawn(move || {
            let (s, _) = silent.accept().unwrap();
            std::thread::sleep(IPC_TIMEOUT + Duration::from_millis(500));
            drop(s);
        });
        let tok = dir.path().join("t.token");
        std::fs::write(&tok, "abc").unwrap();
        assert_eq!(
            SingleInstance::new(port, tok).forward(Some("mmcl://open")),
            Unreachable
        );
        keep.join().unwrap();
    }
}
