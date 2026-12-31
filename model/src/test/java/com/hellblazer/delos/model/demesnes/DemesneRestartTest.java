/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.comm.grpc.DomainSocketServerInterceptor;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.model.Domain;
import com.hellblazer.delos.model.demesnes.comm.DemesneKERLServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextService;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.utils.Threads;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.netty.DomainSocketNegotiatorHandler.DomainSocketNegotiator;
import io.grpc.netty.NettyServerBuilder;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerDomainSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A demesne with a directory is the same member after a restart
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class DemesneRestartTest {

    private final List<DemesneImpl>                              launched = new ArrayList<>();
    private final List<SubContext>                               registered = new CopyOnWriteArrayList<>();
    private final String                                         parent   = UUID.randomUUID().toString();
    @TempDir
    private       Path                                           directory;
    private       Path                                           comms;
    private       ControlledIdentifier<SelfAddressingIdentifier> host;
    private       Server                                         outer;
    private       EventLoopGroup                                 group;

    @BeforeEach
    public void before() throws Exception {
        comms = Path.of("target", "comms");
        Files.createDirectories(comms);
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        host = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        group = new NioEventLoopGroup();
        outer = NettyServerBuilder.forAddress(UnixDomainSocketAddress.of(comms.resolve(parent)))
                                  .protocolNegotiator(new DomainSocketNegotiator())
                                  .channelType(NioServerDomainSocketChannel.class)
                                  .addService(new DemesneKERLServer(new ProtoKERLAdapter(kerl), null))
                                  .addService(new OuterContextServer(new OuterContextService() {
                                      @Override
                                      public void deregister(Digeste context) {
                                      }

                                      @Override
                                      public void register(SubContext context) {
                                          registered.add(context);
                                      }
                                  }, null))
                                  .workerEventLoopGroup(group)
                                  .bossEventLoopGroup(group)
                                  .intercept(new DomainSocketServerInterceptor())
                                  .build();
        outer.start();
    }

    @AfterEach
    public void after() throws Exception {
        launched.forEach(DemesneImpl::stop);
        if (outer != null) {
            outer.shutdownNow();
            outer.awaitTermination(10, TimeUnit.SECONDS);
        }
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        Files.deleteIfExists(comms.resolve(parent));
    }

    @Test
    public void interruptedStopCanBeRetried() throws Exception {
        var child = directory.resolve("child");
        var first = launch(child, "secret");
        var id = incept(first);
        var domain = DemesneImpl.class.getDeclaredField("domain");
        domain.setAccessible(true);
        var choam = Domain.class.getDeclaredField("choam");
        choam.setAccessible(true);
        var consensus = (CHOAM) choam.get(domain.get(first));
        var channel = DemesneImpl.class.getDeclaredField("outerChannel");
        channel.setAccessible(true);
        var outerChannel = (ManagedChannel) channel.get(first);
        var release = new CompletableFuture<Void>();
        var worker = Threads.start(consensus.getScheduler(), release::join);
        try {
            Thread.currentThread().interrupt();
            var failure = assertThrows(Domain.IncompleteShutdownException.class, first::stop);
            assertTrue(Thread.interrupted());
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertThrows(IllegalStateException.class, first::start);
            assertFalse(outerChannel.isShutdown());
        } finally {
            Thread.interrupted();
            release.complete(null);
            worker.join();
            first.stop();
        }
        assertTrue(outerChannel.isShutdown());
        var second = launch(child, "secret");
        assertTrue(second.resume());
        assertEquals(id, second.getId());
        second.start(); // reopens the files held by the first domain
    }

    @Test
    public void isTheSameMemberAfterARestart() throws Exception {
        var child = directory.resolve("child");
        var first = launch(child, "secret");
        assertFalse(first.resume(), "there was nothing to resume");
        var id = incept(first);
        first.start();
        first.stop();
        assertTrue(Files.exists(child.resolve("blocks")), "its blocks are not there");
        assertTrue(Files.exists(child.resolve("state.mv.db")), "its state is not there");
        assertFalse(registered.isEmpty());
        registered.clear();

        var second = launch(child, "secret");
        assertTrue(second.resume());
        assertEquals(id, second.getId());
        assertTrue(registered.isEmpty());
        second.start();
        assertFalse(registered.isEmpty(), "it has no domain");
        // it has its keys, the next ones too
        var rotation = second.rotate(RotationSpecification.newBuilder());
        assertEquals(id, rotation.getIdentifier());
        assertEquals(1, rotation.getSequenceNumber().longValue());
        second.stop();
    }

    @Test
    public void hasTheKeysOfItsLastRotation() throws Exception {
        var child = directory.resolve("child");
        var first = launch(child, "secret");
        var id = incept(first);
        first.start();
        var rotation = first.rotate(RotationSpecification.newBuilder());
        first.commit(seal(rotation.getIdentifier(), rotation.hash(DigestAlgorithm.DEFAULT),
                          rotation.getSequenceNumber().longValue()));
        first.stop();

        var second = launch(child, "secret");
        assertTrue(second.resume());
        assertEquals(id, second.getId());
        assertEquals(2, second.rotate(RotationSpecification.newBuilder()).getSequenceNumber().longValue());
    }

    @Test
    public void theDirectoryIsThatOfOneContext() throws Exception {
        var child = directory.resolve("child");
        incept(launch(child, "secret"));
        launched.forEach(DemesneImpl::stop);

        var other = launch(child, "secret", DigestAlgorithm.DEFAULT.getLast());
        assertThrows(IllegalStateException.class, other::resume);
        assertThrows(IllegalStateException.class, other::getId);
    }

    @Test
    public void theDirectoryIsItsOwn() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> launch(Path.of("target", "child"), "secret"));

        var open = Files.createDirectory(directory.resolve("open"));
        Assumptions.assumeTrue(open.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-x---"));
        assertThrows(IllegalArgumentException.class, () -> launch(open, "secret"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwx------"));
        assertFalse(launch(open, "secret").resume());
    }

    @Test
    public void takesNoSecondIdentity() throws Exception {
        var child = directory.resolve("child");
        var first = launch(child, "secret");
        incept(first);
        first.stop();

        var second = launch(child, "secret");
        assertThrows(IllegalStateException.class, () -> second.inception(host.getIdentifier().toIdent(),
                                                                         IdentifierSpecification.newBuilder()));
    }

    @Test
    public void refusesAnotherSecretAndMissingKeys() throws Exception {
        var child = directory.resolve("child");
        incept(launch(child, "secret"));
        launched.forEach(DemesneImpl::stop);

        assertThrows(IOException.class, () -> launch(child, "another"));
        assertThrows(IllegalArgumentException.class, () -> launch(child, ""));

        Files.move(child.resolve("keys.p12"), directory.resolve("moved"));
        assertThrows(IllegalStateException.class, () -> launch(child, "secret"));
    }

    @Test
    public void anInceptionThatWasNeverCommittedIsMadeAgain() throws Exception {
        var child = directory.resolve("child");
        launch(child, "secret").inception(host.getIdentifier().toIdent(), IdentifierSpecification.newBuilder());

        var second = launch(child, "secret");
        assertFalse(second.resume());
        var id = incept(second);
        assertEquals(id, second.getId());
    }

    private DemesneImpl launch(Path child, String secret) throws Exception {
        return launch(child, secret, DigestAlgorithm.DEFAULT.getOrigin());
    }

    private DemesneImpl launch(Path child, String secret, Digest context) throws Exception {
        var demesne = new DemesneImpl(DemesneParameters.newBuilder()
                                                       .setContext(context.toDigeste())
                                                       .setPortal(UUID.randomUUID().toString())
                                                       .setParent(parent)
                                                       .setCommDirectory(comms.toString())
                                                       .setMaxTransfer(100)
                                                       .setFalsePositiveRate(.00125)
                                                       .setDirectory(child.toString())
                                                       .setSecret(ByteString.copyFromUtf8(secret))
                                                       .build());
        launched.add(demesne);
        return demesne;
    }

    private SelfAddressingIdentifier incept(DemesneImpl demesne) {
        var inception = demesne.inception(host.getIdentifier().toIdent(), IdentifierSpecification.newBuilder());
        demesne.commit(seal(inception.getIdentifier(), inception.hash(DigestAlgorithm.DEFAULT),
                            inception.getSequenceNumber().longValue()));
        return (SelfAddressingIdentifier) inception.getIdentifier();
    }

    private com.hellblazer.delos.stereotomy.event.proto.EventCoords seal(
    com.hellblazer.delos.stereotomy.identifier.Identifier id, com.hellblazer.delos.cryptography.Digest digest,
    long sequence) {
        return host.seal(InteractionSpecification.newBuilder()
                                                 .addAllSeals(List.of(Seal.EventSeal.construct(id, digest, sequence))))
                   .toEventCoords();
    }
}
