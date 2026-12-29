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
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The epoch is open before the creator starts, so the units of others can come first
 *
 * @author hal.hildebrand
 */
public class CreatorStartTest {
    private final List<Unit>          sent = new ArrayList<>();
    private       Creator             creator;
    private       List<SigningMember> members;

    @BeforeEach
    public void begin() throws Exception {
        members = TestMembers.four();
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setEpochLength(11)
                           .setNumberOfEpochs(-1).setSigner(members.getFirst()).build();
        creator = new Creator(config, null, new ArrayDeque<>(), sent::add,
                              e -> new EpochProofBuilder.epochProofImpl(config, e, new EpochProofBuilder.sharesDB(config,
                                                                                                                  new ConcurrentHashMap<>())),
                              members.toArray(Verifier[]::new), _ -> true, () -> 0, _ -> false, (_, _) -> false,
                              System::nanoTime);
    }

    private Unit first(int creator) {
        return PreUnit.newFreeUnit((short) creator, 0, new Unit[4], 0, ByteString.EMPTY, DigestAlgorithm.DEFAULT,
                                   members.get(creator));
    }

    private List<String> made() {
        return sent.stream().map(u -> "epoch: %s level: %s".formatted(u.epoch(), u.level())).toList();
    }

    @Test
    public void staysInTheFirstEpochIfAUnitOfAnotherCameFirst() {
        creator.consume(first(1));
        creator.start();
        assertEquals(List.of("epoch: 0 level: 0"), made());

        creator.consume(first(2));
        assertEquals(List.of("epoch: 0 level: 0", "epoch: 0 level: 1"), made());
    }

    @Test
    public void beginsTheFirstEpochItself() {
        creator.start();
        assertEquals(List.of("epoch: 0 level: 0"), made());
    }
}
