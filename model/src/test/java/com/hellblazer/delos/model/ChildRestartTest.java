/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.Builder;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.demesnes.Demesne;
import com.hellblazer.delos.model.demesnes.DemesneImpl;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A child domain is stopped and spawned again by its host, and by another one. The child runs in this process, so no
 * native library is needed.
 */
@Timeout(value = 300, unit = TimeUnit.SECONDS)
public class ChildRestartTest {
    private static final boolean           IS_CI           = Boolean.parseBoolean(System.getenv().getOrDefault("CI", "false"));
    private static final int               CARDINALITY     = 5;
    private static final Digest            GENESIS_NONCE = DigestAlgorithm.DEFAULT.digest(
    "Give me food or give me slack or kill me".getBytes());
    private final        ArrayList<ProcessContainerDomain> domains = new ArrayList<>();
    private final        ArrayList<Router> routers         = new ArrayList<>();
    private              ExecutorService   executor;
    @TempDir
    private              Path              directory;

    @AfterEach
    public void after() {
        domains.forEach(Domain::stop);
        domains.clear();
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        routers.clear();
        if (executor != null) {
            executor.shutdown();
        }
    }

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        final var commsDirectory = Path.of("target/comms");
        commsDirectory.toFile().mkdirs();

        var ffParams = com.hellblazer.delos.fireflies.Parameters.newBuilder();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        final var prefix = UUID.randomUUID().toString();
        Path checkpointDirBase = Path.of("target", "ct-chkpoints-" + Entropy.nextBitsStreamLong());
        Utils.clean(checkpointDirBase.toFile());
        var params = params();
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(params.getDigestAlgorithm()), entropy);

        var identities = IntStream.range(0, CARDINALITY)
                                  .mapToObj(i -> stereotomy.newIdentifier())
                                  .collect(Collectors.toMap(controlled -> controlled.getIdentifier().getDigest(),
                                                            controlled -> controlled));
        params.setFoundWithoutStore(true)
              .setFounding(
              new Founding(List.copyOf(identities.keySet()), Domain.settings(params, null), GENESIS_NONCE));

        var sealed = FoundationSeal.newBuilder().build();
        final var group = DigestAlgorithm.DEFAULT.getOrigin();
        identities.forEach((d, id) -> {
            var context = new DynamicContextImpl<>(DigestAlgorithm.DEFAULT.getLast(), CARDINALITY, 0.2, 3);
            final var member = new ControlledIdentifierMember(id);
            var localRouter = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                                     executor);
            routers.add(localRouter);
            var dbUrl = String.format("jdbc:h2:mem:sql-%s-%s;DB_CLOSE_DELAY=-1", member.getId(), UUID.randomUUID());
            var pdParams = new ProcessDomain.ProcessDomainParameters(dbUrl, Duration.ofMinutes(1),
                                                                     "jdbc:h2:mem:%s-state".formatted(d),
                                                                     checkpointDirBase, Duration.ofMillis(10), 0.00125,
                                                                     Duration.ofMinutes(1), 3, Duration.ofMillis(100),
                                                                     10, 0.1,
                                                                     "jdbc:h2:mem:keys-%s;DB_CLOSE_DELAY=-1".formatted(
                                                                     UUID.randomUUID()));
            var domain = new ProcessContainerDomain(group, member, pdParams, params.clone(),
                                                    RuntimeParameters.newBuilder()
                                                                     .setFoundation(sealed)
                                                                     .setContext(context)
                                                                     .setCommunications(localRouter),
                                                    EndpointProvider.allocatePort(), commsDirectory, ffParams,
                                                    IdentifierSpecification.newBuilder(), null) {
                @Override
                protected Demesne newDemesne(DemesneParameters parameters) {
                    try {
                        return new DemesneImpl(parameters);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
            domains.add(domain);
            localRouter.start();
        });
    }

    @Test
    public void theSameChildAgain() throws Exception {
        // the DHT, where the logs of the children are, has the members of the view
        var gossip = Duration.ofMillis(10);
        var first = new CountDownLatch(1);
        domains.getFirst().getFoundation().start(first::countDown, gossip, List.of());
        assertTrue(first.await(30, TimeUnit.SECONDS), "no view");
        var seeds = List.of(new Seed(domains.getFirst().getMember().getIdentifier().getIdentifier(),
                                     EndpointProvider.allocatePort()));
        domains.stream().skip(1).forEach(d -> d.getFoundation().start(() -> {
        }, gossip, seeds));
        assertTrue(Utils.waitForCondition(60_000, 50, () -> domains.stream().allMatch(
        d -> d.getFoundation().getContext().activeCount() == CARDINALITY)), "not all in the view");
        domains.forEach(e -> Thread.ofVirtual().start(e::start));
        assertTrue(Utils.waitForCondition(IS_CI ? 120_000 : 60_000, 100,
                                          () -> domains.stream().allMatch(Domain::active)));
        var host = domains.getFirst();
        var prototype = child(1, "child");

        var child = host.spawn(prototype);
        var id = child.getId();
        assertThrows(IllegalArgumentException.class, () -> host.spawn(child(2, "child")),
                     "two children in one directory");
        child.stop();

        var other = assertThrows(IllegalStateException.class, () -> domains.get(1).spawn(prototype));
        assertTrue(other.getMessage().endsWith("but: " + host.getMember().getIdentifier().getIdentifier()),
                   other.getMessage());

        var again = host.spawn(prototype);
        assertNotSame(child, again);
        assertEquals(id, again.getId());
        assertTrue(Utils.waitForCondition(10_000, 50, () -> again.getStatus() == SubDomainStatus.RUNNING),
                   "status: " + again.getStatus());
        again.stop();

        assertThrows(IllegalStateException.class, () -> host.spawn(child(2, "child")), "the directory of another");
        assertNotEquals(id, host.spawn(child(2, "another")).getId());
    }

    private DemesneParameters.Builder child(int context, String name) {
        return DemesneParameters.newBuilder()
                                .setContext(DigestAlgorithm.DEFAULT.getOrigin().prefix(context).toDigeste())
                                .setMaxTransfer(100)
                                .setFalsePositiveRate(0.00125)
                                .setDirectory(directory.resolve(name).toString())
                                .setSecret(ByteString.copyFromUtf8("secret"));
    }

    private Builder params() {
        // CI infrastructure requires 2x gossip duration to prevent consensus stalls under resource contention
        final var gossipDuration = Duration.ofMillis(IS_CI ? 10 : 5);
        return Parameters.newBuilder()
                         .setBootstrap(
                         Parameters.BootstrapParameters.newBuilder().setGossipDuration(gossipDuration).build())
                         .setGossipDuration(gossipDuration)
                         .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                   .setGossipDuration(gossipDuration)
                                                                   .setBatchInterval(Duration.ofMillis(50))
                                                                   .setMaxBatchByteSize(1024 * 1024)
                                                                   .setMaxBatchCount(10_000)
                                                                   .setEthereal(Config.newBuilder()
                                                                                      .setNumberOfEpochs(3)
                                                                                      .setEpochLength(20))
                                                                   .build())
                         .setCheckpointBlockDelta(200);
    }
}
