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
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The bounds on what a member can make this node hold: the number of units waiting, and the number of heights recorded
 * for one creator. A unit refused at a bound is not marked failed, since a failed unit is refused for good.
 *
 * @author hal.hildebrand
 */
public class WaitingBoundsTest {
    private static final int BOUND = 100_000;

    private final Set<Digest> failed = new HashSet<>();
    private       Adder       adder;
    private       Unit        unit;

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
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0)).build();
        adder = new Adder(0, new DagImpl(config, 0), 1024 * 1024, config, failed, null,
                          new BlacklistStore.InMemoryBlacklistStore());
        unit = PreUnit.newFreeUnit((short) 1, 0, new Unit[4], 0, ByteString.copyFromUtf8("data"),
                                   DigestAlgorithm.DEFAULT, members.get(1));
    }

    @Test
    public void noMoreUnitsWaitThanTheBound() {
        var held = new Waiting(unit.toPreUnit());
        for (var i = 0; i < BOUND; i++) {
            adder.getWaiting().put(DigestAlgorithm.DEFAULT.digest("held " + i), held);
        }

        adder.propose(unit.hash(), unit.toPreUnit_s());

        assertEquals(BOUND, adder.getWaiting().size());
        assertFalse(adder.getWaiting().containsKey(unit.hash()));
        assertFalse(failed.contains(unit.hash()), "a unit refused for want of room is refused for good");
    }

    @Test
    public void noMoreHeightsAreRecordedForOneCreatorThanTheBound() throws Exception {
        var heights = new HashMap<Integer, Digest>();
        for (var i = 1; i <= BOUND; i++) {
            heights.put(i, Digest.NONE);
        }
        recorded().put((short) 1, heights);

        adder.propose(unit.hash(), unit.toPreUnit_s());

        assertTrue(adder.getWaiting().isEmpty());
        assertEquals(BOUND, heights.size());
        assertFalse(failed.contains(unit.hash()), "a unit refused for want of room is refused for good");
    }

    /** A unit whose parents never arrive is held until its epoch is retired */
    @Test
    @Timeout(60)
    public void aUnitWhoseParentsNeverArriveIsGoneWhenItsEpochCloses() throws Exception {
        var members = TestMembers.four();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0)).build();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, _ -> {
        }, "retired", members.toArray(Verifier[]::new));
        var processor = ethereal.processor();
        var child = TestMembers.childOfUnsentUnits(members);
        processor.gossip(haveOf(config, 0));
        processor.updateFrom(Update.newBuilder()
                                   .addMissings(Missing.newBuilder().setEpoch(0).addUnits(child.toPreUnit_s()))
                                   .build());
        var first = TestMembers.adder(ethereal, 0);
        for (var epoch = 1; epoch < config.epochsHeld(); epoch++) {
            processor.updateFrom(TestMembers.carrying(config, epoch, TestMembers.dealings(members, epoch, 1, 2)));
        }
        assertTrue(first.getWaiting().containsKey(child.hash()), "setup: the unit is not waiting in epoch 0");

        // epoch 0 is retired
        final var retiring = config.epochsHeld();
        processor.updateFrom(TestMembers.carrying(config, retiring, TestMembers.dealings(members, retiring, 1, 2)));

        assertTrue(first.getWaiting().isEmpty() && first.getMissing().isEmpty());
    }

    private static Gossip haveOf(Config config, int epoch) {
        var peer = new Adder(epoch, new DagImpl(config, epoch), 1024 * 1024, config, new HashSet<>(), null,
                             new BlacklistStore.InMemoryBlacklistStore());
        return Gossip.newBuilder().addHaves(peer.have()).build();
    }

    @SuppressWarnings("unchecked")
    private Map<Short, Map<Integer, Digest>> recorded() throws ReflectiveOperationException {
        var field = Adder.class.getDeclaredField("unitsByCreatorHeight");
        field.setAccessible(true);
        return (Map<Short, Map<Integer, Digest>>) field.get(adder);
    }
}
