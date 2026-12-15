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

import java.nio.file.Path;

/**
 * Full paths of the Windows programs the launcher starts.
 *
 * <p>Starting {@code powershell} or {@code msiexec} by bare name lets Windows search the
 * working directory and {@code PATH} first, so a file of that name in either would run in
 * its place. These paths point straight into the Windows folder.</p>
 *
 * @since 2026.12
 */
public final class WindowsSystemTools
{
    private static final String DEFAULT_WINDOWS_FOLDER = "C:\\Windows";

    private WindowsSystemTools()
    {
    }

    /**
     * Windows PowerShell 5.1, which every supported Windows version ships.
     *
     * @return the absolute path of {@code powershell.exe}
     *
     * @since 2026.12
     */
    public static String powershell()
    {
        return system32().resolve( "WindowsPowerShell" ).resolve( "v1.0" ).resolve( "powershell.exe" ).toString();
    }

    /**
     * The Windows Installer.
     *
     * @return the absolute path of {@code msiexec.exe}
     *
     * @since 2026.12
     */
    public static String msiexec()
    {
        return system32().resolve( "msiexec.exe" ).toString();
    }

    /**
     * The command processor.
     *
     * @return the absolute path of {@code cmd.exe}
     *
     * @since 2026.12
     */
    public static String cmd()
    {
        return system32().resolve( "cmd.exe" ).toString();
    }

    /**
     * The registry tool.
     *
     * @return the absolute path of {@code reg.exe}
     *
     * @since 2026.12
     */
    public static String reg()
    {
        return system32().resolve( "reg.exe" ).toString();
    }

    /**
     * The {@code System32} folder of the running Windows.
     *
     * @return its absolute path
     *
     * @since 2026.12
     */
    public static Path system32()
    {
        return windowsFolder( System.getenv( "SystemRoot" ) ).resolve( "System32" );
    }

    /**
     * The Windows folder named by {@code SystemRoot}, or {@code C:\Windows} when that is
     * missing or not an absolute local path.
     *
     * @param systemRoot the value of {@code SystemRoot}, or {@code null}
     *
     * @return an absolute path
     *
     * @since 2026.12
     */
    static Path windowsFolder( String systemRoot )
    {
        if ( systemRoot != null && systemRoot.length() >= 3
                && Character.isLetter( systemRoot.charAt( 0 ) )
                && systemRoot.charAt( 1 ) == ':'
                && ( systemRoot.charAt( 2 ) == '\\' || systemRoot.charAt( 2 ) == '/' )
                && systemRoot.indexOf( '\0' ) < 0 ) {
            try {
                return Path.of( systemRoot );
            }
            catch ( RuntimeException ignored ) {
                // Fall through to the default folder.
            }
        }
        return Path.of( DEFAULT_WINDOWS_FOLDER );
    }
}
