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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Mods added or updated from Modrinth come only from its CDN, under a plain name, and must match their hash. */
class ModrinthFileDownloadTest
{
    private static final String URL = "https://cdn.modrinth.com/data/AANobbMI/versions/x/sodium-0.5.jar";
    // SHA-1 and SHA-512 of "abc".
    private static final String SHA1 = "a9993e364706816aba3e25717850c26c9cd0d89d";
    private static final String SHA512 = "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a"
            + "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f";

    @Test
    void onlyModrinthsCdnIsAccepted()
    {
        assertTrue( ModrinthFileDownload.isModrinthCdnUrl( URL ) );
        assertFalse( ModrinthFileDownload.isModrinthCdnUrl( "http://cdn.modrinth.com/x.jar" ) );
        assertFalse( ModrinthFileDownload.isModrinthCdnUrl( "https://cdn.modrinth.com.evil.example/x.jar" ) );
        assertFalse( ModrinthFileDownload.isModrinthCdnUrl( "https://u@cdn.modrinth.com/x.jar" ) );
        assertFalse( ModrinthFileDownload.isModrinthCdnUrl( "https://example.com/x.jar" ) );
    }

    @Test
    void fileNamesAreReducedToAPlainJar()
    {
        assertEquals( "sodium-0.5.jar", ModrinthFileDownload.safeJarName( URL ) );
        assertEquals( "a b.jar", ModrinthFileDownload.safeJarName( "https://cdn.modrinth.com/d/a%20b.jar" ) );
        assertNull( ModrinthFileDownload.safeJarName( "../../evil.jar" ) );
        assertNull( ModrinthFileDownload.safeJarName( "https://cdn.modrinth.com/d/..%2F..%2Fevil.jar" ) );
        assertNull( ModrinthFileDownload.safeJarName( "C:evil.jar" ) );
        assertNull( ModrinthFileDownload.safeJarName( "notes.txt" ) );
        assertNull( ModrinthFileDownload.safeJarName( ".hidden.jar" ) );
        assertNull( ModrinthFileDownload.safeJarName( "" ) );
    }

    @Test
    void aWrongHashLeavesTheOldFileInPlace( @TempDir Path dir ) throws IOException
    {
        File dest = dir.resolve( "mod.jar" ).toFile();
        Files.writeString( dest.toPath(), "old" );
        assertThrows( IOException.class, () -> ModrinthFileDownload.download(
                URL, SHA512, null, dest, ( u, f ) -> Files.writeString( f.toPath(), "evil" ) ) );
        assertEquals( "old", Files.readString( dest.toPath() ) );
        assertEquals( 1, dir.toFile().list().length, "no partial file is left behind" );
    }

    @Test
    void aMatchingDownloadReplacesTheFile( @TempDir Path dir ) throws IOException
    {
        File dest = dir.resolve( "mod.jar" ).toFile();
        ModrinthFileDownload.download( URL, SHA512, null, dest, ( u, f ) -> Files.writeString( f.toPath(), "abc" ) );
        assertEquals( "abc", Files.readString( dest.toPath() ) );
        File other = dir.resolve( "other.jar" ).toFile();
        ModrinthFileDownload.download( URL, null, SHA1, other, ( u, f ) -> Files.writeString( f.toPath(), "abc" ) );
        assertEquals( "abc", Files.readString( other.toPath() ) );
    }

    @Test
    void noHashOrAnotherHostIsRefusedBeforeDownloading( @TempDir Path dir )
    {
        File dest = dir.resolve( "mod.jar" ).toFile();
        ModrinthFileDownload.Fetcher never = ( u, f ) -> { throw new AssertionError( "downloaded" ); };
        assertThrows( IOException.class, () -> ModrinthFileDownload.download( URL, null, null, dest, never ) );
        assertThrows( IOException.class, () -> ModrinthFileDownload.download(
                "https://example.com/x.jar", SHA512, null, dest, never ) );
    }
}
