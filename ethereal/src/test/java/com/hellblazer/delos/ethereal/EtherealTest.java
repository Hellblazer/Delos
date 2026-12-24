/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.ethereal.memberships.comm.MicrometerEtherealMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.messaging.proto.ByteMessage;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Entropy;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author hal.hildebrand
 */
public class EtherealTest {

    private final static long    DELAY_MS;
    private static final int     EPOCH_LENGTH = 30;
    private static final boolean IS_CI;
    private static final boolean LARGE_TESTS;
    private static final int     NPROC;
    private static final int     NUM_EPOCHS   = 3;

    static {
        IS_CI = Boolean.parseBoolean(System.getenv().getOrDefault("CI", "false"));
        LARGE_TESTS = Boolean.getBoolean("large_tests");
        DELAY_MS = 5;
        NPROC = LARGE_TESTS ? 7 : 4;
    }

    @Test
    public void context() throws Exception {
        one(0);
    }

    @Test
    public void lots() throws Exception {
        if (!LARGE_TESTS) {
            return;
        }
        for (int i = 0; i < 10; i++) {
            System.out.println("Iteration: " + i);
            one(i);
            System.out.println();
        }
    }

    @Test
    public void unbounded() throws NoSuchAlgorithmException, InterruptedException, InvalidProtocolBufferException {
        final var gossipPeriod = Duration.ofMillis(5);

        var registry = new SimpleMeterRegistry();

        CountDownLatch finished = new CountDownLatch((short) NPROC);

        List<Ethereal> controllers = new ArrayList<>();
        List<DataSource> dataSources = new ArrayList<>();
        List<ChRbcGossip> gossipers = new ArrayList<>();
        List<Router> comms = new ArrayList<>();

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        List<Member> members = IntStream.range(0, (short) NPROC)
                                        .mapToObj(i -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();
        DynamicContext<Member> context = DynamicContext.newBuilder()
                                                       .setBias(3)
                                                       .setpByz(0.1)
                                                       .setId(DigestAlgorithm.DEFAULT.getOrigin())
                                                       .build();
        context.activate(members);
        var metrics = new MicrometerEtherealMetrics(context.getId(), "test", registry);
        var builder = Config.newBuilder().setnProc((short) NPROC).setNumberOfEpochs(-1).setEpochLength(EPOCH_LENGTH);

        List<List<List<ByteString>>> produced = new ArrayList<>();
        for (int i = 0; i < (short) NPROC; i++) {
            produced.add(new CopyOnWriteArrayList<>());
        }

        final var prefix = UUID.randomUUID().toString();
        int maxSize = 1024 * 1024;
        var expectedEpochs = NUM_EPOCHS + 1;
        // Create verifiers array from members for signature validation
        var verifiers = members.stream().map(m -> (com.hellblazer.delos.cryptography.Verifier) m).toArray(
        com.hellblazer.delos.cryptography.Verifier[]::new);
        var epochCountDown = new CountDownLatch(NPROC * expectedEpochs);
        var current = new AtomicInteger[NPROC]; // the newest epoch each has opened
        Arrays.setAll(current, _ -> new AtomicInteger());
        for (short i = 0; i < (short) NPROC; i++) {
            var level = new AtomicInteger();
            var ds = new SimpleDataSource();
            final short pid = i;
            List<List<ByteString>> output = produced.get(pid);
            final var member = members.get(i);
            var com = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var controller = new Ethereal(builder.setSigner((Signer) members.get(i)).setPid(pid).build(), maxSize, ds,
                                          (pb, last) -> {
                                              output.add(pb);
                                              if (last) {
                                                  finished.countDown();
                                              }
                                          }, ep -> {
                epochCountDown.countDown();
                current[pid].set(ep);
                if (pid == 0) {
                    System.out.println("new epoch: " + ep);
                }
            }, "Test: " + i, verifiers);

            var gossiper = new ChRbcGossip(context.getId(), (SigningMember) member, members, controller.processor(),
                                           com, metrics,
                                           Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
            gossipers.add(gossiper);
            dataSources.add(ds);
            controllers.add(controller);
            for (int d = 0; d < 5000; d++) {
                ds.dataStack.add(ByteMessage.newBuilder()
                                            .setContents(ByteString.copyFromUtf8("pid: " + pid + " data: " + d))
                                            .build()
                                            .toByteString());
            }
        }
        try {
            controllers.forEach(Ethereal::start);
            comms.forEach(Router::start);
            gossipers.forEach(e -> {
                e.start(gossipPeriod);
            });
            // Timeout must account for expectedEpochs * EPOCH_LENGTH seconds for consensus to complete
            // Standard tests: 4 epochs × 30 sec + 20 sec buffer = 140 sec
            // Large tests: 4 epochs × 30 sec + 40 sec buffer (7 nodes) = 160 sec
            // CI: Add 3x multiplier for scheduler delays
            var epochTimeout = LARGE_TESTS ? 160 : (IS_CI ? 420 : 140);
            epochCountDown.await(epochTimeout, TimeUnit.SECONDS);
            IntStream.range(0, controllers.size()).forEach(i -> controllers.get(i).completeIt(current[i].get()));
            var finishedTimeout = LARGE_TESTS ? 180 : (IS_CI ? 330 : 110);
            finished.await(finishedTimeout, TimeUnit.SECONDS);
        } finally {
            controllers.forEach(Ethereal::stop);
            gossipers.forEach(ChRbcGossip::stop);
            comms.forEach(e -> e.close(Duration.ofSeconds(0)));
        }

        final var expected = expectedEpochs * (EPOCH_LENGTH - 1);
        final var first = produced.stream().filter(l -> l.size() == expected).findFirst();
        assertFalse(first.isEmpty(),
                    "no process produced " + expected + " blocks: " + produced.stream().map(l -> l.size()).toList());
        List<List<ByteString>> preblocks = first.get();
        List<String> outputOrder = new ArrayList<>();
        Set<Short> failed = new HashSet<>();
        for (short i = 0; i < NPROC; i++) {
            final List<List<ByteString>> output = produced.get(i);
            if (output.size() != expected) {
                System.out.println("did not get all expected blocks on: " + i + " blocks received: " + output.size());
            } else {
                for (int j = 0; j < preblocks.size(); j++) {
                    var a = preblocks.get(j);
                    var b = output.get(j);
                    if (a.size() != b.size()) {
                        failed.add(i);
                        System.out.println(
                        "mismatch at block: " + j + " process: " + i + " data size: " + a.size() + " != " + b.size());
                    } else {
                        for (int k = 0; k < a.size(); k++) {
                            if (!a.get(k).equals(b.get(k))) {
                                failed.add(i);
                                System.out.println(
                                "mismatch at block: " + j + " unit: " + k + " process: " + i + " expected: " + a.get(k)
                                + " received: " + b.get(k));
                            }
                            outputOrder.add(new String(ByteMessage.parseFrom(a.get(k)).getContents().toByteArray()));
                        }
                    }
                }
            }
        }
        assertTrue((NPROC - failed.size()) >= context.majority(), "Failed");
        assertTrue(produced.stream().map(List::size).filter(count -> count == expected).count() >= context.majority(),
                   "Failed to obtain majority agreement on output count");
    }

    private void one(int iteration)
    throws NoSuchAlgorithmException, InterruptedException, InvalidProtocolBufferException {
        final var gossipPeriod = Duration.ofMillis(5);

        var registry = new SimpleMeterRegistry();

        CountDownLatch finished = new CountDownLatch((short) NPROC);

        List<Ethereal> controllers = new ArrayList<>();
        List<DataSource> dataSources = new ArrayList<>();
        List<ChRbcGossip> gossipers = new ArrayList<>();
        List<Router> comms = new ArrayList<>();

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        List<Member> members = IntStream.range(0, (short) NPROC)
                                        .mapToObj(i -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();

        DynamicContext<Member> context = DynamicContext.newBuilder()
                                                       .setBias(3)
                                                       .setpByz(0.1)
                                                       .setId(DigestAlgorithm.DEFAULT.getOrigin())
                                                       .build();
        context.activate(members);
        var metrics = new MicrometerEtherealMetrics(context.getId(), "test", registry);
        var builder = Config.newBuilder()
                            .setnProc((short) NPROC)
                            .setNumberOfEpochs(NUM_EPOCHS)
                            .setEpochLength(EPOCH_LENGTH);

        List<List<List<ByteString>>> produced = new ArrayList<>();
        for (int i = 0; i < (short) NPROC; i++) {
            produced.add(new CopyOnWriteArrayList<>());
        }

        final var prefix = UUID.randomUUID().toString();
        int maxSize = 1024 * 1024;
        // Create verifiers array from members for signature validation
        var verifiers = members.stream().map(m -> (com.hellblazer.delos.cryptography.Verifier) m).toArray(
        com.hellblazer.delos.cryptography.Verifier[]::new);
        for (short i = 0; i < (short) NPROC; i++) {
            var level = new AtomicInteger();
            var ds = new SimpleDataSource();
            final short pid = i;
            List<List<ByteString>> output = produced.get(pid);
            final var member = members.get(i);
            var com = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var controller = new Ethereal(builder.setSigner((Signer) members.get(i)).setPid(pid).build(), maxSize, ds,
                                          (pb, last) -> {
                                              System.out.println("block: " + level.incrementAndGet() + " pid: " + pid);
                                              output.add(pb);
                                              if (last) {
                                                  finished.countDown();
                                              }
                                          }, ep -> {
                if (pid == 0) {
                    System.out.println("new epoch: " + ep);
                }
            }, "Test: " + i, verifiers);

            var gossiper = new ChRbcGossip(context.getId(), (SigningMember) member, members, controller.processor(),
                                           com, metrics,
                                           Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory()));
            gossipers.add(gossiper);
            dataSources.add(ds);
            controllers.add(controller);
            for (int d = 0; d < 5000; d++) {
                ds.dataStack.add(ByteMessage.newBuilder()
                                            .setContents(ByteString.copyFromUtf8("pid: " + pid + " data: " + d))
                                            .build()
                                            .toByteString());
            }
        }
        try {
            controllers.forEach(Ethereal::start);
            comms.forEach(Router::start);
            gossipers.forEach(e -> {
                e.start(gossipPeriod);
            });
            // Timeout must account for NUM_EPOCHS * EPOCH_LENGTH seconds for consensus to complete
            // Standard tests: 3 epochs × 30 sec + 20 sec buffer = 110 sec
            // Large tests: 7 nodes may need more time = 180 sec
            finished.await(LARGE_TESTS ? 180 : 110, TimeUnit.SECONDS);
        } finally {
            controllers.forEach(c -> System.out.println(c.dump()));
            controllers.forEach(Ethereal::stop);
            gossipers.forEach(ChRbcGossip::stop);
            comms.forEach(e -> e.close(Duration.ofSeconds(0)));
        }

        final var expected = NUM_EPOCHS * (EPOCH_LENGTH - 1);
        final var first = produced.stream().filter(l -> l.size() == expected).findFirst();
        assertFalse(first.isEmpty(),
                    "Iteration: " + iteration + ", no process produced " + expected + " blocks: " + produced.stream()
                                                                                                            .map(
                                                                                                            l -> l.size())
                                                                                                            .toList());
        List<List<ByteString>> preblocks = first.get();
        List<String> outputOrder = new ArrayList<>();
        Set<Short> failed = new HashSet<>();
        for (short i = 0; i < NPROC; i++) {
            final List<List<ByteString>> output = produced.get(i);
            if (output.size() != expected) {
                System.out.println(
                "Iteration: " + iteration + ", did not get all expected blocks on: " + i + " blocks received: "
                + output.size());
            } else {
                for (int j = 0; j < preblocks.size(); j++) {
                    var a = preblocks.get(j);
                    var b = output.get(j);
                    if (a.size() != b.size()) {
                        failed.add(i);
                        System.out.println(
                        "Iteration: " + iteration + ", mismatch at block: " + j + " process: " + i + " data size: "
                        + a.size() + " != " + b.size());
                    } else {
                        for (int k = 0; k < a.size(); k++) {
                            if (!a.get(k).equals(b.get(k))) {
                                failed.add(i);
                                System.out.println(
                                "Iteration: " + iteration + ", mismatch at block: " + j + " unit: " + k + " process: "
                                + i + " expected: " + a.get(k) + " received: " + b.get(k));
                            }
                            outputOrder.add(new String(ByteMessage.parseFrom(a.get(k)).getContents().toByteArray()));
                        }
                    }
                }
            }
        }
        assertTrue((NPROC - failed.size()) >= context.majority(), "Failed iteration: " + iteration);
        assertTrue(produced.stream().map(List::size).filter(count -> count == expected).count() >= context.majority(),
                   "Failed iteration: " + iteration + ", failed to obtain majority agreement on output count");
    }

    private static class SimpleDataSource implements DataSource {
        private final Deque<ByteString> dataStack = new ArrayDeque<>();

        @Override
        public ByteString getData() {
            try {
                Thread.sleep(Entropy.nextBitsStreamLong(DELAY_MS * 2));
            } catch (InterruptedException e) {
            }
            return dataStack.pollFirst();
        }
    }
}
