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

package com.micatechnologies.minecraft.launcher.mcp.transport;

import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.mcp.McpEndpointFile;
import com.micatechnologies.minecraft.launcher.mcp.protocol.JsonRpcCodec;
import com.micatechnologies.minecraft.launcher.mcp.protocol.McpErrors;
import com.micatechnologies.minecraft.launcher.mcp.protocol.McpMethods;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Bridges an MCP client's stdio pipe to a running launcher's loopback HTTP server.
 * <p>
 * MCP clients overwhelmingly launch servers as a subprocess and speak newline-delimited
 * JSON-RPC over stdin and stdout. The launcher cannot <em>be</em> that subprocess — it enforces
 * single-instance because concurrent processes mutating the same modpack folders is unsafe — so
 * {@code launcher --mcp} instead runs this thin relay, which forwards each line to the launcher
 * that actually owns the files and writes the reply back.
 * <p>
 * <b>Nothing is interpreted on the way through.</b> The proxy does not validate or rewrite
 * messages; the running launcher applies every admission check and approval decision exactly
 * as it would for a direct HTTP client. A compromised relay therefore gains nothing that a
 * local process could not already attempt by talking to the port itself. The relay only looks
 * at a message's method to remember the client's {@code initialize}, so that when the launcher
 * answers {@code 404} — the session expired or was evicted — it can re-run the handshake and
 * retry once instead of failing every later call. It ends its session with {@code DELETE} when
 * the client closes stdin, so a client restart does not leave a session behind.
 * <p>
 * <b>stdout carries protocol only.</b> Every diagnostic goes to stderr — a stray log line on
 * stdout would corrupt the JSON-RPC stream and break the client, which is why the relay never
 * uses the launcher's normal logger.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 3.0
 */
public final class StdioProxy
{
    /** How long to wait for the launcher to answer one message. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds( 180 );

    /** Exit code used when no running launcher could be found. */
    public static final int EXIT_NO_LAUNCHER = 2;

    /**
     * Exit code used when the program on the endpoint file's port could not show that it is
     * the launcher that wrote the file. The token is not sent to it.
     */
    public static final int EXIT_NOT_THE_LAUNCHER = 3;

    /**
     * Runs the relay until stdin closes.
     *
     * @param endpointPath where to read the running launcher's endpoint descriptor
     * @param in           the client's stdin
     * @param out          the client's stdout — protocol only, never diagnostics
     * @param err          where diagnostics go
     *
     * @return the process exit code
     *
     * @since 3.0
     */
    public static int run( Path endpointPath, InputStream in, PrintStream out, PrintStream err )
    {
        McpEndpointFile.Endpoint endpoint = McpEndpointFile.readLive( endpointPath );
        if ( endpoint == null ) {
            // readLive treats a file left by a dead process as absent, so this covers both
            // "never started" and "crashed without cleaning up".
            err.println( "No running Mica Minecraft Launcher with the MCP server enabled was "
                                 + "found. Start the launcher and turn on Settings → Security "
                                 + "→ Enable MCP server, then reconnect." );
            return EXIT_NO_LAUNCHER;
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout( Duration.ofSeconds( 10 ) )
                .build();
        URI target = URI.create( "http://127.0.0.1:" + endpoint.port() + LoopbackHttpTransport.PATH );
        if ( !confirmLauncher( client, target, endpoint.token() ) ) {
            // Whatever answers on that port does not hold the token: the launcher has gone and
            // something else took the port. Sending it the token would hand it over.
            err.println( "The program on port " + endpoint.port() + " is not the Mica Minecraft "
                                 + "Launcher that wrote the endpoint file. Restart the launcher, "
                                 + "then reconnect." );
            return EXIT_NOT_THE_LAUNCHER;
        }
        String sessionId = null;
        String initializeLine = null;
        boolean confirmed = true;

        try ( BufferedReader reader = new BufferedReader(
                new InputStreamReader( in, StandardCharsets.UTF_8 ) ) ) {
            String line;
            while ( ( line = reader.readLine() ) != null ) {
                if ( line.isBlank() ) {
                    continue;
                }
                boolean isInitialize = isInitialize( line );
                if ( isInitialize ) {
                    initializeLine = line;
                }
                // The launcher may have closed since the last message and another program
                // taken its port, so each message is preceded by the proof check: the token is
                // sent only to a program that shows it already holds it.
                confirmed = confirmLauncher( client, target, endpoint.token() );
                if ( !confirmed ) {
                    out.println( JsonRpcCodec.encode( transportError(
                            line, "Could not reach the launcher. It may have been closed." ) ) );
                    out.flush();
                    continue;
                }

                // A handshake always starts a new session, so it is sent without the old id.
                Relayed relayed = relay( client, target, endpoint.token(),
                                         isInitialize ? null : sessionId, line, err );
                if ( relayed.sessionUnknown() && initializeLine != null ) {
                    // The launcher no longer holds our session (idle expiry or eviction). The
                    // transport specification says to initialize again; do that on the
                    // client's behalf with its own handshake, then retry this message once.
                    String renewed = reinitialize( client, target, endpoint.token(), initializeLine, err );
                    if ( renewed != null ) {
                        sessionId = renewed;
                        relayed = relay( client, target, endpoint.token(), sessionId, line, err );
                    }
                }
                if ( relayed.unreachable() ) {
                    confirmed = false;
                }
                if ( relayed.sessionId() != null ) {
                    sessionId = relayed.sessionId();
                }
                if ( relayed.body() != null ) {
                    // One message per line, flushed immediately: a client blocked waiting on a
                    // buffered reply would look like a hung server.
                    out.println( relayed.body() );
                    out.flush();
                }
            }
        }
        catch ( IOException e ) {
            err.println( "MCP relay stopped: " + e.getClass().getSimpleName() );
            if ( confirmed ) {
                endSession( client, target, endpoint.token(), sessionId );
            }
            return 1;
        }
        if ( confirmed ) {
            endSession( client, target, endpoint.token(), sessionId );
        }
        return 0;
    }

    /**
     * Reports whether a message is an {@code initialize} request.
     *
     * @param line the raw JSON-RPC message
     *
     * @return {@code true} for a well-formed {@code initialize}
     */
    /**
     * Asks the program on the endpoint's port to prove it holds the token, without sending the
     * token: a request with no credentials and a fresh challenge, whose answer must match.
     *
     * @param client the HTTP client
     * @param target the endpoint URL
     * @param token  the token from the endpoint file
     *
     * @return {@code true} only when the answer proves the program holds the token
     */
    static boolean confirmLauncher( HttpClient client, URI target, String token )
    {
        String challenge = McpLauncherProof.newChallenge();
        try {
            HttpResponse< Void > response = client.send(
                    HttpRequest.newBuilder( target )
                               .POST( HttpRequest.BodyPublishers.noBody() )
                               .header( McpLauncherProof.CHALLENGE_HEADER, challenge )
                               .header( "Content-Type", "application/json" )
                               .timeout( Duration.ofSeconds( 10 ) )
                               .build(),
                    HttpResponse.BodyHandlers.discarding() );
            return McpLauncherProof.verify( token, challenge, response.headers()
                    .firstValue( McpLauncherProof.PROOF_HEADER ).orElse( null ) );
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            return false;
        }
        catch ( Exception e ) {
            return false;
        }
    }

    private static boolean isInitialize( String line )
    {
        JsonRpcCodec.Parse parse = JsonRpcCodec.parse( line );
        return parse.ok() && McpMethods.INITIALIZE.equals( parse.message().method() );
    }

    /**
     * Re-runs the client's handshake to obtain a new session, and completes it with the
     * {@code notifications/initialized} the client would have sent. Neither reply reaches the
     * client: it already holds the answer to its original {@code initialize}.
     *
     * @param client         the HTTP client
     * @param target         the launcher's MCP endpoint
     * @param token          the bearer token from the endpoint file
     * @param initializeLine the client's original {@code initialize} message
     * @param err            where diagnostics go
     *
     * @return the new session id, or {@code null} when the handshake failed
     */
    private static String reinitialize( HttpClient client, URI target, String token,
                                        String initializeLine, PrintStream err )
    {
        Relayed handshake = relay( client, target, token, null, initializeLine, err );
        if ( handshake.sessionId() == null ) {
            err.println( "MCP relay: could not re-establish the session" );
            return null;
        }
        err.println( "MCP relay: session expired; re-initialized" );
        relay( client, target, token, handshake.sessionId(),
               "{\"jsonrpc\":\"2.0\",\"method\":\"" + McpMethods.NOTIFICATIONS_INITIALIZED + "\"}",
               err );
        return handshake.sessionId();
    }

    /**
     * Ends the relay's session, best effort, so a client restart does not leave a session
     * holding a slot on the launcher until it idles out.
     *
     * @param client    the HTTP client
     * @param target    the launcher's MCP endpoint
     * @param token     the bearer token from the endpoint file
     * @param sessionId the session to end, or {@code null} when none was established
     */
    private static void endSession( HttpClient client, URI target, String token, String sessionId )
    {
        if ( sessionId == null ) {
            return;
        }
        try {
            client.send( HttpRequest.newBuilder( target )
                                 .DELETE()
                                 .header( "Authorization", "Bearer " + token )
                                 .header( LoopbackHttpTransport.SESSION_HEADER, sessionId )
                                 .timeout( Duration.ofSeconds( 5 ) )
                                 .build(),
                         HttpResponse.BodyHandlers.discarding() );
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
        }
        catch ( Exception ignored ) {
            // The launcher may already be gone; its idle expiry will reclaim the session.
        }
    }

    /**
     * One relayed message's outcome.
     *
     * @param body           the response line to write to stdout, or {@code null} for a
     *                       notification, which must not be answered
     * @param sessionId      the session id the launcher assigned, or {@code null} when unchanged
     * @param sessionUnknown whether the launcher answered {@code 404}: it does not hold the
     *                       session the message carried
     *
     * @since 3.0
     */
    record Relayed( String body, String sessionId, boolean sessionUnknown, boolean unreachable )
    {
        /**
         * Constructs an outcome for a session the launcher recognised.
         *
         * @param body      the response line, or {@code null}
         * @param sessionId the assigned session id, or {@code null}
         */
        Relayed( String body, String sessionId )
        {
            this( body, sessionId, false, false );
        }

        /**
         * Constructs an outcome that may concern an unknown session.
         *
         * @param body           the response line, or {@code null}
         * @param sessionId      the assigned session id, or {@code null}
         * @param sessionUnknown whether the launcher no longer holds the session
         */
        Relayed( String body, String sessionId, boolean sessionUnknown )
        {
            this( body, sessionId, sessionUnknown, false );
        }
    }

    /**
     * Forwards one message and returns what to write back.
     *
     * @param client    the HTTP client
     * @param target    the launcher's MCP endpoint
     * @param token     the bearer token from the endpoint file
     * @param sessionId the session id established so far, or {@code null}
     * @param line      the raw JSON-RPC message
     * @param err       where diagnostics go
     *
     * @return the outcome
     */
    private static Relayed relay( HttpClient client, URI target, String token, String sessionId,
                                  String line, PrintStream err )
    {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder( target )
                    .POST( HttpRequest.BodyPublishers.ofString( line, StandardCharsets.UTF_8 ) )
                    .header( "Authorization", "Bearer " + token )
                    .header( "Content-Type", "application/json" )
                    .timeout( REQUEST_TIMEOUT );
            if ( sessionId != null ) {
                request.header( LoopbackHttpTransport.SESSION_HEADER, sessionId );
            }

            HttpResponse< String > response = client.send( request.build(),
                                                           HttpResponse.BodyHandlers.ofString() );
            String assigned = response.headers()
                    .firstValue( LoopbackHttpTransport.SESSION_HEADER ).orElse( null );

            if ( response.statusCode() == 404 && sessionId != null ) {
                // Our session is gone. The launcher's own JSON-RPC error is passed through if
                // the caller cannot recover by re-initializing.
                String body = response.body() == null || response.body().isBlank() ? null : response.body();
                return new Relayed( body, null, true );
            }
            if ( response.statusCode() == 202 || response.body() == null || response.body().isBlank() ) {
                // Accepted with no content: the message was a notification.
                return new Relayed( null, assigned );
            }
            if ( response.statusCode() == 400 && response.body() != null && !response.body().isBlank() ) {
                // The launcher explained the refusal in JSON-RPC terms; that is more useful to
                // the client than a generic transport error.
                return new Relayed( response.body(), assigned );
            }
            if ( response.statusCode() != 200 ) {
                // Turn a transport-level rejection into a JSON-RPC error the client can read,
                // rather than letting it see a silent gap where a reply should be.
                err.println( "MCP relay: launcher returned HTTP " + response.statusCode() );
                return new Relayed( JsonRpcCodec.encode( transportError(
                        line, "The launcher refused the request (HTTP " + response.statusCode()
                                + "). The MCP server may have been turned off." ) ), assigned );
            }
            return new Relayed( response.body(), assigned );
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            return new Relayed( JsonRpcCodec.encode( transportError( line, "Interrupted" ) ), null );
        }
        catch ( Exception e ) {
            err.println( "MCP relay: " + e.getClass().getSimpleName() );
            return new Relayed( JsonRpcCodec.encode( transportError(
                    line, "Could not reach the launcher. It may have been closed." ) ), null, false, true );
        }
    }

    /**
     * Builds a JSON-RPC error carrying the original request's id where one can be recovered.
     * <p>
     * The id is re-parsed from the outgoing line rather than tracked, because the relay is
     * deliberately stateless about message content — and a client waiting on a specific id
     * needs that id back or it will wait forever.
     *
     * @param line    the message that failed
     * @param message the human-readable reason
     *
     * @return the error response
     */
    private static JsonObject transportError( String line, String message )
    {
        JsonRpcCodec.Parse parse = JsonRpcCodec.parse( line );
        return JsonRpcCodec.error( parse.ok() ? parse.message().id() : null,
                                   McpErrors.INTERNAL_ERROR, message );
    }

    /**
     * Not instantiable.
     */
    private StdioProxy()
    {
        throw new AssertionError( "StdioProxy is a utility class and must not be instantiated" );
    }
}
