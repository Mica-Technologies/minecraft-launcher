/*
 * Copyright (c) 2026 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
 * even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this program. If
 * not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.game.modpack;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScanModsListingTest
{
    @TempDir
    Path root;

    @Test
    void addingAJarChangesTheDigest() throws IOException
    {
        Files.createDirectories( root.resolve( "mods/1.12.2" ) );
        Files.writeString( root.resolve( "mods/a.jar" ), "a" );
        String before = VerifyState.modsListingDigest( root );
        assertEquals( before, VerifyState.modsListingDigest( root ), "the digest is stable" );

        Files.writeString( root.resolve( "mods/1.12.2/b.jar" ), "b" );
        assertNotEquals( before, VerifyState.modsListingDigest( root ) );
    }

    @Test
    void aChangedModsFolderScansEvenWhenTheFrequencyWouldSkip() throws IOException
    {
        Files.createDirectories( root.resolve( "mods" ) );
        String digest = VerifyState.modsListingDigest( root );
        VerifyState scanned = VerifyState.successfulScan( null, "fp", digest );

        assertFalse( ScanFrequency.shouldScan( ScanFrequency.ON_CHANGES_ONLY, scanned, "fp", digest, true ) );
        assertFalse( ScanFrequency.shouldScan( ScanFrequency.DAILY, scanned, "fp", digest, true ) );

        Files.writeString( root.resolve( "mods/new.jar" ), "x" );
        String changed = VerifyState.modsListingDigest( root );
        assertTrue( ScanFrequency.shouldScan( ScanFrequency.ON_CHANGES_ONLY, scanned, "fp", changed, true ) );
        assertTrue( ScanFrequency.shouldScan( ScanFrequency.DAILY, scanned, "fp", changed, true ) );
        assertFalse( ScanFrequency.shouldScan( ScanFrequency.DISABLED, scanned, "fp", changed, true ) );
        // A record from before the digest existed scans once.
        assertTrue( ScanFrequency.shouldScan( ScanFrequency.DAILY, VerifyState.successfulScan( null, "fp" ),
                                              "fp", changed, true ) );
    }
}
