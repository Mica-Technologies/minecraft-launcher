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

import com.micatechnologies.minecraft.launcher.utilities.SingleInstanceLock.ForwardResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers how a second launch reads the running launcher's reply to a forward. The reply decides
 * whether the second launch exits quietly (a window is coming forward) or tells the user why
 * nothing appeared, so a misread either hides a stuck launcher or nags over a working one.
 *
 * @since 2026.10
 */
class SingleInstanceLockReplyTest
{
    @Test
    void aHolderWithAWindowIsDelivered()
    {
        assertEquals( ForwardResult.DELIVERED, SingleInstanceLock.parseReply( "OK WINDOW" ) );
    }

    @Test
    void aHolderWithoutAWindowIsReported()
    {
        assertEquals( ForwardResult.DELIVERED_NO_WINDOW, SingleInstanceLock.parseReply( "OK NOWINDOW" ) );
    }

    @Test
    void trailingWhitespaceIsTolerated()
    {
        assertEquals( ForwardResult.DELIVERED_NO_WINDOW, SingleInstanceLock.parseReply( "OK NOWINDOW \r" ) );
    }

    @Test
    void noReplyMeansAnOlderLauncherAndCountsAsDelivered()
    {
        // Launchers from before the reply never send one; their window still comes forward.
        assertEquals( ForwardResult.UNCONFIRMED, SingleInstanceLock.parseReply( null ) );
        assertTrue( ForwardResult.UNCONFIRMED.delivered() );
    }

    @Test
    void aRejectedTokenIsReportedNotTreatedAsDelivered()
    {
        // A stale token file must not look like an older launcher's silent hang-up.
        assertEquals( ForwardResult.REJECTED, SingleInstanceLock.parseReply( "REJECTED" ) );
        assertFalse( ForwardResult.REJECTED.delivered() );
    }

    @Test
    void anUnknownReplyIsUnconfirmed()
    {
        assertEquals( ForwardResult.UNCONFIRMED, SingleInstanceLock.parseReply( "HELLO" ) );
        assertEquals( ForwardResult.UNCONFIRMED, SingleInstanceLock.parseReply( "" ) );
    }

    @Test
    void onlyDeliveredResultsLetTheSecondLaunchExitQuietly()
    {
        assertTrue( ForwardResult.DELIVERED.delivered() );
        assertFalse( ForwardResult.DELIVERED_NO_WINDOW.delivered() );
        assertFalse( ForwardResult.NO_TOKEN.delivered() );
        assertFalse( ForwardResult.UNREACHABLE.delivered() );
        assertFalse( ForwardResult.HOLDER_NOT_RESPONDING.delivered() );
    }

    @Test
    void aFrozenHolderIsReportedWithItsProcessId()
    {
        // Exiting quietly into a frozen launcher left every later start doing nothing.
        assertEquals( ForwardResult.HOLDER_NOT_RESPONDING, SingleInstanceLock.parseReply( "OK HUNG 4242" ) );
        assertEquals( 4242L, SingleInstanceLock.parseHungPid( "OK HUNG 4242\r" ) );
    }

    @Test
    void aMalformedHungReplyNamesNoProcess()
    {
        assertEquals( -1L, SingleInstanceLock.parseHungPid( "OK HUNG" ) );
        assertEquals( -1L, SingleInstanceLock.parseHungPid( "OK HUNG abc" ) );
        assertEquals( -1L, SingleInstanceLock.parseHungPid( "OK HUNG -5" ) );
        assertEquals( -1L, SingleInstanceLock.parseHungPid( "OK WINDOW" ) );
        assertEquals( -1L, SingleInstanceLock.parseHungPid( null ) );
    }

    @org.junit.jupiter.api.Test
    void onlyAnotherCopyOfThisLauncherMayBeOfferedForEnding()
    {
        org.junit.jupiter.api.Assertions.assertFalse( SingleInstanceLock.isOwnLauncherProcess( ProcessHandle.current().pid() ) );
        org.junit.jupiter.api.Assertions.assertFalse( SingleInstanceLock.isOwnLauncherProcess( -1 ) );
        org.junit.jupiter.api.Assertions.assertFalse( SingleInstanceLock.isOwnLauncherProcess( Long.MAX_VALUE ) );
        ProcessHandle.Info self = ProcessHandle.current().info();
        org.junit.jupiter.api.Assertions.assertTrue( SingleInstanceLock.sameProgramAndUser( self, self ) );
        ProcessHandle.Info unknown = new ProcessHandle.Info()
        {
            public java.util.Optional< String > command() { return java.util.Optional.empty(); }
            public java.util.Optional< String > commandLine() { return java.util.Optional.empty(); }
            public java.util.Optional< String[] > arguments() { return java.util.Optional.empty(); }
            public java.util.Optional< java.time.Instant > startInstant() { return java.util.Optional.empty(); }
            public java.util.Optional< java.time.Duration > totalCpuDuration() { return java.util.Optional.empty(); }
            public java.util.Optional< String > user() { return java.util.Optional.empty(); }
        };
        org.junit.jupiter.api.Assertions.assertFalse( SingleInstanceLock.sameProgramAndUser( unknown, self ) );
    }

    @org.junit.jupiter.api.Test
    void anOverlongOrEndlessLineIsRefused()
    {
        long later = System.nanoTime() + 60_000_000_000L;
        java.io.Reader endless = new java.io.Reader()
        {
            public int read( char[] b, int off, int len ) { java.util.Arrays.fill( b, off, off + len, 'a' ); return len; }
            public void close() { }
        };
        org.junit.jupiter.api.Assertions.assertThrows( java.io.IOException.class,
                () -> SingleInstanceLock.readCappedLine( endless, SingleInstanceLock.MAX_LINE_CHARS, later ) );
        org.junit.jupiter.api.Assertions.assertThrows( java.io.IOException.class,
                () -> SingleInstanceLock.readCappedLine( new java.io.StringReader( "slow line\n" ), 100, System.nanoTime() - 1 ) );
    }

    @org.junit.jupiter.api.Test
    void ordinaryLinesAreRead() throws Exception
    {
        java.io.Reader r = new java.io.StringReader( "token\nmmcl://open\n" );
        long later = System.nanoTime() + 60_000_000_000L;
        assertEquals( "token", SingleInstanceLock.readCappedLine( r, 100, later ) );
        assertEquals( "mmcl://open", SingleInstanceLock.readCappedLine( r, 100, later ) );
        org.junit.jupiter.api.Assertions.assertNull( SingleInstanceLock.readCappedLine( r, 100, later ) );
    }
}
