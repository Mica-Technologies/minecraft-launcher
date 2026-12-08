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

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The quick start's RAM recommendation: half of system memory elsewhere, the Deck's own default
 * on a Steam Deck (its memory is shared with the GPU).
 */
class QuickStartWizardRamTest
{
    @Test
    void halfOfSystemMemoryCappedAndFloored()
    {
        assertEquals( 8, MCLauncherQuickStartWizard.computeRecommendedRamGb( 16, false ) );
        assertEquals( 16, MCLauncherQuickStartWizard.computeRecommendedRamGb( 64, false ) );
        assertEquals( 2, MCLauncherQuickStartWizard.computeRecommendedRamGb( 2, false ) );
    }

    @Test
    void aSteamDeckIsRecommendedItsOwnDefault()
    {
        assertEquals( 4, MCLauncherQuickStartWizard.computeRecommendedRamGb( 16, true ) );
    }
}
