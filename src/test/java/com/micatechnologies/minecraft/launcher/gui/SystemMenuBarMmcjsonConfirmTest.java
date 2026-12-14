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

package com.micatechnologies.minecraft.launcher.gui;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A modpack file opened from outside the launcher is added only after the user agrees. */
class SystemMenuBarMmcjsonConfirmTest
{
    @Test
    void theUserIsAskedWithTheFileNameAndCanDecline()
    {
        List< String > asked = new ArrayList<>();
        assertFalse( SystemMenuBarManager.confirmOpenedMmcjson( new File( "dir", "pack.mmcjson" ), name -> {
            asked.add( name );
            return false;
        } ) );
        assertEquals( List.of( "pack.mmcjson" ), asked );
        assertTrue( SystemMenuBarManager.confirmOpenedMmcjson( new File( "pack.mmcjson" ), name -> true ) );
    }
}
