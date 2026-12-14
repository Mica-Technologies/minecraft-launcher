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

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Two packs from different manifests never share an install folder.
 */
class PackFolderCollisionTest
{
    private static GameModPack pack( String name, String url )
    {
        GameModPack p = new GameModPack();
        p.packName = name;
        p.manifestUrl = url;
        return p;
    }

    @Test
    void aDifferentManifestWithTheSameFolderIsFound()
    {
        GameModPack alto = pack( "Alto", "https://a.example/alto.json" );
        GameModPack other = pack( "alto!", "https://b.example/x.json" );
        assertSame( alto, GameModPackManager.findFolderOwner( other, List.of( alto ) ) );
    }

    @Test
    void theSameManifestIsAnUpdateNotACollision()
    {
        GameModPack alto = pack( "Alto", "https://a.example/alto.json" );
        GameModPack update = pack( "ALTO", "https://a.example/alto.json" );
        assertNull( GameModPackManager.findFolderOwner( update, List.of( alto ) ) );
    }

    @Test
    void differentFoldersDoNotCollide()
    {
        GameModPack alto = pack( "Alto", "https://a.example/alto.json" );
        GameModPack beta = pack( "Beta", "https://b.example/beta.json" );
        assertNull( GameModPackManager.findFolderOwner( beta, List.of( alto ) ) );
    }
}
