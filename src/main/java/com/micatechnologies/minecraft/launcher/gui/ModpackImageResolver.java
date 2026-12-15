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

package com.micatechnologies.minecraft.launcher.gui;

import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPack;
import javafx.scene.image.Image;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared logo / background image resolution for the launcher's card-grid screens.
 * Both {@link MCLauncherMainGui} (home hero cards) and {@link MCLauncherGameLibraryGui}
 * (Browse cards) used to carry their own copies of "look for the cached pack image
 * on disk, fall back to the bundled default URL when absent" — same code, same FX-
 * thread-safety constraints, but with subtle differences in how missing-file vs.
 * not-yet-cached was handled.
 *
 * <p>All methods are FX-thread-safe — the {@link Image} constructors used here are
 * called with {@code backgroundLoading=true} so decoding happens off the FX thread.
 * Crucially, none of them call {@link GameModPack#getPackLogoFilepath} or
 * {@link GameModPack#getPackBackgroundFilepath} (which trigger a synchronous
 * network-backed {@code cacheImages} download); they all go through the
 * {@code *Raw} accessors which are side-effect-free. Callers that want a missing
 * image cached should kick {@link GameModPack#cacheImages} on a worker thread and
 * re-call the resolver once the file lands.</p>
 *
 * <p>For transparency / edge detection on the resolved Image, use
 * {@link LogoTransparencyDetector} — kept separate because it operates on the
 * already-loaded Image rather than on the path resolution.</p>
 *
 * @since 2026.5
 */
public final class ModpackImageResolver
{
    /**
     * Private constructor to prevent instantiation of this utility class.
     */
    private ModpackImageResolver() { /* static-only */ }

    /** Decode size hint for pack logos. Logos display at 68 px on the home hero
     *  cards and modestly larger in the detail modal; without a hint a
     *  1024×1024 source logo decodes to ~4 MB of heap and is held for the card's
     *  lifetime (and across the whole multi-image cycle list). Decoding to a
     *  256 px box — comfortably above any display size, so no visible blur —
     *  caps each logo at ~256 KB while preserving aspect ratio. Shared with the
     *  screens that load a logo or preview straight from a URL. */
    static final double LOGO_DECODE_SIZE = 256;

    /**
     * Loads a logo from a URL in the background, decoded to fit {@link #LOGO_DECODE_SIZE}.
     *
     * @param url the image URL
     *
     * @return the loading image
     */
    static Image loadLogo( String url )
    {
        return new Image( url, LOGO_DECODE_SIZE, LOGO_DECODE_SIZE, true, true, true );
    }

    /**
     * Loads a logo whose URL a pack supplied, the way {@link #loadLogo} does, but only from
     * {@code https:} or the launcher's bundled defaults. Anything else ({@code file:}, which on
     * Windows can name a network share, or plain {@code http:}) is not loaded.
     *
     * @param url the pack's logo URL
     *
     * @return the loading image, or {@code null} when the URL is not allowed
     *
     * @since 2026.12
     */
    static Image loadPackLogo( String url )
    {
        return isAllowedPackImageUrl( url ) ? loadLogo( url ) : null;
    }

    /**
     * Whether a pack-supplied image URL may be loaded: {@code https:}, or one of the
     * launcher's bundled default images. The same rule the image cache applies.
     *
     * @param url the URL from a pack manifest
     *
     * @return {@code true} when the URL may be loaded
     *
     * @since 2026.12
     */
    static boolean isAllowedPackImageUrl( String url )
    {
        if ( url == null || url.isBlank() ) {
            return false;
        }
        if ( url.equals( com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MODPACK_DEFAULT_LOGO_URL )
                || url.equals( com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MODPACK_DEFAULT_BG_URL ) ) {
            return true;
        }
        int colon = url.indexOf( ':' );
        return colon > 0 && "https".equalsIgnoreCase( url.substring( 0, colon ) );
    }

    /**
     * Returns the pack's logo as a JavaFX {@link Image} loaded from the on-disk
     * cache. Returns {@code null} when the pack doesn't have a logo path or the
     * file isn't yet on disk — caller can decide whether to fall back to a
     * placeholder, the default URL, or skip rendering entirely.
     *
     * <p>Uses {@link GameModPack#getPackLogoFilepathRaw()} (side-effect-free)
     * rather than {@link GameModPack#getPackLogoFilepath()} so the FX thread
     * never blocks on a synchronous cache download.</p>
     *
     * @param pack the modpack whose logo to resolve; {@code null} yields {@code null}
     * @return the cached logo as a JavaFX {@link Image}, or {@code null} when the
     *         pack declares no logo path or the file is not yet on disk
     */
    public static Image resolveLogoFromDisk( GameModPack pack ) {
        if ( pack == null ) return null;
        try {
            String path = pack.getPackLogoFilepathRaw();
            if ( path != null ) {
                File f = new File( path );
                if ( f.exists() ) {
                    return new Image( f.toURI().toString(),
                                      LOGO_DECODE_SIZE, LOGO_DECODE_SIZE, true, true, true );
                }
            }
        }
        catch ( Exception ignored ) { /* fall through to null */ }
        return null;
    }

    /**
     * Returns every cached logo the pack declares, in declaration order, as JavaFX
     * {@link Image}s — for the multi-image cycle (issue #43). Only images already on
     * disk are returned (side-effect-free, FX-thread-safe); a not-yet-cached image is
     * skipped. Returns an empty list when the pack has no cached logos yet — callers
     * fall back to {@link #resolveLogoOrDefault(GameModPack)} / a placeholder.
     *
     * @param pack the modpack whose logos to resolve; {@code null} yields an empty list
     * @return the cached logos in declaration order, never {@code null} (possibly empty)
     */
    public static List< Image > resolveLogosFromDisk( GameModPack pack ) {
        List< Image > images = new ArrayList<>();
        if ( pack == null ) return images;
        try {
            for ( String path : pack.getPackLogoFilepathsRaw() ) {
                if ( path == null ) continue;
                File f = new File( path );
                if ( f.exists() ) {
                    images.add( new Image( f.toURI().toString(),
                                           LOGO_DECODE_SIZE, LOGO_DECODE_SIZE, true, true, true ) );
                }
            }
        }
        catch ( Exception ignored ) { /* return whatever resolved */ }
        return images;
    }

    /**
     * Returns every cached custom background the pack declares, in declaration order, as
     * {@code file:} URL strings — for the multi-image cycle (issue #43). Same gating as
     * {@link #resolveBackgroundUrlFromDisk(GameModPack)}: empty when the pack ships no
     * custom background, and only on-disk files are included.
     *
     * @param pack the modpack whose backgrounds to resolve; {@code null} yields an empty list
     * @return the cached custom backgrounds as {@code file:} URL strings in declaration
     *         order, never {@code null} (possibly empty)
     */
    public static List< String > resolveBackgroundUrlsFromDisk( GameModPack pack ) {
        List< String > urls = new ArrayList<>();
        if ( pack == null ) return urls;
        try {
            if ( !pack.hasCustomBackground() ) return urls;
            for ( String path : pack.getPackBackgroundFilepathsRaw() ) {
                if ( path == null ) continue;
                File f = new File( path );
                if ( f.exists() && f.length() > 0 ) {
                    urls.add( f.toURI().toString() );
                }
            }
        }
        catch ( Exception ignored ) { /* return whatever resolved */ }
        return urls;
    }

    /**
     * Same as {@link #resolveLogoFromDisk(GameModPack)} but falls back to the
     * bundled default-logo URL when the on-disk cache is empty. Used by callers
     * that want SOME image to render even on cold start (the home hero cards)
     * vs. the Browse cards which prefer their own placeholder factory for
     * missing artwork.
     *
     * @param pack the modpack whose logo to resolve
     * @return the cached logo when present, otherwise the bundled default-logo
     *         image, or {@code null} if even the default fails to load
     */
    public static Image resolveLogoOrDefault( GameModPack pack ) {
        Image fromDisk = resolveLogoFromDisk( pack );
        if ( fromDisk != null ) return fromDisk;
        try {
            return new Image( ModPackConstants.MODPACK_DEFAULT_LOGO_URL,
                              LOGO_DECODE_SIZE, LOGO_DECODE_SIZE, true, true, true );
        }
        catch ( Exception ignored ) {
            return null;
        }
    }

    /**
     * Returns the pack's background image as a {@code file:} URL string, or
     * {@code null} when the pack ships no custom background OR the cached file
     * doesn't exist yet on disk. Returning a String (vs. an Image) lets the
     * caller build an Image with its own size hints: {@link PackBackgroundLayer}
     * decodes it at the size the card or hero shows it.
     *
     * <p>{@link GameModPack#hasCustomBackground()} is the canonical "does this
     * pack ship its own image" signal. The cached file at
     * {@code getPackBackgroundFilepath()} exists for default-image packs too
     * (the environment downloads {@link ModPackConstants#MODPACK_DEFAULT_BG_URL}
     * into a local cache), so checking just file existence would wrongly point
     * at the cached-bundled-default and skip the procedural-background path —
     * the {@code hasCustomBackground} gate stops that.</p>
     *
     * @param pack the modpack whose background to resolve; {@code null} yields {@code null}
     * @return the cached custom background as a {@code file:} URL string, or
     *         {@code null} when the pack ships no custom background or the cached
     *         file does not yet exist on disk
     */
    public static String resolveBackgroundUrlFromDisk( GameModPack pack ) {
        if ( pack == null ) return null;
        try {
            if ( !pack.hasCustomBackground() ) {
                return null;
            }
            String path = pack.getPackBackgroundFilepathRaw();
            if ( path != null ) {
                File f = new File( path );
                if ( f.exists() && f.length() > 0 ) return f.toURI().toString();
            }
        }
        catch ( Exception ignored ) { /* fall through to null */ }
        return null;
    }
}
