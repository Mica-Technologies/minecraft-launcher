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

package com.micatechnologies.minecraft.launcher.mcp.approval;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The "Allow for this session" answers given during this launcher run.
 * <p>
 * <b>A grant belongs to one MCP session, one tool and one set of argument values.</b> The key
 * is the launcher-assigned session id (16 random bytes, issued on {@code initialize} and never
 * reused), the tool name, and the scope: the call's declared argument values in schema order.
 * So a grant answers "may this connection repeat this exact call", never "may any client that
 * calls itself the same name do anything with this tool". A reconnect starts a new session and
 * is asked again, and a grant ends when its session ends ({@link #revokeSession}) or when its
 * deadline passes, whichever comes first.
 * <p>
 * The client's self-reported name is stored beside each grant for the Settings page only; it is
 * not part of the key.
 *
 * @author Mica Technologies
 * @version 2.0
 * @since 3.0
 */
public final class McpGrantStore
{
    /**
     * Joins the parts of a key. NUL cannot appear in a session id (hex) or a tool name (the
     * registry's name pattern excludes it), so no two different keys can collide.
     */
    private static final char KEY_SEPARATOR = '\0';

    /** Live grants, keyed by session, tool and scope. */
    private final Map< String, Grant > grantsByKey = new ConcurrentHashMap<>();

    /**
     * One live grant, for display on the Settings page.
     *
     * @param clientName  the client's self-reported name, for display only
     * @param toolName    the tool it covers
     * @param expiresAtMs when it lapses, in epoch milliseconds
     * @param sessionId   the session it belongs to
     *
     * @since 3.0
     */
    public record Grant( String clientName, String toolName, long expiresAtMs, String sessionId )
    {
    }

    /**
     * Records consent for one session, tool and scope.
     * <p>
     * Nothing is recorded for a blank session id: a call outside a session cannot be repeated
     * within one.
     *
     * @param sessionId   the launcher-assigned session id
     * @param clientName  the client's self-reported name, kept for display
     * @param toolName    the tool consented to
     * @param scope       the argument values consented to, from
     *                    {@code McpToolArguments.grantScope}
     * @param expiresAtMs when the grant lapses, in epoch milliseconds
     *
     * @since 2026.12
     */
    public void grant( String sessionId, String clientName, String toolName, String scope, long expiresAtMs )
    {
        String key = keyOf( sessionId, toolName, scope );
        if ( key == null ) {
            return;
        }
        grantsByKey.put( key, new Grant( clientName == null ? "" : clientName,
                                         toolName.trim().toLowerCase( Locale.ROOT ), expiresAtMs,
                                         sessionId ) );
    }

    /**
     * Returns when the grant covering a call lapses.
     *
     * @param sessionId the launcher-assigned session id
     * @param toolName  the tool
     * @param scope     the call's argument values, from {@code McpToolArguments.grantScope}
     *
     * @return the expiry in epoch milliseconds, or {@code 0} when no grant covers the call
     *
     * @since 2026.12
     */
    public long expiryFor( String sessionId, String toolName, String scope )
    {
        String key = keyOf( sessionId, toolName, scope );
        if ( key == null ) {
            return 0L;
        }
        Grant grant = grantsByKey.get( key );
        return grant == null ? 0L : grant.expiresAtMs();
    }

    /**
     * Drops every grant that has already lapsed.
     *
     * @param nowMs the current time, in epoch milliseconds
     *
     * @since 3.0
     */
    public void purgeExpired( long nowMs )
    {
        grantsByKey.values().removeIf( grant -> grant.expiresAtMs() <= nowMs );
    }

    /**
     * Revokes every grant. Called when the server stops and when the user clears permissions.
     *
     * @since 3.0
     */
    public void revokeAll()
    {
        grantsByKey.clear();
    }

    /**
     * Revokes every grant held by one session. Called when the session ends.
     *
     * @param sessionId the session that ended
     *
     * @since 2026.12
     */
    public void revokeSession( String sessionId )
    {
        if ( sessionId == null || sessionId.isBlank() ) {
            return;
        }
        grantsByKey.values().removeIf( grant -> sessionId.equals( grant.sessionId() ) );
    }

    /**
     * Revokes every grant held by sessions whose client gave this name.
     *
     * @param clientName the client name to revoke, compared ignoring case and surrounding space
     *
     * @since 3.0
     */
    public void revokeClient( String clientName )
    {
        if ( clientName == null || clientName.isBlank() ) {
            return;
        }
        String wanted = clientName.trim();
        grantsByKey.values().removeIf( grant -> grant.clientName().trim().equalsIgnoreCase( wanted ) );
    }

    /**
     * Lists the grants that are still live, for the Settings page.
     *
     * @param nowMs the current time, in epoch milliseconds
     *
     * @return the live grants
     *
     * @since 3.0
     */
    public List< Grant > liveGrants( long nowMs )
    {
        List< Grant > live = new ArrayList<>();
        for ( Grant grant : grantsByKey.values() ) {
            if ( grant.expiresAtMs() > nowMs ) {
                live.add( grant );
            }
        }
        return live;
    }

    /**
     * Returns how many grants are recorded, expired ones included.
     *
     * @return the recorded grant count
     *
     * @since 3.0
     */
    public int size()
    {
        return grantsByKey.size();
    }

    /**
     * Builds the composite key.
     *
     * @param sessionId the session id
     * @param toolName  the tool
     * @param scope     the argument values
     *
     * @return the key, or {@code null} when the session or tool is missing
     */
    private static String keyOf( String sessionId, String toolName, String scope )
    {
        if ( sessionId == null || sessionId.isBlank() || toolName == null || toolName.isBlank() ) {
            return null;
        }
        return sessionId + KEY_SEPARATOR + toolName.trim().toLowerCase( Locale.ROOT )
                + KEY_SEPARATOR + ( scope == null ? "" : scope );
    }
}
