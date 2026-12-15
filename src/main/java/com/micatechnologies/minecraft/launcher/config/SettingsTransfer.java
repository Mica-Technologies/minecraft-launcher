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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.micatechnologies.minecraft.launcher.consts.ConfigConstants;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides what a settings export contains and what a settings import may change.
 * <p>
 * Both go through one list of plain preferences ({@link #TRANSFERABLE_KEYS}): memory, theme,
 * language, logging, window and console behaviour, RGB lighting, backups and the like. Anything
 * that is a secret or that widens what the launcher trusts or runs stays out of both: access
 * tokens and API keys, accounts, the MCP server and its permissions, Java arguments, proxy,
 * link handling, file-scan settings, and the installed pack and version lists. An export
 * therefore carries no secret, and an imported file cannot switch on a feature that lets
 * another program act through the launcher.
 * <p>
 * An import is planned first ({@link #plan}), so the user sees every change before it applies.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2026.12
 */
public final class SettingsTransfer
{
    /** The settings an export carries and an import may change. */
    public static final Set< String > TRANSFERABLE_KEYS = Collections.unmodifiableSet( new LinkedHashSet<>( List.of(
            ConfigConstants.MIN_RAM_KEY,
            ConfigConstants.MAX_RAM_KEY,
            ConfigConstants.THEME_KEY,
            ConfigConstants.LOCALE_OVERRIDE_KEY,
            ConfigConstants.LOG_DEBUG_ENABLE_KEY,
            ConfigConstants.LOG_ENHANCED_ENABLE_KEY,
            ConfigConstants.LAUNCHER_UPDATE_CHECK_KEY,
            ConfigConstants.DISCORD_RPC_ENABLE_KEY,
            ConfigConstants.DISCORD_INVITES_ENABLE_KEY,
            ConfigConstants.RESIZE_WINDOWS_ENABLE_KEY,
            ConfigConstants.INGAME_CONSOLE_ENABLE_KEY,
            ConfigConstants.RUNNING_GAMES_DOCKED_KEY,
            ConfigConstants.RUNNING_GAMES_DOCK_HEIGHT_KEY,
            ConfigConstants.CONSOLE_LOG_MAX_LINES_KEY,
            ConfigConstants.RGB_ENABLE_KEY,
            ConfigConstants.RGB_BACKEND_KEY,
            ConfigConstants.RGB_ENABLE_OPENRGB_KEY,
            ConfigConstants.RGB_ENABLE_CHROMA_NATIVE_KEY,
            ConfigConstants.RGB_ENABLE_CHROMA_REST_KEY,
            ConfigConstants.RGB_ENABLE_WINDOWS_DL_KEY,
            ConfigConstants.RGB_ENABLE_CORSAIR_KEY,
            ConfigConstants.RGB_ENABLE_ASUS_AURA_KEY,
            ConfigConstants.RGB_MENU_EFFECT_ENABLE_KEY,
            ConfigConstants.RGB_EFFECT_STYLE_KEY,
            ConfigConstants.RGB_USE_PACK_COLORS_KEY,
            ConfigConstants.RGB_HIGHLIGHT_KEYS_KEY,
            ConfigConstants.BACKUP_AUTO_KEY,
            ConfigConstants.BACKUP_MAX_COUNT_KEY,
            ConfigConstants.BACKUP_MAX_AGE_DAYS_KEY,
            ConfigConstants.BACKUP_INCLUDE_SAVES_KEY,
            ConfigConstants.BATTERY_THROTTLE_ENABLE_KEY,
            ConfigConstants.SHOW_PACK_BACKGROUNDS_KEY,
            ConfigConstants.WAVY_PROGRESS_KEY,
            ConfigConstants.REDUCE_MOTION_KEY,
            ConfigConstants.UI_SCALE_KEY,
            ConfigConstants.IMAGE_CYCLE_INTERVAL_KEY,
            ConfigConstants.IMAGE_CYCLE_SHUFFLE_KEY ) ) );

    /** Longest imported text value accepted, in characters. */
    static final int MAX_VALUE_LENGTH = 64;

    /**
     * One setting an import would change.
     *
     * @param key  the setting's key
     * @param from its current value as text, or {@code ""} when unset
     * @param to   the imported value as text
     *
     * @since 2026.12
     */
    public record Change( String key, String from, String to )
    {
    }

    /**
     * What an import would do.
     *
     * @param changes the settings that would change, in {@link #TRANSFERABLE_KEYS} order
     * @param skipped keys in the file that are left alone: not transferable, or not a plain
     *                value of the expected kind
     * @param values  the values to apply, keyed by setting
     *
     * @since 2026.12
     */
    public record Plan( List< Change > changes, List< String > skipped, JsonObject values )
    {
        /**
         * Reports whether the import would change anything.
         *
         * @return {@code true} when at least one setting would change
         *
         * @since 2026.12
         */
        public boolean changesAnything()
        {
            return !changes.isEmpty();
        }
    }

    /**
     * Returns the part of a configuration a settings export carries.
     *
     * @param config the full configuration
     *
     * @return a new object holding only the transferable settings
     *
     * @since 2026.12
     */
    public static JsonObject exportable( JsonObject config )
    {
        JsonObject out = new JsonObject();
        if ( config == null ) {
            return out;
        }
        for ( String key : TRANSFERABLE_KEYS ) {
            JsonElement value = config.get( key );
            if ( value != null && value.isJsonPrimitive() ) {
                out.add( key, value.deepCopy() );
            }
        }
        // Says which settings format wrote the file; see invitesSettingIsAChoice.
        out.addProperty( ConfigConstants.CONFIG_VERSION_KEY, ConfigConstants.CONFIG_VERSION );
        return out;
    }

    /** The first settings format in which Discord invites are off unless the player chose them. */
    static final int INVITES_OPT_IN_VERSION = 8;

    /**
     * Whether a file's Discord invites value was a choice. Exports written before invites became
     * opt-in carry no version, and their value is only the old default (on), so it is not
     * imported.
     *
     * @param imported the file's top-level object
     *
     * @return {@code true} if the file comes from version {@link #INVITES_OPT_IN_VERSION} or later
     */
    static boolean invitesSettingIsAChoice( JsonObject imported )
    {
        JsonElement v = imported.get( ConfigConstants.CONFIG_VERSION_KEY );
        try {
            return v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()
                    && v.getAsInt() >= INVITES_OPT_IN_VERSION;
        }
        catch ( NumberFormatException e ) {
            return false;
        }
    }

    /**
     * Works out what importing a file would change, without changing anything.
     * <p>
     * Only transferable keys holding a plain value are considered. When the setting already
     * has a value, the imported one must be of the same kind (true/false, number or text);
     * text is capped at {@link #MAX_VALUE_LENGTH} characters. Everything else is listed as
     * skipped.
     *
     * @param current  the current configuration
     * @param imported the file's top-level object
     *
     * @return the plan
     *
     * @throws IllegalArgumentException if {@code imported} is {@code null}
     * @since 2026.12
     */
    public static Plan plan( JsonObject current, JsonObject imported )
    {
        if ( imported == null ) {
            throw new IllegalArgumentException( "The settings file does not hold a JSON object" );
        }
        JsonObject now = current == null ? new JsonObject() : current;
        List< Change > changes = new ArrayList<>();
        List< String > skipped = new ArrayList<>();
        JsonObject values = new JsonObject();

        boolean invitesTrusted = invitesSettingIsAChoice( imported );
        for ( Map.Entry< String, JsonElement > entry : imported.entrySet() ) {
            String key = entry.getKey();
            if ( key.equals( ConfigConstants.CONFIG_VERSION_KEY ) ) {
                continue;
            }
            if ( !TRANSFERABLE_KEYS.contains( key ) || !acceptable( now.get( key ), entry.getValue() )
                    || ( key.equals( ConfigConstants.DISCORD_INVITES_ENABLE_KEY ) && !invitesTrusted ) ) {
                skipped.add( key );
            }
        }
        for ( String key : TRANSFERABLE_KEYS ) {
            JsonElement value = imported.get( key );
            if ( value == null || !acceptable( now.get( key ), value ) ) {
                continue;
            }
            if ( key.equals( ConfigConstants.DISCORD_INVITES_ENABLE_KEY ) && !invitesTrusted ) {
                continue;
            }
            JsonElement existing = now.get( key );
            if ( value.equals( existing ) ) {
                continue;
            }
            changes.add( new Change( key, existing == null || existing.isJsonNull() ? "" : textOf( existing ),
                                     textOf( value ) ) );
            values.add( key, value.deepCopy() );
        }
        return new Plan( List.copyOf( changes ), List.copyOf( skipped ), values );
    }

    /**
     * Applies a plan's values to a configuration.
     *
     * @param config the configuration to change
     * @param plan   the plan from {@link #plan}
     *
     * @since 2026.12
     */
    public static void apply( JsonObject config, Plan plan )
    {
        for ( Map.Entry< String, JsonElement > entry : plan.values().entrySet() ) {
            if ( TRANSFERABLE_KEYS.contains( entry.getKey() ) ) {
                config.add( entry.getKey(), entry.getValue().deepCopy() );
            }
        }
    }

    /**
     * Checks that an imported value is a plain value of the kind the setting already holds.
     *
     * @param existing the current value, possibly {@code null}
     * @param value    the imported value
     *
     * @return {@code true} when it may be imported
     */
    private static boolean acceptable( JsonElement existing, JsonElement value )
    {
        if ( value == null || !value.isJsonPrimitive() ) {
            return false;
        }
        JsonPrimitive imported = value.getAsJsonPrimitive();
        if ( imported.isString() && imported.getAsString().length() > MAX_VALUE_LENGTH ) {
            return false;
        }
        if ( existing == null || !existing.isJsonPrimitive() ) {
            return true;
        }
        JsonPrimitive current = existing.getAsJsonPrimitive();
        return current.isBoolean() == imported.isBoolean()
                && current.isNumber() == imported.isNumber()
                && current.isString() == imported.isString();
    }

    /**
     * Renders a value for the confirmation dialog.
     *
     * @param value the value
     *
     * @return its text
     */
    private static String textOf( JsonElement value )
    {
        return value.isJsonPrimitive() ? value.getAsJsonPrimitive().getAsString() : value.toString();
    }

    private SettingsTransfer()
    {
        throw new AssertionError( "SettingsTransfer is a utility class and must not be instantiated" );
    }
}
