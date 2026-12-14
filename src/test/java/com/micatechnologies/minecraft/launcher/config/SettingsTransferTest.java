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

package com.micatechnologies.minecraft.launcher.config;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.micatechnologies.minecraft.launcher.consts.ConfigConstants;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a settings export carries and what a settings import may change. */
class SettingsTransferTest
{
    private static JsonObject json( String text )
    {
        return JsonParser.parseString( text ).getAsJsonObject();
    }

    @Test
    void anExportCarriesNoSecretOrTrustSetting()
    {
        JsonObject config = json( "{\"theme\":\"dark\",\"maxRAM\":4096,\"mcpToken\":\"secret\","
                                          + "\"curseForgeApiKey\":\"k\",\"defaultAccountUuid\":\"u\","
                                          + "\"mcpServerEnabled\":true,\"mcpToolPolicies\":\"{}\","
                                          + "\"jvmArgs\":\"-javaagent:x.jar\",\"proxyHost\":\"h\","
                                          + "\"uriHandlerEnabled\":true,\"modpacks\":[\"a\"]}" );
        JsonObject exported = SettingsTransfer.exportable( config );
        exported.remove( ConfigConstants.CONFIG_VERSION_KEY );
        assertEquals( json( "{\"theme\":\"dark\",\"maxRAM\":4096}" ), exported );
    }

    @Test
    void noSensitiveKeyIsTransferable()
    {
        for ( String key : List.of( ConfigConstants.MCP_TOKEN_KEY, ConfigConstants.MCP_SERVER_ENABLED_KEY,
                                    ConfigConstants.MCP_TOOL_POLICIES_KEY, ConfigConstants.MCP_TOOL_POLICIES_MAC_KEY,
                                    ConfigConstants.MCP_ALLOW_STATE_CHANGES_KEY,
                                    ConfigConstants.MCP_AUTO_APPROVE_READ_ONLY_KEY, ConfigConstants.MCP_PORT_KEY,
                                    ConfigConstants.CURSEFORGE_API_KEY_KEY, ConfigConstants.DEFAULT_ACCOUNT_UUID_KEY,
                                    ConfigConstants.JVM_ARGS_KEY, ConfigConstants.PROXY_HOST_KEY,
                                    ConfigConstants.URI_HANDLER_ENABLED_KEY, ConfigConstants.MOD_PACKS_INSTALLED_KEY,
                                    ConfigConstants.ACCOUNT_OVERRIDE_BY_PACK_KEY,
                                    ConfigConstants.DEFAULT_SCAN_FREQUENCY_KEY ) ) {
            assertFalse( SettingsTransfer.TRANSFERABLE_KEYS.contains( key ), key );
        }
    }

    @Test
    void anImportPlansOnlyTransferableChangesAndListsTheRest()
    {
        JsonObject current = json( "{\"theme\":\"light\",\"maxRAM\":4096,\"debug\":false}" );
        JsonObject file = json( "{\"theme\":\"dark\",\"maxRAM\":4096,\"mcpServerEnabled\":true,"
                                        + "\"mcpToolPolicies\":\"{\\\"launch_modpack\\\":\\\"ALWAYS_ALLOW\\\"}\","
                                        + "\"jvmArgs\":\"-javaagent:agent.jar\",\"debug\":\"yes\"}" );
        SettingsTransfer.Plan plan = SettingsTransfer.plan( current, file );

        assertEquals( List.of( new SettingsTransfer.Change( "theme", "light", "dark" ) ), plan.changes() );
        assertTrue( plan.skipped().containsAll( List.of( "mcpServerEnabled", "mcpToolPolicies", "jvmArgs", "debug" ) ) );

        SettingsTransfer.apply( current, plan );
        assertEquals( json( "{\"theme\":\"dark\",\"maxRAM\":4096,\"debug\":false}" ), current );
    }

    @Test
    void aFileThatChangesNothingSaysSo()
    {
        JsonObject current = json( "{\"theme\":\"dark\"}" );
        assertFalse( SettingsTransfer.plan( current, json( "{\"theme\":\"dark\",\"mcpToken\":\"x\"}" ) )
                                     .changesAnything() );
    }

    @Test
    void overlongOrNestedValuesAreSkipped()
    {
        SettingsTransfer.Plan plan = SettingsTransfer.plan( new JsonObject(), json(
                "{\"theme\":\"" + "a".repeat( SettingsTransfer.MAX_VALUE_LENGTH + 1 ) + "\",\"localeOverride\":{\"x\":1}}" ) );
        assertFalse( plan.changesAnything() );
        assertEquals( 2, plan.skipped().size() );
    }

    @Test
    void aFileWithoutAnObjectIsRefused()
    {
        assertThrows( IllegalArgumentException.class, () -> SettingsTransfer.plan( new JsonObject(), null ) );
    }

    @Test
    void anOldExportCannotSwitchInvitesBackOn()
    {
        JsonObject current = new JsonObject();
        current.addProperty( ConfigConstants.DISCORD_INVITES_ENABLE_KEY, false );
        JsonObject old = new JsonObject();
        old.addProperty( ConfigConstants.DISCORD_INVITES_ENABLE_KEY, true );

        SettingsTransfer.Plan plan = SettingsTransfer.plan( current, old );
        assertTrue( plan.changes().isEmpty() );
        assertTrue( plan.skipped().contains( ConfigConstants.DISCORD_INVITES_ENABLE_KEY ) );
    }

    @Test
    void aNewExportCarriesTheInvitesChoice()
    {
        JsonObject chosen = new JsonObject();
        chosen.addProperty( ConfigConstants.DISCORD_INVITES_ENABLE_KEY, true );
        JsonObject exported = SettingsTransfer.exportable( chosen );
        assertEquals( ConfigConstants.CONFIG_VERSION, exported.get( ConfigConstants.CONFIG_VERSION_KEY ).getAsInt() );

        JsonObject current = new JsonObject();
        current.addProperty( ConfigConstants.DISCORD_INVITES_ENABLE_KEY, false );
        SettingsTransfer.Plan plan = SettingsTransfer.plan( current, exported );
        assertEquals( 1, plan.changes().size() );
        assertFalse( plan.skipped().contains( ConfigConstants.CONFIG_VERSION_KEY ) );
    }
}
