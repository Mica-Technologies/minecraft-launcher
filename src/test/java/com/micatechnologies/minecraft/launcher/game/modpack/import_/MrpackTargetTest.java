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

package com.micatechnologies.minecraft.launcher.game.modpack.import_;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The import confirmation and the importer classify index files the same way, so a file the
 * importer puts in mods/ is listed as a mod.
 */
class MrpackTargetTest
{
    @Test
    void aFileOutsideTheKnownFoldersIsAModAndListedByItsName()
    {
        assertEquals( MrpackImporter.Target.MODS, MrpackImporter.targetOf( "x/a.jar" ) );
        assertEquals( "a.jar", MrpackImporter.installedName( "x/a.jar" ) );
    }

    @Test
    void leadingDotSlashAndBackslashesAreNormalised()
    {
        assertEquals( MrpackImporter.Target.CONFIG, MrpackImporter.targetOf( "./config/a.toml" ) );
        assertEquals( MrpackImporter.Target.SHADER_PACKS, MrpackImporter.targetOf( "/shaderpacks\\s.zip" ) );
        assertEquals( MrpackImporter.Target.RESOURCE_PACKS, MrpackImporter.targetOf( "ResourcePacks/r.zip" ) );
        assertEquals( "b.jar", MrpackImporter.installedName( ".\\mods\\b.jar" ) );
    }
}
