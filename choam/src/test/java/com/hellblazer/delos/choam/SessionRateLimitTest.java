/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.ExponentialBackoffPolicy;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A submission which the rate limiter refuses is submitted again, until it is accepted or its time runs out.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class SessionRateLimitTest {

    @Test
    public void rateLimitedSubmissionIsRetried() throws Exception {
        var first = new AtomicBoolean(true);
        var holding = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Function<SubmittedTransaction, SubmitResult> service = stx -> {
            if (first.compareAndSet(true, false)) {
                // holds the only permit of the limiter while it is inside the service
                holding.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            try {
                stx.onCompletion()
                   .complete(ByteMessage.parseFrom(stx.transaction().getContent()).getContents().toStringUtf8());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException(e);
            }
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        };
        var scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        var session = session(service, scheduler);
        try (var submitter = Executors.newVirtualThreadPerTaskExecutor()) {
            var held = submitter.submit(() -> session.<String>submit(message("held"), Duration.ofSeconds(20)));
            assertTrue(holding.await(10, TimeUnit.SECONDS));

            var limited = session.<String>submit(message("limited"), Duration.ofSeconds(20));
            assertFalse(limited.isDone(), "a rate limited submission was not kept for retry");

            release.countDown();
            assertEquals("limited", limited.get(20, TimeUnit.SECONDS));
            assertEquals("held", held.get(20, TimeUnit.SECONDS).get(20, TimeUnit.SECONDS));
            assertTrue(Utils.waitForCondition(2_000, 10, () -> session.submitted() == 0),
                       "finished transactions are still held as pending");
        } finally {
            release.countDown();
            scheduler.shutdownNow();
        }
    }

    /** A call that fails with something that nobody expects has ended as well. There is one permit */
    @Test
    public void aCallThatThrowsGivesItsPermitBack() throws Exception {
        var failing = new AtomicBoolean(true);
        Function<SubmittedTransaction, SubmitResult> service = stx -> {
            if (failing.getAndSet(false)) {
                throw new IllegalStateException("test");
            }
            try {
                stx.onCompletion()
                   .complete(ByteMessage.parseFrom(stx.transaction().getContent()).getContents().toStringUtf8());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException(e);
            }
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        };
        var scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        try {
            var session = session(service, scheduler);
            // offered again, which takes the permit once more
            assertEquals("failing",
                         session.<String>submit(message("failing"), Duration.ofSeconds(10)).get(10, TimeUnit.SECONDS));
            assertEquals("next", session.<String>submit(message("next"), Duration.ofSeconds(10)).get(10, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** The sender gets an Error at once, and the permit has to come back all the same */
    @Test
    public void anErrorGivesThePermitBack() throws Exception {
        var failing = new AtomicBoolean(true);
        Function<SubmittedTransaction, SubmitResult> service = stx -> {
            if (failing.getAndSet(false)) {
                throw new AssertionError("test");
            }
            try {
                stx.onCompletion()
                   .complete(ByteMessage.parseFrom(stx.transaction().getContent()).getContents().toStringUtf8());
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException(e);
            }
            return SubmitResult.newBuilder().setResult(Result.PUBLISHED).build();
        };
        var scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        try {
            var session = session(service, scheduler);
            assertThrows(AssertionError.class,
                         () -> session.<String>submit(message("failing"), Duration.ofMillis(100)));
            assertEquals("next", session.<String>submit(message("next"), Duration.ofSeconds(10)).get(10, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdownNow();
        }
    }

    /** With one permit, in a view */
    private static Session session(Function<SubmittedTransaction, SubmitResult> service,
                                   ScheduledExecutorService scheduler) throws Exception {
        var context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, Collections.emptyList(), 2);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var member = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        var limiter = new Parameters.LimiterBuilder().setInitialLimit(1)
                                                     .setMinLimit(1)
                                                     .setMaxLimit(1)
                                                     .setBacklogDuration(Duration.ofMillis(10));
        var params = Parameters.newBuilder()
                               .setTxnLimiterBuilder(limiter)
                               .setSubmitPolicy(ExponentialBackoffPolicy.newBuilder()
                                                                        .setInitialBackoff(Duration.ofMillis(20))
                                                                        .setMaxBackoff(Duration.ofMillis(100)))
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(member)
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        var session = new Session(params, service, scheduler);
        session.setView(new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                        .setBlock(Block.newBuilder()
                                                                                                       .setHeader(
                                                                                                       Header.newBuilder()
                                                                                                             .setHeight(
                                                                                                             100)))
                                                                                        .build()));
        return session;
    }

    private static ByteMessage message(String contents) {
        return ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(contents)).build();
    }
}
