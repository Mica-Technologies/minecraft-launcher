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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP listener bounds how long a request may take to arrive and how many connections may
 * be open, so a client that trickles bytes or opens connections in bulk cannot tie it up.
 */
class LoopbackHttpTransportLimitsTest
{
    @Test
    void theRequestTimeLimitAndConnectionCapAreSet()
    {
        LoopbackHttpTransport.applyServerLimits();
        long seconds = Long.parseLong( System.getProperty( "sun.net.httpserver.maxReqTime" ) );
        int connections = Integer.parseInt( System.getProperty( "jdk.httpserver.maxConnections" ) );
        assertTrue( seconds > 0 && seconds <= LoopbackHttpTransport.MAX_REQUEST_SECONDS );
        assertTrue( connections > 0 && connections <= LoopbackHttpTransport.MAX_CONNECTIONS );
    }

    /** The response side stays unlimited: a tool call may wait minutes on the consent dialog. */
    @Test
    void theResponseSideHasNoTimeLimit()
    {
        LoopbackHttpTransport.applyServerLimits();
        assertEquals( null, System.getProperty( "sun.net.httpserver.maxRspTime" ) );
    }
}
