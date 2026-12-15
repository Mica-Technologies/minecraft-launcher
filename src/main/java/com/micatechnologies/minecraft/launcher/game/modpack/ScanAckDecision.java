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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Decides which supplemental scan findings a pack's acknowledgements may silence. An
 * acknowledgement is the pack author's statement that a finding is expected; it silences the
 * finding only for a pack from a trusted host, or once the user has approved that exact finding
 * for that pack. Everything else is either still pending the user's answer or stays a finding.
 *
 * @param silenced  findings silenced, each with the acknowledgement that matched it
 * @param pending   findings an acknowledgement matched but the user has not approved yet
 * @param remaining findings no acknowledgement matched
 *
 * @since 2026.12
 */
public record ScanAckDecision( List< Matched > silenced, List< Matched > pending,
                               List< SupplementalScanner.Finding > remaining )
{
    /**
     * A finding and the acknowledgement that matched it.
     *
     * @param finding the finding
     * @param ack     the pack's acknowledgement for it
     */
    public record Matched( SupplementalScanner.Finding finding, ScanAcknowledgement ack ) { }

    /**
     * Sorts findings into silenced, pending and remaining.
     *
     * @param findings    the supplemental findings
     * @param acks        the pack's acknowledgements
     * @param trustedPack whether the pack's manifest comes from a trusted host
     * @param approved    whether the user already approved a finding, given its
     *                    {@link #approvalKey approval key}
     *
     * @return the decision
     */
    public static ScanAckDecision decide( List< SupplementalScanner.Finding > findings,
                                          List< ScanAcknowledgement > acks, boolean trustedPack,
                                          Predicate< String > approved )
    {
        List< Matched > silenced = new ArrayList<>();
        List< Matched > pending = new ArrayList<>();
        List< SupplementalScanner.Finding > remaining = new ArrayList<>();
        for ( SupplementalScanner.Finding f : findings ) {
            ScanAcknowledgement matched = null;
            if ( acks != null ) {
                for ( ScanAcknowledgement a : acks ) {
                    if ( a != null && a.matches( f ) ) {
                        matched = a;
                        break;
                    }
                }
            }
            if ( matched == null ) {
                remaining.add( f );
            }
            else if ( trustedPack || approved.test( approvalKey( f ) ) ) {
                silenced.add( new Matched( f, matched ) );
            }
            else {
                pending.add( new Matched( f, matched ) );
            }
        }
        return new ScanAckDecision( List.copyOf( silenced ), List.copyOf( pending ), List.copyOf( remaining ) );
    }

    /**
     * The string a user's approval of {@code finding} is stored under:
     * {@code KIND|fileSha256|innerSha256|locator}, from the finding itself, hashes in lower case
     * and empty when absent. The same format the Rust launcher stores.
     *
     * @param finding the finding
     *
     * @return its approval key
     */
    public static String approvalKey( SupplementalScanner.Finding finding )
    {
        return ( finding.kind() == null ? "" : finding.kind().name() ) + "|"
                + lower( finding.fileSha256() ) + "|"
                + lower( finding.innerSha256() ) + "|"
                + ( finding.locator() == null ? "" : finding.locator().trim() );
    }

    private static String lower( String s )
    {
        return s == null ? "" : s.trim().toLowerCase( Locale.ROOT );
    }
}
