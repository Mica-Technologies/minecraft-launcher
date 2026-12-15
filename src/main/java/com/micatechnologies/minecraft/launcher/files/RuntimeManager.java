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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.consts.RuntimeConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiController;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherProgressGui;
import com.micatechnologies.minecraft.launcher.utilities.ArchiveExtractor;
import com.micatechnologies.minecraft.launcher.utilities.FileUtilities;
import com.micatechnologies.minecraft.launcher.utilities.HashUtilities;
import com.micatechnologies.minecraft.launcher.utilities.JsonHelper;
import com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities;
import com.micatechnologies.minecraft.launcher.utilities.SystemUtilities;
import io.github.palexdev.materialfx.controls.MFXProgressBar;
import org.apache.commons.io.FileUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Class for managing the download and usage of JREs required for Minecraft. Uses Mojang's official Java runtime
 * distribution to ensure compatibility with all Minecraft versions. Supports multiple runtime components
 * (jre-legacy, java-runtime-alpha, java-runtime-beta, java-runtime-gamma, java-runtime-delta, java-runtime-epsilon).
 *
 * @author Mica Technologies
 * @version 3.0
 * @since 1.1
 */
public class RuntimeManager
{
    /**
     * Cache of verified Java executable paths keyed by runtime component name.
     */
    private static final Map< String, String > verifiedPaths = new ConcurrentHashMap<>();

    /**
     * Cache of verified Java version strings keyed by runtime component name.
     */
    private static final Map< String, String > verifiedVersions = new ConcurrentHashMap<>();

    /**
     * Per-component lock objects used to serialize verification/installation of a
     * given runtime. Two concurrent requests for the same component must not both
     * download and extract into the same runtime folder; distinct components still
     * install in parallel.
     */
    private static final Map< String, Object > runtimeLocks = new ConcurrentHashMap<>();

    /**
     * Returns the lock object guarding installation of the given runtime component,
     * creating it on first use.
     *
     * @param component the runtime component name
     *
     * @return a stable lock object for that component
     */
    private static Object runtimeLockFor( String component ) {
        return runtimeLocks.computeIfAbsent( component, k -> new Object() );
    }

    /**
     * Cached Mojang runtime index JSON.
     */
    private static JsonObject runtimeIndex = null;

    /**
     * When {@link #runtimeIndex} was last fetched (epoch ms), so the cache can
     * expire instead of pinning a stale index for the whole JVM lifetime. The
     * launcher's in-JVM restart loop means a single process can span many hours;
     * the background update-check that consults this index expects reasonably
     * fresh data.
     */
    private static long runtimeIndexFetchedMs = 0L;

    /**
     * How long a fetched {@link #runtimeIndex} stays valid before a re-fetch.
     */
    private static final long RUNTIME_INDEX_TTL_MS = 10L * 60L * 1000L;

    /**
     * Verifies the Mojang runtime for the given component name, downloading files as needed.
     *
     * @param component  the Mojang runtime component name (e.g. "jre-legacy", "java-runtime-gamma")
     * @param showProgress whether to show a progress GUI window
     *
     * @since 3.0
     */
    /**
     * Functional interface for receiving runtime verification progress updates.
     */
    @FunctionalInterface
    public interface RuntimeProgressCallback
    {
        /**
         * Invoked with a human-readable status update as runtime verification or
         * installation progresses. Used by callers that embed the runtime flow
         * inside another progress display instead of the standalone progress GUI.
         *
         * @param statusText the localized status text describing the current step
         */
        void onProgress( String statusText );
    }

    /**
     * Verifies the Mojang runtime for the given component name, downloading files as needed.
     *
     * @param component  the Mojang runtime component name
     * @param showProgress whether to show a progress GUI window
     */
    public static void verifyRuntime( String component, boolean showProgress ) {
        verifyRuntime( component, showProgress, null );
    }

    /**
     * Verifies the Mojang runtime with an optional progress callback for inline status updates.
     *
     * @param component        the Mojang runtime component name
     * @param showProgress     whether to show a standalone progress GUI window
     * @param progressCallback optional callback for status text updates (used when embedded in another progress flow)
     */
    public static void verifyRuntime( String component, boolean showProgress, RuntimeProgressCallback progressCallback ) {
        // The name comes from a loader or game profile and becomes a folder name: refuse
        // anything but a plain runtime name before touching the disk.
        if ( !isRuntimeComponentName( component ) ) {
            Logger.logError( LocalizationManager.format( "runtime.error.badComponent", String.valueOf( component ) ) );
            return;
        }
        // Serialize installation per component so two concurrent requests for the same
        // runtime can't both fall through the check-then-act and download/extract into
        // the same folder at once (interleaved writes -> corrupt install). Distinct
        // components still install concurrently.
        synchronized ( runtimeLockFor( component ) ) {
            verifyRuntimeImpl( component, showProgress, progressCallback );
        }
    }

    /**
     * Core implementation of runtime verification, run under the per-component lock.
     * Routes the {@code jre-legacy} component to {@link #verifyLegacyJre}; otherwise
     * resolves the component from the Mojang runtime index, takes a fast path when an
     * installed runtime is already present (queuing a background update check), or
     * downloads and SHA-1-verifies every manifest file (in parallel) and writes the
     * version marker. The resolved Java path/version are stored in the verification
     * caches; failures fall back to an existing install or the system {@code java}.
     *
     * @param component        the Mojang runtime component name
     * @param showProgress     whether to open a standalone progress GUI window
     * @param progressCallback optional inline progress callback, or {@code null}
     */
    private static void verifyRuntimeImpl( String component, boolean showProgress, RuntimeProgressCallback progressCallback ) {
        // Mojang's jre-legacy is Java 8u51, which is too old for Forge (needs 8u121+ for sun.misc.ObjectInputFilter).
        // Use Bell-SW Liberica 8u392 instead, which is the last known-good JRE 8 for Minecraft + Forge.
        if ( "jre-legacy".equals( component ) ) {
            verifyLegacyJre( showProgress, progressCallback );
            return;
        }

        MCLauncherProgressGui progressWindow = null;
        if ( showProgress ) {
            try {
                if ( MCLauncherGuiController.shouldCreateGui() ) {
                    progressWindow = MCLauncherGuiController.goToProgressGui();
                }
            }
            catch ( IOException e ) {
                Logger.logError( LocalizationManager.get( "log.runtimeManager.progressGuiLoadFailed" ) );
                Logger.logThrowable( e );
            }
        }

        String label = LocalizationManager.format( "runtime.label.named", component );
        reportProgress( progressWindow, progressCallback, label,
                        LocalizationManager.get( "runtime.status.checking" ), 5 );

        String runtimeFolderPath = getComponentRuntimeFolderPath( component );
        File runtimeFolder = SynchronizedFileManager.getSynchronizedFile( runtimeFolderPath );
        runtimeFolder.mkdirs();

        String newJavaPath = null;
        String newJavaVersion = null;

        // Fast path: a runtime is already installed (version marker + java exec
        // both present). Trust it and resolve immediately, WITHOUT the synchronous
        // Mojang index fetch below — that ~500 KB round trip otherwise blocks every
        // launch (even fully warm) on the network, stalling up to ~40 s on a flaky
        // link before the cached fallback. We can't tell from disk alone whether a
        // newer runtime exists, so the update check runs in the background: if
        // Mojang ships a newer versionName it drops the version marker, and the
        // NEXT launch falls through to a full verify + install.
        File installedVersionFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
        File installedJavaExec = new File( runtimeFolderPath, RuntimeConstants.getJavaExecPathForOs() );
        if ( installedVersionFile.exists() && installedJavaExec.exists() ) {
            String installedVersion;
            try {
                installedVersion = org.apache.commons.io.FileUtils.readFileToString(
                        installedVersionFile, "UTF-8" ).trim();
            }
            catch ( IOException e ) {
                installedVersion = "Unknown";
            }
            Logger.logStd( LocalizationManager.format( "log.runtimeManager.alreadyInstalledBgCheck",
                                                       component, installedVersion ) );
            verifiedPaths.put( component, installedJavaExec.getAbsolutePath() );
            verifiedVersions.put( component, installedVersion );
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.alreadyInstalled" ), 100 );
            final String installedVersionFinal = installedVersion;
            SystemUtilities.spawnNewTask(
                    () -> backgroundRuntimeUpdateCheck( component, runtimeFolderPath, installedVersionFinal ) );
            return;
        }

        // A pending update (the background check drops the version marker) installs into
        // this same folder. While a running game uses this runtime that would overwrite the
        // files under it (and fail outright on Windows, which locks them), so keep using the
        // installed runtime and leave the update for a launch when it is free.
        if ( isInUse( component ) && installedJavaExec.exists() ) {
            Logger.logStd( LocalizationManager.format( "log.runtimeManager.inUseDeferUpdate", component ) );
            verifiedPaths.put( component, installedJavaExec.getAbsolutePath() );
            verifiedVersions.put( component, "" );
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.alreadyInstalled" ), 100 );
            return;
        }

        try {
            // Get the Mojang runtime index
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.fetchingIndex" ), 10 );
            JsonObject index = getMojangRuntimeIndex();
            String platform = RuntimeConstants.getMojangPlatformKey();

            if ( !index.has( platform ) ) {
                throw new Exception( LocalizationManager.format( "runtime.error.platformNotFound", platform ) );
            }

            JsonObject platformObj = index.getAsJsonObject( platform );
            if ( !platformObj.has( component ) ) {
                throw new Exception( LocalizationManager.format( "runtime.error.componentNotFound",
                                                                 component, platform ) );
            }

            JsonArray componentArray = platformObj.getAsJsonArray( component );
            if ( componentArray.isEmpty() ) {
                throw new Exception( LocalizationManager.format( "runtime.error.noEntries", component, platform ) );
            }

            JsonObject componentEntry = componentArray.get( 0 ).getAsJsonObject();
            JsonObject manifestObj = JsonHelper.getRequiredJsonObject( componentEntry, "manifest" );
            String manifestUrl = JsonHelper.getRequiredString( manifestObj, "url" );
            String manifestSha1 = manifestObj.has( "sha1" ) && manifestObj.get( "sha1" ).isJsonPrimitive()
                                  ? manifestObj.get( "sha1" ).getAsString() : null;
            if ( !manifestUrl.regionMatches( true, 0, "https://", 0, 8 ) ) {
                throw new IOException( LocalizationManager.format( "runtime.error.manifestNotHttps", component ) );
            }
            if ( manifestSha1 == null || !manifestSha1.matches( "[0-9a-fA-F]{40}" ) ) {
                throw new IOException( LocalizationManager.format( "runtime.error.manifestNoHash", component ) );
            }
            JsonObject versionObj = JsonHelper.getRequiredJsonObject( componentEntry, "version" );
            String versionName = JsonHelper.getRequiredString( versionObj, "name" );

            // Check if we already have this version installed
            File versionFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
            if ( versionFile.exists() ) {
                String installedVersion = org.apache.commons.io.FileUtils.readFileToString( versionFile,
                                                                                             "UTF-8" ).trim();
                File javaExec = new File( runtimeFolderPath, RuntimeConstants.getJavaExecPathForOs() );
                if ( installedVersion.equals( versionName ) && javaExec.exists() ) {
                    Logger.logStd( LocalizationManager.format( "log.runtimeManager.alreadyInstalled",
                                                               component, versionName ) );
                    newJavaPath = javaExec.getAbsolutePath();
                    newJavaVersion = versionName;
                    reportProgress( progressWindow, progressCallback, label,
                                    LocalizationManager.get( "runtime.status.alreadyInstalled" ), 100 );
                    verifiedPaths.put( component, newJavaPath );
                    verifiedVersions.put( component, newJavaVersion );
                    return;
                }
            }

            // Download the file manifest
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.downloadingManifest" ), 15 );
            File manifestFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_MANIFEST_FILE_NAME );
            NetworkUtilities.downloadFileFromURL( manifestUrl, manifestFile );
            // The index names the manifest's SHA-1; a manifest that does not match it is not used.
            if ( !HashUtilities.verifySHA1( manifestFile, manifestSha1 ) ) {
                java.nio.file.Files.deleteIfExists( manifestFile.toPath() );
                throw new IOException( LocalizationManager.format( "runtime.error.manifestHash", component ) );
            }
            JsonObject manifest = FileUtilities.readAsJsonObject( manifestFile );
            JsonObject files = manifest.getAsJsonObject( "files" );

            // Count total files for progress
            int totalFiles = files.entrySet().size();

            Logger.logStd( LocalizationManager.format( "log.runtimeManager.installing",
                                                       component, versionName, totalFiles ) );

            // From here the folder's files change. Drop the version marker first, so a run that
            // fails part-way leaves no marker and the folder isn't mistaken for a complete
            // runtime (by the fallback below, or by the next launch).
            java.nio.file.Files.deleteIfExists( versionFile.toPath() );

            // Process each file entry. Each "relativePath" is attacker-controllable in
            // principle (Mojang publishes the manifest, but defense-in-depth: a path
            // like "../../launcher/config.json" would escape the runtime folder). Treat
            // the runtime folder as the containment root and reject anything that
            // resolves outside, mirroring the same check ArchiveExtractor uses.
            final java.nio.file.Path runtimeBase = runtimeFolder.toPath()
                                                                .toAbsolutePath()
                                                                .normalize();

            // First pass (sequential): validate entry names, create directories, and
            // collect the file entries that need downloading. Directories must exist
            // before the parallel file writes below target them.
            final java.util.concurrent.atomic.AtomicInteger processedCounter =
                    new java.util.concurrent.atomic.AtomicInteger( 0 );
            final int totalFilesFinal = totalFiles;
            final MCLauncherProgressGui progressWindowFinal = progressWindow;
            List< java.util.concurrent.Callable< Void > > fileTasks = new ArrayList<>();
            for ( Map.Entry< String, JsonElement > entry : files.entrySet() ) {
                String relativePath = entry.getKey();
                JsonObject fileEntry = entry.getValue().getAsJsonObject();
                String type = JsonHelper.getRequiredString( fileEntry, "type" );

                if ( isUnsafeRuntimeManifestEntryName( relativePath ) ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.runtimeManager.unsafeEntryName", relativePath ) );
                    continue;
                }
                java.nio.file.Path resolved = resolveWithinRuntimeBase( runtimeBase, relativePath );
                if ( resolved == null ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.runtimeManager.entryEscapesBase", relativePath ) );
                    continue;
                }
                final File localFile = resolved.toFile();

                if ( "directory".equals( type ) ) {
                    localFile.mkdirs();
                }
                else if ( "file".equals( type ) ) {
                    JsonObject downloads = JsonHelper.getRequiredJsonObject( fileEntry, "downloads" );
                    JsonObject rawDownload = JsonHelper.getRequiredJsonObject( downloads, "raw" );
                    final String sha1 = JsonHelper.getRequiredString( rawDownload, "sha1" );
                    final String url = JsonHelper.getRequiredString( rawDownload, "url" );
                    if ( !url.regionMatches( true, 0, "https://", 0, 8 ) ) {
                        throw new IOException( LocalizationManager.format( "runtime.error.fileNotHttps", component ) );
                    }
                    final boolean executable = fileEntry.has( "executable" )
                            && fileEntry.get( "executable" ).getAsBoolean();
                    final String relativePathFinal = relativePath;
                    fileTasks.add( () -> {
                        // Only download if file doesn't exist or hash doesn't match
                        if ( !localFile.exists() || !HashUtilities.verifySHA1( localFile, sha1 ) ) {
                            localFile.getParentFile().mkdirs();
                            // Post-download integrity gate: the manifest's SHA-1 must hold
                            // for the bytes actually received, otherwise the mismatched
                            // file would be installed and executed as the JRE this session.
                            // Bounded retry absorbs transient corruption.
                            final int maxAttempts = 3;
                            boolean downloadVerified = false;
                            for ( int attempt = 1; attempt <= maxAttempts && !downloadVerified; attempt++ ) {
                                NetworkUtilities.downloadFileFromURL( url, localFile );
                                downloadVerified = HashUtilities.verifySHA1( localFile, sha1 );
                                if ( !downloadVerified ) {
                                    //noinspection ResultOfMethodCallIgnored
                                    localFile.delete();
                                    Logger.logWarningSilent( LocalizationManager.format( "log.runtimeManager.hashRetry", attempt, maxAttempts, relativePathFinal ) );
                                }
                            }
                            if ( !downloadVerified ) {
                                throw new IOException( LocalizationManager.format(
                                        "runtime.error.fileHashFailed", maxAttempts, relativePathFinal, url ) );
                            }
                        }

                        // Set executable permission if needed
                        if ( executable ) {
                            localFile.setExecutable( true );
                        }

                        int done = processedCounter.incrementAndGet();
                        if ( progressWindowFinal != null && done % 20 == 0 ) {
                            double pct = 15 + ( 80.0 * done / totalFilesFinal );
                            reportProgress( progressWindowFinal, progressCallback, label,
                                            LocalizationManager.format( "runtime.status.installingFiles",
                                                                        done, totalFilesFinal ), pct );
                        }
                        return null;
                    } );
                }
                // Skip "link" type entries on Windows (symlinks require elevated privileges)
            }

            // Second pass (parallel): a runtime is ~500-700 small files; downloading
            // them one at a time made first install take minutes. Latency-bound, so
            // allow more concurrency than core count.
            if ( !fileTasks.isEmpty() ) {
                int poolSize = Math.max( 1, Math.min( fileTasks.size(),
                        Math.max( 12, Runtime.getRuntime().availableProcessors() ) ) );
                java.util.concurrent.ExecutorService filePool =
                        java.util.concurrent.Executors.newFixedThreadPool( poolSize );
                List< java.util.concurrent.Future< Void > > futures;
                try {
                    // Carry this launch's download scope onto the pool threads.
                    List< java.util.concurrent.Callable< Void > > scoped = new ArrayList<>();
                    for ( java.util.concurrent.Callable< Void > task : fileTasks ) {
                        scoped.add( NetworkUtilities.inCurrentScope( task ) );
                    }
                    futures = filePool.invokeAll( scoped );
                }
                catch ( InterruptedException ie ) {
                    filePool.shutdownNow();
                    Thread.currentThread().interrupt();
                    throw new IOException( LocalizationManager.get( "runtime.error.interrupted" ), ie );
                }
                finally {
                    filePool.shutdown();
                }
                // Surface the first per-file failure.
                for ( java.util.concurrent.Future< Void > f : futures ) {
                    try {
                        f.get();
                    }
                    catch ( InterruptedException ie ) {
                        Thread.currentThread().interrupt();
                        throw new IOException( LocalizationManager.get( "runtime.error.interrupted" ), ie );
                    }
                    catch ( java.util.concurrent.ExecutionException ee ) {
                        Throwable cause = ee.getCause();
                        throw new IOException( LocalizationManager.format( "runtime.error.fileFailed",
                                String.valueOf( cause == null ? ee.getMessage() : cause.getMessage() ) ), cause );
                    }
                }
            }

            // Write version marker
            org.apache.commons.io.FileUtils.writeStringToFile( versionFile, versionName, "UTF-8" );

            // Resolve java executable path
            File javaExec = new File( runtimeFolderPath, RuntimeConstants.getJavaExecPathForOs() );
            if ( javaExec.exists() ) {
                newJavaPath = javaExec.getAbsolutePath();
                newJavaVersion = versionName;
                Logger.logStd( LocalizationManager.format( "log.runtimeManager.installedSuccess",
                                                           component, versionName ) );
            }
            else {
                // Try finding java executable by searching
                Logger.logError( LocalizationManager.format( "log.runtimeManager.javaExecNotFound",
                                                             javaExec.getAbsolutePath() ) );
                newJavaPath = findJavaExecutable( runtimeFolder );
                newJavaVersion = versionName;
                if ( newJavaPath == null ) {
                    // No java in the runtime we just installed. Falling back to whatever "java" is
                    // on PATH launched games on the wrong Java version; fail the step instead.
                    throw new IllegalStateException(
                            LocalizationManager.get( "log.runtimeManager.javaExecMissing" ) );
                }
            }
        }
        catch ( Exception e ) {
            Logger.logError( LocalizationManager.format( "log.runtimeManager.installFailed",
                                                         component, e.getMessage() ) );
            Logger.logThrowable( e );
            // Use the existing runtime only when it is known to be whole: the version marker is
            // written last on success and dropped before an install starts changing files, so it
            // is there only if this attempt failed before touching anything (offline, say). A
            // cancel is never papered over.
            File javaExec = new File( runtimeFolderPath, RuntimeConstants.getJavaExecPathForOs() );
            File marker = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
            if ( Thread.currentThread().isInterrupted() || e instanceof java.io.InterruptedIOException
                    || !marker.isFile() || !javaExec.exists() ) {
                throw new IllegalStateException( LocalizationManager.format(
                        "log.runtimeManager.installFailed", component, e.getMessage() ), e );
            }
            {
                newJavaPath = javaExec.getAbsolutePath();
                File versionFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
                try {
                    newJavaVersion = org.apache.commons.io.FileUtils.readFileToString( versionFile, "UTF-8" ).trim();
                }
                catch ( Exception ignored ) {
                    newJavaVersion = "Unknown";
                }
                Logger.logStd( LocalizationManager.format( "log.runtimeManager.usingExisting", newJavaPath ) );
            }
        }

        reportProgress( progressWindow, progressCallback, label,
                        LocalizationManager.get( "runtime.status.completed" ), 100 );

        verifiedPaths.put( component, newJavaPath );
        verifiedVersions.put( component, newJavaVersion );
    }

    /**
     * Gets the Java executable path for the specified runtime component. Verifies/downloads on demand.
     *
     * @param component the Mojang runtime component name
     *
     * @return the path to the Java executable
     *
     * @since 3.0
     */
    public static String getJavaPath( String component ) {
        if ( !verifiedPaths.containsKey( component ) ) {
            verifyRuntime( component, false );
        }
        return verifiedPaths.get( component );
    }

    /**
     * Gets the Java version string for the specified runtime component.
     *
     * @param component the runtime component name
     *
     * @return the version string, or null if not verified
     *
     * @since 3.0
     */
    public static String getJavaVersion( String component ) {
        return verifiedVersions.get( component );
    }

    /** Running game processes per runtime component, so nothing replaces a runtime in use. */
    private static final Map< String, java.util.Set< Process > > inUse = new ConcurrentHashMap<>();

    /**
     * Records that a game process runs on a runtime. The record drops itself when the process
     * exits.
     *
     * @param component the runtime component
     * @param process   the game process
     *
     * @since 2026.10
     */
    public static void markInUse( String component, Process process )
    {
        if ( component == null || process == null ) {
            return;
        }
        java.util.Set< Process > set = inUse.computeIfAbsent( component, k -> ConcurrentHashMap.newKeySet() );
        set.add( process );
        process.onExit().thenRun( () -> set.remove( process ) );
    }

    /**
     * Whether a running game uses a runtime.
     *
     * @param component the runtime component
     *
     * @return {@code true} while any game process on it is alive
     *
     * @since 2026.10
     */
    public static boolean isInUse( String component )
    {
        java.util.Set< Process > set = component == null ? null : inUse.get( component );
        if ( set == null ) {
            return false;
        }
        set.removeIf( p -> !p.isAlive() );
        return !set.isEmpty();
    }

    /**
     * Deletes the runtime installation for the specified component.
     *
     * @param component the runtime component name
     *
     * @throws IOException if unable to delete the runtime
     *
     * @since 3.0
     */
    public static void clearRuntime( String component ) throws IOException {
        if ( !isRuntimeComponentName( component ) ) {
            throw new IOException( "Not a runtime name: " + component );
        }
        if ( isInUse( component ) ) {
            throw new IOException( LocalizationManager.format( "runtime.error.inUse", component ) );
        }
        String folderPath = getComponentRuntimeFolderPath( component );
        File folder = SynchronizedFileManager.getSynchronizedFile( folderPath );
        if ( folder.exists() ) {
            FileUtils.deleteDirectory( folder );
        }
        verifiedPaths.remove( component );
        verifiedVersions.remove( component );
    }

    /**
     * Returns a list of installed runtime entries with component name, version, and size.
     *
     * @return list of installed runtime info maps
     *
     * @since 3.0
     */
    public static List< Map< String, String > > getInstalledRuntimes() {
        String runtimeRootPath = LocalPathManager.getLauncherRuntimeFolderPath();
        return getInstalledRuntimes( SynchronizedFileManager.getSynchronizedFile( runtimeRootPath ) );
    }

    /**
     * Scans {@code runtimeRoot} for installed runtime component subfolders (a version marker file
     * present) and returns their component name, version, and on-disk size.
     *
     * @param runtimeRoot the runtime root folder to scan
     *
     * @return list of installed runtime info maps
     *
     * @since 3.0
     */
    // Package-private (extracted from getInstalledRuntimes()) so the scan can be tested against a
    // @TempDir instead of the real launcher runtime folder under the user's data directory.
    static List< Map< String, String > > getInstalledRuntimes( File runtimeRoot ) {
        List< Map< String, String > > runtimes = new ArrayList<>();
        if ( !runtimeRoot.exists() || !runtimeRoot.isDirectory() ) {
            return runtimes;
        }

        File[] children = runtimeRoot.listFiles();
        if ( children == null ) {
            return runtimes;
        }

        for ( File child : children ) {
            if ( !child.isDirectory() ) {
                continue;
            }

            File versionFile = new File( child, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
            if ( !versionFile.exists() ) {
                continue;
            }

            Map< String, String > info = new LinkedHashMap<>();
            info.put( "component", child.getName() );
            try {
                info.put( "version", org.apache.commons.io.FileUtils.readFileToString( versionFile, "UTF-8" ).trim() );
            }
            catch ( IOException e ) {
                // Empty, not a word: this map feeds UI text, and callers localize the
                // "version unknown" case themselves.
                info.put( "version", "" );
            }
            info.put( "path", child.getAbsolutePath() );

            long sizeBytes = FileUtils.sizeOfDirectory( child );
            long sizeMB = sizeBytes / ( 1024 * 1024 );
            info.put( "sizeMB", String.valueOf( sizeMB ) );

            runtimes.add( info );
        }

        return runtimes;
    }

    // --- Backward-compatible wrappers (use component names internally) ---

    /**
     * Verifies a runtime by Java major version. Maps the major version to the default component name.
     *
     * @param majorVersion the Java major version
     * @param showProgress whether to show progress GUI
     *
     * @since 2.0
     */
    public static void verifyJre( int majorVersion, boolean showProgress ) {
        verifyRuntime( majorVersionToComponent( majorVersion ), showProgress );
    }

    /**
     * Verifies a runtime by Java major version with progress GUI.
     *
     * @param majorVersion the Java major version
     *
     * @since 2.0
     */
    public static void verifyJre( int majorVersion ) {
        verifyJre( majorVersion, true );
    }

    /**
     * Gets the Java executable path for the specified major version.
     *
     * @param majorVersion the Java major version
     *
     * @return the path to the Java executable
     *
     * @since 2.0
     */
    public static String getJavaPath( int majorVersion ) {
        return getJavaPath( majorVersionToComponent( majorVersion ) );
    }

    /**
     * Gets the Java version string for the specified major version.
     *
     * @param majorVersion the Java major version
     *
     * @return the version string
     *
     * @since 2.0
     */
    public static String getJavaVersion( int majorVersion ) {
        return getJavaVersion( majorVersionToComponent( majorVersion ) );
    }

    /**
     * Deletes the runtime for the specified major version.
     *
     * @param majorVersion the Java major version
     *
     * @throws IOException if unable to delete
     *
     * @since 2.0
     */
    public static void clearRuntime( int majorVersion ) throws IOException {
        clearRuntime( majorVersionToComponent( majorVersion ) );
    }

    /**
     * Verifies (downloading if needed) the legacy JRE 8 runtime, showing the progress GUI.
     * Convenience wrapper for {@code verifyJre( 8 )}.
     *
     * @since 1.0
     */
    public static void verifyJre8() { verifyJre( 8 ); }

    /**
     * Deletes the installed legacy JRE 8 runtime from disk and evicts its cached
     * path/version. Convenience wrapper for {@code clearRuntime( 8 )}.
     *
     * @throws IOException if the runtime folder cannot be deleted
     *
     * @since 1.0
     */
    public static void clearJre8() throws IOException { clearRuntime( 8 ); }

    /**
     * Gets the Java executable path for the legacy JRE 8 runtime, verifying/downloading
     * it on demand. Convenience wrapper for {@code getJavaPath( 8 )}.
     *
     * @return the path to the JRE 8 Java executable
     *
     * @since 1.0
     */
    public static String getJre8Path() { return getJavaPath( 8 ); }

    /**
     * Gets the version string for the legacy JRE 8 runtime.
     * Convenience wrapper for {@code getJavaVersion( 8 )}.
     *
     * @return the JRE 8 version string, or {@code null} if not yet verified
     *
     * @since 1.0
     */
    public static String getJre8Version() { return getJavaVersion( 8 ); }

    // --- Legacy JRE 8 via Bell-SW Liberica (Mojang's 8u51 is too old for Forge) ---

    /**
     * Bell-SW Liberica API URL for JRE 8u392 (last known-good for Minecraft + Forge).
     */
    private static final String LIBERICA_JRE8_API_TEMPLATE
            = "https://api.bell-sw.com/v1/liberica/releases?version-feature=8&version-update=392&bitness=64&installation-type=archive&os={OS}&arch={ARCH}&bundle-type=jre";

    /**
     * Verifies/downloads the legacy JRE 8 using Bell-SW Liberica 8u392 instead of
     * Mojang's too-old 8u51. Resolves the Liberica release for the current OS/arch
     * from the Bell-SW API, downloads and SHA-1-verifies the archive, extracts it
     * (with containment hardening via {@link ArchiveExtractor}), restores execute
     * bits on the extracted binaries, and records the resolved path/version in the
     * verification caches. On any failure it falls back to the system {@code java}.
     *
     * @param showProgress     whether to open a standalone progress GUI window
     * @param progressCallback optional inline progress callback, or {@code null}
     */
    private static void verifyLegacyJre( boolean showProgress, RuntimeProgressCallback progressCallback ) {
        String component = "jre-legacy";
        MCLauncherProgressGui progressWindow = null;
        if ( showProgress ) {
            try {
                if ( MCLauncherGuiController.shouldCreateGui() ) {
                    progressWindow = MCLauncherGuiController.goToProgressGui();
                }
            }
            catch ( IOException e ) {
                Logger.logError( LocalizationManager.get( "log.runtimeManager.progressGuiLoadFailedLegacy" ) );
            }
        }

        String label = LocalizationManager.get( "runtime.label.legacy" );
        reportProgress( progressWindow, progressCallback, label,
                        LocalizationManager.get( "runtime.status.checking" ), 5 );

        String runtimeFolderPath = getComponentRuntimeFolderPath( component );
        File runtimeFolder = SynchronizedFileManager.getSynchronizedFile( runtimeFolderPath );
        runtimeFolder.mkdirs();

        String newJavaPath = null;
        String newJavaVersion = null;

        try {
            // Build API URL for current OS
            String[] osArch = resolveLibericaOsArch();
            String apiUrl = buildLibericaApiUrl( osArch[ 0 ], osArch[ 1 ] );

            // Download API info
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.fetchingJre8Info" ), 15 );
            String apiDataFileName = "jre-legacy.api.json";
            File apiFile = new File( runtimeFolderPath, apiDataFileName );

            JsonArray apiData = null;
            try {
                NetworkUtilities.downloadFileFromURL( apiUrl, apiFile, "application/json" );
                apiData = FileUtilities.readAsJsonArray( apiFile );
            }
            catch ( Exception e ) {
                if ( apiFile.exists() ) {
                    apiData = FileUtilities.readAsJsonArray( apiFile );
                    Logger.logWarningSilent( LocalizationManager.get( "log.runtimeManager.usingCachedJre8Info" ) );
                }
                else {
                    throw e;
                }
            }

            if ( apiData == null || apiData.isEmpty() ) {
                throw new Exception( LocalizationManager.get( "runtime.error.noJre8Info" ) );
            }

            JsonObject info = apiData.get( 0 ).getAsJsonObject();
            newJavaVersion = JsonHelper.getRequiredString( info, "version" );

            // Check if already installed
            File versionFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
            String bundleType = JsonHelper.getRequiredString( info, "bundleType" );
            int featureVersion = JsonHelper.getInt( info, "featureVersion", 8 );
            int updateVersion = JsonHelper.getInt( info, "updateVersion", 0 );
            String extractedFolderName = buildLibericaExtractedFolderName( bundleType, featureVersion, updateVersion );
            requirePlainFileName( extractedFolderName );
            requirePlainFileName( extractedFolderName + "." + bundleType );
            File extractedFolder = new File( runtimeFolderPath, extractedFolderName );
            // On macOS, Liberica JRE bundles extract with a .jre suffix (e.g. jre8u392.jre)
            File altFolder = new File( runtimeFolderPath, extractedFolderName + "." + bundleType );
            File effectiveFolder = resolveEffectiveJreFolder( extractedFolder, altFolder );

            if ( versionFile.exists() && effectiveFolder.exists() ) {
                String installed = org.apache.commons.io.FileUtils.readFileToString( versionFile, "UTF-8" ).trim();
                if ( installed.equals( newJavaVersion ) ) {
                    File javaExec = new File( effectiveFolder, RuntimeConstants.getJavaExecPathForOs() );
                    if ( !javaExec.exists() ) {
                        // Liberica archive layout (no .bundle wrapper) — find java by name.
                        String found = findJavaExecutable( effectiveFolder );
                        if ( found != null ) {
                            javaExec = new File( found );
                        }
                    }
                    if ( javaExec.exists() ) {
                        // Heal pre-2026.x installs that landed without execute bits set.
                        markJavaBinariesExecutable( javaExec );
                        Logger.logStd( LocalizationManager.format( "log.runtimeManager.jre8AlreadyInstalled",
                                                                   newJavaVersion ) );
                        verifiedPaths.put( component, javaExec.getAbsolutePath() );
                        verifiedVersions.put( component, newJavaVersion );
                        reportProgress( progressWindow, progressCallback, label,
                                        LocalizationManager.get( "runtime.status.alreadyInstalled" ), 100 );
                        return;
                    }
                }
            }

            // Verify/download archive
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.verifyingJre8" ), 30 );
            String archiveHash = JsonHelper.getRequiredString( info, "sha1" );
            String archiveName = JsonHelper.getRequiredString( info, "filename" );
            requirePlainFileName( archiveName );
            File archiveFile = new File( runtimeFolderPath, archiveName );
            if ( !HashUtilities.verifySHA1( archiveFile, archiveHash ) ) {
                reportProgress( progressWindow, progressCallback, label,
                                LocalizationManager.get( "runtime.status.downloadingJre8" ), -1 );
                String downloadUrl = JsonHelper.getRequiredString( info, "downloadUrl" );
                if ( !downloadUrl.regionMatches( true, 0, "https://", 0, 8 ) ) {
                    throw new IOException( LocalizationManager.format( "runtime.error.unsafeArchiveName",
                                                                       downloadUrl ) );
                }
                NetworkUtilities.downloadFileFromURL( downloadUrl, archiveFile );
                // Re-verify the freshly downloaded archive before extraction. A corrupt,
                // truncated, or substituted (MITM) download must never be extracted and
                // executed as the game's Java runtime. Mirrors the integrity gate on the
                // Mojang-runtime path; without this the legacy/Liberica path had none.
                if ( !HashUtilities.verifySHA1( archiveFile, archiveHash ) ) {
                    archiveFile.delete();
                    throw new IOException( LocalizationManager.format( "runtime.error.jre8HashFailed",
                                                                       archiveFile.getName() ) );
                }
            }

            // Extract
            reportProgress( progressWindow, progressCallback, label,
                            LocalizationManager.get( "runtime.status.extractingJre8" ), 75 );
            // From here the old runtime is removed: drop the version marker first, so a failed
            // extract leaves nothing that looks like a complete install.
            java.nio.file.Files.deleteIfExists( versionFile.toPath() );
            if ( extractedFolder.exists() ) {
                FileUtils.deleteDirectory( extractedFolder );
            }
            if ( altFolder.exists() ) {
                FileUtils.deleteDirectory( altFolder );
            }
            // Hardened extract: containment check on every
            // entry, symlink/hardlink/device rejection (TAR can carry them and a
            // hostile community-built JRE could escape the runtime folder via one),
            // size caps to bound zip-bomb damage. See ArchiveExtractor for the
            // accept/reject rules.
            String pkgType = JsonHelper.getString( info, "packageType", "tar.gz" );
            if ( pkgType.equals( "tar.gz" ) ) {
                ArchiveExtractor.extractTarGz( archiveFile.toPath(), runtimeFolder.toPath() );
            }
            else {
                ArchiveExtractor.extractZip( archiveFile.toPath(), runtimeFolder.toPath() );
            }

            // Find the extracted folder (may have a different suffix, e.g. .jre on macOS)
            effectiveFolder = resolveEffectiveJreFolder( extractedFolder, altFolder );

            // Resolve java executable
            File javaExec = new File( effectiveFolder, RuntimeConstants.getJavaExecPathForOs() );
            if ( javaExec.exists() ) {
                newJavaPath = javaExec.getAbsolutePath();
            }
            else {
                newJavaPath = findJavaExecutable( effectiveFolder );
            }

            if ( newJavaPath == null ) {
                newJavaPath = "java";
                newJavaVersion = "Unknown (System Java)";
            }
            else {
                // ArchiveExtractor drops POSIX permissions, so the freshly
                // extracted java binary lands non-executable on macOS/Linux.
                // Restore the execute bit on every launcher binary.
                markJavaBinariesExecutable( new File( newJavaPath ) );

                // Write the version marker ONLY when a real extracted executable was
                // resolved. Writing the "Unknown (System Java)" sentinel here would
                // make the next launch's version check mismatch the real Liberica
                // version and pointlessly re-download + re-extract the whole archive.
                org.apache.commons.io.FileUtils.writeStringToFile( versionFile, newJavaVersion, "UTF-8" );
            }

            Logger.logStd( LocalizationManager.format( "log.runtimeManager.jre8InstalledSuccess",
                                                       newJavaVersion ) );
        }
        catch ( Exception e ) {
            Logger.logError( LocalizationManager.format( "log.runtimeManager.jre8InstallFailed",
                                                         e.getMessage() ) );
            Logger.logThrowable( e );
            // As for the Mojang runtimes: keep a previous install only while its marker shows it
            // is whole (the update failed before touching it). Otherwise fail the step rather than
            // launch on whatever "java" is on PATH, which ran Java 8 packs on the wrong version.
            File marker = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
            String existing = marker.isFile() ? findJavaExecutable( runtimeFolder ) : null;
            if ( existing == null || Thread.currentThread().isInterrupted()
                    || e instanceof java.io.InterruptedIOException ) {
                throw new IllegalStateException( LocalizationManager.format(
                        "log.runtimeManager.jre8InstallFailed", e.getMessage() ), e );
            }
            newJavaPath = existing;
            try {
                newJavaVersion = org.apache.commons.io.FileUtils.readFileToString( marker, "UTF-8" ).trim();
            }
            catch ( IOException ignored ) {
                newJavaVersion = "Unknown";
            }
            Logger.logStd( LocalizationManager.format( "log.runtimeManager.usingExisting", newJavaPath ) );
        }

        reportProgress( progressWindow, progressCallback, label,
                        LocalizationManager.get( "runtime.status.completed" ), 100 );
        verifiedPaths.put( component, newJavaPath );
        verifiedVersions.put( component, newJavaVersion );
    }

    // --- Internal helpers ---

    /**
     * Maps a Java major version to the Mojang runtime component name. Exact matches
     * resolve to their canonical component; unknown versions snap to the nearest
     * lower-or-equal known component so an out-of-range request still yields a usable
     * runtime.
     *
     * @param majorVersion the Java major version (e.g. 8, 17, 21)
     *
     * @return the Mojang runtime component name for that major version
     */
    static String majorVersionToComponent( int majorVersion ) {
        return switch ( majorVersion ) {
            case 8 -> "jre-legacy";
            case 16 -> "java-runtime-alpha";
            case 17 -> "java-runtime-gamma";
            case 21 -> "java-runtime-delta";
            case 25 -> "java-runtime-epsilon";
            default -> {
                // For unknown versions, try to find a close match
                if ( majorVersion <= 8 ) yield "jre-legacy";
                else if ( majorVersion <= 16 ) yield "java-runtime-alpha";
                else if ( majorVersion <= 17 ) yield "java-runtime-gamma";
                else if ( majorVersion <= 21 ) yield "java-runtime-delta";
                else yield "java-runtime-epsilon";
            }
        };
    }

    /**
     * Returns the per-component runtime folder path, located under the launcher's
     * runtime root and named after the component.
     *
     * @param component the runtime component name
     *
     * @return the absolute path to that component's runtime folder
     */
    // Package-private (was private) so the path-composition rule can be asserted directly in a
    // test without needing to trigger the network-bound verify flow that calls it internally.
    static String getComponentRuntimeFolderPath( String component ) {
        if ( !isRuntimeComponentName( component ) ) {
            throw new IllegalArgumentException( "Not a runtime name: " + component );
        }
        return SystemUtilities.buildFilePath( LocalPathManager.getLauncherRuntimeFolderPath(), component );
    }

    /**
     * Resolves the Bell-SW Liberica API's {@code os}/{@code arch} query parameters for the
     * current machine: {@code {"windows","x86"}}, {@code {"macos", "arm"|"x86"}}, or
     * {@code {"linux", "arm"|"x86"}}. Requesting the wrong pair downloads a JRE 8 build that
     * cannot execute on this machine at all (a different OS binary format, or the wrong CPU
     * architecture).
     *
     * @return a two-element array {@code [os, arch]}
     *
     * @since 3.0
     */
    // Package-private and static (extracted from verifyLegacyJre) so the OS/arch resolution can
    // be tested directly, platform-independently, via SystemUtils flags -- same pattern as
    // ManifestRuleUtilitiesTest's CURRENT/NOT_CURRENT platform detection.
    static String[] resolveLibericaOsArch() {
        if ( org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS ) {
            return new String[]{ "windows", "x86" };
        }
        String arch = System.getProperty( "os.arch", "" ).contains( "aarch64" ) ? "arm" : "x86";
        if ( org.apache.commons.lang3.SystemUtils.IS_OS_MAC ) {
            return new String[]{ "macos", arch };
        }
        return new String[]{ "linux", arch };
    }

    /**
     * Substitutes the {@code {OS}}/{@code {ARCH}} placeholders in {@link #LIBERICA_JRE8_API_TEMPLATE}.
     *
     * @param os   the Bell-SW API os token (e.g. {@code "windows"}, {@code "macos"}, {@code "linux"})
     * @param arch the Bell-SW API arch token ({@code "x86"} or {@code "arm"})
     *
     * @return the fully substituted Bell-SW Liberica API URL
     *
     * @since 3.0
     */
    // Package-private and static, same rationale as resolveLibericaOsArch above.
    static String buildLibericaApiUrl( String os, String arch ) {
        return LIBERICA_JRE8_API_TEMPLATE.replace( "{OS}", os ).replace( "{ARCH}", arch );
    }

    /**
     * Builds the expected Liberica JRE archive extraction folder name, e.g. {@code jre8u392} for
     * {@code (bundleType="jre", featureVersion=8, updateVersion=392)}.
     *
     * @param bundleType     the Bell-SW bundle type (e.g. {@code "jre"})
     * @param featureVersion the Java feature version (e.g. {@code 8})
     * @param updateVersion  the update version (e.g. {@code 392})
     *
     * @return the extracted folder name
     *
     * @since 3.0
     */
    // Package-private and static, same rationale as resolveLibericaOsArch above.
    /**
     * Whether a name from the runtime download API can be used as one file or folder name in the
     * runtime folder: not empty, not {@code .} or {@code ..}, and no separator, NUL or colon.
     * The same rule as the Rust launcher's.
     *
     * @param name a file or folder name from the API
     *
     * @return {@code true} when it is a plain name
     *
     * @since 2026.12
     */
    /**
     * Whether a runtime component name is one the launcher will use as a folder name: lower-case
     * letters, digits and hyphens, as Mojang's names ({@code java-runtime-gamma},
     * {@code jre-legacy}) are.
     *
     * @param component the name
     *
     * @return {@code true} when it is a plain runtime name
     *
     * @since 2026.12
     */
    public static boolean isRuntimeComponentName( String component )
    {
        return component != null && component.matches( "[a-z0-9][a-z0-9-]{0,63}" );
    }

    static boolean isPlainFileName( String name )
    {
        return name != null && !name.isEmpty() && !name.equals( "." ) && !name.equals( ".." )
                && name.chars().noneMatch( c -> c == '/' || c == '\\' || c == 0 || c == ':' );
    }

    private static void requirePlainFileName( String name ) throws IOException
    {
        if ( !isPlainFileName( name ) ) {
            throw new IOException( LocalizationManager.format( "runtime.error.unsafeArchiveName", name ) );
        }
    }

    static String buildLibericaExtractedFolderName( String bundleType, int featureVersion, int updateVersion ) {
        return bundleType + featureVersion + "u" + updateVersion;
    }

    /**
     * Resolves which of two candidate extraction folders actually holds the extracted JRE: the
     * primary name, or (macOS) the same name with a {@code .jre} suffix appended by Liberica's
     * archive layout. Falls back to {@code primary} when neither exists, so a caller creating a
     * fresh install always has a definite path to extract into.
     *
     * @param primary the primary expected extraction folder
     * @param alt     the alternate (suffixed) extraction folder
     *
     * @return whichever of {@code primary}/{@code alt} exists on disk, preferring {@code primary};
     *         {@code primary} itself if neither exists
     *
     * @since 3.0
     */
    // Package-private and static (extracted from verifyLegacyJre, where this exact ternary chain
    // was duplicated twice) so the macOS ".jre"-suffix fallback can be tested against @TempDir
    // folders instead of a real archive extraction.
    static File resolveEffectiveJreFolder( File primary, File alt ) {
        if ( primary.exists() ) {
            return primary;
        }
        if ( alt.exists() ) {
            return alt;
        }
        return primary;
    }

    /**
     * Determines whether a Mojang runtime-manifest entry's relative path is unsafe to resolve
     * against the runtime folder without even attempting to. Rejects embedded NUL bytes, paths
     * that already look absolute ({@code /foo}, {@code \foo}), and Windows drive-letter paths
     * ({@code C:\foo}).
     * <p>
     * Defense-in-depth: Mojang publishes the runtime manifest, but a manifest entry is still
     * externally-sourced data, and this check mirrors the same containment posture
     * {@link com.micatechnologies.minecraft.launcher.utilities.ArchiveExtractor} applies to
     * archive entries.
     *
     * @param relativePath the manifest entry's relative path
     *
     * @return {@code true} if the entry must be rejected outright
     */
    // Package-private and static (extracted from the inline check in verifyRuntimeImpl) so the
    // rejection rule can be tested directly against crafted path strings.
    static boolean isUnsafeRuntimeManifestEntryName( String relativePath ) {
        return relativePath.indexOf( '\0' ) >= 0
                || relativePath.startsWith( "/" )
                || relativePath.startsWith( "\\" )
                || ( relativePath.length() >= 2 && relativePath.charAt( 1 ) == ':' );
    }

    /**
     * Resolves {@code relativePath} against {@code runtimeBase} and returns the normalized result,
     * or {@code null} if the resolved path would land outside {@code runtimeBase} (a {@code ../}
     * traversal escape). Callers are expected to have already rejected the entry via
     * {@link #isUnsafeRuntimeManifestEntryName(String)} first.
     *
     * @param runtimeBase   the runtime folder root every resolved entry must stay under (should
     *                      already be absolute and normalized)
     * @param relativePath  the manifest entry's relative path
     *
     * @return the resolved, normalized path, or {@code null} if it escapes {@code runtimeBase}
     */
    // Package-private and static, same rationale as isUnsafeRuntimeManifestEntryName above.
    static Path resolveWithinRuntimeBase( Path runtimeBase, String relativePath ) {
        Path resolved = runtimeBase.resolve( relativePath ).normalize();
        return resolved.startsWith( runtimeBase ) ? resolved : null;
    }

    /**
     * Off-launch-path check for a newer Java runtime. Fetches the Mojang index,
     * compares the latest {@code versionName} for {@code component} against the
     * installed one, and — if newer — deletes the on-disk version marker so the
     * fast path in {@link #verifyRuntime} misses on the next launch and runs a
     * full verify + install. Best-effort: any failure (offline, parse error) is
     * logged and ignored, leaving the working runtime in place.
     *
     * @param component         the Mojang runtime component name to check
     * @param runtimeFolderPath the on-disk folder for that component (holds the version marker)
     * @param installedVersion  the currently installed version name to compare against
     */
    private static void backgroundRuntimeUpdateCheck( String component, String runtimeFolderPath,
                                                      String installedVersion ) {
        try {
            JsonObject index = getMojangRuntimeIndex();
            String platform = RuntimeConstants.getMojangPlatformKey();
            if ( !index.has( platform ) ) {
                return;
            }
            JsonObject platformObj = index.getAsJsonObject( platform );
            if ( !platformObj.has( component ) ) {
                return;
            }
            JsonArray componentArray = platformObj.getAsJsonArray( component );
            if ( componentArray.isEmpty() ) {
                return;
            }
            JsonObject versionObj = JsonHelper.getRequiredJsonObject(
                    componentArray.get( 0 ).getAsJsonObject(), "version" );
            String latestVersion = JsonHelper.getRequiredString( versionObj, "name" );
            if ( !latestVersion.equals( installedVersion ) ) {
                Logger.logStd( LocalizationManager.format( "log.runtimeManager.newerAvailable",
                                                           component, installedVersion, latestVersion ) );
                File versionFile = new File( runtimeFolderPath, RuntimeConstants.RUNTIME_VERSION_FILE_NAME );
                //noinspection ResultOfMethodCallIgnored
                versionFile.delete();
            }
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.runtimeManager.bgUpdateCheckFailed",
                                                                 e.getClass().getSimpleName() ) );
        }
    }

    /**
     * Fetches and caches the Mojang runtime index. Returns the in-memory cache while
     * it is still within {@link #RUNTIME_INDEX_TTL_MS}; otherwise re-downloads the
     * index (falling back to the on-disk copy if the download fails but a cached file
     * exists), refreshes the cache and its timestamp, and returns it.
     *
     * @return the parsed Mojang runtime index JSON object
     *
     * @throws Exception if the index cannot be downloaded and no cached copy exists, or if parsing fails
     */
    private static synchronized JsonObject getMojangRuntimeIndex() throws Exception {
        if ( runtimeIndex != null
                && System.currentTimeMillis() - runtimeIndexFetchedMs < RUNTIME_INDEX_TTL_MS ) {
            return runtimeIndex;
        }

        String runtimeFolderPath = LocalPathManager.getLauncherRuntimeFolderPath();
        File runtimeFolder = SynchronizedFileManager.getSynchronizedFile( runtimeFolderPath );
        runtimeFolder.mkdirs();

        File indexFile = new File( runtimeFolderPath, RuntimeConstants.MOJANG_RUNTIME_INDEX_FILE_NAME );
        try {
            NetworkUtilities.downloadFileFromURL( RuntimeConstants.MOJANG_RUNTIME_INDEX_URL, indexFile );
        }
        catch ( IOException e ) {
            if ( indexFile.exists() ) {
                Logger.logWarningSilent( LocalizationManager.get( "log.runtimeManager.indexUpdateFailedCached" ) );
            }
            else {
                throw e;
            }
        }

        runtimeIndex = FileUtilities.readAsJsonObject( indexFile );
        runtimeIndexFetchedMs = System.currentTimeMillis();
        return runtimeIndex;
    }

    /**
     * Attempts to find a java executable by recursively searching the given runtime
     * folder for the platform-appropriate executable name ({@code java.exe} on
     * Windows, {@code java} otherwise).
     *
     * @param runtimeFolder the runtime folder to search
     *
     * @return the absolute path to the first matching java executable, or {@code null} if none is found
     */
    // Package-private (widened from private) so RuntimeManagerSeamsTest can exercise this
    // directly with a @TempDir tree without going through the network-bound verify flow.
    static String findJavaExecutable( File runtimeFolder ) {
        String javaName = org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS ? "java.exe" : "java";
        return searchForFile( runtimeFolder, javaName );
    }

    /**
     * Restores the owner execute bit on every regular file in the {@code bin/}
     * directory containing {@code javaExec}, plus {@code lib/jspawnhelper} when
     * present. No-op on Windows, where execution is governed by file extension.
     * Used by the Liberica legacy-JRE flow, which extracts via
     * {@link ArchiveExtractor} that intentionally drops POSIX permissions.
     *
     * @param javaExec the extracted java executable whose sibling {@code bin/} files
     *                 should be made executable; may be {@code null} (no-op)
     */
    static void markJavaBinariesExecutable( File javaExec ) {
        if ( javaExec == null || org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS ) {
            return;
        }
        File binDir = javaExec.getParentFile();
        if ( binDir == null || !binDir.isDirectory() ) {
            return;
        }
        File[] binFiles = binDir.listFiles();
        if ( binFiles != null ) {
            for ( File f : binFiles ) {
                if ( f.isFile() && !f.canExecute() && !f.setExecutable( true ) ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.runtimeManager.markExecutableFailed", f.getAbsolutePath() ) );
                }
            }
        }
        File jreRoot = binDir.getParentFile();
        if ( jreRoot != null ) {
            File jspawnHelper = new File( jreRoot, "lib" + File.separator + "jspawnhelper" );
            if ( jspawnHelper.isFile() && !jspawnHelper.canExecute() ) {
                jspawnHelper.setExecutable( true );
            }
        }
    }

    /**
     * Recursively searches a directory tree for the first regular file whose name
     * exactly matches the given name.
     *
     * @param dir  the directory to search (including subdirectories)
     * @param name the exact file name to match
     *
     * @return the absolute path to the first matching file, or {@code null} if none is found
     */
    // Package-private (widened from private) so RuntimeManagerSeamsTest can exercise this
    // directly with a @TempDir tree without going through the network-bound verify flow.
    static String searchForFile( File dir, String name ) {
        File[] children = dir.listFiles();
        if ( children == null ) {
            return null;
        }
        for ( File child : children ) {
            if ( child.isFile() && child.getName().equals( name ) ) {
                return child.getAbsolutePath();
            }
            if ( child.isDirectory() ) {
                String result = searchForFile( child, name );
                if ( result != null ) {
                    return result;
                }
            }
        }
        return null;
    }

    /**
     * Reports progress to whichever sinks are present: the standalone progress window
     * (if non-{@code null}), the inline callback (if non-{@code null}), and always the
     * console log. A negative {@code percent} indicates indeterminate progress and is
     * omitted from the log line.
     *
     * @param progressWindow the standalone progress GUI to update, or {@code null}
     * @param callback       the inline progress callback to notify, or {@code null}
     * @param upperLabel     the upper (heading) label text
     * @param lowerText      the lower (detail/status) text
     * @param percent        the completion percentage (0–100), or negative for indeterminate
     */
    // Package-private (widened from private) so RuntimeManagerSeamsTest can exercise the
    // callback/log fan-out directly, passing null for the JavaFX progress window.
    static void reportProgress( MCLauncherProgressGui progressWindow, RuntimeProgressCallback callback,
                                         String upperLabel, String lowerText, double percent )
    {
        if ( progressWindow != null ) {
            progressWindow.setUpperLabelText( upperLabel );
            progressWindow.setSectionText( lowerText );
            progressWindow.setProgress( percent );
        }
        if ( callback != null ) {
            callback.onProgress( lowerText );
        }
        String percentStr = percent >= 0 ? " (" + ( int ) percent + "%)" : "";
        Logger.logStd( upperLabel + ": " + lowerText + percentStr );
    }
}
