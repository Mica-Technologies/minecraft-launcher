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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link AnnouncementManager#parse(JsonObject)}: the {@code "java"} block overriding the six
 * top-level keys, wrong-typed keys being ignored one by one, and the end-of-life notice.
 */
class AnnouncementManagerParseTest
{
    private static AnnouncementManager.State parse( String json )
    {
        return AnnouncementManager.parse( JsonParser.parseString( json ).getAsJsonObject() );
    }

    @AfterEach
    void resetState()
    {
        AnnouncementManager.setStateForTesting( null );
    }

    @Test
    void topLevelKeysApplyWithoutABlock()
    {
        AnnouncementManager.State s = parse( """
                { "login": "L", "home": "H", "config": "C", "modpacksedit": "M",
                  "disableGameplay": true, "disableModpacksEdit": true }
                """ );
        assertEquals( "L", s.login() );
        assertEquals( "H", s.home() );
        assertEquals( "C", s.config() );
        assertEquals( "M", s.modpacksEdit() );
        assertTrue( s.disableGameplay() );
        assertTrue( s.disableModpacksEdit() );
        assertNull( s.endOfLife() );
    }

    @Test
    void missingKeysDefaultToEmptyAndFalse()
    {
        AnnouncementManager.State s = parse( "{}" );
        assertEquals( AnnouncementManager.State.EMPTY, s );
        assertSame( AnnouncementManager.State.EMPTY, AnnouncementManager.parse( null ) );
    }

    @Test
    void javaBlockOverridesEachKeyItCarries()
    {
        AnnouncementManager.State s = parse( """
                { "login": "L", "home": "H", "config": "C", "modpacksedit": "M",
                  "disableGameplay": false, "disableModpacksEdit": true,
                  "java": { "home": "Java home", "config": "Java config",
                            "disableGameplay": true, "disableModpacksEdit": false } }
                """ );
        assertEquals( "L", s.login() );
        assertEquals( "Java home", s.home() );
        assertEquals( "Java config", s.config() );
        assertEquals( "M", s.modpacksEdit() );
        assertTrue( s.disableGameplay() );
        assertFalse( s.disableModpacksEdit() );
    }

    @Test
    void emptyStringInBlockClearsTopLevelText()
    {
        AnnouncementManager.State s = parse( """
                { "home": "Shared", "login": "Shared login", "java": { "home": "" } }
                """ );
        assertEquals( "", s.home() );
        assertEquals( "Shared login", s.login() );
    }

    @Test
    void blockThatIsNotAnObjectIsIgnored()
    {
        for ( String block : new String[] { "\"text\"", "[ { \"home\": \"x\" } ]", "true", "null", "5" } ) {
            AnnouncementManager.State s = parse(
                    "{ \"home\": \"H\", \"disableGameplay\": false, \"java\": " + block + " }" );
            assertEquals( "H", s.home(), block );
            assertFalse( s.disableGameplay(), block );
            assertNull( s.endOfLife(), block );
        }
    }

    @Test
    void rustBlockIsNeverRead()
    {
        AnnouncementManager.State s = parse( """
                { "home": "H", "disableGameplay": false,
                  "rust": { "home": "Rust only", "disableGameplay": true,
                            "endOfLife": { "message": "Rust notice" } } }
                """ );
        assertEquals( "H", s.home() );
        assertFalse( s.disableGameplay() );
        assertNull( s.endOfLife() );
    }

    @Test
    void wrongTypedTopLevelKeysAreIgnoredOneByOne()
    {
        AnnouncementManager.State s = parse( """
                { "home": 5, "login": [ "x" ], "config": { "a": 1 }, "modpacksedit": null,
                  "disableGameplay": "true", "disableModpacksEdit": 1,
                  "java": { "login": "Still read" } }
                """ );
        assertEquals( "", s.home() );
        assertEquals( "Still read", s.login() );
        assertEquals( "", s.config() );
        assertEquals( "", s.modpacksEdit() );
        assertFalse( s.disableGameplay() );
        assertFalse( s.disableModpacksEdit() );
    }

    @Test
    void wrongTypedOverrideFallsBackToTopLevel()
    {
        AnnouncementManager.State s = parse( """
                { "home": "H", "login": "L", "disableGameplay": true, "disableModpacksEdit": true,
                  "java": { "home": false, "login": null, "disableGameplay": "false",
                            "disableModpacksEdit": false } }
                """ );
        assertEquals( "H", s.home() );
        assertEquals( "L", s.login() );
        assertTrue( s.disableGameplay() );
        assertFalse( s.disableModpacksEdit() );
    }

    @Test
    void disableGameplayInJavaBlockReachesTheGetter()
    {
        AnnouncementManager.setStateForTesting( parse( """
                { "disableGameplay": false, "java": { "disableGameplay": true } }
                """ ) );
        assertTrue( AnnouncementManager.getDisableGameplay() );

        AnnouncementManager.setStateForTesting( parse( """
                { "disableGameplay": true, "java": { "disableGameplay": false } }
                """ ) );
        assertFalse( AnnouncementManager.getDisableGameplay() );
    }

    @Test
    void endOfLifeWithUrlAndLabel()
    {
        AnnouncementManager.State s = parse( """
                { "java": { "endOfLife": { "message": "No longer updated.",
                    "url": "https://example.com/new", "linkLabel": "Get the new launcher" } } }
                """ );
        AnnouncementManager.EndOfLife eol = s.endOfLife();
        assertNotNull( eol );
        assertEquals( "No longer updated.", eol.getMessage() );
        assertEquals( "https://example.com/new", eol.getUrl() );
        assertEquals( "Get the new launcher", eol.getLinkLabel() );

        AnnouncementManager.setStateForTesting( s );
        assertEquals( eol, AnnouncementManager.getEndOfLife() );
    }

    @Test
    void endOfLifeWithoutUrlHasNoButtonAndDefaultLabel()
    {
        AnnouncementManager.EndOfLife eol = parse( """
                { "java": { "endOfLife": { "message": "No longer updated." } } }
                """ ).endOfLife();
        assertNotNull( eol );
        assertNull( eol.getUrl() );
        assertNull( eol.getLinkLabel() );
    }

    @Test
    void endOfLifeRejectsUrlsThatAreNotHttps()
    {
        for ( String url : new String[] { "http://example.com", "file:///C:/Windows", "javascript:alert(1)",
                "ftp://example.com", "https:relative", "https://", "not a url", "" } ) {
            JsonObject object = new JsonObject();
            object.addProperty( "message", "m" );
            object.addProperty( "url", url );
            AnnouncementManager.EndOfLife eol = AnnouncementManager.parseEndOfLife( object );
            assertNotNull( eol, url );
            assertNull( eol.getUrl(), url );
        }
        assertEquals( "HTTPS://Example.com/a", AnnouncementManager.httpsUrlOrNull( " HTTPS://Example.com/a " ) );
    }

    @Test
    void endOfLifeNeedsANonBlankStringMessage()
    {
        for ( String eol : new String[] { "{}", "{ \"message\": \"\" }", "{ \"message\": \"   \" }",
                "{ \"message\": \"\\u202E\\n\\t\" }", "{ \"message\": 5 }", "{ \"message\": null }",
                "\"just text\"", "[]" } ) {
            AnnouncementManager.State s = parse( "{ \"java\": { \"endOfLife\": " + eol + " } }" );
            assertNull( s.endOfLife(), eol );
        }
    }

    @Test
    void endOfLifeAtTopLevelIsIgnored()
    {
        assertNull( parse( "{ \"endOfLife\": { \"message\": \"m\" } }" ).endOfLife() );
    }

    @Test
    void endOfLifeWrongTypedFieldsAreIgnored()
    {
        AnnouncementManager.EndOfLife eol = parse( """
                { "java": { "endOfLife": { "message": "m", "url": 5, "linkLabel": [ "x" ] } } }
                """ ).endOfLife();
        assertNotNull( eol );
        assertEquals( "m", eol.getMessage() );
        assertNull( eol.getUrl() );
        assertNull( eol.getLinkLabel() );
    }

    @Test
    void endOfLifeTextLosesControlAndBidiCharacters()
    {
        AnnouncementManager.EndOfLife eol = parse( """
                { "java": { "endOfLife": {
                    "message": "  Line\\none\\u0007 \\u202Eevil\\u202C \\u2066x\\u2069\\u200F\\u061C ",
                    "url": "https://example.com", "linkLabel": "\\u200EGo\\u0000" } } }
                """ ).endOfLife();
        assertNotNull( eol );
        assertEquals( "Lineone evil x", eol.getMessage() );
        assertEquals( "Go", eol.getLinkLabel() );
    }

    @Test
    void blankLabelFallsBackToDefault()
    {
        AnnouncementManager.EndOfLife eol = parse( """
                { "java": { "endOfLife": { "message": "m", "linkLabel": " \\u202A " } } }
                """ ).endOfLife();
        assertNotNull( eol );
        assertNull( eol.getLinkLabel() );
    }

    @Test
    void endOfLifeTextIsCapped()
    {
        String longMessage = "a".repeat( 600 );
        String longLabel = "b".repeat( 60 );
        AnnouncementManager.EndOfLife eol = parse( "{ \"java\": { \"endOfLife\": { \"message\": \""
                + longMessage + "\", \"linkLabel\": \"" + longLabel + "\" } } }" ).endOfLife();
        assertNotNull( eol );
        assertEquals( AnnouncementManager.END_OF_LIFE_MESSAGE_MAX, eol.getMessage().length() );
        assertEquals( AnnouncementManager.END_OF_LIFE_LABEL_MAX, eol.getLinkLabel().length() );
    }

    @Test
    void capCountsCodePointsAndNeverSplitsASurrogatePair()
    {
        String emoji = new String( Character.toChars( 0x1F600 ) );
        String text = emoji.repeat( 50 );
        String capped = AnnouncementManager.cleanText( text, 40 );
        assertNotNull( capped );
        assertEquals( 40, capped.codePointCount( 0, capped.length() ) );
        assertEquals( 80, capped.length() );
        assertFalse( Character.isHighSurrogate( capped.charAt( capped.length() - 1 ) ) );
    }

    @Test
    void endOfLifeDoesNotChangeTheOtherKeys()
    {
        AnnouncementManager.State s = parse( """
                { "home": "H", "java": { "endOfLife": { "message": "m" } } }
                """ );
        assertEquals( "H", s.home() );
        assertNotNull( s.endOfLife() );
    }
}
