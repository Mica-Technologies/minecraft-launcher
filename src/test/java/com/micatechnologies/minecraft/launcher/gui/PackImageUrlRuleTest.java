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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pack logos shown straight from a manifest URL follow the image cache's rule: https only,
 * plus the launcher's bundled defaults.
 */
class PackImageUrlRuleTest
{
    @Test
    void httpsIsAllowed()
    {
        assertTrue( ModpackImageResolver.isAllowedPackImageUrl( "https://example.com/logo.png" ) );
        assertTrue( ModpackImageResolver.isAllowedPackImageUrl( "HTTPS://example.com/logo.png" ) );
    }

    @Test
    void otherSchemesAreNot()
    {
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "http://example.com/logo.png" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "file://host/share/logo.png" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "file:///C:/Users/x/logo.png" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "jar:file:/x.jar!/logo.png" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "//host/logo.png" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( "" ) );
        assertFalse( ModpackImageResolver.isAllowedPackImageUrl( null ) );
    }
}
