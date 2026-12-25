/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Driven;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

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
        var view = new ViewContext(context, params, () -> pendingViews, self, validators, mock(BlockProducer.class));
        var last = new HashedCertifiedBlock(DigestAlgorithm.DEFAULT, CertifiedBlock.newBuilder()
                                                                                   .setBlock(Block.newBuilder()
                                                                                                  .setReconfigure(
                                                                                                  Reconfigure.newBuilder()
                                                                                                             .setCheckpointTarget(
                                                                                                             1)))
                                                                                   .build());
        var producer = new Producer(viewId.prefix(3), view, last, last, "producer stop", scheduler, _ -> true);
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

            assertEquals(SubmitResult.Result.NO_COMMITTEE,
                         producer.submit(Transaction.getDefaultInstance()).getResult());

            // slower members may still need this one to finish the view
            assertTrue(running(gossip), "gossip stopped with the last block");
            assertTrue(running(ethereal), "consensus stopped with the last block");

            producer.stop(); // the committee is retired

            assertFalse(running(gossip), "gossip still running");
            assertFalse(running(ethereal), "consensus still running");
            assertTrue(serialize.isShutdown(), "serialize executor still running");
        } finally {
            producer.stop();
            router.close(Duration.ofSeconds(0));
            scheduler.shutdownNow();
            executor.shutdownNow();
        }
    }
}
