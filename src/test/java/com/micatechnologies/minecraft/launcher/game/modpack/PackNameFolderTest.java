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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pack's folder is named after the ASCII letters and digits of its name. A name with none
 * must never resolve to the shared installs folder.
 */
class PackNameFolderTest
{
    @Test
    void sanitizedNameKeepsAsciiLettersAndDigits()
    {
        assertEquals( "Alto2", GameModPackMetadata.sanitizePackName( "Alto 2!" ) );
        assertEquals( "", GameModPackMetadata.sanitizePackName( null ) );
    }

    @Test
    void namesWithoutAsciiLettersOrDigitsAreNotUsable()
    {
        assertFalse( GameModPackMetadata.isUsablePackName( "!!!" ) );
        assertFalse( GameModPackMetadata.isUsablePackName( "日本語" ) );
        assertFalse( GameModPackMetadata.isUsablePackName( "   " ) );
        assertFalse( GameModPackMetadata.isUsablePackName( null ) );
        assertTrue( GameModPackMetadata.isUsablePackName( "日本 1" ) );
    }

    @org.junit.jupiter.api.Test
    void namesWithControlCharactersOrQuotesAreRefused()
    {
        org.junit.jupiter.api.Assertions.assertTrue( GameModPackMetadata.isUsablePackName( "Paddington's Dream" ) );
        org.junit.jupiter.api.Assertions.assertTrue( GameModPackMetadata.isUsablePackName( "Forge 1.12.2" ) );
        org.junit.jupiter.api.Assertions.assertFalse( GameModPackMetadata.isUsablePackName( "Alto\" --mcp" ) );
        org.junit.jupiter.api.Assertions.assertFalse( GameModPackMetadata.isUsablePackName( "Alto\nline" ) );
        org.junit.jupiter.api.Assertions.assertFalse( GameModPackMetadata.isUsablePackName( "Alto\u009b" ) );
    }
}
