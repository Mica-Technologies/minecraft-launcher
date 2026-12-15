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

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An update is installed only with hashes from a manifest signed by a launcher update key, for
 * the release being installed.
 */
class UpdateManifestTest
{
    // Signed by tools/release/sign-update-manifest.mjs with a throwaway key used only for this
    // vector, so the script and the launcher are held to the same bytes.
    private static final String VECTOR_KEY = "piQxvaWEzgjXkJZ71czZ1i++VoVYQM4+aAWRLM1KWCk=";

    private static final String VECTOR_MANIFEST = """
            mmcl-update-manifest 1
            key 0532da067d1974c6
            tag 2026.12.20
            204676736cea68d6411da9d3aa3fab0a5e70b023ba30cd560cfa9c8e7250f4df  Mica-Launcher-user.msi
            0163f1eea7894350060624d315234d40c508ab251ba121714e234503045faadd  launcher-jar-with-dependencies.jar
            """;

    private static final String VECTOR_SIG =
            "jFNx3KH2YTUZOexFzisPRwM+bk/m1YGf1rW7PiEiCXODrrLLsfL9pXvLc4m9FTNEXmbWIElhggxISTqAljlaAQ==\n";

    private static final Map< String, String > VECTOR_KEYS = Map.of( "0532da067d1974c6", VECTOR_KEY );

    private static byte[] bytes( String s )
    {
        return s.getBytes( StandardCharsets.UTF_8 );
    }

    @Test
    void theScriptsSignatureVerifies() throws Exception
    {
        assertEquals( "0532da067d1974c6", UpdateManifest.keyId( Base64.getDecoder().decode( VECTOR_KEY ) ) );
        Map< String, String > files = UpdateManifest.verify( bytes( VECTOR_MANIFEST ), bytes( VECTOR_SIG ),
                                                             "2026.12.20", VECTOR_KEYS );
        assertEquals( "204676736cea68d6411da9d3aa3fab0a5e70b023ba30cd560cfa9c8e7250f4df",
                      files.get( "Mica-Launcher-user.msi" ) );
        assertEquals( 2, files.size() );
    }

    @Test
    void aChangedByteBreaksTheSignature()
    {
        String changed = VECTOR_MANIFEST.replace( "2046", "3046" );
        assertThrows( UpdateManifest.UnverifiedUpdateException.class,
                      () -> UpdateManifest.verify( bytes( changed ), bytes( VECTOR_SIG ), "2026.12.20", VECTOR_KEYS ) );
    }

    @Test
    void anOlderSignedManifestCannotStandInForAnotherRelease()
    {
        assertThrows( UpdateManifest.UnverifiedUpdateException.class,
                      () -> UpdateManifest.verify( bytes( VECTOR_MANIFEST ), bytes( VECTOR_SIG ), "2026.12.21",
                                                   VECTOR_KEYS ) );
    }

    @Test
    void anUnknownKeyIsRefused()
    {
        assertThrows( UpdateManifest.UnverifiedUpdateException.class,
                      () -> UpdateManifest.verify( bytes( VECTOR_MANIFEST ), bytes( VECTOR_SIG ), "2026.12.20",
                                                   Map.of() ) );
    }

    @Test
    void aValidlySignedButMalformedListIsRefused() throws Exception
    {
        KeyPair pair = KeyPairGenerator.getInstance( "Ed25519" ).generateKeyPair();
        byte[] spki = pair.getPublic().getEncoded();
        byte[] raw = java.util.Arrays.copyOfRange( spki, spki.length - 32, spki.length );
        String id = UpdateManifest.keyId( raw );
        Map< String, String > keys = Map.of( id, Base64.getEncoder().encodeToString( raw ) );

        for ( String body : List.of( "a".repeat( 64 ) + "  ../x.msi\n",
                                     "a".repeat( 64 ) + " x.msi\n",
                                     "a".repeat( 64 ) + "  x.msi\n" + "b".repeat( 64 ) + "  x.msi\n" ) ) {
            String text = "mmcl-update-manifest 1\nkey " + id + "\ntag 1\n" + body;
            Signature s = Signature.getInstance( "Ed25519" );
            s.initSign( pair.getPrivate() );
            s.update( bytes( text ) );
            String sig = Base64.getEncoder().encodeToString( s.sign() );
            assertThrows( UpdateManifest.UnverifiedUpdateException.class,
                          () -> UpdateManifest.verify( bytes( text ), bytes( sig ), "1", keys ), body );
        }
    }

    @Test
    void releaseFilesTakeTheirHashesFromTheManifestOnly() throws Exception
    {
        String base = LauncherRelease.downloadPrefix( "2026.12.20" );
        LauncherRelease release = new LauncherRelease( "2026.12.20", "https://example.invalid/page", List.of(
                new ReleaseAsset( "Mica-Launcher-user.msi", base + "user.msi", 15, null ),
                new ReleaseAsset( "unlisted.dmg", base + "x.dmg", 1, null ),
                new ReleaseAsset( "SHA256SUMS", base + "SHA256SUMS", 1, null ),
                new ReleaseAsset( "SHA256SUMS.sig", base + "SHA256SUMS.sig", 1, null ) ) );
        Map< String, byte[] > served = new HashMap<>();
        served.put( base + "SHA256SUMS", bytes( VECTOR_MANIFEST ) );
        served.put( base + "SHA256SUMS.sig", bytes( VECTOR_SIG ) );

        LauncherRelease verified = UpdateManifest.withVerifiedHashes( release, ( url, max ) -> served.get( url ),
                                                                      VECTOR_KEYS );
        assertEquals( "204676736cea68d6411da9d3aa3fab0a5e70b023ba30cd560cfa9c8e7250f4df",
                      verified.asset( "Mica-Launcher-user.msi" ).orElseThrow().sha256() );
        assertNull( verified.asset( "unlisted.dmg" ).orElseThrow().sha256(), "not listed, never installed" );
    }

    @Test
    void aReleaseWithoutAManifestIsNotVerified()
    {
        LauncherRelease release = new LauncherRelease( "1", "https://example.invalid/page", List.of() );
        assertThrows( UpdateManifest.UnverifiedUpdateException.class,
                      () -> UpdateManifest.withVerifiedHashes( release, ( u, m ) -> new byte[ 0 ], VECTOR_KEYS ) );
    }

    @Test
    void eachProductionKeyIdIsDerivedFromItsKey() throws Exception
    {
        assertEquals( 1, UpdateManifest.PRODUCTION_KEYS.size() );
        for ( Map.Entry< String, String > e : UpdateManifest.PRODUCTION_KEYS.entrySet() ) {
            byte[] raw = Base64.getDecoder().decode( e.getValue() );
            assertEquals( 32, raw.length );
            byte[] digest = java.security.MessageDigest.getInstance( "SHA-256" ).digest( raw );
            StringBuilder hex = new StringBuilder();
            for ( int b = 0; b < 8; b++ ) {
                hex.append( String.format( "%02x", digest[ b ] ) );
            }
            assertEquals( e.getKey(), hex.toString() );
        }
    }
}
