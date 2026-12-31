/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo;

import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.fireflies.MicrometerFireflyMetrics;
import com.hellblazer.delos.fireflies.View;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import io.netty.handler.ssl.ClientAuth;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.*;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;

/**
 * Main entry point for a containerized Delos node with MTLS networking.
 * <p>
 * This class initializes the Fireflies membership service and CHOAM consensus,
 * participating in the distributed system according to its configured role
 * (bootstrap, kernel, or member).
 * <p>
 * Features:
 * <ul>
 *   <li>KERI identity management via Stereotomy</li>
 *   <li>MTLS (mutual TLS) for secure gRPC communication</li>
 *   <li>MTLS-based identity discovery - extracts KERI identity from TLS certificates</li>
 *   <li>Fireflies membership and gossip overlay</li>
 *   <li>CHOAM consensus and state machine replication</li>
 *   <li>Three-tier bootstrap pattern support</li>
 *   <li>Prometheus metrics endpoint</li>
 * </ul>
 * <p>
 * Bootstrap Sequence:
 * <ol>
 *   <li>The founders, which are the bootstrap and kernel nodes, form the genesis block</li>
 *   <li>Member nodes join after genesis and synchronize state</li>
 *   <li>CHOAM starts after Fireflies view is active</li>
 * </ol>
 *
 * @author hal.hildebrand
 */
public class DelosNode {
    private static final Logger log = LoggerFactory.getLogger(DelosNode.class);

    private final NodeConfig config;
    private final SimpleMeterRegistry metrics;
    private final AtomicBoolean running = new AtomicBoolean(false);

    // Endpoint registry for member-to-endpoint resolution
    private final Map<Digest, String> endpointRegistry = new ConcurrentHashMap<>();

    private ControlledIdentifierMember member;
    private MemberCertificate certificate;
    private KnownKeys keys;
    private Router communications;
    private View view;
    private CHOAM choam;
    private DynamicContext<Member> choamContext;
    /* The last view change CHOAM has not been told of, and whether it can be */
    private ViewChange pendingChange;
    private boolean followsViews = false;
    private MemKERL kerl;
    private PrometheusMeterRegistry prometheusRegistry;
    private HttpServer prometheusServer;
    private HttpServer discoveryServer;
    private ExecutorService executor;

    public DelosNode(NodeConfig config) {
        this.config = config;
        this.metrics = new SimpleMeterRegistry();
    }

    public static void main(String[] args) {
        log.info("=== Delos Node Starting ===");

        try {
            var config = NodeConfig.fromEnvironment();
            log.info("Configuration: {}", config);

            var node = new DelosNode(config);

            // Register shutdown hook
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                log.info("Shutdown signal received");
                node.stop();
            }));

            // Initialize and start
            node.initialize();
            node.start();

            // Block until stopped
            node.awaitTermination();

        } catch (Exception e) {
            log.error("Fatal error starting Delos node", e);
            System.exit(1);
        }
    }

    /**
     * Initialize node components (identity, certificates, routers, view).
     */
    public void initialize() throws Exception {
        log.info("Initializing {} node: {}", config.nodeType(), config.nodeId());

        // Create executor for async operations
        executor = Executors.newVirtualThreadPerTaskExecutor();

        // Create this node's KERI identity
        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var identifier = identifierOf(config.nodeId(), kerl);
        member = new ControlledIdentifierMember(identifier);
        log.info("Node identity created: {}", member.getId());

        // X.509 certificates from the KERI identity, a new one when its keys change
        certificate = new MemberCertificate(member, Duration.ofDays(365));
        // The keys of the others are those of the first log that comes with a valid statement, and a restart forgets which
        // log was first. A node that is to be safe from one that has stolen keys keeps the logs on disk and compares a new
        // one with what others have of it, see ProcessDomain
        keys = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT), (_, _) -> FirstSight.Verdict.TAKE);

        // Register our own endpoint
        endpointRegistry.put(member.getId(), config.getEndpoint());

        // Create dynamic context for membership
        var ctxBuilder = DynamicContext.<Participant>newBuilder()
            .setBias(config.bias())
            .setpByz(config.pByz())
            .setCardinality(config.cardinality());
        DynamicContext<Participant> context = ctxBuilder.build();

        // Create endpoint provider for MTLS
        EndpointProvider ep = new StandardEpProvider(
            config.getEndpoint(),
            ClientAuth.REQUIRE,
            new StereotomyValidator(keys),
            this::resolveEndpoint
        );

        // Create MTLS router
        var cacheBuilder = ServerConnectionCache.newBuilder()
            .setTarget(30)
            .setMetrics(new MicrometerServerConnectionCacheMetrics(metrics));

        communications = new MtlsServer(member, ep, certificate, keys)
            .router(cacheBuilder, executor);

        // Create Fireflies parameters
        // MaxReseedDepth increased from default 30 to handle rapid cluster formation
        // MaximumTxfr set to cardinality for fast gossip propagation (from ChurnTest)
        var ffParams = com.hellblazer.delos.fireflies.Parameters.newBuilder()
            .setMaxPending(20)
            .setMaximumTxfr(config.cardinality())
            .setSeedingTimout(config.seedingTimeout())
            .setMaxReseedDepth(50)
            .build();

        // Create Fireflies metrics
        var ffMetrics = new MicrometerFireflyMetrics(context.getId(), metrics);

        // Create the view with real network endpoint
        view = new View(
            context,
            member,
            config.getEndpoint(),
            EventValidation.NONE,
            keys,
            communications,
            ffParams,
            DigestAlgorithm.DEFAULT,
            ffMetrics
        );

        // Initialize CHOAM consensus
        initializeCHOAM();
        view.register("DelosNode", this::viewChanged);

        log.info("Node initialization complete");
    }

    /**
     * The identity of the node with this id. Anyone can make it from the id, which will do for a demonstration only: the
     * nodes can tell who the founders are without having met them.
     */
    static ControlledIdentifier<SelfAddressingIdentifier> identifierOf(String nodeId, MemKERL kerl)
    throws NoSuchAlgorithmException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(nodeId.getBytes(StandardCharsets.UTF_8));
        return new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
    }

    /** Who forms the genesis. The same on every node, as they have the same settings */
    static Founding foundingOf(List<String> nodeIds, Digest settings) throws NoSuchAlgorithmException {
        var founders = new ArrayList<Digest>();
        for (var nodeId : nodeIds) {
            founders.add(new ControlledIdentifierMember(
            identifierOf(nodeId, new MemKERL(DigestAlgorithm.DEFAULT))).getId());
        }
        return new Founding(founders, settings, DigestAlgorithm.DEFAULT.getOrigin());
    }

    /** The settings of CHOAM, the same on all nodes */
    protected com.hellblazer.delos.choam.Parameters.Builder choamParameters() {
        return com.hellblazer.delos.choam.Parameters.newBuilder()
            .setGossipDuration(config.gossipDuration())
            .setBootstrap(com.hellblazer.delos.choam.Parameters.BootstrapParameters.newBuilder()
                .setGossipDuration(config.gossipDuration())
                .build())
            .setProducer(com.hellblazer.delos.choam.Parameters.ProducerParameters.newBuilder()
                .setGossipDuration(config.gossipDuration())
                .setBatchInterval(Duration.ofMillis(100))
                .setMaxBatchByteSize(1024 * 1024)
                .setMaxBatchCount(10_000)
                .setEthereal(Config.newBuilder()
                    .setNumberOfEpochs(3)
                    .setEpochLength(11))
                .build())
            .setCheckpointBlockDelta(100)
            // Nodes of the demonstration keep nothing. A founder that restarts while the group forms could sign twice
            .setFoundWithoutStore(true);
    }

    /** The metrics of CHOAM and of what it uses, or null for none */
    protected ChoamMetrics choamMetrics(Digest context, MeterRegistry registry) {
        return null;
    }

    /** What a node does with the transactions. This one acknowledges them */
    protected TransactionExecutor processor() {
        return (_, _, _, f) -> {
            if (f != null) {
                f.completeAsync(Object::new, executor);
            }
        };
    }

    /**
     * Initialize CHOAM consensus layer.
     */
    private void initializeCHOAM() throws NoSuchAlgorithmException {
        // Create separate DynamicContext for CHOAM
        // This context tracks consensus committee membership
        choamContext = DynamicContext.<Member>newBuilder()
            .setBias(config.bias())
            .setpByz(config.pByz())
            .setCardinality(config.cardinality())
            .build();

        var choamParams = choamParameters();
        // Each node works this out, as all run one build and configuration. A group that is to last is given one founding
        choamParams.setFounding(foundingOf(config.founders(), choamParams.settings(_ -> List.of())));

        // Set the signer for Ethereal consensus
        choamParams.getProducer().ethereal().setSigner((SigningMember) member);

        // Build CHOAM with runtime parameters
        choam = new CHOAM(choamParams.build(
            com.hellblazer.delos.choam.Parameters.RuntimeParameters.newBuilder()
                .setMember((SigningMember) member)
                .setCommunications(communications)
                .setProcessor(processor())
                // the processor keeps no state, so a checkpoint has none to restore
                .setRestorer(com.hellblazer.delos.choam.Parameters.RuntimeParameters.NOOP_RESTORER)
                .setContext(choamContext)
                .setMetrics(choamMetrics(choamContext.getId(), metrics))
                .build()));

        log.info("CHOAM initialized: founder={}", config.isGenesisNode());
    }

    /**
     * Start the node and join the cluster.
     */
    public void start() throws Exception {
        if (!running.compareAndSet(false, true)) {
            log.warn("Node already running");
            return;
        }

        log.info("Starting node: {}", config.nodeId());

        // Start health check server for Docker
        startDiscoveryServer();

        // Start MTLS router
        communications.start();

        // Start Prometheus metrics server
        startPrometheusServer();

        // Resolve seeds and start view
        var countdown = new CountDownLatch(1);
        var seeds = resolveSeeds();

        log.info("Starting Fireflies view with {} seeds, endpoint: {}", seeds.size(), config.getEndpoint());

        view.start(
            () -> {
                log.info("View activated - node is now part of the cluster");
                countdown.countDown();
            },
            config.gossipDuration(),
            seeds
        );

        // Wait for activation
        var timeout = config.seedingTimeout().toSeconds();
        if (!countdown.await(timeout, TimeUnit.SECONDS)) {
            log.warn("View activation timed out after {} seconds", timeout);
        }

        // Start CHOAM after Fireflies is active
        startCHOAM();
        if (!config.transactionInterval().isZero()) {
            executor.execute(this::submitTransactions);
        }

        log.info("Node started successfully");
        logStatus();
    }

    /**
     * Start CHOAM consensus after Fireflies view is active. The founders form the genesis once they know each other,
     * whichever other nodes are there by then.
     */
    private void startCHOAM() {
        choamContext.activate(member);
        var ffContext = view.getContext();
        if (ffContext != null) {
            ffContext.active().map(m -> (Member) m).forEach(choamContext::activate);
        }
        log.info("Members in CHOAM context (founder={}): {}", config.isGenesisNode(),
                 choamContext.active().map(Member::getId).sorted().toList());
        followViews();

        // Start CHOAM
        choam.start();
        log.info("CHOAM started");

        // Wait for CHOAM to become active (consensus reached)
        if (config.isGenesisNode()) {
            // Genesis nodes wait for consensus to form
            var choamActive = waitForCHOAMActive(30_000);
            if (choamActive) {
                log.info("CHOAM consensus active");
            } else {
                log.warn("CHOAM did not become active within timeout");
            }
        }
    }

    /**
     * Keep the chain going. A transaction that fails is only counted, as some do around a view change.
     */
    private void submitTransactions() {
        long submitted = 0;
        while (running.get()) {
            try {
                Thread.sleep(config.transactionInterval());
                if (choam.active()) {
                    var transaction = StringValue.of(config.nodeId() + ":" + submitted++);
                    choam.getSession().submit(transaction, Duration.ofSeconds(30)).whenComplete((_, failure) -> {
                        if (failure != null) {
                            log.info("Transaction failed: {}", failure.toString());
                        }
                    });
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.info("Transaction refused: {}", e.toString());
            }
        }
    }

    /**
     * What this node has of the chain: its height, or -1, whether it goes on, and the hash of the block at a height
     */
    private String chainAt(long height) {
        var head = choam.currentHeight();
        var hash = choam.getBlockStore().hash(ULong.valueOf(height));
        return "height=%s\nhalted=%s\nhash=%s\n".formatted(head == null ? -1 : head, choam.halted().isPresent(),
                                                          hash == null ? "" : QualifiedBase64.qb64(hash));
    }

    /**
     * Tell CHOAM of the view changes, so that it sends its blocks to the nodes that join and can seat them.
     */
    private synchronized void followViews() {
        followsViews = true;
        if (pendingChange != null) {
            choam.rotateViewKeys(pendingChange);
            pendingChange = null;
        }
    }

    private synchronized void viewChanged(ViewChange change) {
        if (followsViews) {
            choam.rotateViewKeys(change);
        } else {
            pendingChange = change;
        }
    }

    /**
     * Wait for CHOAM to become active (consensus reached).
     */
    private boolean waitForCHOAMActive(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (choam.active()) {
                return true;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return choam.active();
    }

    /**
     * Stop the node gracefully.
     */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }

        log.info("Stopping node: {}", config.nodeId());

        try {
            if (choam != null) {
                choam.stop();
            }
        } catch (Exception e) {
            log.warn("Error stopping CHOAM", e);
        }

        try {
            if (view != null) {
                view.stop();
            }
        } catch (Exception e) {
            log.warn("Error stopping view", e);
        }

        try {
            if (communications != null) {
                communications.close(Duration.ofSeconds(5));
            }
        } catch (Exception e) {
            log.warn("Error closing communications", e);
        }

        try {
            if (discoveryServer != null) {
                discoveryServer.stop(1);
            }
        } catch (Exception e) {
            log.warn("Error stopping discovery server", e);
        }

        try {
            if (prometheusServer != null) {
                prometheusServer.stop(1);
            }
        } catch (Exception e) {
            log.warn("Error stopping Prometheus server", e);
        }

        try {
            if (prometheusRegistry != null) {
                prometheusRegistry.close();
            }
        } catch (Exception e) {
            log.warn("Error closing Prometheus registry", e);
        }

        try {
            if (executor != null) {
                executor.shutdown();
            }
        } catch (Exception e) {
            log.warn("Error shutting down executor", e);
        }

        log.info("Node stopped");
    }

    /**
     * Block until the node is stopped.
     */
    public void awaitTermination() {
        while (running.get()) {
            try {
                Thread.sleep(5000);
                logStatus();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /**
     * Resolve endpoint for a member (used by StandardEpProvider).
     */
    private String resolveEndpoint(Member m) {
        // First check our registry
        var endpoint = endpointRegistry.get(m.getId());
        if (endpoint != null) {
            return endpoint;
        }

        // For Participants, get endpoint directly
        if (m instanceof Participant p) {
            return p.endpoint();
        }

        log.warn("Cannot resolve endpoint for member: {}", m.getId());
        return null;
    }

    /**
     * Resolve bootstrap seeds based on node type.
     * Uses MTLS handshake to extract bootstrap's KERI identity from its X.509 certificate.
     */
    private List<Seed> resolveSeeds() {
        if (config.nodeType() == NodeConfig.NodeType.BOOTSTRAP) {
            log.info("Bootstrap node - starting without seeds");
            return Collections.emptyList();
        }

        var endpoint = config.getBootstrapEndpoint();
        log.info("Resolving bootstrap identity via MTLS from: {}", endpoint);

        // Retry with backoff
        for (int attempt = 1; attempt <= 10; attempt++) {
            try {
                var peerCert = extractPeerCertificateViaMtls(config.bootstrapHost(), config.bootstrapPort());
                if (peerCert != null) {
                    // Extract KERI identity from the certificate
                    var boundId = Stereotomy.decode(peerCert);
                    if (boundId.isPresent()) {
                        var identifier = (SelfAddressingIdentifier) boundId.get().identifier();
                        var digest = identifier.getDigest();

                        // Register bootstrap endpoint
                        endpointRegistry.put(digest, endpoint);

                        log.info("Resolved bootstrap via MTLS: {} at {}", digest, endpoint);
                        return List.of(new Seed(identifier, endpoint));
                    } else {
                        log.warn("Bootstrap certificate does not contain KERI identity");
                    }
                }
            } catch (Exception e) {
                log.warn("Bootstrap MTLS discovery attempt {} failed: {}", attempt, e.getMessage());
            }

            // Exponential backoff
            try {
                Thread.sleep(1000L * attempt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        log.error("Failed to resolve bootstrap via MTLS after 10 attempts");
        return Collections.emptyList();
    }

    /**
     * Connect to a peer using MTLS with our certificate and extract their certificate.
     * This performs a proper mutual TLS handshake where we present our certificate
     * and receive the peer's certificate.
     */
    private X509Certificate extractPeerCertificateViaMtls(String host, int port) throws Exception {
        var certificate = this.certificate.get();
        // Create a KeyStore containing our certificate and private key
        var keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("node",
            certificate.getPrivateKey(),
            "".toCharArray(),
            new java.security.cert.Certificate[]{certificate.getX509Certificate()});

        // Create KeyManager with our certificate
        var kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, "".toCharArray());

        // Create TrustManager that accepts all certificates (we validate via KERI)
        var trustAllCerts = new TrustManager[]{
            new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] certs, String authType) { }
                public void checkServerTrusted(X509Certificate[] certs, String authType) { }
            }
        };

        // Create SSL context with our key manager and trust-all manager
        var sslContext = SSLContext.getInstance("TLSv1.3");
        sslContext.init(kmf.getKeyManagers(), trustAllCerts, new SecureRandom());

        // Connect and perform handshake
        var socketFactory = sslContext.getSocketFactory();
        try (var socket = (SSLSocket) socketFactory.createSocket(new Socket(host, port), host, port, true)) {
            socket.setUseClientMode(true);
            socket.setSoTimeout(10000); // 10 second timeout

            // Start the handshake - this exchanges certificates
            socket.startHandshake();

            // Get the peer's certificate from the session
            var session = socket.getSession();
            var peerCerts = session.getPeerCertificates();
            if (peerCerts != null && peerCerts.length > 0) {
                return (X509Certificate) peerCerts[0];
            }
        }
        return null;
    }

    /**
     * Start the HTTP server for health checks.
     * Identity discovery now uses MTLS certificate extraction.
     */
    private void startDiscoveryServer() throws IOException {
        discoveryServer = HttpServer.create(new InetSocketAddress(config.discoveryPort()), 0);

        // GET /health - health check for Docker
        discoveryServer.createContext("/health", exchange -> {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }

            var up = running.get();
            var bytes = (up ? "UP" : "DOWN").getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(up ? 200 : 503, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        // GET /chain?height=n - the height of this node, and the hash of its block n
        discoveryServer.createContext("/chain", exchange -> {
            byte[] bytes;
            int status = 200;
            try {
                var query = exchange.getRequestURI().getQuery();
                var height = query == null ? 0 : Long.parseUnsignedLong(query.replaceFirst("^height=", ""));
                bytes = chainAt(height).getBytes(StandardCharsets.UTF_8);
            } catch (RuntimeException e) {
                status = e instanceof NumberFormatException ? 400 : 500;
                bytes = e.toString().getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });

        discoveryServer.setExecutor(executor);
        discoveryServer.start();
        log.info("Health check server started on port {}", config.discoveryPort());
    }

    /**
     * Start the Prometheus metrics HTTP server.
     * Exposes Micrometer metrics in Prometheus scrape format.
     */
    private void startPrometheusServer() {
        try {
            // Create Prometheus registry with composite including our simple registry
            prometheusRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
            prometheusRegistry.config().commonTags("node", config.nodeId());

            // Note: Metrics are already being collected in SimpleMeterRegistry,
            // but for Prometheus export we need a PrometheusMeterRegistry.
            // In production, you'd use PrometheusMeterRegistry directly instead of SimpleMeterRegistry.

            prometheusServer = HttpServer.create(new InetSocketAddress(config.metricsPort()), 0);

            // GET /metrics - Prometheus scrape endpoint
            prometheusServer.createContext("/metrics", exchange -> {
                if (!"GET".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }

                var response = prometheusRegistry.scrape();
                var bytes = response.getBytes(StandardCharsets.UTF_8);

                exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4");
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });

            prometheusServer.setExecutor(executor);
            prometheusServer.start();
            log.info("Prometheus server started on port {}", config.metricsPort());
        } catch (IOException e) {
            log.warn("Failed to start Prometheus server on port {}: {}",
                     config.metricsPort(), e.getMessage());
        }
    }

    /**
     * Log current node status.
     */
    private void logStatus() {
        if (view != null && view.getContext() != null) {
            var context = view.getContext();
            var choamActive = choam != null && choam.active();
            log.info("Status: type={}, id={}, ff_active={}/{}, choam={}, rings={}",
                     config.nodeType(),
                     config.nodeId(),
                     context.activeCount(),
                     config.cardinality(),
                     choamActive ? "ACTIVE" : "INACTIVE",
                     context.getRingCount());
        }
    }

    // Accessors for testing
    public View getView() { return view; }
    public CHOAM getCHOAM() { return choam; }
    public ControlledIdentifierMember getMember() { return member; }
    public Verifiers getKeys() { return keys; }
    public NodeConfig getConfig() { return config; }
    public boolean isRunning() { return running.get(); }
    public boolean isCHOAMActive() { return choam != null && choam.active(); }
}
