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
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Entropy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stopping a ProcessDomain is final. One domain, no cluster: nothing here waits on gossip
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class ProcessDomainLifecycleTest {

    private ExecutorService executor;
    private Router          router;
    private ProcessDomain   domain;
    @TempDir
    private Path            directory;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getLast(), 5, 0.2, 3);
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(30), executor);
        var pdParams = new ProcessDomain.ProcessDomainParameters(
        "jdbc:h2:file:" + directory.resolve("sql").toAbsolutePath(), Duration.ofSeconds(5),
        "jdbc:h2:mem:%s-state".formatted(UUID.randomUUID()),
        Path.of("target", "lifecycle-chkpoints-" + Entropy.nextBitsStreamLong()), Duration.ofMillis(10), 0.00125,
        Duration.ofSeconds(5), 3, Duration.ofMillis(100), 10, 0.1,
                                                                     "jdbc:h2:mem:keys-%s;DB_CLOSE_DELAY=-1".formatted(
                                                                     UUID.randomUUID()));
        var choam = Parameters.newBuilder();
        var runtime = RuntimeParameters.newBuilder()
                                       .setFoundation(FoundationSeal.getDefaultInstance())
                                       .setContext(context)
                                       .setCommunications(router);
        domain = new ProcessDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pdParams, choam, runtime,
                                   EndpointProvider.allocatePort(),
                                   com.hellblazer.delos.fireflies.Parameters.newBuilder(), null);
        router.start();
    }

    @AfterEach
    public void after() {
        if (domain != null) {
            domain.stop();
        }
        if (router != null) {
            router.close(Duration.ofSeconds(0));
        }
        executor.shutdown();
    }

    @Test
    public void aStartedDomainThatIsStoppedCannotBeStartedAgain() {
        domain.start();
        domain.stop();

        assertThrows(IllegalStateException.class, domain::start);
    }

    /** Otherwise the next start takes the state for that of a member that was killed, and builds it again */
    @Test
    public void aStoppedDomainHasClosedItsState() {
        var mark = directory.resolve("sql.clean");
        domain.start();
        assertFalse(Files.exists(mark));

        domain.stop();

        assertTrue(Files.exists(mark));
    }

    @Test
    public void stoppingADomainThatWasNeverStartedIsAlsoFinal() {
        domain.stop();

        assertThrows(IllegalStateException.class, domain::start);
    }
}
