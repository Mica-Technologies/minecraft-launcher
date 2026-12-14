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
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Join links: the vanilla id is checked before anything is asked or stored, and a pack starts only when confirmed. */
class LauncherUriHandlerVanillaIdTest
{
    private static JsonObject version( String id )
    {
        JsonObject version = new JsonObject();
        version.addProperty( "id", id );
        return version;
    }

    @Test
    void realVersionIdsLookPlausible()
    {
        for ( String id : List.of( "1.20.1", "24w14a", "1.14 Pre-Release 1", "rd-132211", "b1.7.3", "26.1-snapshot-1" ) ) {
            assertTrue( LauncherUriHandler.isPlausibleVanillaId( id ), id );
        }
    }

    @Test
    void oddIdsAreRefusedBeforeAnyLookup()
    {
        for ( String id : new String[]{ null, "", " 1.20", "../../x", "1.20/../..", "a\u202Eb", "x".repeat( 65 ),
                                        "1.20\n", "<script>", "1.20;rm" } ) {
            assertFalse( LauncherUriHandler.isPlausibleVanillaId( id ), String.valueOf( id ) );
        }
    }

    @Test
    void onlyAnIdMojangListsIsAccepted()
    {
        List< JsonObject > versions = List.of( version( "1.20.1" ), version( "1.21" ) );
        assertTrue( LauncherUriHandler.isListedVanillaId( "1.21", versions ) );
        assertFalse( LauncherUriHandler.isListedVanillaId( "1.21.99", versions ) );
        assertFalse( LauncherUriHandler.isListedVanillaId( "1.21", List.of() ) );
        assertFalse( LauncherUriHandler.isListedVanillaId( null, versions ) );
    }

    /** After a join link installs a pack, it starts only when the user confirms. */
    @Test
    void aJoinedPackStartsOnlyAfterConfirmation()
    {
        List< String > started = new java.util.ArrayList<>();
        assertFalse( LauncherUriHandler.launchIfConfirmed( "Pack", pack -> false, started::add ) );
        assertTrue( started.isEmpty() );
        assertTrue( LauncherUriHandler.launchIfConfirmed( "Pack", pack -> true, started::add ) );
        assertTrue( started.contains( "Pack" ) );
        assertFalse( LauncherUriHandler.launchIfConfirmed( (String) null, pack -> true, started::add ) );
    }

    /** A long pack name cannot push the host out of the confirmation header. */
    @Test
    void theJoinHeaderAlwaysNamesTheHost()
    {
        String header = LauncherUriHandler.joinLaunchHeader( "N".repeat( 500 ),
                                                              "https://packs.example.com/p.json" );
        String shown = com.micatechnologies.minecraft.launcher.gui.GUIUtilities.sanitizeDialogHeader( header );
        assertTrue( shown.contains( "packs.example.com" ), shown );

        String longHost = "a".repeat( 200 ) + ".example.com";
        String shownLong = com.micatechnologies.minecraft.launcher.gui.GUIUtilities.sanitizeDialogHeader(
                LauncherUriHandler.joinLaunchHeader( "Pack", "https://" + longHost + "/p.json" ) );
        assertTrue( shownLong.contains( ".example.com" ), shownLong );
    }
}
