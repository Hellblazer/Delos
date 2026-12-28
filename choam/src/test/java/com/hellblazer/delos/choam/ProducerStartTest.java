/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.chiralbehaviors.tron.Fsm;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.choam.fsm.Driven;
import com.hellblazer.delos.choam.fsm.Driven.Earner;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.ConsensusLog;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * How the producer of a view begins. A member can still be making the checkpoint of an earlier view when a view begins with
 * another one. The producer then starts late, and what goes wrong while it starts fails the member. It does not stay in
 * the middle of its start, taking transactions that it never orders.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ProducerStartTest {
    private final Digest                                viewId     = DigestAlgorithm.DEFAULT.getOrigin().prefix(2);
    private final HashedCertifiedBlock                  last       = block(Block.newBuilder()
                                                                                .setHeader(Header.newBuilder().setHeight(5))
                                                                                .setReconfigure(
                                                                                Reconfigure.newBuilder().setCheckpointTarget(0)));
    private final AtomicReference<HashedCertifiedBlock> stored     = new AtomicReference<>();
    private final CountDownLatch                        beginning  = new CountDownLatch(1);
    private final CountDownLatch                        release    = new CountDownLatch(1);
    private final CountDownLatch                        answered   = new CountDownLatch(1);
    private final AtomicInteger                         made       = new AtomicInteger();
    private final BlockProducer                         chain      = mock(BlockProducer.class);
    private       Fsm<Combine, Combine.Transitions>     member;
    private       CheckpointBlockBuilder                builder;
    private       ViewContext                           view;
    private       Router                                router;
    private       ScheduledExecutorService              scheduler;
    private       ExecutorService                       executor;
    private       Producer                              producer;
    private       Fsm<Driven, Driven.Transitions>       states;

    private static HashedCertifiedBlock block(Block.Builder block) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder().setBlock(block).build());
    }

    private static Object field(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                // look in the superclass
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException(name);
    }

    @AfterEach
    public void after() {
        release.countDown();
        if (producer != null) {
            producer.stop();
        }
        router.close(Duration.ofSeconds(0));
        scheduler.shutdownNow();
        executor.shutdownNow();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(_ -> (Member) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var self = (ControlledIdentifierMember) members.getFirst();
        Context<Member> context = new StaticContext<>(viewId, 0.2, members, 3);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        router = new LocalServer(UUID.randomUUID().toString(), self).router(ServerConnectionCache.newBuilder(), executor);
        router.start();
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(50))
                               .setProducer(ProducerParameters.newBuilder().setGossipDuration(Duration.ofMillis(50)).build())
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(self)
                                                       .setCommunications(router)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .setCheckpointer(this::checkpoint)
                                                       .build());
        var pendingViews = new PendingViews(ImmutablePendingViews.EMPTY.add(viewId, context));
        var validators = members.stream().collect(Collectors.toMap(m -> m, m -> (Verifier) m));
        view = new ViewContext(context, params, () -> pendingViews, self, validators, chain);

        member = Fsm.construct(mock(Combine.class), Combine.Transitions.class, Mercantile.OPERATIONAL, true);
        var state = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 10);
        state.setHead(last);
        state.setView(last);
        var checkpoints = mock(CheckpointManager.class);
        when(checkpoints.currentCheckpoint()).thenReturn(last);
        when(checkpoints.createCheckpointAndGet(any(), any())).thenReturn(Checkpoint.getDefaultInstance());
        builder = new CheckpointBlockBuilder(params.runtime(), state, checkpoints, member.getTransitions(),
                                             LoggerFactory.getLogger(getClass()), DigestAlgorithm.DEFAULT);
        when(chain.checkpoint(any())).thenAnswer(call -> {
            try {
                return builder.createCheckpoint(call.getArgument(0));
            } finally {
                answered.countDown();
            }
        });
        doAnswer(_ -> {
            member.getTransitions().fail();
            return null;
        }).when(chain).onFailure();
    }

    /** The first one takes until it is released */
    private File checkpoint(ULong height) {
        if (made.incrementAndGet() == 1) {
            beginning.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        try {
            return Files.createTempFile("producer-start", ".checkpoint").toFile();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void aCheckpointWaitsForThatOfAnEarlierView() throws Exception {
        var earlier = anotherCheckpointIsBeingMade();
        start();
        assertStays(Earner.CHECKPOINTING);
        assertEquals(1, made.get(), "two checkpoints at the same time");

        release.countDown();

        assertTrue(comesTo(Earner.ASSEMBLE), this::states);
        assertTrue(hasConsensus(), "no consensus in the view");
        earlier.join();
        assertEquals(2, made.get());
        assertEquals(Mercantile.OPERATIONAL, member.getCurrentState());
    }

    /** The others are not slow, so their checkpoint comes first. This member need not make its own */
    @Test
    public void theCheckpointOfTheOthersEndsTheWait() throws Exception {
        anotherCheckpointIsBeingMade();
        start();
        assertStays(Earner.CHECKPOINTING);

        stored.set(block(Block.newBuilder()
                              .setHeader(Header.newBuilder().setHeight(6))
                              .setCheckpoint(Checkpoint.getDefaultInstance())));

        assertTrue(comesTo(Earner.ASSEMBLE), this::states);
        assertTrue(hasConsensus(), "no consensus in the view");
        assertEquals(1, made.get());
        assertEquals(Mercantile.CHECKPOINTING, member.getCurrentState(), "the earlier one is still being made");
    }

    /** The committee is retired meanwhile, which is no failure of the member */
    @Test
    public void aRetiredProducerWaitsNoLonger() throws Exception {
        var earlier = anotherCheckpointIsBeingMade();
        start();
        assertStays(Earner.CHECKPOINTING);

        producer.stop();

        assertTrue(answered.await(10, TimeUnit.SECONDS), "still waiting");
        release.countDown();
        earlier.join();
        assertEquals(1, made.get());
        assertEquals(Mercantile.OPERATIONAL, member.getCurrentState());
        verify(chain, never()).onFailure();
    }

    /** A member that has synchronized can have its seat before it is operational */
    @Test
    public void aCheckpointWaitsForTheMember() throws Exception {
        release.countDown();
        inState(Mercantile.SYNCHRONIZING);
        start();
        assertStays(Earner.CHECKPOINTING);

        member.getTransitions().synchd();

        assertTrue(comesTo(Earner.ASSEMBLE), this::states);
        assertTrue(hasConsensus(), "no consensus in the view");
    }

    @Test
    public void aCheckpointThatThrowsFailsTheMember() {
        doThrow(new IllegalStateException("no state")).when(chain).checkpoint(any());
        start();
        assertFails();
    }

    @Test
    public void whatThrowsBeforeConsensusFailsTheMember() throws Exception {
        release.countDown();
        create();
        Field assembly = Producer.class.getDeclaredField("assembly");
        assembly.setAccessible(true);
        var broken = mock(ViewAssembly.class);
        doThrow(new IllegalStateException("no assembly")).when(broken).start();
        assembly.set(producer, broken);
        producer.start();
        assertFails();
    }

    private Thread anotherCheckpointIsBeingMade() throws InterruptedException {
        var earlier = Thread.ofVirtual().start(() -> builder.createCheckpoint(() -> true));
        assertTrue(beginning.await(10, TimeUnit.SECONDS));
        return earlier;
    }

    private void assertFails() {
        assertTrue(comesTo(Earner.PROTOCOL_FAILURE), this::states);
        assertTrue(Utils.waitForCondition(10_000, 20, () -> member.getCurrentState() == Mercantile.PROTOCOL_FAILURE),
                   this::states);
        verify(chain).onFailure();
        assertEquals(SubmitResult.Result.NO_COMMITTEE, producer.submit(Transaction.newBuilder()
                                                                                  .setView(last.hash.toDigeste())
                                                                                  .build()).getResult());
    }

    private void assertStays(Earner state) throws InterruptedException {
        assertTrue(comesTo(state), this::states);
        Thread.sleep(300);
        assertEquals(state, current(), this::states);
    }

    private boolean comesTo(Earner state) {
        return Utils.waitForCondition(10_000, 20, () -> current() == state);
    }

    private void create() {
        producer = new Producer(viewId.prefix(3), view, last, last, "producer start", scheduler, _ -> true,
                                ConsensusLog.NONE, stored::get, last.height(),
                                LevelValues.unproven(DigestAlgorithm.DEFAULT));
        states = ((Driven.Transitions) field(producer, "transitions")).fsm();
    }

    /** Read without the lock of the state machine, which an entry action that waits holds */
    private Object current() {
        return field(states, "current");
    }

    private boolean hasConsensus() {
        return Utils.waitForCondition(10_000, 20, () -> ((AtomicBoolean) field(
        field(field(producer, "consensusOracle"), "ethereal"), "started")).get());
    }

    private void inState(Mercantile state) throws Exception {
        Field current = Fsm.class.getDeclaredField("current");
        current.setAccessible(true);
        current.set(member, state);
    }

    private void start() {
        create();
        producer.start();
    }

    private String states() {
        return "producer: " + current() + " member: " + member.getCurrentState();
    }
}
