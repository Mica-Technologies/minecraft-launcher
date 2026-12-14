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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Which files and archive entries the scanners open, and the limits for archives nested inside
 * archives (Forge/NeoForge {@code META-INF/jarjar}, Fabric {@code META-INF/jars}, or any jar or
 * zip a mod carries). Shared by both scan passes so they read the same content.
 *
 * @since 2026.12
 */
public final class NestedArchives
{
    /** Deepest nesting opened: an archive inside an archive inside ... up to this many levels. */
    public static final int MAX_DEPTH = 4;

    /** Largest single nested entry read into memory. */
    public static final long MAX_ENTRY_BYTES = 256L * 1024 * 1024;

    /** Most nested bytes read for one top-level file, all levels together. */
    public static final long MAX_TOTAL_BYTES = 1024L * 1024 * 1024;

    private NestedArchives()
    {
    }

    /**
     * Whether a file found in the pack folder is opened by the scanners: every {@code .jar} and
     * {@code .litemod}, and {@code .zip} files under {@code mods/} (older Forge loads zip mods).
     *
     * @param root the pack folder
     * @param file a file inside it
     *
     * @return {@code true} when the file is scanned
     */
    public static boolean isScannedFile( Path root, Path file )
    {
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase( Locale.ROOT );
        if ( name.endsWith( ".jar" ) || name.endsWith( ".litemod" ) ) {
            return true;
        }
        if ( !name.endsWith( ".zip" ) ) {
            return false;
        }
        try {
            Path rel = root.toAbsolutePath().normalize().relativize( file.toAbsolutePath().normalize() );
            return rel.getNameCount() > 1 && rel.getName( 0 ).toString().equalsIgnoreCase( "mods" );
        }
        catch ( IllegalArgumentException e ) {
            return false;
        }
    }

    /**
     * Whether an entry inside an archive is itself an archive the scanners open.
     *
     * @param entryName the entry's name
     *
     * @return {@code true} for {@code .jar}, {@code .zip} and {@code .litemod} entries
     */
    public static boolean isNestedArchive( String entryName )
    {
        String n = entryName.toLowerCase( Locale.ROOT );
        return n.endsWith( ".jar" ) || n.endsWith( ".zip" ) || n.endsWith( ".litemod" );
    }

    /**
     * Copies a nested archive to a temporary file, charging it to {@code budget[0]}, so it can be
     * opened with {@link java.util.zip.ZipFile}. That reads the archive by its central directory,
     * the way loaders read nested jars, so data in front of the archive cannot hide its entries.
     * The caller deletes the file.
     *
     * @param in     the entry's stream
     * @param budget one-element array holding the bytes still allowed
     *
     * @return the temporary file, or {@code null} when the entry is over {@link #MAX_ENTRY_BYTES}
     *         or the budget, in which case nothing is left behind
     *
     * @throws IOException if reading or writing fails
     */
    public static Path spill( InputStream in, long[] budget ) throws IOException
    {
        long limit = Math.min( MAX_ENTRY_BYTES, budget[ 0 ] );
        Path tmp = java.nio.file.Files.createTempFile( "mmcl-nested-", ".zip" );
        boolean keep = false;
        try ( java.io.OutputStream out = java.nio.file.Files.newOutputStream( tmp ) ) {
            byte[] buf = new byte[ 65536 ];
            long total = 0;
            int n;
            while ( ( n = in.read( buf ) ) != -1 ) {
                total += n;
                if ( total > limit ) {
                    budget[ 0 ] -= Math.min( budget[ 0 ], total );
                    return null;
                }
                out.write( buf, 0, n );
            }
            budget[ 0 ] -= total;
            keep = true;
            return tmp;
        }
        finally {
            if ( !keep ) {
                java.nio.file.Files.deleteIfExists( tmp );
            }
        }
    }

    /** Deletes a file from {@link #spill}, ignoring failures. */
    public static void delete( Path tmp )
    {
        if ( tmp != null ) {
            try {
                java.nio.file.Files.deleteIfExists( tmp );
            }
            catch ( IOException ignored ) {
                tmp.toFile().deleteOnExit();
            }
        }
    }

    /**
     * Reads a nested entry, charging it to {@code budget[0]} (bytes left for this top-level file).
     *
     * @param in     the entry's stream
     * @param budget one-element array holding the bytes still allowed
     *
     * @return the bytes, or {@code null} when the entry is over {@link #MAX_ENTRY_BYTES} or the
     *         budget, in which case it was not scanned
     *
     * @throws IOException if reading fails
     */
    public static byte[] readCapped( InputStream in, long[] budget ) throws IOException
    {
        long limit = Math.min( MAX_ENTRY_BYTES, budget[ 0 ] );
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[ 16384 ];
        long total = 0;
        int n;
        while ( ( n = in.read( buf ) ) != -1 ) {
            total += n;
            if ( total > limit ) {
                budget[ 0 ] -= Math.min( budget[ 0 ], total );
                return null;
            }
            out.write( buf, 0, n );
        }
        budget[ 0 ] -= total;
        return out.toByteArray();
    }
}
