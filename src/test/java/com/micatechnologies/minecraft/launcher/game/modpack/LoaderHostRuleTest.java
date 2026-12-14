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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A loader without a hash is taken only from the loaders' official hosts. */
class LoaderHostRuleTest
{
    @Test
    void officialHostsAreRecognised()
    {
        assertTrue( GameModPack.isOfficialLoaderUrl(
                "https://maven.minecraftforge.net/net/minecraftforge/forge/1.12.2-14.23.5.2860/forge-1.12.2-14.23.5.2860-installer.jar" ) );
        assertTrue( GameModPack.isOfficialLoaderUrl( "https://meta.fabricmc.net/v2/versions/loader/1.21.5/0.16.10/profile/json" ) );
        assertTrue( GameModPack.isOfficialLoaderUrl( "https://MAVEN.NEOFORGED.NET/releases/x.jar" ) );
        assertTrue( GameModPack.isOfficialLoaderUrl( "https://github.com/CleanroomMC/Cleanroom/releases/download/0.3/x.jar" ) );
    }

    @Test
    void otherHostsAndLookalikesAreNot()
    {
        assertFalse( GameModPack.isOfficialLoaderUrl( "http://maven.minecraftforge.net/x.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "https://maven.minecraftforge.net.evil.example/x.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "https://user@maven.minecraftforge.net/x.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "https://maven.minecraftforge.net:8443/x.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "https://github.com/someone/Cleanroom/releases/download/x.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "https://example.invalid/forge-installer.jar" ) );
        assertFalse( GameModPack.isOfficialLoaderUrl( "not a url" ) );
    }

    @Test
    void blankAndMinusOneMeanNoHash()
    {
        assertFalse( GameModPack.hasLoaderHash( null ) );
        assertFalse( GameModPack.hasLoaderHash( " " ) );
        assertFalse( GameModPack.hasLoaderHash( "-1" ) );
        assertTrue( GameModPack.hasLoaderHash( "abc" ) );
    }

    @Test
    void aProcessorJarWithNoDeclaredHashIsRefused( @org.junit.jupiter.api.io.TempDir java.nio.file.Path libs ) throws Exception
    {
        java.nio.file.Path jar = libs.resolve( "a/b/1/b-1.jar" );
        java.nio.file.Files.createDirectories( jar.getParent() );
        java.nio.file.Files.writeString( jar, "abc" );
        java.util.Map< String, String > declared = new java.util.HashMap<>();
        java.util.Set< String > seen = new java.util.HashSet<>();
        org.junit.jupiter.api.Assertions.assertThrows( com.micatechnologies.minecraft.launcher.exceptions.ModpackException.class,
                () -> GameModLoaderForge.verifyProcessorArtifact( libs.toString(), "a/b/1/b-1.jar", declared, seen ) );
        declared.put( "a/b/1/b-1.jar", "a9993e364706816aba3e25717850c26c9cd0d89d" );
        GameModLoaderForge.verifyProcessorArtifact( libs.toString(), "a/b/1/b-1.jar", declared, seen );
        org.junit.jupiter.api.Assertions.assertTrue( seen.contains( "a/b/1/b-1.jar" ) );
    }
}
