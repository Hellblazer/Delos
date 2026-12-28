/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.util.OptionalInt;
import org.junit.jupiter.api.Timeout;
import com.hellblazer.delos.ethereal.Ethereal;
import com.hellblazer.delos.choam.support.CommitteeStateHolder;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.FeatureFlagManager;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.MicrometerServerConnectionCacheMetrics;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import java.util.concurrent.Executors;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A member whose consensus has halted refuses new transactions, in a way its clients retry, until the view changes and
 * it has a fresh consensus. Here no member has a log from which the others could give it what it lacks. The halt is raised where both of its causes raise it, in the member's Ethereal.
 *
 * @author hal.hildebrand
 */
@Timeout(180)
public class HaltedMemberTest {
    private static final int SIZE = 5;

    protected CompletableFuture<Boolean> checkpointOccurred;
    private   Map<Digest, AtomicInteger> blocks;
    private   Map<Digest, CHOAM>         choams;
    private   List<SigningMember>        members;
    private   SimpleMeterRegistry        registry;
    private   Map<Digest, Router>        routers;
    private   ScheduledExecutorService   scheduler;
    private   ExecutorService            executor;

    @AfterEach
    public void after() throws Exception {
        if (routers != null) {
            routers.values().forEach(e -> e.close(Duration.ofSeconds(0)));
            routers = null;
        }
        if (choams != null) {
            choams.values().forEach(e -> e.stop());
            choams = null;
        }
        if (scheduler != null) {
            scheduler.shutdown();
        }
        if (executor != null) {
            executor.shutdown();
        }
        members = null;
        registry = null;
            }

    @BeforeEach
    public void before() throws Exception {
        scheduler = Executors.newScheduledThreadPool(10, Thread.ofVirtual().factory());
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        registry = new SimpleMeterRegistry();
        var metrics = new MicrometerChoamMetrics(origin, registry);
        blocks = new ConcurrentHashMap<>();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });

        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setMaxBatchCount(15_000)
                                                              .setMaxBatchByteSize(200 * 1024 * 1024)
                                                              .setGossipDuration(Duration.ofMillis(10))
                                                              .setBatchInterval(Duration.ofMillis(50))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(3)
                                                                                 .setEpochLength(11))
                                                              .build())
                               .setCheckpointBlockDelta(3);

        checkpointOccurred = new CompletableFuture<>();
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        members = IntStream.range(0, SIZE)
                           .mapToObj(i -> stereotomy.newIdentifier())
                           .map(cpk -> new ControlledIdentifierMember(cpk))
                           .map(e -> (SigningMember) e)
                           .toList();
        var context = new StaticContext<>(origin, 0.2, members, 3);
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        final var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .collect(Collectors.toMap(m -> m.getId(), m -> new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder()
                                              .setMetrics(new MicrometerServerConnectionCacheMetrics(registry))
                                              .setTarget(SIZE), executor)));
        choams = members.stream().collect(Collectors.toMap(m -> m.getId(), m -> {
            var recording = new AtomicInteger();
            blocks.put(m.getId(), recording);
            final TransactionExecutor processor = new TransactionExecutor() {

                @SuppressWarnings({ "unchecked", "rawtypes" })
                @Override
                public void execute(int index, Digest hash, Transaction t, CompletableFuture f) {
                    if (f != null) {
                        f.completeAsync(() -> new Object(), executor);
                    }
                }
            };
            params.getProducer().ethereal().setSigner(m);
            var runtime = RuntimeParameters.newBuilder();
            File fn = null;
            try {
                fn = File.createTempFile("tst-", ".tstData");
                fn.deleteOnExit();
            } catch (IOException e1) {
                fail(e1);
            }
            //            params.getMvBuilder().setFileName(fn);
            return new CHOAM(params.build(runtime.setMember(m)
                                                 .setMetrics(metrics)
                                                 .setCommunications(routers.get(m.getId()))
                                                 .setProcessor(processor)
                                                 .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                 .setCheckpointer(wrap(runtime.getCheckpointer()))
                                                 .setContext(context)
                                                 .build()));
        }));
    }

    @Test
    public void aHaltedMemberRefusesTransactionsUntilTheViewChanges() throws Exception {
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 100, () -> choams.values().stream().allMatch(CHOAM::active)),
                   "the system did not become active");

        var member = members.getFirst().getId();
        var choam = choams.get(member);
        var associate = committee(choam);
        var content = Transaction.newBuilder().setContent(ByteString.copyFromUtf8("hello")).build();
        var transaction = Session.transactionOf(member, 0, viewOf(choam), content, members.getFirst());
        assertEquals(SubmitResult.Result.PUBLISHED, choam.submit(transaction, member).getResult());

        var ethereal = read(read(read(associate, "producer"), "consensusOracle"), "ethereal");

        // one that is behind takes none either, until it has caught up
        behind(ethereal, true);
        assertEquals(SubmitResult.Result.UNAVAILABLE, choam.submit(transaction, member).getResult());
        behind(ethereal, false);
        assertEquals(SubmitResult.Result.PUBLISHED, choam.submit(transaction, member).getResult());

        // as if the epoch had closed before all of it was ordered
        var order = read(ethereal, "order");
        var epoch = order.getClass().getDeclaredMethod("epoch");
        epoch.setAccessible(true);
        var closed = order.getClass().getDeclaredMethod("closed", int.class);
        closed.setAccessible(true);
        var at = (int) epoch.invoke(order) + 1;
        closed.invoke(order, at);

        // it lacks the one it was at, or that one if it has gone on meanwhile
        var halted = choam.halted();
        assertTrue(halted.isPresent());
        assertTrue(halted.getAsInt() == at - 1 || halted.getAsInt() == at, "at: " + at + " halted: " + halted);
        assertEquals(SubmitResult.Result.UNAVAILABLE, choam.submit(transaction, member).getResult());

        assertTrue(Utils.waitForCondition(90_000, 50, () -> {
            var current = committee(choam);
            return current != associate && current instanceof Associate;
        }), "the view did not change");

        assertEquals(OptionalInt.empty(), choam.halted());
        assertTrue(Utils.waitForCondition(30_000, 50, () -> choam.submit(
        Session.transactionOf(member, 1, viewOf(choam), content, members.getFirst()), member).getResult()
        == SubmitResult.Result.PUBLISHED), "the member still refuses in the new view");
    }

    /** As if an epoch had ended after which it may not enter the next yet */
    @SuppressWarnings("unchecked")
    private static void behind(Object ethereal, boolean isBehind) throws Exception {
        var creator = read(ethereal, "creator");
        var waiting = creator.getClass().getDeclaredField("waiting");
        waiting.setAccessible(true);
        synchronized (creator) {
            var ahead = (Map<Integer, ByteString>) read(creator, "ahead");
            if (isBehind) {
                ahead.put(Integer.MAX_VALUE, ByteString.EMPTY);
            } else {
                ahead.remove(Integer.MAX_VALUE);
            }
            waiting.set(creator, isBehind);
        }
    }

    private static Digest viewOf(CHOAM choam) {
        return choam.blockChainState().getView().hash;
    }

    private static Committee committee(CHOAM choam) {
        return ((CommitteeStateHolder) read(choam, "committeeState")).getCommittee();
    }

    private static Object read(Object from, String name) {
        try {
            var field = from.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(from);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private Function<ULong, File> wrap(Function<ULong, File> checkpointer) {
        return ul -> {
            var file = checkpointer.apply(ul);
            checkpointOccurred.complete(true);
            return file;
        };
    }
}
