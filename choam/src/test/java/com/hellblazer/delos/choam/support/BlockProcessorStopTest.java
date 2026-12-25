/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TestChain;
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
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Stopping the consumer lets the block it is at finish: a transaction which is broken off is recorded as executed.
 *
 * @author hal.hildebrand
 */
public class BlockProcessorStopTest {
    private final AtomicBoolean      started     = new AtomicBoolean(true);
    private final CountDownLatch     entered     = new CountDownLatch(1);
    private final CountDownLatch     release     = new CountDownLatch(1);
    private final AtomicBoolean      interrupted = new AtomicBoolean();
    private final AtomicBoolean      finished    = new AtomicBoolean();
    private       BlockProcessorImpl processor;
    private       BlockChainStateHolder state;
    private       MVBlockStore       store;

    @BeforeEach
    public void before() {
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        new TestChain(store).genesis().userBlocks(2);
        state = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        state.setHead(block(1));
    }

    @AfterEach
    public void after() {
        release.countDown();
        started.set(false);
        if (processor != null) {
            processor.stop();
        }
    }

    @Test
    @Timeout(60)
    public void stopLetsTheBlockInProgressFinish() throws Exception {
        start(this::transaction);
        state.addPending(block(2));
        assertTrue(entered.await(10, TimeUnit.SECONDS));

        started.set(false);
        var stopped = new CompletableFuture<Void>();
        Thread.ofPlatform().start(() -> {
            processor.stop();
            stopped.complete(null);
        });
        assertThrows(TimeoutException.class, () -> stopped.get(500, TimeUnit.MILLISECONDS),
                     "stop returned with a block in progress");
        release.countDown();
        stopped.get(10, TimeUnit.SECONDS);

        assertFalse(interrupted.get());
        assertTrue(finished.get());
    }

    /** The wait is not for ever. The block is still not broken off */
    @Test
    @Timeout(60)
    public void stopGivesUpOnABlockWhichTakesTooLong() throws Exception {
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        var logger = (Logger) LoggerFactory.getLogger(BlockProcessorImpl.class);
        logger.addAppender(logged);
        try {
            start(this::transaction);
            state.addPending(block(2));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            started.set(false);
            var begun = System.nanoTime();

            processor.stop();

            var waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun);
            assertTrue(waited >= 4_900, "waited: " + waited);
            assertTrue(logged.list.stream().anyMatch(e -> e.getLevel() == Level.WARN), logged.list.toString());
            assertFalse(interrupted.get());
        } finally {
            logger.detachAppender(logged);
        }
    }

    @Test
    @Timeout(60)
    public void stopFromTheConsumerReturnsAtOnce() throws Exception {
        var returned = new CompletableFuture<Long>();
        start(_ -> {
            started.set(false);
            var begun = System.nanoTime();
            processor.stop();
            interrupted.set(Thread.currentThread().isInterrupted());
            returned.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun));
        });
        state.addPending(block(2));

        var waited = returned.get(20, TimeUnit.SECONDS);

        assertTrue(waited < 1_000, "waited: " + waited);
        assertFalse(interrupted.get(), "the consumer interrupted itself");
    }

    @Test
    @Timeout(60)
    public void anIdleConsumerIsSoonStopped() throws Exception {
        var polling = new CountDownLatch(1);
        create(_ -> {
        });
        processor.setReplay(() -> {
            polling.countDown();
            return null;
        });
        processor.start();
        assertTrue(polling.await(10, TimeUnit.SECONDS));
        Thread.sleep(30);
        started.set(false);
        var begun = System.nanoTime();

        processor.stop();

        var waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begun);
        assertTrue(waited < 350, "waited: " + waited);
    }

    private void transaction(HashedCertifiedBlock block) {
        entered.countDown();
        try {
            release.await();
            finished.set(true);
        } catch (InterruptedException e) {
            interrupted.set(true);
            Thread.currentThread().interrupt();
        }
    }

    private void create(Consumer<HashedCertifiedBlock> consumer) {
        SigningMember member = new SigningMemberImpl(Utils.getMember(0), ULong.MIN);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(new StaticContext<Member>(
                                                                  DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                                  List.of(member), 3))
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        processor = new BlockProcessorImpl(state.getPendingQueue(), started, params, state.getHeadRef(), consumer);
    }

    private void start(Consumer<HashedCertifiedBlock> consumer) {
        create(consumer);
        processor.start();
    }

    private HashedCertifiedBlock block(int height) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, store.getCertifiedBlock(ULong.valueOf(height)));
    }
}
