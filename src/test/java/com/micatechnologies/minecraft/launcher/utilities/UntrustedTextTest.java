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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link UntrustedText}, the one cleaner for pack-, web- and network-supplied text shown
 * in dialogs, notifications and prompts.
 */
class UntrustedTextTest
{
    @Test
    void singleLineJoinsLinesIntoOne()
    {
        assertEquals( "Minecraft 1.20 Click Launch to continue",
                      UntrustedText.singleLine( "Minecraft 1.20\n\nClick Launch\r\nto continue", 200 ) );
        assertEquals( "a b c", UntrustedText.singleLine( "a b c", 200 ) );
        assertEquals( "a b", UntrustedText.singleLine( "a\u0085b", 200 ) );
        assertEquals( "a b", UntrustedText.singleLine( "  a \t\t b  ", 200 ) );
    }

    @Test
    void bidiControlsAreRemoved()
    {
        String reordered = "pack‮gpj.exe‬ name⁦x⁩";
        assertEquals( "packgpj.exe namex", UntrustedText.singleLine( reordered, 200 ) );
        assertEquals( "packgpj.exe namex", UntrustedText.multiLine( reordered, 200 ) );
    }

    @Test
    void directionMarksUsedByTranslationsAreKept()
    {
        assertEquals( "‎abc‏", UntrustedText.singleLine( "‎abc‏", 200 ) );
    }

    @Test
    void controlAndEscapeCharactersAreRemoved()
    {
        assertEquals( "[31mred[0m", UntrustedText.singleLine( "\u001b[31mred\u001b[0m", 200 ) );
        assertEquals( "ab", UntrustedText.singleLine( "a\u0007\u0000\u007f\u009bb", 200 ) );
        assertEquals( "ab", UntrustedText.singleLine( "a﻿b", 200 ) );
    }

    @Test
    void multiLineKeepsLineFeedsOnly()
    {
        assertEquals( "one\ntwo\nthree four", UntrustedText.multiLine( "one\r\ntwo\rthree\tfour", 200 ) );
    }

    @Test
    void longTextIsCappedWithAnEllipsis()
    {
        String result = UntrustedText.singleLine( "x".repeat( 500 ), 50 );
        assertEquals( 50, result.length() );
        assertTrue( result.endsWith( "…" ) );
        assertEquals( "short", UntrustedText.singleLine( "short", 50 ) );
    }

    @Test
    void capNeverSplitsASurrogatePair()
    {
        String emoji = "😀";
        String result = UntrustedText.singleLine( "a" + emoji.repeat( 20 ), 4 );
        for ( int i = 0; i < result.length(); i++ ) {
            char c = result.charAt( i );
            if ( Character.isHighSurrogate( c ) ) {
                assertTrue( i + 1 < result.length() && Character.isLowSurrogate( result.charAt( i + 1 ) ) );
            }
        }
    }

    @Test
    void unpairedSurrogatesAreRemoved()
    {
        assertEquals( "ab", UntrustedText.singleLine( "a\uD800b", 200 ) );
    }

    @Test
    void nullAndEmptyBecomeEmpty()
    {
        assertEquals( "", UntrustedText.singleLine( null, 10 ) );
        assertEquals( "", UntrustedText.multiLine( null, 10 ) );
        assertEquals( "", UntrustedText.value( "" ) );
    }

    @Test
    void hiddenCharactersAreDetected()
    {
        assertTrue( UntrustedText.hasHiddenCharacters( "1.20\n" ) );
        assertTrue( UntrustedText.hasHiddenCharacters( "1.20‮" ) );
        assertFalse( UntrustedText.hasHiddenCharacters( "1.20.1 pre 2" ) );
        assertFalse( UntrustedText.hasHiddenCharacters( null ) );
    }
}
