/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A bootstrap member that is alone in its view
 *
 * @author hal.hildebrand
 */
public class LoneMemberTest {
    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private       DynamicContext<Participant>      context;
    private       ExecutorService                  executor;
    private       Router                           comms;
    private       Router                           gateway;
    private       Verifiers                        verifiers;
    private       View                             view;

    @AfterEach
    public void after() {
        view.stop();
        comms.close(Duration.ofSeconds(1));
        gateway.close(Duration.ofSeconds(1));
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 7, 7, 7 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        for (int i = 0; i < 2; i++) {
            members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
        }
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var node = members.getFirst();
        comms = new LocalServer(UUID.randomUUID().toString(), node).router(ServerConnectionCache.newBuilder(),
                                                                           executor);
        gateway = new LocalServer(UUID.randomUUID().toString(), node).router(ServerConnectionCache.newBuilder(),
                                                                             executor);
        comms.start();
        gateway.start();
        context = DynamicContext.<Participant>newBuilder().setBias(3).setpByz(0.1).setCardinality(4).build();
        verifiers = Verifiers.from(kerl);
        view = new View(context, node, "0", EventValidation.NONE, verifiers, comms,
                        Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
    }

    /** The only observer counts towards the majority of its own join broadcast */
    @Test
    public void aLoneObserverAcknowledgesAJoin() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ViewManagement.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            start(Duration.ofMillis(10));
            var joiner = members.get(1);
            var note = Note.newBuilder()
                           .setEpoch(0)
                           .setCurrentView(view.currentView().toDigeste())
                           .setIdentifier(joiner.getIdentifier().getIdentifier().toIdent())
                           .setMask(ByteString.copyFrom(View.Node.createInitialMask(context).toByteArray()))
                           .setEndpoint("0")
                           .build();
            var join = Join.newBuilder()
                           .setView(view.currentView().toDigeste())
                           .setNote(SignedNote.newBuilder()
                                              .setNote(note)
                                              .setSignature(joiner.sign(note.toByteString()).toSig()))
                           .build();
            view.new Service().join(join, joiner.getId(), new StreamObserver<>() {
                @Override
                public void onCompleted() {
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onNext(JoinResponse value) {
                }
            }, System.nanoTime());

            assertTrue(Utils.waitForCondition(10_000, () -> logged(appender, "majority acknowledgment") > 0),
                       "the broadcast reported no outcome");
            assertEquals(0, logged(appender, "failed to get majority acknowledgment"));
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** Whoever asks for it: the member would leave its own view */
    @Test
    public void aMemberDoesNotShunItself() throws Exception {
        start(Duration.ofMillis(10));
        assertFalse(view.shun(members.getFirst().getId()).get(10, TimeUnit.SECONDS));
        assertTrue(view.getShunnedMembers().isEmpty());
        assertEquals(1, view.getContext().activeCount());
    }

    /** A view whose router has been closed has nobody to report, itself least of all */
    @Test
    public void aMemberDoesNotAccuseItself() throws Exception {
        start(Duration.ofMillis(5));
        awaitRounds(50);
        assertEquals(0, view.getNode().getAccusationCount(), "accused while its router was open");

        comms.close(Duration.ofSeconds(1));
        awaitRounds(50);

        assertEquals(0, view.getNode().getAccusationCount(), "accused after its router closed");
        assertTrue(view.getShunnedMembers().isEmpty(), "shunned: " + view.getShunnedMembers());
    }

    /** Whoever closes what the view reads and signs with has to know when nothing of it is at work any more */
    @Test
    public void whatItHasStartedCanBeWaitedFor() throws Exception {
        var told = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        view.register("slow", _ -> {
            told.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        start(Duration.ofMillis(1));
        assertTrue(told.await(30, TimeUnit.SECONDS));
        assertFalse(view.awaitTermination(Duration.ofMillis(50)), "it has not been stopped");
        view.stop();
        assertFalse(view.awaitTermination(Duration.ofMillis(200)), "the listener is still at work");
        go.countDown();
        assertTrue(view.awaitTermination(Duration.ofSeconds(30)));
        var round = view.currentRound();
        Thread.sleep(50);
        assertEquals(round, view.currentRound());
    }

    /** The seed does not answer, so the member waits to ask again */
    @Test
    public void aMemberThatIsJoiningEndsWithoutTheDelay() throws Exception {
        var joining = new View(context, members.getFirst(), "0", EventValidation.NONE, verifiers, comms,
                               Parameters.newBuilder().setRetryDelay(Duration.ofMinutes(2)).build(), gateway,
                               DigestAlgorithm.DEFAULT, null);
        var joined = new CompletableFuture<Void>();
        joining.start(joined, Duration.ofMillis(5),
                      List.of(new View.Seed(members.getLast().getIdentifier().getIdentifier(), "0")));
        Thread.sleep(1_000);
        assertFalse(joined.isDone());
        joining.stop();
        assertTrue(joining.awaitTermination(Duration.ofSeconds(20)));
        assertTrue(joined.isCompletedExceptionally());
    }

    private void awaitRounds(int rounds) {
        var target = view.currentRound() + rounds;
        assertTrue(Utils.waitForCondition(30_000, () -> view.currentRound() >= target),
                   "gossip is not running: " + view.currentRound());
    }

    private long logged(ListAppender<ILoggingEvent> appender, String text) {
        return new ArrayList<>(appender.list).stream().filter(e -> e.getFormattedMessage().contains(text)).count();
    }

    private void start(Duration gossip) throws InterruptedException {
        var started = new CountDownLatch(1);
        view.start(started::countDown, gossip, List.of());
        assertTrue(started.await(30, TimeUnit.SECONDS));
    }
}
