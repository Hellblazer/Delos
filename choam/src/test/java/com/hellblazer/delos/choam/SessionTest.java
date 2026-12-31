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
import com.hellblazer.delos.choam.support.ExponentialBackoffPolicy;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.choam.support.TransactionFailed;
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
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;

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
        var refusals = new AtomicInteger();
        var session = session(stx -> refusedBy("member " + refusals.incrementAndGet(), stx));
        assertNotKept(session, session.submit(TXN, null));
    }

    /** With the default pauses. The members of a new committee do not all begin at once, and until then they refuse */
    @Test
    public void aRefusedTransactionIsOfferedAgainSoon() throws Exception {
        var clock = new Clockless();
        var session = session(_ -> SubmitResult.newBuilder().setResult(Result.NO_COMMITTEE).build(), clock,
                              new Parameters.LimiterBuilder(), Parameters.newBuilder().getSubmitPolicy());
        session.submit(TXN, Duration.ofMinutes(1));

        var waited = Duration.ZERO;
        var offers = 0;
        while (waited.toMillis() < 100) {
            waited = waited.plus(refusedAgain(clock));
            offers++;
        }
        assertTrue(waited.toMillis() < 200, "a committee there after 100 ms is asked after: " + waited);

        // but members that go on refusing are left in peace
        var pause = Duration.ZERO;
        while (offers++ < 10) {
            pause = refusedAgain(clock);
        }
        assertTrue(pause.toMillis() > 1_000, "still asked after: " + pause);
        session.cancelAll();
    }

    /** @return the pause before the offer that was made now */
    private static Duration refusedAgain(Clockless clock) throws Exception {
        var next = clock.nextBackoff();
        next.getValue().call();
        return next.getKey();
    }

    /** One member can be faulty, and it can be asked any number of times */
    @Test
    public void aRefusalByOneMemberDoesNotEndTheSubmission() throws Exception {
        var refusals = new AtomicInteger();
        var session = session(stx -> {
            refusals.incrementAndGet();
            return refusedBy("the same", stx);
        });
        var result = session.submit(TXN, Duration.ofMinutes(1));
        assertTrue(Utils.waitForCondition(60_000, 5, () -> refusals.get() > 3));
        assertFalse(result.isDone());
        session.cancelAll();
    }

    /** The answer of a member that took the transaction can be lost. Only if none may have it, the submission has failed */
    @Test
    public void theTimeoutSaysWhetherAMemberMayHaveTheTransaction() throws Exception {
        assertTimesOutWith(TimeoutException.class, SessionTest::answerLost);
        assertTimesOutWith(TimeoutException.class, _ -> SubmitResult.newBuilder().setResult(Result.PUBLISHED).build());
        // a member that is halted, behind or in another view says that it is unavailable
        for (var answer : List.of(Result.UNAVAILABLE, Result.NO_COMMITTEE, Result.BUFFER_FULL)) {
            var message = assertTimesOutWith(TransactionFailed.class,
                                             _ -> SubmitResult.newBuilder().setResult(answer).build());
            assertTrue(message.endsWith("the last answer: " + answer), message);
        }
        // one lost answer is enough, whatever others say after it
        var offers = new AtomicInteger();
        assertTimesOutWith(TimeoutException.class, stx -> offers.incrementAndGet() == 1
                                                          ? answerLost(stx)
                                                          : SubmitResult.newBuilder()
                                                                        .setResult(Result.UNAVAILABLE)
                                                                        .build(), Duration.ofSeconds(3));
        assertTrue(offers.get() > 1);
    }

    /** The sender gets a result to wait for, not the exception, as the transaction is offered again */
    @Test
    public void aCallThatThrowsIsOneWithoutAnAnswer() throws Exception {
        var failing = session(_ -> {
            throw new IllegalStateException("on purpose");
        }).submit(TXN, Duration.ofSeconds(3));
        var failure = assertThrows(ExecutionException.class, () -> failing.get(60, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertEquals("on purpose", failure.getCause().getCause().getMessage());

        var offers = new AtomicInteger();
        var session = session(stx -> {
            if (offers.incrementAndGet() < 3) {
                throw new IllegalStateException("on purpose");
            }
            stx.onCompletion().complete(null);
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        });
        session.submit(TXN, Duration.ofMinutes(1)).get(60, TimeUnit.SECONDS);
        assertEquals(3, offers.get());
        assertTrue(Utils.waitForCondition(2_000, 5, () -> session.submitted() == 0));
    }

    private String assertTimesOutWith(Class<? extends Exception> expected,
                                      Function<SubmittedTransaction, SubmitResult> service) throws Exception {
        return assertTimesOutWith(expected, service, Duration.ofMillis(50));
    }

    private String assertTimesOutWith(Class<? extends Exception> expected,
                                      Function<SubmittedTransaction, SubmitResult> service, Duration timeout)
    throws Exception {
        var result = session(service).submit(TXN, timeout);
        var failure = assertThrows(ExecutionException.class, () -> result.get(60, TimeUnit.SECONDS));
        assertInstanceOf(expected, failure.getCause());
        return failure.getCause().getMessage();
    }

    private static SubmitResult answerLost(SubmittedTransaction stx) {
        stx.answerLost().set(true);
        return SubmitResult.newBuilder().setResult(Result.UNAVAILABLE).build();
    }

    private static SubmitResult refusedBy(String member, SubmittedTransaction stx) {
        stx.refusedBy().add(DigestAlgorithm.DEFAULT.digest(member));
        return SubmitResult.newBuilder().setResult(Result.INVALID_SUBMIT).build();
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
     * A member that takes up a view without the blocks before it cannot tell whether the transaction was executed. So the
     * submission is cancelled, and a retry submits the content as another transaction. Both may be executed.
     */
    @Test
    public void aRetryAfterAGapIsASecondTransaction() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);

        var result = session.submit(message("once"), 1, Duration.ofMinutes(1));
        assertEquals(1, accepted.size());
        session.setView(viewAt(101));

        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 2));
        var first = accepted.get(0);
        var second = accepted.get(1);
        assertEquals(first.transaction().getContent(), second.transaction().getContent());
        assertNotEquals(first.hash(), second.hash());
        assertFalse(result.isDone());
        assertNull(session.complete(first.hash()), "the session no longer knows the first attempt");
    }

    @Test
    public void aRetryAfterATimeoutIsASecondTransaction() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var clock = new Clockless();
        var session = acceptingSession(accepted, clock);

        var result = session.submit(message("once"), 1, Duration.ofMinutes(1));
        clock.fire(Duration.ofMinutes(1));
        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 2));
        clock.fire(Duration.ofMinutes(1));
        var failure = assertThrows(ExecutionException.class, () -> result.get(60, TimeUnit.SECONDS));

        assertInstanceOf(TimeoutException.class, failure.getCause());
        assertEquals(2, accepted.size());
        assertNotEquals(accepted.get(0).hash(), accepted.get(1).hash());
    }

    /** A member that took a transaction may have stopped since, or not get it ordered */
    @Test
    public void aTransactionWithoutAResultIsOfferedAgain() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var clock = new Clockless();
        var session = acceptingSession(accepted, clock);

        var result = session.submit(message("once"), Duration.ofMinutes(1));
        clock.fire(Session.OFFER_AGAIN);
        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 2));
        clock.fire(Session.OFFER_AGAIN.multipliedBy(2));
        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 3));

        assertEquals(1, accepted.stream().map(SubmittedTransaction::transaction).distinct().count());
        assertEquals(1, session.submitted());

        // the block with it is here, and what it comes to follows
        assertSame(result, session.complete(accepted.getFirst().hash()).onCompletion());
        clock.fire(Session.OFFER_AGAIN.multipliedBy(4));
        session.enter(viewAt(101));
        session.carryOver();
        assertFalse(Utils.waitForCondition(500, 5, () -> accepted.size() > 3), "offered while it is executed");
    }

    /** Members refuse while the view changes. The one that takes the transaction then may stop as any other */
    @Test
    public void refusalsDoNotPutOffTheNextOffer() throws Exception {
        var offers = new AtomicInteger();
        var clock = new Clockless();
        var session = session(_ -> SubmitResult.newBuilder()
                                               .setResult(offers.incrementAndGet() < 7 ? Result.NO_COMMITTEE
                                                                                       : Result.PUBLISHED)
                                               .build(), clock);
        session.submit(message("once"), Duration.ofMinutes(1));
        for (int i = 2; i <= 7; i++) {
            clock.fireBackoff();
            int expected = i;
            assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.get() == expected));
        }
        for (int i = 0; i < 6; i++) {
            clock.drop(Session.OFFER_AGAIN); // was cancelled when the member refused
        }
        clock.fire(Session.OFFER_AGAIN);
        assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.get() == 8));
    }

    /** What the members of a view refused as it ended says nothing about those of the next, who may only not be there yet */
    @Test
    public void refusalsInOneViewDoNotPutOffTheOffersInTheNext() throws Exception {
        var offers = new AtomicInteger();
        var clock = new Clockless();
        var session = session(_ -> {
            offers.incrementAndGet();
            return SubmitResult.newBuilder().setResult(Result.BUFFER_FULL).build();
        }, clock);
        session.submit(message("once"), Duration.ofMinutes(1));
        for (int i = 0; i < 6; i++) {
            clock.fireBackoff();
        }
        var before = clock.nextBackoff().getKey();
        assertTrue(before.toMillis() > 1_000, "waits: " + before);
        assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.get() == 7));

        session.enter(viewAt(101));
        session.carryOver();
        var after = clock.nextBackoff().getKey();
        assertEquals(8, offers.get());
        assertTrue(after.toMillis() <= 600, "waits: " + after);
    }

    /** They were asked before the view changed, and their answers come after it */
    @Test
    public void lateRefusalsDoNotPutOffTheOffersInTheNextView() throws Exception {
        var asking = new CopyOnWriteArrayList<Thread>();
        var late = new CountDownLatch(1);
        var current = new CountDownLatch(1);
        var clock = new Clockless();
        var session = session(_ -> {
            asking.add(Thread.currentThread());
            try {
                (asking.size() <= 4 ? late : current).await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return SubmitResult.newBuilder().setResult(Result.BUFFER_FULL).build();
        }, clock);
        Thread.startVirtualThread(() -> {
            try {
                session.submit(message("once"), Duration.ofMinutes(1));
            } catch (InvalidTransaction e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(Utils.waitForCondition(60_000, 5, () -> asking.size() == 1));
        for (int i = 0; i < 3; i++) {
            int expected = i + 2;
            clock.fire(Session.OFFER_AGAIN.multipliedBy(1L << i));
            assertTrue(Utils.waitForCondition(60_000, 5, () -> asking.size() == expected));
        }

        session.enter(viewAt(101));
        Thread.startVirtualThread(session::carryOver);
        assertTrue(Utils.waitForCondition(60_000, 5, () -> asking.size() == 5));
        late.countDown();
        for (var each : asking.subList(0, 4)) {
            assertTrue(each.join(Duration.ofMinutes(1)));
        }
        current.countDown();
        var pause = clock.nextBackoff().getKey();
        assertTrue(pause.toMillis() <= 600, "waits: " + pause);
    }

    /** However long the submission has */
    @Test
    public void theTimeBetweenOffersIsLimited() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var clock = new Clockless();
        acceptingSession(accepted, clock).submit(message("once"), Duration.ofDays(1));
        for (int i = 1; i <= 80; i++) {
            var pause = Session.OFFER_AGAIN.multipliedBy(1L << Math.min(i - 1, 3));
            clock.fire(pause);
            int expected = i + 1;
            assertTrue(Utils.waitForCondition(60_000, 1, () -> accepted.size() == expected));
        }
        assertEquals(Session.OFFER_AGAIN_MAX, Session.OFFER_AGAIN.multipliedBy(8));
    }

    /** One member took the transaction, so it may be executed. That another refuses it does not make the submission fail */
    @Test
    public void aRefusalDoesNotEndWhatAnotherMemberTook() throws Exception {
        for (var isLost : List.of(false, true)) {
            var offers = new AtomicInteger();
            var session = session(stx -> offers.incrementAndGet() == 1
                                         ? isLost ? answerLost(stx)
                                                  : SubmitResult.newBuilder().setResult(Result.PUBLISHED).build()
                                         : refusedBy("member " + offers.get(), stx),
                                  Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
            var result = session.submit(message("once"), Duration.ofMinutes(1));
            assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.get() > 2));
            assertFalse(result.isDone());
            session.cancelAll();
        }
    }

    /** The call of a member that is cut off can take longer than the submission has */
    @Test
    public void aMemberThatDoesNotAnswerIsNotWaitedFor() throws Exception {
        var offers = new CopyOnWriteArrayList<SubmittedTransaction>();
        var answer = new CountDownLatch(1);
        var clock = new Clockless();
        var session = session(stx -> {
            offers.add(stx);
            if (offers.size() > 1) {
                return refusedBy("member " + offers.size(), stx);
            }
            try {
                answer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return answerLost(stx);
        }, clock);
        var submitted = new AtomicReference<CompletableFuture<Object>>();
        var submitter = Thread.ofVirtual().start(() -> {
            try {
                submitted.set(session.submit(message("once"), Duration.ofMinutes(1)));
            } catch (InvalidTransaction e) {
                throw new IllegalStateException(e);
            }
        });
        clock.fire(Session.OFFER_AGAIN);
        assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.size() == 2));
        assertSame(offers.get(0), offers.get(1));
        assertFalse(Utils.waitForCondition(300, 5, () -> session.submitted() == 0), "the first may have taken it");
        answer.countDown();
        submitter.join();
        assertFalse(submitted.get().isDone());
    }

    /** The first member asked is cut off, and the next one takes the transaction. Its result is there long before */
    @Test
    public void theSenderDoesNotWaitForAMemberThatDoesNotAnswer() throws Exception {
        var asked = new AtomicInteger();
        var answer = new CountDownLatch(1);
        var session = session(stx -> {
            if (asked.incrementAndGet() > 1) {
                stx.onCompletion().complete(null);
                return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
            }
            try {
                answer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return answerLost(stx);
        });
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(30),
                                      () -> session.submit(message("once"), Duration.ofMinutes(1))
                                                   .get(20, TimeUnit.SECONDS));
            assertEquals(2, asked.get());
        } finally {
            answer.countDown();
        }
    }

    /** The member that was asked in the last view answers when the content is submitted in the next */
    @Test
    public void aLateRefusalDoesNotEndTheSubmissionInTheNextView() throws Exception {
        var offers = new AtomicInteger();
        var asked = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        var session = session(stx -> {
            if (offers.incrementAndGet() > 1) {
                return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
            }
            asked.countDown();
            try {
                answer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            refusedBy("one", stx);
            return refusedBy("another", stx);
        }, Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
        var submitted = new AtomicReference<CompletableFuture<Object>>();
        var submitter = Thread.ofVirtual().start(() -> {
            try {
                submitted.set(session.submit(message("once"), Duration.ofMinutes(1)));
            } catch (InvalidTransaction e) {
                throw new IllegalStateException(e);
            }
        });
        asked.await();
        session.enter(viewAt(101));
        session.carryOver();
        assertTrue(Utils.waitForCondition(60_000, 5, () -> offers.get() == 2));
        answer.countDown();
        submitter.join();
        assertFalse(submitted.get().isDone());
        assertEquals(1, session.submitted());
    }

    /** The executor may never answer once this member has stopped */
    @Test
    public void whatIsBeingExecutedEndsWithTheSession() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);
        var result = session.submit(message("once"), Duration.ofMinutes(1));
        session.complete(accepted.getFirst().hash());
        session.cancelAll();
        assertTrue(result.isCancelled());
    }

    /** The committee of another view does not take the transaction, so the content can be submitted again */
    @Test
    public void whatAViewDidNotExecuteIsSubmittedInTheNext() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);

        var result = session.submit(message("once"), Duration.ofMinutes(1));
        session.enter(viewAt(101));
        session.carryOver();
        assertTrue(Utils.waitForCondition(60_000, 5, () -> accepted.size() == 2));

        var first = accepted.get(0).transaction();
        var second = accepted.get(1).transaction();
        assertEquals(viewAt(100).hash.toDigeste(), first.getView());
        assertEquals(viewAt(101).hash.toDigeste(), second.getView());
        assertEquals(first.getContent(), second.getContent());
        assertNotEquals(first.getNonce(), second.getNonce());
        assertNull(session.complete(accepted.get(0).hash()));
        assertEquals(1, session.submitted());
        assertSame(result, session.complete(accepted.get(1).hash()).onCompletion());
        assertFalse(result.isDone());
    }

    @Test
    public void aStoppedSessionSubmitsNothingMore() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        var session = acceptingSession(accepted);

        var result = session.submit(message("once"), 5, Duration.ofMinutes(1));
        session.cancelAll();

        assertThrows(ExecutionException.class, () -> result.get(60, TimeUnit.SECONDS));
        assertTrue(session.submit(message("another"), Duration.ofMinutes(1)).isCancelled());
        assertEquals(1, accepted.size());
        assertEquals(0, session.submitted());
    }

    /** The nonces of a member that starts again in a view are not to be those from before */
    @Test
    public void sessionsBeginWithDifferentNonces() throws Exception {
        var accepted = new CopyOnWriteArrayList<SubmittedTransaction>();
        for (int i = 0; i < 3; i++) {
            acceptingSession(accepted).submit(message("once"), Duration.ofMinutes(1));
        }
        assertTrue(accepted.stream().map(SubmittedTransaction::hash).distinct().count() > 1);
    }

    /** Runs what is scheduled when the test says so, and not before */
    private static class Clockless extends ScheduledThreadPoolExecutor {
        private final Map<Duration, BlockingQueue<Callable<?>>> scheduled = new ConcurrentHashMap<>();

        private Clockless() {
            super(1);
        }

        @Override
        public <V> ScheduledFuture<V> schedule(Callable<V> action, long delay, TimeUnit unit) {
            queue(Duration.of(delay, unit.toChronoUnit())).add(action);
            return super.schedule(() -> null, delay, unit);
        }

        private void fire(Duration delay) throws Exception {
            var action = queue(delay).poll(60, TimeUnit.SECONDS);
            assertNotNull(action, "nothing is scheduled after: " + delay);
            action.call();
        }

        private void drop(Duration delay) {
            assertNotNull(queue(delay).poll());
        }

        /** Runs the next offer after a refusal. Those have odd delays, which are not known here */
        private void fireBackoff() throws Exception {
            nextBackoff().getValue().call();
        }

        /** Takes the next offer after a refusal, with its delay */
        private Map.Entry<Duration, Callable<?>> nextBackoff() throws Exception {
            var offers = Stream.of(1, 2, 4, 8).map(Session.OFFER_AGAIN::multipliedBy).toList(); // without a refusal
            var next = new AtomicReference<Map.Entry<Duration, Callable<?>>>();
            assertTrue(Utils.waitForCondition(60_000, 5, () -> {
                for (var each : scheduled.entrySet()) {
                    if (!offers.contains(each.getKey()) && !each.getKey().equals(Duration.ofMinutes(1))) {
                        var action = each.getValue().poll();
                        if (action != null) {
                            next.set(Map.entry(each.getKey(), action));
                            return true;
                        }
                    }
                }
                return false;
            }), "nothing is scheduled after a refusal");
            return next.get();
        }

        private BlockingQueue<Callable<?>> queue(Duration delay) {
            return scheduled.computeIfAbsent(delay, _ -> new LinkedBlockingQueue<>());
        }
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

    /** The limiter can hold an offer for longer than the submission lasts. The sender knows by then that no member has it */
    @Test
    @Timeout(60)
    public void aFailedSubmissionIsNotOffered() throws Exception {
        var asked = new CopyOnWriteArrayList<String>();
        var asking = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        var scheduler = new Clockless();
        var one = new Parameters.LimiterBuilder().setInitialLimit(1).setMinLimit(1).setMaxLimit(1)
                                                 .setBacklogDuration(Duration.ofMinutes(1));
        var session = session(stx -> {
            asked.add(stx.transaction().getContent().toStringUtf8());
            asking.countDown();
            try {
                answer.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        }, scheduler, one);
        var first = Thread.ofPlatform().start(() -> submit(session, "first", Duration.ofMinutes(2)));
        asking.await();
        var result = new AtomicReference<CompletableFuture<?>>();
        var second = Thread.ofPlatform().start(() -> result.set(submit(session, "second", Duration.ofMinutes(3))));
        assertTrue(Utils.waitForCondition(30_000, 5, () -> second.getState() == Thread.State.TIMED_WAITING));

        scheduler.fire(Duration.ofMinutes(3));
        assertTrue(Utils.waitForCondition(30_000, 5, () -> session.submitted() == 1)); // it runs on another thread
        answer.countDown();
        first.join();
        second.join();

        var failure = assertThrows(ExecutionException.class, () -> result.get().get(10, TimeUnit.SECONDS));
        assertInstanceOf(TransactionFailed.class, failure.getCause());
        assertEquals(1, asked.size(), () -> "asked for: " + asked);
    }

    private CompletableFuture<?> submit(Session session, String content, Duration timeout) {
        try {
            return session.submit(message(content), timeout);
        } catch (InvalidTransaction e) {
            throw new IllegalStateException(e);
        }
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
        return session(service, scheduler, new Parameters.LimiterBuilder());
    }

    private Session session(Function<SubmittedTransaction, SubmitResult> service, ScheduledExecutorService scheduler,
                            Parameters.LimiterBuilder limiter) throws Exception {
        // up to 2.4 s, so that Clockless never takes a pause for OFFER_AGAIN
        return session(service, scheduler, limiter, ExponentialBackoffPolicy.newBuilder()
                                                                            .setInitialBackoff(Duration.ofMillis(500))
                                                                            .setMaxBackoff(Duration.ofSeconds(2)));
    }

    private Session session(Function<SubmittedTransaction, SubmitResult> service, ScheduledExecutorService scheduler,
                            Parameters.LimiterBuilder limiter, ExponentialBackoffPolicy.Builder pauses)
    throws Exception {
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var params = Parameters.newBuilder()
                               .setTxnLimiterBuilder(limiter)
                               .setSubmitPolicy(pauses)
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
