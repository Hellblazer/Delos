/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * The genesis block is published once every member of the first committee is a witness of it.
 *
 * @author hal.hildebrand
 */
public class GenesisContextTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    @Test
    public void countsAWitnessOnlyIfItSigned() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var context = new StaticContext<Member>(ALGO.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
        var member = members.getFirst();
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        var pending = new PendingViews(ImmutablePendingViews.EMPTY.add(context.getId(), context));
        var genesis = new GenesisContext(context, () -> pending, params, member, mock(BlockProducer.class));
        var header = HashedBlock.buildHeader(ALGO, Executions.getDefaultInstance(), ALGO.getOrigin(), ULong.valueOf(0),
                                             ULong.valueOf(0), ALGO.getOrigin(), ULong.valueOf(0), ALGO.getOrigin());
        var block = new HashedBlock(ALGO, Block.newBuilder().setHeader(header).build());

        var own = genesis.generateValidation(block);
        assertTrue(genesis.validate(block, own));
        for (var other : members.subList(1, 4)) {
            var forged = own.toBuilder();
            forged.getWitnessBuilder().setId(other.getId().toDigeste());
            assertFalse(genesis.validate(block, forged.build()), "a member was witness for another");
        }
        var stranger = own.toBuilder();
        stranger.getWitnessBuilder().setId(ALGO.getLast().toDigeste());
        assertFalse(genesis.validate(block, stranger.build()));
    }
}
