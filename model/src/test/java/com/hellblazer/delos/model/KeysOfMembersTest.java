/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers.Standing;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Process domains know the keys of each other, from the first view on
 *
 * @author hal.hildebrand
 */
public class KeysOfMembersTest {
    private static final int      CARDINALITY = 5;
    private static final Duration GOSSIP      = Duration.ofMillis(10);

    private final List<ProcessDomain>              domains = new ArrayList<>();
    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private final List<Router>                     routers = new ArrayList<>();
    private       ExecutorService                  executor;
    @TempDir
    private       Path                             checkpoints;

    @AfterEach
    public void after() {
        domains.forEach(ProcessDomain::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        for (int i = 0; i < CARDINALITY; i++) {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 7, (byte) i });
            members.add(new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier()));
        }
        var params = Parameters.newBuilder();
        params.setFoundWithoutStore(true)
              .setFounding(new Founding(members.stream().map(ControlledIdentifierMember::getId).toList(),
                                        Domain.settings(params, null), DigestAlgorithm.DEFAULT.getOrigin()));
        for (var member : members) {
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            var pd = new ProcessDomain.ProcessDomainParameters(database("sql"), Duration.ofSeconds(5), database("dht"),
                                                               checkpoints, Duration.ofMillis(10), 0.00125,
                                                               Duration.ofSeconds(5), 3, Duration.ofMillis(100), 10,
                                                               0.1, database("keys"));
            domains.add(new ProcessDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pd, params.clone(),
                                          RuntimeParameters.newBuilder()
                                                           .setFoundation(FoundationSeal.getDefaultInstance())
                                                           .setContext(new DynamicContextImpl<>(
                                                           DigestAlgorithm.DEFAULT.getLast(), CARDINALITY, 0.2, 3))
                                                           .setCommunications(router), EndpointProvider.allocatePort(),
                                          com.hellblazer.delos.fireflies.Parameters.newBuilder(), null));
            router.start();
        }
    }

    /** None of the domains is started, only their views */
    @Test
    public void rotationsBeforeAndAfterTheyJoin() throws Exception {
        members.get(1).getIdentifier().rotate();
        form();
        assertTrue(Utils.waitForCondition(30_000, () -> members.stream().allMatch(this::allKnowTheKeysOf)),
                   "some do not know the keys of all");

        members.get(2).getIdentifier().rotate();
        assertTrue(Utils.waitForCondition(30_000, () -> allKnowTheKeysOf(members.get(2))),
                   "some do not know the new keys");
        assertTrue(Utils.waitForCondition(30_000, () -> domains.stream()
                                                               .allMatch(d -> d.getFoundation()
                                                                               .getContext()
                                                                               .activeCount() == CARDINALITY)),
                   "one was voted out");
    }

    /** What a node compares the log of one that it meets with */
    @Test
    public void theReplicasHaveTheLogOfEachMember() throws Exception {
        form();
        assertTrue(Utils.waitForCondition(30_000, () -> members.stream().allMatch(this::isPublished)),
                   "the logs of some are not published");
        var rotated = members.get(2);
        var before = rotated.kerl();
        rotated.getIdentifier().rotate();
        assertTrue(Utils.waitForCondition(30_000, () -> isPublished(rotated)), "the new keys are not published");

        // a node that has not met it is not taken in by the log from before
        var compare = domains.getFirst().getDht().firstSight(Duration.ofSeconds(5));
        assertEquals(Verdict.REFUSE, compare.compare(rotated.getIdentifier().getIdentifier(), before));
        assertEquals(Verdict.TAKE, compare.compare(rotated.getIdentifier().getIdentifier(), rotated.kerl()));
    }

    /** The DHT of a domain can run before its first view, when there is no replica yet */
    @Test
    public void theLogIsPublishedAlsoIfTheDhtStartsBeforeTheFirstView() throws Exception {
        domains.forEach(ProcessDomain::startServices);
        Thread.sleep(500); // for the first attempt to publish
        form();
        assertTrue(Utils.waitForCondition(30_000, () -> members.stream().allMatch(this::isPublished)),
                   "the logs of some are not published");
    }

    private boolean isPublished(ControlledIdentifierMember member) {
        var dht = domains.getFirst().getDht();
        try {
            var state = dht.getKeyState(member.getIdentifier().getIdentifier().toIdent());
            return state != null && EventCoordinates.from(state.getLastEstablishmentEvent())
                                                    .equals(member.getEvent().getCoordinates());
        } catch (RuntimeException e) {
            return false; // no majority yet
        }
    }

    private boolean allKnowTheKeysOf(ControlledIdentifierMember member) {
        var identifier = member.getIdentifier().getIdentifier();
        var current = EstablishmentSeal.of(member.getEvent(), DigestAlgorithm.DEFAULT);
        return domains.stream().allMatch(d -> d.getVerifiers().standing(identifier, current) == Standing.CURRENT);
    }

    private String database(String name) {
        return "jdbc:h2:mem:%s-%s;DB_CLOSE_DELAY=-1".formatted(name, UUID.randomUUID());
    }

    private void form() throws Exception {
        var first = new CountDownLatch(1);
        domains.getFirst().getFoundation().start(first::countDown, GOSSIP, List.of());
        assertTrue(first.await(30, TimeUnit.SECONDS), "the first did not start");
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        var joined = new CountDownLatch(CARDINALITY - 1);
        domains.subList(1, CARDINALITY).forEach(d -> d.getFoundation().start(joined::countDown, GOSSIP, seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
    }
}
