/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Gone;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * When a member counts as gone, by what the committee has ordered
 *
 * @author hal.hildebrand
 */
public class GoneMembersTest {
    private static final Digest A    = id("a");
    private static final Digest B    = id("b");
    private static final Digest DEAD = id("dead");

    private static Digest id(String name) {
        return DigestAlgorithm.DEFAULT.digest(name);
    }

    private static Gone list(long number, Digest... gone) {
        return Gone.newBuilder().setNumber(number).addAllGone(Stream.of(gone).map(Digest::toDigeste).toList()).build();
    }

    @Test
    public void moreHaveToSaySoThanCanBeFaulty() {
        var members = new GoneMembers(1);
        members.said(A, list(1, DEAD, DEAD));
        members.said(A, list(2, DEAD));
        assertFalse(members.hasNews());
        members.newEpoch();
        assertEquals(Set.of(), members.gone());
        members.said(B, list(1, DEAD, A));
        members.newEpoch();
        assertEquals(Set.of(DEAD), members.gone());
    }

    /** By then the values that the members have shown in this epoch may be known */
    @Test
    public void nothingChangesWithinAnEpoch() {
        var members = new GoneMembers(1);
        List.of(A, B).forEach(m -> members.said(m, list(1, DEAD)));
        assertEquals(Set.of(), members.gone());
        assertTrue(members.hasNews());
        members.newEpoch();
        assertFalse(members.hasNews());
        members.said(B, list(2));
        assertEquals(Set.of(DEAD), members.gone());
        assertTrue(members.hasNews());
        members.newEpoch();
        assertEquals(Set.of(), members.gone());
    }

    @Test
    public void theNewestListOfAMemberCountsInWhateverOrderTheyCome() {
        var members = new GoneMembers(0);
        members.said(A, list(2, DEAD));
        members.said(A, list(1, B));
        members.newEpoch();
        assertEquals(Set.of(DEAD), members.gone());
        assertEquals(2, members.lastOf(A).number());
        assertNull(members.lastOf(B));
    }
}
