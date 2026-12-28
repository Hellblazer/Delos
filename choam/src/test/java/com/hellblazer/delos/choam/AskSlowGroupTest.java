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
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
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
import com.hellblazer.delos.utils.Utils;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A newcomer that asks a group of which hardly anybody has the chain, and in which each answer takes a while. To ask all of
 * them one after another takes longer than what a founder has said tells how far it is.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
public class AskSlowGroupTest {
    private static final Duration ANSWER    = Duration.ofMillis(500);
    private static final int      FOUNDERS  = 4;
    private static final int      NEWCOMERS = 20;

    private final Map<Member, CHOAM>  choams   = new HashMap<>();
    private final ExecutorService     executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Digest              origin   = DigestAlgorithm.DEFAULT.getOrigin();
    private final String              prefix   = UUID.randomUUID().toString();
    private final List<Router>        routers  = new ArrayList<>();
    private       List<SigningMember> members;
    private       Context<Member>     view;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, FOUNDERS + NEWCOMERS)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        view = new StaticContext<>(origin, List.<Member>copyOf(members), (short) 4, 3, 0.99999, 0.02, members.size());
        members.forEach(m -> choams.put(m, choam(m)));
        routers.forEach(Router::start);
        var founders = members.subList(0, FOUNDERS).stream().map(choams::get).toList();
        founders.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 20, () -> founders.stream().allMatch(CHOAM::active)));
    }

    @AfterEach
    public void after() {
        members.subList(0, FOUNDERS).forEach(m -> choams.get(m).stop());
        routers.forEach(r -> r.close(Duration.ZERO));
        executor.shutdown();
        FeatureFlagManager.getInstance().resetAll();
    }

    /** It is configured with the founding, so it asks the founders first, and does not have to ask the others */
    @Test
    public void whoKnowsTheFoundersAsksThemFirst() throws Exception {
        var newcomer = choams.get(members.get(FOUNDERS));
        var began = System.nanoTime();
        var reports = newcomer.askForChain().get(60, TimeUnit.SECONDS);
        assertTrue(reports.isAtStart());
        assertTrue(reports.answered() <= FOUNDERS);
        assertTrue(System.nanoTime() - began < ANSWER.toNanos() * NEWCOMERS);
    }

    /** It is configured with the digest of the founding only, and the genesis tells it who they are */
    @Test
    public void whoDoesNotKnowTheFoundersAsksThemOnceMore() throws Exception {
        var newcomer = choams.get(members.getLast());
        assertTrue(newcomer.askForChain().get(60, TimeUnit.SECONDS).isAtStart());
    }

    private CHOAM choam(SigningMember member) {
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(members.size()),
                                                            RouterImpl::defaultServerLimit, null,
                                                            List.of(new SlowToAnswer()), null, executor);
        routers.add(router);
        var params = Parameters.newBuilder()
                               .setFoundWithoutStore(true)
                               .setCheckpointBlockDelta(180)
                               .setGossipDuration(Duration.ofMillis(25))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(25))
                                                              .setBatchInterval(Duration.ofMillis(50))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setSigner(member)
                                                                                 .setNumberOfEpochs(12)
                                                                                 .setEpochLength(33))
                                                              .build());
        var founding = Founding.of(members.subList(0, FOUNDERS), params.settings(_ -> List.of()), origin);
        if (member == members.getLast()) {
            params.setGenesisViewId(founding.digest(DigestAlgorithm.DEFAULT));
        } else {
            params.setFounding(founding);
        }
        return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                       .setMember(member)
                                                       .setCommunications(router)
                                                       .setProcessor((_, _, _, _) -> {
                                                       })
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .setContext(view)
                                                       .build()));
    }

    /** Only when asked how far it is, so that the founders make their blocks as fast as ever */
    private static class SlowToAnswer implements ServerInterceptor {
        @Override
        public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                           ServerCallHandler<Q, R> next) {
            if (call.getMethodDescriptor().getBareMethodName().equals("sync")) {
                try {
                    Thread.sleep(ANSWER);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return next.startCall(call, headers);
        }
    }
}
