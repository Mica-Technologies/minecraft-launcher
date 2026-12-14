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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Linux desktop notification command line: text from packs must never be read as an option
 * or rendered as markup.
 */
class NotificationManagerCommandTest
{
    @Test
    void optionsEndBeforeTheTitle()
    {
        List< String > cmd = NotificationManager.notifySendCommand( "--icon=/tmp/x", "-u critical", false );
        int end = cmd.indexOf( "--" );
        assertTrue( end > 0 );
        assertEquals( "--icon=/tmp/x", cmd.get( end + 1 ) );
        assertEquals( "-u critical", cmd.get( end + 2 ) );
        assertEquals( end + 3, cmd.size() );
    }

    @Test
    void theBodyIsNotRenderedAsMarkup()
    {
        List< String > cmd = NotificationManager.notifySendCommand( "Pack", "<a href=\"x\">click</a> & go", false );
        assertEquals( "&lt;a href=\"x\"&gt;click&lt;/a&gt; &amp; go", cmd.get( cmd.size() - 1 ) );
    }

    @Test
    void controlAndDirectionCharactersAreRemovedAndTheTitleIsOneLine()
    {
        List< String > cmd = NotificationManager.notifySendCommand( "A\u202Eb\nc\u0007", null, true );
        String title = cmd.get( cmd.size() - 1 );
        assertFalse( title.contains( "\u202E" ) );
        assertFalse( title.contains( "\n" ) );
        assertFalse( title.contains( "\u0007" ) );
        assertTrue( cmd.contains( "--urgency=critical" ) );
    }

    @Test
    void aLongBodyIsCapped()
    {
        List< String > cmd = NotificationManager.notifySendCommand( "t", "x".repeat( 50_000 ), false );
        assertTrue( cmd.get( cmd.size() - 1 ).length() <= NotificationManager.MAX_NOTIFY_BODY_CHARS + 1 );
    }
}
