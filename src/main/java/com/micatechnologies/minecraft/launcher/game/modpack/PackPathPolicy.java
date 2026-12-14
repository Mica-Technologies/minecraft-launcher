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

import java.util.Locale;
import java.util.Set;

/**
 * Which paths, relative to a pack's root folder, a pack may place files at.
 *
 * <p>The pack root holds two kinds of content: what the pack supplies (mods, configs,
 * {@code options.txt}, resource packs) and what the launcher keeps for itself. The
 * launcher's own files are the dot-named sidecars ({@code .verify_state.json},
 * {@code .audit_log}, {@code .installed_version}, {@code .backups} and the rest) and the
 * folders it fills from Mojang and the mod loader ({@code bin}, {@code libraries},
 * {@code runtime}, {@code assets}, {@code versions}, {@code natives}). A pack must never be
 * able to write those: the sidecars steer verification and scan decisions, and the managed
 * folders are trusted as launcher-verified.</p>
 *
 * <p>The rule is applied to the <em>first</em> segment of a pack-relative path, compared
 * case-insensitively and with trailing dots and spaces removed, because Windows treats
 * {@code .Verify_State.json.} and {@code BIN } as the same names as their plain forms.</p>
 *
 * @since 2026.12
 */
public final class PackPathPolicy
{
    /**
     * Top-level folders the launcher fills itself.
     *
     * @since 2026.12
     */
    static final Set< String > MANAGED_TOP_LEVEL_FOLDERS =
            Set.of( "bin", "libraries", "runtime", "assets", "versions", "natives" );

    private PackPathPolicy()
    {
    }

    /**
     * Whether a pack-supplied path, relative to the pack root, is one the pack may write.
     *
     * @param relativePath the path as the pack gives it (either separator)
     *
     * @return {@code false} for a blank path, a rooted or drive-qualified path, a path whose
     *         first segment is launcher-owned, or one containing a NUL or a colon
     *
     * @since 2026.12
     */
    public static boolean isPackWritable( String relativePath )
    {
        if ( relativePath == null || relativePath.isBlank() ) {
            return false;
        }
        if ( relativePath.indexOf( '\0' ) >= 0 || relativePath.indexOf( ':' ) >= 0 ) {
            return false;
        }
        String normalized = relativePath.replace( '\\', '/' );
        if ( normalized.startsWith( "/" ) ) {
            return false;
        }
        String first = firstSegment( normalized );
        return first != null && !isLauncherOwnedName( first );
    }

    /**
     * Whether a top-level name in the pack root belongs to the launcher.
     *
     * @param name one path segment
     *
     * @return {@code true} for dot-names and the managed folders
     *
     * @since 2026.12
     */
    public static boolean isLauncherOwnedName( String name )
    {
        String key = windowsCanonical( name ).toLowerCase( Locale.ROOT );
        return key.isEmpty() || key.startsWith( "." ) || MANAGED_TOP_LEVEL_FOLDERS.contains( key );
    }

    /**
     * The first non-empty, non-{@code .} segment of a {@code /}-separated path, or
     * {@code null} when the path has none or starts by climbing out with {@code ..}.
     */
    private static String firstSegment( String normalized )
    {
        for ( String segment : normalized.split( "/" ) ) {
            if ( segment.isEmpty() || segment.equals( "." ) ) {
                continue;
            }
            return segment.equals( ".." ) ? null : segment;
        }
        return null;
    }

    /** The name as Windows resolves it: trailing dots and spaces are ignored. */
    private static String windowsCanonical( String name )
    {
        int end = name.length();
        while ( end > 0 && ( name.charAt( end - 1 ) == '.' || name.charAt( end - 1 ) == ' ' ) ) {
            end--;
        }
        return name.substring( 0, end );
    }
}
