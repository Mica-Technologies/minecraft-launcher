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

import java.util.List;

/**
 * The read-only MCP tools — the plan's section 7.1.
 * <p>
 * Every tool here is a thin adapter over {@link McpLauncherView}: it reads the argument it
 * needs, asks the view, and formats the answer. They hold no launcher state of their own, and
 * the view they depend on cannot surface a token, a UUID, or a filesystem path, so there is no
 * path from any of them to a credential.
 * <p>
 * A tool that cannot do what was asked returns {@link McpToolResult#error} rather than
 * throwing. The message says what went wrong in terms the model can act on — "no pack named X"
 * rather than a stack trace — because the model's next move should be to correct itself, not
 * to give up.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 3.0
 */
public final class ReadOnlyTools
{
    /** Envelope source for data taken from modpack manifests. */
    static final String SOURCE_PACKS = "modpack manifests";

    /** Envelope source for one pack's raw manifest. */
    static final String SOURCE_MANIFEST = "modpack manifest";

    /** Envelope source for crash report text. */
    static final String SOURCE_CRASH = "game crash report";

    /** Envelope source for the diagnosis, which mixes both. */
    static final String SOURCE_CRASH_AND_PACK = "game crash report and modpack manifest";

    /** Most crash-report characters returned; a longer report keeps its end, where the cause is. */
    static final int MAX_CRASH_REPORT_CHARS = 256 * 1024;

    /**
     * Returns at most {@link #MAX_CRASH_REPORT_CHARS} of a crash report, from its end.
     *
     * @param text the report text, possibly {@code null}
     *
     * @return the text, or its end preceded by a note that the start was cut
     */
    static String tailOf( String text )
    {
        if ( text == null || text.length() <= MAX_CRASH_REPORT_CHARS ) {
            return text;
        }
        int start = text.length() - MAX_CRASH_REPORT_CHARS;
        if ( Character.isLowSurrogate( text.charAt( start ) ) ) {
            start++;
        }
        return "[start of report cut]\n" + text.substring( start );
    }

    /**
     * Registers every read-only tool against a view.
     *
     * @param registry the registry to populate
     * @param view     the launcher state the tools may read
     *
     * @throws IllegalArgumentException if either argument is {@code null}
     * @since 3.0
     */
    public static void registerAll( McpToolRegistry registry, McpLauncherView view )
    {
        if ( registry == null || view == null ) {
            throw new IllegalArgumentException( "A registry and a launcher view are required" );
        }
        registry.register( new ListModpacks( view ) );
        registry.register( new GetModpackInfo( view ) );
        registry.register( new GetModpackManifest( view ) );
        registry.register( new GetCrashReport( view ) );
        registry.register( new DiagnoseLaunchFailure( view ) );
        registry.register( new GetLauncherStatus( view ) );
        registry.register( new ListRunningGames( view ) );
        registry.register( new ListOptionalMods( view ) );
    }

    /**
     * Base class holding the view and the boilerplate every read-only tool shares.
     *
     * @since 3.0
     */
    private abstract static class ViewTool implements McpTool
    {
        /** The launcher state this tool may read. */
        protected final McpLauncherView view;

        /**
         * Constructs a tool.
         *
         * @param view the launcher state this tool may read
         */
        ViewTool( McpLauncherView view )
        {
            this.view = view;
        }

        @Override
        public McpRiskClass riskClass()
        {
            return McpRiskClass.READ_ONLY;
        }

        /**
         * Builds a schema for a tool taking a single required {@code friendlyName} string.
         *
         * @return the input schema
         */
        protected static JsonObject packNameSchema()
        {
            JsonObject name = new JsonObject();
            name.addProperty( "type", "string" );
            name.addProperty( "description", "The modpack's friendly (display) name." );

            JsonObject properties = new JsonObject();
            properties.add( "friendlyName", name );

            JsonArray required = new JsonArray();
            required.add( "friendlyName" );

            JsonObject schema = new JsonObject();
            schema.addProperty( "type", "object" );
            schema.add( "properties", properties );
            schema.add( "required", required );
            return schema;
        }

        /**
         * Builds a schema for a tool taking no arguments.
         *
         * @return the input schema
         */
        protected static JsonObject noArgumentsSchema()
        {
            JsonObject schema = new JsonObject();
            schema.addProperty( "type", "object" );
            schema.add( "properties", new JsonObject() );
            return schema;
        }

        /**
         * Reads the {@code friendlyName} argument.
         *
         * @param arguments the call arguments
         *
         * @return the value, or {@code ""} when absent or not a string
         */
        protected static String friendlyNameOf( JsonObject arguments )
        {
            if ( arguments == null || !arguments.has( "friendlyName" )
                    || !arguments.get( "friendlyName" ).isJsonPrimitive() ) {
                return "";
            }
            return arguments.get( "friendlyName" ).getAsString().trim();
        }
    }

    /** Lists every modpack the launcher knows about. */
    private static final class ListModpacks extends ViewTool
    {
        ListModpacks( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "list_modpacks"; }

        @Override
        public String title() { return "List modpacks"; }

        @Override
        public String description()
        {
            return "Lists every modpack the launcher knows about, both installed and available "
                    + "to install. Returns each pack's friendly name, installed version, latest "
                    + "published version, whether an update is available, mod loader, install "
                    + "state, and whether its author flagged it unstable. Use the friendly name "
                    + "to address a pack in other tools." + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return noArgumentsSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            JsonArray packs = new JsonArray();
            for ( McpLauncherView.PackSummary pack : view.packs() ) {
                JsonObject entry = new JsonObject();
                entry.addProperty( "friendlyName", pack.friendlyName() );
                entry.addProperty( "version", pack.version() );
                entry.addProperty( "latestVersion", pack.latestVersion() );
                entry.addProperty( "updateAvailable", pack.updateAvailable() );
                entry.addProperty( "modLoader", pack.modLoader() );
                entry.addProperty( "installed", pack.installed() );
                entry.addProperty( "unstable", pack.unstable() );
                packs.add( entry );
            }
            JsonObject result = new JsonObject();
            result.add( "modpacks", packs );
            result.addProperty( "count", packs.size() );
            return McpToolResult.untrusted( SOURCE_PACKS, result );
        }
    }

    /** Reports details of one modpack. */
    private static final class GetModpackInfo extends ViewTool
    {
        GetModpackInfo( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "get_modpack_info"; }

        @Override
        public String title() { return "Get modpack info"; }

        @Override
        public String description()
        {
            return "Reports the installed version, the latest published version, whether an "
                    + "update is available, the mod loader, install state and stability flag of "
                    + "one modpack, addressed by its friendly name."
                    + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return packNameSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            String friendlyName = friendlyNameOf( arguments );
            if ( friendlyName.isEmpty() ) {
                return McpToolResult.error( "A friendlyName argument is required." );
            }
            McpLauncherView.PackSummary pack = view.pack( friendlyName );
            if ( pack == null ) {
                return McpToolResult.error( unknownPack( friendlyName ) );
            }
            JsonObject result = new JsonObject();
            result.addProperty( "friendlyName", pack.friendlyName() );
            result.addProperty( "version", pack.version() );
            result.addProperty( "latestVersion", pack.latestVersion() );
            result.addProperty( "updateAvailable", pack.updateAvailable() );
            result.addProperty( "modLoader", pack.modLoader() );
            result.addProperty( "installed", pack.installed() );
            result.addProperty( "unstable", pack.unstable() );
            return McpToolResult.untrusted( SOURCE_PACKS, result );
        }
    }

    /** Returns a modpack's raw manifest JSON. */
    private static final class GetModpackManifest extends ViewTool
    {
        GetModpackManifest( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "get_modpack_manifest"; }

        @Override
        public String title() { return "Get modpack manifest"; }

        @Override
        public String description()
        {
            return "Returns the raw modpack manifest JSON for one pack: its mod, config, "
                    + "resource pack and shader lists, mod loader URLs, and metadata."
                    + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return packNameSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            String friendlyName = friendlyNameOf( arguments );
            if ( friendlyName.isEmpty() ) {
                return McpToolResult.error( "A friendlyName argument is required." );
            }
            String manifest = view.manifestOf( friendlyName );
            if ( manifest == null ) {
                return McpToolResult.error( "No manifest is available for modpack \"" + friendlyName
                                                    + "\". It may not exist, or its manifest may be "
                                                    + "unreachable." );
            }
            return McpToolResult.untrustedText( SOURCE_MANIFEST, manifest );
        }
    }

    /** Returns a modpack's most recent crash report. */
    private static final class GetCrashReport extends ViewTool
    {
        GetCrashReport( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "get_crash_report"; }

        @Override
        public String title() { return "Get crash report"; }

        @Override
        public String description()
        {
            return "Returns the most recent crash report for one modpack, as raw text. "
                    + "Credentials are stripped from the output. Very long reports are cut to "
                    + "their end." + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return packNameSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            String friendlyName = friendlyNameOf( arguments );
            if ( friendlyName.isEmpty() ) {
                return McpToolResult.error( "A friendlyName argument is required." );
            }
            McpLauncherView.CrashInfo crash = view.latestCrashOf( friendlyName );
            if ( crash == null || crash.reportText() == null || crash.reportText().isBlank() ) {
                return McpToolResult.error( "No crash report is available for modpack \""
                                                    + friendlyName + "\"." );
            }
            return McpToolResult.untrustedText( SOURCE_CRASH, tailOf( crash.reportText() ) );
        }
    }

    /**
     * The composite diagnostic tool: crash report, the launcher's own diagnosis, and pack
     * context in one payload.
     * <p>
     * This is the highest-value read-only tool in the plan — it turns "why did my game crash"
     * into a question a model can actually answer, without the user pasting logs around.
     */
    private static final class DiagnoseLaunchFailure extends ViewTool
    {
        DiagnoseLaunchFailure( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "diagnose_launch_failure"; }

        @Override
        public String title() { return "Diagnose launch failure"; }

        @Override
        public String description()
        {
            return "Explains why a modpack failed to launch or crashed. Returns the launcher's "
                    + "own diagnosis (category, summary, suggested fixes) together with the raw "
                    + "crash report and the pack's version and mod loader, so the report can be "
                    + "read in context. Credentials are stripped from the output. Start here for "
                    + "any 'why did my game crash' question." + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return packNameSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            String friendlyName = friendlyNameOf( arguments );
            if ( friendlyName.isEmpty() ) {
                return McpToolResult.error( "A friendlyName argument is required." );
            }
            McpLauncherView.PackSummary pack = view.pack( friendlyName );
            if ( pack == null ) {
                return McpToolResult.error( unknownPack( friendlyName ) );
            }

            JsonObject result = new JsonObject();
            result.addProperty( "friendlyName", pack.friendlyName() );
            result.addProperty( "version", pack.version() );
            result.addProperty( "modLoader", pack.modLoader() );
            result.addProperty( "unstable", pack.unstable() );

            McpLauncherView.CrashInfo crash = view.latestCrashOf( friendlyName );
            if ( crash == null ) {
                result.addProperty( "crashReportAvailable", false );
                // Not an error result: "this pack has not crashed" is a useful answer, and
                // reporting it as a failure would push the model to retry pointlessly.
                result.addProperty( "note", "No crash report is on record for this modpack." );
                return McpToolResult.untrusted( SOURCE_PACKS, result );
            }

            result.addProperty( "crashReportAvailable", true );
            result.addProperty( "category", crash.category() );
            result.addProperty( "title", crash.title() );
            result.addProperty( "summary", crash.summary() );

            JsonArray suggestions = new JsonArray();
            if ( crash.suggestions() != null ) {
                for ( String suggestion : crash.suggestions() ) {
                    suggestions.add( suggestion );
                }
            }
            result.add( "suggestions", suggestions );
            result.addProperty( "crashReport", tailOf( crash.reportText() ) );
            return McpToolResult.untrusted( SOURCE_CRASH_AND_PACK, result );
        }
    }

    /** Reports launcher-level status. */
    private static final class GetLauncherStatus extends ViewTool
    {
        GetLauncherStatus( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "get_launcher_status"; }

        @Override
        public String title() { return "Get launcher status"; }

        @Override
        public String description()
        {
            return "Reports the launcher version, whether an account is signed in and its "
                    + "username, and how many modpacks are installed.";
        }

        @Override
        public JsonObject inputSchema() { return noArgumentsSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            McpLauncherView.LauncherStatus status = view.status();
            JsonObject result = new JsonObject();
            result.addProperty( "launcherVersion", status.launcherVersion() );
            result.addProperty( "signedIn", status.signedIn() );
            // Username only. The account UUID and every token are forbidden here by section
            // 5.6, and McpLauncherView deliberately offers no way to reach them.
            result.addProperty( "username", status.username() );
            result.addProperty( "installedModpackCount", status.installedPackCount() );
            return McpToolResult.json( result );
        }
    }

    /** Lists the games launching or running now. */
    private static final class ListRunningGames extends ViewTool
    {
        ListRunningGames( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "list_running_games"; }

        @Override
        public String title() { return "List running games"; }

        @Override
        public String description()
        {
            return "Lists the games that are launching or running: the modpack, the account "
                    + "playing it (username), whether it is still preparing or running, and how "
                    + "long it has run in seconds." + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return noArgumentsSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            com.google.gson.JsonArray games = new com.google.gson.JsonArray();
            for ( McpLauncherView.RunningGame g : view.runningGames() ) {
                JsonObject game = new JsonObject();
                game.addProperty( "friendlyName", g.friendlyName() );
                // Username only, never the account uuid (section 5.6).
                game.addProperty( "account", g.account() );
                game.addProperty( "phase", g.phase() );
                game.addProperty( "uptimeSeconds", g.uptimeSeconds() );
                games.add( game );
            }
            JsonObject result = new JsonObject();
            result.add( "games", games );
            return McpToolResult.untrusted( SOURCE_PACKS, result );
        }
    }

    /** Lists a pack's optional mods and whether each is on for the player. */
    private static final class ListOptionalMods extends ViewTool
    {
        ListOptionalMods( McpLauncherView view ) { super( view ); }

        @Override
        public String name() { return "list_optional_mods"; }

        @Override
        public String title() { return "List optional mods"; }

        @Override
        public String description()
        {
            return "Lists a modpack's optional mods: mods the pack offers that each player switches "
                    + "on or off. For each: its file name (localName, the identifier set_optional_mod "
                    + "takes), display name, description, whether it is on now (enabled), whether this "
                    + "launcher installs it (installs: on and client-side), whether it is on by "
                    + "default, the player's own choice (on, off, or default when following the default), its sides, "
                    + "and the file names it requires and conflicts with."
                    + McpToolResult.UNTRUSTED_DESCRIPTION_NOTE;
        }

        @Override
        public JsonObject inputSchema() { return packNameSchema(); }

        @Override
        public McpToolResult invoke( McpCallContext context, JsonObject arguments )
        {
            String friendlyName = friendlyNameOf( arguments );
            if ( friendlyName.isEmpty() ) {
                return McpToolResult.error( "A friendlyName argument is required." );
            }
            List< McpLauncherView.OptionalModInfo > mods = view.optionalModsOf( friendlyName );
            if ( mods == null ) {
                return McpToolResult.error( unknownPack( friendlyName ) );
            }
            JsonArray list = new JsonArray();
            for ( McpLauncherView.OptionalModInfo mod : mods ) {
                JsonObject entry = new JsonObject();
                entry.addProperty( "localName", mod.localName() );
                entry.addProperty( "name", mod.name() );
                entry.addProperty( "description", mod.description() );
                entry.addProperty( "enabled", mod.enabled() );
                // "enabled" is the player's on/off state whatever the side; a server-only mod can
                // be on and still never land in this launcher's mods folder.
                entry.addProperty( "installs", mod.enabled() && mod.clientSide() );
                entry.addProperty( "defaultEnabled", mod.defaultEnabled() );
                entry.addProperty( "playerChoice", mod.playerChoice() == null ? "default"
                                                   : mod.playerChoice() ? "on" : "off" );
                entry.addProperty( "clientSide", mod.clientSide() );
                entry.addProperty( "serverSide", mod.serverSide() );
                entry.add( "requires", stringArray( mod.requires() ) );
                entry.add( "conflictsWith", stringArray( mod.conflictsWith() ) );
                list.add( entry );
            }
            JsonObject result = new JsonObject();
            result.addProperty( "friendlyName", friendlyName );
            result.add( "optionalMods", list );
            result.addProperty( "count", list.size() );
            result.addProperty( "note", "Changes made with set_optional_mod take effect the next time "
                    + "the pack launches or syncs." );
            return McpToolResult.untrusted( SOURCE_MANIFEST, result );
        }

        /**
         * Builds a JSON array of strings.
         *
         * @param values the strings; {@code null} reads as none
         *
         * @return the array
         */
        private static JsonArray stringArray( List< String > values )
        {
            JsonArray array = new JsonArray();
            if ( values != null ) {
                values.forEach( array::add );
            }
            return array;
        }
    }

    /**
     * Builds the "no such pack" message, which names the tool that lists them so the model can
     * recover on its own rather than guessing again.
     *
     * @param friendlyName the name that was not found
     *
     * @return the message
     */
    private static String unknownPack( String friendlyName )
    {
        return "No modpack named \"" + friendlyName + "\". Call list_modpacks to see the "
                + "available friendly names.";
    }

    /**
     * Not instantiable.
     */
    private ReadOnlyTools()
    {
        throw new AssertionError( "ReadOnlyTools is a factory holder and must not be instantiated" );
    }
}
