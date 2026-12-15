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

/**
 * Makes text that came from outside the launcher (a modpack manifest, a web page, a server
 * reply, an MCP client) safe to show in a dialog, a notification or a prompt.
 * <p>
 * Every method:
 * <ul>
 *   <li>removes the bidirectional embedding, override and isolate controls (U+202A to U+202E,
 *       U+2066 to U+2069), which reorder how the surrounding text is drawn;</li>
 *   <li>removes the other invisible format and control characters (C0, DEL, C1, U+FEFF), so a
 *       value cannot carry terminal escapes or hidden text;</li>
 *   <li>caps the length, cutting on a code-point boundary and ending with an ellipsis.</li>
 * </ul>
 * {@link #singleLine} also turns every line break (CR, LF, NEL, U+2028, U+2029) and tab into a
 * space and squeezes runs of white space, so a value can never start a new line in a title or
 * header. {@link #multiLine} keeps LF only, for bodies the launcher lays out itself.
 * <p>
 * The left-to-right and right-to-left marks (U+200E, U+200F, U+061C) are kept: translations
 * use them, and they cannot reorder a run on their own.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 2026.12
 */
public final class UntrustedText
{
    /** Longest window title shown from untrusted text. */
    public static final int MAX_TITLE_CHARS = 120;

    /** Longest dialog header shown from untrusted text. */
    public static final int MAX_HEADER_CHARS = 300;

    /** Longest single value (a pack name, a host, an argument) shown inside a longer message. */
    public static final int MAX_VALUE_CHARS = 200;

    /** The marker appended to text that was cut. */
    private static final String ELLIPSIS = "…";

    /**
     * Not instantiable.
     */
    private UntrustedText()
    {
        throw new AssertionError( "UntrustedText is a utility class and must not be instantiated" );
    }

    /**
     * Returns the text on one line: line breaks and tabs become spaces, runs of white space
     * become one space, the ends are trimmed, and the result is capped.
     *
     * @param text     the text, possibly {@code null}
     * @param maxChars the longest result, in UTF-16 units, ellipsis included; at least 1
     *
     * @return the cleaned text; {@code ""} for {@code null}
     *
     * @since 2026.12
     */
    public static String singleLine( String text, int maxChars )
    {
        if ( text == null || text.isEmpty() ) {
            return "";
        }
        StringBuilder out = new StringBuilder( Math.min( text.length(), maxChars + 16 ) );
        boolean pendingSpace = false;
        for ( int i = 0; i < text.length(); ) {
            int cp = text.codePointAt( i );
            i += Character.charCount( cp );
            if ( isRemoved( cp ) ) {
                continue;
            }
            if ( isLineBreak( cp ) || cp == '\t' || Character.isWhitespace( cp )
                    || Character.isSpaceChar( cp ) ) {
                pendingSpace = out.length() > 0;
                continue;
            }
            if ( pendingSpace ) {
                out.append( ' ' );
                pendingSpace = false;
            }
            out.appendCodePoint( cp );
            // Stop early: anything past the cap is dropped anyway.
            if ( out.length() > maxChars + 1 ) {
                break;
            }
        }
        return cap( out.toString(), maxChars );
    }

    /**
     * Returns one untrusted value on one line, capped at {@link #MAX_VALUE_CHARS}.
     *
     * @param text the value, possibly {@code null}
     *
     * @return the cleaned value; {@code ""} for {@code null}
     *
     * @since 2026.12
     */
    public static String value( String text )
    {
        return singleLine( text, MAX_VALUE_CHARS );
    }

    /**
     * Returns the text with its line structure kept: CR LF and lone CR become LF, the other
     * line separators become LF, tabs become spaces, and the result is capped.
     *
     * @param text     the text, possibly {@code null}
     * @param maxChars the longest result, in UTF-16 units, ellipsis included; at least 1
     *
     * @return the cleaned text; {@code ""} for {@code null}
     *
     * @since 2026.12
     */
    public static String multiLine( String text, int maxChars )
    {
        if ( text == null || text.isEmpty() ) {
            return "";
        }
        String normalized = text.replace( "\r\n", "\n" );
        StringBuilder out = new StringBuilder( Math.min( normalized.length(), maxChars + 16 ) );
        for ( int i = 0; i < normalized.length(); ) {
            int cp = normalized.codePointAt( i );
            i += Character.charCount( cp );
            if ( isLineBreak( cp ) ) {
                out.append( '\n' );
            }
            else if ( cp == '\t' ) {
                out.append( ' ' );
            }
            else if ( !isRemoved( cp ) ) {
                out.appendCodePoint( cp );
            }
            if ( out.length() > maxChars + 1 ) {
                break;
            }
        }
        return cap( out.toString(), maxChars );
    }

    /**
     * Reports whether the text holds a character that {@link #singleLine} would remove or
     * replace, other than ordinary spaces. Useful to refuse an identifier outright rather than
     * show a cleaned copy of it.
     *
     * @param text the text, possibly {@code null}
     *
     * @return {@code true} when the text holds a control, format, bidi or line-break character
     *
     * @since 2026.12
     */
    public static boolean hasHiddenCharacters( String text )
    {
        if ( text == null ) {
            return false;
        }
        for ( int i = 0; i < text.length(); ) {
            int cp = text.codePointAt( i );
            i += Character.charCount( cp );
            if ( isRemoved( cp ) || isLineBreak( cp ) || cp == '\t' ) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports whether a code point is removed outright.
     *
     * @param cp the code point
     *
     * @return {@code true} for bidi embedding/override/isolate controls, C0 (other than the line
     *         breaks and tab handled by the callers), DEL, C1, the byte-order mark and unpaired
     *         surrogates
     */
    static boolean isRemoved( int cp )
    {
        if ( cp == '\n' || cp == '\r' || cp == '\t' || cp == 0x85 ) {
            return false;
        }
        if ( cp < 0x20 || ( cp >= 0x7F && cp <= 0x9F ) ) {
            return true;
        }
        if ( ( cp >= 0x202A && cp <= 0x202E ) || ( cp >= 0x2066 && cp <= 0x2069 ) ) {
            return true;
        }
        if ( cp == 0xFEFF || cp == 0xFFF9 || cp == 0xFFFA || cp == 0xFFFB ) {
            return true;
        }
        return cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE;
    }

    /**
     * Reports whether a code point ends a line.
     *
     * @param cp the code point
     *
     * @return {@code true} for LF, CR, NEL, VT, FF, U+2028 and U+2029
     */
    private static boolean isLineBreak( int cp )
    {
        return cp == '\n' || cp == '\r' || cp == 0x85 || cp == 0x0B || cp == 0x0C
                || cp == 0x2028 || cp == 0x2029;
    }

    /**
     * Cuts text to a length, on a code-point boundary, ending it with an ellipsis.
     *
     * @param text     the text
     * @param maxChars the longest result
     *
     * @return the text, unchanged when it fits
     */
    private static String cap( String text, int maxChars )
    {
        int limit = Math.max( 1, maxChars );
        if ( text.length() <= limit ) {
            return text;
        }
        int end = limit - ELLIPSIS.length();
        if ( end > 0 && Character.isLowSurrogate( text.charAt( end ) )
                && Character.isHighSurrogate( text.charAt( end - 1 ) ) ) {
            end--;
        }
        return text.substring( 0, Math.max( 0, end ) ).stripTrailing() + ELLIPSIS;
    }
}
