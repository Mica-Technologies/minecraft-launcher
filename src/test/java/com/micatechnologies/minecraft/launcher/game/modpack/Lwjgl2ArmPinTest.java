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
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ARM64 native builds are used only when they are the pinned builds. */
class Lwjgl2ArmPinTest
{
    // SHA-256 of "abc".
    private static final String ABC = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void aDownloadThatDoesNotMatchIsNotKept( @TempDir Path dir )
    {
        File cache = dir.resolve( "lwjgl.jar" ).toFile();
        assertThrows( IOException.class, () -> Lwjgl2ArmPatcher.ensurePinned(
                cache, ABC, f -> Files.writeString( f.toPath(), "evil" ) ) );
        assertFalse( cache.exists() );
        assertFalse( dir.resolve( "lwjgl.jar.part" ).toFile().exists() );
    }

    @Test
    void aChangedCacheIsReplaced( @TempDir Path dir ) throws IOException
    {
        File cache = dir.resolve( "lwjgl.jar" ).toFile();
        Files.writeString( cache.toPath(), "tampered" );
        AtomicInteger downloads = new AtomicInteger();
        Lwjgl2ArmPatcher.ensurePinned( cache, ABC, f -> {
            downloads.incrementAndGet();
            Files.writeString( f.toPath(), "abc" );
        } );
        assertEquals( 1, downloads.get() );
        assertEquals( "abc", Files.readString( cache.toPath() ) );

        Lwjgl2ArmPatcher.ensurePinned( cache, ABC, f -> downloads.incrementAndGet() );
        assertEquals( 1, downloads.get(), "a matching cache is not downloaded again" );
    }

    @Test
    void everyPinnedUrlIsImmutable()
    {
        for ( String sha : new String[] { Lwjgl2ArmPatcher.LWJGL_NATIVES_MAC_ARM64_SHA256,
                                          Lwjgl2ArmPatcher.JINPUT_NATIVES_MAC_ARM64_SHA256,
                                          Lwjgl2ArmPatcher.LWJGL_NATIVES_LINUX_ARM64_SHA256,
                                          Lwjgl2ArmPatcher.JINPUT_NATIVES_LINUX_ARM64_SHA256,
                                          Lwjgl2ArmPatcher.JNA_ARM64_SHA256 } ) {
            assertTrue( sha.matches( "[0-9a-f]{64}" ), sha );
        }
    }
}
