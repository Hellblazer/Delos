/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.google.common.base.Function;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class SessionTest {
    static {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            LoggerFactory.getLogger(SessionTest.class).error("Error on thread: {}", t.getName(), e);
        });
    }

    @Test
    public void func() throws Exception {
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(new ControlledIdentifierMember(
                                                       new StereotomyImpl(new MemKeyStore(),
                                                                          new MemKERL(DigestAlgorithm.DEFAULT),
                                                                          entropy).newIdentifier()))
                                                       .setProcessor(Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var gate = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        Function<SubmittedTransaction, SubmitResult> service = stx -> {
            ForkJoinPool.commonPool().execute(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                try {
                    stx.onCompletion()
                       .complete(ByteMessage.parseFrom(stx.transaction().getContent()).getContents().toStringUtf8());
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException(e);
                }
            });
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        };
        Session session = new Session(params, service,
                                      Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
        session.setView(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                        .setBlock(Block.newBuilder()
                                                                                                       .setHeader(
                                                                                                       Header.newBuilder()
                                                                                                             .setHeight(
                                                                                                             100)))
                                                                                        .build()));
        final String content = "Give me food or give me slack or kill me";
        Message tx = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(content)).build();
        var result = session.submit(tx, null);
        assertEquals(1, session.submitted());
        gate.countDown();
        assertEquals(content, result.get(1, TimeUnit.SECONDS));
        // submitted() decrements in a whenComplete callback that may not have run yet
        assertTrue(Utils.waitForCondition(2_000, 50, () -> session.submitted() == 0),
                   "submitted count should reach 0 after completion");
    }

    @Test
    public void invalidSubmissionIsNotKept() throws Exception {
        var session = session(_ -> SubmitResult.newBuilder().setResult(Result.INVALID_SUBMIT).build());
        assertNotKept(session, session.submit(TXN, null));
    }

    @Test
    public void submissionOutOfRetriesIsNotKept() throws Exception {
        var session = session(_ -> SubmitResult.newBuilder().setResult(Result.UNAVAILABLE).build());
        assertNotKept(session, session.submit(TXN, Duration.ofMillis(50)));
    }

    @Test
    public void cancelledSubmissionIsNotKept() throws Exception {
        var session = session(_ -> SubmitResult.newBuilder().setResult(Result.UNAVAILABLE).build());
        var result = session.submit(TXN, Duration.ofMinutes(1));
        assertEquals(1, session.submitted());
        result.cancel(true);
        assertNotKept(session, result);
    }

    /** The service may complete the transaction before it answers */
    @Test
    public void submissionCompletedAtOnceIsNotKept() throws Exception {
        var session = session(stx -> {
            stx.onCompletion().complete(null);
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        });
        session.submit(TXN, null).get(10, TimeUnit.SECONDS);
        assertEquals(0, session.submitted());
    }

    private static final Message TXN = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("txn")).build();

    private static void assertNotKept(Session session, CompletableFuture<?> result) {
        assertTrue(Utils.waitForCondition(10_000, 5, result::isCompletedExceptionally));
        assertTrue(Utils.waitForCondition(1_000, 5, () -> session.submitted() == 0), "still kept");
    }

    private static Session session(java.util.function.Function<SubmittedTransaction, SubmitResult> service)
    throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 3);
        var runtime = RuntimeParameters.newBuilder()
                                       .setContext(context)
                                       .setMember(new ControlledIdentifierMember(stereotomy.newIdentifier()))
                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                       .build();
        var session = new Session(Parameters.newBuilder().build(runtime), service,
                                  Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
        var view = Block.newBuilder().setHeader(Header.newBuilder().setHeight(100));
        session.setView(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT,
                                                 CertifiedBlock.newBuilder().setBlock(view).build()));
        return session;
    }

    @Test
    public void scalingTest() throws Exception {
        var exec = Executors.newVirtualThreadPerTaskExecutor();
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 3);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        Parameters params = Parameters.newBuilder()
                                      .build(Parameters.RuntimeParameters.newBuilder()
                                                              .setContext(context)
                                                              .setMember(new ControlledIdentifierMember(
                                                              stereotomy.newIdentifier()))
                                                              .setProcessor(Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                              .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                              .build());

        @SuppressWarnings("unchecked")
        Function<SubmittedTransaction, SubmitResult> service = stx -> {
            exec.execute(() -> {
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                }
                try {
                    stx.onCompletion()
                       .complete(ByteMessage.parseFrom(stx.transaction().getContent()).getContents().toStringUtf8());
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException(e);
                }
            });
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        };

        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        Timer latency = Timer.builder("Transaction latency")
                             .description("Transaction latency measurement")
                             .register(reg);

        Session session = new Session(params, service, scheduler);
        session.setView(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                        .setBlock(Block.newBuilder()
                                                                                                       .setHeader(
                                                                                                       Header.newBuilder()
                                                                                                             .setHeight(
                                                                                                             100)))
                                                                                        .build()));
        List<CompletableFuture<?>> futures = new ArrayList<>();
        IntStream.range(0, 10000).forEach(i -> {
            final var sample = Timer.start(reg);
            final String content = "Give me food or give me slack or kill me";
            Message tx = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(content)).build();
            CompletableFuture<Object> result;
            try {
                result = session.submit(tx, null).whenComplete((r, t) -> {
                    if (t != null) {
                        if (t instanceof CompletionException ce) {
                            reg.counter(t.getCause().getClass().getSimpleName()).increment();
                        } else {
                            reg.counter(t.getClass().getSimpleName()).increment();
                        }
                    } else {
                        sample.stop(latency);
                    }
                });
                futures.add(result);
            } catch (InvalidTransaction e) {
                e.printStackTrace();
            }
        });
        for (CompletableFuture<?> f : futures) {
            try {
                f.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof StatusRuntimeException sre) {

                }
            }
        }
        System.out.println();
        // Metrics reporting removed - use Micrometer exporters for production monitoring
    }

    /**
     * What retries mean today: any failure of an attempt, including a view change or a timeout after the committee has
     * accepted the transaction, submits the content again as a new transaction with a new nonce and a new hash. Both
     * can commit, and both can be dropped, so this is neither at-least-once nor at-most-once. CHOAM cannot tell the pair
     * from two intended submissions.
     */
    @Test
    public void aRetryAfterAViewChangeIsASecondTransaction() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);

        var result = session.submit(message("once"), 1, Duration.ofMinutes(1));
        assertEquals(1, accepted.size());
        session.setView(viewAt(101));

        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 2));
        var first = accepted.get(0);
        var second = accepted.get(1);
        assertEquals(first.transaction().getContent(), second.transaction().getContent());
        assertNotEquals(first.transaction().getNonce(), second.transaction().getNonce());
        assertNotEquals(first.hash(), second.hash());
        assertFalse(result.isDone());
        assertNull(session.complete(first.hash()), "the session no longer knows the first attempt");
    }

    @Test
    public void aRetryAfterATimeoutIsASecondTransaction() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var timeouts = new LinkedBlockingQueue<Callable<?>>();
        var session = acceptingSession(accepted, new ScheduledThreadPoolExecutor(1) {
            @Override
            public <V> ScheduledFuture<V> schedule(Callable<V> timeout, long delay, TimeUnit unit) {
                timeouts.add(timeout);
                return super.schedule(() -> null, delay, unit);
            }
        });

        var result = session.submit(message("once"), 1, Duration.ofMinutes(1));
        // the test fires the timeouts, one per attempt, and no clock does
        for (int attempt = 0; attempt < 2; attempt++) {
            var timeout = timeouts.poll(60, TimeUnit.SECONDS);
            assertNotNull(timeout, "no timeout for attempt: " + attempt);
            timeout.call();
        }
        var failure = assertThrows(ExecutionException.class, () -> result.get(60, TimeUnit.SECONDS));

        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertEquals(2, accepted.size());
        assertNotEquals(accepted.get(0).hash(), accepted.get(1).hash());
    }

    /** The member that a transaction is submitted to again may never answer, and the view has to change nevertheless */
    @Test
    @Timeout(60)
    public void aViewChangeDoesNotWaitForARetry() throws Exception {
        var answer = new CountDownLatch(1);
        var retried = new CountDownLatch(1);
        var submissions = new AtomicInteger();
        var session = session(stx -> {
            if (submissions.incrementAndGet() > 1) {
                retried.countDown();
                try {
                    answer.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        }, Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
        session.submit(message("once"), 1, Duration.ofMinutes(1));

        session.setView(viewAt(101)); // returns, though no one answers
        retried.await();
        answer.countDown();
    }

    /**
     * With no retries one submission is one transaction. A failed result does not say that the transaction will not
     * commit: the committee has it, and the session has forgotten it.
     */
    @Test
    public void withoutRetriesASubmissionIsOneTransaction() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);

        var result = session.submit(message("once"), 0, Duration.ofMinutes(1));
        session.setView(viewAt(101));

        assertThrows(CancellationException.class, () -> result.get(60, TimeUnit.SECONDS));
        assertEquals(1, accepted.size());
        assertNull(session.complete(accepted.getFirst().hash()));
    }

    /** a session whose committee accepts every transaction and never completes one */
    private Session acceptingSession(List<SubmittedTransaction> accepted) throws Exception {
        return acceptingSession(accepted, Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
    }

    private Session acceptingSession(List<SubmittedTransaction> accepted, ScheduledExecutorService scheduler)
    throws Exception {
        return session(stx -> {
            accepted.add(stx);
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        }, scheduler);
    }

    private Session session(Function<SubmittedTransaction, SubmitResult> service, ScheduledExecutorService scheduler)
    throws Exception {
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(member)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var session = new Session(params, service, scheduler);
        session.setView(viewAt(100));
        return session;
    }

    private Message message(String content) {
        return ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(content)).build();
    }

    private HashedCertifiedBlock viewAt(long height) {
        var block = Block.newBuilder().setHeader(Header.newBuilder().setHeight(height));
        return new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder().setBlock(block).build());
    }
}
