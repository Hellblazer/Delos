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
 * A receiver can hold only the next three heights of each creator. The window slides on contiguous DAG output.
 *
 * @author hal.hildebrand
 */
@Timeout(300)
public class WaitingPerCreatorTest {
    private static final int WINDOW = 3;

    @Test
    public void twoMembersOfSevenCannotFillTheRoomAnHonestUnitWaitsIn() throws Exception {
        var node = new Node(7);
        var parents = node.roots();
        Arrays.fill(parents, 1, 3, null); // cites a quorum: the five members which flood nothing
        var honest = node.unit(3, parents, 1);
        for (var byzantine : new int[] { 1, 2 }) {
            node.neverParented(byzantine, 1, 100).forEach(node::offer);
            assertEquals(2, node.held(byzantine), "one slot must remain for height zero");
        }

        node.offer(honest);
        assertTrue(node.adder.getWaiting().containsKey(honest.hash()), "the honest unit has no room to wait in");

        node.confirm(honest);
        for (var member = 3; member < 7; member++) {
            node.offer(parents[member]);
            node.confirm(parents[member]);
        }
        node.adder.produce(parents[0]);
        assertTrue(node.dag.contains(honest.hash()), "the honest unit was not output when its parents arrived");
    }

    @Test
    public void futureHeightsLeaveRoomForTheMissingPredecessor() throws Exception {
        var node = new Node(4);
        var chain = node.neverParented(1, 0, 100);
        chain.reversed().forEach(node::offer);

        assertEquals(WINDOW, node.held(1));
        for (int height = 0; height < WINDOW; height++) {
            assertTrue(node.adder.getWaiting().containsKey(chain.get(height).hash()));
        }
        assertTrue(node.failed.isEmpty());
        assertEquals(1, node.adder.waitingLimitReached());
        assertTrue(node.awaitingParents().isEmpty());
    }

    @Test
    public void eachCreatorAdvancesOnlyOnItsOwnOutput() throws Exception {
        var node = new Node(4);
        var dag = node.realDag(WINDOW);
        for (int creator = 1; creator < 4; creator++) {
            for (int height = 0; height <= WINDOW; height++) {
                node.offer(dag[height][creator]);
            }
            assertEquals(WINDOW, node.held(creator));
        }
        node.confirm(dag[0][1]);
        assertTrue(node.dag.contains(dag[0][1].hash()));

        for (int creator = 1; creator < 4; creator++) {
            var next = dag[WINDOW][creator];
            node.offer(next);
            assertEquals(creator == 1, node.adder.getWaiting().containsKey(next.hash()));
            assertEquals(WINDOW, node.held(creator));
        }
    }

    @Test
    public void votesAndMissingParentsDoNotSlideTheWindow() throws Exception {
        var node = new Node(4);
        var dag = node.realDag(WINDOW);
        var child = dag[1][1];
        var future = dag[WINDOW][1];
        node.offer(child);
        node.confirm(child);
        assertTrue(node.awaitingParents().contains(child.hash()));

        node.offer(future);
        node.confirm(future);
        node.offer(future);
        assertFalse(node.adder.getWaiting().containsKey(future.hash()));
        assertFalse(node.adder.getWaitingForRound().containsKey(future.hash()));
        assertFalse(node.awaitingParents().contains(future.hash()));
        assertFalse(node.failed.contains(future.hash()));
    }

    /** The window follows the first height missing, whatever the highest is */
    @Test
    public void aHeightOutputOutOfSequenceDoesNotSlideTheWindow() throws Exception {
        var node = new Node(4);
        var chain = node.neverParented(1, 0, 4);
        var roots = node.roots();
        roots[1] = null;
        for (var member = 2; member < 4; member++) {
            node.offer(roots[member]);
            node.confirm(roots[member]);
        }
        node.adder.produce(roots[0]);
        var above = new Unit[4];
        above[0] = node.unit(0, roots, 1);
        node.adder.produce(above[0]);
        for (var member = 2; member < 4; member++) {
            above[member] = node.unit(member, roots, 1);
            node.offer(above[member]);
            node.confirm(above[member]);
        }

        // at height 2 by its id, on the quorum at height 1 which the others make, with nothing of member 1 below it
        var skipping = node.unit(1, above, 2);
        node.adder.propose(skipping.hash(),
                           skipping.toPreUnit_s().toBuilder().setId(PreUnit.id(2, (short) 1, 0)).build());
        node.confirm(skipping);
        assertEquals(2, node.dag.maxView().heights()[1], "setup: the unit was not output");

        node.offer(chain.get(3));
        assertFalse(node.adder.getWaiting().containsKey(chain.get(3).hash()));
        node.offer(chain.getFirst());
        assertTrue(node.adder.getWaiting().containsKey(chain.getFirst().hash()));
    }

    @Test
    public void aUnitHeldForTheRoundUsesCommitsWhenItAdvances() throws Exception {
        var node = new Node(4);
        var dag = node.realDag(2);
        node.run(dag, 0, 0);
        for (var creator = 1; creator < 4; creator++) {
            node.offer(dag[1][creator]);
            node.confirm(dag[1][creator]);
        }
        var unit = dag[2][1];
        node.offer(unit);
        assertTrue(node.adder.getWaitingForRound().containsKey(unit.hash()), "setup: not waiting on round");
        for (short member = 1; member < 4; member++) {
            node.adder.commit(unit.hash(), member);
        }

        node.adder.produce(dag[1][0]);

        assertTrue(node.dag.contains(unit.hash()), "commits before the round advanced were not acted on");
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
    public void aDeferredUnitUsesCommitsReceivedBeforeItsParents() throws Exception {
        var node = new Node(4);
        var dag = node.realDag(WINDOW);
        var future = dag[WINDOW][1];
        node.offer(future);
        assertFalse(node.adder.getWaiting().containsKey(future.hash()));
        for (short member = 1; member < 4; member++) {
            node.adder.commit(future.hash(), member);
        }
        node.run(dag, 0, WINDOW - 1);
        node.offer(future);
        assertTrue(node.dag.contains(future.hash()), "no vote is sent twice");
        assertFalse(node.adder.getWaiting().containsKey(future.hash()));
    }

    @Test
    public void aForkPutsOneUnitAtAHeightAndNoMore() throws Exception {
        var node = new Node(4, null); // no blacklist: the record of who made what is all there is
        var chain = node.neverParented(1, 0, WINDOW);
        chain.forEach(node::offer);
        assertEquals(WINDOW, node.held(1));

        for (var genuine : chain) {
            for (var fork = 0; fork < 10; fork++) {
                var other = node.twin(genuine, fork);
                var hash = PreUnit.hashOf(other, DigestAlgorithm.DEFAULT);
                assertThrows(IllegalStateException.class, () -> node.adder.propose(hash, other));
                assertFalse(node.adder.getWaiting().containsKey(hash));
            }
        }

        assertEquals(WINDOW, node.held(1), "forks added to what is held");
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
         * The creator's units at successive heights from {@code from}, each on every member's unit of the level below.
         * The other members' units are never sent, so none above the first level can be output.
         */
        private List<Unit> neverParented(int creator, int from, int count) {
            var levels = realDag(from + count - 1);
            var chain = new ArrayList<Unit>(count);
            for (var height = from; height < from + count; height++) {
                chain.add(levels[height][creator]);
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
            var data = ByteString.copyFromUtf8("fork " + fork);
            var signed = u.toPreUnit_s();
            var signature = PreUnit.sign(members.get(u.creator()), u.id(), u.view(), data, signed.getSalt().toByteArray());
            return signed.toBuilder().setData(data).setSignature(signature.toSig()).build();
        }

        private Unit unit(int creator, Unit[] parents, int level) {
            return PreUnit.newFreeUnit((short) creator, 0, parents.clone(), level, ByteString.EMPTY,
                                       DigestAlgorithm.DEFAULT, members.get(creator));
        }
    }
}
