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

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordEndpointCheckTest
{
    @Test
    @EnabledOnOs( OS.WINDOWS )
    void aPipeServedByThisAccountIsAccepted()
    {
        String pipe = "\\\\.\\pipe\\mmcl-endpoint-test-" + UUID.randomUUID();
        WinNT.HANDLE server = Kernel32.INSTANCE.CreateNamedPipe( pipe, WinBase.PIPE_ACCESS_DUPLEX,
                                                                 WinBase.PIPE_TYPE_BYTE | WinBase.PIPE_WAIT,
                                                                 1, 4096, 4096, 0, null );
        assertNotEquals( WinBase.INVALID_HANDLE_VALUE, server );
        try {
            assertTrue( DiscordEndpointCheck.windowsPipeIsOurs( pipe ) );
        }
        finally {
            Kernel32.INSTANCE.CloseHandle( server );
        }
    }

    @Test
    @EnabledOnOs( OS.WINDOWS )
    void aMissingPipeIsNotAThreat()
    {
        assertTrue( DiscordEndpointCheck.windowsPipeIsOurs( "\\\\.\\pipe\\mmcl-missing-" + UUID.randomUUID() ) );
    }

    @Test
    @DisabledOnOs( OS.WINDOWS )
    void aSocketThisAccountCreatedIsAccepted( @TempDir Path dir ) throws IOException
    {
        Path socket = Files.createFile( dir.resolve( "discord-ipc-0" ) );
        assertTrue( DiscordEndpointCheck.unixSocketIsOurs( socket ) );
        assertTrue( DiscordEndpointCheck.unixSocketIsOurs( dir.resolve( "discord-ipc-1" ) ) );
    }
}
