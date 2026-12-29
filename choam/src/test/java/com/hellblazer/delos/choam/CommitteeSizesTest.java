/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * Groups of more than four members, with a bias of three and of two, make their genesis block, execute transactions and
 * change to committees chosen by the rings, the same on every member.
 *
 * @author hal.hildebrand
 */
public class CommitteeSizesTest {
    private static final int TRANSACTIONS = 5;
    private static final int VIEWS        = 3;

    private Map<Digest, CHOAM>                         choams;
    private Map<Digest, ConcurrentLinkedQueue<Digest>> executed;
    private ExecutorService                            executor;
    private Map<Digest, Router>                        routers;
    private ScheduledExecutorService                   scheduler;

    @AfterEach
    public void after() {
        if (routers != null) {
            routers.values().forEach(e -> e.close(Duration.ofSeconds(0)));
        }
        if (choams != null) {
            choams.values().forEach(CHOAM::stop);
        }
        scheduler.shutdown();
        executor.shutdown();
        FeatureFlagManager.getInstance().resetAll();
    }

    @BeforeEach
    public void before() throws Exception {
        scheduler = Executors.newScheduledThreadPool(10, Thread.ofVirtual().factory());
        executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    private void found(int cardinality, int bias, int rings) throws Exception {
        executed = new ConcurrentHashMap<>();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, cardinality)
                               .mapToObj(i -> stereotomy.newIdentifier())
                               .map(ControlledIdentifierMember::new)
                               .map(SigningMember.class::cast)
                               .toList();
        var context = new StaticContext<>(origin, members, (short) rings, bias, 0.99999, 0.2, cardinality);
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(25))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(25))
                                                              .setBatchInterval(Duration.ofMillis(50))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(12)
                                                                                 .setEpochLength(33))
                                                              .build());
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .collect(Collectors.toMap(SigningMember::getId, m -> spy(new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder().setTarget(cardinality), executor))));
        choams = members.stream().collect(Collectors.toMap(SigningMember::getId, m -> {
            var hashes = new ConcurrentLinkedQueue<Digest>();
            executed.put(m.getId(), hashes);
            params.getProducer().ethereal().setSigner(m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(m)
                                                           .setCommunications(routers.get(m.getId()))
                                                           .setProcessor(recorder(hashes))
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }));
    }

    /**
     * The founders are the first committee, those after it are as the rings have them. A block needs the quorum of the
     * committee's seats, whatever the bias of the group is
     */
    @ParameterizedTest(name = "{0} members, bias: {1}, rings: {2}")
    @CsvSource({ "7, 3, 7", "8, 3, 7", "8, 2, 7", "8, 2, 5" })
    public void executesTheSameTransactionsInEachView(int cardinality, int bias, int rings) throws Exception {
        found(cardinality, bias, rings);
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.values().stream().allMatch(CHOAM::active)),
                   () -> "not active, heights: " + choams.values().stream().map(CHOAM::currentHeight).toList());

        var any = choams.values().iterator().next();
        var views = new HashSet<Digest>();
        var submitted = 0;
        var deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(4);
        while (views.size() < VIEWS || submitted < TRANSACTIONS) {
            assertTrue(System.nanoTime() < deadline, "views: " + views + " submitted: " + submitted);
            submit(any.getSession(), submitted++);
            views.add(any.getViewId());
        }

        // a transaction submitted again after a timeout may have been executed twice
        final var least = submitted;
        assertTrue(Utils.waitForCondition(60_000, 100, () -> {
            var counts = executed.values().stream().map(ConcurrentLinkedQueue::size).distinct().toList();
            return counts.size() == 1 && counts.getFirst() >= least;
        }), () -> "executed: " + executed.values().stream().map(ConcurrentLinkedQueue::size).toList());
        assertEquals(1, executed.values().stream().map(List::copyOf).distinct().count(), "in another order");
    }

    /**
     * A member keeps its connections to the committee it is in, and before it takes a seat in another it has those to that
     * one as well. Once it has stopped it keeps none
     */
    @Test
    public void connectsToACommitteeBeforeItBegins() throws Exception {
        found(8, 2, 5);
        var kept = new ConcurrentHashMap<Digest, List<Set<Digest>>>();
        routers.forEach((id, router) -> {
            var of = new CopyOnWriteArrayList<Set<Digest>>();
            kept.put(id, of);
            doAnswer(call -> {
                of.add(call.<Collection<Member>>getArgument(1).stream().map(Member::getId).collect(Collectors.toSet()));
                return call.callRealMethod();
            }).when(router).keep(any(), any());
        });
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.values().stream().allMatch(CHOAM::active)));
        var any = choams.values().iterator().next();
        var views = new HashSet<Digest>();
        var deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(4);
        for (int i = 0; views.size() < VIEWS; i++) {
            assertTrue(System.nanoTime() < deadline, "views: " + views);
            submit(any.getSession(), i);
            views.add(any.getViewId());
        }
        choams.values().forEach(CHOAM::stop);

        var ahead = 0;
        for (var of : kept.entrySet()) {
            var history = List.copyOf(of.getValue());
            assertEquals(Set.of(), history.getLast());
            for (int i = 1; i < history.size(); i++) {
                var before = history.get(i - 1);
                var now = history.get(i);
                if (now.isEmpty()) {
                    continue;
                }
                assertTrue(now.contains(of.getKey()), "not of this committee");
                // chosen for the next, or seated in it, or in this one still
                assertTrue(before.containsAll(now) || now.containsAll(before), () -> "not connected before: " + history);
                if (before.containsAll(now) && !now.containsAll(before)) {
                    ahead++;
                }
            }
        }
        assertTrue(ahead > 0, () -> "never connected to a committee ahead: " + kept);
    }

    private TransactionExecutor recorder(ConcurrentLinkedQueue<Digest> hashes) {
        return new TransactionExecutor() {
            @SuppressWarnings({ "unchecked", "rawtypes" })
            @Override
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                hashes.add(hash);
                if (onComplete != null) {
                    onComplete.completeAsync(Object::new, executor);
                }
            }
        };
    }

    /** Submits a transaction until it is executed */
    private void submit(Session session, int i) throws Exception {
        var transaction = ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("transaction: " + i)).build();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (true) {
            try {
                session.submit(transaction, Duration.ofSeconds(20)).get(30, TimeUnit.SECONDS);
                return;
            } catch (ExecutionException | CancellationException e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
            }
        }
    }
}
