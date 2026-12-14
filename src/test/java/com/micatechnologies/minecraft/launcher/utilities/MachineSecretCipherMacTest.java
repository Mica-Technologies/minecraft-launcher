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

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The authentication code keyed from the install secret, pinned to a fixed vector. */
class MachineSecretCipherMacTest
{
    private static byte[] secret()
    {
        byte[] secret = new byte[ 32 ];
        for ( int i = 0; i < secret.length; i++ ) {
            secret[ i ] = (byte) i;
        }
        return secret;
    }

    /** The same vector is in the notes for the other launcher's implementation. */
    @Test
    void theCodeMatchesTheFixedVector()
    {
        assertEquals( "65c6d04fedae9b6f9c8d76a2cf6df28954b4eb6e2718a2ccc71323c7dec15546",
                      MachineSecretCipher.macWithSecret( secret(), "mmcl-mcp-policy-v1",
                              "{\"install_modpack\":\"ALWAYS_ALLOW\"}".getBytes( StandardCharsets.UTF_8 ) ) );
    }

    @Test
    void theContextSeparatesCodes()
    {
        byte[] data = "x".getBytes( StandardCharsets.UTF_8 );
        assertNotEquals( MachineSecretCipher.macWithSecret( secret(), "a", data ),
                         MachineSecretCipher.macWithSecret( secret(), "b", data ) );
    }
}
