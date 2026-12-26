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
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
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
import io.grpc.StatusRuntimeException;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A committee member which stops is seated on the next committee without a consensus key. The group has exactly as
 * many members as a committee has seats, so every committee seats the stopped member.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 600, unit = TimeUnit.SECONDS)
public class DeadValidatorReconfigurationTest {
    private static final int CARDINALITY = 4;

    private final List<Router>  routers = new ArrayList<>();
    private       List<CHOAM>   choams  = List.of();
    private       List<Member>  members = List.of();

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void reconfiguresWithoutAStoppedMember() throws Exception {
        initialize();
        assertTrue(Utils.waitForCondition(60_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   "group did not become active: " + choams.stream().map(CHOAM::logState).toList());

        var stopped = choams.getLast();
        var live = choams.subList(0, CARDINALITY - 1);
        stopped.stop();
        routers.getLast().close(Duration.ofSeconds(0));

        // Each committee lives for a few blocks, so this spans several reconfigurations without the stopped member
        var target = height(live) + 16;
        assertTrue(Utils.waitForCondition(450_000, 100, () -> height(live) >= target),
                   "group stopped at: " + height(live) + " wanted: " + target);

        var seatedWithoutKey = reconfigurations(live.getFirst()).filter(r -> keys(r) < CARDINALITY).toList();
        assertFalse(seatedWithoutKey.isEmpty(), "the stopped member was never seated without a key");
        seatedWithoutKey.forEach(r -> {
            assertEquals(CARDINALITY, r.getJoinsCount(), "the committee keeps its size");
            assertEquals(CARDINALITY - 1, keys(r), "every live member provided a key");
        });

        var joiner = members.getFirst().getId();
        var join = SignedViewMember.newBuilder().setVm(ViewMember.newBuilder().setId(joiner.toDigeste())).build();
        assertThrows(StatusRuntimeException.class, () -> stopped.join(join, joiner),
                     "a stopped member takes no joins");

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

    private int keys(Reconfigure reconfigure) {
        return (int) reconfigure.getJoinsList().stream().filter(j -> j.getMember().getVm().hasConsensusKey()).count();
    }

    private Stream<Reconfigure> reconfigurations(CHOAM choam) {
        var head = choam.currentHeight().longValue();
        return LongStream.rangeClosed(1, head)
                                          .mapToObj(h -> choam.getBlockStore().getCertifiedBlock(ULong.valueOf(h)))
                                          .filter(cb -> cb != null && cb.getBlock().hasReconfigure())
                                          .map(cb -> cb.getBlock().getReconfigure());
    }
}
