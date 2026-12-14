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
import com.micatechnologies.minecraft.launcher.consts.LauncherConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.mcp.approval.McpAuthorizer;
import com.micatechnologies.minecraft.launcher.mcp.protocol.JsonRpcCodec;
import com.micatechnologies.minecraft.launcher.mcp.protocol.JsonRpcMessage;
import com.micatechnologies.minecraft.launcher.mcp.protocol.McpErrors;
import com.micatechnologies.minecraft.launcher.mcp.protocol.McpMethods;
import com.micatechnologies.minecraft.launcher.mcp.resources.McpResourceRegistry;
import com.micatechnologies.minecraft.launcher.mcp.session.McpSession;
import com.micatechnologies.minecraft.launcher.mcp.session.McpSessionRegistry;
import com.micatechnologies.minecraft.launcher.mcp.tools.McpToolRegistry;
import com.micatechnologies.minecraft.launcher.mcp.transport.LoopbackHttpTransport;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The launcher's MCP server: lifecycle, session management, and request serialization.
 * <p>
 * <b>Tool calls are serialized.</b> {@code tools/call} and {@code resources/read} — the
 * methods that reach launcher state and the approval gate — are dispatched through a
 * single-threaded executor, because {@code GameModPackManager} is {@code static synchronized}
 * and several pack operations are not safe to interleave. Serializing here makes concurrent
 * calls well-defined instead of racy, at the cost of throughput this workload does not need.
 * <p>
 * Everything else — the handshake, {@code ping}, the listings, notifications — is answered on
 * the transport thread without queuing. A call can sit in the queue for up to two minutes on a
 * consent dialog; if a ping or a {@code tools/list} waited behind it, clients would time out
 * and drop the connection while the user was still reading the question.
 * <p>
 * Starting generates a fresh bearer token and publishes it, with the bound port, to the
 * owner-only endpoint file. The token is per-launch: a client that cached one from a previous
 * run has to re-read the file rather than reconnecting with a stale credential.
 *
 * @author Mica Technologies
 * @version 1.0
 * @since 3.0
 */
public final class McpServer
{
    /** Live sessions. */
    private final McpSessionRegistry sessions = new McpSessionRegistry();

    /** Dispatches validated messages. */
    private final McpRequestHandler handler;

    /** The HTTP listener, or {@code null} while stopped. */
    private LoopbackHttpTransport transport;

    /** Serializes message dispatch. {@code null} while stopped. */
    private ExecutorService dispatcher;

    /** The per-launch bearer token, or {@code null} while stopped. */
    private String token;

    /** The bound port, or {@code 0} while stopped. */
    private int port;

    /** Where the endpoint file was written, or {@code null} while stopped. */
    private Path endpointPath;

    /**
     * Constructs a server.
     *
     * @param tools      the tools to expose
     * @param resources  the resources to expose
     * @param authorizer the approval gate applied to every tool call
     *
     * @since 3.0
     */
    public McpServer( McpToolRegistry tools, McpResourceRegistry resources, McpAuthorizer authorizer )
    {
        this( tools, resources, authorizer, new McpActivityLog() );
    }

    /**
     * Constructs a server recording into a caller-supplied activity log, so the log survives
     * the server being stopped and restarted within one launcher run.
     *
     * @param tools       the tools to expose
     * @param resources   the resources to expose
     * @param authorizer  the approval gate applied to every tool call
     * @param activityLog where each call's outcome is recorded
     *
     * @since 3.0
     */
    public McpServer( McpToolRegistry tools, McpResourceRegistry resources, McpAuthorizer authorizer,
                      McpActivityLog activityLog )
    {
        this.handler = new McpRequestHandler( tools, resources, authorizer, activityLog );
    }

    /**
     * Sets what to tell when an MCP session ends, so state tied to a session (its consent
     * grants) ends with it.
     *
     * @param listener receives the ended session's id; {@code null} for none
     *
     * @since 2026.12
     */
    public void setSessionEndListener( java.util.function.Consumer< String > listener )
    {
        sessions.setOnEnded( listener );
    }

    /**
     * Returns the activity log this server records into.
     *
     * @return the activity log
     *
     * @since 3.0
     */
    public McpActivityLog getActivityLog()
    {
        return handler.getActivityLog();
    }

    /**
     * Binds the listener, generates a bearer token, and publishes the endpoint file.
     *
     * @param requestedPort the loopback port to bind, or {@code 0} to let the OS choose
     * @param endpointFile  where to publish the endpoint descriptor, or {@code null} to skip
     *                      publishing — which is what tests that drive the server directly do
     *
     * @return the port actually bound
     *
     * @throws IOException           if the port cannot be bound or the endpoint file written
     * @throws IllegalStateException if the server is already running
     * @since 3.0
     */
    public synchronized int start( int requestedPort, Path endpointFile ) throws IOException
    {
        return start( requestedPort, endpointFile, McpAccessToken.generate() );
    }

    /**
     * Binds the listener using a caller-supplied bearer token, and publishes the endpoint file.
     * <p>
     * The token is supplied rather than generated so it can be the persisted one a client has
     * already been configured with. If the requested port is taken the server does not start
     * and {@link PortInUseException} says so: clients configured for that port would otherwise
     * keep sending their token to whatever holds it.
     *
     * @param requestedPort the loopback port to bind, or {@code 0} to let the OS choose
     * @param endpointFile  where to publish the endpoint descriptor, or {@code null} to skip
     * @param bearerToken   the token callers must present
     *
     * @return the port actually bound
     *
     * @throws PortInUseException   if the requested port is taken
     * @throws IOException           if no port could be bound or the endpoint file written
     * @throws IllegalStateException if the server is already running
     * @since 3.0
     */
    public synchronized int start( int requestedPort, Path endpointFile, String bearerToken )
            throws IOException
    {
        if ( transport != null ) {
            throw new IllegalStateException( "The MCP server is already running" );
        }

        token = bearerToken == null || bearerToken.isBlank() ? McpAccessToken.generate() : bearerToken;
        transport = new LoopbackHttpTransport( token, this::dispatch, sessions::remove );
        dispatcher = Executors.newSingleThreadExecutor( runnable -> {
            Thread thread = new Thread( runnable, "mcp-dispatch" );
            thread.setDaemon( true );
            return thread;
        } );

        try {
            port = transport.start( requestedPort );
        }
        catch ( IOException e ) {
            // Leave no half-started server behind: a transport that failed to bind must not
            // leave a token and executor alive suggesting otherwise. A taken port is not
            // swapped for another: clients configured for it would keep connecting to it.
            shutdownInternals();
            if ( requestedPort > 0 && e instanceof java.net.BindException ) {
                throw new PortInUseException( requestedPort, e );
            }
            throw e;
        }

        endpointPath = endpointFile;
        if ( endpointPath != null ) {
            try {
                McpEndpointFile.write( endpointPath, new McpEndpointFile.Endpoint(
                        port, token, ProcessHandle.current().pid(),
                        LauncherConstants.LAUNCHER_APPLICATION_VERSION ) );
            }
            catch ( IOException e ) {
                stop();
                throw e;
            }
        }

        Logger.logStd( LocalizationManager.format( "log.mcpServer.listening", String.valueOf( port ) ) );
        return port;
    }

    /**
     * The configured MCP port is held by another program, so the server did not start.
     *
     * @since 2026.12
     */
    public static final class PortInUseException extends IOException
    {
        /** The port that was taken. */
        private final int port;

        /**
         * Constructs the exception.
         *
         * @param port  the port that was taken
         * @param cause the bind failure
         *
         * @since 2026.12
         */
        public PortInUseException( int port, Throwable cause )
        {
            super( "Port " + port + " is in use", cause );
            this.port = port;
        }

        /**
         * Returns the port that was taken.
         *
         * @return the port
         *
         * @since 2026.12
         */
        public int getPort()
        {
            return port;
        }
    }

    /**
     * Stops the listener, ends every session, and removes the endpoint file.
     * <p>
     * Safe to call when already stopped, since shutdown paths run it unconditionally.
     *
     * @since 3.0
     */
    public synchronized void stop()
    {
        if ( endpointPath != null ) {
            McpEndpointFile.delete( endpointPath );
            endpointPath = null;
        }
        shutdownInternals();
        sessions.clear();
        port = 0;
        Logger.logStd( LocalizationManager.get( "log.mcpServer.stopped" ) );
    }

    /**
     * Reports whether the server is running.
     *
     * @return {@code true} while the listener is bound
     *
     * @since 3.0
     */
    public synchronized boolean isRunning()
    {
        return transport != null && transport.isRunning();
    }

    /**
     * Returns the bound loopback port.
     *
     * @return the port, or {@code 0} while stopped
     *
     * @since 3.0
     */
    public synchronized int getPort()
    {
        return port;
    }

    /**
     * Returns the per-launch bearer token.
     * <p>
     * <b>In-process callers only.</b> This is a credential: the plan's section 5.6 forbids it
     * ever reaching a tool result, a resource, an error message, or the activity log. It exists
     * so the endpoint file can be written and so tests can authenticate.
     *
     * @return the token, or {@code null} while stopped
     *
     * @since 3.0
     */
    public synchronized String getToken()
    {
        return token;
    }

    /**
     * Returns the live sessions, for the Settings page.
     *
     * @return a snapshot of the live sessions
     *
     * @since 3.0
     */
    public List< McpSession > getSessions()
    {
        // Sweep first, so a client that went away stops being listed once it has gone idle,
        // not only once someone else connects.
        sessions.evictIdle( System.currentTimeMillis() );
        return sessions.all();
    }

    /**
     * Handles one request body: parses it, resolves the session, and dispatches on the
     * single-threaded executor.
     * <p>
     * Session rules follow MCP's Streamable HTTP transport. Only {@code initialize} creates a
     * session, and its id is returned in the {@code Mcp-Session-Id} header. Any other request
     * must carry that id: without one it is refused with {@code 400}, and with one the server
     * does not hold — expired, evicted, or ended — with {@code 404}, which tells the client to
     * initialize again. The one exception is {@code ping} without an id, answered without
     * creating anything, so a liveness check needs no handshake.
     *
     * @param body      the raw request body
     * @param sessionId the {@code Mcp-Session-Id} header, or {@code null}
     *
     * @return the response to send
     */
    LoopbackHttpTransport.Response dispatch( String body, String sessionId )
    {
        JsonRpcCodec.Parse parse = JsonRpcCodec.parse( body );
        if ( !parse.ok() ) {
            return new LoopbackHttpTransport.Response( parse.error(), null );
        }

        long now = System.currentTimeMillis();
        JsonRpcMessage message = parse.message();
        String method = message.method();
        boolean hasSessionId = sessionId != null && !sessionId.isBlank();
        boolean isInitialize = McpMethods.INITIALIZE.equals( method );

        McpSession session = hasSessionId ? sessions.find( sessionId, now ) : null;
        if ( session == null ) {
            if ( isInitialize ) {
                // A fresh handshake -- including a client re-initializing after a 404, which
                // is exactly what the transport specification tells it to do.
                session = sessions.create( now );
            }
            else if ( hasSessionId ) {
                return new LoopbackHttpTransport.Response(
                        message.isNotification() ? null : JsonRpcCodec.error(
                                message.id(), McpErrors.SESSION_NOT_FOUND,
                                "Unknown or expired MCP session; send initialize to start a new one" ),
                        null, 404 );
            }
            else if ( McpMethods.PING.equals( method ) ) {
                // A liveness check with no session: answered, but nothing is registered.
                session = new McpSession( "", now );
            }
            else {
                return new LoopbackHttpTransport.Response(
                        message.isNotification() ? null : JsonRpcCodec.error(
                                message.id(), McpErrors.INVALID_REQUEST,
                                "Missing Mcp-Session-Id header; send initialize first" ),
                        null, 400 );
            }
        }

        final McpSession target = session;
        JsonObject response;
        ExecutorService serial = dispatcher;
        try {
            if ( !requiresSerialDispatch( method ) ) {
                response = handler.handle( message, target, now );
            }
            else if ( serial == null ) {
                response = JsonRpcCodec.error( message.id(), McpErrors.INTERNAL_ERROR,
                                               "The MCP server is stopping" );
            }
            else {
                Future< JsonObject > future = serial.submit(
                        () -> handler.handle( message, target, now ) );
                response = future.get();
            }
        }
        catch ( InterruptedException e ) {
            Thread.currentThread().interrupt();
            response = JsonRpcCodec.error( parse.message().id(), McpErrors.INTERNAL_ERROR,
                                           "Request was interrupted" );
        }
        catch ( ExecutionException | RuntimeException e ) {
            Logger.logError( LocalizationManager.get( "log.mcpServer.dispatchFailed" ) );
            Logger.logThrowable( e );
            response = JsonRpcCodec.error( parse.message().id(), McpErrors.INTERNAL_ERROR,
                                           "Request failed" );
        }

        // The session id is echoed on the handshake so the client can carry it afterwards.
        String echoed = isInitialize ? target.getId() : null;
        return new LoopbackHttpTransport.Response( response, echoed );
    }

    /**
     * Reports whether a method must run on the serial dispatcher.
     * <p>
     * Only the methods that reach launcher state or the approval gate are serialized. Every
     * other method reads nothing a tool call can be halfway through changing, so it is answered
     * immediately, even while a call is waiting on a consent dialog.
     *
     * @param method the JSON-RPC method
     *
     * @return {@code true} for {@code tools/call} and {@code resources/read}
     */
    static boolean requiresSerialDispatch( String method )
    {
        return McpMethods.TOOLS_CALL.equals( method ) || McpMethods.RESOURCES_READ.equals( method );
    }

    /**
     * Tears down the transport, executor, and token without touching the endpoint file.
     */
    private void shutdownInternals()
    {
        if ( transport != null ) {
            transport.stop();
            transport = null;
        }
        if ( dispatcher != null ) {
            dispatcher.shutdownNow();
            dispatcher = null;
        }
        token = null;
    }

}
