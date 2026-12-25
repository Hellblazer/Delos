/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.BytesValue;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.BootstrapParameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * All members send transactions near the largest that is taken, so that what is ordered at once does not fit into one
 * message. All of them are executed, and no block is too large to be sent.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 400, unit = TimeUnit.SECONDS)
public class LargeTransactionsTest {
    private static final int CARDINALITY = 4;
    private static final int GRPC_LIMIT  = 4 * 1024 * 1024;
    private static final int SIZE        = 1900 * 1024;

    private final List<Router>  routers = new ArrayList<>();
    private       List<CHOAM>   choams  = List.of();
    private       List<Member>  members = List.of();

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void ordersMoreAtOnceThanFitsIntoAMessage() throws Exception {
        initialize();
        assertTrue(Utils.waitForCondition(120_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   "group did not become active: " + choams.stream().map(CHOAM::logState).toList());

        var answers = new ArrayList<CompletableFuture<Object>>();
        for (int round = 0; round < 5; round++) {
            for (var choam : choams) {
                answers.add(choam.getSession().submit(message(answers.size()), Duration.ofSeconds(240)));
            }
        }
        for (var answer : answers) {
            answer.get(240, TimeUnit.SECONDS);
        }

        var store = choams.getFirst().getBlockStore();
        var sizes = LongStream.rangeClosed(0, choams.getFirst().currentHeight().longValue())
                              .mapToObj(h -> store.getCertifiedBlock(ULong.valueOf(h)))
                              .filter(Objects::nonNull)
                              .map(b -> b.toByteString().size())
                              .toList();
        assertTrue(sizes.stream().allMatch(s -> s < GRPC_LIMIT), "sizes: " + sizes);
        assertTrue(sizes.stream().filter(s -> s > SIZE).count() > 1, "sizes: " + sizes);
        assertTrue(Utils.waitForCondition(60_000, 100, () -> choams.stream()
                                                                   .map(CHOAM::currentHeight)
                                                                   .allMatch(h -> h.longValue() >= sizes.size() - 1)),
                   "a member did not get all the blocks");
    }

    private BytesValue message(int id) {
        var content = new byte[SIZE];
        content[0] = (byte) id;
        return BytesValue.of(ByteString.copyFrom(content));
    }

    private void initialize() throws Exception {
        var params = Parameters.newBuilder()
                               .setBootstrap(
                               BootstrapParameters.newBuilder().setGossipDuration(Duration.ofMillis(20)).build())
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(20))
                                                              .setBatchInterval(Duration.ofMillis(100))
                                                              .setMaxBatchByteSize(2 * 1024 * 1024)
                                                              .setMaxBatchCount(10_000)
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setEpochLength(11)
                                                                                 .setNumberOfEpochs(20))
                                                              .build())
                               .setCheckpointBlockDelta(1_000);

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

        var prefix = UUID.randomUUID().toString();
        final TransactionExecutor processor = (_, _, _, f) -> {
            if (f != null) {
                f.completeAsync(Object::new);
            }
        };
        choams = members.stream().map(m -> {
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.add(router);
            params.getProducer().ethereal().setSigner((SigningMember) m);
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember((SigningMember) m)
                                                           .setCommunications(router)
                                                           .setProcessor(processor)
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }).toList();
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
    }
}
