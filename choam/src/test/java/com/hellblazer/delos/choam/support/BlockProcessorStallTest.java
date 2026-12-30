/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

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

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The consumer puts a block that is above the next height back in the queue. A queue that holds only such blocks makes
 * no progress, and must be reported as a stall in the same way as an empty one.
 *
 * @author hal.hildebrand
 */
public class BlockProcessorStallTest {
    private final AtomicBoolean                         started = new AtomicBoolean(true);
    private final CompletableFuture<StallDetectedEvent> stalled = new CompletableFuture<>();
    private       BlockChainStateHolder                 state;
    private       BlockProcessorImpl                    processor;
    private       MVBlockStore                          store;
    private volatile boolean                            accepting = true;

    @BeforeEach
    public void before() {
        store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        new TestChain(store).genesis().userBlocks(4);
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
        state = new BlockChainStateHolder(DigestAlgorithm.DEFAULT, 100);
        state.setHead(block(1));
        processor = new BlockProcessorImpl(state.getPendingQueue(), started, params, state.getHeadRef(), next -> {
            var expected = state.getHead().height().add(1);
            if (next.height().equals(expected)) {
                if (accepting) {
                    state.setHead(next);
                }
            } else if (next.height().compareTo(expected) > 0) {
                state.addPending(next);
            }
        });
        processor.setStallListener(stalled::complete);
    }

    @AfterEach
    public void after() {
        started.set(false);
        processor.stop();
    }

    @Test
    public void reportsGapAsStall() throws Exception {
        state.addPending(block(2));
        state.addPending(block(4));

        processor.start();

        assertEquals(ULong.valueOf(2), stalled.get(60, TimeUnit.SECONDS).lastProcessedHeight());
        assertTrue(Utils.waitForCondition(60_000, 1, () -> state.getPendingSize() == 1), "the waiting block is kept");
    }

    /** Whoever sent the later block is in contact now, so there is no need to wait until this counts as a stall */
    @Test
    public void tellsOfAGapBeforeItIsAStall() throws Exception {
        var gap = new CompletableFuture<Boolean>();
        processor.setGapListener(() -> gap.complete(stalled.isDone()));
        state.addPending(block(2));
        state.addPending(block(4));

        processor.start();

        assertFalse(gap.get(60, TimeUnit.SECONDS));
        assertEquals(ULong.valueOf(2), state.getHead().height());
    }

    /** Without a block above the next one nothing shows that anybody is in contact */
    @Test
    public void tellsOfNoGapWhileNothingComes() throws Exception {
        var gap = new AtomicBoolean();
        processor.setGapListener(() -> gap.set(true));
        state.addPending(block(2));

        processor.start();

        stalled.get(60, TimeUnit.SECONDS);
        assertFalse(gap.get());
    }

    /** An idle node is reported once. A block it cannot reach is reported again, however long it was idle before */
    @Test
    public void reportsGapAfterIdle() throws Exception {
        var idle = new CompletableFuture<StallDetectedEvent>();
        processor.setStallListener(event -> {
            if (!idle.complete(event)) {
                stalled.complete(event);
            }
        });
        processor.start();
        idle.get(60, TimeUnit.SECONDS);

        state.addPending(block(3));

        assertEquals(ULong.valueOf(1), stalled.get(60, TimeUnit.SECONDS).lastProcessedHeight());
    }

    /** Nothing is reported while no block is due, however long that is. A stall that begins later is */
    @Test
    public void reportsNoStallWhileNoBlockIsDue() throws Exception {
        var due = new AtomicBoolean();
        var checks = new AtomicInteger();
        var asLong = new AtomicInteger();
        processor.setIdleCheck(() -> {
            checks.incrementAndGet();
            return !due.get();
        }, asLong::incrementAndGet);
        processor.start();
        assertTrue(Utils.waitForCondition(60_000, 5, () -> checks.get() > 25));
        assertFalse(stalled.isDone());
        assertEquals(2, asLong.get(), "once for each ten checks");

        due.set(true);

        assertEquals(ULong.valueOf(1), stalled.get(60, TimeUnit.SECONDS).lastProcessedHeight());
    }

    /** Virtual threads that don't pause can take all the processors there are for them */
    @Test
    public void appliesBlocksWhileVirtualThreadsAreBusy() throws Exception {
        var busy = new AtomicBoolean(true);
        try {
            for (int i = 0; i < Runtime.getRuntime().availableProcessors() * 2; i++) {
                Thread.ofVirtual().start(() -> {
                    while (busy.get()) {
                        Thread.onSpinWait();
                    }
                });
            }
            state.addPending(block(2));
            state.addPending(block(3));

            processor.start();

            assertTrue(Utils.waitForCondition(10_000, 1, () -> state.getHead().height().equals(ULong.valueOf(3))));
        } finally {
            busy.set(false);
        }
    }

    /** A block that waits for the one below it shows that there is one */
    @Test
    public void reportsGapThoughNoBlockIsDue() throws Exception {
        processor.setIdleCheck(() -> true, () -> { });
        state.addPending(block(3));

        processor.start();

        assertEquals(ULong.valueOf(1), stalled.get(60, TimeUnit.SECONDS).lastProcessedHeight());
    }

    /** Whoever keeps sending blocks of no use must not keep this node from noticing that it has missed one */
    @Test
    public void reportsAStallWhateverIsSent() throws Exception {
        assertStallWhileSent(() -> state.addPending(block(1)));
    }

    /** As the last, with blocks that claim to be the next and are refused */
    @Test
    public void reportsAStallThoughFalseBlocksArrive() throws Exception {
        accepting = false;
        assertStallWhileSent(() -> state.addPending(block(2)));
    }

    @Test
    public void saysThatItIsIdleWhateverIsSent() throws Exception {
        var asLong = new CompletableFuture<Void>();
        processor.setIdleCheck(() -> true, () -> asLong.complete(null));
        whileSent(() -> state.addPending(block(1)), asLong);
        assertFalse(stalled.isDone());
    }

    /** A block ends the time that a node was idle, and it is counted from the beginning */
    @Test
    public void aBlockEndsTheTimeIdle() throws Exception {
        var checks = new AtomicInteger();
        var asLong = new AtomicInteger();
        processor.setIdleCheck(() -> {
            checks.incrementAndGet();
            return true;
        }, asLong::incrementAndGet);
        processor.start();
        assertTrue(Utils.waitForCondition(60_000, 5, () -> checks.get() == 7));
        state.addPending(block(2));
        assertTrue(Utils.waitForCondition(60_000, 5, () -> checks.get() == 15));
        assertEquals(0, asLong.get());
        assertTrue(Utils.waitForCondition(60_000, 5, () -> asLong.get() == 1));
        assertTrue(checks.get() >= 17, "checks: " + checks.get());
    }

    private void assertStallWhileSent(Runnable send) throws Exception {
        whileSent(send, stalled);
        assertEquals(ULong.valueOf(1), stalled.get().lastProcessedHeight());
    }

    private void whileSent(Runnable send, CompletableFuture<?> expected) throws Exception {
        var sending = new AtomicBoolean(true);
        var sender = Thread.ofVirtual().start(() -> {
            while (sending.get()) {
                send.run();
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        try {
            processor.start();
            expected.get(30, TimeUnit.SECONDS);
        } finally {
            sending.set(false);
            sender.join();
        }
    }

    private HashedCertifiedBlock block(int height) {
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, store.getCertifiedBlock(ULong.valueOf(height)));
    }
}
