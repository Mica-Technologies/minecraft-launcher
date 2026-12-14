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

package com.micatechnologies.minecraft.launcher.game.modpack;

import com.micatechnologies.minecraft.launcher.security.SupplementalScanner;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A pack's own acknowledgement silences a finding only for a trusted pack, or once the user has
 * approved that exact finding.
 */
class ScanAckDecisionTest
{
    private static final String FILE_HASH = "AA".repeat( 32 );

    private static SupplementalScanner.Finding finding()
    {
        return new SupplementalScanner.Finding( SupplementalScanner.Severity.HIGH,
                                                SupplementalScanner.Kind.EMBEDDED_EXECUTABLE,
                                                Path.of( "mods", "m.jar" ), FILE_HASH, null,
                                                "tools/x.exe", "embedded executable" );
    }

    private static ScanAcknowledgement ack()
    {
        ScanAcknowledgement a = new ScanAcknowledgement();
        a.kind = "EMBEDDED_EXECUTABLE";
        a.fileSha256 = FILE_HASH;
        a.reason = "bundled helper";
        return a;
    }

    @Test
    void untrustedPackWithoutApprovalIsPending()
    {
        ScanAckDecision d = ScanAckDecision.decide( List.of( finding() ), List.of( ack() ), false, k -> false );
        assertEquals( 1, d.pending().size() );
        assertTrue( d.silenced().isEmpty() );
        assertTrue( d.remaining().isEmpty() );
    }

    @Test
    void approvedFindingIsSilenced()
    {
        String key = ScanAckDecision.approvalKey( finding() );
        ScanAckDecision d = ScanAckDecision.decide( List.of( finding() ), List.of( ack() ), false,
                                                    Set.of( key )::contains );
        assertEquals( 1, d.silenced().size() );
        assertTrue( d.pending().isEmpty() );
    }

    @Test
    void trustedPackKeepsAcknowledgementsWorking()
    {
        ScanAckDecision d = ScanAckDecision.decide( List.of( finding() ), List.of( ack() ), true, k -> false );
        assertEquals( 1, d.silenced().size() );
    }

    @Test
    void findingWithoutAcknowledgementRemains()
    {
        ScanAckDecision d = ScanAckDecision.decide( List.of( finding() ), List.of(), true, k -> true );
        assertEquals( 1, d.remaining().size() );
    }

    @Test
    void approvalKeyUsesTheFindingInTheSharedFormat()
    {
        assertEquals( "EMBEDDED_EXECUTABLE|" + FILE_HASH.toLowerCase() + "||tools/x.exe",
                      ScanAckDecision.approvalKey( finding() ) );
    }

    @Test
    void packTextIsCleanedForTheDialog()
    {
        assertEquals( "a b", GameModPack.cleanPackText( "a\nb‮", 50 ) );
        assertEquals( "abc…", GameModPack.cleanPackText( "abcdef", 3 ) );
    }
}
