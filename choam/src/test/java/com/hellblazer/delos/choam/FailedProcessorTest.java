/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.MVBlockStore;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member whose processor has lost its state gets no other block, and stops. So does one that cannot store its blocks.
 * The others go on without it.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
public class FailedProcessorTest {
    private static final int CARDINALITY = 4;

    private final List<Router>  routers = new ArrayList<>();
    private       List<CHOAM>   choams  = List.of();
    private       List<Member>  members = List.of();

    private final CompletableFuture<Void> failed     = new CompletableFuture<>();
    private final CompletableFuture<Void> broken     = new CompletableFuture<>();
    private final AtomicInteger           begunAfter = new AtomicInteger();
    private       boolean                 loses      = true;

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void aMemberWhoseProcessorCannotEndABlockStops() throws Exception {
        initialize();
        assertTrue(Utils.waitForCondition(120_000, 100, broken::isDone), "no block has failed");
        assertTrue(Utils.waitForCondition(30_000, 100, failed::isDone), "the member has not failed");

        var target = height(choams.subList(0, CARDINALITY - 1)) + 6;
        assertTrue(Utils.waitForCondition(120_000, 100, () -> height(choams.subList(0, CARDINALITY - 1)) >= target),
                   "the others stopped at: " + height(choams.subList(0, CARDINALITY - 1)) + " wanted: " + target);
        assertEquals(0, begunAfter.get(), "blocks given to a processor that has lost its state");
    }

    /** The block it cannot store is not its head, or the next would be executed without that one */
    @Test
    public void aMemberThatCannotStoreABlockStops() throws Exception {
        loses = false;
        initialize();
        var last = choams.getLast();
        assertTrue(Utils.waitForCondition(120_000, 100, () -> height(choams) >= 3), "no blocks");
        var blocks = MVBlockStore.class.getDeclaredField("blocks");
        blocks.setAccessible(true);
        ((MVMap<?, ?>) blocks.get(last.getBlockStore())).getStore().closeImmediately();

        assertTrue(Utils.waitForCondition(30_000, 100, failed::isDone), "the member has not failed");

        var head = height(List.of(last));
        var others = choams.subList(0, CARDINALITY - 1);
        var target = height(others) + 6;
        assertTrue(Utils.waitForCondition(120_000, 100, () -> height(others) >= target), "the others stopped");
        assertEquals(head, height(List.of(last)));
    }

    private long height(List<CHOAM> group) {
        return group.stream()
                    .map(CHOAM::currentHeight)
                    .mapToLong(h -> h == null ? -1 : h.longValue())
                    .min()
                    .orElse(-1);
    }

    private void initialize() throws Exception {
        var params = Parameters.newBuilder()
                               .setBootstrap(
                               BootstrapParameters.newBuilder().setGossipDuration(Duration.ofMillis(20)).build())
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(20))
                                                              .setBatchInterval(Duration.ofMillis(10))
                                                              .setMaxBatchByteSize(1024 * 1024)
                                                              .setMaxBatchCount(10_000)
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setEpochLength(11)
                                                                                 .setNumberOfEpochs(2))
                                                              .build())
                               .setCheckpointBlockDelta(5);

        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (Member) e)
                           .toList();
        DynamicContext<Member> context = (DynamicContext<Member>) DynamicContext.<Member>newBuilder()
                                                                               .setpByz(0.2)
                                                                               .setBias(3)
                                                                               .setCardinality(CARDINALITY)
                                                                               .build();
        context.activate(members);
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getOrigin()));
        assertEquals(CARDINALITY, context.getRingCount(), "a committee seats every member");

        var prefix = UUID.randomUUID().toString();
        final TransactionExecutor processor = (_, _, _, f) -> {
            if (f != null) {
                f.completeAsync(Object::new);
            }
        };
        final TransactionExecutor losing = new TransactionExecutor() {
            @Override
            public void beginBlock(ULong height, Digest hash) {
                if (broken.isDone()) {
                    begunAfter.incrementAndGet();
                }
            }

            @Override
            public void endBlock(ULong height, Digest hash) {
                if (height.longValue() >= 3) {
                    broken.complete(null);
                    throw new IllegalStateException("no disk");
                }
            }

            @Override
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                processor.execute(index, hash, tx, onComplete);
            }
        };
        choams = members.stream().map(m -> {
            var last = m.equals(members.getLast());
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.add(router);
            params.getProducer().ethereal().setSigner((SigningMember) m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember((SigningMember) m)
                                                           .setCommunications(router)
                                                           .setProcessor(last && loses ? losing : processor)
                                                           .setOnFailure(last ? failed : new CompletableFuture<>())
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }).toList();
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
    }
}
