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

package com.micatechnologies.minecraft.launcher.files;

import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.LauncherConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiController;
import com.micatechnologies.minecraft.launcher.gui.GUIUtilities;
import com.micatechnologies.minecraft.launcher.utilities.SensitiveDataRedactor;
import javafx.stage.Stage;
import org.apache.commons.io.output.TeeOutputStream;

import java.io.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Class for managing the log output of the application at the applicable logging level.
 *
 * @author Mica Technologies
 * @version 1.1
 * @since 1.0
 */
public class Logger
{
    // Log-line prefixes are intentionally HARDCODED ASCII rather than
    // sourced from LocalizationManager.LOG_*_PREFIX. Logger is one of the
    // earliest classes to class-load during startup (RGB integration,
    // game-mode inference, FX prestart all log) and referencing
    // LocalizationManager.* fields in this class's static initializer
    // would trigger LocalizationManager class load BEFORE
    // LocaleBootstrap.apply runs — locking the resource bundle to the OS
    // default locale and ignoring the user's settings-override on the
    // next launcher restart. Diagnostic log prefixes are developer-facing
    // and don't need translation; the matching LOG_*_PREFIX keys in
    // DisplayStrings remain as legacy unused fields on LocalizationManager
    // (back-compat for the 89 static-final field surface).
    private static final String logErrorPrefix =
            "[" + LauncherConstants.LAUNCHER_APPLICATION_NAME + "/ERROR] ";

    private static final String logWarnPrefix =
            "[" + LauncherConstants.LAUNCHER_APPLICATION_NAME + "/WARN] ";

    private static final String logStdPrefix =
            "[" + LauncherConstants.LAUNCHER_APPLICATION_NAME + "/STD] ";

    private static final String logDebugPrefix =
            "[" + LauncherConstants.LAUNCHER_APPLICATION_NAME + "/DEBUG] ";

    /**
     * Buffered output stream used for writing to the log file.
     *
     * @since 1.1
     */
    private static volatile BufferedOutputStream fileBufferedOutputStream = null;

    /**
     * Scheduled executor for periodic log flushing. Stored so it can be shut down cleanly.
     *
     * @since 2.0
     */
    private static ScheduledExecutorService logFlushScheduler = null;

    /**
     * Shuts down the logging system by flushing and closing any open {@link OutputStream}s.
     *
     * @throws IOException if unable to flush or close an {@link OutputStream}
     * @since 1.1
     */
    public static void shutdownLogSys() throws IOException {
        if ( logFlushScheduler != null ) {
            logFlushScheduler.shutdownNow();
            logFlushScheduler = null;
        }
        if ( fileBufferedOutputStream != null ) {
            fileBufferedOutputStream.flush();
            fileBufferedOutputStream.close();
            fileBufferedOutputStream = null;
        }
    }

    /**
     * Initializes the logging system
     *
     * @param logFile log file
     *
     * @throws FileNotFoundException if unable to find log file
     * @since 1.0
     */
    /**
     * Maximum log file size before rotation (10 MB).
     */
    private static final long MAX_LOG_FILE_SIZE = 10L * 1024L * 1024L;

    /**
     * Maximum number of rotated backup log files to retain.
     */
    // Package-private (was private) so tests can assert rotation behavior at the boundary
    // (the oldest backup being deleted) without hard-coding this constant a second time.
    static final int MAX_LOG_BACKUPS = 3;

    /**
     * Initializes (or re-initializes) the logging system for the given log file.
     *
     * <p>The call is idempotent: any previously open buffered stream and flush scheduler are torn down first
     * so that {@code LauncherCore.main()}'s restart loop can re-invoke it without leaking file handles or
     * orphaning scheduler tasks. The target log file is rotated if it exceeds {@link #MAX_LOG_FILE_SIZE},
     * created with owner-only permissions where the filesystem supports it, and {@link System#out} /
     * {@link System#err} are replaced with tee'd streams that mirror output to both the console and the log
     * file (file-only when the Lanterna TUI owns the terminal).</p>
     *
     * @param logFile log file to write to (parent directories are created if missing)
     *
     * @throws IOException           if unable to create, rotate, or open the log file
     * @throws FileNotFoundException if the log file cannot be opened for writing
     * @since 1.0
     */
    public static void initLogSys( File logFile ) throws IOException {
        // Re-init must be idempotent: LauncherCore.main() loops on restartFlag and
        // can call this again without a JVM restart. Tear down any prior buffered
        // stream + flush scheduler first, otherwise each restart leaks the old file
        // handle and orphans a scheduler task. Closing first also releases the file
        // handle before rotation tries to move it (which fails on Windows while open).
        try {
            shutdownLogSys();
        }
        catch ( IOException e ) {
            // Best-effort — a broken prior stream must not block re-initialization.
            System.err.println( "Unable to cleanly shut down prior log system: " + e.getMessage() );
        }

        // Create parent directory(ies) if necessary
        final var mkdirs = logFile.getParentFile().mkdirs();
        if ( !mkdirs && !logFile.getParentFile().exists() ) {
            Logger.logDebug( LocalizationManager.LOG_FILE_DIR_NOT_CREATED_TEXT );
        }
        // On macOS and Linux the client's data folder and its logs folder are made owner-only:
        // they hold tokens, keys and logs, and a home folder is often readable by others.
        // A server keeps its folder as the admin set it up (it is usually shared with a service).
        if ( com.micatechnologies.minecraft.launcher.config.GameModeManager.isClient() ) {
            java.nio.file.Path logDir = logFile.getParentFile().toPath().toAbsolutePath().normalize();
            java.nio.file.Path dataDir = java.nio.file.Path.of( LocalPathManager.getLauncherLocalPath() )
                                                           .toAbsolutePath().normalize();
            if ( logDir.startsWith( dataDir ) ) {
                com.micatechnologies.minecraft.launcher.utilities.FilePermissions.restrictDirectoryOnPosix( dataDir );
                com.micatechnologies.minecraft.launcher.utilities.FilePermissions.restrictDirectoryOnPosix( logDir );
            }
        }

        // Rotate existing log file if it exceeds the size threshold
        if ( logFile.exists() && logFile.length() > MAX_LOG_FILE_SIZE ) {
            rotateLogFiles( logFile );
        }

        // Create the log file owner-only FROM CREATION on POSIX filesystems, so
        // there's no window between createNewFile and the permission tighten where
        // a sibling user could open the file and keep the handle. On non-POSIX
        // (Windows/NTFS) we fall back to a plain create + ACL-tighten below; the
        // content isn't written until after the tighten, so the only exposure
        // there is an empty file.
        java.nio.file.Path logPath = logFile.toPath();
        boolean created = false;
        try {
            java.nio.file.Files.createFile( logPath,
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.util.EnumSet.of(
                                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE ) ) );
            created = true;
        }
        catch ( UnsupportedOperationException nonPosix ) {
            // Non-POSIX FS — create normally and ACL-tighten below.
        }
        catch ( java.nio.file.FileAlreadyExistsException alreadyExists ) {
            // A prior log remains (rotation didn't fire). Replace it rather than reuse it, so a
            // handle someone else opened on the old file does not see this run's log.
            com.micatechnologies.minecraft.launcher.utilities.FilePermissions.createOwnerOnly( logPath );
            created = true;
        }
        if ( !created ) {
            var newFile = logFile.createNewFile();
            if ( !newFile && !logFile.exists() ) {
                Logger.logError( LocalizationManager.LOG_FILE_NOT_CREATED_TEXT );
            }
        }

        // Tighten perms (idempotent) before the first write. Redaction (auth tokens
        // etc.) is applied at log-write time, but the launcher log also contains file
        // paths, account user names, and other PII that doesn't belong to other
        // accounts on a shared workstation. Best-effort — non-POSIX FS without ACL
        // support silently no-ops.
        com.micatechnologies.minecraft.launcher.utilities.FilePermissions.applyOwnerOnly( logPath );

        /*
         * File print stream
         */
        boolean scheduled = false;
        FileOutputStream fileOutputStream = new FileOutputStream( logFile );
        fileBufferedOutputStream = new BufferedOutputStream( fileOutputStream );
        try {
            logFlushScheduler = Executors.newScheduledThreadPool( 1, r -> {
                Thread t = new Thread( r, "log-flush" );
                t.setDaemon( true );
                return t;
            } );
            logFlushScheduler.scheduleAtFixedRate( () -> {
                try {
                    fileBufferedOutputStream.flush();
                }
                catch ( IOException e ) {
                    Logger.logError( LocalizationManager.get( "log.logger.flushFailed" ) );
                }
            }, 5, 5, TimeUnit.SECONDS );
            scheduled = true;
        }
        catch ( Exception e ) {
            Logger.logError( LocalizationManager.get( "log.logger.flushScheduleFailed" ) );
        }

        /*
         * Original console (System.out) print stream
         */
        PrintStream console = System.out;

        /*
         * Original error console (System.err) print stream
         */
        PrintStream consoleErr = System.err;

        // In full-screen TUI mode the real console belongs to Lanterna — tee-ing log output to it
        // would corrupt the screen. Route logging file-only there; the launcher log is still on disk
        // (and the TUI can tail it), while stray log lines never touch the terminal.
        boolean fileOnly = com.micatechnologies.minecraft.launcher.tui.TuiMode.isEnabled();

        // Create new print stream(s) for System.out and System.err — tee'd to console + file
        // normally, file-only under the TUI.
        PrintStream sysOut;
        PrintStream sysErr;
        if ( scheduled ) {
            sysOut = fileOnly ? new PrintStream( fileBufferedOutputStream )
                              : new PrintStream( new TeeOutputStream( console, fileBufferedOutputStream ) );
            sysErr = fileOnly ? new PrintStream( fileBufferedOutputStream )
                              : new PrintStream( new TeeOutputStream( consoleErr, fileBufferedOutputStream ) );
        }
        else {
            sysOut = fileOnly ? new PrintStream( fileOutputStream )
                              : new PrintStream( new TeeOutputStream( console, fileOutputStream ) );
            sysErr = fileOnly ? new PrintStream( fileOutputStream )
                              : new PrintStream( new TeeOutputStream( consoleErr, fileOutputStream ) );
            Logger.logErrorSilent( LocalizationManager.get( "log.logger.unbufferedFallback" ) );
        }

        // Assign tee-d print streams
        System.setOut( sysOut );
        System.setErr( sysErr );
        Logger.logStd( LocalizationManager.LOG_SYSTEM_INITIALIZED_TEXT );
    }

    /**
     * Rotates log files by renaming the current log to {@code .1}, shifting existing backups ({@code .1} &rarr;
     * {@code .2}, etc.), and deleting backups beyond {@link #MAX_LOG_BACKUPS}.
     *
     * @param logFile the current log file to rotate
     */
    // Package-private (was private) so the rotation sequencing can be tested directly against
    // @TempDir files without needing the log system's global streams initialized.
    static void rotateLogFiles( File logFile )
    {
        String basePath = logFile.getAbsolutePath();

        // Delete the oldest backup if it exists
        File oldest = new File( basePath + "." + MAX_LOG_BACKUPS );
        if ( oldest.exists() ) {
            //noinspection ResultOfMethodCallIgnored
            oldest.delete();
        }

        // Shift existing backups: .2 -> .3, .1 -> .2, etc.
        for ( int i = MAX_LOG_BACKUPS - 1; i >= 1; i-- ) {
            File from = new File( basePath + "." + i );
            File to = new File( basePath + "." + ( i + 1 ) );
            if ( from.exists() ) {
                moveLogBackup( from.toPath(), to.toPath() );
            }
        }

        // Rename current log file to .1
        moveLogBackup( logFile.toPath(), new File( basePath + ".1" ).toPath() );
    }

    /** Moves a log file to a rotated-backup path, replacing any existing target,
     *  and tightens the backup's permissions. {@code File.renameTo} (the old
     *  approach) silently fails on Windows when the target exists or the source is
     *  still open, leaving rotation gaps and unbounded {@code .1} growth — {@code
     *  Files.move(REPLACE_EXISTING)} surfaces the failure so we can at least log it,
     *  and a rotated file inherits the owner-only restriction the live log had. */
    private static void moveLogBackup( java.nio.file.Path from, java.nio.file.Path to )
    {
        try {
            java.nio.file.Files.move( from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING );
            com.micatechnologies.minecraft.launcher.utilities.FilePermissions.applyOwnerOnly( to );
        }
        catch ( IOException e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.logger.rotateFailed", from.getFileName(), e.getClass().getSimpleName() ) );
        }
    }

    /**
     * Log an error with its prefix.
     *
     * @param errorLog error to log
     *
     * @since 1.0
     */
    public static void logError( String errorLog ) {
        // Show error on GUI, if GUI available
        Stage jfxStage = MCLauncherGuiController.getTopStageOrNull();
        if ( jfxStage != null ) {
            GUIUtilities.showErrorMessage( errorLog, jfxStage );
        }

        logErrorSilent( errorLog );
    }

    /**
     * Logs an error and shows it on the GUI without waiting for the user to dismiss it. Use this
     * instead of {@link #logError} wherever the caller may hold a lock: {@code logError} blocks
     * until the dialog closes, and the dialog itself needs the FX thread, which may in turn be
     * waiting on that lock (the dialog's theming reads the config, for one). That froze the
     * launcher for good on, for example, a config write error.
     *
     * @param errorLog error to log
     *
     * @since 2026.10
     */
    public static void logErrorAsync( String errorLog ) {
        logErrorSilent( errorLog );
        Stage jfxStage = MCLauncherGuiController.getTopStageOrNull();
        if ( jfxStage != null ) {
            javafx.application.Platform.runLater( () -> GUIUtilities.showErrorMessage( errorLog, jfxStage ) );
        }
    }

    /**
     * Variant of {@link #logError} for errors whose user-facing message was
     * deliberately structured across multiple lines (bullet lists, paragraph
     * breaks). Routes through {@link GUIUtilities#showErrorMessageMultiline}
     * so the newlines survive — the standard {@code showErrorMessage} path
     * collapses multi-line text to one line as a defense against accidental
     * stack-trace dumps.
     *
     * <p>File / stderr logging is unchanged; the structure is preserved
     * there as well so a debugger reads the same bullets the user sees.</p>
     *
     * @param errorLog multi-line error message to log and display
     *
     * @since 2026.3
     */
    public static void logErrorMultiline( String errorLog ) {
        Stage jfxStage = MCLauncherGuiController.getTopStageOrNull();
        if ( jfxStage != null ) {
            GUIUtilities.showErrorMessageMultiline( errorLog, jfxStage );
        }
        logErrorSilent( errorLog );
    }

    /**
     * Log an error with its prefix and confirm for retry.
     *
     * @param errorLog  error to log
     * @param retryText label/text for the retry confirmation prompt shown on the GUI
     *
     * @return true if retry, false otherwise
     *
     * @since 1.0
     */
    public static boolean logErrorConfirmRetry( String errorLog, String retryText ) {
        // Show error on GUI, if GUI available
        Stage jfxStage = MCLauncherGuiController.getTopStageOrNull();
        boolean retry = false;
        if ( jfxStage != null ) {
            retry = GUIUtilities.showErrorMessageRetry( errorLog, jfxStage, retryText );
        }

        logErrorSilent( errorLog );
        return retry;
    }

    /**
     * Redacts a log message and keeps it on one log entry: a line break inside it becomes an
     * indented continuation line, so text from a pack, a server or the game cannot start a line
     * that looks like a launcher entry of its own, and other control characters (including the
     * escape that starts terminal colour and cursor sequences) become U+FFFD.
     *
     * @param message the message
     *
     * @return the text to print after the prefix
     *
     * @since 2026.12
     */
    static String logLine( String message )
    {
        String redacted = SensitiveDataRedactor.redact( message );
        if ( redacted == null ) {
            return "null";
        }
        StringBuilder out = null;
        for ( int i = 0; i < redacted.length(); i++ ) {
            char c = redacted.charAt( i );
            boolean control = ( c < 0x20 && c != '\t' ) || ( c >= 0x7f && c <= 0x9f );
            if ( !control ) {
                if ( out != null ) {
                    out.append( c );
                }
                continue;
            }
            if ( out == null ) {
                out = new StringBuilder( redacted.length() + 16 ).append( redacted, 0, i );
            }
            if ( c == '\r' && i + 1 < redacted.length() && redacted.charAt( i + 1 ) == '\n' ) {
                continue;
            }
            out.append( c == '\n' || c == '\r' ? "\n    " : "\uFFFD" );
        }
        return out == null ? redacted : out.toString();
    }

    /**
     * Log a silent error with its prefix.
     *
     * @param errorLog silent error to log
     *
     * @since 1.0
     */
    public static void logErrorSilent( String errorLog ) {
        System.err.println( logErrorPrefix + logLine( errorLog ) );
    }

    /**
     * Log a standard message with its prefix
     *
     * @param log message to log
     *
     * @since 1.0
     */
    public static void logStd( String log ) {
        System.out.println( logStdPrefix + logLine( log ) );
    }

    /** Whether {@link #logDebug} is allowed to consult {@link ConfigManager}
     *  for the debug-logging toggle. Defaults to {@code false} so the
     *  earliest bootstrap-phase debug logs (e.g. from
     *  {@link com.micatechnologies.minecraft.launcher.utilities.SingleInstanceLock#tryAcquire})
     *  don't trigger a {@code ConfigStore.loadFromDisk} BEFORE
     *  {@code GameModeManager} has been initialized — which used to
     *  resolve the config path to the current working directory (server-
     *  mode fallback) and load a stale empty state into the in-memory
     *  JSON. Subsequent writes would land in the correct
     *  {@code ~/.MicaMinecraftLauncherDEV} folder while reads continued
     *  to use the stale cwd-loaded JSON — losing every config change
     *  the user made the previous session. The launcher flips this to
     *  true via {@link #enableConfigBackedDebugLogging} after
     *  {@code parseLauncherArgs} has run. In dev mode debug is also
     *  unconditionally enabled (matching {@code getDebugLogging}'s dev
     *  short-circuit), so visibility doesn't depend on the flag flip.
     */
    private static volatile boolean configBackedDebugReady = false;

    /** The user's debug-logging setting, cached so {@link #logDebug} never takes the config locks.
     *  Reading it through ConfigManager on every debug line made the config writer (which logs
     *  while holding ConfigStore's lock) take ConfigManager's lock, the reverse of every config
     *  getter's order: an intermittent deadlock. Kept current by {@link #setDebugLoggingEnabled}. */
    private static volatile boolean debugLoggingEnabled = false;

    /**
     * Marks the launcher as past the game-mode bootstrap so {@link #logDebug}
     * is safe to consult {@link ConfigManager#getDebugLogging()}. Must be
     * called after {@code GameModeManager.setCurrentGameMode} so the
     * config-path resolver uses the right per-mode folder.
     */
    public static void enableConfigBackedDebugLogging() {
        debugLoggingEnabled = ConfigManager.getDebugLogging();
        configBackedDebugReady = true;
    }

    /**
     * Updates the cached debug-logging setting. Called when the setting is saved.
     *
     * @param enabled whether debug lines are logged
     *
     * @since 2026.10
     */
    public static void setDebugLoggingEnabled( boolean enabled ) {
        debugLoggingEnabled = enabled;
    }

    /**
     * Log a debug message with its prefix
     *
     * @param debugLog debug message to log
     *
     * @since 1.0
     */
    public static void logDebug( String debugLog ) {
        // Dev mode: always print debug (matches the long-standing
        // contract — the dev launcher is verbose by default). Production
        // mode: gate on the user-configured flag, but only after the
        // bootstrap has progressed far enough that consulting
        // ConfigManager is safe — see configBackedDebugReady doc above.
        if ( LauncherConstants.LAUNCHER_IS_DEV ) {
            System.out.println( logDebugPrefix + logLine( debugLog ) );
            return;
        }
        if ( !configBackedDebugReady ) {
            return;
        }
        if ( debugLoggingEnabled ) {
            System.out.println( logDebugPrefix + logLine( debugLog ) );
        }
    }

    /**
     * Log a throwable.
     *
     * @param throwable error to log
     *
     * @since 1.0
     */
    public static void logThrowable( Throwable throwable ) {
        // Redact the full stack trace (message + causes) before it lands in the
        // log — an exception message can embed a token (e.g. an IOException whose
        // message contains a URL with a token query param).
        java.io.StringWriter sw = new java.io.StringWriter();
        throwable.printStackTrace( new java.io.PrintWriter( sw ) );
        System.err.print( SensitiveDataRedactor.redact( sw.toString() ) );
    }

    /**
     * Log a warning with its prefix, surfacing it on the GUI as a <em>non-modal</em>
     * toast notification when a GUI is up.
     *
     * <p>This used to show a {@code WINDOW_MODAL} alert via
     * {@code GUIUtilities.showWarningMessage}, which (a) blocked the calling thread until
     * the user dismissed the dialog — a download/verify worker that logged a warning
     * simply stopped — and (b) blocked all input to the owner window. A burst of warnings
     * from parallel background threads stacked modal dialogs on nested FX event loops;
     * if one landed behind the main window (or its owner was hidden by a screen
     * transition), the launcher froze with no visible way to recover. Warnings are
     * fire-and-forget by contract, so a passive toast + the log line carries the same
     * information without ever blocking a thread or the UI.</p>
     *
     * @param warningLog warning to log
     *
     * @since 1.0
     */
    public static void logWarning( String warningLog ) {
        Stage jfxStage = MCLauncherGuiController.getTopStageOrNull();
        if ( jfxStage != null ) {
            com.micatechnologies.minecraft.launcher.utilities.NotificationManager.warn(
                    LocalizationManager.get( "dialog.alert.warning.title" ), warningLog );
        }

        logWarningSilent( warningLog );
    }

    /**
     * Log a silent warning with its prefix.
     *
     * @param warningLog warning to log
     *
     * @since 1.0
     */
    public static void logWarningSilent( String warningLog ) {
        System.err.println( logWarnPrefix + logLine( warningLog ) );
    }

    /**
     * Log a silent warning with caller-supplied context plus the Throwable's
     * concrete class and message. Standardizes the "operation failed
     * (NPE): tkStage was null"-style format that catch blocks have been
     * spelling out by hand. Use over the plain string overload when logging
     * an exception so the class name is always present — easier to grep,
     * easier to recognise a recurring failure mode.
     *
     * <p>The stack trace itself is NOT printed here; pair this with
     * {@link #logThrowable(Throwable)} when the trace also matters.
     *
     * @param prefix    caller-supplied "what was being attempted" message —
     *                  e.g. {@code "MacOsVibrancy: NSWindow appearance set"}.
     *                  Must not be null; pass an empty string if there's
     *                  nothing useful to add beyond the exception itself.
     * @param throwable the caught exception; null falls back to logging
     *                  just the prefix.
     *
     * @since 3.5
     */
    public static void logWarningSilent( String prefix, Throwable throwable ) {
        if ( throwable == null ) {
            logWarningSilent( prefix );
            return;
        }
        String klass = throwable.getClass().getSimpleName();
        String msg = throwable.getMessage();
        if ( prefix == null || prefix.isEmpty() ) {
            logWarningSilent( klass + ( msg == null ? "" : ": " + msg ) );
        }
        else {
            logWarningSilent( msg == null
                              ? LocalizationManager.format( "log.logger.operationFailed", prefix, klass )
                              : LocalizationManager.format( "log.logger.operationFailedMessage", prefix, klass,
                                                            msg ) );
        }
    }
}
