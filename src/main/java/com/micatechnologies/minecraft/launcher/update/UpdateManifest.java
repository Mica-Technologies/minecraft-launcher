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

package com.micatechnologies.minecraft.launcher.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The signed list of release files and their SHA-256 hashes ({@code SHA256SUMS} and
 * {@code SHA256SUMS.sig}) that every release carries. An update is installed only when this list
 * is signed by one of the launcher's update keys, names the release being installed, and lists
 * the file with the hash it has. The format is shared with the release workflow
 * ({@code tools/release/sign-update-manifest.mjs}) and the Rust launcher; change them together.
 *
 * @since 2026.12
 */
public final class UpdateManifest
{
    /** The manifest's asset name. */
    public static final String MANIFEST_NAME = "SHA256SUMS";

    /** The signature's asset name. */
    public static final String SIGNATURE_NAME = "SHA256SUMS.sig";

    /** Largest manifest read. */
    public static final long MAX_MANIFEST_BYTES = 64 * 1024;

    /** Largest signature file read. */
    public static final long MAX_SIGNATURE_BYTES = 1024;

    /**
     * The keys update manifests are signed with: key id to raw 32-byte Ed25519 public key (base64).
     * The private half lives only in the release environment's {@code UPDATE_SIGNING_KEY} secret.
     * To rotate, add the new key here in one release and sign later releases with it.
     */
    static final Map< String, String > PRODUCTION_KEYS = Map.of(
            "0182f06a5028f10b", "zFP/rbZf1FHqAQpFebgF0DZrl0XrF0w+v0/ZwcLOjrs=" );

    private static final String HEADER = "mmcl-update-manifest 1";

    private static final Pattern KEY_LINE = Pattern.compile( "key ([0-9a-f]{16})" );

    private static final Pattern TAG_LINE = Pattern.compile( "tag ([A-Za-z0-9._+-]+)" );

    private static final Pattern FILE_LINE = Pattern.compile( "([0-9a-f]{64})  ([^/\\\\\\x00-\\x1f\\x7f]+)" );

    /** X.509 SubjectPublicKeyInfo prefix for a raw Ed25519 key. */
    private static final byte[] ED25519_SPKI_PREFIX = HexFormat.of().parseHex( "302a300506032b6570032100" );

    /** Thrown when an update cannot be verified; nothing is installed. */
    public static final class UnverifiedUpdateException extends IOException
    {
        public UnverifiedUpdateException( String message )
        {
            super( message );
        }
    }

    /** Fetches a small release file, refusing more than {@code maxBytes}. */
    @FunctionalInterface
    public interface Fetcher
    {
        byte[] fetch( String url, long maxBytes ) throws IOException;
    }

    private UpdateManifest()
    {
    }

    /**
     * The id of a raw Ed25519 public key: the first 16 hex digits of its SHA-256.
     *
     * @param rawKey the 32-byte key
     *
     * @return the key id
     */
    public static String keyId( byte[] rawKey )
    {
        try {
            return HexFormat.of().formatHex( MessageDigest.getInstance( "SHA-256" ).digest( rawKey ) ).substring( 0, 16 );
        }
        catch ( GeneralSecurityException e ) {
            throw new IllegalStateException( e );
        }
    }

    /**
     * The release with each file's SHA-256 taken from its signed manifest. Files the manifest
     * does not list keep no hash, so they are never installed in-app; when the release has no
     * valid signed manifest at all, none of its files are.
     *
     * @param release the release as read from the API (no hashes)
     * @param fetcher fetches the manifest and signature
     *
     * @return the release with verified hashes
     *
     * @throws UnverifiedUpdateException when the release has no valid signed manifest
     * @throws IOException               when fetching fails
     */
    public static LauncherRelease withVerifiedHashes( LauncherRelease release, Fetcher fetcher ) throws IOException
    {
        return withVerifiedHashes( release, fetcher, PRODUCTION_KEYS );
    }

    static LauncherRelease withVerifiedHashes( LauncherRelease release, Fetcher fetcher, Map< String, String > keys )
            throws IOException
    {
        Optional< ReleaseAsset > manifestAsset = release.asset( MANIFEST_NAME );
        Optional< ReleaseAsset > signatureAsset = release.asset( SIGNATURE_NAME );
        if ( manifestAsset.isEmpty() || signatureAsset.isEmpty() ) {
            throw new UnverifiedUpdateException( "The release has no signed file list" );
        }
        byte[] manifest = fetcher.fetch( manifestAsset.get().url(), MAX_MANIFEST_BYTES );
        byte[] signature = fetcher.fetch( signatureAsset.get().url(), MAX_SIGNATURE_BYTES );
        Map< String, String > hashes = verify( manifest, signature, release.version(), keys );
        java.util.List< ReleaseAsset > assets = new java.util.ArrayList<>();
        for ( ReleaseAsset a : release.assets() ) {
            assets.add( new ReleaseAsset( a.name(), a.url(), a.size(), hashes.get( a.name() ) ) );
        }
        return new LauncherRelease( release.version(), release.pageUrl(), java.util.List.copyOf( assets ) );
    }

    /**
     * The release as read, with every file's hash removed: offered as a page link only.
     *
     * @param release the release
     *
     * @return the same release without hashes
     */
    public static LauncherRelease withoutHashes( LauncherRelease release )
    {
        java.util.List< ReleaseAsset > assets = new java.util.ArrayList<>();
        for ( ReleaseAsset a : release.assets() ) {
            assets.add( new ReleaseAsset( a.name(), a.url(), a.size(), null ) );
        }
        return new LauncherRelease( release.version(), release.pageUrl(), java.util.List.copyOf( assets ) );
    }

    /**
     * Checks a manifest and its signature and returns the files it lists.
     *
     * @param manifest      the manifest's bytes
     * @param signatureFile the signature file's bytes (base64 of the 64-byte signature)
     * @param tag           the tag of the release being installed
     * @param keys          trusted keys, key id to base64 raw public key
     *
     * @return file name to lower-case SHA-256, in manifest order
     *
     * @throws UnverifiedUpdateException when anything does not check out
     */
    static Map< String, String > verify( byte[] manifest, byte[] signatureFile, String tag,
                                         Map< String, String > keys ) throws UnverifiedUpdateException
    {
        if ( manifest == null || manifest.length > MAX_MANIFEST_BYTES || signatureFile == null ) {
            throw new UnverifiedUpdateException( "The signed file list is missing or too large" );
        }
        String text = new String( manifest, StandardCharsets.UTF_8 );
        if ( !text.endsWith( "\n" ) || text.contains( "\r" ) ) {
            throw new UnverifiedUpdateException( "The signed file list is malformed" );
        }
        String[] lines = text.substring( 0, text.length() - 1 ).split( "\n", -1 );
        if ( lines.length < 4 || !lines[ 0 ].equals( HEADER ) ) {
            throw new UnverifiedUpdateException( "The signed file list is malformed" );
        }
        var keyLine = KEY_LINE.matcher( lines[ 1 ] );
        var tagLine = TAG_LINE.matcher( lines[ 2 ] );
        if ( !keyLine.matches() || !tagLine.matches() ) {
            throw new UnverifiedUpdateException( "The signed file list is malformed" );
        }

        String rawKey = keys.get( keyLine.group( 1 ) );
        if ( rawKey == null ) {
            throw new UnverifiedUpdateException( "The file list is signed with an unknown key" );
        }
        try {
            byte[] raw = Base64.getDecoder().decode( rawKey );
            byte[] spki = new byte[ ED25519_SPKI_PREFIX.length + raw.length ];
            System.arraycopy( ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length );
            System.arraycopy( raw, 0, spki, ED25519_SPKI_PREFIX.length, raw.length );
            PublicKey key = KeyFactory.getInstance( "Ed25519" ).generatePublic( new X509EncodedKeySpec( spki ) );
            byte[] signature = Base64.getDecoder().decode(
                    new String( signatureFile, StandardCharsets.US_ASCII ).strip() );
            Signature verifier = Signature.getInstance( "Ed25519" );
            verifier.initVerify( key );
            verifier.update( manifest );
            if ( signature.length != 64 || !verifier.verify( signature ) ) {
                throw new UnverifiedUpdateException( "The file list's signature is not valid" );
            }
        }
        catch ( GeneralSecurityException | IllegalArgumentException e ) {
            throw new UnverifiedUpdateException( "The file list's signature is not valid" );
        }

        // Only after the signature holds is the content trusted.
        if ( !tagLine.group( 1 ).equals( tag ) ) {
            throw new UnverifiedUpdateException( "The signed file list is for another release" );
        }
        Map< String, String > files = new LinkedHashMap<>();
        Map< String, Boolean > seen = new HashMap<>();
        for ( int i = 3; i < lines.length; i++ ) {
            var m = FILE_LINE.matcher( lines[ i ] );
            if ( !m.matches() || !m.group( 2 ).equals( m.group( 2 ).strip() )
                 || seen.put( m.group( 2 ), Boolean.TRUE ) != null ) {
                throw new UnverifiedUpdateException( "The signed file list is malformed" );
            }
            files.put( m.group( 2 ), m.group( 1 ) );
        }
        return files;
    }
}
