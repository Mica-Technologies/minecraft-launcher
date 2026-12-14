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

package com.micatechnologies.minecraft.launcher.rgb.backends.chroma;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChromaSessionUriTest
{
    @Test
    void onlyLoopbackHttpSessionAddressesAreAccepted()
    {
        assertTrue( ChromaRestBackend.isLoopbackSessionUri( "http://localhost:54236/chromasdk" ) );
        assertTrue( ChromaRestBackend.isLoopbackSessionUri( "http://127.0.0.1:55000/chromasdk" ) );
        assertFalse( ChromaRestBackend.isLoopbackSessionUri( "http://example.com/chromasdk" ) );
        assertFalse( ChromaRestBackend.isLoopbackSessionUri( "https://localhost/chromasdk" ) );
        assertFalse( ChromaRestBackend.isLoopbackSessionUri( "http://user@localhost/chromasdk" ) );
        assertFalse( ChromaRestBackend.isLoopbackSessionUri( "http://localhost.example.com/x" ) );
        assertFalse( ChromaRestBackend.isLoopbackSessionUri( null ) );
    }
}
