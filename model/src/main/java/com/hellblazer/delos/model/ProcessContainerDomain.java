/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.Portal;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.comm.grpc.DomainSocketServerInterceptor;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.model.demesnes.Demesne;
import com.hellblazer.delos.model.demesnes.JniBridge;
import com.hellblazer.delos.model.demesnes.comm.DemesneKERLServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextServer;
import com.hellblazer.delos.model.demesnes.comm.OuterContextService;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.AttachmentEvent;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import io.grpc.BindableService;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.netty.DomainSocketNegotiatorHandler;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDomainSocketChannel;
import io.netty.channel.socket.nio.NioServerDomainSocketChannel;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.UnixDomainSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;

/**
 * A process domain that hosts child domains. Unfinished: those of different hosts form no group. Work on them has
 * stopped, see docs/known-issues.md.
 *
 * @author hal.hildebrand
 **/
public class ProcessContainerDomain extends ProcessDomain {

    private final static Logger                                                    log                   = LoggerFactory.getLogger(
    ProcessContainerDomain.class);
    private final static Class<? extends io.netty.channel.Channel>                 channelType           = NioDomainSocketChannel.class;
    protected final      Executor                                                  executor              = Executors.newVirtualThreadPerTaskExecutor();
    private final        UnixDomainSocketAddress                                   bridge;
    private final        EventLoopGroup                                            clientEventLoopGroup  = new NioEventLoopGroup();
    private final        Path                                                      communicationsDirectory;
    private final        UnixDomainSocketAddress                                   outerContextEndpoint;
    private final        String                                                    outerContextFilename;
    private final        EventLoopGroup                                            contextEventLoopGroup = new NioEventLoopGroup();
    private final        Map<Digest, Path>                                         directories           = new ConcurrentHashMap<>();
    private final        Map<Digest, Demesne>                                      hostedDomains         = new ConcurrentHashMap<>();
    private final        Portal<Member>                                            portal;
    private final        UnixDomainSocketAddress                                   portalEndpoint;
    private final        EventLoopGroup                                            portalEventLoopGroup  = new NioEventLoopGroup();
    private final        Map<String, UnixDomainSocketAddress>                      routes                = new ConcurrentHashMap<>();
    private final        Map<Digest, SubDomainHandleImpl>                          spawnedHandles        = new ConcurrentHashMap<>();
    private final        Thread                                                     shutdownHook;
    private final        ReentrantLock                                              spawnLock             = new ReentrantLock();
    private              boolean                                                    servicesStopped; // guarded by spawnLock
    private volatile     Server                                                     bridgeServer;
    private final        IdentifierSpecification.Builder<SelfAddressingIdentifier> subDomainSpecification;

    public ProcessContainerDomain(Digest group, ControlledIdentifierMember member, ProcessDomainParameters parameters,
                                  Parameters.Builder builder, Parameters.RuntimeParameters.Builder runtime,
                                  String endpoint, Path commDirectory,
                                  com.hellblazer.delos.fireflies.Parameters.Builder ff,
                                  IdentifierSpecification.Builder<SelfAddressingIdentifier> subDomainSpecification,
                                  StereotomyMetrics stereotomyMetrics) {
        super(group, member, parameters, builder, runtime, endpoint, ff, stereotomyMetrics);
        communicationsDirectory = commDirectory;
        bridge = UnixDomainSocketAddress.of(communicationsDirectory.resolve(UUID.randomUUID().toString()));
        outerContextFilename = UUID.randomUUID().toString();
        outerContextEndpoint = UnixDomainSocketAddress.of(communicationsDirectory.resolve(outerContextFilename));
        portalEndpoint = UnixDomainSocketAddress.of(communicationsDirectory.resolve(UUID.randomUUID().toString()));
        portal = new Portal<>(member.getId(), NettyServerBuilder.forAddress(portalEndpoint)
                                                                .protocolNegotiator(
                                                                new DomainSocketNegotiatorHandler.DomainSocketNegotiator())
                                                                .executor(Executors.newVirtualThreadPerTaskExecutor())
                                                                .withChildOption(ChannelOption.TCP_NODELAY, true)
                                                                .channelType(NioServerDomainSocketChannel.class)
                                                                .workerEventLoopGroup(portalEventLoopGroup)
                                                                .bossEventLoopGroup(portalEventLoopGroup)
                                                                .intercept(new DomainSocketServerInterceptor()),
                              s -> handler(portalEndpoint), bridge, Duration.ofMillis(1), s -> routes.get(s));
        this.subDomainSpecification = subDomainSpecification;
        this.shutdownHook = new Thread(this::cleanupSocketFiles, "ProcessContainer-shutdown-" + member.getId());
    }

    /**
     * Spawn a new subdomain with the given parameters.
     * <p>
     * <b>Route Registration Timing:</b> The subdomain is created and added to {@code hostedDomains}
     * immediately, but route registration happens asynchronously during the KERI ceremony in
     * {@code demesne.commit()}. There is a brief window where the subdomain exists but is not yet
     * routable via Portal. This is expected behavior - Portal routing becomes available after
     * the subdomain's KERI identity is established.
     * <p>
     * The returned handle starts in {@link SubDomainStatus#STARTING} status and transitions to
     * {@link SubDomainStatus#RUNNING} when route registration completes.
     * <p>
     * A context has one subdomain: spawning it again answers the handle of the one there is, and launches nothing.
     * A spawn which fails leaves no subdomain, and can be made again.
     * <p>
     * A prototype with a directory and a secret has a subdomain that keeps its keys, blocks and state there. Spawned
     * again with the same two, it is the same member as before, as long as the log of its keys is in the DHT of the
     * hosts. Each subdomain needs a directory of its own, given as an absolute path, outside the communications
     * directory.
     *
     * @param prototype DemesneParameters builder with subdomain configuration
     * @return SubDomainHandle for managing the spawned subdomain's lifecycle
     */
    public SubDomainHandle spawn(DemesneParameters.Builder prototype) {
        final var cloned = prototype.clone();
        var parameters = cloned.setCommDirectory(communicationsDirectory.toString())
                               .setPortal(portalEndpoint.getPath().toString())
                               .setParent(outerContextFilename)
                               .build();
        var ctxId = Digest.from(parameters.getContext());
        if (!parameters.getDirectory().isEmpty()) {
            // old files in there are taken for sockets that were left behind, and are deleted
            var comms = communicationsDirectory.toAbsolutePath().normalize();
            if (Path.of(parameters.getDirectory()).toAbsolutePath().normalize().startsWith(comms)) {
                throw new IllegalArgumentException(
                "The directory of a subdomain cannot be in the communications directory: " + parameters.getDirectory());
            }
        }
        // one spawn at a time: a context has one subdomain, and launching an isolate is what must not be repeated
        spawnLock.lock();
        try {
            if (servicesStopped) {
                throw new IllegalStateException("Stopped, cannot spawn: " + ctxId + " on: " + member.getId());
            }
            var existing = spawnedHandles.get(ctxId);
            if (existing != null) {
                return existing;
            }
            if (hostedDomains.containsKey(ctxId)) {
                throw new IllegalStateException("A failed launch is still stopping: " + ctxId);
            }
            // the files of a subdomain are for it alone
            final var directory = parameters.getDirectory();
            if (!directory.isEmpty() && directories.containsValue(Path.of(directory).normalize())) {
                throw new IllegalArgumentException("Another subdomain has the directory: " + directory);
            }
            final var witness = member.getIdentifier().newEphemeral().get();
            final var demesne = newDemesne(parameters);
            hostedDomains.put(ctxId, demesne);
            if (!directory.isEmpty()) {
                directories.put(ctxId, Path.of(directory).normalize());
            }
            try {
                return demesne.resume() ? resumed(ctxId, demesne) : establish(ctxId, demesne, witness);
            } catch (Throwable e) {
                spawnedHandles.remove(ctxId);
                try {
                    demesne.stop();
                } catch (IncompleteShutdownException incomplete) {
                    incomplete.addSuppressed(e);
                    throw incomplete;
                } catch (Throwable stopFailure) {
                    e.addSuppressed(stopFailure);
                }
                hostedDomains.remove(ctxId);
                directories.remove(ctxId);
                throw e;
            }
        } finally {
            spawnLock.unlock();
        }
    }

    /**
     * Delegate the launched subdomain's identifier, start it and answer its handle
     */
    private SubDomainHandle establish(Digest ctxId, Demesne demesne, KeyPair witness) {
        var newSpec = subDomainSpecification.clone();
        // the receiver is a witness to the subdomain's delegated key
        var newWitnesses = new ArrayList<>(subDomainSpecification.getWitnesses());
        newWitnesses.add(new BasicIdentifier(witness.getPublic()));
        newSpec.setWitnesses(newWitnesses);
        var incp = demesne.inception(member.getIdentifier().getIdentifier().toIdent(), newSpec);
        var sigs = new HashMap<Integer, JohnHancock>();
        sigs.put(0, new Signer.SignerImpl(witness.getPrivate(), ULong.MIN).sign(incp.getSignedBytes()));
        var attached = new com.hellblazer.delos.stereotomy.event.AttachmentEvent.AttachmentImpl(sigs);
        var seal = Seal.EventSeal.construct(incp.getIdentifier(), incp.hash(dht.digestAlgorithm()),
                                            incp.getSequenceNumber().longValue());
        var builder = InteractionSpecification.newBuilder().addAllSeals(Collections.singletonList(seal));
        dht.append(AttachmentEvent.newBuilder()
                                  .setCoordinates(incp.getCoordinates().toEventCoords())
                                  .setAttachment(attached.toAttachemente())
                                  .build());
        var coords = member.getIdentifier().seal(builder);
        // the replicas of the subdomain's log look for the seal in the log of this member
        dht.append(member.kerl());

        // Create handle before commit/start - starts in STARTING status
        var handle = handleOf(ctxId, demesne, (SelfAddressingIdentifier) incp.getIdentifier());

        demesne.commit(coords.toEventCoords());
        demesne.start();
        // Handle remains in STARTING status until register() callback is invoked
        return handle;
    }

    /**
     * Start a launched subdomain that has its identifier from an earlier run
     */
    private SubDomainHandle resumed(Digest ctxId, Demesne demesne) {
        var subdomainId = demesne.getId();
        var state = dht.asKERL().getKeyState(subdomainId);
        var delegator = state == null ? null : state.getDelegatingIdentifier().orElse(null);
        if (!member.getIdentifier().getIdentifier().equals(delegator)) {
            throw new IllegalStateException(
            "Subdomain: " + subdomainId + " is not delegated by: " + member.getId() + " but: " + delegator);
        }
        var handle = handleOf(ctxId, demesne, subdomainId);
        demesne.start();
        return handle;
    }

    private SubDomainHandleImpl handleOf(Digest ctxId, Demesne demesne, SelfAddressingIdentifier subdomainId) {
        Runnable onTerminal = () -> {
            directories.remove(ctxId);
            hostedDomains.remove(ctxId);
            spawnedHandles.remove(ctxId);
        };
        SubDomainHandleImpl handle = new SubDomainHandleImpl(subdomainId, ctxId, demesne, portalEndpoint,
                                                             clientEventLoopGroup, onTerminal);
        spawnedHandles.put(ctxId, handle);
        return handle;
    }

    /**
     * @return a new, launched subdomain isolate for the parameters
     */
    protected Demesne newDemesne(DemesneParameters parameters) {
        return new JniBridge(parameters);
    }

    /**
     * Package-private accessor for testing route registration.
     * @return unmodifiable view of routes map for testing verification
     */
    Map<String, UnixDomainSocketAddress> getRoutes() {
        return Collections.unmodifiableMap(routes);
    }

    @Override
    protected void startServices() {
        super.startServices();

        // Clean up stale socket files from previous crashed instances
        cleanupStaleSocketFiles();

        // Register shutdown hook for cleanup on JVM termination (SIGTERM, SIGINT)
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // Shutdown hook already registered or JVM already shutting down - this is fine
            log.debug("Shutdown hook registration skipped: {}", e.getMessage());
        }

        try {
            portal.start();
        } catch (IOException e) {
            throw new IllegalStateException(
            "Unable to start portal, local address: " + bridge.getPath() + " on: " + params.member().getId());
        }

        // Start outer context gRPC server with both KERL and OuterContext services.
        // Separate from Portal's bridge (which handles outbound routing).
        // Subdomains connect to outerContextEndpoint for KERL operations and route registration.
        try {
            bridgeServer = NettyServerBuilder.forAddress(outerContextEndpoint)
                                             .protocolNegotiator(
                                             new DomainSocketNegotiatorHandler.DomainSocketNegotiator())
                                             .channelType(NioServerDomainSocketChannel.class)
                                             .addService(new DemesneKERLServer(dht, null))
                                             .addService(outerContextService())
                                             .workerEventLoopGroup(contextEventLoopGroup)
                                             .bossEventLoopGroup(contextEventLoopGroup)
                                             .intercept(new DomainSocketServerInterceptor())
                                             .build();
            bridgeServer.start();
            log.info("Outer context server started at: {} on: {}", outerContextEndpoint.getPath(),
                     params.member().getId());
        } catch (IOException e) {
            throw new IllegalStateException(
            "Unable to start outer context server, address: " + outerContextEndpoint.getPath() + " on: "
            + params.member().getId(), e);
        }
    }

    @Override
    public void stop() {
        spawnLock.lock(); // a spawn under way completes first, and none follows
        try {
            servicesStopped = true;
        } finally {
            spawnLock.unlock();
        }
        super.stop();
    }

    @Override
    protected void stopServices() {
        // Keep the bridge and the logs available until every child has finished.
        hostedDomains.forEach((ctxId, child) -> {
            try {
                var handle = spawnedHandles.get(ctxId);
                if (handle != null) {
                    handle.stop();
                } else { // a failed launch whose cleanup was interrupted
                    child.stop();
                    directories.remove(ctxId);
                    hostedDomains.remove(ctxId);
                }
            } catch (IncompleteShutdownException incomplete) {
                throw incomplete;
            } catch (Throwable t) {
                log.error("Error stopping subdomain: {} on: {}", ctxId, member.getId(), t);
            }
        });
        super.stopServices();

        // Remove shutdown hook since we're doing orderly shutdown
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            // JVM already shutting down - hook will still run, which is fine
            log.debug("Shutdown hook removal skipped: {}", e.getMessage());
        }

        // Shut down bridge server before portal to allow in-flight registrations to complete
        if (bridgeServer != null) {
            bridgeServer.shutdown();
            try {
                if (!bridgeServer.awaitTermination(30, TimeUnit.SECONDS)) {
                    bridgeServer.shutdownNow();
                    log.warn("Bridge server did not shutdown within 30 seconds for process: {}", member.getId());
                }
            } catch (InterruptedException e) {
                bridgeServer.shutdownNow();
                Thread.currentThread().interrupt();
                return;
            }
        }

        portal.close(Duration.ofSeconds(30));
        var portalELG = portalEventLoopGroup.shutdownGracefully();
        var serverELG = contextEventLoopGroup.shutdownGracefully();
        var clientELG = clientEventLoopGroup.shutdownGracefully();
        try {
            if (!clientELG.await(30, TimeUnit.SECONDS)) {
                log.warn("Client event loop group did not shutdown within 30 seconds for process: {}", member.getId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            if (!serverELG.await(30, TimeUnit.SECONDS)) {
                log.warn("Server event loop group did not shutdown within 30 seconds for process: {}", member.getId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            if (!portalELG.await(30, TimeUnit.SECONDS)) {
                log.warn("Portal event loop group did not shutdown within 30 seconds for process: {}", member.getId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Clean up Unix domain socket files
        cleanupSocketFiles();
    }

    private ManagedChannel handler(UnixDomainSocketAddress address) {
        return NettyChannelBuilder.forAddress(address)
                                  .withOption(ChannelOption.TCP_NODELAY, true)
                                  .executor(executor)
                                  .eventLoopGroup(clientEventLoopGroup)
                                  .channelType(channelType)
                                  .keepAliveTime(1, TimeUnit.SECONDS)
                                  .usePlaintext()
                                  .build();
    }

    private BindableService outerContextService() {
        return new OuterContextServer(new OuterContextService() {

            @Override
            public void deregister(Digeste context) {
                Digest ctxId = Digest.from(context);
                String routingKey = qb64(ctxId);
                UnixDomainSocketAddress removed = routes.remove(routingKey);
                // Deregistration withdraws the route. The handle still owns the child until stop completes.
                if (removed != null) {
                    log.info("Deregistered route for context: {} path: {}", routingKey, removed.getPath());
                } else {
                    log.warn("Attempted to deregister non-existent route for context: {}", routingKey);
                }
            }

            @Override
            public void register(SubContext context) {
                String routingKey = qb64(Digest.from(context.getContext()));
                Digest ctxId = Digest.from(context.getContext());
                UnixDomainSocketAddress address = UnixDomainSocketAddress.of(context.getPortalAddress());
                long registrationTime = System.currentTimeMillis();
                UnixDomainSocketAddress previous = routes.put(routingKey, address);

                if (previous != null) {
                    log.warn("Route registration replaced existing route for context: {} old: {} new: {} at: {}",
                             routingKey, previous.getPath(), address.getPath(), registrationTime);
                } else {
                    log.info("Registered route for context: {} path: {} at: {}", routingKey, address.getPath(),
                             registrationTime);
                }

                // Mark subdomain as running now that route is registered
                SubDomainHandleImpl handle = spawnedHandles.get(ctxId);
                if (handle != null) {
                    handle.markRunning();
                    log.debug("Marked subdomain {} as RUNNING after route registration", routingKey);
                }
            }
        }, null);
    }

    /**
     * Clean up stale Unix domain socket files from previous crashed instances.
     * <p>
     * Called during startup to remove socket files that may have been left behind by abnormal termination
     * (crash, SIGKILL, power loss). Uses file age to determine staleness - files older than 5 minutes
     * are considered stale and safe to delete.
     */
    private void cleanupStaleSocketFiles() {
        if (!Files.exists(communicationsDirectory)) {
            log.debug("Communications directory does not exist, skipping stale socket cleanup: {}",
                      communicationsDirectory);
            return;
        }

        try (var files = Files.list(communicationsDirectory)) {
            var staleThreshold = Instant.now().minus(Duration.ofMinutes(5));

            files.filter(Files::isRegularFile)
                 .filter(path -> {
                     try {
                         var lastModified = Files.getLastModifiedTime(path).toInstant();
                         return lastModified.isBefore(staleThreshold);
                     } catch (IOException e) {
                         log.warn("Unable to check modification time for socket file: {}", path, e);
                         return false;
                     }
                 })
                 .forEach(path -> {
                     try {
                         Files.deleteIfExists(path);
                         log.info("Cleaned up stale socket file: {}", path);
                     } catch (IOException e) {
                         log.warn("Failed to delete stale socket file: {}", path, e);
                     }
                 });
        } catch (IOException e) {
            log.warn("Failed to list communications directory for stale socket cleanup: {}", communicationsDirectory,
                     e);
        }
    }

    /**
     * Clean up Unix domain socket files created by this ProcessContainerDomain.
     * <p>
     * Called during:
     * <ul>
     *   <li>Normal shutdown via {@link #stopServices()}</li>
     *   <li>Abnormal shutdown via JVM shutdown hook (SIGTERM, SIGINT)</li>
     * </ul>
     * <p>
     * Deletes the bridge and portal endpoint socket files. Subdomain socket files are cleaned up
     * by their respective Demesne instances.
     */
    private void cleanupSocketFiles() {
        deleteSocketFile(bridge.getPath());
        deleteSocketFile(outerContextEndpoint.getPath());
        deleteSocketFile(portalEndpoint.getPath());
    }

    /**
     * Delete a Unix domain socket file.
     *
     * @param path socket file path
     */
    private void deleteSocketFile(Path path) {
        try {
            if (Files.deleteIfExists(path)) {
                log.debug("Deleted socket file: {}", path);
            }
        } catch (IOException e) {
            log.warn("Failed to delete socket file: {}", path, e);
        }
    }
}
