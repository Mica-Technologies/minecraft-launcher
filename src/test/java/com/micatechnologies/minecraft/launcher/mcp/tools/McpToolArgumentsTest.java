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

package com.micatechnologies.minecraft.launcher.mcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.mcp.approval.McpRiskClass;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers {@link McpToolArguments}: arguments must fit the tool's schema, and the consent lines
 * come from the schema in its order.
 */
class McpToolArgumentsTest
{
    /** A tool with a string {@code friendlyName}, a string {@code remoteUrl} and a boolean. */
    private static final McpTool TOOL = new McpTool()
    {
        @Override
        public String name() { return "stub"; }

        @Override
        public String title() { return "stub"; }

        @Override
        public String description() { return "stub"; }

        @Override
        public JsonObject inputSchema()
        {
            JsonObject properties = new JsonObject();
            properties.add( "friendlyName", typed( "string" ) );
            properties.add( "remoteUrl", typed( "string" ) );
            properties.add( "enabled", typed( "boolean" ) );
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

    private static JsonObject typed( String type )
    {
        JsonObject property = new JsonObject();
        property.addProperty( "type", type );
        return property;
    }

    @Test
    void declaredArgumentsAreAccepted()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", "Pack" );
        arguments.addProperty( "enabled", true );
        assertNull( McpToolArguments.rejection( TOOL, arguments ) );
        assertNull( McpToolArguments.rejection( TOOL, new JsonObject() ) );
        assertNull( McpToolArguments.rejection( TOOL, null ) );
    }

    @Test
    void anUndeclaredArgumentIsRefused()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", "Pack" );
        arguments.addProperty( "a", "" );
        String rejection = McpToolArguments.rejection( TOOL, arguments );
        assertNotNull( rejection );
        assertTrue( rejection.contains( "\"a\"" ) );
    }

    @Test
    void anUndeclaredArgumentNameIsShownCleanAndShort()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "x\n".repeat( 200 ), "" );
        String rejection = McpToolArguments.rejection( TOOL, arguments );
        assertFalse( rejection.contains( "\n" ) );
        assertTrue( rejection.length() < 200 );
    }

    @Test
    void aToolWithoutPropertiesAcceptsNoArguments()
    {
        McpTool bare = new McpTool()
        {
            @Override public String name() { return "bare"; }
            @Override public String title() { return "bare"; }
            @Override public String description() { return "bare"; }
            @Override public JsonObject inputSchema() { return new JsonObject(); }
            @Override public McpRiskClass riskClass() { return McpRiskClass.READ_ONLY; }
            @Override public McpToolResult invoke( McpCallContext c, JsonObject a ) { return McpToolResult.text( "" ); }
        };
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "x", "y" );
        assertNotNull( McpToolArguments.rejection( bare, arguments ) );
        assertNull( McpToolArguments.rejection( bare, new JsonObject() ) );
    }

    @Test
    void structuredValuesAreRefused()
    {
        JsonObject arguments = new JsonObject();
        arguments.add( "friendlyName", new JsonArray() );
        assertNotNull( McpToolArguments.rejection( TOOL, arguments ) );

        JsonObject nested = new JsonObject();
        nested.add( "remoteUrl", new JsonObject() );
        assertNotNull( McpToolArguments.rejection( TOOL, nested ) );
    }

    @Test
    void aBooleanMustReadAsTrueOrFalse()
    {
        JsonObject text = new JsonObject();
        text.addProperty( "enabled", "true" );
        assertNull( McpToolArguments.rejection( TOOL, text ) );

        JsonObject other = new JsonObject();
        other.addProperty( "enabled", "maybe" );
        assertNotNull( McpToolArguments.rejection( TOOL, other ) );
    }

    @Test
    void anOverlongValueIsRefused()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "friendlyName", "x".repeat( McpToolArguments.MAX_VALUE_LENGTH + 1 ) );
        assertNotNull( McpToolArguments.rejection( TOOL, arguments ) );
    }

    @Test
    void consentLinesFollowTheSchemaAndNameTheHost()
    {
        JsonObject arguments = new JsonObject();
        arguments.addProperty( "remoteUrl", "https://Mods.Example.com/a.jar" );
        arguments.addProperty( "friendlyName", "Pack" );

        List< McpToolArguments.ConsentLine > lines = McpToolArguments.consentLines( TOOL, arguments );
        assertEquals( 3, lines.size() );
        assertEquals( "friendlyName", lines.get( 0 ).name() );
        assertTrue( lines.get( 1 ).isHost() );
        assertEquals( "mods.example.com", lines.get( 1 ).value() );
        assertEquals( "https://Mods.Example.com/a.jar", lines.get( 2 ).value() );
    }

    @Test
    void shorteningKeepsBothEnds()
    {
        String shortened = McpToolArguments.shortenMiddle( "start" + "-".repeat( 100 ) + "end", 20 );
        assertEquals( 20, shortened.length() );
        assertTrue( shortened.startsWith( "start" ) );
        assertTrue( shortened.endsWith( "end" ) );
        assertEquals( "short", McpToolArguments.shortenMiddle( "short", 20 ) );
    }

    /** Two different calls never share a grant scope, whatever their values contain. */
    @Test
    void differentCallsHaveDifferentGrantScopes()
    {
        JsonObject joined = new JsonObject();
        joined.addProperty( "friendlyName", "x\u0000remoteUrl=y" );
        JsonObject split = new JsonObject();
        split.addProperty( "friendlyName", "x" );
        split.addProperty( "remoteUrl", "y" );
        org.junit.jupiter.api.Assertions.assertNotEquals( McpToolArguments.grantScope( TOOL, joined ),
                                                          McpToolArguments.grantScope( TOOL, split ) );

        JsonObject same = new JsonObject();
        same.addProperty( "remoteUrl", "y" );
        same.addProperty( "friendlyName", " x " );
        org.junit.jupiter.api.Assertions.assertEquals( McpToolArguments.grantScope( TOOL, split ),
                                                       McpToolArguments.grantScope( TOOL, same ),
                                                       "schema order and trimmed values" );
        org.junit.jupiter.api.Assertions.assertEquals( "", McpToolArguments.grantScope( TOOL, new JsonObject() ) );
    }
}
