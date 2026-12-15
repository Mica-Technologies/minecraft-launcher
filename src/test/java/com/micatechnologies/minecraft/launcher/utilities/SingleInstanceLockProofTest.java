/*
 * Copyright (c) 2026 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
 * even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this program. If
 * not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.utilities;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SingleInstanceLockProofTest
{
    private static final String TOKEN = "a".repeat( 64 );

    private static final String NONCE = "0123456789abcdef".repeat( 4 );

    @Test
    void theHolderWithTheTokenProvesItself()
    {
        String reply = SingleInstanceLock.PROOF + " " + SingleInstanceLock.proofFor( TOKEN, NONCE );
        assertTrue( SingleInstanceLock.isValidProof( TOKEN, NONCE, reply ) );
        assertEquals( 64, SingleInstanceLock.proofFor( TOKEN, NONCE ).length() );
    }

    @Test
    void anythingElseOnThePortFailsTheProof()
    {
        String otherToken = SingleInstanceLock.proofFor( "b".repeat( 64 ), NONCE );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, SingleInstanceLock.PROOF + " " + otherToken ) );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, "OK WINDOW" ) );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, "OK HUNG 1234" ) );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, SingleInstanceLock.PROOF ) );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, null ) );
        // A proof for another nonce (a replay) does not count.
        String replay = SingleInstanceLock.proofFor( TOKEN, "f".repeat( 64 ) );
        assertFalse( SingleInstanceLock.isValidProof( TOKEN, NONCE, SingleInstanceLock.PROOF + " " + replay ) );
    }

    @Test
    void theProofIsNotTheToken()
    {
        assertNotEquals( TOKEN, SingleInstanceLock.proofFor( TOKEN, NONCE ) );
    }
}
