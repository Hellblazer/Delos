/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.archipelago.MtlsServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.StandardEpProvider;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.Verifiers.Standing;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.netty.handler.ssl.ClientAuth;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Process domains over mutual TLS, where a connection goes by the keys that the domain knows
 *
 * @author hal.hildebrand
 */
public class MtlsProcessDomainTest {
    private static final int      CARDINALITY = 5;
    private static final Duration GOSSIP      = Duration.ofMillis(10);

    private final List<Node>      nodes = new ArrayList<>();
    private       Parameters.Builder params;
    private       ExecutorService executor;
    @TempDir
    private       Path            directory;

    @AfterEach
    public void after() {
        nodes.forEach(Node::stop);
        executor.shutdown();
    }

    @BeforeEach
    public void before() {
        executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    private void found(int members) throws Exception {
        for (int i = 0; i < members; i++) {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 8, (byte) i });
            nodes.add(new Node(new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier())));
        }
        params = Parameters.newBuilder()
                           .setGossipDuration(Duration.ofMillis(5))
                           .setBootstrap(Parameters.BootstrapParameters.newBuilder()
                                                                       .setGossipDuration(Duration.ofMillis(5))
                                                                       .build())
                           .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                     .setGossipDuration(Duration.ofMillis(5))
                                                                     .setBatchInterval(Duration.ofMillis(50))
                                                                     .setEthereal(Config.newBuilder()
                                                                                        .setNumberOfEpochs(6)
                                                                                        .setEpochLength(33)
                                                                                        // it waits for the next view
                                                                                        .setSlowestPace(
                                                                                        Duration.ofMillis(200)))
                                                                     .build());
        params.setFounding(new Founding(nodes.stream().map(n -> n.member.getId()).toList(),
                                        Domain.settings(params, null), DigestAlgorithm.DEFAULT.getOrigin()));
        for (var node : nodes) {
            node.create();
        }
    }

    /** A rotation, a view without one of the members after it, and that one again with other keys and what it knew */
    @Test
    public void rotationsReconfigurationAndRestart() throws Exception {
        found(CARDINALITY);
        nodes.get(1).member.getIdentifier().rotate(); // nobody has heard of that when it connects
        form(nodes);
        nodes.forEach(n -> n.domain.start());
        awaitActive(nodes);
        write(nodes.getFirst(), "founded");

        nodes.get(2).member.getIdentifier().rotate();
        awaitKeysOf(nodes.get(2), nodes);
        write(nodes.get(2), "rotated");

        var last = nodes.getLast();
        var others = nodes.subList(0, CARDINALITY - 1);
        var before = viewOf(nodes.getFirst());
        last.stop();
        assertTrue(Utils.waitForCondition(120_000, () -> others.stream()
                                                              .allMatch(n -> n.domain.getFoundation()
                                                                                     .getContext()
                                                                                     .activeCount()
                                                              == CARDINALITY - 1)), "the stopped one is still a member");
        awaitViewsAfter(before, others);
        write(nodes.get(2), "without the last");

        // both while it is away, so that it is not known with these keys and does not know of the other's
        last.member.getIdentifier().rotate();
        nodes.get(1).member.getIdentifier().rotate();
        awaitKeysOf(nodes.get(1), others);
        var without = viewOf(nodes.getFirst());

        last.create();
        var joined = new CountDownLatch(1);
        last.domain.getFoundation().start(joined::countDown, GOSSIP, List.of(nodes.getFirst().seed()));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "it did not join again");
        last.domain.start();
        for (var node : nodes) {
            awaitKeysOf(node, nodes);
        }
        awaitViewsAfter(without, nodes);
        awaitActive(nodes);
        write(last, "restarted");
    }

    /** All at once, and another one is the first of the new Fireflies group */
    @Test
    public void aGroupStartsAgainFromItsStores() throws Exception {
        found(7);
        startsAgain(nodes.reversed());
    }

    /** As many as the committee needs, and the other two never come back */
    @Test
    public void aGroupStartsAgainWithoutTwoOfItsMembers() throws Exception {
        found(7);
        startsAgain(nodes.subList(2, 7));
    }

    private void startsAgain(List<Node> some) throws Exception {
        form(nodes);
        nodes.forEach(n -> n.domain.start());
        awaitActive(nodes);
        write(nodes.getFirst(), "before");
        awaitNames(nodes, "before");
        var genesis = genesisOf(nodes.getFirst());
        var height = nodes.stream().map(n -> n.domain.choam.currentHeight()).max(Comparator.naturalOrder()).get();

        nodes.forEach(Node::stop);
        for (var node : some) {
            node.create();
        }
        form(some);
        some.forEach(n -> n.domain.start());
        awaitActive(some);
        write(some.getFirst(), "after");
        awaitNames(some, "before", "after");
        some.forEach(n -> assertEquals(genesis, genesisOf(n)));
        some.forEach(n -> assertTrue(n.domain.choam.currentHeight().compareTo(height) > 0, "the chain did not go on"));
    }

    private Digest genesisOf(Node node) {
        return node.domain.choam.getBlockStore().hash(ULong.valueOf(0));
    }

    private void awaitNames(List<Node> some, String... names) {
        assertTrue(Utils.waitForCondition(60_000, () -> some.stream().allMatch(n -> namesOf(n).containsAll(List.of(names)))),
                   () -> "names: " + some.stream().map(this::namesOf).toList());
    }

    private List<String> namesOf(Node node) {
        var names = new ArrayList<String>();
        try (var connection = node.domain.sqlStateMachine.newConnection();
             var rows = connection.createStatement().executeQuery("select name from delphinius.namespace")) {
            while (rows.next()) {
                names.add(rows.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return names;
    }

    private void awaitActive(List<Node> some) {
        assertTrue(Utils.waitForCondition(120_000, () -> some.stream().allMatch(n -> n.domain.active())),
                   () -> "not active: " + some.stream().map(n -> n.domain.logState()).toList());
    }

    private void awaitKeysOf(Node node, List<Node> some) {
        var identifier = node.member.getIdentifier().getIdentifier();
        var current = EstablishmentSeal.of(node.member.getEvent(), DigestAlgorithm.DEFAULT);
        assertTrue(Utils.waitForCondition(30_000, () -> some.stream()
                                                            .allMatch(n -> n.domain.getVerifiers()
                                                                                   .standing(identifier, current)
                                                            == Standing.CURRENT)), "some do not know the keys");
    }

    private void awaitViewsAfter(Digest before, List<Node> some) {
        assertTrue(Utils.waitForCondition(120_000, () -> some.stream()
                                                            .map(this::viewOf)
                                                            .allMatch(v -> v != null && !v.equals(before)
                                                            && v.equals(viewOf(some.getFirst())))),
                   () -> "no reconfiguration: " + some.stream().map(this::viewOf).toList());
        assertNotEquals(before, viewOf(some.getFirst()));
    }

    private void form(List<Node> some) throws Exception {
        var first = new CountDownLatch(1);
        some.getFirst().domain.getFoundation().start(first::countDown, GOSSIP, List.of());
        assertTrue(first.await(30, TimeUnit.SECONDS), "the first did not start");
        var joined = new CountDownLatch(some.size() - 1);
        some.subList(1, some.size())
             .forEach(n -> n.domain.getFoundation().start(joined::countDown, GOSSIP, List.of(some.getFirst().seed())));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
        assertTrue(Utils.waitForCondition(30_000, () -> some.stream()
                                                             .allMatch(n -> n.domain.getFoundation()
                                                                                    .getContext()
                                                                                    .activeCount() == some.size())),
                   "the views differ");
    }

    private Digest viewOf(Node node) {
        return node.domain.choam.getViewId();
    }

    private void write(Node node, String name) throws Exception {
        node.domain.getDelphi().add(new Oracle.Namespace(name)).get(60, TimeUnit.SECONDS);
    }

    private class Node {
        private final ControlledIdentifierMember member;
        private final String                     endpoint = EndpointProvider.allocatePort();
        private final String                     id       = UUID.randomUUID().toString();
        private       ProcessDomain              domain;
        private       Router                     router;

        private Node(ControlledIdentifierMember member) {
            this.member = member;
        }

        /** With the databases and the block store it had before, if there was one */
        private void create() throws IOException {
            var keys = new Verifiers.DelegatedVerifiers(Verifiers.NONE);
            var provider = new StandardEpProvider(endpoint, ClientAuth.REQUIRE, new StereotomyValidator(keys),
                                                  m -> ((Participant) m).endpoint());
            router = new MtlsServer(member, provider, new MemberCertificate(member, Duration.ofDays(1)), keys).router(
            ServerConnectionCache.newBuilder().setTarget(30), executor);
            var pd = new ProcessDomain.ProcessDomainParameters(database("sql"), Duration.ofSeconds(5), database("dht"),
                                                               directory.resolve("checkpoints"), Duration.ofMillis(10),
                                                               0.00125, Duration.ofSeconds(5), 3,
                                                               Duration.ofMillis(100), 10, 0.1, database("keys"));
            var own = params.clone();
            own.setMvBuilder(new Parameters.MvStoreBuilder().setFileName(directory.resolve(id + ".blocks").toFile()));
            domain = new ProcessDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pd, own,
                                       RuntimeParameters.newBuilder()
                                                        .setFoundation(FoundationSeal.getDefaultInstance())
                                                        .setContext(new DynamicContextImpl<>(
                                                        DigestAlgorithm.DEFAULT.getLast(), CARDINALITY, 0.2, 3))
                                                        .setCommunications(router), endpoint,
                                       com.hellblazer.delos.fireflies.Parameters.newBuilder(), null);
            keys.setDelegate(domain.getVerifiers());
            router.start();
        }

        private String database(String name) {
            return "jdbc:h2:mem:%s-%s;DB_CLOSE_DELAY=-1".formatted(name, id);
        }

        private Seed seed() {
            return new Seed(member.getIdentifier().getIdentifier(), endpoint);
        }

        private void stop() {
            if (domain != null) {
                domain.stop();
                router.close(Duration.ofSeconds(1));
                domain = null;
            }
        }
    }
}
