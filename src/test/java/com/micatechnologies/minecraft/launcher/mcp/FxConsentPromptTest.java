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

package com.micatechnologies.minecraft.launcher.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.mcp.approval.McpRiskClass;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpCallContext;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpTool;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpToolResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the text {@link FxConsentPrompt} puts in the consent dialog: the arguments, listed
 * from the tool's schema one per line, and the client's name.
 *
 * <p>Showing the dialog itself needs an FX toolkit; the decision logic around it (timeout
 * denies, dismiss denies, which button maps to which answer) is exercised through
 * {@code LauncherMcpAuthorizerTest}'s stub prompt.</p>
 */
class FxConsentPromptTest
{
    /** A tool declaring {@code friendlyName} then {@code url}, in that order. */
    private static final McpTool TOOL = new McpTool()
    {
        @Override
        public String name() { return "install_modpack"; }

        @Override
        public String title() { return "Install"; }

        @Override
        public String description() { return "Install"; }

        @Override
        public JsonObject inputSchema()
        {
            JsonObject name = new JsonObject();
            name.addProperty( "type", "string" );
            JsonObject url = new JsonObject();
            url.addProperty( "type", "string" );
            JsonObject properties = new JsonObject();
            properties.add( "friendlyName", name );
            properties.add( "url", url );
            JsonObject schema = new JsonObject();
            schema.addProperty( "type", "object" );
            schema.add( "properties", properties );
            return schema;
        }

        @Override
        public McpRiskClass riskClass() { return McpRiskClass.MUTATING; }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            return McpToolResult.text( "" );
        }
    };

    @Test
    void anEmptyArgumentObjectSaysSoRatherThanRenderingNothing()
    {
        assertFalse( FxConsentPrompt.describeArguments( TOOL, new JsonObject() ).isBlank() );
        assertFalse( FxConsentPrompt.describeArguments( TOOL, null ).isBlank() );
    }

    @Test
    void argumentsAreListedOnePerLineInSchemaOrder()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "url", "https://packs.example.com/p.json" );
        arguments.addProperty( "friendlyName", "All the Mods 9" );

        String text = FxConsentPrompt.describeArguments( TOOL, arguments );
        String[] lines = text.substring( 1 ).split( "\n" );
        assertEquals( 3, lines.length );
        assertTrue( lines[ 0 ].endsWith( "friendlyName: All the Mods 9" ) );
        assertTrue( lines[ 1 ].endsWith( ": packs.example.com" ), lines[ 1 ] );
        assertTrue( lines[ 2 ].endsWith( "url: https://packs.example.com/p.json" ) );
    }

    @Test
    void theUrlAlwaysShowsEvenAfterManyOtherKeys()
    {
        JsonObject arguments = new JsonObject();
        for ( char c = 'a'; c <= 'h'; c++ ) {
            arguments.addProperty( String.valueOf( c ), "" );
        }
        arguments.addProperty( "url", "https://other.example/p.json" );

        String text = FxConsentPrompt.describeArguments( TOOL, arguments );
        assertTrue( text.contains( "other.example" ) );
        assertFalse( text.contains( "a: " ) );
    }

    @Test
    void aLongUrlKeepsItsEnd()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "url", "https://packs.example.com/" + "x".repeat( 400 ) + "/final.json" );

        String text = FxConsentPrompt.describeArguments( TOOL, arguments );
        assertTrue( text.contains( "/final.json" ) );
        assertTrue( text.contains( "…" ) );
    }

    @Test
    void aValueCannotAddLinesOrReorderText()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", "Pack\n  url: https://trusted.example/‮other" );

        String text = FxConsentPrompt.describeArguments( TOOL, arguments );
        assertEquals( 1, text.substring( 1 ).split( "\n" ).length );
        assertFalse( text.contains( "‮" ) );
    }

    @Test
    void structuredValuesAreNotListed()
    {
        JsonObject arguments = new JsonObject();
        arguments.add( "friendlyName", new JsonArray() );
        assertFalse( FxConsentPrompt.describeArguments( TOOL, arguments ).contains( "friendlyName" ) );
    }

    @Test
    void theClientNameIsShortAndOnOneLine()
    {
        String shown = FxConsentPrompt.clientNameShown( "Claude\nCode " + "x".repeat( 500 ) );
        assertFalse( shown.contains( "\n" ) );
        assertTrue( shown.length() <= FxConsentPrompt.MAX_CLIENT_NAME_LENGTH );
        assertEquals( "?", FxConsentPrompt.clientNameShown( "‮\u0007" ) );
    }
}
