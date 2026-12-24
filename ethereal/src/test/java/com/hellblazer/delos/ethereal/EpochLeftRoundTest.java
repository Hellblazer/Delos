/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The round of an Adder, which its member's own units advance, follows f+1 members once that member makes no more units
 * of the epoch
 *
 * @author hal.hildebrand
 */
public class EpochLeftRoundTest {

    private static List<SigningMember> members;

    private final Config config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0))
                                        .build();
    private final Adder  adder  = new Adder(0, new Dag.DagImpl(config, 0), 1024 * 1024, config, new HashSet<>(),
                                            members.toArray(Verifier[]::new),
                                            new BlacklistStore.InMemoryBlacklistStore());

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static Unit unit(int creator, Unit[] parents, int level) {
        return PreUnit.newFreeUnit((short) creator, 0, parents.clone(), level, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                                   members.get(creator));
    }

    /** The units, with the prevotes and commits of members 1 to 3 for each */
    private static Missing withVotes(List<Unit> units) {
        var missing = Missing.newBuilder().setEpoch(0);
        for (var u : units) {
            missing.addUnits(u.toPreUnit_s());
            for (short m = 1; m < 4; m++) {
                missing.addPrevotes(Adder.prevote(u.id(), u.hash(), m, members.get(m), DigestAlgorithm.DEFAULT)
                                         .signed());
                missing.addCommits(Adder.commit(u.id(), u.hash(), m, members.get(m), DigestAlgorithm.DEFAULT).signed());
            }
        }
        return missing.build();
    }

    /** Levels 0 to 3 of members 1 to 3 */
    private static List<Unit> fourLevels(Unit[] top) {
        var units = new ArrayList<Unit>();
        for (var level = 0; level < 4; level++) {
            var made = new Unit[4];
            for (var creator = 1; creator < 4; creator++) {
                made[creator] = unit(creator, top, level);
            }
            System.arraycopy(made, 1, top, 1, 3);
            units.addAll(Arrays.asList(made).subList(1, 4));
        }
        return units;
    }

    /** Gossip offers what was not taken again, until nothing more comes of it */
    private void deliver(List<Unit> units) {
        var update = withVotes(units);
        int[] before;
        do {
            before = heights();
            adder.updateFrom(update);
        } while (!Arrays.equals(before, heights()));
    }

    private int[] heights() {
        return adder.getDag().maxView().heights();
    }

    @Test
    public void waitsForItsOwnUnitsWhileItMakesThem() {
        deliver(fourLevels(new Unit[4]));

        assertArrayEquals(new int[] { -1, 1, 1, 1 }, heights());
    }

    @Test
    public void followsTheOthersOnceItMakesNoMore() {
        var units = fourLevels(new Unit[4]);
        deliver(units);

        adder.noMoreOwnUnits();

        assertArrayEquals(new int[] { -1, 3, 3, 3 }, heights());
    }

    /**
     * When a member's own share is the one which ends an epoch, its unit is produced after the dealing of the next, so
     * after the epoch has been left: the round, which has followed the others, does not go back to that unit's height
     */
    @Test
    public void anOwnUnitProducedAfterLeavingDoesNotTakeTheRoundBack() {
        adder.noMoreOwnUnits();
        deliver(fourLevels(new Unit[4]));
        assertEquals(3, adder.round());

        adder.produce(unit(0, new Unit[4], 0));

        assertEquals(3, adder.round());
    }

    @Test
    public void followsAsUnitsArrive() {
        adder.noMoreOwnUnits();

        deliver(fourLevels(new Unit[4]));

        assertArrayEquals(new int[] { -1, 3, 3, 3 }, heights());
    }

    @Test
    public void oneMemberAloneMovesItNoFurtherThanOnePastTheOthers() {
        var top = new Unit[4];
        var units = fourLevels(top);
        for (var level = 4; level < 8; level++) {
            top[1] = unit(1, top, level);
            units.add(top[1]);
        }
        adder.noMoreOwnUnits();

        deliver(units);

        assertArrayEquals(new int[] { -1, 4, 3, 3 }, heights());
        assertEquals(3, adder.round()); // its units above that lack parents on any quorum, so the heights alone do not say
    }
}
