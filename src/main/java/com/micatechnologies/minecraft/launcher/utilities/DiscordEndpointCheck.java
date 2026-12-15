/*
 * Copyright (c) 2026 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without
 * even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with this program. If
 * not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.utilities;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinDef;
import com.sun.jna.platform.win32.WinNT;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Checks that the Discord IPC endpoints the Discord RPC library would connect to belong to this
 * account. When Discord is not running, another account on the same computer can create a pipe
 * or socket under Discord's name and read the launcher's presence, or send it join requests.
 * <p>
 * The library opens every {@code discord-ipc-0} to {@code discord-ipc-9} it finds, so each one
 * that exists must pass. The endpoint locations mirror the library's own search.
 *
 * @since 2026.12
 */
public final class DiscordEndpointCheck
{
    /** The environment variables the library reads, in order, for the socket folder. */
    private static final String[] UNIX_DIR_VARIABLES = { "XDG_RUNTIME_DIR", "TMPDIR", "TMP", "TEMP" };

    /** Sub-folders the library prefers when they exist and are not empty (Snap, Flatpak). */
    private static final String[] UNIX_SUBFOLDERS = { "/snap.discord", "/app/com.discordapp.Discord" };

    private DiscordEndpointCheck()
    {
    }

    /**
     * Returns the first endpoint that exists but does not belong to this account, or empty when
     * every existing endpoint is this account's (or none exists, in which case the library finds
     * nothing to connect to anyway).
     *
     * @return the name of a foreign endpoint, if there is one
     */
    public static Optional< String > firstForeignEndpoint()
    {
        boolean windows = System.getProperty( "os.name", "" ).toLowerCase().contains( "win" );
        for ( int i = 0; i < 10; i++ ) {
            String name = "discord-ipc-" + i;
            try {
                if ( windows ? !windowsPipeIsOurs( "\\\\.\\pipe\\" + name ) : !unixSocketIsOurs( unixSocket( i ) ) ) {
                    return Optional.of( name );
                }
            }
            catch ( RuntimeException | IOException | LinkageError e ) {
                // Could not tell who owns it: do not trust it.
                return Optional.of( name );
            }
        }
        return Optional.empty();
    }

    /** The socket path the library would use for {@code index}. */
    static Path unixSocket( int index )
    {
        String dir = null;
        for ( String variable : UNIX_DIR_VARIABLES ) {
            dir = System.getenv( variable );
            if ( dir != null ) {
                break;
            }
        }
        if ( dir == null ) {
            dir = "/tmp";
        }
        for ( String sub : UNIX_SUBFOLDERS ) {
            File folder = new File( dir + sub );
            String[] entries = folder.isDirectory() ? folder.list() : null;
            if ( entries != null && entries.length > 0 ) {
                dir = dir + sub;
                break;
            }
        }
        return Path.of( dir, "discord-ipc-" + index );
    }

    /**
     * Whether a socket path is absent or owned by this account (by uid).
     *
     * @param socket the socket path
     *
     * @return {@code true} if it does not exist or this account owns it
     *
     * @throws IOException when its owner cannot be read
     */
    static boolean unixSocketIsOurs( Path socket ) throws IOException
    {
        if ( !Files.exists( socket, LinkOption.NOFOLLOW_LINKS ) ) {
            return true;
        }
        Object owner = Files.getAttribute( socket, "unix:uid", LinkOption.NOFOLLOW_LINKS );
        return owner != null && owner.equals( currentUid() );
    }

    /** This account's uid, read from a file it just created. */
    private static Object currentUid() throws IOException
    {
        Path probe = Files.createTempFile( "mmcl-uid-", ".tmp" );
        try {
            return Files.getAttribute( probe, "unix:uid" );
        }
        finally {
            Files.deleteIfExists( probe );
        }
    }

    /**
     * Whether a named pipe is absent or served by a process running as this account.
     *
     * @param pipe the pipe path
     *
     * @return {@code true} if it does not exist or its server runs as this account
     */
    static boolean windowsPipeIsOurs( String pipe )
    {
        WinNT.HANDLE handle = Kernel32.INSTANCE.CreateFile( pipe, WinNT.GENERIC_READ | WinNT.GENERIC_WRITE, 0, null,
                                                            WinNT.OPEN_EXISTING, 0, null );
        if ( WinBase.INVALID_HANDLE_VALUE.equals( handle ) ) {
            // ERROR_FILE_NOT_FOUND: no such pipe. Busy (all instances taken) counts as absent too:
            // the library cannot connect to it either.
            return true;
        }
        try {
            WinDef.ULONGByReference pid = new WinDef.ULONGByReference();
            if ( !Kernel32.INSTANCE.GetNamedPipeServerProcessId( handle, pid ) ) {
                return false;
            }
            Optional< String > server = ProcessHandle.of( pid.getValue().longValue() )
                                                     .flatMap( p -> p.info().user() );
            Optional< String > self = ProcessHandle.current().info().user();
            return server.isPresent() && self.isPresent() && server.get().equalsIgnoreCase( self.get() );
        }
        finally {
            Kernel32.INSTANCE.CloseHandle( handle );
        }
    }
}
