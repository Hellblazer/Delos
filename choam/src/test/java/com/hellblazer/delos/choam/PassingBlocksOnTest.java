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
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** In a group where all have a seat, each makes the blocks itself, and hardly any is passed on */
public class PassingBlocksOnTest {
    private static final int MEMBERS = 4;
    private static final int WRITES  = 60;

    @Test
    void blocksAreNotPassedOnToThoseThatMakeThem() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var origin = DigestAlgorithm.DEFAULT.getOrigin();
        var registry = new SimpleMeterRegistry();
        var metrics = new MicrometerChoamMetrics(origin, registry);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, MEMBERS)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        DynamicContext<Member> context = DynamicContext.newBuilder().setCardinality(MEMBERS).build();
        members.forEach(context::activate);
        var params = Parameters.newBuilder().setFoundWithoutStore(true);
        params.setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));

        var prefix = UUID.randomUUID().toString();
        var routers = new ArrayList<Router>();
        var choams = new ArrayList<CHOAM>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var m : members) {
                var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(MEMBERS),
                                                               executor);
                routers.add(router);
                params.getProducer().ethereal().setSigner(m);
                choams.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                                   .setMember(m)
                                                                   .setMetrics(metrics)
                                                                   .setCommunications(router)
                                                                   .setProcessor((_, _, _, f) -> complete(f))
                                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                                   .setContext(context)
                                                                   .build())));
            }
            try {
                routers.forEach(Router::start);
                choams.forEach(CHOAM::start);
                assertThat(Utils.waitForCondition(120_000, 100, () -> choams.stream().allMatch(CHOAM::active))).isTrue();

                var began = choams.getFirst().currentHeight().longValue();
                var sentBefore = sent(registry);
                for (int i = 0; i < WRITES; i++) {
                    choams.get(i % MEMBERS)
                          .getSession()
                          .submit(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8("write " + i)).build(),
                                  Duration.ofSeconds(30))
                          .get();
                }
                var blocks = choams.getFirst().currentHeight().longValue() - began;
                assertThat(blocks).isGreaterThan(WRITES / 4);
                // Each would send each block to the three others. One that is late may be sent it by the three others
                assertThat((sent(registry) - sentBefore) / (double) blocks).isLessThan(6);
            } finally {
                choams.forEach(CHOAM::stop);
                routers.forEach(r -> r.close(Duration.ZERO));
            }
        }
    }

    /** @return how often blocks were passed on at once: each exchange of a round begins with a request, and sends one update */
    private static long sent(SimpleMeterRegistry registry) {
        return count(registry, "beg.update.outbound.bytes") - count(registry, "beg.gossip.outbound.bytes");
    }

    private static long count(SimpleMeterRegistry registry, String name) {
        return registry.find(name).summaries().stream().mapToLong(DistributionSummary::count).sum();
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static void complete(CompletableFuture f) {
        if (f != null) {
            f.complete(new Object());
        }
    }
}
