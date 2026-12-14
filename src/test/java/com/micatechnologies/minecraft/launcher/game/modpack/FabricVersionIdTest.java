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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Fabric profile id names a folder under the official launcher's versions folder, so only
 * plain version names are used.
 */
class FabricVersionIdTest
{
    @Test
    void realFabricIdsAreAccepted()
    {
        assertTrue( LoaderInstallerRunner.isPlainVersionId( "fabric-loader-0.16.10-1.21.4" ) );
        assertTrue( LoaderInstallerRunner.isPlainVersionId( "fabric-loader-0.15.0+local-1.20.1" ) );
    }

    @Test
    void pathsAndOddNamesAreRefused()
    {
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "../evil" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( ".." ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( ".hidden" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "a/b" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "a\\b" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "C:x" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "" ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( null ) );
        assertFalse( LoaderInstallerRunner.isPlainVersionId( "x".repeat( 129 ) ) );
    }
}
