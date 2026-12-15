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

package me.cortex.jarscanner;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cancelled scan ends with an {@link InterruptedException}, never with results, and a cancel
 * aimed at one scan leaves a scan on another thread running.
 */
class ScanCancelTest
{
    @Test
    void cancelledScanThrowsAndOtherScanCompletes( @TempDir Path dir ) throws Exception
    {
        for ( int i = 0; i < 50; i++ ) {
            Files.writeString( dir.resolve( "f" + i + ".txt" ), "x" );
        }
        CountDownLatch inScanA = new CountDownLatch( 1 );
        CountDownLatch release = new CountDownLatch( 1 );
        AtomicReference< Object > outcomeA = new AtomicReference<>();
        AtomicReference< Object > outcomeB = new AtomicReference<>();

        Thread a = new Thread( () -> {
            try {
                outcomeA.set( Main.run( 1, dir, false, List.of(), s -> s, p -> {
                    inScanA.countDown();
                    try {
                        release.await( 10, TimeUnit.SECONDS );
                    }
                    catch ( InterruptedException ignored ) { /* the test drives this */ }
                    return p;
                } ) );
            }
            catch ( Throwable t ) {
                outcomeA.set( t );
            }
        } );
        a.start();
        assertTrue( inScanA.await( 10, TimeUnit.SECONDS ) );

        Thread b = new Thread( () -> {
            try {
                outcomeB.set( Main.run( 1, dir, false, List.of(), s -> s, null ) );
            }
            catch ( Throwable t ) {
                outcomeB.set( t );
            }
        } );
        Main.cancelScansStartedBy( a );
        b.start();
        b.join( 30_000 );
        release.countDown();
        a.join( 30_000 );

        assertInstanceOf( InterruptedException.class, outcomeA.get() );
        assertNotNull( outcomeB.get() );
        assertInstanceOf( Results.class, outcomeB.get() );
    }
}
