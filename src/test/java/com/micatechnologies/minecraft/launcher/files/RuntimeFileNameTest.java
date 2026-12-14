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

package com.micatechnologies.minecraft.launcher.files;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Names from the runtime download API are used as single names in the runtime folder.
 */
class RuntimeFileNameTest
{
    @Test
    void realArchiveAndFolderNamesAreAccepted()
    {
        assertTrue( RuntimeManager.isPlainFileName( "bellsoft-jre8u392+9-linux-amd64.tar.gz" ) );
        assertTrue( RuntimeManager.isPlainFileName( "jre8u392" ) );
        assertTrue( RuntimeManager.isPlainFileName( "jre8u392.jre" ) );
    }

    @Test
    void pathsAndSpecialNamesAreRefused()
    {
        assertFalse( RuntimeManager.isPlainFileName( "../x.tar.gz" ) );
        assertFalse( RuntimeManager.isPlainFileName( "a/b" ) );
        assertFalse( RuntimeManager.isPlainFileName( "a\\b" ) );
        assertFalse( RuntimeManager.isPlainFileName( "C:x" ) );
        assertFalse( RuntimeManager.isPlainFileName( "a\0b" ) );
        assertFalse( RuntimeManager.isPlainFileName( "." ) );
        assertFalse( RuntimeManager.isPlainFileName( ".." ) );
        assertFalse( RuntimeManager.isPlainFileName( "" ) );
        assertFalse( RuntimeManager.isPlainFileName( null ) );
        // A bundle type that walks out of the folder makes the folder name unsafe too.
        assertFalse( RuntimeManager.isPlainFileName(
                RuntimeManager.buildLibericaExtractedFolderName( "../../x", 8, 392 ) ) );
    }

    @org.junit.jupiter.api.Test
    void onlyPlainRuntimeNamesBecomeFolders()
    {
        for ( String ok : java.util.List.of( "java-runtime-gamma", "jre-legacy", "java-runtime-delta", "minecraft-java-exe" ) ) {
            org.junit.jupiter.api.Assertions.assertTrue( RuntimeManager.isRuntimeComponentName( ok ), ok );
        }
        for ( String bad : java.util.Arrays.asList( null, "", "../x", "..", "C:\\x", "/abs", "a/b", "Java", "-lead", "a b" ) ) {
            org.junit.jupiter.api.Assertions.assertFalse( RuntimeManager.isRuntimeComponentName( bad ), String.valueOf( bad ) );
        }
        org.junit.jupiter.api.Assertions.assertThrows( IllegalArgumentException.class,
                () -> RuntimeManager.getComponentRuntimeFolderPath( "../escape" ) );
    }
}
