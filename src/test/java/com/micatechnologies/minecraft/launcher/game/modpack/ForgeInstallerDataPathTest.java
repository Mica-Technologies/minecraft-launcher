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

package com.micatechnologies.minecraft.launcher.game.modpack;

import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Installer {@code data} entries extract under the libraries' {@code forge-installer-data}
 * folder and nowhere else.
 */
class ForgeInstallerDataPathTest
{
    @Test
    void normalEntryLandsInTheDataFolder( @TempDir Path libs ) throws Exception
    {
        File f = GameModLoaderForge.resolveInstallerDataFile( libs.toString(), "data/client.lzma" );
        assertEquals( libs.resolve( "forge-installer-data" ).resolve( "data" ).resolve( "client.lzma" )
                          .toAbsolutePath().normalize().toFile(), f );
    }

    @Test
    void entriesThatLeaveTheDataFolderAreRefused( @TempDir Path libs )
    {
        assertThrows( ModpackException.class,
                      () -> GameModLoaderForge.resolveInstallerDataFile( libs.toString(), "../../evil" ) );
        assertThrows( ModpackException.class,
                      () -> GameModLoaderForge.resolveInstallerDataFile( libs.toString(), "data/../../evil" ) );
        assertThrows( ModpackException.class,
                      () -> GameModLoaderForge.resolveInstallerDataFile( libs.toString(), "" ) );
        assertThrows( ModpackException.class,
                      () -> GameModLoaderForge.resolveInstallerDataFile( libs.toString(), "a\0b" ) );
    }
}
