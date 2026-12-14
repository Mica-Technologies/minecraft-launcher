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

package me.cortex.jarscanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Classes and jars the scanner cannot read are reported, and one broken class does not end
 * the scan of the rest of its jar.
 */
class UnreadableClassTest
{
    private static byte[] ownClassBytes() throws Exception
    {
        try ( var in = UnreadableClassTest.class.getResourceAsStream( "UnreadableClassTest.class" ) ) {
            return in.readAllBytes();
        }
    }

    @Test
    void truncatedClassIsReportedAndLaterClassesAreStillRead( @TempDir Path dir ) throws Exception
    {
        Path jar = dir.resolve( "mods" ).resolve( "m.jar" );
        Files.createDirectories( jar.getParent() );
        try ( JarOutputStream out = new JarOutputStream( Files.newOutputStream( jar ) ) ) {
            out.putNextEntry( new JarEntry( "a/Broken.class" ) );
            out.write( new byte[] { (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0 } );
            out.closeEntry();
            out.putNextEntry( new JarEntry( "b/Fine.class" ) );
            out.write( ownClassBytes() );
            out.closeEntry();
        }
        Results r = Main.run( 1, dir, false, List.of(), s -> s, null );
        assertEquals( List.of( jar + "!a/Broken.class" ), r.getUnreadable() );
        assertTrue( r.getStage1Detections().isEmpty() );
    }

    @Test
    void jarThatCannotBeOpenedIsReported( @TempDir Path dir ) throws Exception
    {
        Path jar = dir.resolve( "notazip.jar" );
        try ( OutputStream o = Files.newOutputStream( jar ) ) {
            o.write( "not a zip".getBytes() );
        }
        Results r = Main.run( 1, dir, false, List.of(), s -> s, null );
        assertEquals( List.of( jar.toString() ), r.getUnreadable() );
    }

    @Test
    void cleanFolderHasNothingUnreadable( @TempDir Path dir ) throws Exception
    {
        Results r = Main.run( 1, dir, false, List.of(), s -> s, null );
        assertTrue( r.getUnreadable().isEmpty() );
    }
}
