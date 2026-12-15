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

package com.micatechnologies.minecraft.launcher.rgb.backends.openrgb;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpenRgbPacketBoundsTest
{
    private static DataInputStream packet( int bodySize, byte[] body )
    {
        ByteBuffer b = ByteBuffer.allocate( 16 + body.length ).order( ByteOrder.LITTLE_ENDIAN );
        b.put( new byte[] { 'O', 'R', 'G', 'B' } ).putInt( 0 ).putInt( 7 ).putInt( bodySize ).put( body );
        return new DataInputStream( new ByteArrayInputStream( b.array() ) );
    }

    @Test
    void aDeclaredBodyBeyondTheCapIsRefusedWithoutReadingIt()
    {
        assertThrows( IOException.class,
                      () -> OpenRgbProtocol.readPacket( packet( Integer.MAX_VALUE, new byte[ 0 ] ), 7 ) );
        assertThrows( IOException.class, () -> OpenRgbProtocol.readPacket( packet( -1, new byte[ 0 ] ), 7 ) );
    }

    @Test
    void aNormalPacketIsRead() throws IOException
    {
        assertEquals( 3, OpenRgbProtocol.readPacket( packet( 3, new byte[] { 1, 2, 3 } ), 7 ).body().length );
    }
}
