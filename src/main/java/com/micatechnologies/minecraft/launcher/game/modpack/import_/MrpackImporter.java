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

package com.micatechnologies.minecraft.launcher.game.modpack.import_;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.LocalPathManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.utilities.HashUtilities;
import com.micatechnologies.minecraft.launcher.utilities.JSONUtilities;
import com.micatechnologies.minecraft.launcher.utilities.NetworkUtilities;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * End-to-end Modrinth {@code .mrpack} → Mica-format manifest pipeline.
 *
 * <p>The import preview path hands this class the URL of the primary
 * {@code .mrpack} file. From there:</p>
 * <ol>
 *   <li>Download the {@code .mrpack} to a temp file (bounded fetch).</li>
 *   <li>Open as a ZIP archive and extract {@code modrinth.index.json}.</li>
 *   <li>Parse it into a {@link ModrinthIndex}.</li>
 *   <li>Verify the mod loader is supported (Forge only for v1 — Fabric /
 *       NeoForge / Quilt return a clear failure that the GUI surfaces).</li>
 *   <li>Translate every file entry into a Mica-format manifest section
 *       (packMods / packConfigs / packResourcePacks / packShaderPacks
 *       depending on the {@code path} prefix).</li>
 *   <li>Derive the Forge installer URL from the dependencies block and
 *       fetch + hash it so the manifest carries both
 *       {@code packForgeURL} and {@code packForgeHash}.</li>
 *   <li>Write the resulting Mica manifest to
 *       {@code <launcher>/imported-manifests/<slug>-<versionId>.json}.</li>
 *   <li>Return the local {@code file://} URL so the caller can hand it
 *       to {@code GameModPackManager.installModPackByURL} and reuse the
 *       launcher's normal install pipeline.</li>
 * </ol>
 *
 * <p>Note: the {@code overrides/} folder inside the {@code .mrpack} — used
 * for config files, resource packs, etc. that aren't fetched from CDN URLs
 * — is currently NOT extracted to the pack root. v1 ships with mod-list
 * translation only; the overrides handoff to the launcher's pack-folder
 * lifecycle is a follow-up. Most packs work without overrides on first
 * launch; users may need to manually copy any config tweaks they want.</p>
 *
 * @since 2026.3
 */
public final class MrpackImporter
{
    /** Hard cap on the .mrpack download size. Real-world packs are typically
     *  1–20 MB (it's just the index + overrides; the mod jars live on
     *  separate CDN URLs). 200 MB is comfortable overhead headroom without
     *  letting a hostile or malformed response OOM the launcher. */
    private static final long MAX_MRPACK_BYTES = 200L * 1024 * 1024;

    /** Subdirectory under the launcher config dir where translated Mica
     *  manifests for imported modpacks live. Separate from
     *  {@code manifest_cache} (which holds copies of remote manifests for
     *  offline use) since these ARE the canonical source — there's no
     *  remote URL to revalidate against. */
    public static final String IMPORTED_MANIFESTS_DIR = "imported-manifests";

    /** Mod loaders the launcher's existing pack pipeline understands. v1
     *  imports Forge only; the others surface as an explicit failure so
     *  users don't get a confusing partial install. */
    private static final java.util.Set< String > SUPPORTED_LOADERS =
            java.util.Set.of( "forge", "neoforge", "fabric-loader" );

    /**
     * Private no-op constructor — this is a static-only utility class and is
     * never instantiated.
     *
     * @since 2026.3
     */
    private MrpackImporter() { /* static-only */ }

    /**
     * Outcome of an import attempt. {@code localManifestUrl} is the
     * {@code file://...} URL the caller hands to
     * {@code installModPackByURL}; {@code index} is the parsed Modrinth
     * index for the confirmation-dialog mod-list display.
     *
     * @param localManifestUrl the {@code file://...} URL of the written
     *                         Mica manifest, ready for the install pipeline
     * @param index            the parsed Modrinth index for confirmation-dialog
     *                         display
     * @param modCount         the number of files translated into the
     *                         {@code mods/} section
     * @since 2026.3
     */
    public record Result( String localManifestUrl, ModrinthIndex index, int modCount )
    {
    }

    /**
     * Thrown when the import can't proceed for a user-meaningful reason
     * (unsupported loader, bad file, network failure during download).
     * The GUI catches this and surfaces {@link #getMessage} in the failure
     * notification — keep the wording user-readable.
     *
     * @since 2026.3
     */
    public static final class ImportException extends Exception
    {
        /**
         * Creates an import exception with a user-readable message.
         *
         * @param message the user-facing failure description
         * @since 2026.3
         */
        public ImportException( String message ) { super( message ); }

        /**
         * Creates an import exception with a user-readable message and an
         * underlying cause.
         *
         * @param message the user-facing failure description
         * @param cause   the underlying cause of the failure
         * @since 2026.3
         */
        public ImportException( String message, Throwable cause ) { super( message, cause ); }
    }

    // ===== entry point =====

    /**
     * Runs the full download + parse + translate pipeline. Synchronous;
     * caller is expected to invoke this off the FX thread.
     *
     * @param mrpackDownloadUrl  CDN URL of the {@code .mrpack} archive
     *                           (typically from Modrinth's
     *                           {@code v2/version/{id}} response)
     * @param projectSlug        Modrinth slug, used for the local manifest
     *                           filename so subsequent imports of the same
     *                           pack overwrite cleanly
     * @param iconUrl            Optional Modrinth-hosted project icon URL; when
     *                           {@code null} the imported manifest falls back
     *                           to the bundled-default logo
     * @return the import {@link Result} carrying the local {@code file://}
     *         manifest URL, the parsed index, and the mod count
     * @throws ImportException if the URL is missing/blank, the archive isn't a
     *                         valid Modrinth pack, the loader is unsupported,
     *                         the Minecraft version is missing, or any
     *                         download / parse / write step fails
     * @since 2026.3
     */
    public static Result importMrpack( String mrpackDownloadUrl, String projectSlug, String iconUrl ) throws ImportException
    {
        if ( mrpackDownloadUrl == null || mrpackDownloadUrl.isBlank() ) {
            throw new ImportException( LocalizationManager.get( "mrpackImporter.error.noUrl" ) );
        }

        Path tempMrpack = null;
        try {
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.starting", projectSlug, mrpackDownloadUrl ) );

            // (1) Download the .mrpack to a temp file.
            Logger.logStd( LocalizationManager.get( "log.mrpackImporter.downloading" ) );
            tempMrpack = downloadMrpack( mrpackDownloadUrl );
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.downloaded", tempMrpack.toString(), tempMrpack.toFile().length() ) );

            // (2) Open as ZIP + (3) parse modrinth.index.json.
            Logger.logStd( LocalizationManager.get( "log.mrpackImporter.parsing" ) );
            ModrinthIndex index = parseIndex( tempMrpack );
            if ( index == null ) {
                throw new ImportException( LocalizationManager.get( "mrpackImporter.error.notMrpack" ) );
            }
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.parsed", index.name, index.versionId,
                                   ( index.files == null ? 0 : index.files.size() ) ) );

            // (4) Loader check — refuse anything other than Forge for v1.
            String loader = pickLoader( index );
            if ( loader == null ) {
                Logger.logStd( LocalizationManager.format( "log.mrpackImporter.unsupportedLoader",
                                       String.valueOf( index.dependencies ) ) );
                throw new ImportException( LocalizationManager.get( "mrpackImporter.error.unsupportedLoader" ) );
            }
            String loaderVersion = index.dependencies.get( loader );
            String mcVersion = index.dependencies.get( "minecraft" );
            if ( mcVersion == null || mcVersion.isBlank() ) {
                throw new ImportException( LocalizationManager.get( "mrpackImporter.error.noMcVersion" ) );
            }
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.target", mcVersion, loader, loaderVersion ) );

            // (5) + (6) Build Mica manifest JSON.
            Logger.logStd( LocalizationManager.get( "log.mrpackImporter.buildingManifest" ) );
            JsonObject manifest = buildMicaManifest( index, mcVersion, loaderVersion, loader, iconUrl );
            Logger.logStd( LocalizationManager.get( "log.mrpackImporter.manifestBuilt" ) );

            // (7) Write the manifest to disk.
            Path manifestPath = writeManifestToDisk( manifest, projectSlug, index.versionId );
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.wroteManifest", manifestPath.toString() ) );

            // (8) Return the file URL.
            String fileUrl = manifestPath.toUri().toString();
            int modCount = countMods( index );
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.success", modCount, fileUrl ) );
            return new Result( fileUrl, index, modCount );
        }
        catch ( ImportException e ) {
            throw e;
        }
        catch ( Throwable t ) {
            throw new ImportException( LocalizationManager.format( "mrpackImporter.error.failed",
                                                                   t.getClass().getSimpleName(),
                                                                   String.valueOf( t.getMessage() ) ), t );
        }
        finally {
            if ( tempMrpack != null ) {
                try { Files.deleteIfExists( tempMrpack ); } catch ( IOException ignored ) {}
            }
        }
    }

    // ===== stages =====

    /** Streams the {@code .mrpack} into a temp file alongside the launcher
     *  config dir. Bounded to {@link #MAX_MRPACK_BYTES} so a hostile or
     *  malformed CDN response can't OOM the launcher.
     *
     *  @param url the CDN URL of the {@code .mrpack} archive
     *  @return the temp file the archive was streamed into
     *  @throws ImportException if the download fails or exceeds the byte cap */
    private static Path downloadMrpack( String url ) throws ImportException
    {
        Path dest = null;
        try {
            dest = Files.createTempFile( "mica-mrpack-", ".mrpack" );
            // Bounded, https-only, proxy-aware and with timeouts: the copy aborts as soon as the
            // body passes the cap rather than streaming it all to disk first, and the helper
            // deletes the partial file on any failure.
            NetworkUtilities.downloadFileFromURLBounded( new URL( url ), dest.toFile(), MAX_MRPACK_BYTES );
            return dest;
        }
        catch ( IOException e ) {
            if ( dest != null ) {
                try { Files.deleteIfExists( dest ); } catch ( IOException ignored ) { }
            }
            throw new ImportException( LocalizationManager.format( "mrpackImporter.error.downloadFailed",
                                                                   String.valueOf( e.getMessage() ) ), e );
        }
    }

    /** Opens the {@code .mrpack} as a ZIP, locates
     *  {@code modrinth.index.json}, parses it with Gson.
     *
     *  @param mrpack the downloaded {@code .mrpack} archive on disk
     *  @return the parsed index (with a non-null {@code files} list), or
     *          {@code null} when the archive contains no
     *          {@code modrinth.index.json}
     *  @throws ImportException if the archive can't be read */
    private static ModrinthIndex parseIndex( Path mrpack ) throws ImportException
    {
        try ( ZipFile zip = new ZipFile( mrpack.toFile() ) ) {
            ZipEntry entry = zip.getEntry( "modrinth.index.json" );
            if ( entry == null ) return null;
            try ( InputStream is = zip.getInputStream( entry ) ) {
                String body = new String( BoundedZipExtraction.readCapped( is, BoundedZipExtraction.MAX_TEXT_BYTES ), StandardCharsets.UTF_8 );
                ModrinthIndex parsed = JSONUtilities.getGson().fromJson( body, ModrinthIndex.class );
                if ( parsed != null && parsed.files == null ) parsed.files = new ArrayList<>();
                return parsed;
            }
        }
        catch ( IOException e ) {
            throw new ImportException( LocalizationManager.format( "mrpackImporter.error.readIndexFailed",
                                                                   String.valueOf( e.getMessage() ) ), e );
        }
    }

    /** Returns the first dependency key that names a supported mod loader,
     *  or {@code null} when the pack uses an unsupported loader.
     *
     *  @param index the parsed Modrinth index
     *  @return the matching dependency key (e.g. {@code "forge"}), or
     *          {@code null} if none of the pack's loaders are supported */
    private static String pickLoader( ModrinthIndex index )
    {
        if ( index == null || index.dependencies == null ) return null;
        for ( String key : index.dependencies.keySet() ) {
            if ( SUPPORTED_LOADERS.contains( key ) ) return key;
        }
        return null;
    }

    /** Translates the parsed Modrinth index into a Mica-format manifest
     *  JsonObject. Files under {@code mods/} become packMods; everything
     *  else (config, resourcepacks, shaderpacks) goes into the matching
     *  Mica section. The Forge installer URL is derived from the loader
     *  version + Minecraft version; its SHA-1 is computed by downloading
     *  the installer here so the manifest the launcher consumes is
     *  fully self-contained.
     *
     *  @param index          the parsed Modrinth index to translate
     *  @param mcVersion      the target Minecraft version
     *  @param forgeVersion   the loader version (Forge / NeoForge / Fabric)
     *  @param forgeLoaderKey the Modrinth dependency key identifying the loader
     *  @param iconUrl        optional Modrinth project icon URL, or {@code null}
     *  @return the assembled Mica-format manifest as a {@link JsonObject}
     *  @throws ImportException if the loader installer can't be fetched to
     *                         compute its hash */
    private static JsonObject buildMicaManifest( ModrinthIndex index,
                                                  String mcVersion,
                                                  String forgeVersion,
                                                  String forgeLoaderKey,
                                                  String iconUrl ) throws ImportException
    {
        JsonObject manifest = new JsonObject();
        // Pack-level metadata. Names match the Mica manifest schema 1:1 so
        // GSON deserializes back cleanly when the launcher loads the file.
        String packName = ( index.name != null && !index.name.isBlank() )
                ? index.name : "Imported Modrinth Pack";
        manifest.addProperty( "packName", packName );
        // Pack authors often cosmetically prefix the version with a "v" (e.g.
        // "v43", "V2.1.0"); the launcher always prepends its own "v" when
        // rendering versions in the UI, so leaving an author-supplied "v" in
        // place would produce "vv43" on cards. Strip a single leading v/V
        // when followed by a digit so we don't accidentally maul versions
        // that legitimately start with the letter (e.g. "vintage-1.0").
        manifest.addProperty( "packVersion", normalizeImportedVersion( index.versionId ) );
        manifest.addProperty( "packURL", "https://modrinth.com/" );
        manifest.addProperty( "packMinRAMGB", "4" );
        // Eagerly stage the Modrinth-hosted project icon into the launcher's
        // shared metadata folder under its content-addressed <sha1>.png slot.
        // Doing the download here — synchronously, while the import flow is
        // already running with user-visible progress — guarantees the icon
        // file exists on disk by the time the imported manifest is written,
        // and emitting packLogoSha1 alongside packLogoURL means the
        // launcher's cacheImages() lands on the SHA-1 fast path on every
        // subsequent load (no re-fetch, no transient-blank window on cold
        // start). When Modrinth returns no icon, or the fetch fails, the
        // manifest falls back to the bundled default URL with no SHA-1, and
        // the card renders the launcher logo from the classpath resource.
        String logoUrl;
        String logoSha1 = stageImportedLogo( iconUrl );
        if ( logoSha1 != null ) {
            logoUrl = iconUrl;
            manifest.addProperty( "packLogoSha1", logoSha1 );
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.stagedIcon", logoSha1 ) );
        }
        else {
            logoUrl = com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MODPACK_DEFAULT_LOGO_URL;
            Logger.logStd( LocalizationManager.format( "log.mrpackImporter.noIconStaged", String.valueOf( iconUrl ) ) );
        }
        manifest.addProperty( "packLogoURL", logoUrl );
        manifest.addProperty( "packBackgroundURL",
                              com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MODPACK_DEFAULT_BG_URL );

        // Modloader installer / profile. URL construction is loader-
        // specific (Forge / NeoForge / Fabric each have their own maven
        // or meta-service pattern). The launcher's manifest schema
        // supports all three via packModLoader{,URL,Hash}; the legacy
        // packForge{URL,Hash} fields are no longer the source of truth
        // and are written empty for forward compatibility with pack
        // authors who hand-edit the imported manifest.
        String loaderType = loaderKeyToType( forgeLoaderKey );
        String installerUrl = buildLoaderInstallerUrl( loaderType, mcVersion, forgeVersion );
        String installerHash;
        if ( "fabric".equals( loaderType ) ) {
            // Fabric's meta service serves a dynamically-generated
            // profile JSON; no stable SHA-1 to pin.
            installerHash = "";
        }
        else {
            installerHash = computeForgeInstallerSha1( installerUrl );
            if ( installerHash == null ) {
                throw new ImportException( LocalizationManager.format( "mrpackImporter.error.installerFetchFailed",
                                                                       loaderType, installerUrl ) );
            }
        }
        manifest.addProperty( "packModLoader", loaderType );
        manifest.addProperty( "packModLoaderURL", installerUrl );
        manifest.addProperty( "packModLoaderHash", installerHash );
        // Empty legacy fields — the launcher's back-compat path
        // (getModLoaderURL falls back to packForgeURL when the new
        // field is absent) means we don't need to populate them, but
        // we emit them empty so a future schema migration that drops
        // the new fields can still parse the imported manifest.
        manifest.addProperty( "packForgeURL", "" );
        manifest.addProperty( "packForgeHash", "" );

        // Empty scan-exclusions list — pack authors can edit the local file
        // if they want to whitelist anything specific. Acknowledgements
        // similarly empty by default.
        manifest.add( "packScanExclusions", new JsonArray() );
        manifest.add( "packScanAcknowledgements", new JsonArray() );

        // File translation. Each .mrpack file becomes a packMod /
        // packConfig / packResourcePack / packShaderPack depending on
        // the path prefix. Mica's schema sorts files into separate
        // top-level arrays for these, vs Modrinth's single flat list.
        JsonArray packMods         = new JsonArray();
        JsonArray packConfigs      = new JsonArray();
        JsonArray packResourcePacks = new JsonArray();
        JsonArray packShaderPacks  = new JsonArray();

        for ( ModrinthIndex.File f : index.files ) {
            if ( f == null || f.path == null || f.downloads == null || f.downloads.isEmpty() ) continue;
            // Drop files whose env is "unsupported" on the client. The
            // launcher is a client-side tool; server-only files have no
            // home on disk under our install layout.
            if ( f.env != null && "unsupported".equalsIgnoreCase( f.env.client ) ) continue;

            String entryPath = f.path.replace( '\\', '/' );
            String filename = filenameOf( entryPath );
            String url = f.downloads.get( 0 );
            String sha1 = ( f.hashes != null ) ? f.hashes.sha1 : null;
            if ( sha1 == null || sha1.isBlank() ) {
                // Mica's pack pipeline requires SHA-1 for verification. Skip
                // any file Modrinth didn't ship a sha1 for — exceedingly rare
                // (their CDN always exposes both sha1 + sha512).
                Logger.logWarningSilent( LocalizationManager.format( "log.mrpackImporter.skipNoSha1", entryPath ) );
                continue;
            }
            boolean clientReq = true;
            boolean serverReq = f.env != null && "required".equalsIgnoreCase( f.env.server );

            JsonObject node = new JsonObject();
            node.addProperty( "name", filename );
            node.addProperty( "remote", url );
            node.addProperty( "local", filename );
            node.addProperty( "sha1", sha1 );
            node.addProperty( "clientReq", clientReq );
            node.addProperty( "serverReq", serverReq );

            // The import confirmation lists files by this same target, so what it shows is what
            // gets installed.
            switch ( targetOf( entryPath ) ) {
                case CONFIG -> packConfigs.add( node );
                case RESOURCE_PACKS -> packResourcePacks.add( node );
                case SHADER_PACKS -> packShaderPacks.add( node );
                default -> packMods.add( node );
            }
        }

        manifest.add( "packMods", packMods );
        manifest.add( "packConfigs", packConfigs );
        manifest.add( "packResourcePacks", packResourcePacks );
        manifest.add( "packShaderPacks", packShaderPacks );
        manifest.add( "packInitialFiles", new JsonArray() );

        return manifest;
    }

    /** Pings the Forge Maven coordinate that the version implies, then
     *  computes a SHA-1 of the downloaded installer. Returns the hex hash
     *  on success, or {@code null} on any error (which the caller surfaces
     *  as a user-readable import failure).
     *
     *  @param installerUrl the loader installer JAR URL to fetch and hash
     *  @return the hex-encoded SHA-1 of the installer, or {@code null} on any
     *          download / hash failure */
    private static String computeForgeInstallerSha1( String installerUrl )
    {
        try {
            Path tempInstaller = Files.createTempFile( "mica-forge-installer-", ".jar" );
            try {
                // Through the shared download core: timeouts, proxy, retries and the stall watchdog.
                // A bare URL.openStream had none of those and could hang the import forever.
                NetworkUtilities.downloadFileFromURL( new URL( installerUrl ), tempInstaller.toFile() );
                return HashUtilities.getFileSHA1( tempInstaller.toFile() );
            }
            finally {
                Files.deleteIfExists( tempInstaller );
            }
        }
        catch ( Throwable t ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.mrpackImporter.forgeHashFailed",
                                             installerUrl, t.getMessage() ) );
            return null;
        }
    }

    /** Downloads the Modrinth-hosted project icon (when available) into the
     *  launcher's shared metadata folder under {@code <sha1>.png}, mirroring
     *  the on-disk layout {@code GameModPackEnvironment#cacheImages} would
     *  produce on first load. Returning the hex SHA-1 lets the importer
     *  emit {@code packLogoSha1} in the manifest, which short-circuits the
     *  launcher's image-cache step to the SHA-1 fast path and avoids the
     *  cold-start "blank logo" window we were seeing when imported packs
     *  hadn't yet been through a successful cacheImages run.
     *
     *  Modrinth's upload pipeline transcodes most project icons to WebP for
     *  CDN efficiency, but JavaFX 26's {@code Image} class only natively
     *  decodes BMP / GIF / JPEG / PNG. The TwelveMonkeys imageio-webp
     *  plugin on the classpath gives {@code ImageIO} a WebP reader, so
     *  {@link ImageFormatUtilities#ensureJavaFxDecodable} can transcode
     *  WebP to PNG in place before we hash + stage the file. The SHA-1 is
     *  computed on the post-transcode PNG bytes so the runtime's image
     *  cache finds the same file we wrote.
     *
     *  Returns {@code null} (rather than throwing) on any failure — no
     *  iconUrl, non-https URL, network error, hash failure, unsupported
     *  format. Callers are expected to fall back to the bundled-default
     *  logo URL in that case.
     *
     *  @param iconUrl the Modrinth-hosted project icon URL, or {@code null}
     *  @return the hex-encoded SHA-1 of the staged PNG, or {@code null} on any
     *          failure (no URL, non-http(s), download / decode / hash error) */
    private static String stageImportedLogo( String iconUrl )
    {
        if ( iconUrl == null || iconUrl.isBlank() ) return null;
        // Only http(s) icons are safe to fetch from a third-party manifest —
        // the launcher's later requireHttps check would reject anything else
        // anyway, but we screen here to avoid wasting a download attempt on
        // a clearly-broken URL.
        String lower = iconUrl.toLowerCase( java.util.Locale.ROOT );
        if ( !lower.startsWith( "https://" ) && !lower.startsWith( "http://" ) ) return null;

        Path tempIcon = null;
        try {
            tempIcon = Files.createTempFile( "mica-imported-logo-", ".png" );
            File tempFile = tempIcon.toFile();
            NetworkUtilities.downloadFileFromURL( new URL( iconUrl ), tempFile );

            // Transcode WebP / anything-non-JavaFX-native to PNG in place.
            // No-op when the bytes are already PNG / JPEG / GIF / BMP.
            if ( !com.micatechnologies.minecraft.launcher.utilities.ImageFormatUtilities
                    .ensureJavaFxDecodable( tempFile ) ) {
                Logger.logStd( LocalizationManager.format( "log.mrpackImporter.iconUndecodable", iconUrl ) );
                return null;
            }

            String sha1 = HashUtilities.getFileSHA1( tempFile );
            if ( sha1 == null || sha1.isBlank() ) return null;

            // Mirror the destination GameModPackEnvironment#computedImageFile
            // produces — <metadata>/<sha1>.png — so the launcher's
            // packLogoSha1 fast path finds the file we just wrote without
            // any path translation.
            Path metadataDir = Path.of( LocalPathManager.getLauncherMetadataFolderPath() );
            Files.createDirectories( metadataDir );
            Path dest = metadataDir.resolve( sha1 + ".png" );
            if ( !Files.exists( dest ) ) {
                Files.move( tempIcon, dest, StandardCopyOption.REPLACE_EXISTING );
                tempIcon = null; // ownership transferred — skip the finally-block delete
            }
            return sha1;
        }
        catch ( Throwable t ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.mrpackImporter.stageLogoFailed",
                                             iconUrl, t.getClass().getSimpleName(), t.getMessage() ) );
            return null;
        }
        finally {
            if ( tempIcon != null ) {
                try { Files.deleteIfExists( tempIcon ); } catch ( IOException ignored ) {}
            }
        }
    }

    /** Builds the Forge Maven URL for the given MC + Forge version pair.
     *  Mojang and Forge both publish under this stable Maven coordinate
     *  shape, so this is a deterministic construction.
     *
     *  @param mcVersion    the target Minecraft version
     *  @param forgeVersion the target Forge version
     *  @return the Forge installer JAR URL on Forge's Maven */
    private static String buildForgeInstallerUrl( String mcVersion, String forgeVersion )
    {
        return String.format(
                "https://maven.minecraftforge.net/net/minecraftforge/forge/%s-%s/forge-%s-%s-installer.jar",
                mcVersion, forgeVersion, mcVersion, forgeVersion );
    }

    /** Maps a Modrinth {@code dependencies} key to the Mica manifest's
     *  {@code packModLoader} value. The mrpack keys for the three
     *  loaders we currently import: {@code forge}, {@code neoforge},
     *  {@code fabric-loader}.
     *
     *  @param loaderKey the Modrinth dependency key (may be {@code null})
     *  @return the Mica {@code packModLoader} value ({@code "forge"},
     *          {@code "neoforge"}, or {@code "fabric"}); defaults to
     *          {@code "forge"} for unrecognized keys */
    private static String loaderKeyToType( String loaderKey )
    {
        return switch ( loaderKey == null ? "" : loaderKey ) {
            case "neoforge"      -> "neoforge";
            case "fabric-loader" -> "fabric";
            default              -> "forge";
        };
    }

    /** Build the installer / profile URL for the requested loader.
     *  Forge / NeoForge return an installer-jar URL on the loader's
     *  Maven; Fabric returns the meta service's profile-JSON endpoint.
     *
     *  @param loaderType    the Mica loader type ({@code "forge"} /
     *                       {@code "neoforge"} / {@code "fabric"})
     *  @param mcVersion     the target Minecraft version
     *  @param loaderVersion the target loader version
     *  @return the installer JAR URL (Forge / NeoForge) or profile-JSON URL
     *          (Fabric) for the requested loader */
    private static String buildLoaderInstallerUrl( String loaderType,
                                                     String mcVersion,
                                                     String loaderVersion )
    {
        return switch ( loaderType ) {
            case "neoforge" -> String.format(
                    "https://maven.neoforged.net/releases/net/neoforged/neoforge/%s/neoforge-%s-installer.jar",
                    loaderVersion, loaderVersion );
            case "fabric" -> String.format(
                    "https://meta.fabricmc.net/v2/versions/loader/%s/%s/profile/json",
                    mcVersion, loaderVersion );
            default -> buildForgeInstallerUrl( mcVersion, loaderVersion );
        };
    }

    /** Writes the Mica-format manifest into {@code <config>/imported-manifests/}
     *  with a filename that's stable per (slug, version-id) so re-imports of
     *  the same pack overwrite cleanly.
     *
     *  @param manifest  the assembled Mica-format manifest to persist
     *  @param slug      the Modrinth project slug (sanitized into the filename)
     *  @param versionId the pack version ID (sanitized into the filename)
     *  @return the path the manifest was written to
     *  @throws ImportException if the manifest can't be written to disk */
    private static Path writeManifestToDisk( JsonObject manifest, String slug, String versionId ) throws ImportException
    {
        try {
            Path dir = Path.of( LocalPathManager.getLauncherConfigFolderPath(), IMPORTED_MANIFESTS_DIR );
            Files.createDirectories( dir );
            String safeSlug = sanitize( slug, "imported" );
            String safeVersion = sanitize( versionId, "unknown" );
            Path manifestPath = dir.resolve( "modrinth-" + safeSlug + "-" + safeVersion + ".json" );
            Files.writeString( manifestPath, JSONUtilities.getGson().toJson( manifest ),
                                StandardCharsets.UTF_8 );
            return manifestPath;
        }
        catch ( IOException e ) {
            throw new ImportException( LocalizationManager.format( "mrpackImporter.error.writeManifestFailed",
                                                                   String.valueOf( e.getMessage() ) ), e );
        }
    }

    /** Cleans the version string pulled from {@code modrinth.index.json}'s
     *  {@code versionId} field before writing it to {@code packVersion}.
     *  Pack authors frequently prefix a cosmetic "v"/"V" ("v43", "V2.1.0",
     *  etc.) but the launcher's card UI prepends its own "v" at render time,
     *  so leaving the prefix in produces "vv43". The strip is only applied
     *  when the next character is a digit so we don't damage versions that
     *  genuinely start with the letter v (think "vintage-1.0"). Empty /
     *  null inputs degrade to "1.0.0" — same as the historical behavior.
     *
     *  @param raw the raw {@code versionId} string from the Modrinth index
     *  @return the normalized version string, or {@code "1.0.0"} when the input
     *          is null / blank */
    static String normalizeImportedVersion( String raw )
    {
        if ( raw == null || raw.isBlank() ) return "1.0.0";
        String trimmed = raw.trim();
        if ( trimmed.length() >= 2
                && ( trimmed.charAt( 0 ) == 'v' || trimmed.charAt( 0 ) == 'V' )
                && Character.isDigit( trimmed.charAt( 1 ) ) ) {
            return trimmed.substring( 1 );
        }
        return trimmed;
    }

    /** Quick path-component sanitizer. Filenames inside imported-manifests/
     *  must be safe across Windows/macOS/Linux.
     *
     *  @param raw      the raw string to sanitize into a filename component
     *  @param fallback the value to return when {@code raw} is null / blank /
     *                  reduces to empty after sanitizing
     *  @return a filename-safe string */
    private static String sanitize( String raw, String fallback )
    {
        if ( raw == null || raw.isBlank() ) return fallback;
        String s = raw.replaceAll( "[^a-zA-Z0-9._-]", "_" );
        return s.isEmpty() ? fallback : s;
    }

    /** Where an index file is installed. A path with none of the known folder prefixes is
     *  installed as a mod (most alternative layouts mean that), and is listed as one. */
    public enum Target
    {
        MODS, CONFIG, RESOURCE_PACKS, SHADER_PACKS
    }

    /**
     * The index path in the form it is classified by: forward slashes, without leading
     * {@code ./} or {@code /} segments.
     *
     * @param path an index file's path
     *
     * @return the normalised path, or {@code ""} for {@code null}
     *
     * @since 2026.12
     */
    public static String normalizePath( String path )
    {
        if ( path == null ) return "";
        String p = path.replace( '\\', '/' );
        while ( p.startsWith( "./" ) || p.startsWith( "/" ) ) {
            p = p.startsWith( "./" ) ? p.substring( 2 ) : p.substring( 1 );
        }
        return p;
    }

    /**
     * Where an index file with this path is installed.
     *
     * @param path the file's path in the index
     *
     * @return its target folder
     *
     * @since 2026.12
     */
    public static Target targetOf( String path )
    {
        String lower = normalizePath( path ).toLowerCase( java.util.Locale.ROOT );
        if ( lower.startsWith( "config/" ) ) return Target.CONFIG;
        if ( lower.startsWith( "resourcepacks/" ) ) return Target.RESOURCE_PACKS;
        if ( lower.startsWith( "shaderpacks/" ) ) return Target.SHADER_PACKS;
        return Target.MODS;
    }

    /**
     * Whether the importer installs this index file at all: it has a path, a download and a
     * SHA-1, and is not marked unsupported on the client.
     *
     * @param f an index file
     *
     * @return {@code true} when it is installed
     *
     * @since 2026.12
     */
    public static boolean isInstalled( ModrinthIndex.File f )
    {
        return f != null && f.path != null && f.downloads != null && !f.downloads.isEmpty()
                && !( f.env != null && "unsupported".equalsIgnoreCase( f.env.client ) )
                && f.hashes != null && f.hashes.sha1 != null && !f.hashes.sha1.isBlank();
    }

    /**
     * The name a file is installed under: the last segment of its path.
     *
     * @param path the file's path in the index
     *
     * @return the file name
     *
     * @since 2026.12
     */
    public static String installedName( String path )
    {
        return filenameOf( normalizePath( path ) );
    }

    /** Extracts the trailing filename component from a forward-slash path.
     *
     *  @param path a pack-root-relative path (may be {@code null})
     *  @return the substring after the last {@code '/'}, the whole string when
     *          there is no slash, or {@code null} when {@code path} is null */
    private static String filenameOf( String path )
    {
        if ( path == null ) return null;
        int slash = path.lastIndexOf( '/' );
        return slash < 0 ? path : path.substring( slash + 1 );
    }

    /** Counts the index files that live under the {@code mods/} prefix.
     *
     *  @param index the parsed Modrinth index (may be {@code null})
     *  @return the number of bundled files whose path starts with
     *          {@code mods/} */
    private static int countMods( ModrinthIndex index )
    {
        int count = 0;
        if ( index == null || index.files == null ) return 0;
        for ( ModrinthIndex.File f : index.files ) {
            if ( isInstalled( f ) && targetOf( f.path ) == Target.MODS ) {
                count++;
            }
        }
        return count;
    }
}
