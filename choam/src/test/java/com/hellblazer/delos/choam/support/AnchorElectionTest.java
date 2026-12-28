/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author hal.hildebrand
 */
public class AnchorElectionTest {

    /** As with four founders in a context that tolerates four. It can never join, and the settings are the reason */
    @Test
    public void withTooFewFoundersForTheToleranceItSaysSo() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, 100)
                                        .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                        .toList();
        var context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, members, 3);
        var tolerance = context.toleranceLevel();
        assertEquals(4, tolerance);
        var founders = members.subList(1, 5);
        var chain = TestChain.certifiedBy(new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open()), founders,
                                          entropy);
        chain.genesis();
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> {
            var member = connect.getArgument(0, Member.class);
            var link = mock(Terminal.class);
            when(link.getMember()).thenReturn(member);
            when(link.sync(any())).thenReturn(founders.contains(member) ? Initial.newBuilder()
                                                                                 .setGenesis(chain.getGenesis().certifiedBlock)
                                                                                 .build() : Initial.getDefaultInstance());
            return link;
        });
        var parameters = Parameters.newBuilder()
                                   .setGenesisViewId(chain.founding().digest(DigestAlgorithm.DEFAULT))
                                   .setGossipDuration(Duration.ofMillis(5))
                                   .build(RuntimeParameters.newBuilder()
                                                           .setContext(context)
                                                           .setMember((SigningMember) members.getFirst())
                                                           .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .build());
        var scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        try {
            var election = new AnchorElection(null, parameters, comms, scheduler).elect();
            var failure = assertThrows(ExecutionException.class, () -> election.get(60, TimeUnit.SECONDS));
            var message = failure.getCause().getMessage();
            assertInstanceOf(Bootstrapper.Unobtainable.class, failure.getCause());
            assertTrue(message.contains("more than " + tolerance + " have to agree"), message);
            assertTrue(message.contains(context.getRingCount() + " rings and 100 members"), message);
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** A member that does not answer costs a call's time. Asked one after another, several of them would cost it each */
    @Test
    public void theMembersOfASampleAreAskedAtTheSameTime() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, 10)
                                        .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                        .toList();
        var context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3);
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = TestChain.certifiedBy(store, members, entropy);
        chain.genesis().userBlocks(3);

        // No member answers the first question before a second one has been asked
        var asked = new CountDownLatch(2);
        var alone = new AtomicBoolean();
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> {
            var link = mock(Terminal.class);
            when(link.getMember()).thenReturn(connect.getArgument(0, Member.class));
            when(link.sync(any())).thenAnswer(_ -> {
                asked.countDown();
                if (!asked.await(5, TimeUnit.SECONDS)) {
                    alone.set(true);
                }
                return Initial.newBuilder().setGenesis(chain.getGenesis().certifiedBlock).build();
            });
            when(link.fetchBlocks(any())).thenAnswer(fetch -> {
                var request = fetch.getArgument(0, BlockReplication.class);
                var blocks = Blocks.newBuilder();
                store.fetchBlocks(BloomFilter.from(request.getBlocksBff()), blocks, 100, ULong.valueOf(request.getFrom()),
                                  ULong.valueOf(request.getTo()), request.getLowestFirst());
                return blocks.build();
            });
            return link;
        });
        var parameters = Parameters.newBuilder()
                                   .setGenesisViewId(chain.founding().digest(DigestAlgorithm.DEFAULT))
                                   .setGossipDuration(Duration.ofMillis(10))
                                   .build(Parameters.RuntimeParameters.newBuilder()
                                                                      .setContext(context)
                                                                      .setMember((SigningMember) members.getFirst())
                                                                      .setProcessor(
                                                                      Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                      .setRestorer(
                                                                      Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                      .build());
        var scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        try {
            var elected = new AnchorElection(null, parameters, comms, scheduler).elect().get(60, TimeUnit.SECONDS);

            assertFalse(alone.get(), "the members were asked one after another");
            assertEquals(chain.getLastBlock().hash, elected.hash);
        } finally {
            scheduler.shutdownNow();
        }
    }
}
