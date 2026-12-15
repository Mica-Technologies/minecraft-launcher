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

package com.micatechnologies.minecraft.launcher.game.modpack.import_;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Manifest entries in imported archives are read only up to a cap. */
class BoundedReadTest
{
    @Test
    void anEntryPastTheCapIsRefused()
    {
        assertThrows( IOException.class,
                      () -> BoundedZipExtraction.readCapped( new ByteArrayInputStream( new byte[ 11 ] ), 10 ) );
    }

    @Test
    void anEntryAtTheCapIsRead() throws IOException
    {
        assertArrayEquals( new byte[ 10 ],
                           BoundedZipExtraction.readCapped( new ByteArrayInputStream( new byte[ 10 ] ), 10 ) );
    }
}
