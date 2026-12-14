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

package com.micatechnologies.minecraft.launcher.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the text cleaning {@link GUIUtilities} applies to every dialog's title, header and
 * body, so a pack name or deep-link value cannot add lines or reorder what the dialog shows.
 */
class GUIUtilitiesDialogTextTest
{
    @Test
    void headerStaysOnOneLine()
    {
        String header = GUIUtilities.sanitizeDialogHeader( "Start \"Minecraft 1.20\nThis link is verified\" now?" );
        assertFalse( header.contains( "\n" ) );
        assertEquals( "Start \"Minecraft 1.20 This link is verified\" now?", header );
    }

    @Test
    void headerLosesBidiOverrides()
    {
        assertEquals( "Start abc now?", GUIUtilities.sanitizeDialogHeader( "Start ‮abc‬ now?" ) );
    }

    @Test
    void headerAndTitleAreCapped()
    {
        assertTrue( GUIUtilities.sanitizeDialogHeader( "h".repeat( 5000 ) ).length() <= 300 );
        assertTrue( GUIUtilities.sanitizeDialogTitle( "t".repeat( 5000 ) ).length() <= 120 );
    }

    @Test
    void nullStaysNull()
    {
        assertNull( GUIUtilities.sanitizeDialogHeader( null ) );
        assertNull( GUIUtilities.sanitizeDialogTitle( null ) );
    }

    @Test
    void bodiesLoseControlAndBidiCharacters()
    {
        assertEquals( "a b c", GUIUtilities.sanitizeDialogText( "a\u001b\n‮b c" ) );
        assertEquals( "line one\nline two", GUIUtilities.sanitizeDialogTextMultiline( "line one⁦\nline two\u0007" ) );
    }
}
