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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Text responses read into memory stop at their cap instead of growing without end. */
class DownloadCapTest
{
    /** An endless stream of 'a'. */
    private static InputStream endless()
    {
        return new InputStream()
        {
            @Override public int read() { return 'a'; }
        };
    }

    @Test
    void anEndlessTextResponseStopsAtTheCap()
    {
        assertThrows( IOException.class, () -> NetworkUtilities.readTextCapped( endless(), 1024, "test" ) );
    }

    @Test
    void aResponseWithinTheCapIsRead() throws IOException
    {
        assertEquals( "hello", NetworkUtilities.readTextCapped(
                new ByteArrayInputStream( "hello".getBytes( java.nio.charset.StandardCharsets.UTF_8 ) ), 5, "test" ) );
    }
}
