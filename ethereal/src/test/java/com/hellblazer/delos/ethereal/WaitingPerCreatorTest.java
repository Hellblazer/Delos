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
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One member's share of the room for waiting units. A unit whose parents have not arrived waits until they do or until
 * its epoch closes, so what one member can make this node hold must leave room for every other member's units.
 *
 * @author hal.hildebrand
 */
@Timeout(300)
public class WaitingPerCreatorTest {
    private static final int ROOM = 100_000;
    /** Twice the default epoch length: the heights taken whatever else is held */
    private static final int BAND = 22;

    @Test
    public void twoMembersOfSevenCannotFillTheRoomAnHonestUnitWaitsIn() throws Exception {
        var node = new Node(7);
        var parents = node.roots();
        Arrays.fill(parents, 0, 3, null); // cites the four members which flood nothing
        var honest = node.unit(3, parents, 1);
        for (var byzantine : new int[] { 1, 2 }) {
            node.neverParented(byzantine, 1, ROOM / 2).forEach(node::offer);
        }

        node.offer(honest);
        assertTrue(node.adder.getWaiting().containsKey(honest.hash()), "the honest unit has no room to wait in");

        node.confirm(honest);
        for (var member = 3; member < 7; member++) {
            node.offer(parents[member]);
            node.confirm(parents[member]);
        }
        assertTrue(node.dag.contains(honest.hash()), "the honest unit was not output when its parents arrived");
    }

    @Test
    public void oneCreatorIsHeldToItsShare() throws Exception {
        var node = new Node(4);
        var share = ROOM / 4;
        var sent = node.neverParented(1, 0, share + 100);

        sent.forEach(node::offer);

        assertEquals(share, node.held(1));
        assertTrue(node.failed.isEmpty(), "a unit refused for want of room is refused for good");
        assertEquals(1, node.adder.waitingLimitReached());

        var other = node.neverParented(2, 1, 1).getFirst();
        node.offer(other);
        assertTrue(node.adder.getWaiting().containsKey(other.hash()));
    }

    @Test
    public void theLowestHeightsAreTakenWhateverElseTheirCreatorSends() throws Exception {
        var node = new Node(4);
        var chain = node.neverParented(1, 1, ROOM / 4 + 200);
        chain.subList(99, chain.size()).forEach(node::offer); // heights 100 and up, first
        var low = chain.subList(0, BAND - 1); // heights 1 to the top of the band

        low.forEach(node::offer);

        for (var unit : low) {
            assertTrue(node.adder.getWaiting().containsKey(unit.hash()), "refused at height " + unit.height());
        }
    }

    @Test
    public void honestLoadUpToTheShareIsNeverRefused() throws Exception {
        var node = new Node(4);
        var share = ROOM / 4;
        var chains = new ArrayList<List<Unit>>();
        for (var creator = 1; creator < 4; creator++) {
            var chain = node.neverParented(creator, 0, share);
            chain.subList(0, BAND).forEach(node::offer);
            chains.add(chain);
        }
        assertEquals(3 * BAND, node.adder.getWaiting().size());
        assertEquals(0, node.adder.waitingLimitReached(), "an ordinary epoch is nowhere near the limit");

        for (var chain : chains) {
            chain.subList(BAND, share).forEach(node::offer);
        }

        assertEquals(3 * share, node.adder.getWaiting().size());
    }

    @Test
    public void aRefusedUnitLeavesNothingBehind() throws Exception {
        var node = new Node(4);
        var dag = node.realDag(BAND);
        node.run(dag, 0, BAND - 1); // this node is now at height BAND - 1, so a unit at BAND can be voted on
        node.neverParented(1, 100, ROOM / 4 - BAND).forEach(node::offer);
        var parents = dag[BAND - 1].clone();
        parents[3] = dag[BAND][3]; // not sent: a unit built on it is missing a parent
        var refused = node.unit(1, parents, BAND);
        var control = node.unit(2, parents, BAND);

        node.offer(refused);
        node.confirm(refused);
        node.offer(control);
        node.confirm(control);

        assertFalse(node.adder.getWaiting().containsKey(refused.hash()));
        assertTrue(node.awaitingParents().contains(control.hash()), "setup: a held unit records what it is missing");
        assertFalse(node.awaitingParents().contains(refused.hash()), "a refused unit is still recorded as waiting");
    }

    @Test
    public void aUnitWhichFailsLeavesNoMissingRecord() throws Exception {
        var node = new Node(4);
        var parent = node.unit(2, new Unit[4], 0);
        var parents = node.roots();
        parents[2] = parent;
        var child = node.unit(1, parents, 1);
        node.offer(child);
        node.confirm(child);
        assertTrue(node.awaitingParents().contains(child.hash()), "setup: the child is not waiting for parents");

        // the parent, with a control hash its parents do not have: it fails when it is output, and the child with it
        var serialized = parent.toPreUnit_s();
        var broken = serialized.toBuilder()
                               .setCrown(serialized.getCrown()
                                                   .toBuilder()
                                                   .setControlHash(DigestAlgorithm.DEFAULT.digest("not this").toDigeste()))
                               .build();
        node.adder.propose(parent.hash(), broken);
        node.confirm(parent);

        assertTrue(node.failed.contains(child.hash()), "setup: the child did not fail with its parent");
        assertTrue(node.adder.getMissing().isEmpty(), "a failed unit is still recorded as missing parents");
    }

    @Test
    public void aRefusedUnitIsTakenWhenThereIsRoomAgain() throws Exception {
        var node = new Node(4);
        var share = ROOM / 4;
        var dag = node.realDag(BAND + 1);
        node.run(dag, 0, BAND - 1);
        var junk = node.neverParented(1, 100, share - BAND);
        junk.subList(0, junk.size() - 1).forEach(node::offer);
        var last = dag[BAND][1];
        var next = dag[BAND + 1][1];

        node.offer(last); // the last place
        node.offer(next);
        assertTrue(node.adder.getWaiting().containsKey(last.hash()));
        assertFalse(node.adder.getWaiting().containsKey(next.hash()));
        assertFalse(node.failed.contains(next.hash()), "a unit refused for want of room is refused for good");

        node.confirm(last); // output, so its place is free
        assertTrue(node.dag.contains(last.hash()), "setup: the unit was not output");
        node.run(dag, BAND, BAND);
        node.offer(next);
        assertTrue(node.adder.getWaiting().containsKey(next.hash()), "the unit offered again was not taken");
        node.confirm(next);
        assertTrue(node.dag.contains(next.hash()));

        node.offer(junk.getLast()); // the limit is reached a second time
        assertEquals(1, node.adder.waitingLimitReached(), "reported more than once for one creator in one epoch");
    }

    @Test
    public void aForkPutsOneUnitAtAHeightAndNoMore() throws Exception {
        var node = new Node(4, null); // no blacklist: the record of who made what is all there is
        var chain = node.neverParented(1, 0, BAND);
        chain.forEach(node::offer);
        assertEquals(BAND, node.held(1));

        for (var genuine : chain) {
            for (var fork = 0; fork < 10; fork++) {
                var other = node.twin(genuine, fork);
                var hash = JohnHancock.from(other.getSignature()).toDigest(DigestAlgorithm.DEFAULT);
                assertThrows(IllegalStateException.class, () -> node.adder.propose(hash, other));
                assertFalse(node.adder.getWaiting().containsKey(hash));
            }
        }

        assertEquals(BAND, node.held(1), "forks added to what is held");
        for (var genuine : chain) {
            assertTrue(node.adder.getWaiting().containsKey(genuine.hash()), "a fork displaced the first unit");
        }
    }

    /** Member 0 of a committee: its adder, and the units the others send it */
    private static final class Node {
        private final Set<Digest>         failed = new HashSet<>();
        private final List<SigningMember> members;
        private final int                 size;
        private final DagImpl             dag;
        private final Adder               adder;

        private Node(int size) throws NoSuchAlgorithmException {
            this(size, new BlacklistStore.InMemoryBlacklistStore());
        }

        private Node(int size, BlacklistStore blacklist) throws NoSuchAlgorithmException {
            this.size = size;
            members = TestMembers.of(size);
            var config = Config.newBuilder().setnProc((short) size).setPid((short) 0).setSigner(members.get(0)).build();
            dag = new DagImpl(config, 0);
            adder = new Adder(0, dag, 1024 * 1024, config, failed, null, blacklist);
        }

        /** The hashes of the units recorded as missing a parent */
        private Set<Digest> awaitingParents() {
            var awaiting = new HashSet<Digest>();
            adder.getMissing().values().forEach(units -> units.forEach(w -> awaiting.add(w.hash())));
            return awaiting;
        }

        /** The other members' prevotes, then their commits */
        private void confirm(Unit u) {
            for (short member = 1; member < size; member++) {
                adder.prevote(u.hash(), member);
            }
            for (short member = 1; member < size; member++) {
                adder.commit(u.hash(), member);
            }
        }

        private long held(int creator) {
            return adder.getWaiting().values().stream().filter(w -> w.creator() == creator).count();
        }

        /**
         * Units of the creator at successive heights from {@code from}. The first of the chain is never sent, so none of
         * them can be output unless a caller offers it.
         */
        private List<Unit> neverParented(int creator, int from, int count) {
            var parents = roots();
            var chain = new ArrayList<Unit>(count);
            var unit = parents[creator];
            for (var height = 0; height < from + count; height++) {
                if (height > 0) {
                    parents[creator] = unit;
                    unit = unit(creator, parents, height);
                }
                if (height >= from) {
                    chain.add(unit);
                }
            }
            return chain;
        }

        private void offer(Unit u) {
            adder.propose(u.hash(), u.toPreUnit_s());
        }

        /** Every member's unit at levels 0 to top, each having all the units of the level below as its parents */
        private Unit[][] realDag(int top) {
            var levels = new Unit[top + 1][];
            var below = new Unit[size];
            for (var level = 0; level <= top; level++) {
                levels[level] = new Unit[size];
                for (var creator = 0; creator < size; creator++) {
                    levels[level][creator] = unit(creator, below, level);
                }
                below = levels[level];
            }
            return levels;
        }

        /** A level 0 unit of every member, none of them sent */
        private Unit[] roots() {
            var roots = new Unit[size];
            for (var creator = 0; creator < size; creator++) {
                roots[creator] = unit(creator, new Unit[size], 0);
            }
            return roots;
        }

        /** Output the levels given: the others' units arrive, then this node makes its own */
        private void run(Unit[][] levels, int from, int to) {
            for (var level = from; level <= to; level++) {
                for (var creator = 1; creator < size; creator++) {
                    var u = levels[level][creator];
                    if (!dag.contains(u.hash())) {
                        offer(u);
                        confirm(u);
                        assertTrue(dag.contains(u.hash()), "setup: not output " + u.shortString());
                    }
                }
                adder.produce(levels[level][0]);
            }
        }

        /** A second unit with the creator, epoch and height of the one given, under another signature */
        private PreUnit_s twin(Unit u, int fork) {
            var signature = members.get(u.creator()).sign(ByteString.copyFromUtf8(u.shortString() + " fork " + fork));
            return u.toPreUnit_s().toBuilder().setSignature(signature.toSig()).build();
        }

        private Unit unit(int creator, Unit[] parents, int level) {
            return PreUnit.newFreeUnit((short) creator, 0, parents.clone(), level, ByteString.EMPTY,
                                       DigestAlgorithm.DEFAULT, members.get(creator));
        }
    }
}
