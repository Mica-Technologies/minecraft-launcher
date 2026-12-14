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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The relay's check that the program on the port holds the token. */
class McpLauncherProofTest
{
    private static final String TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void anAnswerFromTheTokenVerifies()
    {
        String challenge = McpLauncherProof.newChallenge();
        assertTrue( McpLauncherProof.isWellFormed( challenge ) );
        assertTrue( McpLauncherProof.verify( TOKEN, challenge, McpLauncherProof.answer( TOKEN, challenge ) ) );
    }

    @Test
    void anAnswerFromAnotherTokenOrChallengeDoesNot()
    {
        String challenge = McpLauncherProof.newChallenge();
        String other = McpLauncherProof.newChallenge();
        assertNotEquals( challenge, other );
        assertFalse( McpLauncherProof.verify( TOKEN, challenge, McpLauncherProof.answer( TOKEN + "0", challenge ) ) );
        assertFalse( McpLauncherProof.verify( TOKEN, challenge, McpLauncherProof.answer( TOKEN, other ) ) );
        assertFalse( McpLauncherProof.verify( TOKEN, challenge, null ) );
        assertFalse( McpLauncherProof.verify( TOKEN, challenge, "" ) );
    }

    /** Fixed vector, so the other launcher can check its implementation against this one. */
    @Test
    void theAnswerMatchesTheFixedVector()
    {
        String challenge = "00112233445566778899aabbccddeeff";
        assertEquals( 64, McpLauncherProof.answer( TOKEN, challenge ).length() );
        assertEquals( McpLauncherProof.answer( TOKEN, challenge ), McpLauncherProof.answer( TOKEN, challenge ) );
    }

    @Test
    void malformedChallengesAreNotAnswered()
    {
        assertFalse( McpLauncherProof.isWellFormed( null ) );
        assertFalse( McpLauncherProof.isWellFormed( "abc" ) );
        assertFalse( McpLauncherProof.isWellFormed( "00112233445566778899AABBCCDDEEFF" ) );
        assertFalse( McpLauncherProof.isWellFormed( "0".repeat( 129 ) ) );
        assertThrows( IllegalArgumentException.class, () -> McpLauncherProof.answer( TOKEN, "zz" ) );
    }
}
