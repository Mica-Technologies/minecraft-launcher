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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Invites carry only manifest URLs other people can use. */
class InviteLinkScopeTest
{
    @Test
    void localAndCredentialedUrlsAreNotShared()
    {
        assertNull( DiscordRpcUtility.buildInviteLink( "file:///home/deck/.MicaMinecraftLauncher/x.mmcjson" ) );
        assertNull( DiscordRpcUtility.buildInviteLink( "http://example.com/pack.json" ) );
        assertNull( DiscordRpcUtility.buildInviteLink( "https://user:pw@example.com/pack.json" ) );
        assertNull( DiscordRpcUtility.buildInviteLink( "C:\\packs\\pack.json" ) );
        assertNull( DiscordRpcUtility.buildInviteLink( " " ) );
    }

    @Test
    void anHttpsManifestIsShared()
    {
        assertNotNull( DiscordRpcUtility.buildInviteLink( "https://example.com/pack.json" ) );
    }
}
