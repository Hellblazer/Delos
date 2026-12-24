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
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A unit waiting for a parent is woken when the parent reaches the dag, seen from member 0 of 4. The child has every
 * parent and every commit in the end, so it must be output.
 *
 * @author hal.hildebrand
 */
public class AdderWakeTest {

    private List<SigningMember> members;
    private Dag                 dag;
    private Adder               adder;
    private Unit                d0, d2, d3, a1, a2, a3;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 8, 9 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, 4)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (SigningMember) e)
                           .toList();
        var config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setBias(3)
                           .setPid((short) 0)
                           .setSigner(members.get(0))
                           .setEpochLength(11)
                           .setDigestAlgorithm(DigestAlgorithm.DEFAULT)
                           .build();
        dag = new DagImpl(config, 0);
        adder = new Adder(0, dag, 1024 * 1024, config, new HashSet<Digest>(), null,
                          new BlacklistStore.InMemoryBlacklistStore());

        // level 0 complete, and level 1 without member 1's unit
        d0 = unit(0, 0);
        var d1 = unit(1, 0);
        d2 = unit(2, 0);
        d3 = unit(3, 0);
        adder.produce(d0);
        deliver(d1);
        deliver(d2);
        deliver(d3);
        a1 = unit(1, 1, d1, d2, d3);
        a2 = unit(2, 1, d1, d2, d3);
        a3 = unit(3, 1, d1, d2, d3);
        deliver(a2);
        deliver(a3);
    }

    @Test
    public void aChildIsStillWokenWhenItsParentIsAdvancedAgain() {
        var u = unit(1, 2, a1, a2, a3); // a1 not yet delivered
        propose(u);                     // two levels ahead: waits for the round
        prevotes(u);
        var own1 = unit(0, 1, d0, d2, d3);
        adder.produce(own1);            // the round advances: u is linked, and waits for a1

        var b2 = unit(2, 2, own1, a2, a3);
        var b3 = unit(3, 2, own1, a2, a3);
        var c = unit(2, 3, u, b2, b3);
        propose(c);
        prevotes(c);
        deliver(b2);
        deliver(b3);

        var own2 = unit(0, 2, own1, a2, a3);
        adder.produce(own2);
        adder.produce(unit(0, 3, own2, b2, b3));

        assertBothOutput(u, c);
    }

    /** The others commit before this node has the unit, and it arrives before one of its parents */
    @Test
    public void aUnitCommittedBeforeItsParentIsHereIsStillOutput() {
        adder.produce(unit(0, 1, d0, d2, d3));
        var u = unit(1, 2, a1, a2, a3);
        commits(u);
        propose(u); // a1 not yet delivered

        deliver(a1);
        prevotes(u);

        assertTrue(dag.contains(u.hash()),
                   "u has its parents, its prevotes and its commits, and is not output: " + adder.getWaiting().values());
    }

    /** The others commit between the proposal and this node's prevote quorum, a parent still to come */
    @Test
    public void aUnitCommittedBeforeItsPrevoteQuorumIsStillOutput() {
        adder.produce(unit(0, 1, d0, d2, d3));
        var u = unit(1, 2, a1, a2, a3);
        propose(u); // a1 not yet delivered
        commits(u);

        deliver(a1);
        prevotes(u);

        assertTrue(dag.contains(u.hash()),
                   "u has its parents, its prevotes and its commits, and is not output: " + adder.getWaiting().values());
    }

    @Test
    public void aUnitWaitingForItsParentIsOutputWhenTheParentArrivesLate() {
        adder.produce(unit(0, 1, d0, d2, d3));
        var u = unit(1, 2, a1, a2, a3);
        propose(u);
        prevotes(u);
        commits(u);
        assertFalse(dag.contains(u.hash()), "setup: output without its parent");

        deliver(a1);

        assertTrue(dag.contains(u.hash()), "not output once its parent is here: " + adder.getWaiting().values());
    }

    @Test
    public void aWithheldParentStopsOnlyWhatNeedsIt() {
        var own1 = unit(0, 1, d0, d2, d3);
        adder.produce(own1);
        var u = unit(1, 2, a1, a2, a3); // a1 is never sent
        propose(u);
        prevotes(u);
        commits(u);

        var b2 = unit(2, 2, own1, a2, a3);
        var b3 = unit(3, 2, own1, a2, a3);
        deliver(b2);
        deliver(b3);
        var own2 = unit(0, 2, own1, a2, a3);
        adder.produce(own2);
        deliver(unit(2, 3, own2, b2, b3));
        deliver(unit(3, 3, own2, b2, b3)); // two levels on, the others are output without it

        assertTrue(adder.getWaiting().containsKey(u.hash()), "the waiting unit is gone");
        assertFalse(dag.contains(u.hash()), "output without its parent");
    }

    @Test
    public void everythingWaitingOnAWithheldParentIsOutputWhenItArrives() {
        var own1 = unit(0, 1, d0, d2, d3);
        adder.produce(own1);
        var u = unit(1, 2, a1, a2, a3);
        propose(u);
        prevotes(u);
        commits(u);
        var b2 = unit(2, 2, own1, a2, a3);
        var b3 = unit(3, 2, own1, a2, a3);
        deliver(b2);
        deliver(b3);
        adder.produce(unit(0, 2, own1, a2, a3));
        var c = unit(2, 3, u, b2, b3);
        propose(c);
        prevotes(c);
        commits(c);
        assertFalse(dag.contains(c.hash()), "setup: output without its parent");

        deliver(a1);

        assertTrue(dag.contains(u.hash()) && dag.contains(c.hash()),
                   "not all output: " + adder.getWaiting().values());
    }

    /** Deliver the missing a1 and the commits of both */
    private void assertBothOutput(Unit parent, Unit child) {
        deliver(a1);
        commits(parent);
        commits(child);

        assertTrue(dag.contains(parent.hash()), "the parent is not output");
        assertTrue(dag.contains(child.hash()),
                   "the child has every parent and every commit, and is not output: " + adder.getWaiting().values());
    }

    private void commits(Unit u) {
        for (short m = 1; m < 4; m++) {
            adder.commit(u.hash(), m);
        }
    }

    private void deliver(Unit u) {
        propose(u);
        prevotes(u);
        commits(u);
        assertTrue(dag.contains(u.hash()), "setup: not output " + u);
    }

    private void prevotes(Unit u) {
        for (short m = 1; m < 4; m++) {
            adder.prevote(u.hash(), m);
        }
    }

    private void propose(Unit u) {
        adder.propose(u.hash(), u.toPreUnit_s());
    }

    private Unit unit(int creator, int level, Unit... parents) {
        var p = new Unit[4];
        for (var u : parents) {
            p[u.creator()] = u;
        }
        return PreUnit.newFreeUnit((short) creator, 0, p, level, ByteString.copyFromUtf8(creator + ":" + level),
                                   DigestAlgorithm.DEFAULT, members.get(creator));
    }
}
