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

package com.micatechnologies.minecraft.launcher.files;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** Text written to the log cannot pose as a log entry of its own or drive the terminal. */
class LoggerLineTest
{
    @Test
    void aLineBreakCannotStartAForgedEntry()
    {
        String out = Logger.logLine( "pack name\n[App/ERROR] forged\r\n[App/ERROR] again\rx" );
        for ( String line : out.split( "\n" ) ) {
            assertFalse( line.startsWith( "[" ), line );
        }
    }

    @Test
    void terminalEscapesAndOtherControlsAreReplaced()
    {
        assertEquals( "\uFFFD[31mred a\uFFFDb\ttab", Logger.logLine( "\u001b[31mred a\u0007b\ttab" ) );
        assertEquals( "x\uFFFDy", Logger.logLine( "x\u009by" ) );
    }

    @Test
    void ordinaryTextIsUnchanged()
    {
        String plain = "Downloading 12 files for Alto (1.12.2)";
        assertEquals( plain, Logger.logLine( plain ) );
    }
}
