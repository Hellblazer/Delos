/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.proto.Missing;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentSkipListSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A process withholds its prevote from a unit whose data it does not vouch for, and still takes the unit when a quorum
 * of the others prevotes for it. Four processes, so a quorum is three.
 */
public class WithheldPrevoteTest {
    private static final ByteString BAD = ByteString.copyFromUtf8("bad");

    private final List<ByteString> asked  = new ArrayList<>();
    private final Signer           signer = new SignerImpl(SignatureAlgorithm.DEFAULT.generateKeyPair().getPrivate(),
                                                           ULong.MIN);
    private       Dag              dag;
    private       Adder            adder;
    private       boolean          known;

    private final BlacklistStore blacklist = new BlacklistStore.InMemoryBlacklistStore();

    @BeforeEach
    public void before() {
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(signer).build();
        dag = new DagImpl(config, 0);
        adder = new Adder(0, dag, 1024 * 1024, config, new ConcurrentSkipListSet<>(), null,
                          blacklist, null, data -> {
            asked.add(data);
            return known || !BAD.equals(data);
        });
    }

    @Test
    public void dataVouchedForGetsAPrevote() {
        var unit = unit(1, ByteString.copyFromUtf8("good"));

        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s()).build());

        assertEquals(1, adder.getPrevotes().get(unit.hash()).size());
    }

    @Test
    public void unvouchedUnitWithoutAQuorumStaysOut() {
        var unit = unit(1, BAD);

        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s()).build());
        assertNull(adder.getPrevotes().get(unit.hash()), "prevoted for data it does not vouch for");

        // its creator, and one more: with this process's prevote it would be a quorum
        adder.prevote(unit.hash(), (short) 1);
        adder.prevote(unit.hash(), (short) 2);

        assertNull(adder.getCommits().get(unit.hash()));
        assertFalse(dag.contains(unit.hash()));
    }

    @Test
    public void unvouchedUnitWithAQuorumIsTaken() {
        var unit = unit(1, BAD);
        adder.propose(unit.hash(), unit.toPreUnit_s());

        quorum(unit);

        assertTrue(dag.contains(unit.hash()));
    }

    @Test
    public void prevotesThatArriveBeforeTheUnitCount() {
        var unit = unit(1, BAD);
        for (short pid = 1; pid < 4; pid++) {
            adder.prevote(unit.hash(), pid);
        }

        adder.propose(unit.hash(), unit.toPreUnit_s());
        assertEquals(1, adder.getCommits().get(unit.hash()).size(), "did not commit with the quorum");
        adder.commit(unit.hash(), (short) 1);
        adder.commit(unit.hash(), (short) 2);

        assertTrue(dag.contains(unit.hash()));
    }

    @Test
    public void unvouchedUnitAheadOfTheRoundIsTakenOnceTheRoundIsReached() {
        var parents = new Unit[4];
        for (short pid = 0; pid < 4; pid++) {
            parents[pid] = unit(pid, ByteString.EMPTY);
        }
        adder.produce(parents[0]);
        for (short pid = 1; pid < 4; pid++) {
            adder.propose(parents[pid].hash(), parents[pid].toPreUnit_s());
            quorum(parents[pid]);
        }
        var level1 = new Unit[4];
        for (short pid = 0; pid < 4; pid++) {
            level1[pid] = child(pid, 1, parents, ByteString.EMPTY);
            if (pid > 0) {
                adder.propose(level1[pid].hash(), level1[pid].toPreUnit_s());
                quorum(level1[pid]);
            }
        }
        var ahead = child((short) 1, 2, level1, BAD);
        adder.propose(ahead.hash(), ahead.toPreUnit_s());
        for (short pid = 1; pid < 4; pid++) {
            adder.prevote(ahead.hash(), pid);
        }
        assertFalse(dag.contains(ahead.hash()));

        adder.produce(level1[0]);
        adder.commit(ahead.hash(), (short) 1);
        adder.commit(ahead.hash(), (short) 2);

        assertTrue(dag.contains(ahead.hash()));
    }

    @Test
    public void dataVouchedForIsNotCheckedAgain() {
        var good = ByteString.copyFromUtf8("good");
        var unit = unit(1, good).toPreUnit_s();
        var update = Missing.newBuilder().setEpoch(0).addUnits(unit).addUnits(unit).build();

        adder.updateFrom(update);
        adder.updateFrom(update);

        assertEquals(List.of(good), asked);
    }

    @Test
    public void unitIsPrevotedOnceItsDataIsVouchedFor() {
        var unit = unit(1, BAD);
        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s()).build());
        adder.prevote(unit.hash(), (short) 1);
        adder.prevote(unit.hash(), (short) 2);
        assertNull(adder.getCommits().get(unit.hash()));

        known = true;
        adder.updateFrom(Missing.newBuilder().setEpoch(0).build());

        assertEquals(3, adder.getPrevotes().get(unit.hash()).size());
        assertEquals(1, adder.getCommits().get(unit.hash()).size());
    }

    @Test
    public void unvouchedDataIsAskedAboutLessAndLess() {
        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit(1, BAD).toPreUnit_s()).build());

        for (int i = 0; i < 31; i++) {
            adder.updateFrom(Missing.newBuilder().setEpoch(0).build());
        }

        assertEquals(1 + 5, asked.size(), "after 1, 3, 7, 15 and 31 updates");
    }

    @Test
    public void unitOfACreatorBlacklistedSinceIsNotPrevoted() {
        var unit = unit(1, BAD);
        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(unit.toPreUnit_s()).build());

        blacklist.blacklist((short) 1);
        known = true;
        adder.updateFrom(Missing.newBuilder().setEpoch(0).build());

        assertNull(adder.getPrevotes().get(unit.hash()));
    }

    private Unit child(short creator, int level, Unit[] parents, ByteString data) {
        return PreUnit.newFreeUnit(creator, 0, parents, level, data, DigestAlgorithm.DEFAULT, signer);
    }

    // the prevotes and commits of the three other processes
    private void quorum(Unit unit) {
        for (short pid = 1; pid < 4; pid++) {
            adder.prevote(unit.hash(), pid);
        }
        for (short pid = 1; pid < 4; pid++) {
            adder.commit(unit.hash(), pid);
        }
    }

    private Unit unit(int creator, ByteString data) {
        return PreUnit.newFreeUnit((short) creator, 0, new Unit[4], 0, data, DigestAlgorithm.DEFAULT, signer);
    }
}
