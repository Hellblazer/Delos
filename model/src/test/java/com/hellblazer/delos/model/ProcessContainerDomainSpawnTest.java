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
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.demesnes.Demesne;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.thoth.Thoth;
import com.hellblazer.delos.utils.Entropy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A subdomain is spawned once for its context. The isolate is stood in for: no native library is needed.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class ProcessContainerDomainSpawnTest {

    private final List<StandIn> launched = new ArrayList<>();
    private       boolean       failInception;
    private       SelfAddressingIdentifier resumeAs;
    private       ExecutorService        executor;
    private       Router                 router;
    private       ProcessContainerDomain domain;
    private       SecureRandom           entropy;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var member = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getLast(), 5, 0.2, 3);
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(30), executor);
        var pdParams = new ProcessDomain.ProcessDomainParameters(
        "jdbc:h2:mem:sql-%s;DB_CLOSE_DELAY=-1".formatted(UUID.randomUUID()), Duration.ofSeconds(5),
        "jdbc:h2:mem:%s-state".formatted(UUID.randomUUID()),
        Path.of("target", "spawn-chkpoints-" + Entropy.nextBitsStreamLong()), Duration.ofMillis(10), 0.00125,
        Duration.ofSeconds(5), 3, Duration.ofMillis(100), 10, 0.1,
                                                                     "jdbc:h2:mem:keys-%s;DB_CLOSE_DELAY=-1".formatted(
                                                                     UUID.randomUUID()));
        var choam = Parameters.newBuilder();
        var runtime = RuntimeParameters.newBuilder()
                                       .setFoundation(FoundationSeal.getDefaultInstance())
                                       .setContext(context)
                                       .setCommunications(router);
        var comms = Path.of("target", "comms");
        Files.createDirectories(comms);
        domain = new ProcessContainerDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pdParams, choam, runtime,
                                            EndpointProvider.allocatePort(), comms,
                                            com.hellblazer.delos.fireflies.Parameters.newBuilder(),
                                            IdentifierSpecification.newBuilder(), null) {
            @Override
            protected Demesne newDemesne(DemesneParameters parameters) {
                var demesne = new StandIn(failInception);
                launched.add(demesne);
                return demesne;
            }
        };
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
    public void spawningTwiceAnswersTheFirstSubdomain() {
        var prototype = prototype(1);

        var first = domain.spawn(prototype);
        var second = domain.spawn(prototype);

        assertSame(first, second);
        assertEquals(1, launched.size(), "an isolate was launched for a subdomain which already exists");

        domain.spawn(prototype(2));
        assertEquals(2, launched.size());
    }

    @Test
    public void incompleteStopKeepsTheHandle() {
        var prototype = prototype(6);
        var handle = domain.spawn(prototype);
        var child = launched.getFirst();
        child.incomplete = true;
        assertThrows(Domain.IncompleteShutdownException.class, handle::stop);
        assertEquals(SubDomainStatus.STOPPING, handle.getStatus());
        assertSame(handle, domain.spawn(prototype));
        handle.stop();
        assertTrue(child.stopped);
        assertEquals(SubDomainStatus.STOPPED, handle.getStatus());
        assertNotSame(handle, domain.spawn(prototype));
    }

    @Test
    public void gracefulStopReportsIncompleteShutdown() {
        var handle = domain.spawn(prototype(8));
        launched.getFirst().incomplete = true;
        var stopping = handle.stopGracefully(Duration.ofSeconds(10));
        var failure = assertThrows(ExecutionException.class, () -> stopping.get(15, TimeUnit.SECONDS));
        assertInstanceOf(Domain.IncompleteShutdownException.class, failure.getCause());
        assertEquals(SubDomainStatus.STOPPING, handle.getStatus());
        handle.stop();
        assertEquals(SubDomainStatus.STOPPED, handle.getStatus());
    }

    @Test
    public void containerRetriesAnIncompleteChildStop() {
        var prototype = prototype(7);
        var handle = domain.spawn(prototype);
        var child = launched.getFirst();
        child.incomplete = true;
        assertThrows(Domain.IncompleteShutdownException.class, domain::stop);
        assertEquals(SubDomainStatus.STOPPING, handle.getStatus());
        assertThrows(IllegalStateException.class, () -> domain.spawn(prototype));
        domain.stop();
        assertTrue(child.stopped);
        assertEquals(SubDomainStatus.STOPPED, handle.getStatus());
    }

    @Test
    public void aSpawnWhichFailsCanBeMadeAgain() {
        var prototype = prototype(3);
        failInception = true;
        assertThrows(IllegalStateException.class, () -> domain.spawn(prototype));
        assertTrue(launched.getFirst().stopped, "the isolate of the failed spawn was not stopped");

        failInception = false;
        assertNotNull(domain.spawn(prototype));
        assertEquals(2, launched.size());
    }

    @Test
    public void aDirectoryAmongTheSocketsIsRefused() {
        var prototype = prototype(4).setDirectory(Path.of("target", "comms", "child").toString());
        assertThrows(IllegalArgumentException.class, () -> domain.spawn(prototype));
        assertTrue(launched.isEmpty());
    }

    @Test
    public void aSubdomainOfAnotherHostIsNotResumed() {
        resumeAs = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT),
                                      entropy).newIdentifier().getIdentifier();
        assertThrows(RuntimeException.class, () -> domain.spawn(prototype(5)));
        assertTrue(launched.getFirst().stopped);
        assertFalse(launched.getFirst().started);

        resumeAs = null;
        assertNotNull(domain.spawn(prototype(5)));
    }

    private DemesneParameters.Builder prototype(int context) {
        return DemesneParameters.newBuilder()
                                .setContext(DigestAlgorithm.DEFAULT.getOrigin().prefix(context).toDigeste());
    }

    private class StandIn implements Demesne {
        private final boolean fail;
        private       boolean started;
        private       boolean incomplete;
        private       boolean stopped;
        private       Thoth   thoth;

        private StandIn(boolean fail) {
            this.fail = fail;
        }

        @Override
        public boolean active() {
            return false;
        }

        @Override
        public void commit(EventCoords coordinates) {
        }

        @Override
        public SelfAddressingIdentifier getId() {
            return resumeAs != null ? resumeAs : thoth.identifier();
        }

        @Override
        public DelegatedInceptionEvent inception(Ident identifier,
                                                 IdentifierSpecification.Builder<SelfAddressingIdentifier> spec) {
            if (fail) {
                throw new IllegalStateException("inception failed");
            }
            thoth = new Thoth(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy));
            return thoth.inception((SelfAddressingIdentifier) Identifier.from(identifier), spec);
        }

        @Override
        public boolean resume() {
            return resumeAs != null;
        }

        @Override
        public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
            return null;
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public void stop() {
            if (incomplete) {
                incomplete = false;
                throw new Domain.IncompleteShutdownException("Still stopping", null);
            }
            stopped = true;
        }

        @Override
        public void viewChange(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving) {
        }
    }
}
