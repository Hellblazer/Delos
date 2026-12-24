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

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A unit dropped by the timeout check and offered again, seen from member 0 of 4 when member 3 is dead: every step needs
 * the votes of members 0, 1 and 2. The votes recorded for the unit stay, and are not delivered again.
 *
 * @author hal.hildebrand
 */
public class StaleUnitProposedAgainTest {
    private static final int TIMEOUT_MILLIS = 1000;

    private Adder adder;
    private Dag   dag;
    private Unit  unit;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 8, 9 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<SigningMember> members = IntStream.range(0, 4)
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
                           .setUnitTimeoutMillis(TIMEOUT_MILLIS)
                           .setDigestAlgorithm(DigestAlgorithm.DEFAULT)
                           .build();
        dag = new DagImpl(config, 0);
        adder = new Adder(0, dag, 1024 * 1024, config, new HashSet<Digest>(), null,
                          new BlacklistStore.InMemoryBlacklistStore());
        unit = PreUnit.newFreeUnit((short) 1, 0, new Unit[4], 0, ByteString.copyFromUtf8("data"),
                                   DigestAlgorithm.DEFAULT, members.get(1));
    }

    @Test
    public void prevotesRecordedBeforeAreCounted() throws Exception {
        propose();
        adder.prevote(unit.hash(), (short) 1);
        timeOut();
        adder.prevote(unit.hash(), (short) 2);
        propose();

        assertTrue(adder.getCommits().getOrDefault(unit.hash(), java.util.Set.of()).contains((short) 0),
                   "member 0 holds the unit and every prevote, and does not commit");
    }

    @Test
    public void aCommittedUnitIsStillOutput() throws Exception {
        propose();
        adder.prevote(unit.hash(), (short) 1);
        adder.prevote(unit.hash(), (short) 2);
        adder.commit(unit.hash(), (short) 1);
        timeOut();
        adder.commit(unit.hash(), (short) 2);
        propose();

        assertTrue(dag.contains(unit.hash()), "member 0 holds the unit and every commit, and does not output it");
    }

    @Test
    public void commitsRecordedBeforeAreCounted() throws Exception {
        propose();
        timeOut();
        adder.commit(unit.hash(), (short) 1);
        adder.commit(unit.hash(), (short) 2);
        propose();

        assertTrue(dag.contains(unit.hash()), "two members have committed, so member 0 does too and outputs the unit");
    }

    private void propose() {
        adder.propose(unit.hash(), unit.toPreUnit_s());
    }

    private void timeOut() throws InterruptedException {
        Thread.sleep(TIMEOUT_MILLIS + 100);
        adder.runTimeoutCheck();
    }
}
