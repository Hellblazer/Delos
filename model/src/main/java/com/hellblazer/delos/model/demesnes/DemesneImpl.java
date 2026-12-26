/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import com.hellblazer.delos.archipelago.Enclave;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.IdentifierMember;
import com.hellblazer.delos.model.DelegatedDomain;
import com.hellblazer.delos.model.demesnes.comm.OuterContextClient;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.event.DelegatedInceptionEvent;
import com.hellblazer.delos.stereotomy.event.DelegatedRotationEvent;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.IdentifierSpecification.Builder;
import com.hellblazer.delos.stereotomy.identifier.spec.RotationSpecification;
import com.hellblazer.delos.stereotomy.jks.JksKeyStore;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.CommonKERLClient;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLAdapter;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KERLServiceGrpc;
import com.hellblazer.delos.thoth.Thoth;
import com.hellblazer.delos.utils.Hex;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.NettyChannelBuilder;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.net.UnixDomainSocketAddress;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDomainSocketChannel;


import static com.hellblazer.delos.archipelago.RouterImpl.clientInterceptor;

/**
 * Isolate for the Delos DelegatedDomain stack
 *
 * @author hal.hildebrand
 */
public class DemesneImpl implements Demesne {
    /**
     * Pure Java NIO transport for Unix domain sockets.
     * Uses Netty's NIO implementation with JEP 380 for peer credentials.
     * Works in all contexts including GraalVM isolates.
     */
    private static final io.netty.channel.ChannelFactory<NioDomainSocketChannel> channelFactory  = NioDomainSocketChannel::new;
    private static final Duration                                      DEFAULT_GOSSIP_INTERVAL = Duration.ofMillis(5);
    private static final EventLoopGroup                                eventLoopGroup          = new NioEventLoopGroup();
    private static final Logger                                        log                     = LoggerFactory.getLogger(DemesneImpl.class);

    private final    Executor               executor = Executors.newVirtualThreadPerTaskExecutor();
    private final    KERL.AppendKERL        kerl;
    private final    OuterContextClient     outer;
    private final    DemesneParameters      parameters;
    private final    AtomicBoolean          started  = new AtomicBoolean();
    private final    Thoth                  thoth;
    private final    DynamicContext<Member> context;
    private volatile DelegatedDomain              domain;
    private volatile Enclave                enclave;

    public DemesneImpl(DemesneParameters parameters) throws GeneralSecurityException, IOException {
        assert parameters.hasContext() : "Must define context id";
        this.parameters = parameters;
        context = DynamicContext.newBuilder().setId(Digest.from(parameters.getContext())).build();
        final var commDirectory = commDirectory();
        var outerContextAddress = commDirectory.resolve(parameters.getParent()).toFile();

        outer = outerFrom(outerContextAddress);
        final var pwd = new byte[64];
        final var entropy = SecureRandom.getInstanceStrong();
        entropy.nextBytes(pwd);
        final var password = Hex.hexChars(pwd);
        final Supplier<char[]> passwordProvider = () -> password;
        final var keystore = KeyStore.getInstance("JCEKS");

        keystore.load(null, password);

        kerl = kerlFrom(outerContextAddress);
        Stereotomy stereotomy = new StereotomyImpl(new JksKeyStore(keystore, passwordProvider), kerl, entropy);

        thoth = new Thoth(stereotomy);
    }

    @Override
    public boolean active() {
        final var current = domain;
        return current != null && current.active();
    }

    @Override
    public void commit(EventCoords coordinates) {
        thoth.commit(EventCoordinates.from(coordinates));
        final var commDirectory = commDirectory();
        var outerContextAddress = commDirectory.resolve(parameters.getParent()).toFile();

        context.activate(thoth.member());

        log.info("Creating Demesne: {} bridge: {} on: {}", context.getId(), outerContextAddress,
                 thoth.member().getId());

        enclave = new Enclave(thoth.member(), UnixDomainSocketAddress.of(outerContextAddress.toPath()),
                              UnixDomainSocketAddress.of(commDirectory.resolve(parameters.getPortal())),
                              this::registerContext);
        domain = subdomainFrom(parameters, thoth.member(), context);
    }

    @Override
    public SelfAddressingIdentifier getId() {
        return thoth.identifier();
    }

    @Override
    public DelegatedInceptionEvent inception(Ident id, Builder<SelfAddressingIdentifier> specification) {
        var identifier = (SelfAddressingIdentifier) Identifier.from(id);
        return thoth.inception(identifier, specification);
    }

    @Override
    public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
        return thoth.rotate(specification);
    }

    @Override
    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        final var current = domain;
        if (current == null) {
            log.error("Inception has not occurred");
        } else {
            current.start();
        }
    }

    @Override
    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        // Cooperative deregistration: remove routes before stopping domain
        try {
            outer.deregister(context.getId().toDigeste());
        } catch (Exception e) {
            log.warn("Failed to deregister context {} during stop", context.getId(), e);
        }
        final var current = domain;
        if (current != null) {
            current.stop();
        }
    }

    @Override
    public void viewChange(Digest viewId, List<EventCoordinates> joining, List<Digest> leaving) {
        joining.forEach(coords -> context.activate(
        new IdentifierMember(coords.getIdentifier().getDigest(kerl.getDigestAlgorithm()),
                             new KerlVerifier<>(coords.getIdentifier(), kerl))));
        leaving.forEach(context::remove);
    }

    private Path commDirectory() {
        return Path.of(
        parameters.getCommDirectory().isEmpty() ? System.getProperty("user.home") : parameters.getCommDirectory());
    }

    private CachingKERL kerlFrom(File address) {
        Digest kerlContext = context.getId();
        final var serverAddress = UnixDomainSocketAddress.of(address.toPath());
        log.info("Kerl context: {} address: {}", kerlContext, serverAddress);
        return kerlOver(() -> NettyChannelBuilder.forAddress(serverAddress)
                                                 .withOption(ChannelOption.TCP_NODELAY, true)
                                                 .executor(executor)
                                                 .intercept(clientInterceptor(kerlContext))
                                                 .eventLoopGroup(eventLoopGroup)
                                                 .channelFactory(channelFactory)
                                                 .keepAliveTime(1, TimeUnit.SECONDS)
                                                 .usePlaintext()
                                                 .build());
    }

    /**
     * The log of the process, over a channel for each call. A call that fails throws, as {@link Unanswered}: the log of
     * the process may well have what was asked for
     */
    static CachingKERL kerlOver(Supplier<ManagedChannel> channels) {
        return new CachingKERL(f -> {
            ManagedChannel channel = null;
            try {
                channel = channels.get();
                var stub = KERLServiceGrpc.newBlockingStub(channel);
                return f.apply(new KERLAdapter(new CommonKERLClient(stub, null), DigestAlgorithm.DEFAULT));
            } catch (StatusRuntimeException e) {
                throw new LogsUnavailableException("The log of the process did not answer: " + e.getStatus(), e);
            } finally {
                if (channel != null) {
                    channel.shutdown();
                }
            }
        });
    }

    private OuterContextClient outerFrom(File address) {
        return new OuterContextClient(NettyChannelBuilder.forAddress(UnixDomainSocketAddress.of(address.toPath()))
                                                         .withOption(ChannelOption.TCP_NODELAY, true)
                                                         .executor(executor)
                                                         .intercept(clientInterceptor(context.getId()))
                                                         .eventLoopGroup(eventLoopGroup)
                                                         .channelFactory(channelFactory)
                                                         .usePlaintext()
                                                         .build(), null);
    }

    private void registerContext(Digest ctxId) {
        // Validate and normalize portal path to prevent directory traversal attacks
        Path commDir = commDirectory();
        Path portalPath = commDir.resolve(parameters.getPortal()).normalize();

        // Security: Ensure portal path stays within communications directory
        if (!portalPath.startsWith(commDir)) {
            throw new SecurityException(
            "Portal path outside communications directory: " + portalPath + " (expected within: " + commDir + ")");
        }

        // Validate Unix socket path length (104 chars on macOS, 108 on Linux)
        String portalPathStr = portalPath.toString();
        String os = System.getProperty("os.name").toLowerCase();
        if (portalPathStr.length() > 104) {
            if (os.contains("mac")) {
                throw new IllegalArgumentException(
                "Portal path length (" + portalPathStr.length() + ") exceeds macOS limit (104 chars): " + portalPathStr);
            }
            log.warn("Portal path length ({}) exceeds macOS limit (104 chars): {}", portalPathStr.length(),
                     portalPathStr);
        }

        outer.register(SubContext.newBuilder()
                                 .setEnclave(context.getId().toDigeste())
                                 .setContext(ctxId.toDigeste())
                                 .setPortalAddress(portalPathStr)
                                 .build());

        log.info("Registered subdomain context: {} with portal: {}", ctxId, portalPathStr);
    }

    private RuntimeParameters.Builder runtimeParameters(DemesneParameters parameters, ControlledIdentifierMember member,
                                                        DynamicContext<Member> context) {
        final var current = enclave;
        return RuntimeParameters.newBuilder()
                                .setCommunications(current.router())
                                .setKerl(member::kerl)
                                .setContext(context)
                                .setFoundation(parameters.getFoundation());
    }

    private DelegatedDomain subdomainFrom(DemesneParameters parameters, ControlledIdentifierMember member,
                                    DynamicContext<Member> context) {
        final var gossipInterval = parameters.getGossipInterval();
        final var interval = gossipInterval.getSeconds() != 0 || gossipInterval.getNanos() != 0 ? Duration.ofSeconds(
        gossipInterval.getSeconds(), gossipInterval.getNanos()) : DEFAULT_GOSSIP_INTERVAL;
        return new DelegatedDomain(member, Parameters.newBuilder(), runtimeParameters(parameters, member, context),
                             parameters.getMaxTransfer(), interval, parameters.getFalsePositiveRate(), kerl);
    }
}
