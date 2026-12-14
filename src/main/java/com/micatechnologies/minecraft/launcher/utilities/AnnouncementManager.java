/*
 * Copyright (c) 2022 Mica Technologies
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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;

import java.net.URI;

/**
 * Utility class for managing the check for and retrieval of announcements from the launcher repository.
 *
 * <p>The announcements file carries six top-level keys that apply to every launcher, plus an optional
 * per-launcher block. This launcher reads the {@code "java"} block: each of the six keys present there
 * replaces the top-level value for this launcher only (an empty string clears a text), and the block may
 * carry an {@code "endOfLife"} object that the GUI shows as a banner that cannot be dismissed. The
 * {@code "rust"} block belongs to the other launcher and is never read. A key with the wrong JSON type is
 * ignored on its own; the rest of the file still applies.</p>
 *
 * @author Mica Technologies
 * @version 1.2
 * @since 2022.1.1
 */
public class AnnouncementManager
{
    /**
     * The URL of the announcements JSON in the launcher repository.
     *
     * @since 1.0
     */
    private static final String ANNOUNCEMENT_URL
            = "https://micauseaststorage.blob.core.windows.net/mc-launcher-api/launcher-remote-config/announce.json";

    /** Hard cap on the announcement-JSON response size. The schema is a small fixed
     *  set of short strings; 256 KB is far above realistic legitimate sizes and bounds
     *  the OOM-via-pathological-body risk if the host is ever compromised. */
    private static final long ANNOUNCEMENT_MAX_BYTES = 256L * 1024;

    /**
     * The key used to access the JSON value for the announcement shown to the user on the login screen.
     *
     * @since 1.0
     */
    private static final String ANNOUNCEMENT_JSON_LOGIN_KEY = "login";

    /**
     * The key used to access the JSON value for the announcement shown to the user on the home screen.
     *
     * @since 1.0
     */
    private static final String ANNOUNCEMENT_JSON_HOME_KEY = "home";

    /**
     * The key used to access the JSON value for the announcement shown to the user on the configuration screen.
     *
     * @since 1.0
     */
    private static final String ANNOUNCEMENT_JSON_CONFIG_KEY = "config";

    /**
     * The key used to access the JSON value for the announcement shown to the user on the modpacks edit screen.
     *
     * @since 1.0
     */
    private static final String ANNOUNCEMENT_JSON_MODPACKS_EDIT_KEY = "modpacksedit";

    /**
     * The key used to access the boolean which controls whether gameplay is disabled based on the announcements.
     *
     * @since 1.1
     */
    private static final String DISABLE_GAMEPLAY_KEY = "disableGameplay";

    /**
     * The key used to access the boolean which controls whether modpack editing is disabled based on the
     * announcements.
     *
     * @since 1.1
     */
    private static final String DISABLE_MODPACKS_EDIT_KEY = "disableModpacksEdit";

    /**
     * The key of this launcher's own block, whose keys override the top-level ones.
     *
     * @since 1.2
     */
    static final String LAUNCHER_BLOCK_KEY = "java";

    /**
     * The key, inside this launcher's own block, of the end-of-life notice.
     *
     * @since 1.2
     */
    static final String END_OF_LIFE_KEY = "endOfLife";

    /** Keys inside the end-of-life object. */
    private static final String END_OF_LIFE_MESSAGE_KEY   = "message";
    private static final String END_OF_LIFE_URL_KEY       = "url";
    private static final String END_OF_LIFE_LINK_LABEL_KEY = "linkLabel";

    /**
     * Longest end-of-life message kept, in code points; longer text is cut.
     *
     * @since 1.2
     */
    public static final int END_OF_LIFE_MESSAGE_MAX = 500;

    /**
     * Longest end-of-life link label kept, in code points; longer text is cut.
     *
     * @since 1.2
     */
    public static final int END_OF_LIFE_LABEL_MAX = 40;

    /**
     * The end-of-life notice for this launcher: a message, an optional {@code https:} link and an optional
     * label for that link. The text is already cleaned: control and bidirectional-formatting characters are
     * removed, it is trimmed, and it is cut to {@link #END_OF_LIFE_MESSAGE_MAX} / {@link #END_OF_LIFE_LABEL_MAX}
     * code points.
     *
     * @param message   the message; never {@code null} or blank
     * @param url       the {@code https:} URL the button opens, or {@code null} for no button
     * @param linkLabel the button label, or {@code null} to use the localized default
     *
     * @since 1.2
     */
    public record EndOfLife( String message, String url, String linkLabel )
    {
        /**
         * @return the message shown in the banner
         */
        public String getMessage()
        {
            return message;
        }

        /**
         * @return the {@code https:} URL the banner button opens, or {@code null} when there is no button
         */
        public String getUrl()
        {
            return url;
        }

        /**
         * @return the button label from the file, or {@code null} to use the localized default
         */
        public String getLinkLabel()
        {
            return linkLabel;
        }
    }

    /**
     * The effective announcement values for this launcher, after the {@code "java"} block has been applied.
     *
     * @param login               announcement for the login screen ({@code ""} for none)
     * @param home                announcement for the home screen ({@code ""} for none)
     * @param config              announcement for the configuration screen ({@code ""} for none)
     * @param modpacksEdit        announcement for the modpack editing screens ({@code ""} for none)
     * @param disableGameplay     whether the Play buttons are disabled
     * @param disableModpacksEdit whether modpack editing is disabled
     * @param endOfLife           the end-of-life notice, or {@code null} for none
     *
     * @since 1.2
     */
    public record State( String login, String home, String config, String modpacksEdit,
                         boolean disableGameplay, boolean disableModpacksEdit, EndOfLife endOfLife )
    {
        /** The state before any announcements file has been read: no text, nothing disabled. */
        public static final State EMPTY = new State( "", "", "", "", false, false, null );
    }

    /**
     * The current effective announcement values. Replaced as a whole when a check succeeds, so readers never
     * see a half-applied file.
     *
     * @since 1.2
     */
    private static volatile State state = State.EMPTY;

    /**
     * In-flight (or completed) future for the background announcement fetch kicked off by
     * the launcher startup path. Lets the main menu attach a re-render hook that surfaces
     * the banner once the network call settles, instead of blocking cold-start on it.
     *
     * @since 3.5
     */
    private static volatile java.util.concurrent.CompletableFuture< Void > checkFuture = null;

    /**
     * Starts the announcement fetch in the background and returns the in-flight future.
     * Idempotent — repeated calls return the same future until the fetch completes, at
     * which point a fresh call starts a new fetch.
     *
     * @return the in-flight (or just-started) future
     *
     * @since 3.5
     */
    public static synchronized java.util.concurrent.CompletableFuture< Void > startCheckAsync() {
        java.util.concurrent.CompletableFuture< Void > existing = checkFuture;
        if ( existing != null && !existing.isDone() ) {
            return existing;
        }
        checkFuture = java.util.concurrent.CompletableFuture.runAsync(
                AnnouncementManager::checkAnnouncements );
        return checkFuture;
    }

    /**
     * Returns the in-flight (or last-completed) announcement-check future, or {@code null}
     * if no check has been started yet.
     *
     * @since 3.5
     */
    public static java.util.concurrent.CompletableFuture< Void > getCheckFuture() {
        return checkFuture;
    }

    /**
     * Checks for new announcements from the launcher repository. If new announcements are found, they are retrieved and
     * stored in the appropriate variables. When the download or parse fails, the previous values stay.
     *
     * @since 1.0
     */
    public static void checkAnnouncements() {
        // Download announcements JSON from launcher repository. Capped at 256 KB —
        // the schema is a fixed bounded set of short strings, and an unbounded body
        // from a compromised host would otherwise OOM the launcher on its way through
        // Gson.
        JsonObject announcementJson = null;
        try {
            String manifestBody = NetworkUtilities.downloadFileFromURLBounded(
                    ANNOUNCEMENT_URL, ANNOUNCEMENT_MAX_BYTES );
            announcementJson = JSONUtilities.getGson().fromJson( manifestBody, JsonObject.class );
        }
        catch ( Exception e ) {
            Logger.logError( LocalizationManager.get( "log.announcement.loadFailed" ) );
            Logger.logThrowable( e );
        }

        if ( announcementJson != null ) {
            state = parse( announcementJson );
        }
    }

    /**
     * Works out this launcher's effective announcement values from a parsed announcements file. Pure: reads
     * only its argument.
     *
     * <ul>
     *   <li>Top-level keys apply to every launcher.</li>
     *   <li>Each of the six keys present in the {@code "java"} block replaces the top-level value; an empty
     *       string clears a text. A {@code "java"} value that is not an object is ignored, and the
     *       {@code "rust"} block is never read.</li>
     *   <li>A key with the wrong JSON type (or {@code null}) is ignored on its own: an override falls back to
     *       the top-level value, a top-level key to the default.</li>
     *   <li>{@code endOfLife} is read from the {@code "java"} block only; see {@link #parseEndOfLife}.</li>
     * </ul>
     *
     * @param json the announcements file, or {@code null}
     *
     * @return the effective values; {@link State#EMPTY} for {@code null}
     *
     * @since 1.2
     */
    public static State parse( JsonObject json )
    {
        if ( json == null ) {
            return State.EMPTY;
        }
        JsonObject block = null;
        JsonElement blockElement = json.get( LAUNCHER_BLOCK_KEY );
        if ( blockElement != null && blockElement.isJsonObject() ) {
            block = blockElement.getAsJsonObject();
        }

        String login = stringValue( json, block, ANNOUNCEMENT_JSON_LOGIN_KEY );
        String home = stringValue( json, block, ANNOUNCEMENT_JSON_HOME_KEY );
        String config = stringValue( json, block, ANNOUNCEMENT_JSON_CONFIG_KEY );
        String modpacksEdit = stringValue( json, block, ANNOUNCEMENT_JSON_MODPACKS_EDIT_KEY );
        boolean disableGameplay = booleanValue( json, block, DISABLE_GAMEPLAY_KEY );
        boolean disableModpacksEdit = booleanValue( json, block, DISABLE_MODPACKS_EDIT_KEY );
        EndOfLife endOfLife = block == null ? null : parseEndOfLife( block.get( END_OF_LIFE_KEY ) );

        return new State( login, home, config, modpacksEdit, disableGameplay, disableModpacksEdit, endOfLife );
    }

    /**
     * Reads an {@code endOfLife} object. It is shown only when {@code message} is a string that is not blank
     * once cleaned. {@code url} is kept only when it is an {@code https:} URL with a host; {@code linkLabel}
     * only when it is a string that is not blank once cleaned. Wrong-typed fields are ignored.
     *
     * @param element the {@code endOfLife} value, or {@code null}
     *
     * @return the notice, or {@code null} when there is none to show
     *
     * @since 1.2
     */
    static EndOfLife parseEndOfLife( JsonElement element )
    {
        if ( element == null || !element.isJsonObject() ) {
            return null;
        }
        JsonObject object = element.getAsJsonObject();
        String message = cleanText( stringOrNull( object.get( END_OF_LIFE_MESSAGE_KEY ) ), END_OF_LIFE_MESSAGE_MAX );
        if ( message == null ) {
            return null;
        }
        String url = httpsUrlOrNull( stringOrNull( object.get( END_OF_LIFE_URL_KEY ) ) );
        String label = cleanText( stringOrNull( object.get( END_OF_LIFE_LINK_LABEL_KEY ) ), END_OF_LIFE_LABEL_MAX );
        return new EndOfLife( message, url, label );
    }

    /**
     * Removes control characters (Unicode category Cc, line breaks and tabs included) and bidirectional
     * formatting characters (U+061C, U+200E, U+200F, U+202A to U+202E, U+2066 to U+2069), trims the result,
     * and cuts it to {@code maxCodePoints} code points (never inside a surrogate pair).
     *
     * @param raw           the text, or {@code null}
     * @param maxCodePoints the longest result kept, in code points
     *
     * @return the cleaned text, or {@code null} when nothing but blanks is left
     *
     * @since 1.2
     */
    static String cleanText( String raw, int maxCodePoints )
    {
        if ( raw == null ) {
            return null;
        }
        StringBuilder out = new StringBuilder( Math.min( raw.length(), maxCodePoints * 2 + 16 ) );
        raw.codePoints()
           .filter( cp -> Character.getType( cp ) != Character.CONTROL && !isBidiFormatting( cp ) )
           .forEach( out::appendCodePoint );
        String trimmed = out.toString().strip();
        if ( trimmed.isEmpty() ) {
            return null;
        }
        if ( trimmed.codePointCount( 0, trimmed.length() ) > maxCodePoints ) {
            trimmed = trimmed.substring( 0, trimmed.offsetByCodePoints( 0, maxCodePoints ) ).strip();
        }
        return trimmed;
    }

    /**
     * @param cp a code point
     *
     * @return whether it is one of the bidirectional formatting characters {@link #cleanText} removes
     */
    private static boolean isBidiFormatting( int cp )
    {
        return cp == 0x061C || cp == 0x200E || cp == 0x200F
                || ( cp >= 0x202A && cp <= 0x202E )
                || ( cp >= 0x2066 && cp <= 0x2069 );
    }

    /**
     * @param raw a candidate URL, or {@code null}
     *
     * @return the URL when it parses as an absolute {@code https:} URL with a host; {@code null} otherwise
     */
    static String httpsUrlOrNull( String raw )
    {
        if ( raw == null || raw.isBlank() ) {
            return null;
        }
        try {
            URI uri = new URI( raw.strip() );
            if ( "https".equalsIgnoreCase( uri.getScheme() ) && uri.getHost() != null && !uri.getHost().isEmpty() ) {
                return uri.toString();
            }
        }
        catch ( java.net.URISyntaxException ignored ) {
            // Not a usable URL: no button.
        }
        return null;
    }

    /** @return the string value of {@code element}, or {@code null} when it is absent or not a JSON string */
    private static String stringOrNull( JsonElement element )
    {
        if ( element != null && element.isJsonPrimitive() ) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if ( primitive.isString() ) {
                return primitive.getAsString();
            }
        }
        return null;
    }

    /** @return the boolean value of {@code element}, or {@code null} when it is absent or not a JSON boolean */
    private static Boolean booleanOrNull( JsonElement element )
    {
        if ( element != null && element.isJsonPrimitive() ) {
            JsonPrimitive primitive = element.getAsJsonPrimitive();
            if ( primitive.isBoolean() ) {
                return primitive.getAsBoolean();
            }
        }
        return null;
    }

    /** @return the block's string for {@code key} if it has a valid one, else the top-level one, else {@code ""} */
    private static String stringValue( JsonObject top, JsonObject block, String key )
    {
        String override = block == null ? null : stringOrNull( block.get( key ) );
        if ( override != null ) {
            return override;
        }
        String value = stringOrNull( top.get( key ) );
        return value == null ? "" : value;
    }

    /** @return the block's boolean for {@code key} if it has a valid one, else the top-level one, else false */
    private static boolean booleanValue( JsonObject top, JsonObject block, String key )
    {
        Boolean override = block == null ? null : booleanOrNull( block.get( key ) );
        if ( override != null ) {
            return override;
        }
        Boolean value = booleanOrNull( top.get( key ) );
        return value != null && value;
    }

    /**
     * Replaces the current values. For tests of code that reads the getters.
     *
     * @param newState the values to use; {@code null} resets to {@link State#EMPTY}
     *
     * @since 1.2
     */
    static void setStateForTesting( State newState )
    {
        state = newState == null ? State.EMPTY : newState;
    }

    /**
     * Gets the string announcement for the login screen.
     *
     * @return String announcement for the login screen.
     *
     * @since 1.0
     */
    public static String getAnnouncementLogin() {
        return state.login();
    }

    /**
     * Gets the string announcement for the home screen.
     *
     * @return String announcement for the home screen.
     *
     * @since 1.0
     */
    public static String getAnnouncementHome() {
        return state.home();
    }

    /**
     * Gets the string announcement for the configuration screen.
     *
     * @return String announcement for the configuration screen.
     *
     * @since 1.0
     */
    public static String getAnnouncementConfig() {
        return state.config();
    }

    /**
     * Gets the string announcement for the modpacks edit screen.
     *
     * @return String announcement for the modpacks edit screen.
     *
     * @since 1.0
     */
    public static String getAnnouncementModpacksEdit() {
        return state.modpacksEdit();
    }

    /**
     * Gets the end-of-life notice for this launcher.
     *
     * @return the notice, or {@code null} when there is none to show
     *
     * @since 1.2
     */
    public static EndOfLife getEndOfLife() {
        return state.endOfLife();
    }

    /**
     * Session-scoped dismissed-announcement registry. A {@link java.util.Set} of
     * announcement strings the user has dismissed via the banner's ✕ button —
     * deliberately in-memory only so dismissal resets on next launcher startup
     * (the user explicitly asked for "show up again on the next app launch"
     * behavior rather than persistent muting).
     *
     * <p>Keyed by the exact announcement text the user saw, so if the announcement
     * content changes mid-session the new text doesn't match a dismissed entry and
     * the banner reappears — which is the right call: a CHANGED announcement is
     * new information the user hasn't yet been shown.
     */
    private static final java.util.Set< String > dismissedAnnouncements =
            java.util.Collections.synchronizedSet( new java.util.HashSet<>() );

    /**
     * Marks the given announcement text as dismissed for the remainder of this
     * launcher session. Idempotent — re-dismissing the same text is a no-op.
     *
     * @param text the announcement string the user just dismissed
     *
     * @since 3.4
     */
    public static void dismissAnnouncementForSession( String text ) {
        if ( text != null && !text.isEmpty() ) {
            dismissedAnnouncements.add( text );
        }
    }

    /**
     * @param text the announcement string to test
     * @return true iff this exact announcement text has been dismissed in this session
     *
     * @since 3.4
     */
    public static boolean isAnnouncementDismissed( String text ) {
        return text != null && dismissedAnnouncements.contains( text );
    }

    /**
     * Gets the boolean which controls whether gameplay is disabled based on the announcements.
     *
     * @return Boolean which controls whether gameplay is disabled based on the announcements.
     *
     * @since 1.1
     */
    public static boolean getDisableGameplay() {
        return state.disableGameplay();
    }

    /**
     * Gets the boolean which controls whether modpack editing is disabled based on the announcements.
     *
     * @return Boolean which controls whether modpack editing is disabled based on the announcements.
     *
     * @since 1.1
     */
    public static boolean getDisableModpacksEdit() {
        return state.disableModpacksEdit();
    }
}
