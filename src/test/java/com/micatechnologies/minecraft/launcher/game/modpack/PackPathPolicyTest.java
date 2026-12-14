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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link PackPathPolicy}: a pack may place files anywhere in its root except on
 * the launcher's own sidecars and the folders the launcher fills itself.
 */
class PackPathPolicyTest
{
    @ParameterizedTest
    @ValueSource( strings = { "options.txt", "optionsof.txt", "config/forge.cfg", "mods/a.jar",
            "resourcepacks/x.zip", "./options.txt", "config\\nested\\file.cfg", "servers.dat",
            "config/.hidden-inside-config", "mods/bin/not-top-level.jar" } )
    void packContentIsWritable( String path )
    {
        assertTrue( PackPathPolicy.isPackWritable( path ), path );
    }

    @ParameterizedTest
    @ValueSource( strings = { ".verify_state.json", ".audit_log", ".installed_version", ".backups/x",
            ".image_cache", ".VERIFY_STATE.JSON", ".verify_state.json.", ".verify_state.json ",
            "./.verify_state.json", "bin/minecraft.jar", "bin/minecraft.jar.verified", "BIN/natives/x.dll",
            "bin./x", "bin /x", "libraries/org/x.jar", "Libraries\\x.jar", "runtime/java.exe",
            "assets/indexes/1.json", "versions/x/x.json", "natives/x.dll" } )
    void launcherOwnedNamesAreRefused( String path )
    {
        assertFalse( PackPathPolicy.isPackWritable( path ), path );
    }

    @ParameterizedTest
    @ValueSource( strings = { "", " ", "/etc/passwd", "\\Windows\\x", "C:\\x", "C:/x", "../x",
            "..\\x", "a\u0000b", "options.txt:stream" } )
    void rootedClimbingAndMalformedPathsAreRefused( String path )
    {
        assertFalse( PackPathPolicy.isPackWritable( path ), path );
    }

    @Test
    void nullIsRefused()
    {
        assertFalse( PackPathPolicy.isPackWritable( null ) );
    }

    @Test
    void launcherOwnedNameCoversDotNamesAndManagedFolders()
    {
        assertTrue( PackPathPolicy.isLauncherOwnedName( ".fabric" ) );
        assertTrue( PackPathPolicy.isLauncherOwnedName( "Versions" ) );
        assertTrue( PackPathPolicy.isLauncherOwnedName( "..." ) );
        assertFalse( PackPathPolicy.isLauncherOwnedName( "saves" ) );
        assertFalse( PackPathPolicy.isLauncherOwnedName( "mods" ) );
    }
}
