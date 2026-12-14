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

package com.micatechnologies.minecraft.launcher.game.modpack;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Pack image hashes name files in the shared image cache, so only real SHA-1 values are used.
 */
class PackImageHashTest
{
    @Test
    void realSha1IsNormalisedToLowerCase()
    {
        assertEquals( "0123456789abcdef0123456789abcdef01234567",
                      GameModPackEnvironment.validSha1( "0123456789ABCDEF0123456789abcdef01234567" ) );
    }

    @Test
    void anythingElseIsDropped()
    {
        assertNull( GameModPackEnvironment.validSha1( null ) );
        assertNull( GameModPackEnvironment.validSha1( "" ) );
        assertNull( GameModPackEnvironment.validSha1( "../../config/x" ) );
        assertNull( GameModPackEnvironment.validSha1( "0123456789abcdef0123456789abcdef0123456" ) );
        assertNull( GameModPackEnvironment.validSha1( "0123456789abcdef0123456789abcdef012345678" ) );
        assertNull( GameModPackEnvironment.validSha1( "0123456789abcdef0123456789abcdef0123456g" ) );
    }
}
