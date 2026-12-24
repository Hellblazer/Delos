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
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.epochProofImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.sharesDB;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The fault bound f and the quorum n - f of a committee come from {@link Config}, and the creator of units, their
 * admission, the votes and the proof of an epoch all have the same.
 *
 * @author hal.hildebrand
 */
public class QuorumTest {
    /** The hash of a unit is that of its signature */
    private static final Signer SIGNER = new SignerImpl(SignatureAlgorithm.DEFAULT.generateKeyPair().getPrivate(), ULong.MIN);

    private static Adder adder(Config config, Dag dag, Set<Digest> failed) {
        return new Adder(0, dag, 1024 * 1024, config, failed, null, new BlacklistStore.InMemoryBlacklistStore());
    }

    private static Config config(int nProc, int bias) {
        return Config.newBuilder().setnProc((short) nProc).setBias(bias).build();
    }

    private static Unit[] dealing(int nProc) {
        var units = new Unit[nProc];
        for (int pid = 0; pid < nProc; pid++) {
            units[pid] = unit(pid, new Unit[nProc], 0);
        }
        return units;
    }

    private static Unit unit(int pid, Unit[] parents, int level) {
        return PreUnit.newFreeUnit((short) pid, 0, parents, level, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                                   SIGNER);
    }

    private static Unit[] first(Unit[] units, int count) {
        return Arrays.copyOf(Arrays.copyOf(units, count), units.length);
    }

    /** The number of units on level 0, its own with them, that the creator has when it makes the unit for level 1 */
    private static int unitsTheCreatorWaitsFor(Config config, Unit[] dealing) {
        var created = new ArrayList<Unit>();
        var shares = new sharesDB(config, new ConcurrentHashMap<>());
        var creator = new Creator(config, null, new LinkedList<>(), created::add,
                                  epoch -> new epochProofImpl(config, epoch, shares), null);
        creator.start();
        int have = 1;
        for (var other : List.of(dealing).subList(1, dealing.length)) {
            if (created.size() > 1) {
                break;
            }
            creator.consume(other);
            have++;
        }
        assertEquals(2, created.size());
        assertEquals(have, Arrays.stream(created.get(1).parents()).filter(p -> p != null).count());
        return have;
    }

    /** A member commits to a unit after a quorum of prevotes, or f+1 commits, and has it after a quorum of commits */
    private static void assertVotes(Config config, int f, int quorum) {
        var unit = dealing(config.nProc())[1];

        // the vote of the member itself counts
        var dag = new Dag.DagImpl(config, 0);
        var adder = adder(config, dag, new ConcurrentSkipListSet<>());
        adder.propose(unit.hash(), unit.toPreUnit_s());
        for (int votes = 2; votes <= quorum; votes++) {
            assertTrue(adder.getSignedCommits().isEmpty(), "committed with prevotes: " + (votes - 1));
            adder.prevote(unit.hash(), (short) (votes - 1));
        }
        assertEquals(1, adder.getSignedCommits().size());
        for (int votes = 2; votes <= quorum; votes++) {
            assertFalse(dag.contains(unit.hash()), "output with commits: " + (votes - 1));
            adder.commit(unit.hash(), (short) (votes - 1));
        }
        assertTrue(dag.contains(unit.hash()));

        adder = adder(config, new Dag.DagImpl(config, 0), new ConcurrentSkipListSet<>());
        adder.propose(unit.hash(), unit.toPreUnit_s());
        for (int votes = 1; votes <= f + 1; votes++) {
            assertTrue(adder.getSignedCommits().isEmpty(), "committed with commits: " + (votes - 1));
            adder.commit(unit.hash(), (short) votes);
        }
        assertEquals(1, adder.getSignedCommits().size());
    }

    /** The committees of these sizes and biases that Ethereal accepts */
    @ParameterizedTest
    @CsvSource({ "3, 4, 1, 3", "3, 5, 1, 4", "3, 7, 2, 5", "3, 8, 2, 6", "3, 10, 3, 7", "3, 11, 3, 8", "3, 13, 4, 9",
                 "2, 3, 1, 2", "2, 4, 1, 3", "2, 5, 2, 3", "2, 6, 2, 4", "2, 7, 3, 4", "2, 8, 3, 5", "2, 9, 4, 5",
                 "2, 10, 4, 6", "2, 11, 5, 6", "2, 12, 5, 7", "2, 13, 6, 7" })
    public void everyPartHasTheSameQuorum(int bias, int nProc, int f, int quorum) {
        var config = config(nProc, bias);
        assertEquals(f, config.toleranceLevel());
        assertEquals(quorum, config.quorum());
        assertEquals(quorum, config.WTKey().threshold(), "shares for the proof of an epoch");

        var dag = new Dag.DagImpl(config, 0);
        assertFalse(dag.isQuorum((short) (quorum - 1)));
        assertTrue(dag.isQuorum((short) quorum));

        var dealing = dealing(nProc);
        assertEquals(0, Unit.levelFromParents(first(dealing, quorum - 1), bias));
        assertEquals(1, Unit.levelFromParents(first(dealing, quorum), bias));

        assertEquals(quorum, unitsTheCreatorWaitsFor(config, dealing));
        assertVotes(config, f, quorum);
    }

    /** The sizes Ethereal does not accept with a bias of 3 have a fault bound and a quorum all the same */
    @ParameterizedTest
    @CsvSource({ "3, 6, 1, 5", "3, 9, 2, 7", "3, 12, 3, 9" })
    public void sizesBetween(int bias, int nProc, int f, int quorum) {
        assertEquals(f, Config.toleranceLevel(nProc, bias));
        assertEquals(quorum, Config.quorum(nProc, bias));
        assertThrows(IllegalArgumentException.class, () -> config(nProc, bias));
    }

    @Test
    public void aBiasOfOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> config(4, 1));
    }

    @ParameterizedTest
    @CsvSource({ "3, 4", "3, 5", "3, 7", "3, 8", "3, 10", "3, 13", "2, 3", "2, 5", "2, 7", "2, 9" })
    public void aUnitWithoutAQuorumOfParentsIsRefused(int bias, int nProc) {
        var config = config(nProc, bias);
        var dealing = dealing(nProc);

        for (int parents = 2; parents <= nProc; parents++) {
            var failed = new ConcurrentSkipListSet<Digest>();
            var adder = adder(config, new Dag.DagImpl(config, 0), failed);
            var unit = unit(1, first(dealing, parents), 1);
            adder.propose(unit.hash(), unit.toPreUnit_s());

            var accepted = parents >= config.quorum();
            assertEquals(accepted, adder.getWaiting().containsKey(unit.hash()), "parents: " + parents);
            assertEquals(!accepted, failed.contains(unit.hash()), "parents: " + parents);
        }
    }

    /** Its level would come from the parent, and be above its height */
    @ParameterizedTest
    @CsvSource({ "3, 4", "3, 7", "2, 5" })
    public void aUnitWithAParentThatIsNotBelowItIsRefused(int bias, int nProc) {
        var config = config(nProc, bias);
        var dealing = dealing(nProc);
        var parents = dealing.clone();
        parents[nProc - 1] = unit(nProc - 1, dealing, 1);
        var unit = unit(1, parents, 1);
        var failed = new ConcurrentSkipListSet<Digest>();
        var adder = adder(config, new Dag.DagImpl(config, 0), failed);

        adder.propose(unit.hash(), unit.toPreUnit_s());
        assertTrue(failed.contains(unit.hash()));
        assertFalse(adder.getWaiting().containsKey(unit.hash()));
    }
}
