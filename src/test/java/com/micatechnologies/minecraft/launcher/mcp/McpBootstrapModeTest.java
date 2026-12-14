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

package com.micatechnologies.minecraft.launcher.mcp;

import com.micatechnologies.minecraft.launcher.utilities.objects.GameMode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When and how the MCP server starts: client mode only, and a taken port is reported. */
class McpBootstrapModeTest
{
    @Test
    void onlyTheClientRunsTheServer()
    {
        assertTrue( McpBootstrap.runsInMode( GameMode.CLIENT ) );
        assertFalse( McpBootstrap.runsInMode( GameMode.SERVER ) );
        assertFalse( McpBootstrap.runsInMode( null ) );
    }

    /** A taken port replaces the stored token and is reported for the Settings page. */
    @Test
    void aTakenPortReplacesTheToken()
    {
        java.util.List< String > stored = new java.util.ArrayList<>();
        String fresh = McpBootstrap.recordPortConflict( 47123, stored::add );
        org.junit.jupiter.api.Assertions.assertEquals( java.util.List.of( fresh ), stored );
        org.junit.jupiter.api.Assertions.assertEquals( 64, fresh.length() );
        org.junit.jupiter.api.Assertions.assertEquals( 47123, McpBootstrap.getPortConflict() );
        org.junit.jupiter.api.Assertions.assertNotEquals( fresh, McpBootstrap.recordPortConflict( 47123, stored::add ) );
    }
}
