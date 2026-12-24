/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What one member's votes can make this node hold. A vote may name any digest, so the digests a member can be first to
 * name, without their units being here, are limited to its share of the room.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
public class VoteBoundsTest {
    private static final int ROOM  = 100_000;
    private static final int SHARE = ROOM / 4;

    private final Set<Digest>         failed = new HashSet<>();
    private       List<SigningMember> members;
    private       DagImpl             dag;
    private       Adder               adder;

    @BeforeEach
    public void before() throws Exception {
        members = TestMembers.four();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0)).build();
        dag = new DagImpl(config, 0);
        adder = new Adder(0, dag, 1024 * 1024, config, failed, members.toArray(Verifier[]::new),
                          new BlacklistStore.InMemoryBlacklistStore());
    }

    @Test
    public void oneMembersVotesDoNotStopAnotherUnitFromBeingOutput() {
        name(1, 0, ROOM);
        var unit = unit(2);

        adder.propose(unit.hash(), unit.toPreUnit_s());
        for (short member = 2; member < 4; member++) {
            adder.prevote(unit.hash(), member);
        }
        for (short member = 2; member < 4; member++) {
            adder.commit(unit.hash(), member);
        }

        assertTrue(dag.contains(unit.hash()), "the honest unit's votes were not counted");
    }

    @Test
    public void aMemberNamesOnlyItsShareOfDigestsNotHeld() {
        name(1, 0, SHARE + 100);

        assertEquals(SHARE, adder.getPrevotes().size());
        assertEquals(SHARE, adder.getCommits().size());

        name(2, SHARE + 100, 1);
        assertEquals(SHARE + 1, adder.getPrevotes().size(), "another member's first vote was not recorded");
        assertEquals(SHARE + 1, adder.getCommits().size());
    }

    @Test
    public void aVoteForARecordedDigestOrAHeldUnitAlwaysCounts() {
        var recorded = digest(-1);
        adder.prevote(recorded, (short) 2);
        adder.commit(recorded, (short) 2);
        name(1, 0, SHARE);
        var held = unit(3);
        adder.propose(held.hash(), held.toPreUnit_s());

        adder.prevote(recorded, (short) 1);
        adder.commit(recorded, (short) 1);
        adder.commit(held.hash(), (short) 1);

        assertEquals(Set.of((short) 1, (short) 2), adder.getPrevotes().get(recorded));
        assertEquals(Set.of((short) 1, (short) 2), adder.getCommits().get(recorded));
        assertTrue(adder.getCommits().get(held.hash()).contains((short) 1), "a vote for a unit here was refused");
    }

    @Test
    public void aPlaceIsFreeAgainWhenTheUnitArrives() {
        var unit = unit(2);
        adder.prevote(unit.hash(), (short) 1);
        name(1, 0, SHARE);
        assertEquals(SHARE, adder.getPrevotes().size(), "setup: the member is not at its share");

        adder.propose(unit.hash(), unit.toPreUnit_s());
        name(1, SHARE, 2);

        assertEquals(SHARE + 1, adder.getPrevotes().size(), "the unit's arrival did not free one place");
    }

    @Test
    public void votesForARejectedUnitDoNotStayAndTheirPlacesAreFree() {
        var parents = new Unit[4];
        var oversized = PreUnit.newFreeUnit((short) 2, 0, parents, 0, ByteString.copyFrom(new byte[1024 * 1024 + 1]),
                                            DigestAlgorithm.DEFAULT, members.get(2));
        adder.prevote(oversized.hash(), (short) 1);
        adder.commit(oversized.hash(), (short) 1);
        name(1, 0, SHARE - 1);

        adder.propose(oversized.hash(), oversized.toPreUnit_s());

        assertFalse(adder.getWaiting().containsKey(oversized.hash()), "setup: the unit was not rejected");
        assertFalse(adder.getPrevotes().containsKey(oversized.hash()), "the rejected unit's prevotes stay");
        assertFalse(adder.getCommits().containsKey(oversized.hash()), "the rejected unit's commits stay");
        name(1, SHARE, 1);
        assertEquals(SHARE, adder.getPrevotes().size(), "the place was not freed");
        assertEquals(SHARE, adder.getCommits().size());
    }

    @Test
    public void aRefusedVoteIsCountedWhenItIsOfferedAgain() {
        name(1, 0, SHARE);
        var unit = unit(2);
        var prevote = Adder.prevote(unit.id(), unit.hash(), (short) 1, members.get(1), DigestAlgorithm.DEFAULT);
        var commit = Adder.commit(unit.id(), unit.hash(), (short) 1, members.get(1), DigestAlgorithm.DEFAULT);
        var votes = Missing.newBuilder().setEpoch(0).addPrevotes(prevote.signed()).addCommits(commit.signed()).build();

        adder.updateFrom(votes);
        assertFalse(adder.getPrevotes().containsKey(unit.hash()));
        assertFalse(adder.getSignedPrevotes().containsKey(prevote.hash()),
                    "a vote which was not counted is reported as had, so it is never sent again");
        assertFalse(adder.getSignedCommits().containsKey(commit.hash()));

        adder.propose(unit.hash(), unit.toPreUnit_s());
        adder.updateFrom(votes);

        assertTrue(adder.getPrevotes().get(unit.hash()).contains((short) 1));
        assertTrue(adder.getCommits().get(unit.hash()).contains((short) 1));
    }

    @Test
    public void closingDropsEveryVote() {
        name(1, 0, 10);

        adder.close();

        assertTrue(adder.getPrevotes().isEmpty());
        assertTrue(adder.getCommits().isEmpty(), "commits are kept after the epoch closes");
    }

    private static Digest digest(int i) {
        return DigestAlgorithm.DEFAULT.digest("no unit " + i);
    }

    /** The member prevotes and commits digests from, from + 1 and so on, none of which has a unit */
    private void name(int member, int from, int count) {
        for (var i = from; i < from + count; i++) {
            var digest = digest(i);
            adder.prevote(digest, (short) member);
            adder.commit(digest, (short) member);
        }
    }

    private Unit unit(int creator) {
        return PreUnit.newFreeUnit((short) creator, 0, new Unit[4], 0, ByteString.copyFromUtf8("data"),
                                   DigestAlgorithm.DEFAULT, members.get(creator));
    }
}
