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

import com.sun.jna.Native;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreDumpGuardTest
{
    @Test
    void applyNeverThrowsAndRunsOnce()
    {
        assertDoesNotThrow( CoreDumpGuard::apply );
        assertDoesNotThrow( CoreDumpGuard::apply );
    }

    @Test
    void rlimitIsTwoLongs()
    {
        assertEquals( 16, new CoreDumpGuard.RLimit().size(), "two 64-bit rlim_t values" );
    }

    @Test
    @EnabledOnOs( OS.LINUX )
    void linuxProcessIsNotDumpable() throws Exception
    {
        CoreDumpGuard.apply();
        String status = Files.readString( Path.of( "/proc/self/status" ) );
        // The kernel does not list the dumpable flag here; prctl(PR_GET_DUMPABLE) does.
        assertTrue( status.contains( "Name:" ) );
        assertEquals( 0, Native.load( "c", CoreDumpGuard.CLib.class ).prctl( 3 /* PR_GET_DUMPABLE */, 0, 0, 0, 0 ) );
    }
}
