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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import com.micatechnologies.minecraft.launcher.consts.GUIConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.utilities.StringOrArray;
import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackScanDetectionException;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.game.modpack.manifests.GameLibraryManifest;
import com.micatechnologies.minecraft.launcher.game.modpack.manifests.GameVersionManifest;
import com.micatechnologies.minecraft.launcher.security.SupplementalScanner;
import me.cortex.jarscanner.Constants;
import me.cortex.jarscanner.Main;
import me.cortex.jarscanner.Results;

import java.util.List;

/**
 * Class representation of a Forge mod pack with functionality to update mods, game libraries and start the game.
 *
 * @version 1.3
 */
public class GameModPack extends GameModPackMetadata
{
    /** Progress sink for verify / download / launch operations on this pack;
     *  {@code null} until {@link #setProgressProvider} installs one. */
    private transient GameModPackProgressProvider progressProvider  = null;
    /** Lazily-constructed environment handler (directories + image cache);
     *  see {@link #getEnvironment()}. */
    private transient GameModPackEnvironment      environment       = null;
    /** Lazily-constructed launcher (classpath build + game spawn), rebound
     *  whenever {@link #setProgressProvider} changes the progress sink; see
     *  {@link #getLauncher()}. */
    private transient GameModPackLauncher         launcher          = null;

    /**
     * Optional quick-join server target for the next {@link #startGame()}
     * call. When non-null, the launcher appends {@code --server <host>}
     * (plus {@code --port <port>} when not the default 25565) to the
     * Minecraft game argv, so the user lands directly on that server's
     * loading screen instead of the main menu. Cleared by the launcher
     * after consumption — set it again per launch.
     *
     * @since 2026.5
     */
    private transient ServerFavorite quickJoinServer = null;

    /**
     * Sets the explicit quick-join server target for the next
     * {@link #startGame()} call. Pass the server the user clicked "Connect"
     * on; the value is consumed (read-and-cleared) by
     * {@link #consumeQuickJoinServer()} during launch, so it must be set again
     * for each launch that should auto-join. Passing {@code null} clears any
     * previously-set explicit target, falling back to the pack's
     * manifest-declared default server.
     *
     * @param quickJoinServer the server to auto-join on next launch, or
     *                         {@code null} to clear the explicit target
     *
     * @since 2026.5
     */
    public void setQuickJoinServer( ServerFavorite quickJoinServer )
    {
        this.quickJoinServer = quickJoinServer;
    }

    /**
     * Returns and clears the explicit quick-join server set by a "Connect"
     * action; when no explicit target is set, falls back to the pack's
     * manifest-declared default server (when present and not disabled by
     * the user via the per-pack toggle stored in
     * {@link ServerFavoritesStore}). This is the single place that
     * resolves "what server, if any, should the next launch auto-join?" —
     * both the Play button and the Connect button funnel through here.
     *
     * @return the server the next launch should auto-join, or {@code null}
     *         when no explicit target is set and no (enabled) default server
     *         is declared
     *
     * @since 2026.5
     */
    public ServerFavorite consumeQuickJoinServer()
    {
        ServerFavorite v = this.quickJoinServer;
        this.quickJoinServer = null;
        if ( v != null ) return v;
        ServerFavorite dflt = getDefaultServer();
        if ( dflt == null ) return null;
        if ( ServerFavoritesStore.isDefaultServerDisabled( this ) ) return null;
        return dflt;
    }

    /**
     * Returns the lazily-initialized environment handler for this modpack,
     * constructing it on first access.
     *
     * @return the per-pack {@link GameModPackEnvironment}; never {@code null}
     */
    private synchronized GameModPackEnvironment getEnvironment()
    {
        if ( environment == null ) {
            environment = new GameModPackEnvironment( this );
        }
        return environment;
    }

    /**
     * Returns the lazily-initialized launcher for this modpack, constructing
     * it (bound to the current {@link #progressProvider}) on first access.
     *
     * @return the per-pack {@link GameModPackLauncher}; never {@code null}
     */
    private GameModPackLauncher getLauncher()
    {
        if ( launcher == null ) {
            launcher = new GameModPackLauncher( this, progressProvider );
        }
        return launcher;
    }

    /**
     * Cached modloader instance for this pack. Constructing a
     * {@link GameModLoader} eagerly verifies the on-disk installer / profile
     * artifact (and re-downloads on hash mismatch), so we cache the instance to
     * avoid paying that verification cost — and emitting "FILE FAILED
     * VERIFICATION" console spam — on every UI card render that asks for the
     * pack's MC or loader version. The cache is {@code transient} so a re-fetch
     * of the modpack list still produces a fresh verification on the new
     * instance.
     *
     * @since 3.3
     */
    private transient GameModLoader cachedModLoader;

    /**
     * Cached Minecraft library manifest for this pack's MC version. Building a
     * {@link GameLibraryManifest} downloads + GSON-parses the version's
     * client.json (2-4 MB), and the launch path asks for it more than once (the
     * MC-libs stage and again in the main {@code launch()}), so without this the
     * big manifest was read + parsed twice per launch. Memoized so the parse
     * happens once per pack instance. {@code transient}, so a re-fetch of the
     * modpack list re-parses against the fresh instance.
     *
     * @since 2026.6
     */
    private transient GameLibraryManifest cachedLibraryManifest;

    /**
     * The modloader type identifier for this pack — one of
     * {@link com.micatechnologies.minecraft.launcher.consts.ModPackConstants#MOD_LOADER_FORGE},
     * {@code MOD_LOADER_NEOFORGE}, or {@code MOD_LOADER_FABRIC}. Vanilla
     * packs return {@code null}. Absent / blank in the manifest defaults
     * to Forge for back-compat with every modpack created before the
     * multi-loader work.
     *
     * @return the lower-cased loader type identifier (one of
     *         {@code forge} / {@code neoforge} / {@code fabric}), or
     *         {@code null} for vanilla packs
     */
    public String getModLoaderType() {
        if ( vanillaVersion ) return null;
        if ( packModLoader == null || packModLoader.isBlank() ) {
            return com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_DEFAULT;
        }
        return packModLoader.trim().toLowerCase( java.util.Locale.ROOT );
    }

    /** Loader installer / profile URL — generalised replacement for
     *  {@code packForgeURL}. Falls back to {@code packForgeURL} when
     *  the new field isn't present in the manifest.
     *
     *  @return the loader meta-artifact URL, or the legacy
     *          {@code packForgeURL} fallback */
    String getModLoaderURL() {
        if ( packModLoaderURL != null && !packModLoaderURL.isBlank() ) {
            return packModLoaderURL;
        }
        return packForgeURL;
    }

    /** Loader installer / profile SHA-1 — generalised replacement for
     *  {@code packForgeHash}. Falls back to {@code packForgeHash}. May
     *  be null/empty for loaders that don't hash-verify their meta
     *  artifact.
     *
     *  @return the loader meta-artifact SHA-1, the legacy
     *          {@code packForgeHash} fallback, or {@code null}/empty when
     *          the loader doesn't hash-verify */
    String getModLoaderHash() {
        if ( packModLoaderHash != null && !packModLoaderHash.isBlank() ) {
            return packModLoaderHash;
        }
        return packForgeHash;
    }

    /**
     * Get the polymorphic modloader for this pack. Returns {@code null}
     * for vanilla packs. Cached per pack instance.
     *
     * <p>The concrete class is chosen from {@link #getModLoaderType()};
     * each loader interprets its own {@code packModLoaderURL} /
     * {@code packModLoaderHash} according to its own conventions
     * (installer JAR for Forge / NeoForge, profile-JSON URL for
     * Fabric).</p>
     *
     * @return the cached or freshly-constructed {@link GameModLoader} for
     *         this pack, or {@code null} for vanilla packs
     *
     * @throws ModpackException if the loader type is unknown or
     *                          construction (which validates the
     *                          installer artifact) fails.
     */
    public GameModLoader getModLoader() throws ModpackException {
        if ( vanillaVersion ) return null;
        if ( cachedModLoader == null ) {
            cachedModLoader = createModLoader();
        }
        return cachedModLoader;
    }

    /**
     * Constructs the concrete {@link GameModLoader} implementation for this
     * pack's {@link #getModLoaderType() loader type}, passing it the loader
     * URL and hash. Construction eagerly validates the on-disk meta artifact,
     * so callers should prefer the cached {@link #getModLoader()}.
     *
     * @return a newly-constructed loader matching this pack's loader type
     *
     * @throws ModpackException if the loader type is unrecognized or the
     *                          loader's own construction / artifact
     *                          validation fails
     */
    private GameModLoader createModLoader() throws ModpackException {
        String type = getModLoaderType();
        String url = getModLoaderURL();
        String hash = getModLoaderHash();
        // Loader code runs with the user's rights. Without a hash to check it against, it is
        // taken only from the loaders' own official download hosts.
        if ( !hasLoaderHash( hash ) && url != null && !url.isBlank() && !isOfficialLoaderUrl( url ) ) {
            throw new ModpackException( LocalizationManager.format( "modpack.error.loaderNeedsHash", url ) );
        }
        return switch ( type ) {
            case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FORGE ->
                    new GameModLoaderForge( url, hash, this );
            case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_NEOFORGE ->
                    new GameModLoaderNeoForge( url, hash, this );
            case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FABRIC ->
                    new GameModLoaderFabric( url, hash, this );
            case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM ->
                    new GameModLoaderCleanroom( url, hash, this );
            default -> throw new ModpackException(
                    "Unsupported modloader type \"" + type + "\" for pack "
                            + getPackName() + " — known types: forge, neoforge, fabric, cleanroom." );
        };
    }

    /** Whether a loader hash is given (blank and {@code -1} mean none). */
    static boolean hasLoaderHash( String hash )
    {
        return hash != null && !hash.isBlank() && !hash.trim().equals( "-1" );
    }

    /**
     * Whether a loader URL is on one of the loaders' official download hosts, over https.
     *
     * @param url the loader installer or profile URL
     *
     * @return {@code true} for Forge, NeoForge and Fabric's own hosts and Cleanroom's releases
     *
     * @since 2026.12
     */
    static boolean isOfficialLoaderUrl( String url )
    {
        try {
            java.net.URI uri = new java.net.URI( url );
            if ( !"https".equalsIgnoreCase( uri.getScheme() ) || uri.getHost() == null || uri.getUserInfo() != null
                 || ( uri.getPort() != -1 && uri.getPort() != 443 ) ) {
                return false;
            }
            String host = uri.getHost().toLowerCase( java.util.Locale.ROOT );
            if ( java.util.Set.of( "maven.minecraftforge.net", "maven.neoforged.net", "meta.fabricmc.net",
                                   "maven.fabricmc.net" ).contains( host ) ) {
                return true;
            }
            String path = uri.getPath() == null ? "" : uri.getPath();
            return host.equals( "github.com" ) && path.startsWith( "/CleanroomMC/Cleanroom/releases/download/" );
        }
        catch ( java.net.URISyntaxException e ) {
            return false;
        }
    }

    /**
     * Get the Minecraft version of this modpack.
     *
     * @return modpack Minecraft version
     *
     * @throws ModpackException if unable to get Minecraft version
     */
    @SuppressWarnings( "WeakerAccess" )
    public String getMinecraftVersion() throws ModpackException {
        if ( vanillaVersion && vanillaMinecraftVersion != null ) {
            return vanillaMinecraftVersion;
        }
        // Dispatch through the polymorphic modloader so Fabric / NeoForge
        // packs get their own MC version reads.
        return getModLoader().getMinecraftVersion();
    }

    /** Display name of this pack's modloader — {@code "Forge"},
     *  {@code "NeoForge"}, {@code "Fabric"}, or {@code null} for
     *  vanilla packs. Used by the hero / detail UI chips.
     *
     *  @return the loader's human-readable name, or {@code null} for
     *          vanilla packs
     *
     *  @throws ModpackException if the loader can't be resolved /
     *                          constructed */
    public String getLoaderName() throws ModpackException {
        if ( vanillaVersion ) return null;
        return getModLoader().getName();
    }

    /**
     * Whether this pack needs the post-install step
     * ({@link LaunchProgressTracker.StepId#FORGE_PROCESSORS} row in the
     * launch UI; the "Game patching" stage). True for Forge and
     * NeoForge (modern installers run install processors here; legacy
     * Forge's runForgeProcessors short-circuits but still uses the
     * row). False for Fabric (runtime loader — no patching pipeline)
     * and vanilla, and for Cleanroom (its install profile has no
     * processors). Doesn't construct the loader so this is safe to
     * call before launch / verify starts.
     *
     * @return {@code true} if the launch UI should show the post-install
     *         (game-patching) step for this pack; {@code false} for Fabric,
     *         Cleanroom and vanilla
     */
    public boolean usesPostInstallSteps() {
        if ( vanillaVersion ) return false;
        String type = getModLoaderType();
        return !com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FABRIC.equals( type )
                && !com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM.equals( type );
    }

    /**
     * Whether this pack's loader brings a standalone version profile that replaces the vanilla
     * client.json (Cleanroom): its own libraries and LWJGL, Java runtime, assets and game jar.
     * Nothing keyed on the Minecraft version's vanilla libraries applies to such a pack: not the
     * LWJGL 2 ARM64 patch (nor its JVM flags and mod disabling), not Mojang's log4j config file,
     * not a prefetch of the vanilla client.json. Read from the manifest's loader type, so it does
     * not construct the loader and is safe to call before a launch starts.
     *
     * @return {@code true} for a Cleanroom pack; {@code false} for every other loader and vanilla
     *
     * @since 2026.11
     */
    public boolean usesStandaloneLoaderProfile() {
        return !vanillaVersion
                && com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM
                        .equals( getModLoaderType() );
    }

    /** Loader-agnostic version string — Forge's
     *  {@code "14.23.5.2855"}, Fabric loader's {@code "0.16.10"},
     *  NeoForge's {@code "21.1.95"}. {@code null} for vanilla.
     *
     *  @return the loader version string, or {@code null} for vanilla packs
     *
     *  @throws ModpackException if the loader can't be resolved /
     *                          constructed */
    public String getLoaderVersion() throws ModpackException {
        if ( vanillaVersion ) return null;
        return getModLoader().getLoaderVersion();
    }

    /**
     * Get the Minecraft library manifest for this modpack.
     *
     * @return Minecraft library manifest
     *
     * @throws ModpackException if unable to get manifest
     */
    public GameLibraryManifest getMinecraftLibraryManifest() throws ModpackException {
        // Memoize: both the MC-libs launch stage and the main launch() ask for
        // this, as do repeated UI card renders. The instance parses the version's
        // 2-4 MB client.json once; sharing it avoids a redundant re-parse.
        if ( cachedLibraryManifest == null ) {
            // A standalone loader profile (Cleanroom) replaces the vanilla client.json: its own
            // libraries (no vanilla LWJGL 2), Java runtime, asset index and game jar. Mojang's
            // version manifest is not consulted for such a pack.
            com.google.gson.JsonObject standalone = vanillaVersion ? null
                                                    : getModLoader().getStandaloneVersionManifest();
            cachedLibraryManifest = standalone != null
                                    ? GameLibraryManifest.standalone( standalone, this )
                                    : GameVersionManifest.getMinecraftLibraryManifest( getMinecraftVersion(), this );
        }
        return cachedLibraryManifest;
    }

    /**
     * Verify all local modpack files and downloads files if necessary, then compiles the classpath String for running
     * this modpack. Delegates to {@link GameModPackLauncher#buildClasspath()}.
     *
     * @return modpack classpath String
     *
     * @throws ModpackException if unable to update modpack or build classpath
     * @since 1.0
     */
    public String buildModpackClasspath() throws ModpackException {
        return getLauncher().buildClasspath();
    }

    /**
     * Scans the modpack root folder for any infections identified by the {@link me.cortex.jarscanner.Detector} class.
     *
     * @throws ModpackException     if any infections are found
     * @throws IOException          if any I/O errors occur while scanning
     * @throws InterruptedException if the current thread is interrupted while scanning
     */
    public boolean scanModPackRootFolder() throws ModpackException, IOException, InterruptedException {
        int halfCoreCount = Runtime.getRuntime().availableProcessors() / 2;
        int scanCoreCount = Math.max( 1, halfCoreCount );
        boolean emitWalkErrors = true;
        Function< String, String > logOutput = ( out ) -> {
            if ( progressProvider != null ) {
                String processedOut = out.replace( Constants.ANSI_RED, "" )
                                         .replace( Constants.ANSI_GREEN, "" )
                                         .replace( Constants.ANSI_WHITE, "" )
                                         .replace( Constants.ANSI_RESET, "" );
                progressProvider.setCurrText( processedOut );
            }
            return out;
        };

        // The manifest's scan-exclusion list is attacker-controllable, so it
        // passes through ScanExclusionPolicy before EITHER scan pass honors
        // it — otherwise a malicious pack could exclude mods/ (or the pack
        // root) and disarm the malware scan entirely. Rejected entries are
        // logged by the policy.
        List< String > safeScanExclusions =
                com.micatechnologies.minecraft.launcher.security.ScanExclusionPolicy.filterForScan(
                        Path.of( getPackRootFolder() ), getPackScanExclusions() );

        Results scanResults = Main.run( scanCoreCount, Path.of( getPackRootFolder() ), emitWalkErrors,
                                        safeScanExclusions, logOutput, null );

        // Supplemental, non-Fractureiser-specific heuristics. The Nekodetector
        // checks above are narrowly targeted at one malware family; this layer
        // adds high-signal checks for embedded executables, Discord-webhook
        // exfil endpoints, paste-host stage-2 fetchers, and a couple of
        // adjacent IoCs. HIGH-severity findings are treated as Stage 1 hits;
        // MEDIUM findings are logged but don't block launch (false-positive
        // floor is too uncertain to fail-closed on them).
        List< SupplementalScanner.Finding > supplemental = new ArrayList<>();
        try {
            supplemental.addAll( SupplementalScanner.scanFolder( Path.of( getPackRootFolder() ),
                                                                  safeScanExclusions, scanCoreCount ) );
        }
        catch ( IOException e ) {
            // I/O failure during the supplemental walk shouldn't abort the
            // launch on its own — the upstream Nekodetector already completed.
            Logger.logWarningSilent( LocalizationManager.format( "log.gameModPack.supplementalScanIoError",
                                             e.getClass().getSimpleName() ) );
        }

        // Apply per-finding acknowledgements declared in the manifest. Each
        // ack carries (fileSha256, kind, locator); findings whose structured
        // signature matches are dropped from the blocking list and logged so
        // the user can see the maintainer's stated rationale. The scan still
        // RAN against the file — this only silences specific known-OK
        // patterns, so a JAR update that changes the SHA-256 invalidates the
        // ack (the new content gets reviewed fresh) and a different kind /
        // locator firing on the same JAR still flags.
        //
        // Acknowledgements only apply to supplemental (heuristic) findings.
        // Nekodetector stage 1 / stage 2 hits are signature-based malware
        // detection and stay unsilenceable — if a real Fractureiser FP ever
        // occurred, the right escape hatch is per-pack ScanFrequency.DISABLED.
        //
        // An acknowledgement is the pack author's word, so it silences a finding only for a
        // pack from a trusted host, or after the user approved that exact finding for this pack.
        List< ScanAcknowledgement > acks = getPackScanAcknowledgements();
        String packUrl = getManifestUrl();
        boolean trustedPack = packUrl != null
                && com.micatechnologies.minecraft.launcher.utilities.LauncherUriHandler.classifyInstallUrl( packUrl )
                   == com.micatechnologies.minecraft.launcher.utilities.LauncherUriHandler.InstallUrlVerdict.ACCEPT_TRUSTED;
        ScanAckDecision decision = ScanAckDecision.decide(
                supplemental, acks, trustedPack,
                key -> com.micatechnologies.minecraft.launcher.config.ConfigManager.isScanAckApproved( packUrl, key ) );
        List< SupplementalScanner.Finding > remainingSupp = new ArrayList<>( decision.remaining() );
        List< ScanAckDecision.Matched > silenced = new ArrayList<>( decision.silenced() );
        if ( !decision.pending().isEmpty() ) {
            if ( askToApproveAcknowledgements( decision.pending() ) ) {
                List< String > keys = new ArrayList<>();
                for ( ScanAckDecision.Matched m : decision.pending() ) {
                    keys.add( ScanAckDecision.approvalKey( m.finding() ) );
                }
                com.micatechnologies.minecraft.launcher.config.ConfigManager.addScanAckApprovals( packUrl, keys );
                silenced.addAll( decision.pending() );
            }
            else {
                for ( ScanAckDecision.Matched m : decision.pending() ) {
                    remainingSupp.add( m.finding() );
                }
            }
        }
        for ( ScanAckDecision.Matched m : silenced ) {
            String reason = m.ack().reason;
            String reasonSuffix = ( reason == null || reason.isBlank() )
                    ? ""
                    : LocalizationManager.format( "log.gameModPack.ackReasonSuffix", reason );
            String line = LocalizationManager.format( "log.gameModPack.acknowledgedFinding", m.finding(), reasonSuffix );
            logOutput.apply( line );
            Logger.logStd( line );
        }

        // Per-finding logging + (where applicable) acknowledgement hint for
        // everything that remains after acks. Done in a single pass so each
        // un-silenced finding shows up next to a paste-ready snippet.
        List< String > stage1 = scanResults.getStage1Detections();
        List< String > stage2 = scanResults.getStage2Detections();
        if ( stage1 != null ) {
            for ( String f : stage1 ) {
                Logger.logWarning( LocalizationManager.format( "log.gameModPack.scanFlagged", f ) );
                Logger.logStd( nekoCannotAckHint() );
            }
        }
        if ( stage2 != null ) {
            for ( String f : stage2 ) {
                Logger.logWarning( LocalizationManager.format( "log.gameModPack.scanFlagged", f ) );
                Logger.logStd( nekoCannotAckHint() );
            }
        }
        for ( SupplementalScanner.Finding f : remainingSupp ) {
            if ( f.severity() == SupplementalScanner.Severity.HIGH ) {
                logOutput.apply( LocalizationManager.format( "log.gameModPack.supplementalInfection", f ) );
            }
            else {
                logOutput.apply( LocalizationManager.format( "log.gameModPack.supplementalWarning", f ) );
            }
            Logger.logWarning( LocalizationManager.format( "log.gameModPack.supplementalScanFlagged", f ) );
            emitAcknowledgementHint( f );
        }

        // Block launch if anything's still un-acknowledged. Stage 1 and the
        // supplemental HIGHs share the same blocking severity — merge them
        // into one list for the exception so the popup renders them together.
        // Supplemental MEDIUMs never block.
        List< String > blockingHigh = new ArrayList<>();
        if ( stage1 != null ) blockingHigh.addAll( stage1 );
        for ( SupplementalScanner.Finding f : remainingSupp ) {
            if ( f.severity() == SupplementalScanner.Severity.HIGH ) {
                blockingHigh.add( f.toString() );
            }
        }
        boolean anyBlocking = !blockingHigh.isEmpty()
                || ( stage2 != null && !stage2.isEmpty() );
        if ( anyBlocking ) {
            int total = blockingHigh.size() + ( stage2 == null ? 0 : stage2.size() );
            logOutput.apply( total == 1
                                     ? LocalizationManager.format( "log.gameModPack.scanBlockedLaunchOne", total )
                                     : LocalizationManager.format( "log.gameModPack.scanBlockedLaunchMany", total ) );
            throw new ModpackScanDetectionException(
                    new Results( blockingHigh, stage2 ),
                    getPackName(), getPackRootFolder() );
        }

        // Anything the scanner could not read was not scanned. That does not block the launch,
        // but the scan is incomplete: the caller does not record it, so the next launch scans again.
        List< String > unreadable = scanResults.getUnreadable();
        if ( !unreadable.isEmpty() ) {
            for ( String u : unreadable ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.gameModPack.scanUnreadable", u ) );
            }
            Logger.logWarning( LocalizationManager.format( "log.gameModPack.scanIncomplete",
                                                           getPackName(), unreadable.size() ) );
            return false;
        }
        return true;
    }

    /**
     * Asks the user whether the pack author's acknowledgements may silence these findings.
     * Only in client mode; with no one to ask (server mode) the answer is no.
     *
     * @param pending findings the pack acknowledges that the user has not approved yet
     *
     * @return {@code true} when the user allowed them
     */
    private boolean askToApproveAcknowledgements( List< ScanAckDecision.Matched > pending )
    {
        // No window to ask in (server or terminal mode): the answer is no.
        if ( !com.micatechnologies.minecraft.launcher.config.GameModeManager.isClient()
                || com.micatechnologies.minecraft.launcher.tui.TuiMode.isEnabled() ) {
            return false;
        }
        StringBuilder body = new StringBuilder();
        for ( ScanAckDecision.Matched m : pending ) {
            String file = m.finding().file() == null ? "" : String.valueOf( m.finding().file().getFileName() );
            String where = m.finding().locator();
            if ( where != null && !where.isBlank() ) {
                file = file + " \u2192 " + where;
            }
            String reason = m.ack().reason == null ? "" : m.ack().reason;
            body.append( LocalizationManager.format( "scan.ack.prompt.item",
                                                     cleanPackText( file, 200 ),
                                                     String.valueOf( m.finding().kind() ),
                                                     cleanPackText( reason, 300 ) ) )
                .append( "\n" );
        }
        int answer = com.micatechnologies.minecraft.launcher.gui.GUIUtilities.showQuestionMessageMultiline(
                LocalizationManager.get( "scan.ack.prompt.title" ),
                LocalizationManager.format( "scan.ack.prompt.header", cleanPackText( getPackName(), 80 ) ),
                body.toString().trim(),
                LocalizationManager.get( "scan.ack.prompt.allow" ),
                LocalizationManager.get( "scan.ack.prompt.deny" ),
                null );
        return answer == 1;
    }

    /** Pack-supplied text for a dialog: control and bidi characters removed, length capped. */
    static String cleanPackText( String text, int max )
    {
        if ( text == null ) {
            return "";
        }
        StringBuilder sb = new StringBuilder( Math.min( text.length(), max ) );
        text.codePoints().forEach( cp -> {
            boolean control = Character.getType( cp ) == Character.CONTROL || Character.getType( cp ) == Character.FORMAT;
            if ( !control ) {
                sb.appendCodePoint( cp );
            }
            else if ( cp == '\n' || cp == '\t' || cp == '\r' ) {
                sb.append( ' ' );
            }
        } );
        String out = sb.toString().trim();
        return out.length() > max ? out.substring( 0, max ) + "\u2026" : out;
    }

    /**
     * Emit a paste-ready hint to the log so a pack maintainer can silence
     * the given supplemental-scanner finding by appending an entry to the
     * manifest's {@code packScanAcknowledgements} list:
     *
     * <pre>
     * To silence this finding, append to the manifest's packScanAcknowledgements:
     *   {
     *     // Recommended: keyed to the inner element's bytes so the ack
     *     // survives outer-mod repackages. Pick this one unless you have
     *     // a specific reason to want strict outer-JAR pinning.
     *     "innerSha256": "ab12cd34...",
     *     "kind":        "LAUNCHER_CREDENTIAL_FILE_REF",
     *     "locator":     "optifine/Installer.updateLauncherJson",
     *     "reason":      ""
     *
     *     // Alternative: keyed to the outer JAR's bytes — invalidates on
     *     // any mod update, even when the offending inner element is
     *     // unchanged. Useful for defense-in-depth when paired with
     *     // innerSha256 (both must match).
     *     // "fileSha256": "ff00ee11..."
     *   }
     * </pre>
     *
     * <p>The identity fields come straight from the structured Finding so
     * they're stable across launcher versions — renaming the user-facing
     * message wording doesn't shift them, and the (kind, locator) pair is
     * tight enough that a different finding can't accidentally match.</p>
     *
     * @param f the supplemental-scanner finding to emit a silence hint for;
     *          {@code null} and hash-less findings are handled gracefully
     *          (no unmatchable snippet is produced)
     */
    private static void emitAcknowledgementHint( SupplementalScanner.Finding f )
    {
        if ( f == null ) return;
        String fileSha  = f.fileSha256();
        String innerSha = f.innerSha256();
        if ( ( fileSha == null || fileSha.isBlank() )
                && ( innerSha == null || innerSha.isBlank() ) ) {
            // Without any hash we can't produce a stable signature. Tell the user
            // why no hint appears rather than emit an unmatchable snippet.
            Logger.logStd( LocalizationManager.get( "log.gameModPack.noAckSignature" ) );
            return;
        }
        String kindName = f.kind() == null ? "" : f.kind().name();
        String locator = f.locator() == null ? "" : f.locator();
        Logger.logStd( LocalizationManager.get( "log.gameModPack.silenceHintHeader" ) );
        Logger.logStd( "  {" );
        // Lead with innerSha256 — survives outer-mod updates as long as the
        // bundled artifact / class itself doesn't change. Falls back to a
        // commented placeholder line when the inner hash couldn't be computed.
        if ( innerSha != null && !innerSha.isBlank() ) {
            Logger.logStd( "    // " + LocalizationManager.get( "log.gameModPack.silenceHintRecommended" ) );
            Logger.logStd( "    \"innerSha256\": \"" + jsonEscape( innerSha ) + "\"," );
        }
        else {
            Logger.logStd( "    // " + LocalizationManager.get( "log.gameModPack.silenceHintInnerUnavailable" ) );
        }
        if ( fileSha != null && !fileSha.isBlank() ) {
            Logger.logStd( "    // " + LocalizationManager.get( "log.gameModPack.silenceHintAlternative" ) );
            Logger.logStd( "    // \"fileSha256\": \"" + jsonEscape( fileSha ) + "\"," );
        }
        Logger.logStd( "    \"kind\":        \"" + jsonEscape( kindName ) + "\"," );
        Logger.logStd( "    \"locator\":     \"" + jsonEscape( locator ) + "\"," );
        Logger.logStd( "    \"reason\":      \"\"" );
        Logger.logStd( "  }" );
    }

    /** Shared explanation line for Nekodetector findings — they can't be
     *  silenced via {@code packScanAcknowledgements} because they're
     *  signature-based malware detection, not heuristics. Surfaced after
     *  each Nekodetector finding so the maintainer isn't left wondering
     *  why no JSON snippet appears.
     *
     *  @return the localized "Nekodetector findings can't be acknowledged"
     *          explanation line */
    private static String nekoCannotAckHint()
    {
        return LocalizationManager.get( "log.gameModPack.nekoCannotAckHint" );
    }

    /** Minimal JSON string-content escaper for the ack-hint log line.
     *  Handles the two characters that would actually break the literal
     *  ({@code \} and {@code "}); the launcher's finding strings don't
     *  contain control chars worth escaping further.
     *
     *  @param s the raw string to escape; {@code null} yields {@code ""}
     *
     *  @return the input with backslashes and double-quotes escaped for
     *          embedding in a JSON string literal */
    private static String jsonEscape( String s )
    {
        if ( s == null ) return "";
        return s.replace( "\\", "\\\\" ).replace( "\"", "\\\"" );
    }

    /**
     * Builds the full launch command, replaces all placeholders, and starts the game process as
     * the given account. Delegates to {@link GameModPackLauncher#launch(net.hycrafthd.minecraft_authenticator.login.User)}.
     *
     * @param user      the account to launch as (see
     *                  {@link com.micatechnologies.minecraft.launcher.game.auth.MCLauncherAuthManager#userForLaunch});
     *                  ignored in server mode, where it may be {@code null}
     * @param cancelled reports whether this launch has been cancelled, or {@code null} for never
     *
     * @return the spawned game process
     *
     * @throws ModpackException if unable to launch the game
     *
     * @since 1.0
     */
    public Process startGame( net.hycrafthd.minecraft_authenticator.login.User user,
                              java.util.function.BooleanSupplier cancelled ) throws ModpackException
    {
        return getLauncher().launch( user, cancelled );
    }

    /**
     * Runs a force-FULL verify across every mod, library, asset, and runtime
     * file this pack ships, then re-writes the verify-state sidecar so the
     * next launch is fast-path eligible again. Does <em>not</em> spawn the
     * game JVM — purely the integrity sweep half of the pre-launch pipeline.
     *
     * <p>Used by the per-pack "Verify this pack now" button in the modpack
     * detail modal and by the launcher-wide "Verify all game files" action
     * in Settings → Security (which iterates installed packs and calls this
     * on each).</p>
     *
     * @throws ModpackException if any verify-or-repair step fails
     * @since 2026.3
     */
    public void verifyAllFilesNow() throws ModpackException
    {
        getLauncher().verifyAllFilesNow();
    }

    /**
     * Returns the last launched game process, if available and the in-game console is enabled.
     *
     * @return the game Process, or null
     *
     * @since 3.0
     */
    public Process getLastLaunchedProcess() {
        return launcher != null ? launcher.getLastLaunchedProcess() : null;
    }

    /**
     * Finds and returns the content of the most recent Minecraft crash report in this modpack's crash-reports folder.
     *
     * @return the crash report content, or null if no crash report found
     *
     * @since 3.0
     */
    public String getLatestCrashReport() {
        File crashReportsDir = new File( getPackRootFolder(), "crash-reports" );
        if ( !crashReportsDir.exists() || !crashReportsDir.isDirectory() ) {
            return null;
        }

        File[] reports = crashReportsDir.listFiles( ( dir, name ) -> name.endsWith( ".txt" ) );
        if ( reports == null || reports.length == 0 ) {
            return null;
        }

        // Find the most recent crash report (by last modified time)
        File latest = reports[ 0 ];
        for ( File report : reports ) {
            if ( report.lastModified() > latest.lastModified() ) {
                latest = report;
            }
        }

        // Only return if the crash report was created recently (within last 60 seconds)
        if ( System.currentTimeMillis() - latest.lastModified() > 60_000 ) {
            return null;
        }

        try {
            return org.apache.commons.io.FileUtils.readFileToString( latest, "UTF-8" );
        }
        catch ( IOException e ) {
            Logger.logError( LocalizationManager.format( "log.gameModPack.crashReportReadFailed", latest.getName() ) );
            return null;
        }
    }



    /**
     * Returns the on-disk path of this pack's primary logo image, triggering
     * a synchronous cache download if it isn't already cached. Because this
     * can hit the network, call it off the FX thread; use
     * {@link #getPackLogoFilepathRaw()} for a side-effect-free path on the FX
     * thread.
     *
     * @return absolute path to the cached primary logo image file
     */
    public String getPackLogoFilepath()
    {
        return getEnvironment().getPackLogoFilepath();
    }

    /**
     * Background-image counterpart of {@link #getPackLogoFilepath()}.
     *
     * @return absolute path to the cached primary background image file
     */
    public String getPackBackgroundFilepath()
    {
        return getEnvironment().getPackBackgroundFilepath();
    }

    /**
     * Returns the on-disk paths of every cached logo this pack declares (the manifest's
     * {@code packLogoURL} may list multiple distinct showcase images). Triggers a
     * synchronous cache download for any missing images — call off the FX thread. Use
     * {@link #getPackLogoFilepathsRaw()} on the FX thread.
     *
     * @return ordered list of cached logo paths; never {@code null}, possibly empty
     * @since 3.6
     */
    public java.util.List< String > getPackLogoFilepaths()
    {
        return getEnvironment().getPackLogoFilepaths();
    }

    /**
     * Background-image counterpart of {@link #getPackLogoFilepaths()}.
     *
     * @return ordered list of cached background paths; never {@code null}, possibly empty
     * @since 3.6
     */
    public java.util.List< String > getPackBackgroundFilepaths()
    {
        return getEnvironment().getPackBackgroundFilepaths();
    }

    /**
     * Returns the expected on-disk path for the pack logo image WITHOUT
     * triggering the image-download cache step. Use this when running on the
     * FX thread to avoid a synchronous network fetch blocking the rendering
     * loop — caller checks {@link File#exists()} and falls back to a
     * placeholder if the file isn't on disk yet. The async warm-up (which
     * actually fetches missing images) should run on a background thread
     * via {@link #cacheImages}.
     *
     * @since 2026.3
     */
    public String getPackLogoFilepathRaw()
    {
        return getEnvironment().getRawLogoFilePath();
    }

    /**
     * Background-image counterpart of {@link #getPackLogoFilepathRaw}. Same
     * "don't trigger cacheImages from the FX thread" rationale — see that
     * method's docs.
     *
     * @since 2026.3
     */
    public String getPackBackgroundFilepathRaw()
    {
        return getEnvironment().getRawBackgroundFilePath();
    }

    /**
     * Side-effect-free counterpart of {@link #getPackLogoFilepaths()} — returns the paths of
     * every declared logo already cached on disk WITHOUT triggering a network fetch. Safe to
     * call on the FX thread; a not-yet-cached image is simply absent from the list.
     *
     * @return ordered list of cached logo paths; never {@code null}, possibly empty
     * @since 3.6
     */
    public java.util.List< String > getPackLogoFilepathsRaw()
    {
        return getEnvironment().getRawLogoFilePaths();
    }

    /**
     * Side-effect-free counterpart of {@link #getPackBackgroundFilepaths()}.
     *
     * @return ordered list of cached background paths; never {@code null}, possibly empty
     * @since 3.6
     */
    public java.util.List< String > getPackBackgroundFilepathsRaw()
    {
        return getEnvironment().getRawBackgroundFilePaths();
    }

    /**
     * Returns true if this pack ships its own background image (i.e. the manifest specified a
     * {@code packBackgroundURL} other than the bundled default). Vanilla versions and any
     * modded pack whose manifest left the field blank both return false here — both end up
     * with {@link ModPackConstants#MODPACK_DEFAULT_BG_URL} as their backing URL, which the
     * environment dutifully downloads into a local cached file. That cache file isn't useful
     * for hero-card rendering (the bundled-default PNG path doesn't render cleanly through
     * the {@code -fx-background-image} pipeline), so the UI layer asks this method first and
     * switches to a procedural background when it returns false.
     *
     * @return true iff the pack has its own custom background image
     *
     * @since 3.2
     */
    public boolean hasCustomBackground()
    {
        return packBackgroundURL != null
                && packBackgroundURL.all().stream()
                                    .anyMatch( u -> !u.equals( ModPackConstants.MODPACK_DEFAULT_BG_URL ) );
    }

    /**
     * Returns true if this pack ships its own logo image (i.e. the manifest specified a
     * {@code packLogoURL} other than the bundled default). Symmetric to {@link #hasCustomBackground()}.
     *
     * @return true iff the pack has its own custom logo image
     *
     * @since 3.2
     */
    public boolean hasCustomLogo()
    {
        return packLogoURL != null
                && packLogoURL.all().stream()
                              .anyMatch( u -> !u.equals( ModPackConstants.MODPACK_DEFAULT_LOGO_URL ) );
    }

    /** Source URL of the pack's logo image as declared in the manifest. Distinct from
     *  {@link #getPackLogoFilepath()} — the latter triggers a download into a local cache the
     *  first time it's called, which is fine for installed packs but expensive when we have
     *  dozens of available-but-not-installed packs to render. Use this URL with JavaFX's
     *  {@code Image(url, true)} to fetch asynchronously without touching the cache machinery.
     *
     *  @since 3.2 */
    public String getPackLogoURL()
    {
        return packLogoURL != null ? packLogoURL.first() : null;
    }

    /** Number of logo URLs the manifest declares (1 for a bare string, N for an array,
     *  0 if unset). Lets the UI know how many distinct showcase logos to expect / prefetch
     *  for the multi-image cycle.
     *
     *  @since 3.6 */
    public int getPackLogoUrlCount()
    {
        return packLogoURL != null ? packLogoURL.all().size() : 0;
    }

    /** Number of background URLs the manifest declares. See {@link #getPackLogoUrlCount()}.
     *
     *  @since 3.6 */
    public int getPackBackgroundUrlCount()
    {
        return packBackgroundURL != null ? packBackgroundURL.all().size() : 0;
    }

    /** Source URL of the pack's background image as declared in the manifest. Same rationale
     *  as {@link #getPackLogoURL()} — use directly with {@code Image(url, true)} to avoid the
     *  file-cache trigger that {@link #getPackBackgroundFilepath()} would cause.
     *
     *  @since 3.2 */
    public String getPackBackgroundURL()
    {
        return packBackgroundURL != null ? packBackgroundURL.first() : null;
    }

    /**
     * Sets the progress provider used to surface verify / download / launch
     * progress for this pack, and invalidates the cached launcher so the next
     * {@link #getLauncher()} call rebinds to the new provider. Call this once
     * per launch session with a fresh tracker bridge; see
     * {@link #swapProgressProviderTransiently} for the in-flight,
     * cache-preserving variant.
     *
     * @param progressProvider the progress sink for this pack's operations
     *                         (may be {@code null} to detach)
     */
    public void setProgressProvider( GameModPackProgressProvider progressProvider )
    {
        this.progressProvider = progressProvider;
        // Reset the launcher so it picks up the new progress provider on its
        // next getLauncher() call. This matters between launch sessions —
        // LauncherCore.play and VerifyAction both pass in a fresh tracker
        // bridge and need the next-spawned launcher to capture that bridge
        // in its constructor.
        this.launcher = null;
    }

    /**
     * Like {@link #setProgressProvider} but does <em>not</em> invalidate the
     * cached launcher. Used by {@code GameModPackLauncher#doSecurityScan} to
     * temporarily swap the pack's progress provider so the scanner's stdout
     * routes to the SECURITY_SCAN tracker row, then swap back. The active
     * launcher is the one that spawned the security-scan call and will, in
     * a few statements, spawn the game JVM — nullifying its cached
     * reference here mid-flight orphans {@link #getLastLaunchedProcess()}
     * (it reads the cached launcher's lastLaunchedProcess field) and leaves
     * {@code LauncherCore.play}'s post-spawn flow looking at a null process,
     * so the console-GUI swap is skipped and the launcher sits stuck on the
     * progress screen even though the game is running.
     *
     * @param progressProvider the progress sink to install for the duration
     *                         of the in-flight operation
     */
    public void swapProgressProviderTransiently( GameModPackProgressProvider progressProvider )
    {
        this.progressProvider = progressProvider;
    }

    /**
     * Downloads and caches this pack's logo and background images. Performs
     * network I/O, so call from a background thread (e.g. the async warm-up
     * for the modpack cards). Delegates to
     * {@link GameModPackEnvironment#cacheImages()}.
     */
    public void cacheImages()
    {
        // Not synchronized on the pack: the environment serializes its own image work. Holding
        // the pack's monitor across the downloads made every image-path read on the FX thread
        // (the detail view, the cards) wait for them, and an error dialog raised inside froze the
        // launcher for good. Only creating the environment needs the pack's lock.
        getEnvironment().cacheImages();
    }

    /**
     * Creates all on-disk directories this pack needs (bin, mods, config,
     * natives, and — in client mode — resourcepacks and shaderpacks).
     * Delegates to {@link GameModPackEnvironment#prepareEnvironment()}.
     */
    public void prepareEnvironment()
    {
        getEnvironment().prepareEnvironment();
    }

    /**
     * A stable key for this pack's per-pack settings: its manifest URL, or
     * {@code vanilla:<version>} for a vanilla install, which has none. The pack name won't do:
     * vanilla names are localized, so they change with the UI language.
     *
     * @return the key, or {@code null} for a pack with neither (a failed or placeholder pack)
     *
     * @since 2026.10
     */
    public String getSettingsKey() {
        return settingsKey( manifestUrl, vanillaVersion, vanillaMinecraftVersion );
    }

    /**
     * The settings key for the given identity. Pure, for testing.
     *
     * @param manifestUrl    the manifest URL, possibly blank
     * @param vanilla        whether the pack is a vanilla install
     * @param vanillaVersion the vanilla Minecraft version, for vanilla installs
     *
     * @return the key, or {@code null} when there is nothing stable to key on
     *
     * @since 2026.10
     */
    static String settingsKey( String manifestUrl, boolean vanilla, String vanillaVersion ) {
        if ( manifestUrl != null && !manifestUrl.isBlank() ) {
            return manifestUrl;
        }
        if ( vanilla && vanillaVersion != null && !vanillaVersion.isBlank() ) {
            return "vanilla:" + vanillaVersion;
        }
        return null;
    }

    /** URL of the manifest JSON this pack was loaded from. Package-visible
     *  field populated by the fetch / factory paths. */
    String manifestUrl;

    /**
     * Returns the URL of the manifest JSON this pack was loaded from.
     *
     * @return the source manifest URL, or {@code null} for packs built via a
     *         factory path that doesn't carry one
     */
    public String getManifestUrl() {
        return manifestUrl;
    }

    /** Hex SHA-256 of the manifest JSON body as it existed when this pack
     *  was loaded. Used by {@link VerifyState} to detect manifest changes
     *  between launches. Set by {@link GameModPackFetcher} after parsing;
     *  transient because it's a runtime fingerprint of the source bytes,
     *  not part of the pack content itself. May be {@code null} on packs
     *  built via the createVanillaModPack / createFailedModPack factory
     *  paths since those don't have a real manifest body. */
    private transient String manifestContentSha256;

    /**
     * Returns the hex SHA-256 fingerprint of the manifest JSON body captured
     * when this pack was loaded.
     *
     * @return the manifest-body SHA-256, or {@code null} for factory-built
     *         packs that have no real manifest body
     */
    public String getManifestContentSha256() { return manifestContentSha256; }

    /**
     * Package-private setter — only {@link GameModPackFetcher} populates this.
     *
     * @param sha256 the hex SHA-256 of the manifest body to record
     */
    void setManifestContentSha256( String sha256 ) {
        this.manifestContentSha256 = sha256;
    }

    /**
     * The fingerprint the verify fast path and the security-scan schedule compare between
     * launches: {@link #getManifestContentSha256()}, extended with the optional mods that are on
     * for the current side when there are any. A pack with no optional mods on keeps exactly its
     * manifest hash, so existing installs see no change; switching an optional mod on or off
     * changes the fingerprint, so the next launch hash-verifies every file and the scan sees the
     * pack as changed.
     *
     * @return the fingerprint, or {@code null} when the pack has no manifest hash
     *
     * @since 2026.11
     */
    public String getVerifyFingerprint() {
        com.micatechnologies.minecraft.launcher.utilities.objects.GameMode side =
                com.micatechnologies.minecraft.launcher.config.GameModeManager.getCurrentGameMode();
        java.util.Map< String, Boolean > choices =
                side == com.micatechnologies.minecraft.launcher.utilities.objects.GameMode.CLIENT
                ? OptionalMods.choicesFor( this ) : java.util.Map.of();
        java.util.List< String > keys = new ArrayList<>();
        for ( GameOptionalMod mod : OptionalModResolver.selectForSide( getPackOptionalMods(), side, choices ) ) {
            keys.add( mod.key() );
        }
        return verifyFingerprint( manifestContentSha256, keys );
    }

    /**
     * Combines a manifest hash with the keys of the optional mods that are on. Pure, for testing.
     *
     * @param manifestSha256 the manifest body hash, may be {@code null}
     * @param enabledKeys    the identity keys of the optional mods that are on
     *
     * @return {@code manifestSha256} unchanged when it is {@code null} or no optional mod is on;
     *         otherwise a SHA-256 over both, independent of the keys' order
     *
     * @since 2026.11
     */
    static String verifyFingerprint( String manifestSha256, java.util.Collection< String > enabledKeys ) {
        if ( manifestSha256 == null || enabledKeys == null || enabledKeys.isEmpty() ) {
            return manifestSha256;
        }
        java.util.List< String > sorted = new ArrayList<>( new java.util.TreeSet<>( enabledKeys ) );
        return VerifyState.computeManifestSha256( manifestSha256 + "|optional:" + String.join( ",", sorted ) );
    }

    /**
     * Flag indicating this is a vanilla (non-Forge) Minecraft version.
     */
    private transient boolean vanillaVersion = false;

    /**
     * For vanilla versions, the Minecraft version ID (e.g. "1.20.4").
     */
    private transient String vanillaMinecraftVersion = null;

    /**
     * Returns true if this is a vanilla (non-Forge) Minecraft version.
     *
     * @return {@code true} when this pack is a plain Minecraft version with
     *         no modloader
     */
    public boolean isVanillaVersion() {
        return vanillaVersion;
    }

    /**
     * Creates a GameModPack representing a vanilla (non-Forge) Minecraft version.
     *
     * @param versionId the Minecraft version ID (e.g. "1.20.4")
     *
     * @return a GameModPack configured for vanilla launch
     *
     * @since 3.0
     */
    public static GameModPack createVanillaModPack( String versionId ) {
        GameModPack pack = new GameModPack();
        pack.packName = LocalizationManager.format( "modpack.vanilla.name", versionId );
        pack.packVersion = versionId;
        pack.packURL = "https://minecraft.net";
        pack.packLogoURL = StringOrArray.of( ModPackConstants.MODPACK_DEFAULT_LOGO_URL );
        pack.packBackgroundURL = StringOrArray.of( ModPackConstants.MODPACK_DEFAULT_BG_URL );
        pack.packMinRAMGB = "2";
        pack.packMods = new ArrayList<>();
        pack.vanillaVersion = true;
        pack.vanillaMinecraftVersion = versionId;
        return pack;
    }

    /**
     * Creates a GameModPack representing a failed load attempt. The pack name indicates the failure so the user can
     * see that something went wrong in the pack list.
     *
     * @param manifestUrl  the URL that failed to load
     * @param errorMessage the error message, or null
     *
     * @return a GameModPack with a descriptive error name
     *
     * @since 3.0
     */
    public static GameModPack createFailedModPack( String manifestUrl, String errorMessage )
    {
        GameModPack pack = new GameModPack();
        // Extract a short identifier from the URL for display
        String shortUrl = manifestUrl;
        if ( shortUrl.length() > 40 ) {
            shortUrl = "..." + shortUrl.substring( shortUrl.length() - 37 );
        }
        pack.packName = LocalizationManager.format( "modpack.failed.name", shortUrl );
        pack.packVersion = LocalizationManager.get( "modpack.failed.version" );
        pack.packMinRAMGB = "2";
        pack.packLogoURL = StringOrArray.of( ModPackConstants.MODPACK_DEFAULT_LOGO_URL );
        pack.packBackgroundURL = StringOrArray.of( ModPackConstants.MODPACK_DEFAULT_BG_URL );
        pack.failedLoad = true;
        return pack;
    }

    /** True when this pack object represents a <em>failed</em> manifest load
     *  (built via {@link #createFailedModPack}) rather than a real pack. Its
     *  {@code packMods} / loader fields are null, so the launch pipeline must
     *  refuse to sync or launch it — otherwise the empty mod list would be
     *  treated as "this pack has no mods," wiping the installed mods folder
     *  and launching modless. Transient so it never round-trips through Gson. */
    private transient boolean failedLoad;

    /**
     * Reports whether this pack represents a failed manifest load. Callers on
     * the launch path should abort rather than sync/launch a failed pack, since
     * its null mod list would otherwise be mistaken for "no mods."
     *
     * @return {@code true} when built by {@link #createFailedModPack}
     */
    public boolean isFailedLoad() { return failedLoad; }

    /** True when this pack was built from an {@link InstallIndex.Entry} stub and
     *  hasn't yet had its full manifest loaded. Stub instances carry just the
     *  card-rendering subset (name, version, image URLs, RAM, flags); fields
     *  like {@code packMods}, {@code packForgeURL}, scan exclusions, etc. are
     *  null until {@link InstallIndex#upgradeStubToFull} or any of the manifest
     *  fetch paths populate them.
     *
     *  <p>Marked {@code transient} so it doesn't round-trip through Gson when
     *  the full manifest body is parsed into a real pack — a freshly-loaded
     *  pack always reads back with {@code stub == false}.</p> */
    private transient boolean stub;

    /** Returns true when this pack was painted from an {@link InstallIndex}
     *  entry and the full manifest hasn't been loaded yet. Callers that need
     *  fields beyond the card-rendering subset (mods, forge URL, scan
     *  exclusions, etc.) should treat a stub as "data may be null — load
     *  the full manifest first." See {@link GameModPackFetcher#get} / the
     *  background revalidate in {@link GameModPackManager}. */
    public boolean isStub() { return stub; }

    /** Marks this pack as a stub (card-rendering subset only, full manifest
     *  not yet loaded). See {@link #isStub()}. */
    void markAsStub() { this.stub = true; }

    /**
     * Builds a stub GameModPack from a persisted {@link InstallIndex.Entry}.
     * Used by the cold-start fast-path so the main menu can paint cards from
     * one index-file read instead of N per-manifest cache reads. The returned
     * pack carries only the card-rendering subset; {@link #isStub} returns
     * true until a real manifest fetch upgrades it.
     *
     * @param manifestUrl the manifest URL this stub stands in for
     * @param entry       the persisted index entry supplying the
     *                    card-rendering field subset
     *
     * @return a stub {@link GameModPack} populated from {@code entry}
     *
     * @since 2026.3
     */
    public static GameModPack createStubFromIndex( String manifestUrl, InstallIndex.Entry entry )
    {
        GameModPack pack = new GameModPack();
        pack.manifestUrl         = manifestUrl;
        pack.packName            = entry.packName;
        pack.packVersion         = entry.packVersion;
        pack.packURL             = entry.packURL;
        pack.packLogoURL         = entry.packLogoURL;
        pack.packLogoSha1        = entry.packLogoSha1;
        pack.packBackgroundURL   = entry.packBackgroundURL;
        pack.packBackgroundSha1  = entry.packBackgroundSha1;
        pack.packMinRAMGB        = entry.packMinRAMGB;
        pack.packUnstable        = entry.packUnstable;
        pack.packCustomDiscordRpc = entry.packCustomDiscordRpc;
        pack.stub                = true;
        return pack;
    }

    /**
     * Returns a placeholder "no mod pack" {@link GameModPack} used as the
     * empty / none selection in the UI. It carries a localized name and
     * version plus the bundled "no mod pack" image, and is not backed by any
     * real manifest.
     *
     * @return a sentinel placeholder pack representing "no selection"
     */
    public static GameModPack NULL_MODPACK() {
        GameModPack nullModPack = new GameModPack();
        nullModPack.packName = LocalizationManager.get( "modpack.none.name" );
        nullModPack.packVersion = LocalizationManager.get( "modpack.none.version" );
        nullModPack.packLogoURL = StringOrArray.of( GUIConstants.URL_MINECRAFT_NO_MOD_PACK_IMAGE );
        return nullModPack;
    }
}
