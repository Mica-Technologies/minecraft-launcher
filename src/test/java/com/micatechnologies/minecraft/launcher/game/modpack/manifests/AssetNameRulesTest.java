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

package com.micatechnologies.minecraft.launcher.game.modpack.manifests;

import com.google.gson.JsonParser;
import com.micatechnologies.minecraft.launcher.exceptions.ModpackException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asset index ids and asset object hashes become file and folder names, so only plain
 * names and real SHA-1 values are accepted, whoever's version JSON supplies them.
 */
class AssetNameRulesTest
{
    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource( strings = { "1.12", "pre-1.6", "legacy", "1.7.10", "26", "Cleanroom_0.7.14-alpha" } )
    void realAssetIndexIdsArePlain( String id )
    {
        assertTrue( GameAssetManifest.isPlainAssetIndexId( id ), id );
    }

    @ParameterizedTest
    @ValueSource( strings = { "", "..", "../x", "a/b", "a\\b", ".hidden", "-x", "C:x", "a..b",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa" } )
    void unsafeAssetIndexIdsAreRefused( String id )
    {
        assertFalse( GameAssetManifest.isPlainAssetIndexId( id ), id );
    }

    @Test
    void versionJsonWithPathLikeAssetIndexIdFails()
    {
        assertThrows( ModpackException.class, () -> GameLibraryManifest.extractAssetIndexVersion(
                JsonParser.parseString( "{\"assetIndex\":{\"id\":\"../../config/x\",\"url\":\"https://e/x\"}}" )
                          .getAsJsonObject() ) );
    }

    @Test
    void versionJsonWithPlainAssetIndexIdIsRead() throws ModpackException
    {
        assertEquals( "1.12", GameLibraryManifest.extractAssetIndexVersion(
                JsonParser.parseString( "{\"assetIndex\":{\"id\":\"1.12\",\"url\":\"https://e/x\"}}" )
                          .getAsJsonObject() ) );
    }

    @Test
    void sha1HexIsExactlyFortyHexDigits()
    {
        assertTrue( GameAssetManifest.isSha1Hex( "0123456789abcdef0123456789ABCDEF01234567" ) );
        assertFalse( GameAssetManifest.isSha1Hex( "../../../../../../../../../../../../../x" ) );
        assertFalse( GameAssetManifest.isSha1Hex( "0123456789abcdef0123456789abcdef0123456" ) );
        assertFalse( GameAssetManifest.isSha1Hex( null ) );
    }

    @Test
    void virtualAssetPathsStayInsideTheirRoot()
    {
        String root = tempDir.resolve( "virtual" ).toString();
        assertTrue( GameAssetManifest.isContainedIn( root, new File( root, "minecraft/sounds/a.ogg" ) ) );
        assertFalse( GameAssetManifest.isContainedIn( root, new File( root, "../../escape.txt" ) ) );
        assertFalse( GameAssetManifest.isContainedIn( root, new File( root ) ) );
    }
}
