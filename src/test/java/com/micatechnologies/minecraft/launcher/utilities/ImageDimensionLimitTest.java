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

package com.micatechnologies.minecraft.launcher.utilities;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A small file that declares an enormous image is refused before any pixels are allocated. */
class ImageDimensionLimitTest
{
    /** A real 1x1 PNG whose header is rewritten to declare {@code w} x {@code h}, CRC fixed. */
    private static File pngDeclaring( Path dir, int w, int h ) throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write( new BufferedImage( 1, 1, BufferedImage.TYPE_INT_ARGB ), "PNG", out );
        byte[] png = out.toByteArray();
        // Signature (8) + IHDR length (4) + "IHDR" (4) -> width at 16, height at 20, CRC at 29.
        ByteBuffer buf = ByteBuffer.wrap( png );
        buf.putInt( 16, w );
        buf.putInt( 20, h );
        CRC32 crc = new CRC32();
        crc.update( png, 12, 17 );
        buf.putInt( 29, (int) crc.getValue() );
        File f = dir.resolve( w + "x" + h + ".png" ).toFile();
        Files.write( f.toPath(), png );
        return f;
    }

    @Test
    void anEnormousDeclaredSizeIsRefused( @TempDir Path dir ) throws IOException
    {
        File huge = pngDeclaring( dir, 30000, 30000 );
        assertTrue( huge.length() < 200 );
        assertFalse( ImageFormatUtilities.hasSafeDimensions( huge ) );
        assertNull( ImageFormatUtilities.readBounded( huge ) );
        assertThrows( IOException.class, () -> ImageFormatUtilities.requireSafeDimensions( huge ) );
        assertFalse( ImageFormatUtilities.hasSafeDimensions( pngDeclaring( dir, 8000, 8000 ) ),
                     "within the side limit but over the pixel limit" );
    }

    @Test
    void ordinaryImagesPass( @TempDir Path dir ) throws IOException
    {
        File big = pngDeclaring( dir, 7680, 4320 );
        assertTrue( ImageFormatUtilities.hasSafeDimensions( big ), "8K UHD backgrounds are allowed" );
        File real = dir.resolve( "real.png" ).toFile();
        ImageIO.write( new BufferedImage( 64, 64, BufferedImage.TYPE_INT_ARGB ), "PNG", real );
        assertNotNull( ImageFormatUtilities.readBounded( real ) );
    }

    @Test
    void nonImagesAreRefused( @TempDir Path dir ) throws IOException
    {
        File f = dir.resolve( "x.png" ).toFile();
        Files.writeString( f.toPath(), "not an image" );
        assertFalse( ImageFormatUtilities.hasSafeDimensions( f ) );
    }
}
