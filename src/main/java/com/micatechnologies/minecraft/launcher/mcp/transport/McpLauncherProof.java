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

package com.micatechnologies.minecraft.launcher.mcp.transport;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Lets the {@code --mcp} relay confirm that the program on the endpoint file's port is the
 * launcher that wrote the file, before it sends that program the access token.
 * <p>
 * The relay sends a request without a token but with a random challenge in
 * {@link #CHALLENGE_HEADER}. The launcher answers, whatever the status, with
 * {@link #PROOF_HEADER}: the lower-case hex HMAC-SHA256 of {@code "mmcl-mcp-proof-v1\n"} plus
 * the challenge, keyed with the access token's UTF-8 bytes. Only a program that holds the
 * token can answer, so a program that took the port after the launcher left cannot.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2026.12
 */
public final class McpLauncherProof
{
    /** Request header carrying the relay's challenge. */
    public static final String CHALLENGE_HEADER = "Mmcl-Launcher-Challenge";

    /** Response header carrying the launcher's answer. */
    public static final String PROOF_HEADER = "Mmcl-Launcher-Proof";

    /** Fixed prefix of the signed message, so the answer cannot be reused for anything else. */
    private static final String CONTEXT = "mmcl-mcp-proof-v1\n";

    /** A challenge is 32 to 128 lower-case hex characters. */
    private static final Pattern CHALLENGE = Pattern.compile( "[0-9a-f]{32,128}" );

    /** Source of challenges. */
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Makes a fresh challenge: 16 random bytes, lower-case hex.
     *
     * @return the challenge
     *
     * @since 2026.12
     */
    public static String newChallenge()
    {
        byte[] bytes = new byte[ 16 ];
        RANDOM.nextBytes( bytes );
        return HexFormat.of().formatHex( bytes );
    }

    /**
     * Reports whether a header value is a challenge the launcher will answer.
     *
     * @param challenge the header value, possibly {@code null}
     *
     * @return {@code true} when well formed
     *
     * @since 2026.12
     */
    public static boolean isWellFormed( String challenge )
    {
        return challenge != null && CHALLENGE.matcher( challenge ).matches();
    }

    /**
     * Computes the answer to a challenge.
     *
     * @param token     the access token
     * @param challenge a well-formed challenge
     *
     * @return the answer, lower-case hex
     *
     * @throws IllegalArgumentException if the token is blank or the challenge malformed
     * @since 2026.12
     */
    public static String answer( String token, String challenge )
    {
        if ( token == null || token.isBlank() || !isWellFormed( challenge ) ) {
            throw new IllegalArgumentException( "A token and a well-formed challenge are required" );
        }
        try {
            Mac mac = Mac.getInstance( "HmacSHA256" );
            mac.init( new SecretKeySpec( token.getBytes( StandardCharsets.UTF_8 ), "HmacSHA256" ) );
            return HexFormat.of().formatHex(
                    mac.doFinal( ( CONTEXT + challenge ).getBytes( StandardCharsets.UTF_8 ) ) );
        }
        catch ( GeneralSecurityException e ) {
            throw new IllegalStateException( "HmacSHA256 is unavailable", e );
        }
    }

    /**
     * Checks an answer in constant time.
     *
     * @param token     the access token
     * @param challenge the challenge that was sent
     * @param answer    the answer received, possibly {@code null}
     *
     * @return {@code true} only when the answer matches
     *
     * @since 2026.12
     */
    public static boolean verify( String token, String challenge, String answer )
    {
        if ( answer == null || token == null || token.isBlank() || !isWellFormed( challenge ) ) {
            return false;
        }
        byte[] expected = answer( token, challenge ).getBytes( StandardCharsets.UTF_8 );
        byte[] actual = answer.trim().toLowerCase( java.util.Locale.ROOT ).getBytes( StandardCharsets.UTF_8 );
        return MessageDigest.isEqual( expected, actual );
    }

    private McpLauncherProof()
    {
        throw new AssertionError( "McpLauncherProof is a utility class and must not be instantiated" );
    }
}
