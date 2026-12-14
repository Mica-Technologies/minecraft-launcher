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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.launcher.utilities.UntrustedText;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Checks a tool call's arguments against the tool's own input schema, and describes them for
 * the consent prompt.
 * <p>
 * <b>Only what the schema declares is accepted.</b> A call that carries an argument the tool
 * does not declare is refused before any prompt, so every value the tool will act on is one the
 * prompt can name. Each declared value must be a single primitive of the declared type and no
 * longer than {@link #MAX_VALUE_LENGTH}.
 * <p>
 * <b>The prompt is built from the schema, not from the request.</b> {@link #consentLines} lists
 * the declared fields that are present, in the schema's order, one per line. Every value is
 * cleaned of control and bidirectional characters and shortened in the middle, never at the
 * end, so the end of a URL stays visible; a field whose name ends in {@code url} also gets a
 * line naming its host on its own.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2026.12
 */
public final class McpToolArguments
{
    /** Longest argument value accepted, in characters. */
    public static final int MAX_VALUE_LENGTH = 4096;

    /** Longest value shown on one consent line before it is shortened in the middle. */
    public static final int MAX_SHOWN_VALUE_LENGTH = 160;

    /** Longest host shown on its own consent line. */
    private static final int MAX_SHOWN_HOST_LENGTH = 120;

    /**
     * One line of the consent prompt.
     *
     * @param name   the schema field the line is about
     * @param value  the cleaned, shortened value to show
     * @param isHost whether the line names the host of the field's URL rather than the value
     *
     * @since 2026.12
     */
    public record ConsentLine( String name, String value, boolean isHost )
    {
    }

    /**
     * Not instantiable.
     */
    private McpToolArguments()
    {
        throw new AssertionError( "McpToolArguments is a utility class and must not be instantiated" );
    }

    /**
     * Returns why a call's arguments do not fit the tool's schema, or {@code null} when they do.
     *
     * @param tool      the tool being called
     * @param arguments the call's arguments; {@code null} reads as none
     *
     * @return a reason to refuse the call, naming the offending argument, or {@code null}
     *
     * @since 2026.12
     */
    public static String rejection( McpTool tool, JsonObject arguments )
    {
        if ( arguments == null || arguments.isEmpty() ) {
            return null;
        }
        JsonObject properties = propertiesOf( tool );
        for ( Map.Entry< String, JsonElement > entry : arguments.entrySet() ) {
            String key = entry.getKey();
            JsonElement value = entry.getValue();
            if ( !properties.has( key ) || !properties.get( key ).isJsonObject() ) {
                return "Unknown argument: " + shownName( key ) + ". This tool accepts only the "
                        + "arguments in its input schema.";
            }
            String type = typeOf( properties.getAsJsonObject( key ) );
            if ( value == null || value.isJsonNull() ) {
                continue;
            }
            if ( !value.isJsonPrimitive() ) {
                return "Argument " + key + " must be a single " + type + " value.";
            }
            JsonPrimitive primitive = value.getAsJsonPrimitive();
            if ( "boolean".equals( type ) && !primitive.isBoolean() ) {
                String text = primitive.getAsString().trim();
                if ( !"true".equalsIgnoreCase( text ) && !"false".equalsIgnoreCase( text ) ) {
                    return "Argument " + key + " must be true or false.";
                }
            }
            if ( primitive.getAsString().length() > MAX_VALUE_LENGTH ) {
                return "Argument " + key + " is longer than " + MAX_VALUE_LENGTH + " characters.";
            }
        }
        return null;
    }

    /**
     * Lists the declared arguments present in a call, in the schema's order, as consent lines.
     * A field whose name ends in {@code url} (any case) is preceded by a line naming its host.
     *
     * @param tool      the tool being called
     * @param arguments the call's arguments; {@code null} reads as none
     *
     * @return the lines; empty when the call carries no declared argument
     *
     * @since 2026.12
     */
    public static List< ConsentLine > consentLines( McpTool tool, JsonObject arguments )
    {
        List< ConsentLine > lines = new ArrayList<>();
        if ( arguments == null || arguments.isEmpty() ) {
            return lines;
        }
        for ( String key : propertiesOf( tool ).keySet() ) {
            JsonElement value = arguments.get( key );
            if ( value == null || value.isJsonNull() || !value.isJsonPrimitive() ) {
                continue;
            }
            String text = value.getAsString();
            if ( key.toLowerCase( Locale.ROOT ).endsWith( "url" ) ) {
                lines.add( new ConsentLine( key, hostShownFor( text ), true ) );
            }
            lines.add( new ConsentLine( key, shortenMiddle( UntrustedText.singleLine( text, MAX_VALUE_LENGTH ),
                                                            MAX_SHOWN_VALUE_LENGTH ), false ) );
        }
        return lines;
    }

    /**
     * Returns the scope a session grant for this call is limited to: the declared arguments
     * present in the call, in schema order, as a compact JSON array of {@code [name, value]}
     * pairs (values trimmed). JSON quoting keeps any two different calls apart, whatever
     * characters their values hold. A later call is covered by the grant only when its scope
     * is identical, so "Allow for this session" approves repeating this exact call, not the
     * tool with any arguments.
     *
     * @param tool      the tool being called
     * @param arguments the call's arguments; {@code null} reads as none
     *
     * @return the scope; {@code ""} when the call carries no declared argument
     *
     * @since 2026.12
     */
    public static String grantScope( McpTool tool, JsonObject arguments )
    {
        if ( arguments == null || arguments.isEmpty() ) {
            return "";
        }
        com.google.gson.JsonArray scope = new com.google.gson.JsonArray();
        for ( String key : propertiesOf( tool ).keySet() ) {
            JsonElement value = arguments.get( key );
            if ( value == null || value.isJsonNull() || !value.isJsonPrimitive() ) {
                continue;
            }
            com.google.gson.JsonArray pair = new com.google.gson.JsonArray();
            pair.add( key );
            pair.add( value.getAsString().trim() );
            scope.add( pair );
        }
        return scope.isEmpty() ? "" : scope.toString();
    }

    /**
     * Shortens text by cutting its middle, keeping the start and the end.
     *
     * @param text     the text
     * @param maxChars the longest result
     *
     * @return the text, or its start and end joined by an ellipsis
     *
     * @since 2026.12
     */
    public static String shortenMiddle( String text, int maxChars )
    {
        if ( text == null ) {
            return "";
        }
        if ( text.length() <= maxChars || maxChars < 5 ) {
            return text;
        }
        int keep = maxChars - 1;
        int head = keep / 2;
        int tail = keep - head;
        int headEnd = head;
        if ( Character.isHighSurrogate( text.charAt( headEnd - 1 ) ) ) {
            headEnd--;
        }
        int tailStart = text.length() - tail;
        if ( Character.isLowSurrogate( text.charAt( tailStart ) ) ) {
            tailStart++;
        }
        return text.substring( 0, headEnd ) + "…" + text.substring( tailStart );
    }

    /**
     * Returns the host of a URL as the prompt should show it.
     *
     * @param url the URL text
     *
     * @return the lower-case host, or {@code "?"} when the text has none
     */
    private static String hostShownFor( String url )
    {
        try {
            String host = URI.create( url.trim() ).getHost();
            if ( host != null && !host.isBlank() ) {
                return UntrustedText.singleLine( host.toLowerCase( Locale.ROOT ), MAX_SHOWN_HOST_LENGTH );
            }
        }
        catch ( Exception ignored ) {
            // Not a URL the launcher could parse; the gate before the prompt refuses those.
        }
        return "?";
    }

    /**
     * Returns a tool's declared properties.
     *
     * @param tool the tool
     *
     * @return the schema's {@code properties} object; empty when the schema has none
     */
    private static JsonObject propertiesOf( McpTool tool )
    {
        JsonObject schema = tool == null ? null : tool.inputSchema();
        if ( schema != null && schema.has( "properties" ) && schema.get( "properties" ).isJsonObject() ) {
            return schema.getAsJsonObject( "properties" );
        }
        return new JsonObject();
    }

    /**
     * Returns a property's declared type.
     *
     * @param property the property's schema
     *
     * @return the type name; {@code "string"} when none is declared
     */
    private static String typeOf( JsonObject property )
    {
        if ( property.has( "type" ) && property.get( "type" ).isJsonPrimitive() ) {
            return property.get( "type" ).getAsString();
        }
        return "string";
    }

    /**
     * Returns an unknown argument's name as it may appear in an error message.
     *
     * @param key the name the client sent
     *
     * @return the cleaned, shortened name
     */
    private static String shownName( String key )
    {
        return "\"" + UntrustedText.singleLine( key, 64 ) + "\"";
    }
}
