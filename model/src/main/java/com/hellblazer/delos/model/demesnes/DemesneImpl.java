/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model.demesnes;

import com.hellblazer.delos.archipelago.Enclave;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demesne.proto.DemesneIdentity;
import com.hellblazer.delos.demesne.proto.DemesneParameters;
import com.hellblazer.delos.demesne.proto.SubContext;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.IdentifierMember;
import com.hellblazer.delos.model.DelegatedDomain;
import com.hellblazer.delos.model.Domain;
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
import com.hellblazer.delos.stereotomy.jks.FileKeyStore;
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
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.UnixDomainSocketAddress;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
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

    // What there is in the directory of a demesne
    private static final String BLOCKS      = "blocks";
    private static final String CHECKPOINTS = "checkpoints";
    private static final String IDENTITY    = "identity";
    private static final String KEYS        = "keys.p12";
    private static final String STATE       = "state";

    private final    Executor               executor = Executors.newVirtualThreadPerTaskExecutor();
    private final    KERL.AppendKERL        kerl;
    private final    OuterContextClient     outer;
    private final    ManagedChannel         outerChannel;
    private final    DemesneParameters      parameters;
    private final    Path                   directory; // or null: all is in memory
    private final    AtomicBoolean          started  = new AtomicBoolean();
    private          boolean                stopping;
    private          boolean                stopped;
    private final    Thoth                  thoth;
    private final    DynamicContext<Member> context;
    private volatile DelegatedDomain              domain;
    private volatile Enclave                enclave;
    private volatile Router                 router;

    public DemesneImpl(DemesneParameters parameters) throws GeneralSecurityException, IOException {
        assert parameters.hasContext() : "Must define context id";
        this.parameters = parameters;
        context = DynamicContext.newBuilder().setId(Digest.from(parameters.getContext())).build();
        final var entropy = SecureRandom.getInstanceStrong();
        directory = parameters.getDirectory().isEmpty() ? null : Path.of(parameters.getDirectory());
        final var keys = directory == null ? keysInMemory(entropy)
                                           : keysOf(directory, parameters.getSecret().toByteArray());

        final var outerContextAddress = commDirectory().resolve(parameters.getParent()).toFile();
        outerChannel = outerChannel(outerContextAddress);
        outer = new OuterContextClient(outerChannel, null);
        kerl = kerlFrom(outerContextAddress);
        Stereotomy stereotomy = new StereotomyImpl(keys, kerl, entropy);

        thoth = new Thoth(stereotomy, established -> keepIdentity(established.getIdentifier()));
    }

    private static StereotomyKeyStore keysInMemory(SecureRandom entropy) throws GeneralSecurityException, IOException {
        final var pwd = new byte[64];
        entropy.nextBytes(pwd);
        final var password = Hex.hexChars(pwd);
        final var keystore = KeyStore.getInstance("JCEKS");
        keystore.load(null, password);
        return new JksKeyStore(keystore, () -> password);
    }

    private static StereotomyKeyStore keysOf(Path directory, byte[] secret)
    throws GeneralSecurityException, IOException {
        if (secret.length == 0) {
            throw new IllegalArgumentException("No secret for the keys in: " + directory);
        }
        if (!directory.isAbsolute()) {
            // started from another place, the demesne would find nothing there and become another member
            throw new IllegalArgumentException("Not an absolute path: " + directory);
        }
        createPrivate(directory);
        final var file = directory.resolve(KEYS).toFile();
        final var password = Hex.hexChars(secret);
        final var keystore = KeyStore.getInstance("PKCS12");
        if (file.exists()) {
            try (var stored = new FileInputStream(file)) {
                keystore.load(stored, password);
            }
        } else if (Files.exists(directory.resolve(IDENTITY))) {
            throw new IllegalStateException("There is an identity without its keys in: " + directory);
        } else {
            keystore.load(null, password);
        }
        return new FileKeyStore(keystore, () -> password, file);
    }

    /** Only the owner may look in, where the file system knows owners */
    private static void createPrivate(Path directory) throws IOException {
        final var owners = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        final var mine = PosixFilePermissions.fromString("rwx------");
        if (Files.isDirectory(directory)) {
            if (owners && !mine.containsAll(Files.getPosixFilePermissions(directory))) {
                throw new IllegalArgumentException("Others than the owner may use: " + directory);
            }
            return;
        }
        Files.createDirectories(directory.getParent());
        if (owners) {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(mine));
        } else {
            Files.createDirectory(directory);
        }
        sync(directory.getParent());
    }

    @Override
    public boolean active() {
        final var current = domain;
        return current != null && current.active();
    }

    @Override
    public void commit(EventCoords coordinates) {
        thoth.commit(EventCoordinates.from(coordinates));
        if (domain == null) { // a rotation is committed too, and the domain goes on with it
            establish();
        }
    }

    /** Make the domain of the identifier */
    private void establish() {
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
        if (directory != null && Files.exists(directory.resolve(IDENTITY))) {
            throw new IllegalStateException("There is an identity already in: " + directory);
        }
        var identifier = (SelfAddressingIdentifier) Identifier.from(id);
        return thoth.inception(identifier, specification);
    }

    @Override
    public boolean resume() {
        if (directory == null) {
            return false;
        }
        final var kept = directory.resolve(IDENTITY);
        if (!Files.exists(kept)) {
            return false;
        }
        final DemesneIdentity identity;
        try {
            identity = DemesneIdentity.parseFrom(Files.readAllBytes(kept));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read: " + kept, e);
        }
        final var of = Digest.from(identity.getContext());
        if (!context.getId().equals(of)) {
            throw new IllegalStateException(
            "The directory: " + directory + " is that of context: " + of + " and not of: " + context.getId());
        }
        thoth.resume((SelfAddressingIdentifier) Identifier.from(identity.getIdentifier()));
        return true;
    }

    /** The host has sealed the inception, so from now on this is who the demesne is */
    private void keepIdentity(SelfAddressingIdentifier identifier) {
        if (directory == null) {
            return;
        }
        final var kept = directory.resolve(IDENTITY);
        final var written = directory.resolve(IDENTITY + ".tmp");
        try {
            try (var file = new FileOutputStream(written.toFile())) {
                file.write(DemesneIdentity.newBuilder()
                                          .setIdentifier(identifier.toIdent())
                                          .setContext(context.getId().toDigeste())
                                          .build()
                                          .toByteArray());
                file.getFD().sync();
            }
            Files.move(written, kept, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sync(directory);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot store: " + kept, e);
        }
    }

    /** The new name of a file is on the disk once its directory is. Not every file system can open a directory for it */
    private static void sync(Path directory) {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            log.debug("Cannot sync the directory: {}", directory, e);
        }
    }

    @Override
    public DelegatedRotationEvent rotate(RotationSpecification.Builder specification) {
        return thoth.rotate(specification);
    }

    @Override
    public synchronized void start() {
        if (stopping) {
            throw new IllegalStateException("Stopped: " + context.getId());
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (domain == null && thoth.isEstablished()) {
            establish(); // resumed
        }
        final var current = domain;
        if (current == null) {
            log.error("Inception has not occurred");
        } else {
            current.start();
        }
    }

    @Override
    public synchronized void stop() {
        if (stopped) {
            return;
        }
        stopping = true;
        try {
            final var current = domain;
            if (current != null) {
                // Cooperative deregistration: remove routes before stopping domain
                try {
                    outer.deregister(context.getId().toDigeste());
                } catch (Exception e) {
                    log.warn("Failed to deregister context {} during stop", context.getId(), e);
                }
                current.stop(); // also if it was not started: its files are open
            }
        } catch (Domain.IncompleteShutdownException e) {
            throw e;
        } catch (RuntimeException | Error e) {
            closeServices();
            throw e;
        }
        closeServices();
    }

    private void closeServices() {
        if (router != null) {
            router.close(Duration.ofSeconds(1));
        }
        if (enclave != null) {
            enclave.close();
        }
        outerChannel.shutdown();
        stopped = true;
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

    private ManagedChannel outerChannel(File address) {
        return NettyChannelBuilder.forAddress(UnixDomainSocketAddress.of(address.toPath()))
                                  .withOption(ChannelOption.TCP_NODELAY, true)
                                  .executor(executor)
                                  .intercept(clientInterceptor(context.getId()))
                                  .eventLoopGroup(eventLoopGroup)
                                  .channelFactory(channelFactory)
                                  .usePlaintext()
                                  .build();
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
        router = enclave.router();
        return RuntimeParameters.newBuilder()
                                .setCommunications(router)
                                .setKerl(member::kerl)
                                .setContext(context)
                                .setFoundation(parameters.getFoundation());
    }

    private DelegatedDomain subdomainFrom(DemesneParameters parameters, ControlledIdentifierMember member,
                                    DynamicContext<Member> context) {
        final var gossipInterval = parameters.getGossipInterval();
        final var interval = gossipInterval.getSeconds() != 0 || gossipInterval.getNanos() != 0 ? Duration.ofSeconds(
        gossipInterval.getSeconds(), gossipInterval.getNanos()) : DEFAULT_GOSSIP_INTERVAL;
        final var runtime = runtimeParameters(parameters, member, context);
        if (directory == null) {
            return new DelegatedDomain(member, Parameters.newBuilder(), runtime, parameters.getMaxTransfer(), interval,
                                       parameters.getFalsePositiveRate(), kerl);
        }
        final var stored = Parameters.newBuilder()
                                     .setMvBuilder(new Parameters.MvStoreBuilder().setFileName(
                                     directory.resolve(BLOCKS).toFile()));
        return new DelegatedDomain(member, stored, "jdbc:h2:file:" + directory.resolve(STATE).toAbsolutePath(),
                                   directory.resolve(CHECKPOINTS), runtime, parameters.getMaxTransfer(), interval,
                                   parameters.getFalsePositiveRate(), kerl);
    }
}
