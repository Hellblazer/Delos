/*
 * Copyright (c) 2027, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A member that catches up is in the next view before the producer of the one before has stopped. What this producer still
 * makes has to be what the rest of its committee made.
 *
 * @author hal.hildebrand
 */
public class BlocksOfTheirViewTest {
    private static final DigestAlgorithm ALGORITHM = DigestAlgorithm.DEFAULT;

    private CHOAM  choam;
    private Router router;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGORITHM), entropy).newIdentifier());
        var context = new StaticContext<Member>(ALGORITHM.getOrigin(), 0.2, List.of(member), 3);
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(1));
        choam = new CHOAM(Parameters.newBuilder()
                                    .build(RuntimeParameters.newBuilder()
                                                            .setMember(member)
                                                            .setCommunications(router)
                                                            .setProcessor((_, _, _, _) -> {
                                                            })
                                                            .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                            .setContext(context)
                                                            .build()));
    }

    @AfterEach
    public void after() {
        choam.stop();
        router.close(Duration.ofSeconds(0));
    }

    @Test
    public void theMemberIsInTheNextView() {
        var own = view(10, 7);
        var next = view(40, 3);
        choam.blockChainState().setView(own);
        var producer = choam.constructBlock(own);
        var before = blocks(producer);

        choam.blockChainState().setView(next);

        assertEquals(before, blocks(producer));
        for (var block : before) {
            assertEquals(own.height().longValue(), block.getHeader().getLastReconfig());
            assertEquals(own.hash, Digest.from(block.getHeader().getLastReconfigHash()));
        }
        assertEquals(6, before.getLast().getReconfigure().getCheckpointTarget(), "counts down from that of its view");
        assertEquals(next.hash, Digest.from(
        blocks(choam.constructBlock(next)).getFirst().getHeader().getLastReconfigHash()));
    }

    private static List<Block> blocks(BlockProducer producer) {
        var checkpoint = view(11, 0);
        var previous = view(20, 0);
        var height = ULong.valueOf(21);
        var joins = IntStream.range(0, 4)
                             .boxed()
                             .collect(Collectors.toMap(i -> ALGORITHM.digest("member: " + i), _ -> Join.getDefaultInstance()));
        return List.of(producer.produce(height, previous.hash, Executions.getDefaultInstance(), checkpoint),
                       producer.produce(height, previous.hash, Assemble.getDefaultInstance(), checkpoint),
                       producer.reconfigure(joins, ALGORITHM.digest("the view after"), ALGORITHM.digest("draw"), previous,
                                            checkpoint));
    }

    private static HashedCertifiedBlock view(long height, int checkpointTarget) {
        var reconfigure = Reconfigure.newBuilder().setCheckpointTarget(checkpointTarget).build();
        var origin = ALGORITHM.getOrigin();
        var header = HashedBlock.buildHeader(ALGORITHM, reconfigure, origin, ULong.valueOf(height), ULong.valueOf(0), origin,
                                             ULong.valueOf(0), origin);
        return new HashedCertifiedBlock(ALGORITHM, CertifiedBlock.newBuilder()
                                                                 .setBlock(Block.newBuilder()
                                                                                .setHeader(header)
                                                                                .setReconfigure(reconfigure))
                                                                 .build());
    }
}
