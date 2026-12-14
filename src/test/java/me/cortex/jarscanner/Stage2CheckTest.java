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

package me.cortex.jarscanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The machine check looks in the user's real Startup folder and home folder, not in folders
 * relative to the working directory.
 */
class Stage2CheckTest
{
    @Test
    void findsKnownFilesInTheStartupFolderAndHome( @TempDir Path dir ) throws Exception
    {
        Path appData = dir.resolve( "Roaming" );
        Path startup = appData.resolve( Path.of( "Microsoft", "Windows", "Start Menu", "Programs", "Startup" ) );
        Files.createDirectories( startup );
        Files.writeString( startup.resolve( "run.bat" ), "x" );
        Files.writeString( startup.resolve( "harmless.lnk" ), "x" );
        Path home = dir.resolve( "home" );
        Path libJar = home.resolve( Path.of( ".config", ".data", "lib.jar" ) );
        Files.createDirectories( libJar.getParent() );
        Files.writeString( libJar, "x" );

        List< String > found = Detector.checkForStage2( appData, home, true );

        assertEquals( 2, found.size(), found.toString() );
        assertTrue( found.contains( startup.resolve( "run.bat" ).toFile().getAbsolutePath() ) );
        assertTrue( found.contains( libJar.toFile().getAbsolutePath() ) );
    }

    @Test
    void cleanMachineHasNoFindings( @TempDir Path dir ) throws Exception
    {
        Path appData = dir.resolve( "Roaming" );
        Files.createDirectories( appData.resolve( Path.of( "Microsoft", "Windows", "Start Menu", "Programs", "Startup" ) ) );
        assertTrue( Detector.checkForStage2( appData, dir.resolve( "home" ), true ).isEmpty() );
    }
}
