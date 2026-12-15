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

import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Downloads a mod file that the Modrinth API described: only from Modrinth's CDN, only under a
 * plain {@code .jar} file name, and only when its bytes match the hash the API gave for it. The
 * file is written beside its destination and moved into place only after it matches, so a bad
 * download never replaces a working mod.
 *
 * @since 2026.12
 */
public final class ModrinthFileDownload
{
    /** The only host Modrinth serves version files from. */
    static final String CDN_HOST = "cdn.modrinth.com";

    /** Downloads into a file. */
    @FunctionalInterface
    public interface Fetcher
    {
        /**
         * Downloads {@code url} into {@code destination}.
         *
         * @param url         the URL
         * @param destination the file to write
         *
         * @throws IOException when the download fails
         */
        void fetch( String url, File destination ) throws IOException;
    }

    private ModrinthFileDownload() { }

    /**
     * Whether a URL is an https link on Modrinth's CDN, with no user name, password or port.
     *
     * @param url the URL
     *
     * @return {@code true} when the launcher may download a mod from it
     */
    public static boolean isModrinthCdnUrl( String url )
    {
        if ( url == null ) {
            return false;
        }
        try {
            URI uri = new URI( url );
            return "https".equalsIgnoreCase( uri.getScheme() ) && uri.getRawUserInfo() == null
                    && ( uri.getPort() == -1 || uri.getPort() == 443 ) && uri.getHost() != null
                    && uri.getHost().toLowerCase( Locale.ROOT ).equals( CDN_HOST );
        }
        catch ( URISyntaxException e ) {
            return false;
        }
    }

    /**
     * Reduces a file name to a plain {@code .jar} name the launcher may write into a pack's
     * {@code mods} folder.
     *
     * @param name a file name, or a URL whose last path segment is one (percent-decoded)
     *
     * @return the plain name, or {@code null} when it is empty, not a {@code .jar}, or holds a
     *         path separator, {@code ..}, a drive colon or a control character
     */
    public static String safeJarName( String name )
    {
        if ( name == null ) {
            return null;
        }
        String last = name;
        int q = last.indexOf( '?' );
        if ( last.contains( "://" ) ) {
            if ( q >= 0 ) {
                last = last.substring( 0, q );
            }
            last = last.substring( last.lastIndexOf( '/' ) + 1 );
            try {
                last = java.net.URLDecoder.decode( last.replace( "+", "%2B" ), java.nio.charset.StandardCharsets.UTF_8 );
            }
            catch ( IllegalArgumentException e ) {
                return null;
            }
        }
        last = last.trim();
        if ( last.isEmpty() || last.startsWith( "." ) || last.contains( "/" ) || last.contains( "\\" )
                || last.contains( ":" ) || last.contains( ".." )
                || last.chars().anyMatch( c -> c < 0x20 || c == 0x7f )
                || !last.toLowerCase( Locale.ROOT ).endsWith( ".jar" ) || last.length() > 255 ) {
            return null;
        }
        return last;
    }

    /**
     * Downloads a Modrinth file to {@code destination}, checked as described on this class.
     *
     * @param url         the file URL from the Modrinth API
     * @param sha512      its SHA-512 from the API, or {@code null}
     * @param sha1        its SHA-1 from the API, used only when there is no SHA-512
     * @param destination where the file goes
     * @param fetcher     downloads the file
     *
     * @throws IOException when the URL is not Modrinth's CDN, no hash was given, the download
     *                     fails or does not match
     */
    public static void download( String url, String sha512, String sha1, File destination, Fetcher fetcher )
    throws IOException
    {
        if ( !isModrinthCdnUrl( url ) ) {
            throw new IOException( LocalizationManager.format( "modrinth.error.notCdn", String.valueOf( url ) ) );
        }
        String algorithm;
        String expected;
        if ( sha512 != null && sha512.matches( "[0-9a-fA-F]{128}" ) ) {
            algorithm = "SHA-512";
            expected = sha512;
        }
        else if ( sha1 != null && sha1.matches( "[0-9a-fA-F]{40}" ) ) {
            algorithm = "SHA-1";
            expected = sha1;
        }
        else {
            throw new IOException( LocalizationManager.format( "modrinth.error.noHash", destination.getName() ) );
        }
        File partial = new File( destination.getParentFile(), "." + destination.getName() + ".download" );
        Files.deleteIfExists( partial.toPath() );
        try {
            fetcher.fetch( url, partial );
            if ( !expected.equalsIgnoreCase( hash( partial, algorithm ) ) ) {
                throw new IOException(
                        LocalizationManager.format( "lwjgl2Patcher.error.checksum", destination.getName() ) );
            }
            Files.move( partial.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING );
        }
        finally {
            Files.deleteIfExists( partial.toPath() );
        }
    }

    private static String hash( File file, String algorithm ) throws IOException
    {
        try ( InputStream in = Files.newInputStream( file.toPath() ) ) {
            MessageDigest digest = MessageDigest.getInstance( algorithm );
            byte[] buf = new byte[ 64 * 1024 ];
            for ( int n; ( n = in.read( buf ) ) > 0; ) {
                digest.update( buf, 0, n );
            }
            StringBuilder hex = new StringBuilder();
            for ( byte b : digest.digest() ) {
                hex.append( String.format( "%02x", b ) );
            }
            return hex.toString();
        }
        catch ( NoSuchAlgorithmException e ) {
            throw new IOException( e );
        }
    }
}
