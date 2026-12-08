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

import com.micatechnologies.minecraft.launcher.consts.ConfigConstants;

/**
 * Game runtime configuration domain — RAM allocation + custom JVM
 * arguments. First slice of the A6-deep ConfigManager domain split
 * tracked in the 2026-05-14 review plan.
 *
 * <p>{@link ConfigManager}'s {@code getMinRam} / {@code setMinRam} /
 * {@code getMaxRam} / {@code setMaxRam} / {@code getCustomJvmArgs} /
 * {@code setCustomJvmArgs} now delegate here so the actual key
 * names + default-fallback logic live with their domain rather than
 * inside the 1900-line god class. The legacy API on
 * {@code ConfigManager} stays so existing call sites work unchanged
 * during the rest of the split.</p>
 *
 * <p>State is read through {@link ConfigStore#ensureLoaded()} so
 * this class never holds its own copy of the JsonObject — every call
 * sees the live state, and writes are routed through the same
 * debounced disk-flush queue.</p>
 *
 * @since 2026.5
 */
public final class RuntimeConfig
{
    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private RuntimeConfig() { /* static-only */ }

    // ====================================================================
    // RAM allocation
    // ====================================================================

    /** Minimum heap size in megabytes (the {@code -Xms} value). */
    public static synchronized long getMinRam() {
        return ConfigStore.getOrInitLong( ConfigConstants.MIN_RAM_KEY,
                                          ConfigConstants.MIN_RAM_MEGABYTES_DEFAULT );
    }

    /**
     * Sets the minimum heap size in megabytes (the {@code -Xms} value).
     *
     * @param minRam the minimum heap size, in megabytes
     *
     * @since 2026.5
     */
    public static synchronized void setMinRam( long minRam ) {
        ConfigStore.ensureLoaded().addProperty( ConfigConstants.MIN_RAM_KEY, minRam );
        ConfigStore.scheduleWrite();
    }

    /** Maximum heap size in megabytes (the {@code -Xmx} value). */
    public static synchronized long getMaxRam() {
        return ConfigStore.getOrInitLong( ConfigConstants.MAX_RAM_KEY, firstRunMaxRam() );
    }

    /**
     * The maximum RAM this machine starts with before the setting is saved: 4 GB on a Steam
     * Deck, 2 GB elsewhere. The first-run defaults and the quick start's RAM step both use it, so
     * a Deck's default is not lost to the generic one.
     *
     * @return the first-run default in megabytes
     *
     * @since 2026.12
     */
    public static long firstRunMaxRam() {
        return defaultMaxRam( com.micatechnologies.minecraft.launcher.steam.SteamDeck.isSteamDeck() );
    }

    /**
     * The maximum RAM a first run starts with: more on a Steam Deck. Only ever used before the
     * setting is saved; an existing setting is never changed.
     *
     * @param steamDeck whether this is a Steam Deck
     *
     * @return the default in megabytes
     *
     * @since 2026.11
     */
    static long defaultMaxRam( boolean steamDeck ) {
        return steamDeck ? ConfigConstants.MAX_RAM_MEGABYTES_DEFAULT_STEAM_DECK
                         : ConfigConstants.MAX_RAM_MEGABYTES_DEFAULT;
    }

    /**
     * Convenience accessor: the maximum heap size expressed in gigabytes.
     *
     * @return the maximum heap size in gigabytes ({@link #getMaxRam()} / 1024)
     *
     * @since 2026.5
     */
    public static double getMaxRamInGb() {
        return getMaxRam() / 1024.0;
    }

    /**
     * Sets the maximum heap size in megabytes (the {@code -Xmx} value).
     *
     * @param maxRam the maximum heap size, in megabytes
     *
     * @since 2026.5
     */
    public static synchronized void setMaxRam( long maxRam ) {
        ConfigStore.ensureLoaded().addProperty( ConfigConstants.MAX_RAM_KEY, maxRam );
        ConfigStore.scheduleWrite();
    }

    // ====================================================================
    // JVM args
    // ====================================================================

    /** Custom JVM arguments string appended to the launch command.
     *  Defaults to the Performance preset (Aikar's flags) when no
     *  value is stored yet. */
    public static synchronized String getCustomJvmArgs() {
        return ConfigStore.getOrInitString( ConfigConstants.JVM_ARGS_KEY,
                                            ConfigConstants.JVM_ARGS_VALUE_DEFAULT );
    }

    /**
     * Sets the custom JVM arguments string appended to the launch command. A
     * {@code null} value is stored as the empty string. Unlike the other setters
     * in this class, this flushes to disk immediately rather than debouncing,
     * because the value controls what gets executed at launch and must survive a
     * crash inside the debounce window.
     *
     * @param jvmArgs the custom JVM argument string, or {@code null} to clear it
     *
     * @since 2026.5
     */
    public static synchronized void setCustomJvmArgs( String jvmArgs ) {
        ConfigStore.ensureLoaded().addProperty( ConfigConstants.JVM_ARGS_KEY,
                                                  jvmArgs == null ? "" : jvmArgs );
        // Flush now rather than debounce: custom JVM args control what gets
        // executed at launch, so the value shouldn't be lost to a crash inside
        // the debounce window.
        ConfigStore.flushNow();
    }
}
