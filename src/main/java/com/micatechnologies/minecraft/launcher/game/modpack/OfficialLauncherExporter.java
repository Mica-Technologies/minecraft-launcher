/*
 * Copyright (c) 2026 Mica Technologies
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

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import com.micatechnologies.minecraft.launcher.config.ConfigManager;
import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import com.micatechnologies.minecraft.launcher.files.LocalPathManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.utilities.JSONUtilities;
import org.apache.commons.lang3.SystemUtils;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Publishes a Mica modpack (or vanilla version) as a profile in the
 * official Mojang launcher's {@code launcher_profiles.json}, so the
 * user can launch the same pack from either launcher.
 *
 * <h3>What this does</h3>
 *
 * <ol>
 *   <li>Computes the export {@code gameDir} under the Mica launcher's
 *       own data folder ({@code <launcher-data>/official-launcher-exports/<pack-name>/})
 *       so the export footprint stays self-contained and Mica-cleanable.</li>
 *   <li>Copies the pack's {@code mods/} and {@code config/} directories
 *       into that gameDir. Vanilla packs skip the copy entirely — there's
 *       nothing to ship.</li>
 *   <li>Computes the Mojang-launcher version ID for the pack's loader
 *       ({@code 1.20.1-forge-47.3.0}, {@code neoforge-21.1.95},
 *       {@code fabric-loader-0.16.5-1.21.1}, or the raw MC version for
 *       vanilla).</li>
 *   <li>Detects whether the matching version directory exists under
 *       {@code .minecraft/versions/<id>/} so the caller can warn the
 *       user "you need to install Forge first" before the profile shows
 *       up as a red "Version not found" entry in the Mojang UI.</li>
 *   <li>Reads {@code launcher_profiles.json}, merges in (or replaces)
 *       the Mica-owned profile keyed on a UUID derived from the pack's
 *       manifest URL, and writes it back atomically (temp + fsync +
 *       ATOMIC_MOVE).</li>
 * </ol>
 *
 * <p>Re-export refreshes in place: the profile UUID is stable across
 * runs because it's derived from the pack URL, so pushing a Mica pack
 * update to the Mojang side is a single click.</p>
 *
 * <p>See {@code docs/agent-progress-plans/OFFICIAL_LAUNCHER_EXPORT.md}
 * for the full design, including Phase 4 plans to also auto-install
 * the loader installer when the version directory is missing.</p>
 *
 * @since 2026.5
 */
public final class OfficialLauncherExporter
{
    /** UUIDv5-equivalent namespace for stable per-pack profile IDs. The
     *  Mica DNS namespace + the pack's manifest URL (or vanilla version
     *  id) produces a deterministic UUID so re-exports update the same
     *  profile rather than accumulating duplicates. */
    private static final UUID MICA_NAMESPACE = UUID.fromString( "7b21f6a4-3b4a-4c0d-9c2e-1de9b1c8a420" );

    private OfficialLauncherExporter() { /* static-only */ }

    /** Outcome of an export attempt. Carries enough state for the GUI
     *  to render either the success toast or the "you need to install
     *  the loader first" follow-up dialog.
     *
     *  @param success            {@code true} when the export (or removal)
     *                            completed; {@code false} when it failed
     *  @param profileName        the Mojang-launcher profile display name
     *                            written / removed, or {@code null} on failure
     *  @param gameDir            absolute path of the export gameDir, or
     *                            {@code null} on failure
     *  @param versionId          the resolved Mojang-launcher version ID, or
     *                            {@code null} on failure / removal
     *  @param loaderInstalled    {@code true} when the matching version
     *                            directory already exists under
     *                            {@code .minecraft/versions/}; {@code false}
     *                            signals the caller to warn the user to
     *                            install the loader first
     *  @param loaderInstallerUrl best-effort URL of the loader installer to
     *                            offer in the loader-missing warning, or
     *                            {@code null} when unavailable / vanilla
     *  @param errorMessage       localized failure message, or {@code null}
     *                            on success */
    public record Result(
            boolean success,
            String profileName,
            String gameDir,
            String versionId,
            boolean loaderInstalled,
            String loaderInstallerUrl,
            String errorMessage
    ) {
        /**
         * Builds a successful result.
         *
         * @param name            the profile display name written
         * @param dir             absolute path of the export gameDir
         * @param versionId       the resolved Mojang-launcher version ID
         * @param loaderInstalled whether the matching version directory exists
         * @param installerUrl    loader installer URL, or {@code null}
         * @return a success {@link Result} with {@code success == true} and no
         *         error message
         */
        public static Result success( String name, String dir, String versionId,
                                       boolean loaderInstalled, String installerUrl )
        {
            return new Result( true, name, dir, versionId, loaderInstalled, installerUrl, null );
        }
        /**
         * Builds a failure result carrying a user-facing message.
         *
         * @param message the localized failure message to surface
         * @return a failure {@link Result} with {@code success == false} and
         *         all detail fields null/false
         */
        public static Result failure( String message ) {
            return new Result( false, null, null, null, false, null, message );
        }
    }

    /**
     * Resolves the Mojang launcher's data folder per platform.
     * Windows: {@code %APPDATA%\.minecraft}. macOS:
     * {@code ~/Library/Application Support/minecraft}. Linux:
     * {@code ~/.minecraft}.
     *
     * @return the platform-appropriate {@code .minecraft} data folder path
     *         (not guaranteed to exist)
     *
     * @since 2026.5
     */
    public static Path resolveDotMinecraft()
    {
        String home = System.getProperty( "user.home", "." );
        if ( SystemUtils.IS_OS_WINDOWS ) {
            String appdata = System.getenv( "APPDATA" );
            if ( appdata != null && !appdata.isBlank() ) {
                return Paths.get( appdata, ".minecraft" );
            }
            return Paths.get( home, "AppData", "Roaming", ".minecraft" );
        }
        if ( SystemUtils.IS_OS_MAC ) {
            return Paths.get( home, "Library", "Application Support", "minecraft" );
        }
        // Linux + everything else falls back to ~/.minecraft, which is
        // the convention every third-party launcher already uses.
        return Paths.get( home, ".minecraft" );
    }

    /** Returns {@code true} when the Mojang launcher data folder + the
     *  {@code launcher_profiles.json} file are both present. Used as a
     *  precondition check before kicking off an export.
     *
     *  @return {@code true} when both the {@code .minecraft} directory and
     *          its {@code launcher_profiles.json} exist
     *
     *  @since 2026.5 */
    public static boolean isOfficialLauncherAvailable()
    {
        Path dotMc = resolveDotMinecraft();
        if ( !Files.isDirectory( dotMc ) ) return false;
        return Files.isRegularFile( dotMc.resolve( "launcher_profiles.json" ) );
    }

    /**
     * Performs the export. Caller is expected to have shown a
     * confirmation dialog already; this method just runs the work.
     * Safe to call from any thread — does no UI work.
     *
     * @param pack the pack (or vanilla version) to export
     * @return a {@link Result} describing what happened
     */
    public static Result exportPack( GameModPack pack )
    {
        if ( pack == null ) {
            return Result.failure( LocalizationManager.get( "import.export.noPack" ) );
        }
        Path dotMc = resolveDotMinecraft();
        Path profilesFile = dotMc.resolve( "launcher_profiles.json" );
        if ( !Files.isRegularFile( profilesFile ) ) {
            return Result.failure(
                    LocalizationManager.format( "import.export.dataFolderMissing", dotMc.toString() ) );
        }

        // Resolve version ID + loader install state up front so the
        // caller can surface the warning even if the copy / write
        // happens successfully.
        String versionId;
        boolean loaderInstalled;
        String installerUrl;
        try {
            versionId = computeVersionId( pack );
            loaderInstalled = isVersionInstalled( dotMc, versionId );
            installerUrl = pack.isVanillaVersion() ? null : safeGetLoaderInstallerUrl( pack );
        }
        catch ( Exception e ) {
            return Result.failure( LocalizationManager.format( "import.export.loaderResolveFailed", e.getMessage() ) );
        }

        // Compute + create the export gameDir, then copy mods + configs
        // (modpacks only — vanilla profiles run out of the Mojang
        // launcher's own gameDir).
        Path gameDir;
        try {
            gameDir = computeExportGameDir( pack );
            Files.createDirectories( gameDir );
            if ( !pack.isVanillaVersion() ) {
                copyPackContentsToExport( pack, gameDir );
            }
        }
        catch ( Exception e ) {
            Logger.logThrowable( e );
            return Result.failure( LocalizationManager.format( "import.export.prepareDirFailed", e.getMessage() ) );
        }

        // Read existing profiles, merge our entry, write back atomically.
        try {
            JsonObject profilesJson = readProfilesJson( profilesFile );
            JsonObject profiles = profilesJson.has( "profiles" )
                    && profilesJson.get( "profiles" ).isJsonObject()
                    ? profilesJson.getAsJsonObject( "profiles" )
                    : new JsonObject();

            String profileKey = stableProfileKey( pack );
            JsonObject profile = profiles.has( profileKey )
                    && profiles.get( profileKey ).isJsonObject()
                    ? profiles.getAsJsonObject( profileKey )
                    : new JsonObject();

            String profileName = profileDisplayName( pack );
            populateProfileEntry( profile, pack, gameDir, versionId, profileName );

            profiles.add( profileKey, profile );
            profilesJson.add( "profiles", profiles );

            atomicWriteProfilesJson( profilesFile, profilesJson );
            Logger.logStd( LocalizationManager.format( "log.officialExporter.wroteProfile",
                                   profileName, profilesFile.toString() ) );
            return Result.success( profileName, gameDir.toString(), versionId,
                                    loaderInstalled, installerUrl );
        }
        catch ( Exception e ) {
            Logger.logThrowable( e );
            return Result.failure( LocalizationManager.format( "import.export.updateProfilesFailed", e.getMessage() ) );
        }
    }

    /**
     * Reverse of {@link #exportPack} — removes the Mica-owned profile
     * from {@code launcher_profiles.json} and deletes the export gameDir.
     * Idempotent: missing profile / missing gameDir count as success
     * (the desired end-state is "no Mica profile exists for this pack",
     * which is true either way).
     *
     * <p>Phase 5 completion of the lifecycle that Phase 1-3 started:
     * lets users back out of an export cleanly instead of having to
     * hand-edit launcher_profiles.json. Surfaced from the right-click
     * menu + detail modal only when a Mica profile for the pack exists,
     * so users don't see a no-op button on un-exported packs.</p>
     *
     * @param pack the pack whose Mica-owned profile + export gameDir should
     *             be removed
     * @return a success {@link Result} once the desired "no Mica profile"
     *         end-state holds (including when nothing existed to remove); a
     *         failure result only when rewriting {@code launcher_profiles.json}
     *         fails
     *
     * @since 2026.5
     */
    public static Result removeExport( GameModPack pack )
    {
        if ( pack == null ) {
            return Result.failure( LocalizationManager.get( "import.export.noPack" ) );
        }
        Path dotMc = resolveDotMinecraft();
        Path profilesFile = dotMc.resolve( "launcher_profiles.json" );
        if ( !Files.isRegularFile( profilesFile ) ) {
            // Mojang launcher isn't around — there's nothing to remove,
            // but we still try to clean up the gameDir below.
            Logger.logStd( LocalizationManager.get( "log.officialExporter.removeProfilesMissing" ) );
        }
        else {
            try {
                JsonObject profilesJson = readProfilesJson( profilesFile );
                if ( profilesJson.has( "profiles" )
                        && profilesJson.get( "profiles" ).isJsonObject() ) {
                    JsonObject profiles = profilesJson.getAsJsonObject( "profiles" );
                    String key = stableProfileKey( pack );
                    if ( profiles.has( key ) ) {
                        profiles.remove( key );
                        atomicWriteProfilesJson( profilesFile, profilesJson );
                        Logger.logStd( LocalizationManager.format( "log.officialExporter.removedProfile", key ) );
                    }
                    else {
                        Logger.logDebug( LocalizationManager.format( "log.officialExporter.removeNoProfile", key ) );
                    }
                }
            }
            catch ( Exception e ) {
                Logger.logThrowable( e );
                return Result.failure( LocalizationManager.format( "import.export.updateProfilesFailed", e.getMessage() ) );
            }
        }

        // Delete the export gameDir last so a failure to update the
        // profile doesn't orphan the data. Best-effort: failure to
        // delete files (e.g. a Mojang launcher mid-launch holding a
        // lock on a mod) is logged but not treated as a removal failure
        // because the profile-side cleanup already succeeded.
        try {
            Path gameDir = computeExportGameDir( pack );
            if ( Files.isDirectory( gameDir ) ) {
                deleteRecursively( gameDir );
                Logger.logStd( LocalizationManager.format( "log.officialExporter.deletedGameDir", gameDir.toString() ) );
            }
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.officialExporter.deleteGameDirFailed", e.getMessage() ) );
        }
        return Result.success(
                profileDisplayName( pack ),
                computeExportGameDir( pack ).toString(),
                null, true, null );
    }

    /** Returns {@code true} when a Mica-owned profile for this pack
     *  exists in launcher_profiles.json. Used by the UI to decide
     *  whether to surface the Remove action.
     *
     *  @param pack the pack to check; {@code null} yields {@code false}
     *  @return {@code true} when a profile keyed on this pack's stable key is
     *          present in {@code launcher_profiles.json}
     *
     *  @since 2026.5 */
    public static boolean hasExportedProfile( GameModPack pack )
    {
        if ( pack == null ) return false;
        Path profilesFile = resolveDotMinecraft().resolve( "launcher_profiles.json" );
        if ( !Files.isRegularFile( profilesFile ) ) return false;
        try {
            JsonObject profilesJson = readProfilesJson( profilesFile );
            if ( !profilesJson.has( "profiles" )
                    || !profilesJson.get( "profiles" ).isJsonObject() ) {
                return false;
            }
            return profilesJson.getAsJsonObject( "profiles" )
                    .has( stableProfileKey( pack ) );
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.officialExporter.readProfilesFailed", e.getMessage() ) );
            return false;
        }
    }

    // ====================================================================
    // Version-ID derivation
    // ====================================================================

    /** Computes the Mojang-launcher version ID for the pack. Format
     *  depends on loader — see the plan doc's "Version ID format per
     *  loader" section. Vanilla packs return their raw MC version.
     *
     *  <p>Public so the GUI confirmation flow can pre-flight the value
     *  before showing the dialog (and warn the user about a missing
     *  loader version directory without doing the full copy first).</p>
     *
     *  @param pack the pack (or vanilla version) to resolve an ID for
     *  @return the Mojang-launcher version ID for the pack's loader, or its
     *          raw Minecraft version for vanilla packs
     *  @throws Exception if a vanilla pack has no Minecraft version, or pack
     *          metadata access fails while deriving the ID
     *
     *  @since 2026.5 */
    public static String computeVersionId( GameModPack pack ) throws Exception
    {
        if ( pack.isVanillaVersion() ) {
            String mc = pack.getMinecraftVersion();
            if ( mc == null || mc.isBlank() ) {
                throw new ModpackException( LocalizationManager.get( "officialExport.error.noMcVersion" ) );
            }
            return mc;
        }
        String loaderType = pack.getModLoaderType();
        String mcVersion = pack.getMinecraftVersion();
        String loaderVersion = pack.getLoaderVersion();
        if ( loaderType == null ) {
            // Defensive — getModLoaderType returns null only for vanilla,
            // which we handled above. If we somehow land here, fall back
            // to the raw MC version.
            return mcVersion;
        }
        // Forge / NeoForge: getLoaderVersion() already returns the full
        // version.json `id` field — for legacy Forge that's something
        // like "1.12.2-forge-14.23.5.2860" and for NeoForge it's
        // "neoforge-21.1.95". The version directory the installer
        // creates uses that exact id, so use it verbatim. Earlier code
        // double-prefixed ("1.12.2-forge-" + loaderVersion) and produced
        // "1.12.2-forge-1.12.2-forge-14.23.5.2860" which the Mojang
        // launcher couldn't resolve, surfacing as "failed to find
        // assets" on first launch.
        //
        // Cleanroom likewise: its loader version is the version.json id
        // ("Cleanroom-0.7.14-alpha"), the folder its installer writes.
        //
        // Fabric is the odd one out: its loader version is just the
        // loader number ("0.16.10"), parsed out of the profile JSON's
        // id ("fabric-loader-0.16.10-1.21.5"). Reconstruct the full id
        // here from loaderVersion + mcVersion.
        return switch ( loaderType ) {
            case ModPackConstants.MOD_LOADER_FORGE,
                 ModPackConstants.MOD_LOADER_NEOFORGE,
                 ModPackConstants.MOD_LOADER_CLEANROOM ->
                    loaderVersion;
            case ModPackConstants.MOD_LOADER_FABRIC ->
                    "fabric-loader-" + loaderVersion + "-" + mcVersion;
            default ->
                    // Unknown loader — best-effort fallback. The Mojang
                    // launcher will surface a "Version not found" until
                    // the user installs the matching version directory.
                    mcVersion + "-" + loaderType + "-" + loaderVersion;
        };
    }

    /** Returns {@code true} when {@code .minecraft/versions/<id>/<id>.json}
     *  exists — the Mojang launcher's "this version is installed" marker.
     *  Public so the confirmation dialog can drive the loader-missing
     *  warning without invoking the full export pipeline first.
     *
     *  @param dotMc     the resolved {@code .minecraft} data folder
     *  @param versionId the Mojang-launcher version ID to look for
     *  @return {@code true} when the version's {@code <id>.json} marker file
     *          exists; {@code false} when {@code versionId} is blank or the
     *          file is absent
     *
     *  @since 2026.5 */
    public static boolean isVersionInstalled( Path dotMc, String versionId )
    {
        if ( versionId == null || versionId.isBlank() ) return false;
        Path versionJson = dotMc.resolve( "versions" ).resolve( versionId ).resolve( versionId + ".json" );
        return Files.isRegularFile( versionJson );
    }

    /** Best-effort fetch of the loader installer URL from the manifest.
     *  Surfaced to the caller so the warning dialog can offer a direct
     *  link instead of a generic "install Forge first" message. */
    private static String safeGetLoaderInstallerUrl( GameModPack pack )
    {
        try {
            return pack.getModLoaderURL();
        }
        catch ( Exception e ) {
            return null;
        }
    }

    // ====================================================================
    // gameDir / file copy
    // ====================================================================

    /** Where the per-pack export gameDir lives. Public so the
     *  Phase 5 remove flow can surface the path in its confirmation
     *  dialog (so users know exactly what gets deleted).
     *
     *  @param pack the pack to compute the export gameDir for
     *  @return the per-pack export directory under
     *          {@code <launcher-data>/official-launcher-exports/}
     *
     *  @since 2026.5 */
    public static Path computeExportGameDir( GameModPack pack )
    {
        String launcherLocal = LocalPathManager.getLauncherLocalPath();
        Path base = Paths.get( launcherLocal, "official-launcher-exports" ).toAbsolutePath().normalize();
        Path dir = base.resolve( sanitizeFolderName( profileDisplayName( pack ) ) ).normalize();
        if ( !base.equals( dir.getParent() ) ) {
            throw new IllegalStateException(
                    LocalizationManager.format( "officialExport.error.folderOutsideExports", dir.toString() ) );
        }
        return dir;
    }

    /** Strips characters Windows / macOS / Linux disallow in folder names
     *  and trims to a reasonable length. Result is never empty — falls
     *  back to {@code "modpack"}.
     *
     *  @param name the raw folder name (typically a pack display name)
     *  @return a filesystem-safe name (control chars dropped, reserved chars
     *          replaced with {@code _}, capped at 80 chars), or
     *          {@code "modpack"} when nothing usable remains */
    static String sanitizeFolderName( String name )
    {
        if ( name == null || name.isBlank() ) return "modpack";
        StringBuilder sb = new StringBuilder( name.length() );
        for ( int i = 0; i < name.length(); i++ ) {
            char c = name.charAt( i );
            if ( c < 0x20 || c == 0x7F ) continue;
            if ( "<>:\"/\\|?*".indexOf( c ) >= 0 ) {
                sb.append( '_' );
            }
            else {
                sb.append( c );
            }
        }
        String cleaned = sb.toString().trim();
        if ( cleaned.length() > 80 ) cleaned = cleaned.substring( 0, 80 );
        // Windows drops trailing dots and spaces from folder names, so they go here too;
        // that also leaves nothing of a name made only of dots ("." or "..").
        cleaned = cleaned.replaceAll( "[\\s.]+$", "" ).trim();
        return cleaned.isEmpty() ? "modpack" : cleaned;
    }

    /** Copies the pack's content directories into the export gameDir.
     *  Replaces existing content (re-export semantics per plan: refresh
     *  in place).
     *
     *  <p>Includes everything Mica's manifest can populate
     *  ({@code packMods}, {@code packConfigs}, {@code packResourcePacks},
     *  {@code packShaderPacks}) so a launcher launched against the
     *  exported gameDir gets the full pack experience. Explicitly skips
     *  user-data folders (saves, screenshots, logs, crash-reports, the
     *  runtime / natives extracts) — those belong to the Mica install,
     *  not the pack template, and shipping them would clobber any
     *  worlds the user has built up in the Mojang side.</p>
     *
     *  <p>Also copies a small whitelist of top-level files commonly
     *  customised by users / shipped by packs (options.txt,
     *  optionsof.txt, servers.dat) so binds + sounds + OptiFine
     *  preferences carry over.</p> */
    private static void copyPackContentsToExport( GameModPack pack, Path gameDir ) throws IOException
    {
        String packRoot = pack.getPackRootFolder();
        if ( packRoot == null ) {
            throw new IOException( LocalizationManager.get( "officialExport.error.notInstalled" ) );
        }
        Path packPath = Paths.get( packRoot );

        // Manifest-populated content folders. Each is wipe-and-replace
        // on re-export so removed entries (mods, resource packs, etc.)
        // don't leak as ghosts on the Mojang side.
        copySubfolderIfPresent( packPath, gameDir, "mods" );
        copySubfolderIfPresent( packPath, gameDir, "config" );
        copySubfolderIfPresent( packPath, gameDir, "resourcepacks" );
        copySubfolderIfPresent( packPath, gameDir, "shaderpacks" );

        // Top-level user preferences — copy file-by-file so we don't
        // accidentally pull in giant adjacent folders. Missing files
        // are silently skipped.
        copyFileIfPresent( packPath, gameDir, "options.txt" );
        copyFileIfPresent( packPath, gameDir, "optionsof.txt" );
        copyFileIfPresent( packPath, gameDir, "optionsshaders.txt" );
        copyFileIfPresent( packPath, gameDir, "servers.dat" );
    }

    /** File-level analog of {@link #copySubfolderIfPresent}. Skips when
     *  the source doesn't exist; replaces the target when it does. */
    private static void copyFileIfPresent( Path packRoot, Path gameDir, String relName ) throws IOException
    {
        Path src = packRoot.resolve( relName );
        if ( !Files.isRegularFile( src ) ) return;
        Path dst = gameDir.resolve( relName );
        Path parent = dst.getParent();
        if ( parent != null ) Files.createDirectories( parent );
        Files.copy( src, dst, StandardCopyOption.REPLACE_EXISTING );
    }

    /** Recursively copies a subfolder, replacing the target if it exists.
     *  Silent no-op when the source doesn't exist (some packs ship no
     *  config/ directory). */
    private static void copySubfolderIfPresent( Path packRoot, Path gameDir, String name ) throws IOException
    {
        Path src = packRoot.resolve( name );
        Path dst = gameDir.resolve( name );
        if ( !Files.isDirectory( src ) ) {
            return;
        }
        // Wipe the destination first so removed mods are reflected in
        // the re-export. The Mojang side shouldn't see ghost mods from
        // a previous Mica pack version.
        if ( Files.exists( dst ) ) {
            deleteRecursively( dst );
        }
        Files.createDirectories( dst );
        copyRecursively( src, dst );
    }

    /**
     * Recursively copies a directory tree from {@code src} to {@code dst},
     * creating directories and replacing existing files. Unwraps per-entry
     * {@link IOException}s thrown from the walk into the caller.
     *
     * @param src source directory root
     * @param dst destination directory root
     *
     * @throws IOException if any entry fails to copy
     */
    private static void copyRecursively( Path src, Path dst ) throws IOException
    {
        try ( var stream = Files.walk( src ) ) {
            stream.forEach( path -> {
                try {
                    Path target = dst.resolve( src.relativize( path ).toString() );
                    if ( Files.isDirectory( path ) ) {
                        Files.createDirectories( target );
                    }
                    else {
                        Files.copy( path, target, StandardCopyOption.REPLACE_EXISTING );
                    }
                }
                catch ( IOException e ) {
                    throw new RuntimeException( e );
                }
            } );
        }
        catch ( RuntimeException re ) {
            if ( re.getCause() instanceof IOException ioe ) throw ioe;
            throw re;
        }
    }

    /**
     * Recursively deletes a directory tree, removing deepest paths first so
     * directories are empty before they are deleted.
     *
     * @param dir the directory root to delete
     *
     * @throws IOException if any entry fails to delete
     */
    private static void deleteRecursively( Path dir ) throws IOException
    {
        try ( var stream = Files.walk( dir ) ) {
            stream.sorted( ( a, b ) -> b.getNameCount() - a.getNameCount() )
                  .forEach( path -> {
                      try { Files.deleteIfExists( path ); }
                      catch ( IOException e ) {
                          throw new RuntimeException( e );
                      }
                  } );
        }
        catch ( RuntimeException re ) {
            if ( re.getCause() instanceof IOException ioe ) throw ioe;
            throw re;
        }
    }

    // ====================================================================
    // Profile entry construction
    // ====================================================================

    /** Builds the Mojang-launcher profile display name for a pack: the pack
     *  name (or a {@code Minecraft}/{@code Modpack} fallback) suffixed with
     *  {@code  (Mica)} so users can tell Mica-owned profiles apart in the
     *  Mojang UI.
     *
     *  @param pack the pack to name
     *  @return the {@code  (Mica)}-tagged profile display name */
    static String profileDisplayName( GameModPack pack )
    {
        String base = pack.getPackName();
        if ( base == null || base.isBlank() ) {
            base = pack.isVanillaVersion() ? "Minecraft" : "Modpack";
        }
        // Tag with " (Mica)" so users can tell Mica-owned profiles apart
        // from any vanilla / loader-installer-created ones in the Mojang UI.
        return base + " (Mica)";
    }

    /** Deterministic UUID per pack. Two packs with different manifest
     *  URLs / vanilla IDs produce different keys; the same pack across
     *  re-exports produces the same key (so the profile updates in
     *  place rather than duplicating).
     *
     *  @param pack the pack to derive a profile key for
     *  @return a deterministic UUID string keyed on the pack's manifest URL
     *          (or vanilla version), stable across re-exports */
    static String stableProfileKey( GameModPack pack )
    {
        String identity;
        if ( pack.isVanillaVersion() ) {
            identity = "mica-vanilla:" + safeVanillaVersionId( pack );
        }
        else {
            String url = pack.getPackURL();
            identity = "mica-modpack:" + ( url == null ? pack.getPackName() : url );
        }
        // UUIDv5-style: name-based using the MICA_NAMESPACE. Java's
        // UUID.nameUUIDFromBytes is technically UUIDv3 (MD5) but the
        // determinism property we need is identical.
        byte[] nameBytes = ( MICA_NAMESPACE.toString() + ":" + identity )
                .getBytes( StandardCharsets.UTF_8 );
        return UUID.nameUUIDFromBytes( nameBytes ).toString();
    }

    /**
     * Returns the pack's Minecraft version id for the exported profile, falling
     * back to the pack name if the version can't be resolved.
     *
     * @param pack the pack being exported
     *
     * @return the Minecraft version id, or the pack name on failure
     */
    private static String safeVanillaVersionId( GameModPack pack )
    {
        try {
            return pack.getMinecraftVersion();
        }
        catch ( Exception e ) {
            return pack.getPackName();
        }
    }

    /** Fills in / refreshes the profile JSON object's fields. The
     *  caller has already located the profile by stable key — this
     *  method is responsible for the per-field merge: preserves
     *  user-customised values where appropriate (lastUsed) and
     *  overwrites where Mica is authoritative (gameDir, lastVersionId,
     *  javaArgs, javaDir, icon). */
    private static void populateProfileEntry( JsonObject profile, GameModPack pack, Path gameDir,
                                                String versionId, String profileName )
    {
        String nowIso = isoNow();

        profile.addProperty( "name", profileName );
        profile.addProperty( "type", "custom" );
        profile.addProperty( "lastVersionId", versionId );
        profile.addProperty( "gameDir", gameDir.toAbsolutePath().toString() );

        // Override the Mojang launcher's default Java with Mica's installed
        // runtime when one is available for this pack's MC version. The
        // Mojang launcher's bundled jre-legacy is Java 1.8.0_51 — older
        // than 1.8.0_121, so it lacks sun.misc.ObjectInputFilter, which
        // mods like PipeBlocker (Forge 1.12.2 security mod) need on
        // class load. Mica downloads Bellsoft Liberica 8u392 for the
        // same component, so handing the Mojang profile a javaDir
        // pointing at Mica's install lets the same mods that work in
        // Mica work in the Mojang launcher. Falls through when no Mica
        // runtime is installed — the Mojang launcher uses its own
        // default and the user sees the same compatibility issues
        // they'd see launching a hand-built profile.
        String micaJavaDir = resolveMicaJavaDir( pack );
        if ( micaJavaDir != null ) {
            profile.addProperty( "javaDir", micaJavaDir );
        }
        else {
            // Clear any stale javaDir from a previous export with a
            // different MC version so the Mojang launcher falls back to
            // its own default rather than pointing at a removed Mica
            // runtime.
            profile.remove( "javaDir" );
        }

        // Created timestamp is set only if missing — re-exports preserve
        // the original creation date.
        if ( !profile.has( "created" ) || profile.get( "created" ).isJsonNull() ) {
            profile.addProperty( "created", nowIso );
        }
        // lastUsed: refresh on export so the profile floats to the top
        // of the Mojang launcher's recent-profiles list.
        profile.addProperty( "lastUsed", nowIso );

        // Java args: Mica's user-configured JVM args, plus an -Xmx
        // derived from getMaxRam (Mojang launcher uses --memory but
        // also honours -Xmx in javaArgs).
        String customArgs = ConfigManager.getCustomJvmArgs();
        long maxRamMb = ConfigManager.getMaxRam();
        StringBuilder args = new StringBuilder();
        args.append( "-Xmx" ).append( maxRamMb ).append( "M" );
        if ( customArgs != null && !customArgs.isBlank() ) {
            args.append( ' ' ).append( customArgs.trim() );
        }
        // Cleanroom: the installer runs with --no-profile, so the JVM arguments it would have put
        // in its own launcher profile (the install profile's jvmArgs, and -XstartOnFirstThread on
        // macOS, which LWJGL 3 needs there) go into this one.
        if ( pack.usesStandaloneLoaderProfile() ) {
            try {
                String loaderJvmArgs = pack.getModLoader().getJvmArguments();
                if ( loaderJvmArgs != null && !loaderJvmArgs.isBlank() ) {
                    args.append( ' ' ).append( loaderJvmArgs.trim() );
                }
            }
            catch ( Exception ignored ) {
                // The loader was already resolved to compute the version id; nothing to add.
            }
        }
        profile.addProperty( "javaArgs", args.toString() );

        // Icon: base64-encode the pack logo at 64×64 if we have one.
        // Mojang clips bigger icons internally; pre-resizing keeps the
        // profile JSON small.
        String iconDataUri = encodePackLogoAsIcon( pack );
        if ( iconDataUri != null ) {
            profile.addProperty( "icon", iconDataUri );
        }
    }

    /**
     * Returns the current UTC time as an ISO-8601 timestamp
     * ({@code yyyy-MM-dd'T'HH:mm:ss.SSS'Z'}), the format the Mojang launcher
     * profile uses for {@code created}/{@code lastUsed}.
     *
     * @return the current instant as an ISO-8601 UTC string
     */
    private static String isoNow()
    {
        SimpleDateFormat sdf = new SimpleDateFormat( "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT );
        sdf.setTimeZone( TimeZone.getTimeZone( "UTC" ) );
        return sdf.format( new Date() );
    }

    /**
     * Resolves the absolute path to Mica's installed Java runtime for the
     * pack's MC version, in the directory shape the Mojang launcher's
     * {@code javaDir} profile field expects (i.e. the JRE installation
     * dir whose {@code bin/} subfolder contains {@code java}/{@code javaw}).
     * Returns {@code null} when no matching runtime is installed.
     *
     * <p>Read-only — does not trigger {@link com.micatechnologies.minecraft.launcher.files.RuntimeManager#getJavaPath}'s
     * download/verify path. We walk the runtime root on disk directly so
     * an export action never blocks on a network fetch.</p>
     *
     * @param pack the pack whose Minecraft version selects the runtime
     *             component; {@code null} yields {@code null}
     * @return the absolute path Mica's installed Java for the pack's MC
     *         version, in the shape the Mojang {@code javaDir} field expects,
     *         or {@code null} when no matching runtime is installed
     */
    static String resolveMicaJavaDir( GameModPack pack )
    {
        if ( pack == null ) return null;
        String mcVersion;
        try {
            mcVersion = pack.getMinecraftVersion();
        }
        catch ( Exception e ) {
            return null;
        }
        String standaloneComponent = null;
        if ( pack.usesStandaloneLoaderProfile() ) {
            // A standalone loader profile (Cleanroom: Java 25) names its own runtime; the
            // Minecraft-version heuristic would pick Java 8 for 1.12.2. The profile is read from
            // the installer, which getMinecraftVersion() above has already verified.
            try {
                standaloneComponent = pack.getMinecraftLibraryManifest().getRequiredRuntimeComponent();
            }
            catch ( Exception e ) {
                return null;
            }
        }
        return findInstalledRuntimeBaseDir( exportRuntimeComponent( mcVersion, standaloneComponent ) );
    }

    /** Picks the runtime component an exported profile runs on: the one a
     *  standalone loader profile names (Cleanroom's {@code java-runtime-epsilon}),
     *  else the {@linkplain #pickRuntimeComponent Minecraft-version heuristic}.
     *
     *  @param mcVersion           the pack's Minecraft version
     *  @param standaloneComponent the runtime component of the pack's standalone
     *                             loader profile, or {@code null} when it has none
     *  @return the runtime component name
     *
     *  @since 2026.11 */
    static String exportRuntimeComponent( String mcVersion, String standaloneComponent )
    {
        if ( standaloneComponent != null && !standaloneComponent.isBlank() ) {
            return standaloneComponent;
        }
        return pickRuntimeComponent( mcVersion );
    }

    /** Maps an MC version string to the Mojang runtime component name
     *  the launcher would normally pick. Mirrors the well-known mapping
     *  from piston-meta's per-version manifests — we don't read those
     *  manifests directly here because the export path may run before
     *  the pack has ever been launched, when the version manifest isn't
     *  in Mica's cache yet. Falls back to {@code jre-legacy} on parse
     *  failure since that's the safest "old MC" answer.
     *
     *  @param mcVersion the Minecraft version string (e.g. {@code 1.20.1})
     *  @return the Mojang runtime component name the launcher would pick for
     *          that version (e.g. {@code java-runtime-gamma}), defaulting to
     *          {@code jre-legacy} on blank / unparseable input */
    static String pickRuntimeComponent( String mcVersion )
    {
        if ( mcVersion == null || mcVersion.isBlank() ) {
            return "jre-legacy";
        }
        String[] parts = mcVersion.trim().split( "[.\\-_]" );
        try {
            int major = Integer.parseInt( parts[ 0 ] );
            int minor = parts.length > 1 ? Integer.parseInt( parts[ 1 ] ) : 0;
            int patch = parts.length > 2 ? Integer.parseInt( parts[ 2 ] ) : 0;
            if ( major != 1 ) {
                // Defensive — Minecraft has only ever been 1.x. Treat
                // anything else as "newer than our mapping knows about"
                // and pick the most recent runtime component.
                return "java-runtime-delta";
            }
            if ( minor <= 16 )                 return "jre-legacy";
            if ( minor == 17 )                 return "java-runtime-alpha";
            if ( minor == 18 && patch < 2 )    return "java-runtime-beta";
            if ( minor < 20 )                  return "java-runtime-gamma";   // 1.18.2 - 1.19.x
            if ( minor == 20 && patch < 5 )    return "java-runtime-gamma";   // 1.20.0 - 1.20.4
            return "java-runtime-delta";                                       // 1.20.5+
        }
        catch ( NumberFormatException e ) {
            return "jre-legacy";
        }
    }

    /** Walks {@code <launcher-data>/runtime/<component>/} for a subdirectory
     *  containing a {@code bin/} folder with the OS's Java executable.
     *  Returns the absolute path to the executable itself — that's what
     *  the modern (Microsoft Store) Minecraft Launcher reads from a
     *  profile's {@code javaDir} field, despite the name suggesting a
     *  directory. The legacy Mojang Launcher accepted a directory, but
     *  the current launcher takes the last path segment as the filename
     *  to verify (we saw it emit "Filename on disk: jre8u392" when the
     *  field pointed at the JRE base dir, then refuse to launch because
     *  no file named {@code jre8u392} existed). Pointing at the
     *  executable directly avoids that mis-detection on both launcher
     *  generations: the modern launcher uses the path as-is, the legacy
     *  one looks for {@code <javaDir>/bin/<exe>} but our path also
     *  resolves correctly through that lookup since it's already the
     *  executable.
     *
     *  <p>Returns {@code null} when no matching install is found.
     *  Read-only; never triggers a download or verification.</p> */
    private static String findInstalledRuntimeBaseDir( String component )
    {
        if ( component == null || component.isBlank() ) return null;
        try {
            Path componentRoot = Paths.get(
                    com.micatechnologies.minecraft.launcher.files.LocalPathManager
                            .getLauncherRuntimeFolderPath(),
                    component );
            if ( !Files.isDirectory( componentRoot ) ) {
                return null;
            }
            String javaExeName = org.apache.commons.lang3.SystemUtils.IS_OS_WINDOWS
                    ? "javaw.exe" : "java";
            try ( java.util.stream.Stream< Path > children = Files.list( componentRoot ) ) {
                java.util.Optional< Path > match = children
                        .filter( Files::isDirectory )
                        .map( p -> p.resolve( "bin" ).resolve( javaExeName ) )
                        .filter( Files::isRegularFile )
                        .findFirst();
                if ( match.isPresent() ) {
                    return match.get().toAbsolutePath().toString();
                }
            }
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.officialExporter.runtimeBaseDirFailed",
                                             component, e.getMessage() ) );
        }
        return null;
    }

    /**
     * Encodes the pack's {@code logo.png} as a 64×64 PNG {@code data:} URI for
     * use as the exported Mojang launcher profile's icon. Returns {@code null}
     * (caller falls back to a default icon) when no logo exists or encoding fails.
     *
     * @param pack the pack whose logo to encode
     *
     * @return a {@code data:image/png;base64,...} URI, or {@code null} on failure
     */
    private static String encodePackLogoAsIcon( GameModPack pack )
    {
        try {
            // Pack logo lives in metadata-folder/<pack>/logo.png typically.
            // GameModPackEnvironment exposes the resolved local path.
            String installFolder = pack.getPackRootFolder();
            if ( installFolder == null ) return null;
            Path logo = Paths.get( installFolder, "logo.png" );
            if ( !Files.isRegularFile( logo ) ) return null;
            BufferedImage src = com.micatechnologies.minecraft.launcher.utilities.ImageFormatUtilities.readBounded( logo.toFile() );
            if ( src == null ) return null;
            BufferedImage resized = new BufferedImage( 64, 64, BufferedImage.TYPE_INT_ARGB );
            Graphics2D g = resized.createGraphics();
            g.setRenderingHint( RenderingHints.KEY_INTERPOLATION,
                                RenderingHints.VALUE_INTERPOLATION_BICUBIC );
            g.drawImage( src, 0, 0, 64, 64, null );
            g.dispose();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write( resized, "PNG", bos );
            return "data:image/png;base64,"
                    + Base64.getEncoder().encodeToString( bos.toByteArray() );
        }
        catch ( Exception e ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.officialExporter.encodeIconFailed", e.getMessage() ) );
            return null;
        }
    }

    // ====================================================================
    // launcher_profiles.json IO — atomic write mirrors ConfigStore's
    // discipline so a crash mid-export can't trash the Mojang launcher's
    // own state.
    // ====================================================================

    private static JsonObject readProfilesJson( Path file ) throws IOException
    {
        String text = Files.readString( file, StandardCharsets.UTF_8 );
        JsonObject obj = JSONUtilities.stringToObject( text );
        return obj != null ? obj : new JsonObject();
    }

    /**
     * Atomically writes the (merged) {@code launcher_profiles.json} to
     * {@code target}, mirroring ConfigStore's write discipline so a crash
     * mid-export can't corrupt the Mojang launcher's own state.
     *
     * @param target the {@code launcher_profiles.json} path to write
     * @param json   the merged profiles object to serialize
     *
     * @throws IOException if the write fails
     */
    private static void atomicWriteProfilesJson( Path target, JsonObject json ) throws IOException
    {
        // Preserve the user's existing keys we don't touch (settings,
        // authenticationDatabase, etc.) by re-serialising the merged object
        // through pretty-printed Gson.
        String payload = new com.google.gson.GsonBuilder()
                .setPrettyPrinting()
                .disableHtmlEscaping()
                .create()
                .toJson( json );
        byte[] bytes = payload.getBytes( StandardCharsets.UTF_8 );

        Path tmp = target.resolveSibling( target.getFileName() + ".tmp" );
        try ( FileChannel ch = FileChannel.open( tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE ) ) {
            ByteBuffer buf = ByteBuffer.wrap( bytes );
            while ( buf.hasRemaining() ) ch.write( buf );
            ch.force( true );
        }
        try {
            Files.move( tmp, target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING );
        }
        catch ( AtomicMoveNotSupportedException atomicEx ) {
            Logger.logWarningSilent( LocalizationManager.get( "log.officialExporter.atomicMoveUnsupported" ) );
            Files.move( tmp, target, StandardCopyOption.REPLACE_EXISTING );
        }
    }
}
