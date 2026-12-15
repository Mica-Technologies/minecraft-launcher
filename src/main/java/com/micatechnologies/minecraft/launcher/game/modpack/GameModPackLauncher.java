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

import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.util.List;

import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.config.GameModeManager;
import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.files.RuntimeManager;
import com.micatechnologies.minecraft.launcher.files.SynchronizedFileManager;
import net.hycrafthd.minecraft_authenticator.login.User;
import com.micatechnologies.minecraft.launcher.game.modpack.manifests.GameAssetManifest;
import com.micatechnologies.minecraft.launcher.game.modpack.manifests.GameLibraryManifest;
import com.micatechnologies.minecraft.launcher.game.modpack.manifests.GameVersionManifest;
import com.micatechnologies.minecraft.launcher.utilities.ProcessUtilities;

/**
 * Encapsulates the game launching logic for a {@link GameModPack}, including classpath assembly, JVM argument
 * construction, log4j security configuration, and process creation.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 3.0
 */
class GameModPackLauncher
{
    /**
     * The modpack instance this launcher operates on.
     */
    private final GameModPack pack;

    /**
     * Optional progress provider for reporting launch progress to the UI.
     */
    private final GameModPackProgressProvider progressProvider;

    /** A cancellation check that never reports cancelled. */
    private static final java.util.function.BooleanSupplier NOT_CANCELLED = () -> false;

    /** Periodically-checked cancellation flag for <em>this</em> launch, set by
     *  {@link #launch} for its length only. Branches poll it between major steps so an
     *  in-flight cancel doesn't have to wait for the entire branch to complete. It used to
     *  read a single global "current launch", so with two launches in flight, cancelling one
     *  cancelled both. It is cleared when the launch ends because this launcher is cached per
     *  pack: a cancelled launch's check left in place made the next "Verify this pack" (which
     *  runs the same steps) fail as cancelled. */
    private volatile java.util.function.BooleanSupplier cancellationCheck = NOT_CANCELLED;

    /**
     * A launch step that may fail with a {@link ModpackException}.
     *
     * @param <T> what the step produces
     */
    @FunctionalInterface
    interface LaunchStep< T >
    {
        /**
         * Runs the step.
         *
         * @return its result
         *
         * @throws ModpackException if the step fails
         */
        T run() throws ModpackException;
    }

    /**
     * Runs {@code body} with {@code cancelled} as this launcher's cancellation check, and
     * clears the check afterwards however {@code body} ends.
     *
     * @param cancelled reports whether the launch has been cancelled; {@code null} never does
     * @param body      the launch
     * @param <T>       what the launch produces
     *
     * @return the result of {@code body}
     *
     * @throws ModpackException if {@code body} fails
     */
    < T > T withCancellationCheck( java.util.function.BooleanSupplier cancelled, LaunchStep< T > body )
    throws ModpackException
    {
        this.cancellationCheck = cancelled == null ? NOT_CANCELLED : cancelled;
        try {
            return body.run();
        }
        finally {
            this.cancellationCheck = NOT_CANCELLED;
        }
    }

    /**
     * Throws if the current launch has been cancelled. Branches call
     * this at strategic checkpoints (top of branch, between major
     * steps) so the launch aborts shortly after the user clicks
     * cancel rather than after every blocking download finishes.
     *
     * @throws ModpackException if {@link #cancellationCheck} reports the
     *                          current launch has been cancelled
     */
    void checkCancelled() throws ModpackException
    {
        // A parallel branch checks its own launch's flag, captured when the branch started:
        // the shared field is reset when the launch ends, and replaced by the next launch's.
        java.util.function.BooleanSupplier branch = BRANCH_CANCELLED.get();
        if ( ( branch != null ? branch : cancellationCheck ).getAsBoolean() ) {
            throw new ModpackException( LocalizationManager.get( "launch.error.cancelled" ) );
        }
    }

    /**
     * The last launched game process, if any.
     */
    private Process lastLaunchedProcess = null;

    /**
     * The pack's verify/scan state as it was on disk before this prepare run downloaded
     * anything. The scan decision uses this copy, never a re-read: files the content sync
     * writes into the pack root must not be able to vouch for a scan that never ran.
     */
    private volatile VerifyState scanStateAtStart = null;

    /**
     * Dedicated daemon pool for the parallel pre-launch I/O branches (modpack
     * content / Forge libs / MC libs + JRE). Those branches block for
     * seconds-to-minutes on HTTP and {@code awaitTermination}; running them on
     * the default {@code ForkJoinPool.commonPool()} (sized
     * {@code availableProcessors - 1}, meant for CPU-bound work) pins its workers
     * and, on low-core machines, effectively serializes the "parallel" branches
     * and starves any other {@code parallelStream} user during a launch.
     */
    /** How long a cancelled or failed launch waits for its parallel branches to stop before it
     *  returns, so a relaunch of the same pack doesn't run alongside the leftovers. */
    private static final long BRANCH_STOP_WAIT_MS = 10_000;

    /** The cancellation check of the launch a {@link #LAUNCH_IO_POOL} branch belongs to; set for
     *  the branch's duration. See {@link #checkCancelled()}. */
    private static final ThreadLocal< java.util.function.BooleanSupplier > BRANCH_CANCELLED = new ThreadLocal<>();

    /**
     * The parallel branches of one launch: lets the launch stop them for real. Cancelling a
     * {@code CompletableFuture} only marks it; the branch kept downloading, and once the launch
     * ended (resetting the shared cancellation check) it saw "not cancelled" at every
     * checkpoint, so a relaunch of the same pack ran alongside it in the same folder.
     */
    static final class Branches
    {
        private final java.util.concurrent.atomic.AtomicBoolean abort = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.Set< Thread > threads = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.concurrent.CountDownLatch done;
        private final java.util.function.BooleanSupplier cancelled;

        Branches( int count, java.util.function.BooleanSupplier launchCancelled )
        {
            done = new java.util.concurrent.CountDownLatch( count );
            cancelled = () -> abort.get() || launchCancelled.getAsBoolean();
        }

        /** Starts a branch on the launch I/O pool. */
        < T > java.util.concurrent.CompletableFuture< T > start( LaunchStep< T > body )
        {
            // The launch's download scope, so the branch's downloads report to this launch.
            final Object downloadScope = com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities
                    .currentDownloadScope();
            return java.util.concurrent.CompletableFuture.supplyAsync( () -> {
                Thread self = Thread.currentThread();
                threads.add( self );
                BRANCH_CANCELLED.set( cancelled );
                com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities.setDownloadScope( downloadScope );
                try {
                    return body.run();
                }
                catch ( Throwable t ) {
                    throw rethrowAsCompletion( t );
                }
                finally {
                    BRANCH_CANCELLED.remove();
                    com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities.setDownloadScope( null );
                    threads.remove( self );
                    Thread.interrupted();  // don't hand an interrupt on to the pool's next task
                    done.countDown();
                }
            }, LAUNCH_IO_POOL );
        }

        /** Stops every branch still running (each sees the abort at its next checkpoint, and a
         *  blocking wait is interrupted) and waits a bounded time for them to finish. Keeps the
         *  caller's interrupt status. */
        void abortAndWait()
        {
            abort.set( true );
            threads.forEach( Thread::interrupt );
            boolean interrupted = Thread.interrupted();
            try {
                if ( !done.await( BRANCH_STOP_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS ) ) {
                    Logger.logWarningSilent( LocalizationManager.get( "log.gameModPackLauncher.branchesStillRunning" ) );
                }
            }
            catch ( InterruptedException e ) {
                interrupted = true;
            }
            finally {
                if ( interrupted ) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static final java.util.concurrent.ExecutorService LAUNCH_IO_POOL =
            java.util.concurrent.Executors.newCachedThreadPool( r -> {
                Thread t = new Thread( r, "mica-launch-io" );
                t.setDaemon( true );
                return t;
            } );

    // region Log4j security config constants

    /**
     * Mojang security-patched log4j config for MC 1.12-1.16.5. Uses PatternLayout with {@code %msg{nolookups}} to
     * mitigate CVE-2021-44228 (Log4Shell).
     */
    private static final String LOG4J_CONFIG_112_116_URL
            = "https://launcher.mojang.com/v1/objects/02937d122c86ce73319ef9975b58896fc1b491d1/log4j2_112-116.xml";
    private static final String LOG4J_CONFIG_112_116_SHA1 = "02937d122c86ce73319ef9975b58896fc1b491d1";
    private static final String LOG4J_CONFIG_112_116_NAME = "log4j2_112-116.xml";

    /**
     * Mojang security-patched log4j config for MC 1.7-1.11.2. Uses RegexFilter to deny {@code ${...}} patterns
     * since older Log4j doesn't support {@code {nolookups}}.
     */
    private static final String LOG4J_CONFIG_17_111_URL
            = "https://launcher.mojang.com/v1/objects/4bb89a97a66f350bc9f73b3ca8509632682aea2e/log4j2_17-111.xml";
    private static final String LOG4J_CONFIG_17_111_SHA1 = "4bb89a97a66f350bc9f73b3ca8509632682aea2e";
    private static final String LOG4J_CONFIG_17_111_NAME = "log4j2_17-111.xml";

    // endregion

    /**
     * Constructs a new launcher for the given modpack.
     *
     * @param pack             the modpack to launch
     * @param progressProvider optional progress provider, may be null
     *
     * @since 3.0
     */
    GameModPackLauncher( GameModPack pack, GameModPackProgressProvider progressProvider )
    {
        this.pack = pack;
        this.progressProvider = progressProvider;
    }

    /**
     * Returns the last launched game process, if available.
     *
     * @return the game Process, or null
     *
     * @since 3.0
     */
    Process getLastLaunchedProcess()
    {
        return lastLaunchedProcess;
    }

    /**
     * Verify all local modpack files, download files if necessary, and compile the classpath String for running this
     * modpack.
     *
     * @return modpack classpath String
     *
     * @throws ModpackException if unable to update modpack or build classpath
     *
     * @since 3.0
     */
    String buildClasspath() throws ModpackException
    {
        // Refuse to launch a pack whose manifest failed to load. Such a pack carries a null mod
        // list, which the downstream sync would treat as "this pack has no mods" — wiping the
        // installed mods folder and launching modless. Aborting here keeps the existing install
        // intact and surfaces the real problem (manifest/network unavailable) instead.
        // Also covers the install-index stub: a pack painted from install_index.json carries the
        // same null mod list but has failedLoad == false, so it slipped past the original
        // isFailedLoad-only check and launched modless. Both states mean the same thing — we never
        // loaded this pack's real manifest, so we don't know what its mod set is.
        if ( pack.isFailedLoad() || pack.isStub() ) {
            throw new ModpackException( pack.isFailedLoad()
                    ? LocalizationManager.format( "launch.error.manifestNotLoaded", pack.getPackName() )
                    : LocalizationManager.format( "launch.error.manifestNotFullyLoaded", pack.getPackName() ) );
        }

        if ( progressProvider != null ) {
            progressProvider.setCurrText( LocalizationManager.get( "gameModPackLauncher.progress.preparingModpack" ) );
        }

        // Decide this launch's verify mode and put it, with the audit-log target, on the pack
        // for the length of the prepare run. The pack's loader, manifests and file sync hand
        // that context to every ManagedGameFile they check. FULL hashes every file; FAST_PATH
        // accepts files on existence + non-zero size.
        //
        // It lives on this pack rather than in a global because several packs can prepare at
        // once (GameSessionRegistry admits one launch per pack, not one overall) and their
        // downloads share one thread pool: a global let one pack's FAST_PATH leak into another
        // pack's FULL verify, and filed one pack's re-downloads in another pack's audit log.
        //
        // getLaunchCount() + 1 is the launch number recordLaunchStart will commit once this
        // launch succeeds, so audit entries line up with the official launch count the detail
        // modal reads back.
        // The fingerprint is the manifest hash plus, when any optional mods are on, which ones:
        // switching an optional mod changes it, so the next launch runs a FULL verify and the
        // security scan treats the pack as changed. Captured once so the decision and the sidecar
        // written after a successful verify agree even if the player toggles mid-launch.
        final String fingerprint = pack.getVerifyFingerprint();
        scanStateAtStart = VerifyState.loadForPack( pack );
        final LaunchVerifyMode chosenMode = decideLaunchVerifyMode( fingerprint );
        Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.verifyMode", pack.getPackName(), chosenMode ) );
        LaunchPrepareContext prevContext = pack.getPrepareContext();
        pack.setPrepareContext( LaunchPrepareContext.forLaunch( chosenMode, pack.getPackRootFolder(),
                                                                pack.getLaunchCount() + 1 ) );
        try {
            String classpath = buildClasspathInner();
            // Persist the sidecar ONLY after a successful FULL verify. A FAST_PATH
            // run didn't validate anything new, so bumping verifiedAt would let
            // the TTL never bite — defeating the staleness safety net. We do
            // refresh the manifestSha256 in case it ever drifts (shouldn't,
            // since the decision required it to match) but the verifiedAt
            // stays anchored to the last actual hash sweep.
            if ( chosenMode == LaunchVerifyMode.FULL
                    && fingerprint != null ) {
                // Read-modify-write so the scan-tracking fields (lastScannedAt /
                // lastScannedManifestSha256) the scan step writes aren't clobbered
                // by a verify-only update.
                VerifyState existing = VerifyState.loadForPack( pack );
                VerifyState fresh = VerifyState.successfulVerify(
                        existing, fingerprint );
                VerifyState.saveForPack( pack, fresh );
                Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.wroteVerifyState",
                                         pack.getPackName(), fresh.verifiedAt ) );
            }
            return classpath;
        }
        finally {
            // Always restore so a later run of this pack starts from a known state
            // regardless of how this one ended.
            pack.setPrepareContext( prevContext );
        }
    }

    /**
     * Rolls up every fast-path eligibility check into a single decision for
     * this launch. See {@link VerifyState#decideMode} for the conditions.
     *
     * @return the {@link LaunchVerifyMode} to install for this launch —
     *         {@link LaunchVerifyMode#FULL} when the cached verify state is
     *         missing, stale, manifest-mismatched, or the per-pack opt-out is
     *         set; otherwise {@link LaunchVerifyMode#FAST_PATH}
     *
     * @param fingerprint the pack's verify fingerprint for this launch
     *                    ({@link GameModPack#getVerifyFingerprint()})
     */
    private LaunchVerifyMode decideLaunchVerifyMode( String fingerprint )
    {
        // Servers launch infrequently (on service start / crash-restart) and are highly
        // update-sensitive: a headless server silently running a stale mod set is worse than
        // paying a full hash verify each launch. Never fast-path in server mode — always
        // FULL-verify so every file is re-checked against the current manifest and any stale
        // mod re-downloads. (Clients keep fast-path for snappy repeat launches.)
        if ( com.micatechnologies.minecraft.launcher.config.GameModeManager.isServer() ) {
            return LaunchVerifyMode.FULL;
        }

        // Honor the per-pack "always verify" opt-out. The launcher-wide
        // "force-full-verify-next-launch" lever isn't a separate flag in
        // 3.3's design — the user-facing global action (Settings → Security
        // → "Verify all game files now") synchronously verifies every pack
        // by calling pack.verifyAllFilesNow() rather than scheduling a flag
        // for the next launch, so no flag plumbing here.
        boolean perPackOptOut = pack.getManifestUrl() != null
                && ConfigManager.getAlwaysVerifyOnLaunch( pack.getManifestUrl() );
        VerifyState existing = VerifyState.loadForPack( pack );
        return VerifyState.decideMode(
                existing,
                fingerprint,
                VerifyState.DEFAULT_TTL_MS,
                perPackOptOut,
                /* globalForceFullVerify */ false );
    }

    /**
     * Force-runs {@link #buildClasspath()} in {@link LaunchVerifyMode#FULL}
     * mode regardless of fast-path eligibility, then discards the resulting
     * classpath. Used by the "Verify this pack now" / "Verify all game files"
     * UI actions in step 4. The sidecar gets written automatically by
     * buildClasspath on success since this is a FULL-mode run.
     *
     * @throws ModpackException if the underlying classpath build / file
     *                          verification fails
     */
    void verifyAllFilesNow() throws ModpackException
    {
        buildClasspathForceFull();
    }

    /**
     * Variant of {@link #buildClasspath()} that hardcodes FULL verify and
     * skips the per-pack opt-out / global-flag decision. Used by the
     * verify-now actions; not by the normal Play path.
     *
     * @throws ModpackException if unable to build the classpath / verify files
     */
    private void buildClasspathForceFull() throws ModpackException
    {
        Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.forceFullVerify", pack.getPackName() ) );
        LaunchPrepareContext prevContext = pack.getPrepareContext();
        pack.setPrepareContext( LaunchPrepareContext.fullVerify() );
        try {
            scanStateAtStart = VerifyState.loadForPack( pack );
            final String fingerprint = pack.getVerifyFingerprint();
            buildClasspathInner();
            if ( fingerprint != null ) {
                VerifyState existing = VerifyState.loadForPack( pack );
                VerifyState fresh = VerifyState.successfulVerify(
                        existing, fingerprint );
                VerifyState.saveForPack( pack, fresh );
            }
        }
        finally {
            pack.setPrepareContext( prevContext );
        }
    }

    /**
     * The actual buildClasspath body. Extracted so {@link #buildClasspath()}
     * can wrap it in the verify-mode install / restore lifecycle without
     * the body needing to know that ceremony exists.
     *
     * <p>Runs the four pre-launch download stages (modpack content, loader
     * libraries, Minecraft libraries + assets, and JRE install) — in parallel
     * on {@link #LAUNCH_IO_POOL} for modded packs, sequentially for vanilla —
     * then the post-install processors step (Forge / NeoForge only) and the
     * security scan, before merging the loader and Minecraft classpaths with
     * Maven-coordinate-aware, loader-priority dedup.</p>
     *
     * @return the merged, deduplicated classpath String for the game JVM
     *
     * @throws ModpackException if any download / verify / patch / scan stage
     *                          fails, or the launch is cancelled
     */
    private String buildClasspathInner() throws ModpackException
    {
        // The four pre-launch download stages have no real data dependency on each
        // other within a single launch:
        //   - Modpack content (mods + configs + ...) writes under <packRoot>/{mods,
        //     config,resourcepacks,shaderpacks}
        //   - Forge libraries writes under <packRoot>/libraries/forge-side
        //   - MC libraries + assets writes under <packRoot>/libraries + the shared
        //     assets folder
        //   - JRE install writes under the launcher-wide runtime folder
        // None of these touch the same file paths. Run them as parallel CompletableFutures
        // when a tracker bridge is wired up (the Play path always provides one).
        //
        // The Forge processors step (step 5) genuinely depends on having both Forge libs
        // AND MC libs AND the JRE in place — it's an external java -jar invocation against
        // the installed Forge installer's processor scripts. So it joins after the parallel
        // group. Security scan (step 6) reads <packRoot>/mods and the libraries we just
        // downloaded, so it also joins after.
        //
        // For headless callers without a bridge (no GUI), the parallel orchestration still
        // works — the handles just don't drive any UI. Per-step error handling is wired
        // through each branch's try/catch so a failure in one branch marks its row failed
        // and surfaces the exception; sibling branches finish naturally for now (step 4
        // will add cancellation propagation).

        final LaunchTrackerProgressBridge bridge =
                ( progressProvider instanceof LaunchTrackerProgressBridge )
                        ? (LaunchTrackerProgressBridge) progressProvider
                        : null;

        String forgeAssetClasspath = "";
        final GameLibraryManifest libraryManifest;
        final String minecraftAssetClasspath;

        if ( !pack.isVanillaVersion() ) {
            // Three parallel branches for a Forge launch: modpack content / Forge libs /
            // (MC libs + assets → JRE install). The third branch is sequential internally
            // because the JRE install depends on the library manifest fetched at the top of
            // the same branch.
            final StepProgressHandle modpackContentH = handleFor( bridge,
                    LaunchProgressTracker.StepId.MODPACK_CONTENT );
            final StepProgressHandle forgeLibsH = handleFor( bridge,
                    LaunchProgressTracker.StepId.FORGE_LIBS );
            final StepProgressHandle mcLibsH = handleFor( bridge,
                    LaunchProgressTracker.StepId.MC_LIBS_ASSETS );
            final StepProgressHandle jreH = handleFor( bridge,
                    LaunchProgressTracker.StepId.JRE_INSTALL );

            final Branches branches = new Branches( 3, cancellationCheck );
            java.util.concurrent.CompletableFuture< Void > branchModpackContent = branches.start( () -> {
                doModpackContent( modpackContentH );
                return null;
            } );
            java.util.concurrent.CompletableFuture< String > branchForgeLibs =
                    branches.start( () -> doForgeLibs( forgeLibsH ) );
            java.util.concurrent.CompletableFuture< McLibsAndJreResult > branchMcLibsJre =
                    branches.start( () -> doMcLibsThenJre( mcLibsH, jreH ) );

            try {
                java.util.concurrent.CompletableFuture.allOf( branchModpackContent,
                                                               branchForgeLibs,
                                                               branchMcLibsJre ).get();
                forgeAssetClasspath = branchForgeLibs.get();
                McLibsAndJreResult mcResult = branchMcLibsJre.get();
                libraryManifest = mcResult.manifest;
                minecraftAssetClasspath = mcResult.classpath;
            }
            catch ( InterruptedException ie ) {
                // The launch was interrupted (cancel button, parent thread interrupted,
                // etc.). Cancel siblings best-effort, restore the interrupt flag, and
                // surface the cancellation as a ModpackException so the caller can
                // navigate back. CompletableFuture.cancel(true) is best-effort — most
                // blocking HTTP reads don't respond to Thread.interrupt, so siblings
                // may finish in the background, but the user has already moved on.
                Thread.currentThread().interrupt();
                cancelSiblings( branchModpackContent, branchForgeLibs, branchMcLibsJre );
                branches.abortAndWait();
                throw new ModpackException( LocalizationManager.get( "launch.error.preLaunchCancelled" ), ie );
            }
            catch ( java.util.concurrent.ExecutionException ee ) {
                // One branch failed. Cancel the rest so the user isn't watching a
                // half-cancelled progress card finish three more steps after the X
                // already appeared on the failed row.
                cancelSiblings( branchModpackContent, branchForgeLibs, branchMcLibsJre );
                branches.abortAndWait();
                throw unwrapModpackException( ee );
            }
            catch ( java.util.concurrent.CompletionException ce ) {
                cancelSiblings( branchModpackContent, branchForgeLibs, branchMcLibsJre );
                branches.abortAndWait();
                throw unwrapModpackException( ce );
            }

            // --- Step 5: post-install patching (Forge / NeoForge processors) ---
            // Sequential, depends on MC libs + loader libs + JRE all present.
            // Skipped entirely for loaders without a post-install step
            // (Fabric is a runtime loader — KnotClient patches in-memory at
            // launch rather than at install). Skipping the call avoids
            // logging a "running" + "done" pair for a no-op.
            if ( pack.usesPostInstallSteps() ) {
                final StepProgressHandle procH = handleFor( bridge,
                        LaunchProgressTracker.StepId.FORGE_PROCESSORS );
                doForgeProcessors( procH, libraryManifest.getRequiredRuntimeComponent() );
            }
        }
        else {
            // Vanilla packs have no modpack content or Forge stages. Just MC libs + JRE
            // sequentially, then scan. The "parallel" orchestration would be just one branch
            // — keep it serial to avoid the CompletableFuture overhead on the simpler path.
            final StepProgressHandle mcLibsH = handleFor( bridge,
                    LaunchProgressTracker.StepId.MC_LIBS_ASSETS );
            final StepProgressHandle jreH = handleFor( bridge,
                    LaunchProgressTracker.StepId.JRE_INSTALL );
            McLibsAndJreResult vanillaResult = doMcLibsThenJre( mcLibsH, jreH );
            libraryManifest = vanillaResult.manifest;
            minecraftAssetClasspath = vanillaResult.classpath;
        }

        // --- Step 6: Security scan ---
        // Sequential after everything else: scans the mods we just synced and the
        // libraries we just downloaded.
        final StepProgressHandle scanH = handleFor( bridge,
                LaunchProgressTracker.StepId.SECURITY_SCAN );
        doSecurityScan( scanH );

        // Combine classpaths with Maven-coord-aware dedup. Naive
        // concatenation would put two versions of the same library on
        // the classpath when Fabric / NeoForge ships a newer version of
        // an artifact Mojang's vanilla manifest also lists (ASM is the
        // common case — Fabric needs ASM 9.7.1, vanilla MC 1.21.5 ships
        // ASM 9.6; Fabric refuses to start when both are present).
        // The loader's classpath entries win — they're the ones the
        // loader was built against and the launcher contract is "the
        // loader knows what versions it needs."
        return mergeClasspathsLoaderPriority( forgeAssetClasspath, minecraftAssetClasspath );
    }

    /**
     * Merge two classpath strings, deduplicating entries by Maven
     * coordinate (group/artifact + classifier) and preferring entries
     * from {@code loaderClasspath} when there's a conflict. Order is
     * preserved within each input — loader entries first in their
     * original order, then any MC entries that don't collide.
     *
     * <p>The dedup key is derived from the path structure: each
     * library lives at {@code .../libraries/<group>/<artifact>/<version>/<artifact>-<version>[-<classifier>].jar}.
     * The version directory and the version segment of the filename
     * are stripped, leaving {@code <group-path>/<artifact>:<artifact>[-<classifier>].jar}
     * as the key. Different versions of the same artifact + classifier
     * collide; different classifiers of the same artifact don't (LWJGL
     * natives variants stay distinct).</p>
     *
     * @param loaderClasspath the loader-provided classpath entries, which win
     *                        on coordinate collision; may be {@code null}/empty
     * @param mcClasspath     the vanilla Minecraft classpath entries, added
     *                        only where they don't collide with a loader entry;
     *                        may be {@code null}/empty
     *
     * @return the merged classpath, entries joined by {@link File#pathSeparator},
     *         with the redundant vanilla {@code bin/minecraft.jar} dropped when
     *         the loader supplies a patched client
     */
    static String mergeClasspathsLoaderPriority( String loaderClasspath,
                                                          String mcClasspath )
    {
        java.util.LinkedHashMap< String, String > byCoord = new java.util.LinkedHashMap<>();
        addClasspathEntries( byCoord, loaderClasspath, false );
        addClasspathEntries( byCoord, mcClasspath, true );

        // When the loader provides a patched MC client (modern Forge
        // 1.13+ or any NeoForge), the vanilla bin/minecraft.jar is
        // redundant — and on Java's module system (used by modlauncher
        // 10+ and bootstraplauncher 2+) it actively collides because
        // both the patched-client jar AND the vanilla minecraft.jar
        // get auto-named the "minecraft" module, producing
        // "java.lang.module.ResolutionException: Module X reads more
        // than one module named minecraft". Drop the vanilla one when
        // a patched client is present. Legacy Forge (1.7-1.12) has no
        // patched client so the vanilla jar stays on the classpath.
        if ( loaderProvidesPatchedClient( byCoord.values() ) ) {
            byCoord.values().removeIf( GameModPackLauncher::isVanillaMinecraftJar );
        }

        return String.join( File.pathSeparator, byCoord.values() );
    }

    /**
     * True iff any classpath entry is a modern-Forge / NeoForge
     * patched client jar. Recognises both by their Maven path
     * (libraries/net/minecraftforge/forge/.../forge-VERSION-client.jar
     * or libraries/net/neoforged/neoforge/.../neoforge-VERSION-client.jar).
     *
     * @param entries the classpath entries to inspect
     *
     * @return {@code true} if at least one entry is a Forge / NeoForge
     *         patched client jar; {@code false} otherwise
     */
    private static boolean loaderProvidesPatchedClient( java.util.Collection< String > entries )
    {
        for ( String entry : entries ) {
            String normalized = entry.replace( '\\', '/' );
            if ( !normalized.endsWith( "-client.jar" ) ) continue;
            if ( normalized.contains( "/net/minecraftforge/forge/" )
                    || normalized.contains( "/net/neoforged/neoforge/" ) ) {
                return true;
            }
        }
        return false;
    }

    /**
     * True iff the entry is the vanilla {@code bin/minecraft.jar} the
     * launcher places into each pack's install. We look for the
     * trailing path component rather than the full path because the
     * modpack root varies per-pack.
     *
     * @param entry the classpath entry to test
     *
     * @return {@code true} if the entry path ends with {@code /bin/minecraft.jar}
     */
    private static boolean isVanillaMinecraftJar( String entry )
    {
        String normalized = entry.replace( '\\', '/' );
        return normalized.endsWith( "/bin/minecraft.jar" );
    }

    /**
     * Splits a classpath String on the platform path separator and inserts each
     * non-blank entry into {@code byCoord} keyed by its
     * {@link #mavenCoordDedupKey(String) Maven dedup key}.
     *
     * @param byCoord       the accumulator map (coordinate key → entry),
     *                      mutated in place; iteration order is insertion order
     * @param classpath     the classpath String to split and add; a {@code null}
     *                      or empty value is a no-op
     * @param skipIfPresent when {@code true}, an entry is added only if its key
     *                      is absent (existing entries win); when {@code false},
     *                      an entry overwrites any existing value for its key
     */
    private static void addClasspathEntries( java.util.LinkedHashMap< String, String > byCoord,
                                              String classpath, boolean skipIfPresent )
    {
        if ( classpath == null || classpath.isEmpty() ) return;
        for ( String entry : classpath.split( java.util.regex.Pattern.quote( File.pathSeparator ) ) ) {
            if ( entry.isBlank() ) continue;
            String key = mavenCoordDedupKey( entry );
            if ( skipIfPresent ) {
                byCoord.putIfAbsent( key, entry );
            }
            else {
                byCoord.put( key, entry );
            }
        }
    }

    /**
     * Compute a dedup key for a classpath entry that's stable across
     * versions of the same Maven artifact but distinct across
     * classifiers. Falls back to the raw path when the entry doesn't
     * match the Maven directory layout.
     *
     * @param classpathEntry the single classpath entry (an absolute or relative
     *                       jar path) to derive a key from
     *
     * @return a version-agnostic dedup key of the form
     *         {@code <grandparentPath>:<artifact>[-<classifier>].jar}, or the
     *         raw {@code classpathEntry} when it doesn't follow the Maven
     *         {@code <artifact>/<version>/<artifact>-<version>.jar} layout
     */
    private static String mavenCoordDedupKey( String classpathEntry )
    {
        File f = new File( classpathEntry );
        File parent = f.getParentFile();
        if ( parent == null ) return classpathEntry;
        File grandparent = parent.getParentFile();
        if ( grandparent == null ) return classpathEntry;
        String versionDir = parent.getName();
        String filename = f.getName();
        // Strip "-<version>" from the filename to produce a
        // version-agnostic key — "asm-9.7.1.jar" → "asm.jar",
        // "lwjgl-3.3.3-natives-windows.jar" → "lwjgl-natives-windows.jar".
        String versionToken = "-" + versionDir;
        int idx = filename.indexOf( versionToken );
        String coordSuffix;
        if ( idx > 0 ) {
            coordSuffix = filename.substring( 0, idx ) + filename.substring( idx + versionToken.length() );
        }
        else {
            // Non-standard filename (no "<artifact>-<version>" pattern);
            // use the filename as-is so we don't accidentally dedup
            // unrelated jars together.
            coordSuffix = filename;
        }
        return grandparent.getAbsolutePath() + ":" + coordSuffix;
    }

    /**
     * Constructs a handle for the given step. Bridge-aware: returns a real
     * {@link StepProgressHandle} when a bridge is present, or {@code null} for
     * headless / non-tracker callers.
     *
     * @param bridge the progress bridge for this launch, or {@code null} when
     *               there is no launch-tracker UI to drive
     * @param stepId the launch step the handle should report progress for
     *
     * @return a {@link StepProgressHandle} for {@code stepId} when {@code bridge}
     *         is non-null; otherwise {@code null}
     */
    private static StepProgressHandle handleFor( LaunchTrackerProgressBridge bridge,
                                                  LaunchProgressTracker.StepId stepId )
    {
        return bridge != null ? bridge.handleFor( stepId ) : null;
    }

    /** Best-effort cancellation of every in-flight sibling future when one
     *  fails or the launch is cancelled. {@link java.util.concurrent.CompletableFuture#cancel(boolean)}
     *  doesn't actually interrupt the underlying worker thread on modern JDKs —
     *  it just marks the future cancelled — but the failed-launch unwind path
     *  has already navigated away, so siblings finishing in the background
     *  isn't user-visible.
     *
     * @param futures the in-flight branch futures to cancel; each is cancelled
     *                best-effort and any thrown error is swallowed
     */
    private static void cancelSiblings( java.util.concurrent.CompletableFuture< ? >... futures )
    {
        for ( java.util.concurrent.CompletableFuture< ? > f : futures ) {
            try { f.cancel( true ); }
            catch ( Throwable ignored ) { /* best-effort */ }
        }
    }

    /**
     * Wraps a non-{@link java.util.concurrent.CompletionException CompletionException}
     * throwable so it can propagate out of a CompletableFuture without being
     * mangled. Pure unwrapping helper.
     *
     * @param t the throwable raised inside a branch task
     *
     * @return {@code t} itself when it is already a {@code CompletionException};
     *         otherwise a new {@code CompletionException} wrapping {@code t}
     */
    private static java.util.concurrent.CompletionException rethrowAsCompletion( Throwable t )
    {
        if ( t instanceof java.util.concurrent.CompletionException ce ) {
            return ce;
        }
        return new java.util.concurrent.CompletionException( t );
    }

    /**
     * Unwraps the actual root cause from CompletionException / ExecutionException
     * layers and returns it as a {@link ModpackException}. Anything that isn't
     * already a ModpackException gets wrapped.
     *
     * @param t the (possibly wrapped) throwable from a failed branch future
     *
     * @return the unwrapped cause as a {@link ModpackException} — returned
     *         directly if it already was one, otherwise wrapped with the cause's
     *         message (or a generic fallback message)
     */
    private static ModpackException unwrapModpackException( Throwable t )
    {
        Throwable cause = t;
        while ( cause != null
                && ( cause instanceof java.util.concurrent.CompletionException
                        || cause instanceof java.util.concurrent.ExecutionException )
                && cause.getCause() != null ) {
            cause = cause.getCause();
        }
        if ( cause instanceof ModpackException me ) {
            return me;
        }
        return new ModpackException(
                cause != null && cause.getMessage() != null
                        ? cause.getMessage()
                        : LocalizationManager.get( "launch.error.stepFailed" ),
                cause );
    }

    /**
     * Holds the two return values from the MC libs + JRE sequential branch.
     *
     * @param manifest  the resolved Minecraft library manifest, needed later
     *                  for the runtime component, asset index, and game args
     * @param classpath the assembled vanilla Minecraft classpath String
     */
    private record McLibsAndJreResult( GameLibraryManifest manifest, String classpath ) {}

    // =========================================================================
    //  Per-step bodies — extracted so they're callable both sequentially (vanilla
    //  scan path) and in parallel (Forge content/libs/MC branches). Each method
    //  drives its own step lifecycle on the handle it receives: markRunning at
    //  entry, markFailed in the catch path, markDone on success.
    // =========================================================================

    /**
     * Modpack-content download stage: syncs mods, configs, resource packs,
     * shader packs, and initial files for the pack, applies the LWJGL2 ARM
     * mod patch where needed, and caches the pack images. Drives the step
     * lifecycle ({@code markRunning} / {@code markDone} / {@code markFailed})
     * on the supplied handle.
     *
     * @param handle the progress handle for this step, or {@code null} for
     *               headless callers (falls back to {@link #progressProvider})
     *
     * @throws ModpackException if a file sync fails or the launch is cancelled
     */
    private void doModpackContent( StepProgressHandle handle ) throws ModpackException
    {
        if ( handle != null ) handle.markRunning();
        try {
            checkCancelled();
            GameModPackFileSync fileSync = new GameModPackFileSync( pack,
                    handle != null ? handle : progressProvider );
            if ( handle != null ) {
                handle.startProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.downloadingMods" ), 15.0 );
            }
            fileSync.fetchLatestMods();
            checkCancelled();
            // A standalone loader profile (Cleanroom) runs LWJGL 3 on 1.12.2: no LWJGL 2 patch,
            // so no mods to disable for it.
            if ( !pack.usesStandaloneLoaderProfile() && Lwjgl2ArmPatcher.isNeeded( pack.getMinecraftVersion() ) ) {
                Lwjgl2ArmPatcher.disableIncompatibleMods(
                        pack.getPackRootFolder() + File.separator + "mods" );
            }
            if ( handle != null ) {
                handle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.modsReady" ) );
                handle.startProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.downloadingConfigs" ), 5.0 );
            }
            fileSync.fetchLatestConfigs();
            checkCancelled();
            fileSync.fetchLatestResourcePacks();
            checkCancelled();
            fileSync.fetchLatestShaderPacks();
            checkCancelled();
            fileSync.fetchLatestInitialFiles();
            checkCancelled();
            pack.cacheImages();
            if ( handle != null ) {
                handle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.configsReady" ) );
                handle.markDone();
            }
        }
        catch ( Throwable t ) {
            if ( handle != null ) handle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.contentSyncFailed", extractMessage( t ) ), t );
        }
    }

    /**
     * Loader-library download stage: builds the modloader's classpath
     * (downloading/verifying loader libraries as a side effect) for the
     * current game mode. Drives the step lifecycle on the supplied handle.
     *
     * @param handle the progress handle for this step, or {@code null} for
     *               headless callers (falls back to {@link #progressProvider})
     *
     * @return the loader-side classpath String
     *
     * @throws ModpackException if the loader library sync fails or the launch
     *                          is cancelled
     */
    private String doForgeLibs( StepProgressHandle handle ) throws ModpackException
    {
        if ( handle != null ) handle.markRunning();
        try {
            checkCancelled();
            GameModLoader loader = pack.getModLoader();
            String loaderName = loader.getName();
            if ( handle != null ) {
                handle.startProgressSection( LocalizationManager.format( "gameModPackLauncher.progress.downloadingLoaderLibs", loaderName ), 15.0 );
            }
            String cp = loader.buildClasspath(
                    GameModeManager.getCurrentGameMode(),
                    handle != null ? handle : progressProvider );
            checkCancelled();
            if ( handle != null ) {
                handle.endProgressSection( LocalizationManager.format( "gameModPackLauncher.progress.loaderLibsReady", loaderName ) );
                handle.markDone();
            }
            return cp;
        }
        catch ( Throwable t ) {
            if ( handle != null ) handle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.loaderLibsFailed", extractMessage( t ) ), t );
        }
    }

    /**
     * Minecraft-libraries-then-JRE stage: resolves the Minecraft library
     * manifest, builds the vanilla Minecraft classpath (downloading/verifying
     * libraries and assets), then installs/verifies the Java runtime the
     * manifest requires. The two sub-steps are sequential because the JRE
     * install depends on the manifest resolved first. Each sub-step drives its
     * own handle's lifecycle.
     *
     * @param mcHandle  the progress handle for the MC-libs/assets sub-step, or
     *                  {@code null} for headless callers
     * @param jreHandle the progress handle for the JRE-install sub-step, or
     *                  {@code null} for headless callers
     *
     * @return an {@link McLibsAndJreResult} carrying the resolved library
     *         manifest and the assembled Minecraft classpath
     *
     * @throws ModpackException if the library/asset sync or runtime install
     *                          fails, or the launch is cancelled
     */
    private McLibsAndJreResult doMcLibsThenJre( StepProgressHandle mcHandle,
                                                 StepProgressHandle jreHandle ) throws ModpackException
    {
        // MC libs + assets first
        if ( mcHandle != null ) mcHandle.markRunning();
        final GameLibraryManifest libraryManifest;
        final String classpath;
        try {
            checkCancelled();
            if ( mcHandle != null ) {
                mcHandle.startProgressSection(
                        LocalizationManager.get( "gameModPackLauncher.progress.downloadingMcLibs" ),
                        pack.isVanillaVersion() ? 40.0 : 20.0 );
            }
            // Route through the pack's memoized accessor so the version's
            // 2-4 MB client.json is parsed once and shared with the later
            // launch() call (and any UI renders), instead of re-parsed per call.
            libraryManifest = pack.getMinecraftLibraryManifest();
            checkCancelled();
            classpath = libraryManifest.buildMinecraftClasspath(
                    GameModeManager.getCurrentGameMode(),
                    mcHandle != null ? mcHandle : progressProvider );
            checkCancelled();
            if ( mcHandle != null ) {
                mcHandle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.mcLibsReady" ) );
                mcHandle.markDone();
            }
        }
        catch ( Throwable t ) {
            if ( mcHandle != null ) mcHandle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.minecraftFilesFailed", extractMessage( t ) ), t );
        }

        // Then JRE install (depends on libraryManifest above)
        final String procRuntimeComponent = libraryManifest.getRequiredRuntimeComponent();
        if ( jreHandle != null ) jreHandle.markRunning();
        try {
            if ( jreHandle != null ) {
                jreHandle.startProgressSection(
                        LocalizationManager.format( "gameModPackLauncher.progress.installingRuntime", procRuntimeComponent ),
                        pack.isVanillaVersion() ? 20.0 : 15.0 );
            }
            RuntimeManager.verifyRuntime( procRuntimeComponent, false,
                    jreHandle != null ? jreHandle::setCurrText
                                       : ( progressProvider != null ? progressProvider::setCurrText : null ) );
            if ( jreHandle != null ) {
                jreHandle.submitProgress( LocalizationManager.get( "gameModPackLauncher.progress.runtimeReady" ), 100.0 );
                jreHandle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.runtimeReady" ) );
                jreHandle.markDone();
            }
        }
        catch ( Throwable t ) {
            if ( jreHandle != null ) jreHandle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.runtimeFailed", extractMessage( t ) ), t );
        }

        return new McLibsAndJreResult( libraryManifest, classpath );
    }

    /**
     * Post-install processors stage: runs the loader's post-install steps
     * (the Forge / NeoForge patching pipeline) using the given Java runtime
     * component. Only invoked for loaders that declare post-install steps.
     * Drives the step lifecycle on the supplied handle.
     *
     * @param handle               the progress handle for this step, or
     *                             {@code null} for headless callers
     * @param procRuntimeComponent the Java runtime component the processors
     *                             should run under
     *
     * @throws ModpackException if the post-install run fails
     */
    private void doForgeProcessors( StepProgressHandle handle, String procRuntimeComponent )
            throws ModpackException
    {
        if ( handle != null ) handle.markRunning();
        try {
            if ( handle != null ) {
                handle.startProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.patchingFiles" ), 10.0 );
            }
            pack.getModLoader().runPostInstallSteps( GameModeManager.getCurrentGameMode(),
                    handle != null ? handle : progressProvider,
                    procRuntimeComponent );
            if ( handle != null ) {
                handle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.filesPatched" ) );
                handle.markDone();
            }
        }
        catch ( Throwable t ) {
            if ( handle != null ) handle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.processorsFailed", extractMessage( t ) ), t );
        }
    }

    /**
     * Security-scan stage: consults the effective {@link ScanFrequency} policy
     * for this pack and, when a scan is due, runs the malware scan over the
     * pack's downloaded mods and libraries, persisting the scan-tracking state
     * afterwards. When the policy says a scan isn't due, the step is marked
     * skipped with a localized reason rather than run. Drives the step lifecycle
     * on the supplied handle and transiently redirects the pack's progress
     * provider so scanner output lands on this step's row.
     *
     * @param handle the progress handle for this step, or {@code null} for
     *               headless callers
     *
     * @throws ModpackException if the scan fails or is interrupted
     */
    private void doSecurityScan( StepProgressHandle handle ) throws ModpackException
    {
        // Resolve the effective frequency for this pack (per-pack override, then
        // global default) and ask the policy whether the scan is due. Skipping
        // here is a safety-tradeoff the user explicitly chose in Settings /
        // modpack-detail Advanced — surface that on the row rather than silently
        // running, otherwise users can't tell their setting is doing anything.
        final com.micatechnologies.minecraft.launcher.game.modpack.ScanFrequency effective =
                com.micatechnologies.minecraft.launcher.config.ConfigManager
                        .effectiveScanFrequencyForPack( pack.getManifestUrl() );
        // The state captured before the content sync, not a fresh read (see scanStateAtStart).
        final com.micatechnologies.minecraft.launcher.game.modpack.VerifyState lastState = scanStateAtStart;
        final String currentManifestSha256 = pack.getVerifyFingerprint();
        // What is in mods/ now, after the content sync: a jar added without a manifest change
        // (by hand, or by a mod at run time) makes the scan run even when the frequency would skip.
        final String modsDigest = com.micatechnologies.minecraft.launcher.game.modpack.VerifyState
                .modsListingDigest( java.nio.file.Path.of( pack.getPackRootFolder() ) );
        if ( !com.micatechnologies.minecraft.launcher.game.modpack.ScanFrequency.shouldScan(
                effective, lastState, currentManifestSha256, modsDigest, true ) ) {
            Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.skippingScan",
                                     pack.getPackName(), effective.name() ) );
            if ( handle != null ) {
                String reason;
                switch ( effective ) {
                    case DISABLED:        reason = LocalizationManager.get( "gameModPackLauncher.scanSkip.disabled" ); break;
                    case ON_CHANGES_ONLY: reason = LocalizationManager.get( "gameModPackLauncher.scanSkip.noChange" ); break;
                    case DAILY:           reason = LocalizationManager.get( "gameModPackLauncher.scanSkip.recent" ); break;
                    default:              reason = LocalizationManager.get( "gameModPackLauncher.scanSkip.notDue" ); break;
                }
                handle.markSkipped( reason );
            }
            return;
        }

        if ( handle != null ) handle.markRunning();
        // The scanner reads pack.progressProvider internally for status output (via the
        // logOutput Function it constructs in scanModPackRootFolder). Temporarily redirect
        // that to our scan-step handle so the malware-scan log output lands on the right
        // row, then restore the bridge so anything downstream that reads the provider
        // still sees the canonical reference. progressProvider here is the launcher's
        // own field, which was the same reference pack.progressProvider held when the
        // launcher was constructed.
        final GameModPackProgressProvider previous = progressProvider;
        if ( handle != null ) {
            // swapProgressProviderTransiently (vs. setProgressProvider) so the
            // pack's cached launcher reference — i.e. THIS launcher, which is
            // about to spawn the game JVM and store the Process in its own
            // lastLaunchedProcess field — survives the swap. setProgressProvider
            // nullifies pack.launcher, which would orphan LauncherCore's
            // post-startGame getLastLaunchedProcess() call and leave the
            // launcher stuck on the progress screen even after the game starts.
            pack.swapProgressProviderTransiently( handle );
            handle.startProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.scanningMalware" ), 10.0 );
        }
        try {
            boolean complete = pack.scanModPackRootFolder();
            // Persist scan tracking so the next launch's shouldScan decision has
            // a real lastScannedAt / lastScannedManifestSha256 to look at.
            // Read-modify-write to preserve the verify-tracking fields. An incomplete
            // scan is not recorded, so the next launch scans again.
            if ( complete ) try {
                com.micatechnologies.minecraft.launcher.game.modpack.VerifyState existing =
                        com.micatechnologies.minecraft.launcher.game.modpack.VerifyState.loadForPack( pack );
                com.micatechnologies.minecraft.launcher.game.modpack.VerifyState fresh =
                        com.micatechnologies.minecraft.launcher.game.modpack.VerifyState.successfulScan(
                                existing, currentManifestSha256, modsDigest );
                com.micatechnologies.minecraft.launcher.game.modpack.VerifyState.saveForPack( pack, fresh );
            }
            catch ( Throwable t ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackLauncher.persistScanStateFailed",
                                                 pack.getPackName(), t.getClass().getSimpleName() ) );
            }
            if ( handle != null ) {
                handle.endProgressSection( LocalizationManager.get( "gameModPackLauncher.progress.scanComplete" ) );
                handle.markDone();
            }
        }
        catch ( IOException e ) {
            if ( handle != null ) handle.markFailed( extractMessage( e ) );
            throw new ModpackException( LocalizationManager.format( "launch.error.scanFailed", extractMessage( e ) ), e );
        }
        catch ( InterruptedException e ) {
            if ( handle != null ) handle.markFailed( extractMessage( e ) );
            throw new ModpackException( LocalizationManager.get( "launch.error.scanInterrupted" ), e );
        }
        catch ( Throwable t ) {
            if ( handle != null ) handle.markFailed( extractMessage( t ) );
            if ( t instanceof ModpackException me ) throw me;
            if ( t instanceof RuntimeException re ) throw re;
            throw new ModpackException( LocalizationManager.format( "launch.error.scanFailed", extractMessage( t ) ), t );
        }
        finally {
            // Always restore so the scan-step handle doesn't outlive its phase.
            // Same transient-swap rationale as the entry-side call above.
            pack.swapProgressProviderTransiently( previous );
        }
    }

    /**
     * Pulls a short error message out of a throwable for use in the failed-row
     * sub-text on the launch progress GUI.
     *
     * @param t the throwable to describe, possibly {@code null}
     *
     * @return the throwable's message if present, else its simple class name,
     *         or a localized "unknown failure" string when {@code t} is
     *         {@code null}
     */
    private static String extractMessage( Throwable t )
    {
        if ( t == null ) return LocalizationManager.get( "gameModPackLauncher.error.unknownFailure" );
        if ( t.getMessage() != null && !t.getMessage().isEmpty() ) return t.getMessage();
        return t.getClass().getSimpleName();
    }

    /**
     * Names (without the {@code -XX:} prefix and any {@code +}/{@code -}/{@code =value}
     * decoration) of HotSpot VM options that require {@code -XX:+UnlockExperimentalVMOptions}
     * before the JVM will accept them. Limited to the experimental flags the
     * launcher's own presets / hardware-tuner can emit; extend as needed.
     */
    private static final java.util.Set< String > EXPERIMENTAL_VM_OPTIONS = java.util.Set.of(
            "G1NewSizePercent",
            "G1MaxNewSizePercent",
            "G1MixedGCLiveThresholdPercent" );

    /**
     * Ensures {@code -XX:+UnlockExperimentalVMOptions} precedes any experimental
     * VM option in the given JVM-arg token list. If the unlock flag is already
     * present, or no experimental option is used, the list is left unchanged;
     * otherwise the unlock flag is inserted at the front so it is evaluated
     * before the options it gates.
     *
     * @param jvmArgs mutable list of tokenised JVM arguments (modified in place)
     */
    private static void ensureExperimentalOptionsUnlocked( List< String > jvmArgs )
    {
        final String unlockFlag = "-XX:+UnlockExperimentalVMOptions";
        if ( jvmArgs.contains( unlockFlag ) ) {
            return;
        }
        boolean usesExperimental = jvmArgs.stream().anyMatch( GameModPackLauncher::isExperimentalVmOption );
        if ( usesExperimental ) {
            jvmArgs.add( 0, unlockFlag );
        }
    }

    /**
     * Tests whether a JVM-arg token names an experimental HotSpot VM option
     * that requires {@code -XX:+UnlockExperimentalVMOptions}.
     *
     * @param arg the JVM-arg token to test, possibly {@code null}
     *
     * @return {@code true} if {@code arg} is a {@code -XX:} option whose name is
     *         in {@link #EXPERIMENTAL_VM_OPTIONS}, ignoring any {@code +}/{@code -}
     *         boolean prefix and {@code =value} suffix.
     */
    private static boolean isExperimentalVmOption( String arg )
    {
        if ( arg == null || !arg.startsWith( "-XX:" ) ) {
            return false;
        }
        String name = arg.substring( "-XX:".length() );
        if ( !name.isEmpty() && ( name.charAt( 0 ) == '+' || name.charAt( 0 ) == '-' ) ) {
            name = name.substring( 1 );
        }
        int eq = name.indexOf( '=' );
        if ( eq >= 0 ) {
            name = name.substring( 0, eq );
        }
        return EXPERIMENTAL_VM_OPTIONS.contains( name );
    }

    /**
     * The loader's server JVM arguments that are not already set. A {@code -Dname=value}
     * argument counts as set when any existing argument sets the same property, so an operator's
     * own value in the pack's or config's JVM arguments wins.
     *
     * @param loaderArgs the loader's server JVM arguments
     * @param argv       the command line so far
     *
     * @return the arguments to append, in order
     *
     * @since 2026.11
     */
    static List< String > serverJvmArgsToAdd( List< String > loaderArgs, List< String > argv )
    {
        List< String > add = new java.util.ArrayList<>();
        for ( String arg : loaderArgs ) {
            String key = arg.startsWith( "-D" ) && arg.contains( "=" ) ? arg.substring( 0, arg.indexOf( '=' ) + 1 )
                                                                       : arg;
            boolean present = argv.stream().anyMatch( a -> a.equals( arg ) || ( key.endsWith( "=" )
                                                                                  && a.startsWith( key ) ) );
            if ( !present ) {
                add.add( arg );
            }
        }
        return add;
    }

    /**
     * Parses an inherited {@code -Xms}/{@code -Xmx} JVM argument into a heap size in
     * megabytes, honoring the {@code g}/{@code m}/{@code k} unit suffix (case-insensitive).
     * A bare numeric value with no suffix is interpreted as bytes per the JVM convention.
     * <p>
     * This exists because the prior implementation stripped all non-digits and treated the
     * remaining number as MB, so {@code -Xmx4g} became {@code -Xmx4m} (4&nbsp;MB) — a heap
     * small enough to OOM the server immediately — and any digit-less token threw
     * {@link NumberFormatException}.
     *
     * @param arg the raw JVM argument (e.g. {@code -Xmx4g})
     *
     * @return the heap size in MB, or {@code 0} if the argument could not be parsed
     */
    private static long parseHeapArgToMb( String arg )
    {
        if ( arg == null ) {
            return 0L;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile( "(?i)-Xm[sx](\\d+)([gmk]?)" )
                .matcher( arg );
        if ( !m.find() ) {
            return 0L;
        }
        try {
            long value = Long.parseLong( m.group( 1 ) );
            String unit = m.group( 2 ).toLowerCase( java.util.Locale.ROOT );
            return switch ( unit ) {
                case "g" -> value * 1024L;
                case "m" -> value;
                case "k" -> value / 1024L;
                // No suffix: the JVM treats the value as bytes.
                default -> value / ( 1024L * 1024L );
            };
        }
        catch ( NumberFormatException e ) {
            return 0L;
        }
    }

    /**
     * The sign-in values a client launch passes to Minecraft.
     *
     * @param playerName  the player's username
     * @param uuid        the player's profile id
     * @param accessToken the Minecraft access token
     * @param session     the legacy {@code token:<accessToken>:<uuid>} session string
     *
     * @since 2026.10
     */
    record AuthArguments( String playerName, String uuid, String accessToken, String session )
    {
        /** Server launches carry no sign-in. */
        static final AuthArguments NONE = new AuthArguments( "", "", "", "" );

        /**
         * The arguments for a user. Pure, for testing.
         *
         * @param user the account to launch as
         *
         * @return its launch arguments
         *
         * @since 2026.10
         */
        static AuthArguments of( User user )
        {
            String name = user.name() == null ? "" : user.name();
            String uuid = user.uuid() == null ? "" : user.uuid();
            String token = user.accessToken() == null ? "" : user.accessToken();
            return new AuthArguments( name, uuid, token, "token:" + token + ":" + uuid );
        }
    }

    /**
     * Builds the full launch command, replaces all placeholders, and starts the game process.
     *
     * @param user      the account to launch as; ignored for a server, required for a client
     * @param cancelled reports whether this launch has been cancelled; polled between steps
     *
     * @return the spawned game process
     *
     * @throws ModpackException if unable to launch the game, or if a client launch has no account
     *
     * @since 3.0
     */
    Process launch( User user, java.util.function.BooleanSupplier cancelled ) throws ModpackException
    {
        return withCancellationCheck( cancelled, () -> launchAs( user ) );
    }

    /**
     * The body of {@link #launch}, run while that launch's cancellation check is in place.
     *
     * @param user the account to launch as; ignored for a server, required for a client
     *
     * @return the spawned game process
     *
     * @throws ModpackException if unable to launch the game, or if a client launch has no account
     */
    private Process launchAs( User user ) throws ModpackException
    {
        // The account is chosen by the caller (a pack can launch as an account other than the
        // default). A client launch with none would hand Minecraft empty credentials.
        if ( GameModeManager.isClient() && user == null ) {
            throw new ModpackException( LocalizationManager.get( "gameModPackLauncher.error.noAccount" ) );
        }
        AuthArguments auth = GameModeManager.isClient() ? AuthArguments.of( user ) : AuthArguments.NONE;

        // Get classpath, main class and Minecraft args
        String cp = buildClasspath();

        // Determine the required Java version from the Minecraft version manifest
        GameLibraryManifest libraryManifest = pack.getMinecraftLibraryManifest();

        String vanillaMainClass;
        try {
            vanillaMainClass = pack.isVanillaVersion() ? libraryManifest.getVanillaMainClass() : null;
        }
        catch ( Exception e ) {
            vanillaMainClass = null;
        }
        MainClassAndGameArgs mainAndArgs = mainClassAndGameArgs(
                GameModeManager.isClient(),
                vanillaMainClass,
                GameModeManager.isClient() ? libraryManifest.getGameArguments() : "",
                pack.isVanillaVersion() ? null : pack.getModLoader() );
        String minecraftMainClass = mainAndArgs.mainClass();
        String minecraftArgs = mainAndArgs.gameArgs();
        String runtimeComponent = libraryManifest.getRequiredRuntimeComponent();
        int requiredJavaMajorVersion = libraryManifest.getRequiredJavaMajorVersion();
        Logger.logStd( LocalizationManager.format( "log.gameModPackLauncher.versionRequiresRuntime",
                               pack.getMinecraftVersion(), runtimeComponent, requiredJavaMajorVersion ) );

        // Ensure the required Java runtime is available (should already be verified by buildClasspath,
        // but this call is cheap if already cached)
        RuntimeManager.verifyRuntime( runtimeComponent, false );

        if ( progressProvider != null ) {
            progressProvider.setCurrText( LocalizationManager.get( "gameModPackLauncher.progress.preparingLaunchCommand" ) );
        }

        // Build the argv list, one element per actual JVM/game argument.
        // Each element crosses to the child process as one literal arg —
        // no shell interpretation, no `"`-toggle escaping, no risk of a
        // pack-name or manifest field with embedded quotes injecting
        // extra args. ProcessBuilder + the new launchCommand(List, …)
        // overload feed this straight into the OS spawn primitives.
        java.util.List< String > argv = new java.util.ArrayList<>();

        // Add custom user JVM args first. ConfigManager exposes these as a
        // space-separated user-edited string; splitCommandLine tokenises it
        // (quote-aware) so a user-set "-Xss1m -Dfoo=bar baz" becomes three
        // separate argv entries.
        String customJvmArgs = ConfigManager.getCustomJvmArgs();
        if ( customJvmArgs != null && !customJvmArgs.isBlank() ) {
            List< String > customTokens = ProcessUtilities.splitCommandLine( customJvmArgs );
            // Defense-in-depth against a tampered config: drop any token still
            // carrying ${...} placeholder syntax so a value like
            // ${auth_access_token} can't be smuggled into argv and expanded by the
            // launch templating that runs after custom args are appended.
            // ConfigManager.getCustomJvmArgs already filters these on read; this
            // enforces it at the spawn boundary too.
            customTokens.removeIf( t -> t.contains(
                    com.micatechnologies.minecraft.launcher.utilities.JvmArgsValidator.PLACEHOLDER_OPEN ) );
            // Some G1 tuning flags the launcher emits (G1NewSizePercent /
            // G1MaxNewSizePercent, etc.) are *experimental* VM options. The JVM
            // aborts at startup ("... is experimental and must be enabled via
            // -XX:+UnlockExperimentalVMOptions") unless that unlock flag appears
            // first. Configs generated before the unlock flag was added — and any
            // hand-edited experimental flag — would otherwise crash the game, so
            // inject the unlock flag defensively when it's missing.
            ensureExperimentalOptionsUnlocked( customTokens );
            argv.addAll( customTokens );
        }

        // Add min and max RAM
        long minRAMMB = ConfigManager.getMinRam();
        long maxRAMMB = ConfigManager.getMaxRam();
        if ( GameModeManager.isServer() ) {
            RuntimeMXBean bean = ManagementFactory.getRuntimeMXBean();
            List< String > aList = bean.getInputArguments();
            for ( String s : aList ) {
                if ( s.contains( "Xms" ) ) {
                    long parsed = parseHeapArgToMb( s );
                    if ( parsed > 0 ) {
                        minRAMMB = parsed;
                    }
                    Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.configMinRam", s ) );
                }
                if ( s.contains( "Xmx" ) ) {
                    long parsed = parseHeapArgToMb( s );
                    if ( parsed > 0 ) {
                        maxRAMMB = parsed;
                    }
                    Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.configMaxRam", s ) );
                }
            }
        }
        argv.add( "-Xms" + minRAMMB + "m" );
        argv.add( "-Xmx" + maxRAMMB + "m" );

        // Handle logging configuration using Mojang's security-patched log4j configs
        // (CVE-2021-44228 / Log4Shell mitigation). These also use PatternLayout instead of XMLLayout
        // for the console appender, preventing XML clutter in stdout.
        // See: https://www.minecraft.net/en-us/article/important-message--security-vulnerability-java-edition
        // A standalone loader profile (Cleanroom) declares no logging config and ships its own
        // patched log4j, so Mojang's config file (which replaces the game's logging setup) is not
        // applied to it; the no-lookups flag still is.
        final boolean standaloneProfile = libraryManifest.isStandalone();
        if ( standaloneProfile ) {
            argv.add( "-Dlog4j2.formatMsgNoLookups=true" );
        }
        else {
            applyLog4jSecurityConfig( argv, pack.getMinecraftVersion() );
        }

        // Add natives path
        String nativesFolder = pack.getPackRootFolder() +
                File.separator +
                ModPackConstants.MODPACK_MINECRAFT_NATIVES_LOCAL_FOLDER;
        File nativesFolderFile = SynchronizedFileManager.getSynchronizedFile( nativesFolder );
        if ( nativesFolderFile.exists() ) {
            nativesFolderFile.setExecutable( true );
            nativesFolderFile.setReadable( true );
            nativesFolderFile.setWritable( true );
            File[] nativeFiles = nativesFolderFile.listFiles();
            if ( nativeFiles != null ) {
                for ( File f : nativeFiles ) {
                    f.setExecutable( true );
                    f.setReadable( true );
                    f.setWritable( true );
                }
            }
        }

        // On ARM64 with LWJGL2 patching, tell LWJGL and jinput to load natives from our patched
        // natives folder instead of extracting x86_64 binaries from the classpath JARs.
        // Also disable the narrator (text2speech) which depends on JNA 4.4 that lacks ARM64 natives,
        // and force JNA to use the system-installed library if available.
        if ( !standaloneProfile && Lwjgl2ArmPatcher.isNeeded( pack.getMinecraftVersion() ) ) {
            argv.add( "-Dorg.lwjgl.librarypath=" + nativesFolder );
            argv.add( "-Dnet.java.games.input.librarypath=" + nativesFolder );
            argv.add( "-Djna.nosys=false" );
            argv.add( "-Djna.boot.library.path=" );
            argv.add( "-Dmojang.text2speech.enabled=false" );
        }

        // Add manifest JVM arguments (from modern arguments.jvm if available).
        // The manifest joins them with spaces; tokenise via splitCommandLine so
        // arg with embedded ${} placeholders stays a single argv element
        // (placeholders get replaced per-element below).
        String manifestJvmArgs = libraryManifest.getJvmArguments();
        if ( !manifestJvmArgs.isEmpty() ) {
            argv.addAll( ProcessUtilities.splitCommandLine( manifestJvmArgs ) );
        }

        // Add loader-specific JVM arguments (e.g. module system flags
        // for modern Forge / NeoForge; Fabric typically returns empty).
        if ( !pack.isVanillaVersion() && GameModeManager.isClient() ) {
            String loaderJvmArgs = pack.getModLoader().getJvmArguments();
            if ( !loaderJvmArgs.isEmpty() ) {
                argv.addAll( ProcessUtilities.splitCommandLine( loaderJvmArgs ) );
            }
        }
        else if ( !pack.isVanillaVersion() && GameModeManager.isServer() ) {
            // A dedicated server has nobody at its console (e.g. Cleanroom's prompt about missing
            // companion mods would otherwise stall it until the watchdog kills it, in a loop).
            List< String > serverJvmArgs = serverJvmArgsToAdd(
                    ProcessUtilities.splitCommandLine( pack.getModLoader().getServerJvmArguments() ), argv );
            if ( !serverJvmArgs.isEmpty() ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackLauncher.serverJvmArgsAdded",
                                                               String.join( " ", serverJvmArgs ) ) );
                argv.addAll( serverJvmArgs );
            }
        }

        if ( manifestJvmArgs.isEmpty() ) {
            // Legacy versions don't specify JVM args in the manifest; add
            // essential ones manually. No need to OS-quote the paths now —
            // each is its own argv element and ProcessBuilder handles the
            // platform's quoting natively.
            argv.add( "-Djava.library.path=" + nativesFolder );
            argv.add( "-cp" );
            argv.add( cp );
        }

        // Add main class
        argv.add( minecraftMainClass );

        // Add game arguments — same per-element tokenisation as the JVM args.
        if ( minecraftArgs != null && !minecraftArgs.isEmpty() ) {
            argv.addAll( ProcessUtilities.splitCommandLine( minecraftArgs ) );
        }

        // Replace placeholders per-element. With argv-as-List there's no need
        // for OS-specific quoting around paths — each element crosses to the
        // child as one literal arg.
        String sharedAssetsRoot = GameAssetManifest.getSharedAssetsRoot();
        String authPlayerName  = auth.playerName();
        String authUuid        = auth.uuid();
        String authAccessToken = auth.accessToken();
        String authSession     = auth.session();
        String versionName = pack.isVanillaVersion() ? pack.getMinecraftVersion() : pack.getLoaderVersion();
        String gameAssetsPath;
        try {
            GameAssetManifest assetManifest = libraryManifest.getAssetManifest();
            if ( assetManifest.isVirtual() ) {
                gameAssetsPath = assetManifest.getVirtualAssetsPath();
            }
            else if ( assetManifest.mapsToResources() ) {
                gameAssetsPath = assetManifest.getResourcesPath();
            }
            else {
                gameAssetsPath = sharedAssetsRoot;
            }
        }
        catch ( ModpackException e ) {
            gameAssetsPath = sharedAssetsRoot;
        }

        java.util.Map< String, String > placeholders = new java.util.HashMap<>();
        placeholders.put( "${natives_directory}", nativesFolder );
        placeholders.put( "${classpath}", cp );
        placeholders.put( "${launcher_name}", "MicaMinecraftLauncher" );
        placeholders.put( "${launcher_version}", "2025.1" );
        placeholders.put( "${version_type}", "release" );
        placeholders.put( "${classpath_separator}", File.pathSeparator );
        placeholders.put( "${library_directory}", pack.getPackRootFolder() + File.separator +
                ModPackConstants.MODPACK_FORGE_LIBS_LOCAL_FOLDER );
        if ( GameModeManager.isClient() ) {
            placeholders.put( "${auth_player_name}", authPlayerName );
            placeholders.put( "${version_name}", versionName != null ? versionName : "" );
            placeholders.put( "${game_directory}", pack.getPackRootFolder() );
            placeholders.put( "${assets_root}", sharedAssetsRoot );
            placeholders.put( "${assets_index_name}", libraryManifest.getAssetIndexVersion() );
            placeholders.put( "${auth_uuid}", authUuid );
            placeholders.put( "${auth_access_token}", authAccessToken );
            placeholders.put( "${user_type}", "mojang" );
            placeholders.put( "${clientid}", "" );
            placeholders.put( "${auth_xuid}", "" );
            placeholders.put( "${user_properties}", "{}" );
            // Legacy minecraftArguments (pre-1.6) placeholders. ${auth_session}
            // carries the session token in Mojang's old "token:<accessToken>:<uuid>"
            // form; ${game_assets} is the legacy flat-assets directory.
            placeholders.put( "${auth_session}", authSession );
            placeholders.put( "${game_assets}", gameAssetsPath );
        }
        substitutePlaceholders( argv, placeholders );

        // Quick-join server target. If the user clicked Connect on a server
        // favorite, the LauncherCore.play overload set a transient field on
        // the pack — consume it here and append --server / --port to argv so
        // Minecraft auto-joins on launch. Consumed (cleared) on read so a
        // later "Play" click without a server selection lands at the main
        // menu as expected. --port is only added when non-default; Minecraft
        // assumes 25565 otherwise, and emitting --port=25565 explicitly is
        // harmless but noisy in the redacted launch-command log.
        ServerFavorite quickJoin = pack.consumeQuickJoinServer();
        if ( quickJoin != null && GameModeManager.isClient() ) {
            argv.add( "--server" );
            argv.add( quickJoin.host() );
            if ( quickJoin.port() != ServerFavorite.DEFAULT_PORT ) {
                argv.add( "--port" );
                argv.add( Integer.toString( quickJoin.port() ) );
            }
        }

        // Add title + icon as separate argv elements. With List<String> argv
        // the pack name is passed as a single literal arg; no `"`-injection
        // path is reachable any more (the old StringBuilder path needed the
        // sanitizeForCommandLine guard against an attacker-controlled
        // packName breaking out of a quoted segment — see commit 32f58ca).
        // Keep the sanitiser call as defense in depth (strips control
        // characters that would render badly in the window title) but it's
        // no longer load-bearing.
        if ( GameModeManager.isClient() ) {
            String safeTitle = sanitizeForCommandLine( pack.getPackName() );
            argv.add( "--title" );
            argv.add( safeTitle );
            argv.add( "--icon" );
            argv.add( pack.getPackLogoFilepath() );

            // Set dock name and icon for macOS
            if ( org.apache.commons.lang3.SystemUtils.IS_OS_MAC ) {
                argv.add( "-Xdock:icon=" + pack.getPackLogoFilepath() );
                argv.add( "-Xdock:name=" + safeTitle );
                argv.add( "-Dapple.laf.useScreenMenuBar=true" );
                argv.add( "-Djdk.lang.Process.launchMechanism=vfork" );
            }
        }

        // Java executable goes at argv[0].
        argv.add( 0, RuntimeManager.getJavaPath( runtimeComponent ) );

        // Signal completion to trigger the progress window hide
        if ( progressProvider != null ) {
            progressProvider.signalComplete( LocalizationManager.get( "gameModPackLauncher.progress.startingMinecraft" ) );
        }

        // Start game (always non-blocking -- LauncherCore.play() handles the process lifecycle).
        // Pick the child's stdout/stderr wiring based on what's going to consume it:
        //
        //   * Server mode: INHERIT. The launcher's own stdout/stderr fds are handed directly
        //     to the child JVM (Java's ProcessBuilder.Redirect.INHERIT = dup2), so the
        //     Minecraft server log lands on the operator's SSH terminal with zero userspace
        //     copying, zero Java reader threads, and kernel-managed line ordering. We don't
        //     have a GUI console to feed and the launcher itself has nothing to do with the
        //     log stream beyond surfacing it.
        //
        //   * Client: PIPE. The game's session (GameLog) drains getInputStream() /
        //     getErrorStream() for the whole life of the game. It must: an unread pipe
        //     fills within a few hundred ms of Forge logging and the game then stalls on its
        //     next println ("JVM in Task Manager, no Minecraft window").
        ProcessUtilities.ChildIoMode ioMode;
        if ( GameModeManager.isServer() ) {
            ioMode = ProcessUtilities.ChildIoMode.INHERIT;
        }
        else if ( com.micatechnologies.minecraft.launcher.tui.TuiMode.isEnabled() ) {
            // TUI mode: PIPE so the terminal UI's reader threads can drain the streams into its
            // per-pack log view. (INHERIT would dump the game log onto the Lanterna screen; DISCARD
            // would lose it.)
            ioMode = ProcessUtilities.ChildIoMode.PIPE;
        }
        else {
            // GUI: always PIPE. The game's session captures the output (GameLog) for the
            // Running Games window and the session log file, whether or not that window is
            // showing; "show console on launch" only decides whether it opens.
            ioMode = ProcessUtilities.ChildIoMode.PIPE;
        }
        try {
            // Redact --accessToken / --clientToken / legacy "token:<token>:<uuid>" before
            // logging — the launcher command line carries the live MS access token, and
            // this log line gets teed into the persistent launcher.log + the game console
            // window. Without redaction, a forum-pasted log = account takeover.
            Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.launchingGame",
                                     com.micatechnologies.minecraft.launcher.utilities.SensitiveDataRedactor
                                                .redact( String.join( " ", argv ) ) ) );
            lastLaunchedProcess = ProcessUtilities.launchCommand( argv, pack.getPackRootFolder(), ioMode );
            // While this game runs, nothing may update or delete the runtime it runs on.
            RuntimeManager.markInUse( runtimeComponent, lastLaunchedProcess );
            return lastLaunchedProcess;
        }
        catch ( IOException e ) {
            throw new ModpackException( LocalizationManager.format( "launch.error.startFailed", extractMessage( e ) ), e );
        }
    }

    /**
     * The main class and game arguments of a launch.
     *
     * @param mainClass the class the JVM starts
     * @param gameArgs  the game arguments, space-separated (placeholders not yet substituted)
     *
     * @since 2026.11
     */
    record MainClassAndGameArgs( String mainClass, String gameArgs ) {}

    /**
     * Picks a launch's main class and game arguments. Pure, so the per-loader and per-side
     * choices are tested without a pack.
     *
     * <ul>
     *   <li>Vanilla: the manifest's main class (else {@code net.minecraft.client.main.Main}) and,
     *       on a client, the manifest's game arguments.</li>
     *   <li>Modded client: the loader's main class; the vanilla arguments followed by the
     *       loader's, unless the loader's are a whole template of their own (they carry
     *       {@code ${auth_player_name}}), which then stand alone.</li>
     *   <li>Modded server: the loader's server main class (else its client one) and the loader's
     *       {@linkplain GameModLoader#getServerArguments() server arguments} (Cleanroom's
     *       {@code --tweakClass} per server tweaker; none for the other loaders).</li>
     * </ul>
     *
     * @param client           whether this is a client launch
     * @param vanillaMainClass the vanilla manifest's main class, or {@code null}
     * @param vanillaGameArgs  the manifest's game arguments (empty on a server)
     * @param loader           the pack's loader, or {@code null} for a vanilla pack
     *
     * @return the main class and game arguments
     *
     * @throws ModpackException if the loader cannot report its arguments
     *
     * @since 2026.11
     */
    static MainClassAndGameArgs mainClassAndGameArgs( boolean client, String vanillaMainClass,
                                                      String vanillaGameArgs, GameModLoader loader )
            throws ModpackException
    {
        String vanillaArgs = vanillaGameArgs == null ? "" : vanillaGameArgs;
        if ( loader == null ) {
            String main = vanillaMainClass != null ? vanillaMainClass : "net.minecraft.client.main.Main";
            return new MainClassAndGameArgs( main, client ? vanillaArgs : "" );
        }
        if ( !client ) {
            // Server-mode main class: prefer the loader's getServerMainClass() (legacy Forge
            // ships ServerLaunchWrapper, Fabric ships FabricServerLauncher, Cleanroom its
            // serverMainClass); fall back to the client main when the loader doesn't have a
            // distinct server entry (modern Forge / NeoForge use the same BootstrapLauncher
            // class differentiated by --launchTarget args).
            String serverMain = loader.getServerMainClass();
            String serverArgs = loader.getServerArguments();
            return new MainClassAndGameArgs( serverMain != null ? serverMain : loader.getMinecraftMainClass(),
                                             serverArgs == null ? "" : serverArgs );
        }
        // Build game arguments: combine vanilla game args with the loader's extra game args.
        String loaderGameArgs = loader.getMinecraftArguments();
        String args;
        if ( !loaderGameArgs.isEmpty() && !vanillaArgs.isEmpty()
                && !loaderGameArgs.contains( "${auth_player_name}" ) ) {
            args = vanillaArgs + " " + loaderGameArgs;
        }
        else if ( !loaderGameArgs.isEmpty() ) {
            args = loaderGameArgs;
        }
        else {
            args = vanillaArgs;
        }
        return new MainClassAndGameArgs( loader.getMinecraftMainClass(), args );
    }

    /**
     * Strips characters that would break the naive {@code "}-toggle parser in
     * {@link ProcessUtilities#splitCommandLine} when an attacker-controlled string
     * (today: the modpack name) is spliced into a double-quoted segment of the
     * launch command. Removes ASCII control characters, embedded double quotes,
     * and backslashes (which have no escape semantics in our splitter and would
     * survive into argv literally), and truncates to 200 chars so a manifest
     * cannot inflate the command line beyond reason.
     *
     * <p>The realistic injection vector before this gate was a manifest with
     * {@code "packName": "MyPack\" --gameDir C:/Users/Public --"} closing the
     * {@code --title "..."} quote and injecting client args.
     */
    private static String sanitizeForCommandLine( String value )
    {
        if ( value == null || value.isEmpty() ) {
            return "";
        }
        int cap = Math.min( value.length(), 200 );
        StringBuilder out = new StringBuilder( cap );
        for ( int i = 0; i < cap; i++ ) {
            char c = value.charAt( i );
            if ( c == '"' || c == '\\' || c < 0x20 || c == 0x7F ) {
                continue;
            }
            out.append( c );
        }
        return out.toString();
    }

    /**
     * Applies the correct Mojang security-patched log4j configuration based on the Minecraft version.
     * <ul>
     *   <li>MC 1.7 - 1.11.2: Uses {@code log4j2_17-111.xml} with RegexFilter</li>
     *   <li>MC 1.12 - 1.16.5: Uses {@code log4j2_112-116.xml} with {@code %msg{nolookups}}</li>
     *   <li>MC 1.17+: Uses {@code -Dlog4j2.formatMsgNoLookups=true} JVM flag (built-in support)</li>
     * </ul>
     *
     * @param argv      the JVM argument list to append the log4j flags to
     * @param mcVersion the Minecraft version string
     *
     * @since 3.0
     */
    private void applyLog4jSecurityConfig( List< String > argv, String mcVersion )
    {
        // Parse the major and minor version numbers from the MC version string (e.g. "1.12.2" -> major=1, minor=12)
        int minor = 0;
        try {
            String[] parts = mcVersion.split( "\\." );
            if ( parts.length >= 2 ) {
                minor = Integer.parseInt( parts[ 1 ] );
            }
        }
        catch ( NumberFormatException e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackLauncher.log4jVersionParseFailed", mcVersion ) );
        }

        // Always add the safety flag as a baseline (no-op if the config file is also applied)
        argv.add( "-Dlog4j2.formatMsgNoLookups=true" );

        if ( minor >= 17 ) {
            // MC 1.17+: The JVM flag above is sufficient, no config file needed
            Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.log4jBuiltin", mcVersion ) );
        }
        else if ( minor >= 12 ) {
            // MC 1.12 - 1.16.5: Download and apply the security-patched config
            applyLog4jConfigFile( argv, LOG4J_CONFIG_112_116_URL, LOG4J_CONFIG_112_116_SHA1,
                                  LOG4J_CONFIG_112_116_NAME );
        }
        else if ( minor >= 7 ) {
            // MC 1.7 - 1.11.2: Download and apply the older security-patched config
            applyLog4jConfigFile( argv, LOG4J_CONFIG_17_111_URL, LOG4J_CONFIG_17_111_SHA1,
                                  LOG4J_CONFIG_17_111_NAME );
        }
        // MC < 1.7: Not affected by Log4Shell
    }

    /**
     * Downloads a log4j config file and adds the JVM argument to use it.
     *
     * <p>Storage layout: a single shared cache file under the launcher's metadata
     * folder, keyed by the config's expected SHA-1. Previously each modpack stored
     * its own copy under {@code <packRoot>/bin/<fileName>}, so a user with N packs
     * pinned to the same Minecraft major-version branch (e.g. five 1.16 packs)
     * downloaded the identical 2 KB config N times. Sharing the file across packs
     * means the second pack onwards is a hash-verify-only fast path with no
     * network at all.</p>
     *
     * @param argv     the JVM argument list to append the config flag to
     * @param url      the download URL for the config file
     * @param sha1     the expected SHA-1 hash
     * @param fileName the human-readable file name (used in debug log only — the
     *                 cached path uses the SHA-1 so different versions of the
     *                 same file don't collide)
     *
     * @since 3.0
     */
    private void applyLog4jConfigFile( List< String > argv, String url, String sha1, String fileName )
    {
        String cacheDir = com.micatechnologies.minecraft.launcher.files.LocalPathManager
                .getLauncherMetadataFolderPath() + File.separator + "log4j-configs";
        String logConfigPath = cacheDir + File.separator + sha1 + ".xml";
        try {
            //noinspection ResultOfMethodCallIgnored
            new File( cacheDir ).mkdirs();
            ManagedGameFile logConfigFile = new ManagedGameFile( url, logConfigPath, sha1,
                                                                 ManagedGameFile.ManagedGameFileHashType.SHA1 );
            logConfigFile.updateLocalFile();
            argv.add( "-Dlog4j.configurationFile=" + logConfigPath );
            Logger.logDebug( LocalizationManager.format( "log.gameModPackLauncher.appliedLog4jConfig", fileName ) );
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPackLauncher.log4jConfigDownloadFailed", fileName ) );
        }
    }

    /**
     * Replaces every {@code ${...}} placeholder in {@code argv} in place.
     *
     * <p>Extracted from the launch-command assembly so it can be tested without building a
     * real pack, an auth session, and a full classpath. Behaviour is unchanged apart from a
     * defensive null-entry skip.</p>
     *
     * <p><b>Substitution is single-pass but order-dependent.</b> Each argument is rewritten
     * by applying every map entry in turn, so if one placeholder's <em>value</em> happens to
     * contain another placeholder's <em>key</em>, that second placeholder is expanded too --
     * and whether it is depends on {@code HashMap} iteration order, which is arbitrary. The
     * substituted values are not all launcher-controlled: several derive from the pack
     * manifest, which is server-supplied JSON. See {@code GameModPackLauncherPlaceholderTest}
     * for the demonstrating case.</p>
     *
     * @param argv         the argument vector to rewrite in place
     * @param placeholders placeholder key to replacement value
     *
     * @since 2026.9
     */
    static void substitutePlaceholders( java.util.List< String > argv,
                                        java.util.Map< String, String > placeholders )
    {
        if ( argv == null || placeholders == null || placeholders.isEmpty() ) {
            return;
        }
        for ( int i = 0; i < argv.size(); i++ ) {
            String arg = argv.get( i );
            // micro-opt: skip args with no placeholder
            if ( arg == null || arg.indexOf( '$' ) < 0 ) {
                continue;
            }
            argv.set( i, substituteOnce( arg, placeholders ) );
        }
    }

    /**
     * Replaces each {@code ${name}} in one argument in a single left-to-right pass. Text that a
     * substitution inserts is never scanned again, so a value that itself contains a placeholder
     * (a loader version id, say) stays literal and cannot pull in another value such as a token.
     * Unknown placeholders are left as they are.
     *
     * @param arg          the argument
     * @param placeholders placeholder (including {@code ${}} and {@code }}) to value
     *
     * @return the argument with known placeholders replaced
     */
    static String substituteOnce( String arg, java.util.Map< String, String > placeholders )
    {
        StringBuilder out = new StringBuilder( arg.length() + 32 );
        int pos = 0;
        while ( pos < arg.length() ) {
            int start = arg.indexOf( "${", pos );
            if ( start < 0 ) {
                break;
            }
            int end = arg.indexOf( '}', start + 2 );
            if ( end < 0 ) {
                break;
            }
            String key = arg.substring( start, end + 1 );
            String value = placeholders.get( key );
            out.append( arg, pos, start );
            if ( value != null ) {
                out.append( value );
                pos = end + 1;
            }
            else {
                // Not a known placeholder: keep "${" and look for the next one after it.
                out.append( "${" );
                pos = start + 2;
            }
        }
        out.append( arg, pos, arg.length() );
        return out.toString();
    }
}
