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

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Windows programs are started by full path, never by bare name.
 */
class WindowsSystemToolsTest
{
    @Test
    void missingOrRelativeSystemRootFallsBackToTheDefaultFolder()
    {
        Path fallback = Path.of( "C:\\Windows" );
        assertEquals( fallback, WindowsSystemTools.windowsFolder( null ) );
        assertEquals( fallback, WindowsSystemTools.windowsFolder( "" ) );
        assertEquals( fallback, WindowsSystemTools.windowsFolder( "Windows" ) );
        assertEquals( fallback, WindowsSystemTools.windowsFolder( ".\\Windows" ) );
        assertEquals( fallback, WindowsSystemTools.windowsFolder( "\\\\server\\share" ) );
    }

    @Test
    void absoluteSystemRootIsUsed()
    {
        assertEquals( Path.of( "D:\\Win" ), WindowsSystemTools.windowsFolder( "D:\\Win" ) );
    }

    @Test
    void toolsLiveUnderSystem32()
    {
        assertTrue( WindowsSystemTools.powershell().endsWith( "powershell.exe" ) );
        assertTrue( WindowsSystemTools.powershell().contains( "System32" ) );
        assertTrue( WindowsSystemTools.msiexec().contains( "System32" ) );
    }
}
