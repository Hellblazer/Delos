/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.comm.BlockCertifierService;
import com.hellblazer.delos.choam.fsm.Driven;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Gone;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.UnitData;
import com.hellblazer.delos.choam.proto.Validate;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.TxDataSource;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.ethereal.ClosedLogException;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.LevelValues;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.joou.ULong;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A producer which has emitted the final block of its view takes no more transactions, and is stopped when its committee
 * is retired: its consensus, its gossip and its executor.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
public class ProducerStopTest {

    private static Object field(Object target, String name) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                // look in the superclass
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = ViewAssembly.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static long errors(ListAppender<ILoggingEvent> logged) {
        return List.copyOf(logged.list).stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    private static boolean running(Object component) throws Exception {
        return ((AtomicBoolean) field(component, "started")).get();
    }

    @Test
    public void stopAfterTheFinalBlock() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(i -> stereotomy.newIdentifier())
                               .map(ControlledIdentifierMember::new)
                               .map(Member.class::cast)
                               .toList();
        var self = (ControlledIdentifierMember) members.getFirst();
        var viewId = DigestAlgorithm.DEFAULT.getOrigin().prefix(2);
        Context<Member> context = new StaticContext<>(viewId, 0.2, members, 3);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        var scheduler = Executors.newScheduledThreadPool(2, Thread.ofVirtual().factory());
        var router = new LocalServer(UUID.randomUUID().toString(), self).router(ServerConnectionCache.newBuilder(),
                                                                                executor);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(50))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(50))
                                                              .setBatchInterval(Duration.ofMillis(10))
                                                              .build())
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(self)
                                                       .setCommunications(router)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var pendingViews = new PendingViews(ImmutablePendingViews.EMPTY.add(viewId, context));
        var validators = members.stream().collect(Collectors.toMap(m -> m, m -> (Verifier) m));
        Answer<Object> blocks = call -> Block.class.equals(call.getMethod().getReturnType()) && call.getArgument(
        0) instanceof ULong height ? Block.newBuilder()
                                          .setHeader(Header.newBuilder().setHeight(height.longValue()))
                                          .build() : null;
        var chain = mock(BlockProducer.class, blocks);
        var view = new ViewContext(context, params, () -> pendingViews, self, validators, chain);
        var last = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                   .setBlock(Block.newBuilder()
                                                                                                  .setReconfigure(
                                                                                                  Reconfigure.newBuilder()
                                                                                                             .setCheckpointTarget(
                                                                                                             1)))
                                                                                   .build());
        var values = LevelValues.unproven(DigestAlgorithm.DEFAULT);
        var producer = new Producer(viewId.prefix(3), view, last, last, "producer stop", scheduler, _ -> true, values);
        assertSame(values, ((Config) field(field(field(producer, "consensusOracle"), "ethereal"), "config")).levelValues());
        var oracle = field(producer, "consensusOracle");
        var ethereal = field(oracle, "ethereal");
        var gossip = field(oracle, "gossip");
        var serialize = (ExecutorService) field(producer, "serialize");
        try {
            router.start();
            producer.start();
            assertTrue(Utils.waitForCondition(10_000, 20, () -> {
                try {
                    return running(ethereal) && running(gossip);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }), "consensus did not start");

            // a malformed signature is left out by itself, whether this member has made the block or not
            var make = Producer.class.getDeclaredMethod("create", List.class, boolean.class);
            make.setAccessible(true);
            var produced = new HashedBlock[1];
            var signatures = (BlockCertifierService) field(producer, "signatures");
            var second = members.get(1).getId();
            serialize.submit(() -> {
                var unknown = Digeste.newBuilder().setType(99);
                signatures.certify(Validations.newBuilder().addValidations(Validate.newBuilder().setHash(unknown)).build(),
                                   second);
                var transaction = Transaction.newBuilder()
                                             .setView(last.hash.toDigeste())
                                             .setContent(ByteString.copyFromUtf8("one"));
                make.invoke(producer, List.of(UnitData.newBuilder()
                                                      .addTransactions(transaction)
                                                      .build()
                                                      .toByteString()), false);
                @SuppressWarnings("unchecked") var previous = (AtomicReference<HashedBlock>) field(producer,
                                                                                                  "previousBlock");
                produced[0] = previous.get();
                var malformed = Validate.newBuilder()
                                        .setHash(produced[0].hash.toDigeste())
                                        .setWitness(Certification.newBuilder()
                                                                 .setId(second.toDigeste())
                                                                 .setSignature(Sig.newBuilder().setCode(99)));
                signatures.certify(Validations.newBuilder().addValidations(malformed).build(), second);
                // of the block after it, which this member has not made
                var next = new HashedBlock(DigestAlgorithm.DEFAULT, Block.newBuilder()
                                                                         .setHeader(Header.newBuilder().setHeight(2))
                                                                         .build());
                signatures.certify(
                Validations.newBuilder().addValidations(malformed.setHash(next.hash.toDigeste())).build(), second);
                make.invoke(producer, List.of(UnitData.newBuilder()
                                                      .addTransactions(transaction.setNonce(1))
                                                      .build()
                                                      .toByteString()), false);
                produced[0] = previous.get();
                return null;
            }).get(10, TimeUnit.SECONDS);
            assertEquals(2, produced[0].height().longValue(), "a block is lost to a malformed signature");

            // The units of an epoch have been made. What is submitted then waits for the next one, unless that is the last of
            // the view, which carries none. It is once the keys of the next committee are settled
            var maxEpoch = (int) field(producer, "maxEpoch");
            var units = (TxDataSource) field(producer, "ds");
            var newEpoch = Producer.class.getDeclaredMethod("newEpoch", Integer.class);
            newEpoch.setAccessible(true);
            var late = Transaction.newBuilder().setView(last.hash.toDigeste());
            var assembled = (AtomicBoolean) field(producer, "assembled");
            for (var epoch : List.of(maxEpoch - 2, maxEpoch - 1, maxEpoch)) {
                assembled.set(epoch == maxEpoch);
                newEpoch.invoke(producer, epoch);
                serialize.submit(() -> null).get(10, TimeUnit.SECONDS);
                for (int i = 0; i < params.producer().ethereal().getEpochLength(); i++) {
                    units.getData();
                }
                assertEquals(epoch < maxEpoch ? SubmitResult.Result.PUBLISHED : SubmitResult.Result.BUFFER_FULL,
                             producer.submit(late.setNonce(epoch).build()).getResult(), "epoch: " + epoch);
            }

            // It goes on only to draw for the next view, and does not rest then
            var changing = Producer.class.getDeclaredMethod("isChangingViews");
            changing.setAccessible(true);
            assertEquals(true, changing.invoke(producer));
            ((AtomicInteger) field(producer, "epoch")).set(maxEpoch - 1);
            assertEquals(false, changing.invoke(producer));

            // The next committee can be given up until there is a draw, and is not settled then
            var canChooseAgain = Producer.class.getDeclaredMethod("canChooseAgain");
            canChooseAgain.setAccessible(true);
            ((ViewAssembly) field(producer, "assembly")).givenUp();
            assertFalse(assembled.get());
            assertEquals(true, changing.invoke(producer));
            assembled.set(true);
            assertEquals(true, canChooseAgain.invoke(producer));
            var drawn = Producer.class.getDeclaredMethod("drawn", Integer.class, Supplier.class);
            drawn.setAccessible(true);
            drawn.invoke(producer, maxEpoch, (Supplier<Digest>) () -> DigestAlgorithm.DEFAULT.digest("a draw"));
            serialize.submit(() -> null).get(10, TimeUnit.SECONDS);
            assertEquals(false, canChooseAgain.invoke(producer));

            // drive the producer to the end of its view, as its consensus does
            var transitions = (Driven.Transitions) field(producer, "transitions");
            var finalBlock = (FinalBlock) field(producer, "finalBlock");
            var create = Producer.class.getDeclaredMethod("create", List.class, boolean.class);
            create.setAccessible(true);
            serialize.submit(() -> {
                transitions.assembled();
                transitions.viewComplete();
                finalBlock.lastEpochBegins();
                create.invoke(producer, List.of(), true);
                return null;
            }).get(10, TimeUnit.SECONDS);

            // A chosen member that is found gone now is seated all the same
            var assembly = (ViewAssembly) field(producer, "assembly");
            var chosen = members.stream().map(Member::getId).collect(Collectors.toSet());
            set(assembly, "selected", new ViewAssembly.Vue(viewId, chosen, 3));
            set(assembly, "electing", false);
            var gone = (GoneMembers) field(assembly, "members");
            var list = Gone.newBuilder().setNumber(1).addGone(second.toDigeste()).build();
            serialize.submit(() -> List.of(0, 2).forEach(i -> gone.said(members.get(i).getId(), list)))
                     .get(10, TimeUnit.SECONDS);
            newEpoch.invoke(producer, maxEpoch + 1);
            serialize.submit(() -> null).get(10, TimeUnit.SECONDS);
            assertEquals(Set.of(second), gone.gone());
            assertTrue(assembled.get(), "another committee is chosen after the draw");

            assertEquals(SubmitResult.Result.NO_COMMITTEE,
                         producer.submit(Transaction.getDefaultInstance()).getResult());

            // slower members may still need this one to finish the view
            assertTrue(running(gossip), "gossip stopped with the last block");
            assertTrue(running(ethereal), "consensus stopped with the last block");

            // what is still queued finds the log of the view closed, which is no failure then
            var inSequence = Producer.class.getDeclaredMethod("inSequence", Runnable.class);
            inSequence.setAccessible(true);
            var logger = (Logger) LoggerFactory.getLogger(Producer.class);
            var logged = new ListAppender<ILoggingEvent>();
            logged.start();
            logger.addAppender(logged);
            Runnable closed = () -> {
                throw new ClosedLogException(Path.of("log"));
            };
            var release = new CountDownLatch(1);
            try {
                inSequence.invoke(producer, closed);
                serialize.submit(() -> null).get(10, TimeUnit.SECONDS);
                assertEquals(1, errors(logged), "a log that fails while the view goes on is not told");
                serialize.submit(() -> release.await(10, TimeUnit.SECONDS));
                inSequence.invoke(producer, closed);
                inSequence.invoke(producer, (Runnable) () -> {
                    throw new UncheckedIOException(new IOException("no room"));
                });

                producer.stop(); // the committee is retired

                release.countDown();
                assertTrue(serialize.awaitTermination(10, TimeUnit.SECONDS));
                assertEquals(2, errors(logged), "a log closed with its view is told as a failure, or one that failed is not");
            } finally {
                release.countDown();
                logger.detachAppender(logged);
            }

            assertFalse(running(gossip), "gossip still running");
            assertFalse(running(ethereal), "consensus still running");
            assertTrue(serialize.isShutdown(), "serialize executor still running");

            // consensus can be about to tell of an epoch when it is stopped, as when it starts from what it had stored
            for (var told : List.of("newEpoch", "epochOpened")) {
                var tell = Producer.class.getDeclaredMethod(told, Integer.class);
                tell.setAccessible(true);
                assertDoesNotThrow(() -> tell.invoke(producer, 1));
            }

            // what was still going on in it then fails, and the member goes on with the next one
            var driven = Class.forName(Producer.class.getName() + "$DriveIn").getDeclaredConstructor(Producer.class);
            driven.setAccessible(true);
            ((Driven) driven.newInstance(producer)).fail();
            verify(chain, never()).onFailure();
        } finally {
            producer.stop();
            router.close(Duration.ofSeconds(0));
            scheduler.shutdownNow();
            executor.shutdownNow();
        }
    }
}
