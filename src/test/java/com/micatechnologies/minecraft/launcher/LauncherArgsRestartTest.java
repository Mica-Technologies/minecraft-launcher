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

package com.micatechnologies.minecraft.launcher;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A session started by an in-process restart keeps the mode but repeats no one-time action. */
class LauncherArgsRestartTest
{
    @Test
    void aDeepLinkIsNotOpenedAgain()
    {
        String[] restart = LauncherArgs.forRestart( new String[]{ "mmcl://join?url=https://example.com/p.json" } );
        LauncherArgs parsed = LauncherArgs.parse( restart, false );
        assertFalse( parsed.hasPendingUri() );
        assertEquals( LauncherArgs.ModeAction.CLIENT, parsed.modeAction() );
    }

    @Test
    void aClientOrSteamAutoLaunchIsNotRepeated()
    {
        assertArrayEquals( new String[]{ "-c" }, LauncherArgs.forRestart( new String[]{ "-c", "Pack" } ) );
        LauncherArgs steam = LauncherArgs.parse( LauncherArgs.forRestart( new String[]{ "--steam", "Pack" } ), false );
        assertEquals( "", steam.modPackSelection() );
        assertEquals( true, steam.steam() );
    }

    @Test
    void theTerminalUiKeepsItsFlagsButNotItsPack()
    {
        assertArrayEquals( new String[]{ "--tui", "-c" }, LauncherArgs.forRestart( new String[]{ "--tui", "-c", "Pack" } ) );
    }

    @Test
    void aServerComesBackWithItsPack()
    {
        assertArrayEquals( new String[]{ "-s", "Pack" }, LauncherArgs.forRestart( new String[]{ "-s", "Pack" } ) );
        assertArrayEquals( new String[ 0 ], LauncherArgs.forRestart( null ) );
    }
}
