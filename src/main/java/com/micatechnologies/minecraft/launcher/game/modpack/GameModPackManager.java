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

package com.micatechnologies.minecraft.launcher.game.modpack;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.utilities.JSONUtilities;
import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherProgressGui;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities;
import org.apache.commons.io.IOUtils;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Mod pack list manager class. This class handles the loading and modification of mod packs installed in the launcher.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2.0
 */
public class GameModPackManager
{

    /**
     * List containing the mod packs that can be installed.
     *
     * @since 1.0
     */
    /** Volatile for the same reason as {@link #installedGameModPacks}: the FX thread reads it
     *  through {@link #getAvailableModPacksIfReady()} without the class monitor. */
    private static volatile List< GameModPack > availableGameModPacks = null;

    /**
     * List containing the mod packs that are currently installed.
     *
     * @since 1.0
     */
    /**
     * Volatile so the read-only getters below (getInstalledModPackByName,
     * getInstalledModPackByURL, etc.) can pick up the latest reference
     * without locking the class monitor — that monitor is held during
     * fetchInstalledModPacks / fetchAvailableModPacks, so a synchronized
     * getter racing a background available-fetch used to stall on it for
     * the entire fetch duration (~500ms in measurements). The underlying
     * CopyOnWriteArrayList is itself safe for concurrent iteration +
     * modification, so the only thing the lock was protecting is the
     * field assignment itself; volatile gives us that for free.
     */
    private static volatile List< GameModPack > installedGameModPacks = null;

    /**
     * Listener for non-fatal errors from background tasks (cache warming,
     * available-pack fetch, install-index revalidate) that don't have a
     * {@link GameModPackProgressProvider} attached. Lets the launcher's
     * UI subscribe once and surface a notification toast instead of every
     * background-task failure being silently logged. {@code null} when no
     * listener is registered (e.g. before the GUI is up, or in headless
     * server mode).
     *
     * <p>{@code volatile} so the GUI thread's set-once at startup is
     * visible to the background-task threads that fire it without a
     * synchronized block on the hot path.</p>
     *
     * @since 2026.5
     */
    private static volatile java.util.function.BiConsumer< String, Throwable > backgroundErrorListener = null;

    /**
     * Sets (or clears with {@code null}) the listener invoked when a
     * background task hits a non-fatal error. Idempotent — last writer
     * wins. Wire this once from the launcher session right after the
     * GUI is up; clear it during shutdown.
     *
     * @param listener the listener to receive {@code (message, cause)} pairs for
     *                 background-task errors, or {@code null} to deregister the
     *                 current listener
     *
     * @since 2026.5
     */
    public static void setBackgroundErrorListener( java.util.function.BiConsumer< String, Throwable > listener ) {
        backgroundErrorListener = listener;
    }

    /**
     * Invokes {@link #backgroundErrorListener} with {@code message} +
     * {@code cause}, swallowing any exception the listener throws so a
     * bad UI handler can't crash the background task that called it.
     * No-op when no listener is registered.
     *
     * @param message a short, already-localized description of the failure,
     *                suitable for surfacing in a UI toast
     * @param cause   the throwable that triggered the failure, for logging/diagnostics
     *
     * @since 2026.5
     */
    static void fireBackgroundError( String message, Throwable cause ) {
        java.util.function.BiConsumer< String, Throwable > listener = backgroundErrorListener;
        if ( listener == null ) return;
        try {
            listener.accept( message, cause );
        }
        catch ( Throwable t ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.bgErrorListenerThrew", t.getClass().getSimpleName() ) );
        }
    }

    /**
     * In-flight (or completed) future for the background available-modpacks fetch kicked off
     * at launcher startup. Read by the main GUI to show a "loading available packs" indicator
     * and by {@link #getAvailableModPacks()} to block on completion when a caller actually
     * needs the data (e.g. the Game Library screen).
     *
     * <p>Volatile so the unsynchronized read in {@link #startAvailableModPacksFetchAsync()}'s
     * double-checked initialization is safe.</p>
     *
     * @since 3.4
     */
    private static volatile CompletableFuture< Void > availableFetchFuture = null;

    /**
     * Dedicated pool for the manager's network-bound parallel manifest fetches,
     * so they don't run on (and block) the shared {@code ForkJoinPool.commonPool}
     * — which is sized {@code availableProcessors-1} for CPU-bound work and, on
     * a low-core machine, would serialize these I/O-bound fetches. Sized above
     * core count since the work is latency-bound, not CPU-bound.
     *
     * @since 2.0
     */
    private static final java.util.concurrent.ForkJoinPool MANIFEST_FETCH_POOL =
            new java.util.concurrent.ForkJoinPool(
                    Math.max( 4, Runtime.getRuntime().availableProcessors() * 2 ) );

    /**
     * Runs a parallel-stream block on {@link #MANIFEST_FETCH_POOL} instead of the
     * common pool (a parallel stream uses the pool of the ForkJoinWorkerThread
     * that drives it). Unwraps and rethrows any unchecked failure from the block
     * so callers see the same exception they would from a bare parallelStream.
     *
     * <p>If the submitting thread is interrupted while awaiting completion, the
     * interrupt status is restored and the method returns without rethrowing.</p>
     *
     * @param parallelWork the work (typically a {@code parallelStream().forEach(...)})
     *                     to execute on the dedicated manifest-fetch pool
     *
     * @throws RuntimeException wrapping (or directly rethrowing) any unchecked
     *                         exception thrown by {@code parallelWork}
     * @throws Error           if {@code parallelWork} fails with an {@link Error}
     *
     * @since 2.0
     */
    private static void runOnManifestFetchPool( Runnable parallelWork ) {
        try {
            MANIFEST_FETCH_POOL.submit( parallelWork ).get();
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
        }
        catch ( java.util.concurrent.ExecutionException e ) {
            Throwable cause = e.getCause();
            if ( cause instanceof RuntimeException runtimeException ) {
                throw runtimeException;
            }
            if ( cause instanceof Error error ) {
                throw error;
            }
            throw new RuntimeException( cause );
        }
    }

    /**
     * Method to handle populating the list of available mod packs from the available mod packs manifest referenced in
     * {@link ModPackConstants#AVAILABLE_PACKS_MANIFEST_URL}.
     *
     * @param progressWindow progress window to display progress information (can be null)
     *
     * @since 1.0
     */
    public synchronized static void fetchAvailableModPacks( MCLauncherProgressGui progressWindow ) {
        // Update progress window
        if ( progressWindow != null ) {
            progressWindow.setSectionText( LocalizationManager.DOWNLOADING_AVAILABLE_MOD_PACKS_LIST_TEXT );
            progressWindow.setDetailText( LocalizationManager.CONTACTING_SERVER_TEXT );
        }
        else {
            Logger.logStd( LocalizationManager.DOWNLOADING_AVAILABLE_MOD_PACKS_LIST_TEXT +
                                   ": " +
                                   LocalizationManager.CONTACTING_SERVER_TEXT );
        }

        // Fetch contents of available mod pack manifest
        String availableModPackManifestBody;
        try {
            // Bounded fetch (50 MB cap) instead of the unbounded string overload, so a
            // compromised / misbehaving manifest host can't OOM the launcher with a
            // multi-GB body. Also gains the HTTPS-per-hop + Content-Type assertions.
            availableModPackManifestBody = NetworkUtilities.downloadFileFromURLBounded(
                    ModPackConstants.AVAILABLE_PACKS_MANIFEST_URL, 50L * 1024 * 1024 );
        }
        catch ( IOException e ) {
            Logger.logThrowable( e );
            Logger.logErrorAsync( LocalizationManager.UNABLE_FETCH_INFO_INSTALLABLE_MOD_PACKS_TEXT );
            return;
        }

        // Clear existing list or create new
        if ( availableGameModPacks == null ) {
            availableGameModPacks = new CopyOnWriteArrayList<>();
        }
        else {
            availableGameModPacks.clear();
        }

        // Store list of installed mod pack manifest URLs for filtering available
        List< String > installedModPackManifestUrls = getInstalledModPackURLs();

        // Parse available mod pack manifest contents. Per-pack manifest fetches are
        // network-bound and independent — parallelStream cuts wall time roughly N-fold
        // for N available packs, the single biggest hit to launcher startup latency
        // when there's a meaningful number of available packs in the manifest.
        JsonObject installableManifestUrls = JSONUtilities.getGson().fromJson( availableModPackManifestBody, JsonObject.class );
        final MCLauncherProgressGui finalProgressWindow = progressWindow;
        runOnManifestFetchPool( () ->
        installableManifestUrls.getAsJsonArray( ModPackConstants.AVAILABLE_PACKS_MANIFEST_LIST_KEY )
                .asList().parallelStream().forEach( manifestUrl -> {
            final String manifestUrlVal = manifestUrl.getAsString();
            if ( !installedModPackManifestUrls.contains( manifestUrlVal ) ) {
                GameModPack gameModPack = GameModPackFetcher.get( manifestUrlVal, false );
                if ( gameModPack.getFriendlyName() != null ) {
                    availableGameModPacks.add( gameModPack );

                    // Update progress window
                    if ( finalProgressWindow != null ) {
                        finalProgressWindow.setDetailText( LocalizationManager.ADDED_TEXT +
                                                                   " " +
                                                                   gameModPack.getPackName() +
                                                                   " v" +
                                                                   gameModPack.getPackVersion() +
                                                                   " " +
                                                                   LocalizationManager.TO_AVAILABLE_MOD_PACKS_TEXT );
                    }
                    else {
                        Logger.logStd( LocalizationManager.DOWNLOADING_AVAILABLE_MOD_PACKS_LIST_TEXT +
                                               ": " +
                                               LocalizationManager.ADDED_TEXT +
                                               " " +
                                               gameModPack.getPackName() +
                                               " v" +
                                               gameModPack.getPackVersion() +
                                               " " +
                                               LocalizationManager.TO_AVAILABLE_MOD_PACKS_TEXT );
                    }
                }
            }
            else {
                Logger.logDebug(
                        LocalizationManager.NOT_MARKING_INSTALLABLE_ALREADY_INSTALLED_TEXT + ": " + manifestUrlVal );

                // Update progress window
                if ( finalProgressWindow != null ) {
                    finalProgressWindow.setDetailText(
                            LocalizationManager.ALREADY_INSTALLED_TEXT + ": " + manifestUrlVal );
                }
                else {
                    Logger.logStd( LocalizationManager.DOWNLOADING_AVAILABLE_MOD_PACKS_LIST_TEXT +
                                           ": " +
                                           LocalizationManager.ALREADY_INSTALLED_TEXT +
                                           ": " +
                                           manifestUrlVal );
                }
            }
        } ) );
        // Update progress window
        if ( progressWindow != null ) {
            progressWindow.setDetailText( LocalizationManager.COMPLETED_TEXT );
        }
        else {
            Logger.logStd( LocalizationManager.DOWNLOADING_AVAILABLE_MOD_PACKS_LIST_TEXT +
                                   ": " +
                                   LocalizationManager.COMPLETED_TEXT );
        }
    }

    /**
     * Method to handle populating the list of installed mod packs from the launcher configuration.
     *
     * @param progressWindow progress window to display progress information (can be null)
     *
     * @since 1.0
     */
    public synchronized static void fetchInstalledModPacks( MCLauncherProgressGui progressWindow ) {
        fetchInstalledModPacks( progressWindow, false );
    }

    /**
     * Maximum time the blocking variant of {@link #fetchInstalledModPacks} will wait for the
     * background revalidate pass before giving up and proceeding with cache-loaded packs. Generous
     * because a headless server start is not latency-sensitive, but bounded so a hung/blackholed
     * manifest host can't wedge a server boot indefinitely.
     *
     * @since 2026.7
     */
    private static final long REVALIDATE_BLOCK_TIMEOUT_SECONDS = 120L;

    /**
     * Populates the list of installed mod packs, optionally blocking until the background manifest
     * revalidate pass has finished.
     *
     * <p>The default (non-blocking) behaviour is cache-first: packs are painted from the install
     * index and per-manifest cache, and the network refresh runs as a fire-and-forget future. That
     * is correct for the GUI, which re-reads the list when the future settles and only launches on
     * a later user click. It is <em>wrong</em> for any auto-launch path — headless server mode in
     * particular — which resolves a pack reference immediately and launches from it, and so was
     * structurally always one launcher-restart behind the published manifest. Passing {@code true}
     * makes the refresh part of the load, so callers that launch immediately see current data.
     *
     * @param progressWindow         progress window to display progress information (can be null)
     * @param blockUntilRevalidated  when {@code true}, wait (up to
     *                               {@link #REVALIDATE_BLOCK_TIMEOUT_SECONDS}) for the manifest
     *                               revalidate to complete before returning
     *
     * @since 2026.7
     */
    public synchronized static void fetchInstalledModPacks( MCLauncherProgressGui progressWindow,
                                                            boolean blockUntilRevalidated ) {
        // Update progress window to show start of fetch installed
        if ( progressWindow != null ) {
            progressWindow.setSectionText( LocalizationManager.DOWNLOADING_INSTALLED_MOD_PACK_UPDATES_TEXT );
            progressWindow.setDetailText( LocalizationManager.UPDATING_LIST_APPLICABLE_MOD_PACKS_TEXT );
        }
        else {
            Logger.logStd( LocalizationManager.DOWNLOADING_INSTALLED_MOD_PACK_UPDATES_TEXT +
                                   ": " +
                                   LocalizationManager.UPDATING_LIST_APPLICABLE_MOD_PACKS_TEXT );
        }

        // Get list of installed mod pack manifest URLs
        List< String > installedModPackManifestUrls = ConfigManager.getInstalledModPacks();

        // Clear existing list or create new
        if ( installedGameModPacks == null ) {
            installedGameModPacks = new CopyOnWriteArrayList<>();
        }
        else {
            installedGameModPacks.clear();
        }

        // Phase 1a — index-first ultra-fast path. The unified install index
        // (manifests/install_index.json) holds the card-rendering subset of
        // every previously-fetched pack in a single file, so this loop opens
        // ONE file regardless of how many packs the user has installed —
        // critical once CurseForge / Modrinth imports push installed counts
        // into the hundreds. The stubs returned here carry name/version/image
        // URLs/RAM/flags only; full manifests (mods, forge URL, scan rules)
        // are loaded by the per-manifest cache pass below and by Phase 2's
        // network revalidate.
        InstallIndex index = InstallIndex.load();
        final List< String > needsFullLoad = new java.util.ArrayList<>();
        for ( String manifestUrl : installedModPackManifestUrls ) {
            InstallIndex.Entry entry = index.get( manifestUrl );
            if ( entry != null ) {
                installedGameModPacks.add( GameModPack.createStubFromIndex( manifestUrl, entry ) );
            }
            // Even when the stub is in hand we still need to load the full
            // manifest into a real pack object before Play can fire — that's
            // the per-manifest cache pass.
            needsFullLoad.add( manifestUrl );
        }

        // Phase 1b — per-manifest cache load for full data. Replaces each
        // stub in-place once the full pack is parsed so the cards keep their
        // identity in the FlowPane but pick up real mod lists / forge config.
        // Any URL whose per-manifest cache is missing falls through to the
        // synchronous network path below.
        //
        // Parallel disk reads: each per-manifest cache file is independent,
        // and on a user with 20+ installed packs this loop was the largest
        // single sync block in the cold-start path (one file open + GSON
        // parse per pack). parallelStream uses the common ForkJoinPool;
        // installedGameModPacks is a CopyOnWriteArrayList so concurrent
        // replaceOrAppendByUrl + needsNetwork (Collections.synchronizedList)
        // mutations are safe.
        final List< String > needsNetwork = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>() );
        needsFullLoad.parallelStream().forEach( manifestUrl -> {
            GameModPack cached = GameModPackFetcher.getFromCache( manifestUrl, true );
            if ( cached != null ) {
                replaceOrAppendByUrl( installedGameModPacks, manifestUrl, cached );
            }
            else if ( installedGameModPacks.stream().noneMatch( p ->
                    manifestUrl.equals( p.getManifestUrl() ) ) ) {
                // No stub AND no cached body — must hit network.
                needsNetwork.add( manifestUrl );
            }
            else {
                // We have a stub but no per-manifest cache (unusual — cache file
                // was deleted out-of-band). Schedule a network fetch so the stub
                // gets promoted to a real pack rather than staying half-loaded.
                needsNetwork.add( manifestUrl );
            }
        } );

        // Phase 1b — synchronous network for any pack we couldn't load from cache.
        // Same parallelStream as before; the loop only fires when the cache misses,
        // which on a warm launcher is empty.
        final MCLauncherProgressGui finalProgressWindow = progressWindow;
        if ( !needsNetwork.isEmpty() ) {
            runOnManifestFetchPool( () -> needsNetwork.parallelStream().forEach( manifestUrl -> {
                try {
                    GameModPack gameModPack = GameModPackFetcher.get( manifestUrl, true );
                    // Replace the Phase-1a index stub for this URL rather than appending beside it.
                    // A plain add() left BOTH entries in the list — the unpopulated stub at its
                    // original index and the freshly-fetched pack after it. getInstalledModPackByName
                    // returns the FIRST name match, so every by-name lookup resolved to the stub,
                    // whose null mod list then read as "this pack has no mods" and launched modless.
                    // This is the path taken whenever the per-manifest cache is missing — i.e.
                    // exactly the "I deleted manifest_cache to force a refresh" recovery flow.
                    replaceOrAppendByUrl( installedGameModPacks, manifestUrl, gameModPack );
                    try {
                        ModPackUpdateLog.recordRemoteVersionSeen( gameModPack );
                    }
                    catch ( Throwable t ) {
                        Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.updateLogRecordFailed",
                                                         gameModPack.getPackName(), t.getMessage() ) );
                    }
                    if ( finalProgressWindow != null ) {
                        finalProgressWindow.setDetailText( LocalizationManager.GOT_LATEST_VERSION_OF_TEXT
                                                                   + " " + gameModPack.getPackName()
                                                                   + " (v" + gameModPack.getPackVersion() + ")" );
                    }
                }
                catch ( Exception e ) {
                    Logger.logErrorAsync( LocalizationManager.UNABLE_CREATE_OBJ_FOR_INSTALLED_MOD_PACK_FROM_TEXT
                                             + " " + manifestUrl );
                    Logger.logThrowable( e );
                }
            } ) );
        }

        // Phase 2 — background revalidate. Kick off network fetches for every pack
        // (including the ones we already loaded from cache) so the cache stays current
        // and any manifest changes show up in the UI within a few seconds of cold
        // start. The future is exposed via getInstalledRevalidateFuture so the main
        // menu can attach a re-render hook and a small "Refreshing modpacks…"
        // indicator.
        if ( !NetworkUtilities.isOffline() && !installedModPackManifestUrls.isEmpty() ) {
            startInstalledRevalidateAsync( installedModPackManifestUrls );

            // Auto-launch callers (headless server mode) must not race the refresh: they resolve a
            // pack reference the moment this method returns and launch from it, with no later
            // re-read the way the GUI has. Join the future here so "the manifest was checked" and
            // "the launch used the checked manifest" are the same event. Per-pack failures inside
            // the pass are already non-fatal (the cached copy is kept), so this can only make the
            // resulting data fresher, never worse.
            if ( blockUntilRevalidated ) {
                CompletableFuture< Void > pending = installedRevalidateFuture;
                if ( pending != null ) {
                    Logger.logStd( LocalizationManager.get( "log.gameModPackManager.waitingRevalidation" ) );
                    try {
                        pending.get( REVALIDATE_BLOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS );
                        Logger.logStd( LocalizationManager.get( "log.gameModPackManager.revalidationComplete" ) );
                    }
                    catch ( TimeoutException e ) {
                        Logger.logErrorAsync( LocalizationManager.format( "log.gameModPackManager.revalidationTimedOut", REVALIDATE_BLOCK_TIMEOUT_SECONDS ) );
                    }
                    catch ( InterruptedException e ) {
                        Thread.currentThread().interrupt();
                        Logger.logErrorAsync( LocalizationManager.get( "log.gameModPackManager.revalidationInterrupted" ) );
                    }
                    catch ( Exception e ) {
                        Logger.logErrorAsync( LocalizationManager.get( "log.gameModPackManager.revalidationFailed" ) );
                        Logger.logThrowable( e );
                    }
                }
            }
        }
        else if ( blockUntilRevalidated ) {
            // No refresh ran at all. That is a genuine risk for an auto-launch caller, so say so
            // rather than letting it look like a successful up-to-date load.
            Logger.logErrorAsync( LocalizationManager.get( NetworkUtilities.isOffline() ? "log.gameModPackManager.notRevalidatedOffline" : "log.gameModPackManager.notRevalidatedNoPacks" ) );
        }

        // Update progress window
        if ( progressWindow != null ) {
            progressWindow.setDetailText( LocalizationManager.COMPLETED_TEXT );
        }
        else {
            Logger.logStd( LocalizationManager.DOWNLOADING_INSTALLED_MOD_PACK_UPDATES_TEXT +
                                   ": " +
                                   LocalizationManager.COMPLETED_TEXT );
        }
    }

    /**
     * Background future for the Phase 2 revalidation pass of {@link #fetchInstalledModPacks}.
     * Lets the main menu show a "Refreshing modpacks…" indicator and trigger a
     * card-grid re-render once the future settles.
     *
     * @since 3.5
     */
    private static volatile CompletableFuture< Void > installedRevalidateFuture = null;

    /**
     * Returns the in-flight installed-modpack revalidation future, or {@code null} if
     * no revalidation has been started (offline run, no installed packs, etc.).
     *
     * @return the background revalidation future, or {@code null} if none was started
     *
     * @since 3.5
     */
    public static CompletableFuture< Void > getInstalledRevalidateFuture() {
        return installedRevalidateFuture;
    }

    /**
     * Reports whether the background installed-modpack revalidation is still running.
     *
     * @return {@code true} if a revalidation is in flight, {@code false} if not
     *         started or already completed
     *
     * @since 3.5
     */
    public static boolean isInstalledRevalidatePending() {
        CompletableFuture< Void > f = installedRevalidateFuture;
        return f != null && !f.isDone();
    }

    /**
     * Replaces the {@link GameModPack} in {@code list} whose manifest URL matches
     * {@code manifestUrl} with {@code fresh}, preserving the entry's index in the
     * list so external observers (the FlowPane, the recent-played sort) don't see
     * the slot move. Appends {@code fresh} if no entry matches. Used to upgrade
     * an index-stub into a fully-loaded pack without rebuilding the list.
     *
     * @param list        the (concurrent) list of installed packs to mutate; a
     *                   {@code null} list is a no-op
     * @param manifestUrl the manifest URL identifying the entry to replace; a
     *                   {@code null} URL is a no-op
     * @param fresh       the replacement pack to set in place (or append); a
     *                   {@code null} value is a no-op
     *
     * @since 2026.3
     */
    // Package-private rather than private so the replace-don't-append invariant can be pinned by a
    // unit test: appending beside an index stub is what made by-name lookups resolve to the stub.
    static void replaceOrAppendByUrl( List< GameModPack > list, String manifestUrl, GameModPack fresh )
    {
        if ( list == null || manifestUrl == null || fresh == null ) return;
        for ( int i = 0; i < list.size(); i++ ) {
            GameModPack current = list.get( i );
            if ( current != null && manifestUrl.equals( current.getManifestUrl() ) ) {
                list.set( i, fresh );
                return;
            }
        }
        list.add( fresh );
    }

    /**
     * Kicks off the background revalidate pass. Each pack's manifest is re-fetched
     * in parallel; entries whose freshly-fetched version differs from the cache-loaded
     * one are swapped into {@link #installedGameModPacks} in place. Per-pack failures
     * are non-fatal (the cached version is kept and a silent warning logged); a
     * failure of the overall pass is reported via {@link #fireBackgroundError}.
     * Assigns {@link #installedRevalidateFuture} as a side effect.
     *
     * @param manifestUrls the manifest URLs of the installed packs to revalidate
     *
     * @since 3.5
     */
    private static void startInstalledRevalidateAsync( List< String > manifestUrls ) {
        installedRevalidateFuture = CompletableFuture.runAsync( () -> {
            try {
                manifestUrls.parallelStream().forEach( manifestUrl -> {
                    try {
                        GameModPack fresh = GameModPackFetcher.get( manifestUrl, true );
                        // GameModPackFetcher.get never returns null on failure — it returns a
                        // createFailedModPack sentinel (null mod list, failedLoad = true). Swapping
                        // that into the live list would replace a perfectly good cached pack with an
                        // unlaunchable one, so a transient network blip would break the next launch.
                        // Keep the cached entry instead and let the caller see stale-but-valid data.
                        if ( fresh == null || fresh.isFailedLoad() ) {
                            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.revalidateUnusable", manifestUrl ) );
                            return;
                        }
                        // Walk the live list and replace the matching entry. CopyOnWriteArrayList
                        // semantics: set() is atomic per index. Match by manifest URL since
                        // pack names can change across versions.
                        for ( int i = 0; i < installedGameModPacks.size(); i++ ) {
                            GameModPack current = installedGameModPacks.get( i );
                            if ( current != null && manifestUrl.equals( current.getManifestUrl() ) ) {
                                // An update must not move this pack into another pack's folder.
                                GameModPack owner = findFolderOwner( fresh, installedGameModPacks );
                                if ( owner != null ) {
                                    Logger.logWarningSilent( LocalizationManager.format( "modpack.error.folderInUse",
                                                                     fresh.getPackName(), owner.getPackName() ) );
                                    break;
                                }
                                installedGameModPacks.set( i, fresh );
                                break;
                            }
                        }
                        try {
                            ModPackUpdateLog.recordRemoteVersionSeen( fresh );
                        }
                        catch ( Throwable t ) {
                            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.updateLogRecordFailed",
                                                             fresh.getPackName(), t.getMessage() ) );
                        }
                    }
                    catch ( Throwable t ) {
                        // Per-pack failure is non-fatal — the cached version stays in the list.
                        Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.backgroundRevalidateFailed",
                                                         manifestUrl, t.getMessage() ) );
                    }
                } );
            }
            catch ( Throwable t ) {
                Logger.logErrorSilent( LocalizationManager.get( "log.gameModPackManager.installedRevalidateFailed" ) );
                Logger.logThrowable( t );
                fireBackgroundError(
                        LocalizationManager.get( "gameModPackManager.installedRevalidateFailed" ), t );
            }
        } );
    }

    /**
     * Method to handle populating the list of installed mod packs, then the list of mod packs that are available for
     * install. If the application is in a state that support a graphical user interface, one will be displayed to show
     * the progress of this task.
     *
     * @since 1.0
     */
    public synchronized static void fetchModPackInfo() {
        // No more full-screen progress GUI takeover here. Historically every
        // install / uninstall / refresh routed through this method and saw the
        // launcher swap to a dedicated loading scene, then back to the original
        // view — jarring, especially for a sub-second refresh on a warm cache,
        // and visually inconsistent with the rest of the launcher (the main
        // menu and Library already use a subtle bottom-bar "Refreshing
        // modpacks…" indicator for the same kind of background work). Callers
        // that want to surface progress for a long-running op now flip their
        // own bottom-bar label / show a placeholder card and let this method
        // do its thing silently.
        // checkNetworkAvailability primes NetworkUtilities.offlineMode so
        // the isOffline() guard below sees a fresh signal; return value is
        // intentionally discarded since we only need the side-effect.
        NetworkUtilities.checkNetworkAvailability();
        fetchInstalledModPacks( null );
        if ( !NetworkUtilities.isOffline() ) {
            fetchAvailableModPacks( null );
        }
    }

    /**
     * Kicks off an async fetch of the available-modpacks list and returns the in-flight future.
     * Idempotent: if a fetch has already been started (or completed), returns the existing
     * future without starting a second one.
     *
     * <p>Used by the launcher startup path to keep the available-packs fetch off the critical
     * path — the main menu only needs installed packs to render, so available packs can load
     * in the background while the user is already looking at the modpack list. Callers that
     * actually need the data (e.g. the Game Library screen) hit
     * {@link #getAvailableModPacks()}, which blocks on this future when it's still running.</p>
     *
     * <p>No-op when offline — there's nothing to fetch, the returned future completes
     * immediately so {@link #isAvailableModPacksFetchPending()} reports false.</p>
     *
     * @return the future representing the background fetch (never null)
     *
     * @since 3.4
     */
    public static CompletableFuture< Void > startAvailableModPacksFetchAsync() {
        CompletableFuture< Void > existing = availableFetchFuture;
        if ( existing != null ) {
            return existing;
        }
        synchronized ( GameModPackManager.class ) {
            if ( availableFetchFuture != null ) {
                return availableFetchFuture;
            }
            if ( NetworkUtilities.isOffline() ) {
                availableFetchFuture = CompletableFuture.completedFuture( null );
                return availableFetchFuture;
            }
            availableFetchFuture = CompletableFuture.runAsync( () -> {
                try {
                    fetchAvailableModPacks( null );
                }
                catch ( Throwable t ) {
                    Logger.logErrorSilent( LocalizationManager.get( "log.gameModPackManager.availableFetchFailed" ) );
                    Logger.logThrowable( t );
                    fireBackgroundError(
                            LocalizationManager.get( "gameModPackManager.availableFetchFailed" ), t );
                }
            } );
            return availableFetchFuture;
        }
    }

    /**
     * Reports whether the background available-modpacks fetch is still running. Used by the
     * main menu to surface a tiny "loading available packs" indicator that disappears once the
     * background fetch completes.
     *
     * @return {@code true} if a fetch is in flight, {@code false} if not started, completed, or failed
     *
     * @since 3.4
     */
    public static boolean isAvailableModPacksFetchPending() {
        CompletableFuture< Void > f = availableFetchFuture;
        return f != null && !f.isDone();
    }

    /**
     * Returns the in-flight available-modpacks fetch future, or {@code null} if no fetch has
     * been started. Callers can attach a completion handler (e.g. to hide a "loading"
     * indicator in the UI) via {@link CompletableFuture#whenComplete(java.util.function.BiConsumer)}.
     *
     * @return the in-flight future, or {@code null} if not started
     *
     * @since 3.4
     */
    public static CompletableFuture< Void > getAvailableFetchFuture() {
        return availableFetchFuture;
    }

    /**
     * Gets and returns a list of the mod packs that are available for install.
     *
     * @return list of available mod packs
     *
     * @since 1.0
     */
    public static List< GameModPack > getAvailableModPacks() {
        // Wait for the background available-modpacks fetch BEFORE entering any synchronized
        // block — the background task acquires the class monitor when it runs
        // fetchAvailableModPacks, so if we held it here while waiting we'd deadlock against it.
        // The Library screen wants a complete view rather than a partial in-flight one.
        waitForAvailableFetch();

        return getAvailableModPacksLocked();
    }

    /**
     * Non-blocking variant of {@link #getAvailableModPacks()}. Returns whatever's currently in
     * the available-packs cache without waiting for the background fetch — empty list if the
     * fetch hasn't yet populated the cache.
     *
     * <p>Use this when the caller is rendering UI on the FX thread and wants to paint
     * <em>something</em> immediately rather than stalling for a cold network. Callers
     * should pair this with {@link #getAvailableFetchFuture()}.whenComplete(...) so the
     * UI re-renders once the real data arrives.</p>
     *
     * @return the current available-packs list (possibly empty); never {@code null}
     *
     * @since 3.5
     */
    public static List< GameModPack > getAvailableModPacksIfReady() {
        // Lock-free, like getInstalledModPacks(): the Library screen calls this on the FX
        // thread, and the class monitor is held through whole network fetches, installs and
        // uninstalls, which froze the screen for their duration.
        List< GameModPack > snapshot = availableGameModPacks;
        return snapshot == null ? Collections.emptyList() : snapshot;
    }

    /**
     * Synchronized inner accessor — kept separate from {@link #getAvailableModPacks()} so the
     * caller can safely wait on {@link #availableFetchFuture} before entering the lock.
     * Lazily triggers a full {@link #fetchModPackInfo()} when the lists have never been
     * populated (legacy fallback for callers that bypass the async startup path).
     *
     * @return the available mod packs list (may be {@code null} if a fetch failed to populate it)
     *
     * @since 3.4
     */
    private synchronized static List< GameModPack > getAvailableModPacksLocked() {
        // Populate lists if not already done (legacy fallback for callers that bypass the
        // async startup path — e.g. tests or future entry points that never call
        // startAvailableModPacksFetchAsync).
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }
        return availableGameModPacks;
    }

    /**
     * Blocks the calling thread until the background available-modpacks fetch finishes. No-op
     * if no fetch was ever started or the existing fetch has already completed. Must be called
     * outside any GameModPackManager.class synchronized block (the background fetch acquires
     * the same monitor — see {@link #getAvailableModPacks()} for the deadlock note).
     * An interruption / failure while waiting is logged silently and otherwise ignored.
     *
     * @since 3.4
     */
    private static void waitForAvailableFetch() {
        CompletableFuture< Void > f = availableFetchFuture;
        if ( f != null && !f.isDone() ) {
            try {
                f.get();
            }
            catch ( Exception e ) {
                Logger.logErrorSilent( LocalizationManager.get( "log.gameModPackManager.waitAvailableInterrupted" ) );
            }
        }
    }

    /**
     * Gets and returns a list of the manifest URLs of mod packs that are currently installed.
     *
     * @return list of installed mod pack manifest URLs
     *
     * @since 1.0
     */
    public static List< String > getInstalledModPackURLs() {
        // Lock-free like getInstalledModPacks(), which also populates the list on first use.
        // Only installed packs are needed here, so the available list isn't consulted.
        List< String > installedModPackUrls = new ArrayList<>();
        for ( GameModPack gameModPack : getInstalledModPacks() ) {
            installedModPackUrls.add( gameModPack.getManifestUrl() );
        }
        return installedModPackUrls;
    }

    /**
     * Gets and returns a list of the friendly names of mod packs that are available for install.
     *
     * @return list of installable mod pack friendly names
     *
     * @since 1.0
     */
    public static List< String > getAvailableModPackFriendlyNames() {
        // Wait for the background fetch outside the class lock — same deadlock note as
        // getAvailableModPacks().
        waitForAvailableFetch();
        return getAvailableModPackFriendlyNamesLocked();
    }

    /**
     * Synchronized inner accessor for {@link #getAvailableModPackFriendlyNames()} — kept
     * separate so the caller can wait on {@link #availableFetchFuture} before entering the
     * lock. Lazily triggers a full {@link #fetchModPackInfo()} when the lists have never been
     * populated (legacy fallback for callers that bypass the async startup path).
     *
     * @return list of available mod pack friendly names
     *
     * @since 3.4
     */
    private synchronized static List< String > getAvailableModPackFriendlyNamesLocked() {
        // Populate lists if not already done (legacy fallback for callers that bypass the
        // async startup path).
        if ( availableGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Populate list of available mod pack manifest URLs and return
        List< String > availableModPackFriendlyNames = new ArrayList<>();
        for ( GameModPack gameModPack : availableGameModPacks ) {
            availableModPackFriendlyNames.add( gameModPack.getFriendlyName() );
        }
        return availableModPackFriendlyNames;
    }

    /**
     * Gets and returns a list of the friendly names of mod packs that are currently installed.
     *
     * @return list of installed mod pack friendly names
     *
     * @since 1.0
     */
    public static List< String > getInstalledModPackFriendlyNames() {
        // Lock-free like getInstalledModPacks(), which also populates the list on first use.
        List< String > installedModPackFriendlyNames = new ArrayList<>();
        for ( GameModPack gameModPack : getInstalledModPacks() ) {
            if ( gameModPack.getFriendlyName() != null ) {
                installedModPackFriendlyNames.add( gameModPack.getFriendlyName() );
            }
        }
        return installedModPackFriendlyNames;
    }

    /**
     * Gets and returns the mod pack object of the installed mod pack with the specified name.
     *
     * @param packName mod pack name
     *
     * @return mod pack with specified name
     *
     * @since 1.0
     */
    public static GameModPack getInstalledModPackByName( String packName ) {
        // Read the (volatile) list reference into a local. Lock-free against
        // racing writers because the field is volatile and the underlying
        // CopyOnWriteArrayList is concurrent-iteration-safe.
        List< GameModPack > snapshot = installedGameModPacks;
        if ( snapshot == null ) {
            // First-ever access before any fetch has run — populate via the
            // existing synchronized init path so any concurrent first-readers
            // also see the populated list.
            fetchModPackInfo();
            snapshot = installedGameModPacks;
            if ( snapshot == null ) return null;
        }
        for ( GameModPack gameModPack : snapshot ) {
            if ( gameModPack.getPackName() != null && gameModPack.getPackName().equalsIgnoreCase( packName ) ) {
                return gameModPack;
            }
        }
        return null;
    }

    /**
     * Gets and returns the mod pack object of the installed mod pack with the specified URL.
     *
     * @param packUrl mod pack URL
     *
     * @return mod pack with specified URL
     *
     * @since 1.0
     */
    public static GameModPack getInstalledModPackByURL( String packUrl ) {
        // See getInstalledModPackByName above for the same lock-free rationale.
        List< GameModPack > snapshot = installedGameModPacks;
        if ( snapshot == null ) {
            fetchModPackInfo();
            snapshot = installedGameModPacks;
            if ( snapshot == null ) return null;
        }
        for ( GameModPack gameModPack : snapshot ) {
            if ( gameModPack.getManifestUrl() != null && gameModPack.getManifestUrl().equalsIgnoreCase( packUrl ) ) {
                return gameModPack;
            }
        }
        return null;
    }

    /**
     * Gets and returns the mod pack object of the installed mod pack with the specified friendly name.
     *
     * @param friendlyName mod pack friendly name
     *
     * @return mod pack with specified friendly name
     *
     * @since 1.0
     */
    public synchronized static GameModPack getInstalledModPackByFriendlyName( String friendlyName ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Find matching mod pack and return
        GameModPack foundGameModPack = null;
        for ( GameModPack gameModPack : installedGameModPacks ) {
            if ( gameModPack.getFriendlyName() != null &&
                    gameModPack.getFriendlyName().equalsIgnoreCase( friendlyName ) ) {
                foundGameModPack = gameModPack;
            }
        }
        return foundGameModPack;
    }

    /**
     * Uninstalls the specified mod pack from the launcher, keeping its files on disk.
     *
     * @param gameModPack mod pack to uninstall
     *
     * @return {@code false} when the uninstall was refused because the pack is launching or
     *         running
     *
     * @since 1.0
     */
    public synchronized static boolean uninstallModPack( GameModPack gameModPack ) {
        return uninstallModPack( gameModPack, false );
    }

    /**
     * Uninstalls the specified mod pack from the launcher, optionally deleting its install
     * folder. A pack that is launching or running is refused before anything is touched, so
     * a refused uninstall never deletes files (saves included).
     *
     * @param gameModPack mod pack to uninstall
     * @param deleteFiles whether to delete the pack's install folder as well
     *
     * @return {@code false} when the uninstall was refused because the pack is launching or
     *         running
     *
     * @since 2026.10
     */
    public synchronized static boolean uninstallModPack( GameModPack gameModPack, boolean deleteFiles ) {
        boolean done = uninstallGuarded( gameModPack, deleteFiles,
                com.micatechnologies.minecraft.launcher.game.session.GameSessionRegistry.get()::isPackActive,
                GameModPackManager::deletePackFolder,
                GameModPackManager::removeFromInstalledList );
        if ( !done ) {
            // Deleting the folder of a pack that is launching or running pulls files out from
            // under the game (and fails partway on Windows, which locks them).
            Logger.logWarningSilent( LocalizationManager.format( "log.modPackManager.uninstallRefusedRunning",
                                                                 gameModPack.getPackName() ) );
            com.micatechnologies.minecraft.launcher.utilities.NotificationManager.warn(
                    LocalizationManager.get( "notification.pack.running.title" ),
                    LocalizationManager.format( "notification.pack.running.uninstall", gameModPack.getFriendlyName() ) );
        }
        return done;
    }

    /**
     * The order of an uninstall, separated from its side effects so it can be tested: the
     * running-pack check comes first and, when it refuses, nothing else happens; otherwise the
     * folder is deleted (when asked) and then the pack is removed from the installed list.
     *
     * @param pack         the pack to uninstall
     * @param deleteFiles  whether to delete the pack's install folder
     * @param isActive     whether the pack is launching or running
     * @param deleteFolder deletes the pack's install folder
     * @param unregister   removes the pack from the installed list
     *
     * @return {@code false} when refused because the pack is active
     */
    static boolean uninstallGuarded( GameModPack pack,
                                     boolean deleteFiles,
                                     java.util.function.Predicate< GameModPack > isActive,
                                     java.util.function.Consumer< GameModPack > deleteFolder,
                                     java.util.function.Consumer< GameModPack > unregister )
    {
        if ( isActive.test( pack ) ) {
            return false;
        }
        if ( deleteFiles ) {
            deleteFolder.accept( pack );
        }
        unregister.accept( pack );
        return true;
    }

    /**
     * Deletes a pack's install folder. A failure is logged and does not stop the uninstall.
     *
     * @param pack the pack whose folder to delete
     */
    private static void deletePackFolder( GameModPack pack )
    {
        try {
            String root = pack.getPackRootFolder();
            if ( root == null ) {
                return;
            }
            java.io.File installDir = new java.io.File( root );
            if ( installDir.exists() ) {
                org.codehaus.plexus.util.FileUtils.deleteDirectory( installDir );
            }
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.deleteFolderFailed", e.getMessage() ) );
        }
    }

    /**
     * Removes a pack from the installed list and the install index, and saves the change.
     *
     * @param gameModPack the pack to remove
     */
    private static void removeFromInstalledList( GameModPack gameModPack )
    {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Remove specified pack from installed list
        if ( installedGameModPacks != null ) {
            installedGameModPacks.remove( gameModPack );
            // Drop the matching install-index entry so the next cold start
            // doesn't paint a ghost card for an uninstalled pack.
            try {
                String url = gameModPack.getManifestUrl();
                if ( url != null && !url.isBlank() ) {
                    InstallIndex.removeAndSave( url );
                }
            }
            catch ( Throwable t ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackManager.installIndexCleanupFailed",
                                                 t.getClass().getSimpleName() ) );
            }
            saveToConfig();
            fetchModPackInfo();
        }
        else {
            Logger.logErrorAsync( LocalizationManager.UNABLE_TO_UNINSTALL_MOD_PACK_TEXT + " " + gameModPack.getPackName() );
        }
    }

    /**
     * Uninstalls the mod pack with specified manifest URL from the launcher.
     *
     * @param url manifest URL of mod pack to uninstall
     *
     * @since 1.0
     */
    public synchronized static void uninstallModPackByURL( String url ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Find matching mod pack and remove
        for ( GameModPack gameModPack : installedGameModPacks ) {
            if ( gameModPack.getManifestUrl() != null && gameModPack.getManifestUrl().equals( url ) ) {
                uninstallModPack( gameModPack );
                break;
            }
        }
    }

    /**
     * Uninstalls the mod pack with specified friendly name from the launcher.
     *
     * @param friendlyName friendly name of mod pack to uninstall
     *
     * @since 1.0
     */
    public synchronized static void uninstallModPackByFriendlyName( String friendlyName ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Find matching mod pack and remove
        for ( GameModPack gameModPack : installedGameModPacks ) {
            final String modPackFriendlyName = gameModPack.getFriendlyName();
            if ( modPackFriendlyName != null && modPackFriendlyName.equals( friendlyName ) ) {
                uninstallModPack( gameModPack );
                break;
            }
        }
    }

    /**
     * The installed pack, from a different manifest, whose folder {@code candidate} would use,
     * or {@code null}. Folders are compared without regard to case, because pack folder names
     * keep only a name's letters and digits and Windows and macOS ignore case.
     *
     * @param candidate the pack about to be installed or updated
     * @param installed the installed packs
     *
     * @return the pack that already owns that folder, or {@code null}
     *
     * @since 2026.12
     */
    static GameModPack findFolderOwner( GameModPack candidate, List< GameModPack > installed )
    {
        String key = folderKey( candidate );
        if ( key == null || installed == null ) {
            return null;
        }
        for ( GameModPack other : installed ) {
            if ( other == null || other == candidate
                    || java.util.Objects.equals( other.getManifestUrl(), candidate.getManifestUrl() ) ) {
                continue;
            }
            if ( key.equals( folderKey( other ) ) ) {
                return other;
            }
        }
        return null;
    }

    private static String folderKey( GameModPack pack )
    {
        try {
            String folder = pack.getPackRootFolder();
            return folder == null ? null : folder.toLowerCase( java.util.Locale.ROOT );
        }
        catch ( RuntimeException e ) {
            return null;
        }
    }

    /**
     * Installs the specified mod pack in the launcher.
     *
     * @param gameModPack mod pack to install
     *
     * @since 1.0
     */
    public synchronized static void installModPack( GameModPack gameModPack ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Add specified pack to installed list
        if ( installedGameModPacks != null ) {
            GameModPack owner = findFolderOwner( gameModPack, installedGameModPacks );
            if ( owner != null ) {
                Logger.logError( LocalizationManager.format( "modpack.error.folderInUse",
                                                             gameModPack.getPackName(), owner.getPackName() ) );
                return;
            }
            installedGameModPacks.add( gameModPack );
            saveToConfig();
            fetchModPackInfo();
        }
        else {
            Logger.logErrorAsync( LocalizationManager.format( "log.gameModPackManager.unableToInstallModPack", gameModPack.getPackName() ) );
        }
    }

    /**
     * Installs the specified mod pack by friendly name in the launcher.
     *
     * @param friendlyName friendly name of mod pack to install
     *
     * @since 1.0
     */
    public synchronized static void installModPackByFriendlyName( String friendlyName ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        try {
            // Find mod pack by friendly name
            GameModPack locatedGameModPack = null;
            for ( GameModPack gameModPack : getAvailableModPacks() ) {
                final String modPackFriendlyName = gameModPack.getFriendlyName();
                if ( modPackFriendlyName.equals( friendlyName ) ) {
                    locatedGameModPack = gameModPack;
                    break;
                }
            }

            // Install mod pack
            if ( locatedGameModPack == null ) {
                Logger.logErrorAsync( LocalizationManager.UNABLE_TO_INSTALL_TEXT +
                                         " " +
                                         friendlyName +
                                         " " +
                                         LocalizationManager.BECAUSE_NOT_AVAILABLE_MOD_PACK_TEXT );
            }
            else {
                installModPack( locatedGameModPack );
            }
        }
        catch ( Exception e ) {
            Logger.logErrorAsync( LocalizationManager.UNABLE_TO_INSTALL_TEXT + " " + friendlyName );
            Logger.logThrowable( e );
        }
    }

    /**
     * Installs the specified mod pack by friendly name in the launcher.
     *
     * @param url manifest url of mod pack to install
     *
     * @since 1.0
     */
    public synchronized static void installModPackByURL( String url ) {
        // Populate lists if not already done
        if ( installedGameModPacks == null ) {
            fetchModPackInfo();
        }

        // Add mod pack
        GameModPack modPack = GameModPackFetcher.get( url,true );
        if ( modPack.getFriendlyName() != null ) {
            // If this URL is already installed (we're updating rather than
            // installing fresh), snapshot the pack's user-editable state to
            // a backup zip before the new manifest's content gets written
            // over the live install. ModpackBackupManager handles the
            // "auto-backup enabled" config check + the per-pack count/age
            // pruning policy internally; returns null when no backup was
            // created (fresh install with no prior state, or user disabled
            // backups).
            GameModPack existing = getInstalledModPackByURL( url );
            if ( existing != null ) {
                ModpackBackupManager.backupBeforeUpdate( existing );
            }
            installModPack( modPack );
        }
    }

    /**
     * Saves the installed mod pack list to the launcher configuration
     *
     * @since 1.0
     */
    public synchronized static void saveToConfig() {
        // Save installed mod packs to configuration
        ConfigManager.setInstalledModPacks( getInstalledModPackURLs() );
    }

    /**
     * Gets and returns a list of the mod packs that are installed.
     *
     * @return list of installed mod packs
     *
     * @since 1.1
     */
    public static List< GameModPack > getInstalledModPacks() {
        // Lock-free hot path: the field is volatile, the underlying
        // CopyOnWriteArrayList is concurrent-iteration-safe, and the only
        // case that needs the class monitor is the once-per-process
        // "list never populated" first read — fetchModPackInfo is itself
        // synchronized so any concurrent first-readers serialize cleanly
        // there. Removing the public-getter sync stops MCLauncherMainGui's
        // rebuildCards (called inline during the FX-thread setup pass) from
        // stalling on the in-flight background available-modpacks fetch
        // that holds the class monitor while it does a multi-second
        // network round-trip.
        List< GameModPack > snapshot = installedGameModPacks;
        if ( snapshot == null ) {
            fetchModPackInfo();
            snapshot = installedGameModPacks;
        }
        return snapshot;
    }
}
