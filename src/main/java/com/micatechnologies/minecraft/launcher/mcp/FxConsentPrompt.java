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

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.gui.GUIUtilities;
import com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiController;
import com.micatechnologies.minecraft.launcher.mcp.approval.LauncherMcpAuthorizer;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpCallContext;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpTool;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpToolArguments;
import com.micatechnologies.minecraft.launcher.utilities.UntrustedText;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks the user to approve an MCP tool call, using the launcher's existing question dialog.
 * <p>
 * The dialog names the <b>client</b>, the <b>tool</b>, and the tool's own description, so the
 * user is answering "Claude Code wants to install a modpack" rather than a bare method name.
 * <p>
 * <b>The arguments are listed from the tool's schema, one per line.</b> The request handler has
 * already refused any argument the schema does not declare, so the list names every value the
 * tool will act on. Each value is cleaned of control and bidirectional characters and shortened
 * in the middle, and a URL's host gets a line of its own, so no value can push another out of
 * view or pose as a line of the dialog. The client's self-reported name is cleaned the same way.
 * <p>
 * <b>Every wait is bounded.</b> {@code GUIUtilities.showQuestionMessageMultiline} blocks on a
 * latch with no deadline, so it is run on a separate thread and awaited with a timeout: a tool
 * call must never hang a client forever on a dialog nobody is looking at. On timeout the call
 * is denied. The dialog itself stays on screen — the underlying helper offers no way to dismiss
 * it — but the answer has already been decided, which is the fail-closed direction.
 * <p>
 * Three outcomes: <b>Allow once</b>, <b>Allow for this session</b> (only when the authorizer
 * offers it), and deny — which is what dismissing, cancelling, or pressing Escape produces, so
 * the safe answer is the one that requires no decision.
 * <p>
 * "Always allow, permanently" is deliberately <em>not</em> a button here. A standing grant that
 * survives restarts is a considered decision, not one to make while a model is waiting; it lives
 * in Settings as a per-tool policy, where it sits next to the tool's risk class and can be
 * reviewed and revoked.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 3.0
 */
public final class FxConsentPrompt implements LauncherMcpAuthorizer.ConsentPrompt
{
    /**
     * How long to wait for an answer before denying.
     * <p>
     * Tool invocation is serialized through a single-threaded executor, so a call blocked here
     * stalls every other call. Two minutes is long enough for a user who stepped away briefly
     * and short enough that an unattended launcher recovers on its own.
     */
    public static final long CONSENT_TIMEOUT_SECONDS = 120L;

    /** Longest client name shown in the dialog. */
    static final int MAX_CLIENT_NAME_LENGTH = 64;

    /** Longest tool-supplied consent detail shown in the dialog. */
    private static final int MAX_DETAIL_LENGTH = 600;

    @Override
    public boolean isAvailable()
    {
        try {
            return MCLauncherGuiController.getTopStageOrNull() != null;
        }
        catch ( Exception e ) {
            // No toolkit, no window, no dialog. Reporting unavailable makes the caller deny.
            return false;
        }
    }

    @Override
    public LauncherMcpAuthorizer.Answer ask( McpTool tool, McpCallContext context,
                                             JsonObject arguments )
    {
        return ask( tool, context, arguments, true );
    }

    /**
     * Shows the consent dialog. When {@code offerSessionGrant} is {@code false} the second
     * button is the dialog's own Cancel rather than "Allow for this session", so the only ways
     * out are allowing this one call or refusing it.
     *
     * @param tool              the tool being called
     * @param context           who is calling
     * @param arguments         the call arguments
     * @param offerSessionGrant whether "Allow for this session" may be offered
     *
     * @return the user's answer
     *
     * @since 2026.10
     */
    @Override
    public LauncherMcpAuthorizer.Answer ask( McpTool tool, McpCallContext context,
                                             JsonObject arguments, boolean offerSessionGrant )
    {
        if ( tool == null || context == null || !isAvailable() ) {
            return LauncherMcpAuthorizer.Answer.DENY;
        }

        String client = clientNameShown( context.clientName() );
        CompletableFuture< Integer > answer = CompletableFuture.supplyAsync( () ->
                GUIUtilities.showQuestionMessageMultiline(
                        LocalizationManager.get( "dialog.mcp.consent.title" ),
                        LocalizationManager.format( "dialog.mcp.consent.header",
                                                    client, tool.displayTitle() ),
                        LocalizationManager.format( "dialog.mcp.consent.body",
                                                    client, tool.name(),
                                                    tool.displayDescription(),
                                                    detailedArguments( tool, arguments ) ),
                        LocalizationManager.get( "dialog.mcp.consent.button.allowOnce" ),
                        // The question helper folds a second label equal to its own Cancel
                        // into the dialog's cancel button, so this yields Allow once / Cancel.
                        LocalizationManager.get( offerSessionGrant
                                                 ? "dialog.mcp.consent.button.allowSession"
                                                 : "dialog.button.cancel" ),
                        MCLauncherGuiController.getTopStageOrNull() ), runnable -> {
            Thread thread = new Thread( runnable, "mcp-consent" );
            thread.setDaemon( true );
            thread.start();
        } );

        try {
            // The question helper returns 1 for the first button, 2 for the second, and 0 for
            // cancel or dismiss. Dismissing therefore denies, which is the point: the answer
            // that needs no decision is the safe one.
            int chosen = answer.get( CONSENT_TIMEOUT_SECONDS, TimeUnit.SECONDS );
            return switch ( chosen ) {
                case 1 -> LauncherMcpAuthorizer.Answer.ALLOW_ONCE;
                case 2 -> offerSessionGrant ? LauncherMcpAuthorizer.Answer.ALLOW_FOR_SESSION
                                            : LauncherMcpAuthorizer.Answer.DENY;
                default -> LauncherMcpAuthorizer.Answer.DENY;
            };
        }
        catch ( TimeoutException e ) {
            Logger.logStd( LocalizationManager.format( "log.mcpConsent.promptTimedOut", tool.name() ) );
            return LauncherMcpAuthorizer.Answer.DENY;
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            return LauncherMcpAuthorizer.Answer.DENY;
        }
        catch ( Exception e ) {
            Logger.logError( LocalizationManager.format( "log.mcpConsent.promptFailed", tool.name() ) );
            Logger.logThrowable( e );
            return LauncherMcpAuthorizer.Answer.DENY;
        }
    }

    /**
     * Returns the client's self-reported name as the dialog shows it: one line, cleaned, short.
     *
     * @param clientName the name the client sent
     *
     * @return the name to show
     *
     * @since 2026.12
     */
    static String clientNameShown( String clientName )
    {
        String shown = UntrustedText.singleLine( clientName, MAX_CLIENT_NAME_LENGTH );
        return shown.isEmpty() ? "?" : shown;
    }

    /**
     * Renders a tool call's arguments for the dialog, one declared field per line in the
     * schema's order, so the user is answering a concrete question — "install a modpack from
     * example.com" — rather than a bare tool name.
     *
     * @param tool      the tool being called
     * @param arguments the call arguments, possibly {@code null}
     *
     * @return the lines, each starting on a new line, or a "no arguments" marker
     *
     * @since 2026.12
     */
    static String describeArguments( McpTool tool, JsonObject arguments )
    {
        List< McpToolArguments.ConsentLine > lines = McpToolArguments.consentLines( tool, arguments );
        if ( lines.isEmpty() ) {
            return LocalizationManager.get( "dialog.mcp.consent.noArguments" );
        }
        StringBuilder out = new StringBuilder();
        for ( McpToolArguments.ConsentLine line : lines ) {
            out.append( '\n' );
            String label = line.isHost()
                           ? LocalizationManager.format( "dialog.mcp.consent.argumentHost", line.name() )
                           : line.name();
            out.append( "  " ).append( label ).append( ": " ).append( line.value() );
        }
        return out.toString();
    }

    /**
     * Builds the argument block for the dialog, appending the tool's own consent detail when it
     * offers one.
     *
     * <p>For a destructive tool that detail is what the user is actually deciding about —
     * "4.2 GB, 3 worlds" rather than a pack name — so it goes after the arguments where it
     * reads as the consequence rather than as more parameters. It can carry a pack name, so it
     * is cleaned like the arguments.</p>
     *
     * @param tool      the tool being called
     * @param arguments the call arguments
     *
     * @return the assembled block
     */
    private static String detailedArguments( McpTool tool, JsonObject arguments )
    {
        String summary = describeArguments( tool, arguments );
        String detail;
        try {
            detail = tool.consentDetail( arguments );
        }
        catch ( Exception e ) {
            // A detail that cannot be computed must not stop the prompt: the user still needs
            // to be asked, just with less context.
            Logger.logWarningSilent( LocalizationManager.format( "log.mcpConsent.detailFailed", tool.name() ) );
            detail = null;
        }
        return detail == null || detail.isBlank()
               ? summary
               : summary + "\n\n" + UntrustedText.singleLine( detail, MAX_DETAIL_LENGTH );
    }

}
