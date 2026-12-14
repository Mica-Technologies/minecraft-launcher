/*
 * Copyright (c) 2021 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.utilities;

import com.micatechnologies.minecraft.launcher.consts.LauncherConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.LocalPathManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiController;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.EnumSet;

/**
 * Provides single-instance enforcement for the launcher application using a localhost
 * {@link ServerSocket} on a fixed port. When the launcher starts, it attempts to bind the
 * port on the loopback address. If the port is already bound (another instance is running),
 * acquisition fails and the caller should either notify the user and exit OR — for URI
 * forwarding — connect to the existing instance and hand off the URI before exiting.
 *
 * <p>Using a {@link ServerSocket} instead of a file lock ensures the lock is automatically
 * released by the OS when the process terminates, regardless of how it exits (crash, kill,
 * normal shutdown). This avoids stale lock files.</p>
 *
 * <p><b>IPC protocol.</b> The lock socket doubles as an IPC channel. A second instance
 * connects to the same port and sends a single UTF-8 text line terminated by '\n'. The
 * server reads the line and, if it parses as a {@code mmcl://} URI, dispatches it through
 * {@link LauncherUriHandler#handle(String)} and brings the launcher window to focus. Any
 * non-URI payload is logged and ignored. Only loopback connections are accepted because
 * the socket is bound to {@link InetAddress#getLoopbackAddress()}.</p>
 *
 * @author Mica Technologies
 * @version 2.0
 * @since 2.0
 */
public class SingleInstanceLock
{
    /**
     * The server socket used to hold the single-instance lock. Kept open for the lifetime of the process.
     */
    private static ServerSocket lockSocket = null;

    /** Accept-loop thread that handles incoming IPC connections. Daemon so it doesn't keep
     *  the JVM alive past shutdown; the loop exits naturally when {@link #release()} closes
     *  the socket and {@code accept()} throws. */
    private static Thread acceptThread = null;

    /** Filename of the per-launch IPC shared-secret token. Lives in the launcher config dir,
     *  written mode-0600 (POSIX) or owner-only ACL (Windows) so only the launcher process
     *  owner can read it. Second-instance forwarders read the token from this file and send
     *  it as the first protocol line — the server refuses any connection that doesn't open
     *  with the right token, which closes the "any local process on loopback can inject
     *  mmcl:// URIs" hole that bare loopback IPC would otherwise leave open. */
    private static final String IPC_TOKEN_FILENAME = "single-instance.token";

    /** Hex-encoded random 256-bit token sent as the first protocol line. Initialized in
     *  {@link #tryAcquire()} (server side) and re-read by {@link #forwardToRunningInstance(String)}
     *  (client side). Volatile because the server reads it on the IPC accept thread while
     *  release() may clear it from any thread. */
    private static volatile String ipcToken = null;

    /** Why the last {@link #tryAcquire()} couldn't bind the port, or {@code null}. Kept so a
     *  second launch can say why it stopped: "address in use" means another process holds the
     *  port, while an access error on Windows usually means the port sits in a range the OS has
     *  reserved (Hyper-V and WSL reserve ranges that move on reboot). */
    private static volatile IOException lastBindFailure = null;

    /** First word of the holder's reply when the forward was accepted. */
    static final String REPLY_OK = "OK";

    /** Second word of the reply: the holder has a launcher window to bring forward. */
    static final String REPLY_WINDOW = "WINDOW";

    /** Second word of the reply: the holder is running but has no window (still starting, or stuck). */
    static final String REPLY_NO_WINDOW = "NOWINDOW";

    /** Second word of the reply: the holder's windows have stopped responding. A third word gives
     *  its process id, so the second launch can offer to end it. Launchers from before this word
     *  read a three-word reply as unconfirmed and exit as they always did. */
    static final String REPLY_HUNG = "HUNG";

    /** The process id the last {@link ForwardResult#HOLDER_NOT_RESPONDING} reply named, or -1. */
    private static volatile long hungHolderPid = -1;

    /** The holder's reply when the token didn't match (a stale token file left by a copy that
     *  crashed, or one this holder couldn't write). */
    static final String REPLY_REJECTED = "REJECTED";

    /** First line of a sender that wants the holder to prove it is this launcher: {@code PROVE <nonce>}. */
    static final String PROVE = "PROVE";

    /** The holder's answer to {@link #PROVE}: {@code PROOF <hex HMAC>}. */
    static final String PROOF = "PROOF";

    /** Bound into every proof so it cannot be reused by another protocol keyed on the same token. */
    private static final String PROOF_LABEL = "mmcl-single-instance-proof-v1|";

    /**
     * The proof a holder gives for a nonce: hex HMAC-SHA256 keyed with the token over a fixed
     * label and the nonce. Only a process that knows the token can produce it, and the token
     * itself never leaves the sender until the proof checks out. Package-private for tests.
     *
     * @param token the shared token
     * @param nonce the sender's nonce
     *
     * @return the lowercase hex proof
     */
    static String proofFor( String token, String nonce )
    {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance( "HmacSHA256" );
            mac.init( new javax.crypto.spec.SecretKeySpec( token.getBytes( StandardCharsets.UTF_8 ), "HmacSHA256" ) );
            byte[] out = mac.doFinal( ( PROOF_LABEL + nonce ).getBytes( StandardCharsets.UTF_8 ) );
            return java.util.HexFormat.of().formatHex( out );
        }
        catch ( java.security.GeneralSecurityException e ) {
            throw new IllegalStateException( e );
        }
    }

    /**
     * Whether a holder's reply line is the right proof for {@code nonce}. Package-private for tests.
     *
     * @param token the shared token
     * @param nonce the nonce that was sent
     * @param reply the holder's reply line, or {@code null}
     *
     * @return {@code true} only for {@code PROOF <the expected HMAC>}
     */
    static boolean isValidProof( String token, String nonce, String reply )
    {
        if ( reply == null ) {
            return false;
        }
        String[] words = reply.trim().split( " " );
        return words.length == 2 && PROOF.equals( words[ 0 ] ) && slowEquals( proofFor( token, nonce ), words[ 1 ] );
    }

    /**
     * What happened when a second launch handed its request to the copy holding the lock.
     *
     * @since 2026.10
     */
    public enum ForwardResult
    {
        /** The holder took the request and has a window, which it brings forward. */
        DELIVERED,
        /** The holder took the request but has no window to show: still starting up, or stuck. */
        DELIVERED_NO_WINDOW,
        /** The request was sent but the holder didn't acknowledge it. Launchers from before the
         *  reply was added never send one, so this counts as delivered. */
        UNCONFIRMED,
        /** The holder's token file is missing or unreadable, so nothing could be sent. Seen when
         *  the port is held by something other than a launcher, or by one still shutting down. */
        NO_TOKEN,
        /** Nothing on the port accepted the request, or what did never answered: the port is held
         *  or reserved by something other than a launcher. */
        UNREACHABLE,
        /** A running launcher refused the request because the token on disk didn't match its own. */
        REJECTED,
        /** A running launcher took the connection, but its windows have stopped responding, so it
         *  can't act on the request. {@link #hungHolderPid()} names its process. */
        HOLDER_NOT_RESPONDING;

        /**
         * Whether a running launcher has the request.
         *
         * @return {@code true} for {@link #DELIVERED} and {@link #UNCONFIRMED}
         */
        public boolean delivered()
        {
            return this == DELIVERED || this == UNCONFIRMED;
        }
    }

    /**
     * Attempts to acquire the single-instance lock by binding a {@link ServerSocket} on localhost. The port used depends
     * on whether the launcher is in development mode, allowing dev and release builds to run simultaneously.
     *
     * @return {@code true} if the lock was acquired (this is the only running instance), {@code false} if another
     *         instance already holds the lock
     *
     * @since 1.0
     */
    public static boolean tryAcquire()
    {
        // Idempotent: if this process already holds the lock, report success without
        // rebinding. The launcher's restart loop calls tryAcquire() at the top of every
        // lifecycle iteration; on the first iteration the lock is already held from the
        // pre-loop acquire, and re-binding the same port would fail spuriously. A held
        // lock means the socket is open and the IPC accept loop is running, so there's
        // nothing to redo.
        if ( lockSocket != null && !lockSocket.isClosed() ) {
            return true;
        }
        int port = ipcPort();
        try {
            // Backlog 8 — enough to absorb a small burst of website-link clicks. Bound to
            // the loopback address so we're only reachable from this machine. Even on
            // loopback, any local process (including those running as other UIDs) can
            // connect, so authentication is mandatory — see the token check in
            // handleIncoming() and the per-launch token written by writeIpcToken().
            lockSocket = new ServerSocket( port, 8, InetAddress.getLoopbackAddress() );
            ipcToken = writeIpcToken();
            startAcceptLoop();
            // Confirm in the log so a user troubleshooting "deep links don't reach my
            // running launcher" can verify the IPC server actually came up. Without
            // this line, the only signal was a passive absence of "already running"
            // popups across instances.
            Logger.logDebug( LocalizationManager.format( "log.singleInstance.lockAcquired", port ) );
            return true;
        }
        catch ( IOException e ) {
            // Usually another instance holds the port, but not always: the caller asks the holder
            // to confirm, and reports this exception if nothing does.
            lastBindFailure = e;
            return false;
        }
    }

    /**
     * Returns why the last {@link #tryAcquire()} failed to bind its port.
     *
     * @return the bind exception, or {@code null} if the last attempt succeeded or none was made
     *
     * @since 2026.10
     */
    public static IOException lastAcquireFailure()
    {
        return lastBindFailure;
    }

    /**
     * Returns the loopback port the single-instance lock binds.
     *
     * @return the port for this build (release and dev builds differ)
     *
     * @since 2026.10
     */
    public static int port()
    {
        return ipcPort();
    }

    /**
     * Generates a fresh random 256-bit token and persists it to the launcher config
     * directory with owner-only file permissions. Same-UID processes can read it (and
     * therefore use {@link #forwardToRunningInstance(String)}); cross-UID processes
     * on the same machine cannot, which is the property the IPC needs.
     *
     * <p>Returns the in-memory token. If persistence fails (read-only FS, no config
     * dir yet), an ephemeral token is still returned — that disables cross-process
     * forwarding for this session, but at least preserves the single-instance lock.
     */
    private static String writeIpcToken()
    {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes( bytes );
        StringBuilder hex = new StringBuilder( bytes.length * 2 );
        for ( byte b : bytes ) {
            hex.append( String.format( "%02x", b ) );
        }
        String token = hex.toString();
        SensitiveDataRedactor.registerSecret( token );
        try {
            Path tokenPath = ipcTokenPath();
            Files.createDirectories( tokenPath.getParent() );
            FilePermissions.writeOwnerOnly( tokenPath, token.getBytes( StandardCharsets.UTF_8 ) );
        }
        catch ( IOException e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.singleInstance.tokenPersistFailed",
                                                                 e.getClass().getSimpleName() ) );
        }
        return token;
    }

    /** Path to the per-launch IPC token file. Dev and release builds use distinct ports
     *  (see {@link #ipcPort}) so colocating their token files is safe.
     *
     *  <p>Deliberately uses the game-mode-independent client config path. This runs from
     *  {@code LauncherCore.main()} — before {@code parseLauncherArgs} sets the game mode —
     *  so the general {@link LocalPathManager#getLauncherConfigFolderPath()} would resolve
     *  to the server-mode (current-working-directory) path. The running launcher and the
     *  short-lived forwarding process spawned by the OS scheme handler have different
     *  working directories, so a CWD-relative token would never match between them and
     *  forwarding to an already-open launcher would silently fail. Anchoring to the fixed
     *  {@code ~/.MicaMinecraftLauncher[DEV]/config} path makes both processes agree. */
    private static Path ipcTokenPath()
    {
        return Path.of( LocalPathManager.getClientConfigFolderPath(), IPC_TOKEN_FILENAME );
    }

    /** Delegates to the shared {@link FilePermissions} helper. */
    private static void applyOwnerOnlyPermissions( Path path )
    {
        FilePermissions.applyOwnerOnly( path );
    }

    /** Reads the IPC token from disk (client side). Used by
     *  {@link #forwardToRunningInstance(String)} to authenticate against a running
     *  instance owned by the same OS user. Returns {@code null} if the file is missing or
     *  unreadable — same-UID-only readability is exactly what we depend on. */
    private static String readIpcTokenFromDisk()
    {
        try {
            Path tokenPath = ipcTokenPath();
            if ( !Files.isRegularFile( tokenPath ) ) {
                return null;
            }
            return Files.readString( tokenPath, StandardCharsets.UTF_8 ).trim();
        }
        catch ( IOException e ) {
            return null;
        }
    }

    /**
     * Forwards a single text payload to the running launcher instance. Used by a fresh
     * second-instance startup to hand its {@code mmcl://...} URI (or {@code mmcl://open} for a
     * plain launch) to the running launcher before exiting. Connects, writes the token and the
     * payload, and waits briefly for the holder's reply, which says whether it has a window to
     * bring forward. The receiving server dispatches the URI on its own thread.
     *
     * @param payload the text to send (typically a {@code mmcl://...} URI); newlines in the
     *                payload itself would confuse the line-based protocol and are stripped.
     *
     * @return what happened; see {@link ForwardResult}. Only {@link ForwardResult#delivered()}
     *         results mean a running launcher has the request; for the rest the caller must tell
     *         the user why this launch stopped rather than exit silently.
     *
     * @since 2.0
     */
    public static ForwardResult forwardToRunningInstance( String payload )
    {
        if ( payload == null ) {
            return ForwardResult.UNREACHABLE;
        }
        // Read the running instance's shared-secret token. Only same-UID processes can
        // read this file (owner-only perms set by writeIpcToken). If we can't read it,
        // the running instance is either owned by a different OS user or the token file
        // was never persisted — either way, refuse to forward.
        String token = readIpcTokenFromDisk();
        if ( token == null || token.isBlank() ) {
            return ForwardResult.NO_TOKEN;
        }
        // Strip embedded newlines so a malformed argv can't smuggle multiple commands.
        String safePayload = payload.replace( '\n', ' ' ).replace( '\r', ' ' );

        // This process was started by the user's click, so Windows lets it take the foreground;
        // the running launcher is a background process and would only flash its taskbar button.
        // Pass the right on so the holder's window can come to the front.
        WindowsForeground.allowAnyProcess();

        int port = ipcPort();
        try ( Socket socket = new Socket( InetAddress.getLoopbackAddress(), port );
              OutputStreamWriter writer = new OutputStreamWriter( socket.getOutputStream(), StandardCharsets.UTF_8 );
              BufferedReader reader = new BufferedReader(
                      new InputStreamReader( socket.getInputStream(), StandardCharsets.UTF_8 ) ) ) {
            socket.setSoTimeout( 2000 );
            // First the holder proves it knows the token, so nothing that merely holds the port
            // sees the token or the payload, or gets a "not responding" answer believed.
            byte[] nonceBytes = new byte[ 32 ];
            new SecureRandom().nextBytes( nonceBytes );
            String nonce = java.util.HexFormat.of().formatHex( nonceBytes );
            writer.write( PROVE + " " + nonce + "\n" );
            writer.flush();
            String proof;
            try {
                proof = readCappedLine( reader, MAX_LINE_CHARS, System.nanoTime() + CONNECTION_DEADLINE_MS * 1_000_000L );
            }
            catch ( IOException e ) {
                proof = null;
            }
            if ( proof != null && REPLY_REJECTED.equals( proof.trim() ) ) {
                // A launcher from before this check: it read the challenge as a wrong token.
                return ForwardResult.REJECTED;
            }
            if ( !isValidProof( token, nonce, proof ) ) {
                hungHolderPid = -1;
                return ForwardResult.UNREACHABLE;
            }
            // Then, as before: line 1 = token, line 2 = payload; the holder answers with one line.
            writer.write( token );
            writer.write( '\n' );
            writer.write( safePayload );
            writer.write( '\n' );
            writer.flush();
            String reply;
            try {
                reply = reader.readLine();
            }
            catch ( java.net.SocketTimeoutException e ) {
                // A launcher answers at once, and an older one hangs up at once without
                // answering. Something that accepts and then stays silent isn't a launcher.
                return ForwardResult.UNREACHABLE;
            }
            catch ( IOException e ) {
                // Reset as an older launcher closed its end: same as hanging up.
                reply = null;
            }
            ForwardResult result = parseReply( reply );
            long named = parseHungPid( reply );
            if ( result == ForwardResult.HOLDER_NOT_RESPONDING && !isOwnLauncherProcess( named ) ) {
                // Whatever answered named a process that is not this launcher run by this user:
                // never offer to end it.
                hungHolderPid = -1;
                return ForwardResult.UNREACHABLE;
            }
            hungHolderPid = named;
            return result;
        }
        catch ( IOException e ) {
            // Nothing is listening on the port, so whatever holds it isn't a launcher.
            return ForwardResult.UNREACHABLE;
        }
    }

    /**
     * Interprets the holder's reply line. Package-private for tests.
     *
     * @param reply the line read, or {@code null} if none arrived
     *
     * @return the forward's result
     */
    static ForwardResult parseReply( String reply )
    {
        if ( reply == null ) {
            // Written but not acknowledged: an older launcher, which hangs up without replying.
            // Its window still comes forward, so this counts as delivered.
            return ForwardResult.UNCONFIRMED;
        }
        String[] words = reply.trim().split( " " );
        if ( words.length == 1 && REPLY_REJECTED.equals( words[ 0 ] ) ) {
            return ForwardResult.REJECTED;
        }
        if ( words.length == 3 && REPLY_OK.equals( words[ 0 ] ) && REPLY_HUNG.equals( words[ 1 ] ) ) {
            return ForwardResult.HOLDER_NOT_RESPONDING;
        }
        if ( words.length == 2 && REPLY_OK.equals( words[ 0 ] ) ) {
            return REPLY_NO_WINDOW.equals( words[ 1 ] ) ? ForwardResult.DELIVERED_NO_WINDOW
                                                        : ForwardResult.DELIVERED;
        }
        return ForwardResult.UNCONFIRMED;
    }

    /**
     * Releases the single-instance lock by closing the server socket. This is normally handled automatically by the OS
     * on process exit, but can be called explicitly during shutdown if desired.
     *
     * @since 1.0
     */
    public static void release()
    {
        if ( lockSocket != null ) {
            try {
                lockSocket.close();
            }
            catch ( IOException ignored ) {
            }
            lockSocket = null;
        }
        if ( acceptThread != null ) {
            // The thread will exit naturally because accept() throws once the socket closes.
            // Don't interrupt — leave it to finish gracefully.
            acceptThread = null;
        }
        // Drop the on-disk IPC token. If the process is killed and another launcher
        // starts, a fresh token is generated; a stale file would not authenticate
        // either way (server compares against the in-memory token) but cleaning up
        // matches the spirit of the rest of the auth-file hygiene.
        ipcToken = null;
        try {
            Files.deleteIfExists( ipcTokenPath() );
        }
        catch ( IOException ignored ) {
            // Stale token on disk doesn't open any attack surface; ignore.
        }
    }

    // =========================================================================================
    //  IPC accept loop
    // =========================================================================================

    private static int ipcPort()
    {
        return LauncherConstants.LAUNCHER_IS_DEV
                ? LauncherConstants.SINGLE_INSTANCE_PORT_DEV
                : LauncherConstants.SINGLE_INSTANCE_PORT;
    }

    /** Spawns the daemon thread that handles incoming IPC connections. Idempotent — only the
     *  first call after a successful bind actually starts the thread. */
    private static void startAcceptLoop()
    {
        if ( acceptThread != null ) {
            return;
        }
        acceptThread = new Thread( SingleInstanceLock::acceptLoop, "single-instance-ipc" );
        acceptThread.setDaemon( true );
        acceptThread.start();
    }

    /**
     * The process id in a {@link #REPLY_HUNG} reply. Package-private for tests.
     *
     * @param reply the line read, or {@code null}
     *
     * @return the id, or -1 when the reply isn't a well-formed hung reply
     */
    static long parseHungPid( String reply )
    {
        if ( reply == null ) {
            return -1;
        }
        String[] words = reply.trim().split( " " );
        if ( words.length != 3 || !REPLY_OK.equals( words[ 0 ] ) || !REPLY_HUNG.equals( words[ 1 ] ) ) {
            return -1;
        }
        try {
            long pid = Long.parseLong( words[ 2 ] );
            return pid > 0 ? pid : -1;
        }
        catch ( NumberFormatException e ) {
            return -1;
        }
    }

    /**
     * Whether a process is another copy of this launcher, run by this OS user: the same
     * executable as this process, and the same user. Only such a process may be offered for
     * ending when a hand-off reports it frozen.
     *
     * @param pid the process id from the reply
     *
     * @return {@code true} when it is
     */
    static boolean isOwnLauncherProcess( long pid )
    {
        if ( pid <= 0 || pid == ProcessHandle.current().pid() ) {
            return false;
        }
        java.util.Optional< ProcessHandle > other = ProcessHandle.of( pid );
        return other.isPresent() && other.get().isAlive()
                && sameProgramAndUser( other.get().info(), ProcessHandle.current().info() );
    }

    /**
     * Whether two processes run the same executable as the same user. A process whose details
     * the OS does not reveal (as for another user's process) never matches.
     *
     * @param other the other process
     * @param self  this process
     *
     * @return {@code true} when both are known and equal
     */
    static boolean sameProgramAndUser( ProcessHandle.Info other, ProcessHandle.Info self )
    {
        java.util.Optional< String > otherCommand = other.command();
        java.util.Optional< String > selfCommand = self.command();
        java.util.Optional< String > otherUser = other.user();
        java.util.Optional< String > selfUser = self.user();
        if ( otherCommand.isEmpty() || selfCommand.isEmpty() || otherUser.isEmpty() || selfUser.isEmpty() ) {
            return false;
        }
        boolean windows = System.getProperty( "os.name", "" ).toLowerCase( java.util.Locale.ROOT ).startsWith( "windows" );
        boolean sameCommand = windows ? otherCommand.get().equalsIgnoreCase( selfCommand.get() )
                                      : otherCommand.get().equals( selfCommand.get() );
        return sameCommand && otherUser.get().equals( selfUser.get() );
    }

    /**
     * The process id named by the last forward that returned
     * {@link ForwardResult#HOLDER_NOT_RESPONDING}.
     *
     * @return the id, or -1 if none was named
     *
     * @since 2026.11
     */
    public static long hungHolderPid()
    {
        return hungHolderPid;
    }

    /** Longest line read from a hand-off connection (8 KiB); a longer one ends the connection. */
    static final int MAX_LINE_CHARS = 8 * 1024;

    /** Longest a hand-off connection may take in all, however slowly it sends. */
    private static final long CONNECTION_DEADLINE_MS = 3_000;

    /** Hand-off connections handled at once; more are closed straight away. */
    private static final java.util.concurrent.Semaphore CONNECTION_SLOTS = new java.util.concurrent.Semaphore( 8 );

    /**
     * Reads one line of at most {@code max} characters before {@code deadlineNanos}.
     *
     * @param reader        the connection
     * @param max           the most characters
     * @param deadlineNanos when to give up, as {@link System#nanoTime()}
     *
     * @return the line without its line break, or {@code null} when the connection ended first
     *
     * @throws IOException when the line is too long, the deadline passes or the read fails
     */
    static String readCappedLine( java.io.Reader reader, int max, long deadlineNanos ) throws IOException
    {
        StringBuilder line = new StringBuilder();
        int c;
        while ( ( c = reader.read() ) != -1 ) {
            if ( c == '\n' ) {
                return line.toString();
            }
            if ( line.length() >= max || System.nanoTime() - deadlineNanos > 0 ) {
                throw new IOException( "Hand-off line too long or too slow" );
            }
            line.append( (char) c );
        }
        return line.isEmpty() ? null : line.toString();
    }

    private static void acceptLoop()
    {
        ServerSocket server = lockSocket;
        while ( server != null && !server.isClosed() ) {
            try {
                Socket client = server.accept();
                if ( !CONNECTION_SLOTS.tryAcquire() ) {
                    try {
                        client.close();
                    }
                    catch ( IOException ignored ) {
                        // Closing a refused connection; nothing to do.
                    }
                    continue;
                }
                // One short-lived thread per connection. Caps per-instance memory but lets
                // multiple URI hand-offs in quick succession not block each other. Inline
                // would also work, but the lambda + spawnNewTask pattern matches the rest
                // of the launcher's threading model.
                SystemUtilities.spawnNewTask( () -> {
                    try {
                        handleIncoming( client );
                    }
                    finally {
                        CONNECTION_SLOTS.release();
                    }
                } );
            }
            catch ( IOException e ) {
                // Socket closed (release() ran) or other accept error — exit the loop.
                break;
            }
            server = lockSocket;
        }
    }

    private static void handleIncoming( Socket client )
    {
        try ( client;
              BufferedReader reader = new BufferedReader(
                      new InputStreamReader( client.getInputStream(), StandardCharsets.UTF_8 ) );
              OutputStreamWriter writer = new OutputStreamWriter( client.getOutputStream(),
                                                                  StandardCharsets.UTF_8 ) ) {
            client.setSoTimeout( 2000 );
            long deadline = System.nanoTime() + CONNECTION_DEADLINE_MS * 1_000_000L;

            // Protocol: line 1 = shared-secret token, line 2 = payload. Refuse if the
            // token line is missing or doesn't match — same-UID-only file perms on the
            // token file mean any process that knows the token already has the OS-level
            // ability to act as us. Other UIDs on the box can connect to the loopback
            // port but cannot read the token, so this gate stops cross-UID injection.
            String tokenLine = readCappedLine( reader, MAX_LINE_CHARS, deadline );
            String expected = ipcToken;
            // A sender may first ask for proof that this is the launcher (see forwardToRunningInstance).
            if ( tokenLine != null && expected != null && tokenLine.startsWith( PROVE + " " ) ) {
                String nonce = tokenLine.substring( PROVE.length() + 1 ).trim();
                if ( !nonce.matches( "[0-9a-f]{64}" ) ) {
                    reply( writer, REPLY_REJECTED );
                    return;
                }
                reply( writer, PROOF + " " + proofFor( expected, nonce ) );
                tokenLine = readCappedLine( reader, MAX_LINE_CHARS, deadline );
            }
            if ( expected == null || tokenLine == null
                    || !slowEquals( expected, tokenLine.trim() ) ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.singleInstance.badToken" ) );
                // Say so, rather than hang up: a bare hang-up reads as an older launcher that took
                // the request, and the sender would exit with nothing shown.
                reply( writer, REPLY_REJECTED );
                return;
            }

            String line = readCappedLine( reader, MAX_LINE_CHARS, deadline );
            if ( line == null || line.isBlank() ) {
                return;
            }
            line = line.trim();

            // A frozen launcher can't bring a window forward or act on a deep link. Say so, with
            // this process's id, so the second launch can offer to end it rather than exit
            // silently and leave the user with a launcher that never opens.
            if ( FxWatchdog.isUnresponsive() ) {
                reply( writer, REPLY_OK + " " + REPLY_HUNG + " " + ProcessHandle.current().pid() );
                return;
            }

            // Tell the sender whether there is a window to bring forward. Without one (still
            // starting, or stuck before the main window appeared) the sender says so, rather
            // than leaving the user with a click that seemingly did nothing.
            boolean hasWindow = MCLauncherGuiController.getTopStageOrNull() != null;
            reply( writer, REPLY_OK + " " + ( hasWindow ? REPLY_WINDOW : REPLY_NO_WINDOW ) );

            // Surface the launcher window before dispatching the URI. The user just clicked
            // a deep-link expecting to land here — if the existing window were buried under
            // other apps the action would feel ignored.
            MCLauncherGuiController.requestFocus();

            if ( LauncherUriHandler.isLauncherUri( line ) ) {
                // Note: the token check above authenticates the SENDER as the same OS
                // user, but any same-UID process can read the token file and forward
                // an mmcl://play / join here. That's an accepted boundary (same-UID
                // code can already act as the user); the meaningful guard is that
                // LauncherUriHandler confirms game launches with the user
                // (confirmDeepLinkLaunch), so an injected play can't start a game
                // silently.
                Logger.logDebug( LocalizationManager.format( "log.singleInstance.dispatchDeepLink", line ) );
                LauncherUriHandler.handle( line );
            }
            else {
                Logger.logWarningSilent( LocalizationManager.format( "log.singleInstance.unrecognizedPayload",
                                                                     line ) );
            }
        }
        catch ( IOException ignored ) {
            // Best-effort — a malformed or aborted connection isn't actionable.
        }
    }

    /**
     * Sends the one-line reply, best-effort. A sender that has already hung up (an older launcher
     * does, right after writing) makes the write fail; that must not stop the request it sent
     * from being handled.
     */
    private static void reply( OutputStreamWriter writer, String line )
    {
        try {
            writer.write( line + "\n" );
            writer.flush();
        }
        catch ( IOException ignored ) {
            // The sender is gone; carry on with its request.
        }
    }

    /**
     * Constant-time string comparison for the IPC token check. Avoids the early-exit
     * timing side-channel of {@code String.equals} — not really an exploitable attack
     * over a local socket, but trivial enough to be the right default for any secret
     * comparison.
     *
     * <p>Package-private (widened from {@code private}) so {@code SingleInstanceLockSlowEqualsTest}
     * can exercise it directly without dragging in the socket / IPC machinery.</p>
     */
    static boolean slowEquals( String a, String b )
    {
        if ( a == null || b == null ) {
            return false;
        }
        byte[] aBytes = a.getBytes( StandardCharsets.UTF_8 );
        byte[] bBytes = b.getBytes( StandardCharsets.UTF_8 );
        if ( aBytes.length != bBytes.length ) {
            return false;
        }
        int diff = 0;
        for ( int i = 0; i < aBytes.length; i++ ) {
            diff |= aBytes[i] ^ bBytes[i];
        }
        return diff == 0;
    }
}
