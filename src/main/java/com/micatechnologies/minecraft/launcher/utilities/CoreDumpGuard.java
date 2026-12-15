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

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Structure;

/**
 * Keeps the launcher's memory, which holds sign-in tokens and the key that protects them, out of
 * core dumps on Linux and macOS. Called once at the start of {@code main}, before any account is
 * read. Best effort: a failure leaves the process as it was and is never reported, because it
 * runs before logging and the locale are set up.
 * <p>
 * On Linux the process is marked not dumpable, which also stops other programs running as the
 * same user from reading its memory. That mark resets when a program is started with exec, so
 * the game is not affected. On macOS the core file size limit is set to zero.
 *
 * @since 2026.12
 */
public final class CoreDumpGuard
{
    /** {@code PR_SET_DUMPABLE} from {@code <linux/prctl.h>}. */
    static final int PR_SET_DUMPABLE = 4;

    /** {@code RLIMIT_CORE} on macOS ({@code <sys/resource.h>}). */
    static final int MAC_RLIMIT_CORE = 4;

    private static volatile boolean applied;

    private CoreDumpGuard()
    {
    }

    /** The C library calls used here. */
    interface CLib extends Library
    {
        int prctl( int option, long arg2, long arg3, long arg4, long arg5 );

        int setrlimit( int resource, RLimit limit );
    }

    /** {@code struct rlimit}: two 64-bit values on the 64-bit platforms the launcher ships for. */
    @Structure.FieldOrder( { "rlimCur", "rlimMax" } )
    public static class RLimit extends Structure
    {
        public long rlimCur;

        public long rlimMax;
    }

    /**
     * Applies the guard for this operating system. Does nothing on Windows or when it has
     * already run.
     */
    public static void apply()
    {
        if ( applied ) {
            return;
        }
        applied = true;
        String os = System.getProperty( "os.name", "" ).toLowerCase( java.util.Locale.ROOT );
        try {
            if ( os.contains( "linux" ) ) {
                Native.load( "c", CLib.class ).prctl( PR_SET_DUMPABLE, 0, 0, 0, 0 );
            }
            else if ( os.contains( "mac" ) ) {
                RLimit none = new RLimit();
                none.rlimCur = 0;
                none.rlimMax = 0;
                Native.load( "c", CLib.class ).setrlimit( MAC_RLIMIT_CORE, none );
            }
        }
        catch ( Throwable ignored ) {
            // Best effort; see the class comment.
        }
    }
}
