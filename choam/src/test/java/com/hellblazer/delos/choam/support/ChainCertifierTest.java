/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.choam.support.Bootstrapper.SynchronizedState;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.impl.SigningMemberImpl;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A member that joins has a block without its certifications, and asks the others for these.
 *
 * @author hal.hildebrand
 */
public class ChainCertifierTest {
    private static final ULong                    LACKING   = ULong.valueOf(2);
    private final        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
    private final        BlockStore               others    = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
    private              boolean                  answers   = true;
    private              boolean                  full;
    private              TestChain                chain;
    private              List<Member>             members;
    private              BlockStore               store;

    @AfterEach
    public void after() {
        scheduler.shutdownNow();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        members = IntStream.range(0, 4)
                           .mapToObj(i -> (Member) new SigningMemberImpl(Utils.getMember(i), ULong.MIN))
                           .toList();
        chain = TestChain.certifiedBy(others, members, entropy).genesis().userBlocks(3);
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open()) {
            @Override
            public void putAll(Collection<HashedCertifiedBlock> blocks) {
                if (full) {
                    throw new IllegalStateException("no room");
                }
                super.putAll(blocks);
            }
        };
        for (var height = ULong.valueOf(0); height.compareTo(chain.getLastBlock().height()) <= 0; height = height.add(1)) {
            var block = others.getCertifiedBlock(height);
            store.put(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, height.equals(LACKING) ? block.toBuilder()
                                                                                                       .clearCertifications()
                                                                                                       .build() : block));
        }
    }

    @Test
    public void takesTheCertificationsOfTheOthers() throws Exception {
        assertNotNull(certify().get(10, TimeUnit.SECONDS));
        assertEquals(others.getCertifiedBlock(LACKING), store.getCertifiedBlock(LACKING));
    }

    @Test
    public void endsWhenNoMemberHasThem() {
        answers = false;
        assertEndsWithoutThem();
    }

    /** The attempt to join ends then. It does not wait for more to come, as nobody is asked any more */
    @Test
    public void endsWhenTheStoreFails() {
        full = true;
        assertEndsWithoutThem();
    }

    private void assertEndsWithoutThem() {
        var failed = assertThrows(ExecutionException.class, () -> certify().get(10, TimeUnit.SECONDS));
        assertTrue(Bootstrapper.isUnobtainable(failed.getCause()), () -> "failed with: " + failed.getCause());
    }

    private CompletableFuture<SynchronizedState> certify() {
        @SuppressWarnings("unchecked") CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(call -> {
            var link = mock(Terminal.class);
            when(link.getMember()).thenReturn(call.getArgument(0));
            when(link.fetchBlocks(any())).thenReturn(
            answers ? Blocks.newBuilder().addBlocks(others.getCertifiedBlock(LACKING)).build() : Blocks.getDefaultInstance());
            return link;
        });
        var committee = mock(Committee.class);
        when(committee.validate(any())).thenAnswer(
        call -> call.<HashedCertifiedBlock>getArgument(0).certifiedBlock.getCertificationsCount() > 0);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(5))
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(
                                                       new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3))
                                                       .setMember((SigningMember) members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        return new ChainCertifier(chain.getLastBlock(), params, store, comms, scheduler, _ -> committee).certify(
        new SynchronizedState(chain.getGenesis(), null, null, null));
    }
}
