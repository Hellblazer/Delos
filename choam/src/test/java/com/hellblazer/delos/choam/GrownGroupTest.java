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
import com.hellblazer.delos.context.Context;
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

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A committee goes on when the group it was chosen from has grown so much that a majority of the group is more than the
 * committee has seats. That majority is of the next committee, which this one has yet to make.
 *
 * @author hal.hildebrand
 */
public class GrownGroupTest {
    private static final int CARDINALITY  = 4;
    private static final int GROWN        = 13;
    private static final int TRANSACTIONS = 5;

    private Map<Digest, CHOAM>                         choams;
    private Context<Member>                            grown;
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
        executed = new ConcurrentHashMap<>();
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, CARDINALITY)
                               .mapToObj(i -> stereotomy.newIdentifier())
                               .map(ControlledIdentifierMember::new)
                               .map(SigningMember.class::cast)
                               .toList();
        var all = new ArrayList<Member>(members);
        IntStream.range(CARDINALITY, GROWN)
                 .mapToObj(_ -> new ControlledIdentifierMember(stereotomy.newIdentifier()))
                 .forEach(all::add);
        grown = new StaticContext<>(origin, all, (short) GROWN, 3, 0.99999, 0.2, GROWN);
        var context = new StaticContext<>(origin, members, (short) CARDINALITY, 3, 0.99999, 0.2, CARDINALITY);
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
                         .collect(Collectors.toMap(SigningMember::getId, m -> new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder().setTarget(CARDINALITY), executor)));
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

    @Test
    public void theCommitteeGoesOn() throws Exception {
        routers.values().forEach(Router::start);
        choams.values().forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.values().stream().allMatch(CHOAM::active)),
                   () -> "not active, heights: " + choams.values().stream().map(CHOAM::currentHeight).toList());

        choams.values().forEach(c -> c.params().context().setContext(grown));
        assertTrue(choams.values().iterator().next().params().majority() > CARDINALITY);

        var session = choams.values().iterator().next().getSession();
        for (int i = 0; i < TRANSACTIONS; i++) {
            submit(session, i);
        }

        // a transaction submitted again after a view change may have been executed twice
        assertTrue(Utils.waitForCondition(60_000, 100, () -> {
            var counts = executed.values().stream().map(ConcurrentLinkedQueue::size).distinct().toList();
            return counts.size() == 1 && counts.getFirst() >= TRANSACTIONS;
        }), () -> "executed: " + executed.values().stream().map(ConcurrentLinkedQueue::size).toList());
        assertEquals(1, executed.values().stream().map(List::copyOf).distinct().count(), "in another order");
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

    /** Submits a transaction until it is executed. A view change cancels those that wait */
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
