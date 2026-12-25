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
import com.hellblazer.delos.choam.fsm.Combine.Mercantile;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.choam.support.GenesisFormation;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The view changes while the founders form the genesis, and one of them has left. Those of the new view form it.
 *
 * @author hal.hildebrand
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
public class GenesisViewChangeTest {
    private static final int CARDINALITY = 5;

    private final List<Router> routers = new ArrayList<>();
    private final List<CHOAM>  choams  = new ArrayList<>();
    private       List<Member> members = List.of();

    @AfterEach
    public void after() {
        choams.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
    }

    @Test
    public void theFoundersOfTheNewViewFormTheGenesis() throws Exception {
        initialize();
        var founders = choams.subList(0, 4);
        founders.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(120_000, 1, () -> founders.stream()
                                                                    .allMatch(c -> c.getCurrentState()
                                                                    == Mercantile.REGENERATING)), "setup: " + states());

        // The last of them leaves, and another comes in its place
        routers.get(3).close(Duration.ofSeconds(0));
        choams.get(3).stop();
        var next = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                       List.of(members.get(0), members.get(1), members.get(2), members.get(4)), 3);
        var change = new ViewChange(next, DigestAlgorithm.DEFAULT.digest("next"), List.of(members.get(4).getId()),
                                    List.of(members.get(3).getId()));
        var group = List.of(choams.get(0), choams.get(1), choams.get(2), choams.get(4));
        group.forEach(c -> c.rotateViewKeys(change));
        choams.get(4).start();

        assertTrue(Utils.waitForCondition(120_000, 100, () -> group.stream().allMatch(CHOAM::active)),
                   "no genesis: " + states());
        assertEquals(1, group.stream().map(c -> c.blockChainState().getGenesis().hash).distinct().count());
        var founding = choams.getFirst()
                             .blockChainState()
                             .getGenesis().block.getGenesis()
                                                .getInitialView()
                                                .getJoinsList()
                                                .stream()
                                                .map(j -> Digest.from(j.getMember().getVm().getId()))
                                                .collect(Collectors.toSet());
        assertEquals(next.getAllMembers().stream().map(Member::getId).collect(Collectors.toSet()), founding);
    }

    /** The others may complete the genesis that it has certified. If it certified another too, there could be two */
    @Test
    public void aFounderThatHasCertifiedAGenesisFormsNoOther() throws Exception {
        initialize();
        var founder = choams.getFirst();
        choams.subList(0, 3).forEach(CHOAM::start); // without the last one, so that no genesis comes of it by itself
        assertTrue(Utils.waitForCondition(120_000, 1, () -> founder.getCurrentState() == Mercantile.REGENERATING),
                   "setup: " + states());
        var formation = (GenesisFormation) founder.committeeState().getCommittee();
        var assembly = GenesisFormation.class.getDeclaredField("assembly");
        assembly.setAccessible(true);
        var vote = GenesisAssembly.class.getDeclaredField("vote");
        vote.setAccessible(true);
        @SuppressWarnings("unchecked") var cast = (AtomicReference<Object>) vote.get(assembly.get(formation));
        cast.set(Arrays.stream(cast.get().getClass().getEnumConstants())
                       .filter(v -> v.toString().equals("CERTIFIED"))
                       .findFirst()
                       .orElseThrow());

        var next = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                       List.of(members.get(0), members.get(1), members.get(2), members.get(4)), 3);
        founder.rotateViewKeys(new ViewChange(next, DigestAlgorithm.DEFAULT.digest("next"),
                                              List.of(members.get(4).getId()), List.of(members.get(3).getId())));
        assertSame(formation, founder.committeeState().getCommittee());
        assertTrue(formation.hasCertified());
    }

    private List<Object> states() {
        return choams.stream().map(c -> (Object) c.getCurrentState()).toList();
    }

    private void initialize() throws Exception {
        var params = Parameters.newBuilder()
                               .setGenerateGenesis(true)
                               .setBootstrap(
                               BootstrapParameters.newBuilder().setGossipDuration(Duration.ofMillis(20)).build())
                               .setGenesisViewId(DigestAlgorithm.DEFAULT.getOrigin())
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
        var prefix = UUID.randomUUID().toString();
        for (var m : members) {
            var first = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members.subList(0, 4), 3);
            var router = new LocalServer(prefix, m).router(ServerConnectionCache.newBuilder().setTarget(CARDINALITY));
            routers.add(router);
            params.getProducer().ethereal().setSigner((SigningMember) m);
            choams.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                               .setMember((SigningMember) m)
                                                               .setCommunications(router)
                                                               .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                               .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                               .setContext(first)
                                                               .build())));
        }
        routers.forEach(Router::start);
    }
}
