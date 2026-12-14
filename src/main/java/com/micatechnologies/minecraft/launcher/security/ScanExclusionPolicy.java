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

package com.micatechnologies.minecraft.launcher.security;

import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Policy gate for modpack-manifest-supplied security-scan exclusions
 * ({@code packScanExclusions}). The exclusion list is attacker-controllable —
 * it deserializes straight from the modpack JSON — and both scan passes
 * (the Nekodetector pass and the {@link SupplementalScanner} heuristics)
 * honor it by skipping matching subtrees. Without this gate, a malicious
 * pack could declare {@code "packScanExclusions": ["mods"]} (or {@code "."})
 * and exempt exactly the folders pack-shipped malware lives in from the
 * launcher's primary malware defense.
 *
 * <p>The policy rejects any exclusion that covers the pack root, contains a
 * path-traversal segment, or whose first path segment is one of the
 * {@linkplain #PROTECTED_ROOTS protected content roots}. Exclusions under
 * launcher-controlled, hash-verified trees ({@code libraries/}, {@code bin/},
 * {@code runtime/}) and pack-custom folders remain allowed — the legitimate
 * use case for the manifest field is silencing false positives on bundled
 * tooling, not exempting mod content.</p>
 *
 * <p>Complementary to (not a replacement for) {@code SupplementalScanner}'s
 * {@code BUILT_IN_EXCLUSIONS}, which ADD launcher-mandated exclusions the
 * manifest can't remove; this class REMOVES manifest exclusions the launcher
 * refuses to honor.</p>
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2026.6
 */
public final class ScanExclusionPolicy
{
    /**
     * Pack-root-relative folders whose contents arrive unverified from the
     * modpack itself and are loaded as code (or as code-adjacent script /
     * datapack content) by the game. A manifest-supplied exclusion is never
     * allowed to cover these — they are exactly where pack-shipped malware
     * lives, so exempting them would let a pack disarm its own scan.
     */
    private static final Set< String > PROTECTED_ROOTS = Set.of(
            "mods",
            "config",
            "scripts",
            "resourcepacks",
            "shaderpacks",
            "kubejs",
            "defaultconfigs",
            // Other folders mod loaders, servers or loader mods read code or data packs from.
            "coremods",
            "jarmods",
            "plugins",
            "saves",
            "global_packs",
            "openloader",
            ".fabric" );

    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private ScanExclusionPolicy() {
    }

    /**
     * Filters an untrusted (manifest-supplied) scan-exclusion list down to the
     * entries the launcher is willing to honor. Rejected entries are logged by
     * name so pack authors notice instead of silently losing their exclusion.
     * Allowed entries pass through in their original form — the scanners apply
     * their own normalization downstream.
     *
     * @param untrusted raw manifest-supplied exclusion list (may be null)
     *
     * @return the subset of {@code untrusted} that is safe to honor
     *
     * @since 1.0
     */
    public static List< String > filterUntrusted( List< String > untrusted )
    {
        if ( untrusted == null || untrusted.isEmpty() ) {
            return Collections.emptyList();
        }
        List< String > allowed = new ArrayList<>( untrusted.size() );
        for ( String exclusion : untrusted ) {
            String rejection = rejectionReason( exclusion );
            if ( rejection != null ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.scanExclusion.ignored", exclusion, rejection ) );
                continue;
            }
            allowed.add( exclusion );
        }
        return allowed;
    }

    /**
     * Returns a human-readable reason this exclusion must be rejected, or
     * {@code null} when it is safe to honor. Package-private so the unit
     * test can exercise the decision table directly.
     *
     * @param exclusion raw manifest-supplied exclusion entry
     *
     * @return rejection reason, or {@code null} if allowed
     *
     * @since 1.0
     */
    /**
     * The exclusions to honour for a scan of {@code packRoot} right now: those
     * {@link #filterUntrusted} allows, minus any whose folder holds a {@code .jar}, {@code .zip}
     * or {@code .litemod} file at any depth. An exclusion is for content the scanner need not
     * read, so a folder that holds code is always scanned.
     *
     * @param packRoot  the pack folder being scanned
     * @param untrusted the exclusions from the pack's manifest
     *
     * @return the exclusions to honour
     *
     * @since 2026.12
     */
    public static List< String > filterForScan( java.nio.file.Path packRoot, List< String > untrusted )
    {
        List< String > allowed = new ArrayList<>();
        for ( String exclusion : filterUntrusted( untrusted ) ) {
            java.nio.file.Path folder = packRoot.resolve( exclusion.trim().replace( '\\', '/' ) ).normalize();
            if ( folder.startsWith( packRoot.normalize() ) && holdsArchives( folder ) ) {
                Logger.logWarningSilent( LocalizationManager.format( "log.scanExclusion.ignored", exclusion,
                        LocalizationManager.get( "log.scanExclusion.reasonHoldsArchives" ) ) );
                continue;
            }
            allowed.add( exclusion );
        }
        return allowed;
    }

    /** Whether {@code folder} holds a file that could carry code the scanner reads. */
    static boolean holdsArchives( java.nio.file.Path folder )
    {
        if ( !java.nio.file.Files.isDirectory( folder ) ) {
            return false;
        }
        try ( java.util.stream.Stream< java.nio.file.Path > walk = java.nio.file.Files.walk( folder ) ) {
            return walk.anyMatch( p -> {
                String n = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase( Locale.ROOT );
                return ( n.endsWith( ".jar" ) || n.endsWith( ".zip" ) || n.endsWith( ".litemod" ) )
                        && java.nio.file.Files.isRegularFile( p );
            } );
        }
        catch ( java.io.IOException | java.io.UncheckedIOException e ) {
            // Could not look inside: scan it rather than trust the exclusion.
            return true;
        }
    }

    static String rejectionReason( String exclusion )
    {
        String normalized = exclusion == null ? "" : exclusion.trim().replace( '\\', '/' );
        normalized = normalized.toLowerCase( Locale.ROOT );

        // Split into segments, dropping empty ("//", leading/trailing "/")
        // and current-dir (".") segments so "./mods/" and "mods" decide
        // identically.
        List< String > segments = new ArrayList<>();
        for ( String segment : normalized.split( "/" ) ) {
            if ( segment.isEmpty() || segment.equals( "." ) ) {
                continue;
            }
            segments.add( segment );
        }

        if ( segments.isEmpty() ) {
            return LocalizationManager.get( "log.scanExclusion.reasonPackRoot" );
        }
        if ( segments.contains( ".." ) ) {
            return LocalizationManager.get( "log.scanExclusion.reasonTraversal" );
        }
        if ( PROTECTED_ROOTS.contains( segments.get( 0 ) ) ) {
            return LocalizationManager.format( "log.scanExclusion.reasonProtectedFolder", segments.get( 0 ) );
        }
        return null;
    }
}
