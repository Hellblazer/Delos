/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.google.common.collect.Multiset.Entry;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.context.ViewChange;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.byzantine.ByzantineIntelligenceCoordinator;
import com.hellblazer.delos.membership.byzantine.ByzantineStateProvider;
import com.hellblazer.delos.membership.byzantine.IntelligenceConfig;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.stereotomy.processing.Delegations;
import com.hellblazer.delos.stereotomy.processing.InvalidKeyEventException;
import com.hellblazer.delos.stereotomy.processing.MissingSealException;
import com.hellblazer.delos.stereotomy.processing.UnmetSigningThresholdException;
import com.hellblazer.delos.stereotomy.processing.UnmetWitnessThresholdException;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.delos.stereotomy.*;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.db.UniKERLDirectPooled;
import com.hellblazer.delos.stereotomy.event.EstablishmentEvent;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.proto.*;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.services.grpc.StereotomyMetrics;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLAdapter;
import com.hellblazer.delos.stereotomy.services.grpc.proto.KeyStates;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLAdapter;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLService;
import com.hellblazer.delos.thoth.grpc.dht.DhtClient;
import com.hellblazer.delos.thoth.grpc.dht.DhtServer;
import com.hellblazer.delos.thoth.grpc.dht.DhtService;
import com.hellblazer.delos.thoth.grpc.reconciliation.Reconciliation;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationClient;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationServer;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationService;
import com.hellblazer.delos.thoth.exception.DhtException;
import com.hellblazer.delos.thoth.exception.DhtQuorumException;
import com.hellblazer.delos.thoth.exception.DhtResourceException;
import com.hellblazer.delos.thoth.exception.DhtTimeoutException;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.proto.Update;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.h2.jdbcx.JdbcConnectionPool;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory.digestOf;

/**
 * KerlDHT provides the replicated state store for KERLs.
 * <p>
 * Implements AutoCloseable for proper resource lifecycle management. Use try-with-resources to ensure
 * graceful shutdown of scheduler, validation executor, and connection pool.
 * </p>
 *
 * @author hal.hildebrand
 */
public class KerlDHT implements ProtoKERLService, AutoCloseable {
    /** What a replica answers that refuses an event, as opposed to one that is unable to take it now */
    private static final Status   REFUSED      = Status.FAILED_PRECONDITION;
    /** The replica has not found the seal of the delegator. It takes the event once it has */
    private static final Status   NOT_SEALED   = Status.ABORTED;
    /** How long a write that a majority has taken waits for the answers of the other replicas */
    private static final Duration LAST_ANSWERS = Duration.ofMillis(250);

    private final static Logger log = LoggerFactory.getLogger(KerlDHT.class);

    private final Ani                                                         ani;
    private final ThothByzantineStateProvider                                 byzantineProvider;
    private final ByzantineIntelligenceCoordinator                            byzantineCoordinator;
    private final DhtValidationPipeline                                       validationPipeline;
    private final ValidationConflicts                                         conflicts;
    private final CachingKERL                                                 cache;
    private final JdbcConnectionPool                                          connectionPool;
    private final DelegatedContext<Member>                                    context;
    private final CommonCommunications<DhtService, ProtoKERLService>          dhtComms;
    private final KerlDhtMetrics                                              dhtMetrics;
    private final double                                                      fpr;
    private final Duration                                                    operationsFrequency;
    private final CachingKERL                                                 kerl;
    private final UniKERLDirectPooled                                         kerlPool;
    private final KerlSpace                                                   kerlSpace;
    private final SealedLogs                                                  seals;
    private final Duration                                                    sealTime;
    private final SigningMember                                               member;
    private final CommonCommunications<ReconciliationService, Reconciliation> reconcileComms;
    private final ScheduledExecutorService                                    scheduler;
    private final ExecutorService                                             validationExecutor;
    private final Service                                                     service        = new Service();
    private final AtomicBoolean                                               started        = new AtomicBoolean();
    private volatile Digest                                                   registered; // the context may change
    private final Duration                                                    operationTimeout;
    private final Duration                                                    lastAnswers;
    private final Duration                                                    shutdownTimeout;
    private final Set<CompletableFuture<Void>>                                inFlightValidations = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final DhtMetricsCollector                                         metricsCollector;
    private final DhtReconciliationService                                    reconciliation;

    public KerlDHT(Duration operationsFrequency, Context<? extends Member> context, SigningMember member,
                   BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap, JdbcConnectionPool connectionPool,
                   DigestAlgorithm digestAlgorithm, Router communications, Duration operationTimeout,
                   double falsePositiveRate, StereotomyMetrics metrics, KerlDhtMetrics dhtMetrics,
                   ByzantineIntelligenceCoordinator byzantineCoordinator) {
        this(operationsFrequency, context, member, wrap, connectionPool, digestAlgorithm, communications,
             operationTimeout, falsePositiveRate, metrics, dhtMetrics, byzantineCoordinator, Duration.ofSeconds(10));
    }

    public KerlDHT(Duration operationsFrequency, Context<? extends Member> context, SigningMember member,
                   BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap, JdbcConnectionPool connectionPool,
                   DigestAlgorithm digestAlgorithm, Router communications, Duration operationTimeout,
                   double falsePositiveRate, StereotomyMetrics metrics, KerlDhtMetrics dhtMetrics,
                   ByzantineIntelligenceCoordinator byzantineCoordinator, Duration shutdownTimeout) {
        assert member != null;
        this.context = new DelegatedContext<>((Context<Member>) new StaticContext<>(context));
        this.member = member;
        this.operationTimeout = operationTimeout;
        var tenth = operationTimeout.dividedBy(10);
        this.lastAnswers = tenth.compareTo(LAST_ANSWERS) < 0 ? tenth : LAST_ANSWERS;
        this.shutdownTimeout = shutdownTimeout != null ? shutdownTimeout : Duration.ofSeconds(10);
        this.fpr = falsePositiveRate;
        this.operationsFrequency = operationsFrequency;
        this.dhtMetrics = dhtMetrics != null ? dhtMetrics : KerlDhtMetrics.noOp();
        this.byzantineProvider = new ThothByzantineStateProvider();
        this.byzantineCoordinator = byzantineCoordinator;
        this.scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual()
            .name("thoth-dht-", 0)
            .factory());
        this.validationExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.connectionPool = connectionPool;
        // An append waits for less than the one that asks for it does
        this.sealTime = operationTimeout.dividedBy(3);
        this.seals = new SealedLogs(this::readLog, validationExecutor);
        kerlPool = new UniKERLDirectPooled(connectionPool, digestAlgorithm, seals);
        this.kerlSpace = new KerlSpace(connectionPool, member.getId(), digestAlgorithm,
                                       new KerlSpace.Appending() {
                                           @Override
                                           public <T> T append(List<KeyEvent> events, KERL kerl, Supplier<T> append) {
                                               return seals.with(events, kerl, sealTime, append);
                                           }

                                           @Override
                                           public Delegations delegations() {
                                               return seals;
                                           }
                                       });

        initializeSchema();
        var kerlAdapter = new KERLAdapter(this, digestAlgorithm);
        this.cache = new CachingKERL(f -> {
            // What the members did not answer is not for the cache to turn into an answer: see Unanswered
            Object answer;
            try {
                answer = f.apply(kerlAdapter);
            } catch (DhtException | InvalidKeyEventException e) {
                throw e;
            } catch (Exception e) {
                log.error("Cache operation failed on: {}", member.getId(), e);
                throw new DhtResourceException("Cache operation failed", e);
            }
            if (answer == null && !started.get()) {
                throw new DhtResourceException("Not started, so nothing was asked, on: %s".formatted(member.getId()));
            }
            return answer;
        });
        kerl = new CachingKERL(f -> {
            try (var k = kerlPool.create()) {
                return f.apply(wrap.apply(this, k));
            } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
                throw e;
            } catch (MissingSealException e) {
                log.info("Not taken yet: {} on: {}", e.getMessage(), member.getId());
                throw e;
            } catch (Exception e) {
                log.error("KERL operation failed on: {}", member.getId(), e);
                throw new IllegalStateException("KERL operation failed", e);
            }
        });
        this.conflicts = new ValidationConflicts(kerl, asKERL(), validationExecutor);
        this.ani = new Ani(member.getId(), asKERL());
        this.validationPipeline = new DhtValidationPipeline(ani, asKERL(), operationTimeout, byzantineProvider,
                                                             this.dhtMetrics, scheduler);
        dhtComms = communications.create(member, context.getId(), service, service.getClass().getCanonicalName(),
                                         r -> new DhtServer(r, metrics, member), DhtClient.getCreate(operationTimeout, metrics),
                                         DhtClient.getLocalLoopback(service, member));
        this.reconciliation = new DhtReconciliationService(started::get, member, this.context, kerlSpace,
                                                            kerl, fpr, validationPipeline, conflicts,
                                                            this.dhtMetrics, kerlPool.getDigestAlgorithm(), scheduler);
        reconcileComms = communications.create(member, context.getId(), reconciliation,
                                               reconciliation.getClass().getCanonicalName(),
                                               r -> new ReconciliationServer(r,
                                                                             communications.getClientIdentityProvider(),
                                                                             metrics),
                                               ReconciliationClient.getCreate(context.getId(), operationTimeout,
                                                                              metrics),
                                               ReconciliationClient.getLocalLoopback(reconciliation, member));
        reconciliation.bind(reconcileComms);
        this.metricsCollector = new DhtMetricsCollector(this.dhtMetrics, connectionPool, scheduler,
                                                         operationsFrequency, member.getId(), started::get);
    }

    public KerlDHT(Duration operationsFrequency, Context<? extends Member> context, SigningMember member,
                   BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap, JdbcConnectionPool connectionPool,
                   DigestAlgorithm digestAlgorithm, Router communications, Duration operationTimeout,
                   double falsePositiveRate, StereotomyMetrics metrics, KerlDhtMetrics dhtMetrics) {
        this(operationsFrequency, context, member, wrap, connectionPool, digestAlgorithm, communications,
             operationTimeout, falsePositiveRate, metrics, dhtMetrics, null, Duration.ofSeconds(10));
    }

    public KerlDHT(Duration operationsFrequency, Context<? extends Member> context, SigningMember member,
                   BiFunction<KerlDHT, KERL.AppendKERL, KERL.AppendKERL> wrap, JdbcConnectionPool connectionPool,
                   DigestAlgorithm digestAlgorithm, Router communications, Duration operationTimeout,
                   double falsePositiveRate, StereotomyMetrics metrics) {
        this(operationsFrequency, context, member, wrap, connectionPool, digestAlgorithm, communications,
             operationTimeout, falsePositiveRate, metrics, null, null, Duration.ofSeconds(10));
    }

    public KerlDHT(Duration operationsFrequency, Context<? extends Member> context, SigningMember member,
                   JdbcConnectionPool connectionPool, DigestAlgorithm digestAlgorithm, Router communications,
                   Duration operationTimeout, double falsePositiveRate, StereotomyMetrics metrics) {
        this(operationsFrequency, context, member, (t, k) -> k, connectionPool, digestAlgorithm, communications,
             operationTimeout, falsePositiveRate, metrics, null, null, Duration.ofSeconds(10));
    }

    public ThothByzantineStateProvider getByzantineProvider() {
        return byzantineProvider;
    }

    public KerlDhtMetrics getDhtMetrics() {
        return dhtMetrics;
    }

    public boolean isHealthy() {
        return metricsCollector.isHealthy();
    }

    public KerlDhtMetrics.Snapshot getHealthSnapshot() {
        return metricsCollector.getHealthSnapshot();
    }

    public KeyState_ append(AttachmentEvent event) {
        if (event == null) {
            throw new IllegalArgumentException("append(AttachmentEvent) requires non-null event");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "append(AttachmentEvent)", member.getId());
            return null;
        }
        log.info("Append event: {} on: {}", EventCoordinates.from(event.getCoordinates()), member.getId());
        Digest identifier = digestOf(event, digestAlgorithm());
        if (identifier == null) {
            throw new IllegalArgumentException("append(AttachmentEvent) requires event with valid identifier");
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyStates>();
        QuorumResponseTracker<KeyStates> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iterator = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        try {
            iterator.iterate((link) -> link.append(Collections.emptyList(), Collections.singletonList(event)),
                             (futureSailor, tally, link, respondingMember) -> mutate(gathered, futureSailor, respondingMember,
                                                                     identifier, isTimedOut,
                                                                      tally, link, "append events", () -> completeIt(result, gathered, "appendEvent")),
                             () -> completeIt(result, gathered, "appendEvent"), operationsFrequency);
            List<KeyState_> s = await(result, gathered, "append").getKeyStatesList();
            return s.isEmpty() ? KeyState_.getDefaultInstance() : s.getFirst();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DhtResourceException("append(AttachmentEvent) interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CompletionException ce) {
                log.info("error appending event: {} on: {}", ce.getMessage(), member.getId());
                var majority = context.quorum();
                var achieved = gathered.maxCount();
                throw new DhtQuorumException(majority, achieved, "append(AttachmentEvent)");
            }
            throw new DhtResourceException("Append event failed", e.getCause());
        }
    }

    @Override
    public List<KeyState_> append(KERL_ kerl) {
        if (kerl == null) {
            throw new IllegalArgumentException("append(KERL_) requires non-null kerl");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "append(KERL_)", member.getId());
            return Collections.emptyList();
        }
        var startNanos = System.nanoTime();
        if (kerl.getEventsList().isEmpty()) {
            return Collections.emptyList();
        }
        final var event = kerl.getEventsList().getFirst();
        Digest identifier = digestOf(event, digestAlgorithm());
        if (identifier == null) {
            throw new IllegalArgumentException("append(KERL_) requires kerl with valid identifier in first event");
        }

        // Phase 2: Lightweight pre-quorum structural validation for all events in KERL
        for (var evt : kerl.getEventsList()) {
            if (!DhtValidationPipeline.validateEventWithAttachmentsStructure(evt)) {
                var evtIdentifier = digestOf(evt, digestAlgorithm());
                var reason = "STRUCTURAL_VALIDATION_FAILURE: KERL event has invalid structure";
                log.warn("Pre-quorum structural validation failed: {} for event: {}", reason, evtIdentifier);
                // The caller has made it, or passes it on. That says nothing about the member it names
                dhtMetrics.incrementValidationFailure("appendKERL", "structural");
                // Advisory-only: Continue with append despite structural failure
            }
        }

        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyStates>();
        QuorumResponseTracker<KeyStates> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iterator = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        try {
            iterator.iterate(unlessRefused(result, link -> link.append(kerl)),
                             (futureSailor, tally, link, respondingMember) -> mutate(gathered, futureSailor, respondingMember,
                                                                     identifier, isTimedOut,
                                                                      tally, link, "append kerl", () -> completeIt(result, gathered, "appendKERL")),
                             () -> completeIt(result, gathered, "appendKERL"), operationsFrequency);
            var keyStates = await(result, gathered, "append").getKeyStatesList();
            dhtMetrics.recordWriteLatency("appendKERL", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess("appendKERL");
            return keyStates;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordWriteLatency("appendKERL", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("appendKERL");
            throw new DhtResourceException("append(KERL_) interrupted", e);
        } catch (ExecutionException e) {
            dhtMetrics.recordWriteLatency("appendKERL", System.nanoTime() - startNanos);
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error appending KERL: {} on: {}", ce.getMessage(), member.getId());
                dhtMetrics.incrementQuorumFailure("appendKERL");
                var majority = context.quorum();
                var achieved = gathered.maxCount();
                throw new DhtQuorumException(majority, achieved, "append(KERL_)");
            }
            dhtMetrics.incrementQuorumFailure("appendKERL");
            if (e.getCause() instanceof InvalidKeyEventException refused) {
                throw refused;
            }
            throw new DhtResourceException("Append KERL failed", e.getCause());
        }
    }

    public KeyState_ append(KeyEvent_ event) {
        if (event == null) {
            throw new IllegalArgumentException("append(KeyEvent_) requires non-null event");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "append(KeyEvent_)", member.getId());
            return null;
        }
        var states = appendTogether(Collections.singletonList(event));
        return states.isEmpty() ? KeyState_.getDefaultInstance() : states.getFirst();
    }

    /**
     * The events of one identifier go to its replicas together. A replica with other interactions in their place takes
     * them only with the rotation that follows.
     */
    private List<KeyState_> appendTogether(List<KeyEvent_> events) {
        var startNanos = System.nanoTime();
        var event = events.getFirst();
        Digest identifier = digestOf(event, digestAlgorithm());
        if (identifier == null) {
            throw new IllegalArgumentException("append(KeyEvent_) requires event with valid identifier");
        }

        // Phase 2: Lightweight pre-quorum structural validation (Hybrid Validation)
        // Check basic event structure without cryptographic validation
        if (!events.stream().allMatch(DhtValidationPipeline::validateEventStructure)) {
            var reason = "STRUCTURAL_VALIDATION_FAILURE: Event has invalid structure (missing identifier, signatures, or type)";
            log.warn("Pre-quorum structural validation failed: {} for identifier: {}", reason, identifier);
            // The caller has made it, or passes it on. That says nothing about the member it names
            dhtMetrics.incrementValidationFailure("appendEvent", "structural");
            // Advisory-only: Continue with append despite structural failure
        }

        // Note: Full KERI cryptographic validation happens post-quorum via DhtValidationPipeline
        // to avoid deadlock from blocking DHT reads during write operations

        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyStates>();
        QuorumResponseTracker<KeyStates> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iterator = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        try {
            iterator.iterate(unlessRefused(result, link -> link.append(events)),
                             (futureSailor, tally, link, respondingMember) -> mutate(gathered, futureSailor, respondingMember,
                                                                     identifier, isTimedOut,
                                                                      tally, link, "append kerl", () -> completeIt(result, gathered, "appendEvent")),
                             () -> completeIt(result, gathered, "appendEvent"), operationsFrequency);
            var ks = await(result, gathered, "append");
            dhtMetrics.recordWriteLatency("appendEvent", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess("appendEvent");
            return ks.getKeyStatesList();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordWriteLatency("appendEvent", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("appendEvent");
            throw new DhtResourceException("append(KeyEvent_) interrupted", e);
        } catch (ExecutionException e) {
            dhtMetrics.recordWriteLatency("appendEvent", System.nanoTime() - startNanos);
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error appending Key Event: {} on: {}", ce.getMessage(), member.getId());
                dhtMetrics.incrementQuorumFailure("appendEvent");
                var majority = context.quorum();
                var achieved = gathered.maxCount();
                throw new DhtQuorumException(majority, achieved, "append(KeyEvent_)");
            }
            dhtMetrics.incrementQuorumFailure("appendEvent");
            if (e.getCause() instanceof InvalidKeyEventException refused) {
                throw refused;
            }
            throw new DhtResourceException("Append key event failed", e.getCause());
        }
    }

    private List<KeyState_> appendAll(List<KeyEvent_> events) {
        var states = new ArrayList<KeyState_>();
        for (int from = 0, to; from < events.size(); from = to) {
            var identifier = digestOf(events.get(from), digestAlgorithm());
            to = from + 1;
            while (to < events.size() && Objects.equals(identifier, digestOf(events.get(to), digestAlgorithm()))) {
                to++;
            }
            var appended = appendTogether(events.subList(from, to));
            // one for each event, as those after them are found by their place
            states.addAll(appended.size() == to - from ? appended : Collections.nCopies(to - from,
                                                                                        KeyState_.getDefaultInstance()));
        }
        return states;
    }

    @Override
    public List<KeyState_> append(List<KeyEvent_> events) {
        if (events == null) {
            throw new IllegalArgumentException("append(List<KeyEvent_>) requires non-null events list");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "append(List<KeyEvent_>)", member.getId());
            return Collections.emptyList();
        }
        if (events.isEmpty()) {
            return Collections.emptyList();
        }
        return appendAll(events);
    }

    @Override
    public List<KeyState_> append(List<KeyEvent_> events, List<AttachmentEvent> attachments) {
        if (events == null) {
            throw new IllegalArgumentException("append(List<KeyEvent_>, List<AttachmentEvent>) requires non-null events list");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "append(List<KeyEvent_>, List<AttachmentEvent>)", member.getId());
            return Collections.emptyList();
        }
        var states = appendAll(events);
        if (attachments != null) {
            attachments.forEach(this::append);
        }
        return states;
    }

    @Override
    public Empty appendAttachments(List<AttachmentEvent> events) {
        if (events == null) {
            throw new IllegalArgumentException("appendAttachments(List<AttachmentEvent>) requires non-null events list");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "appendAttachments", member.getId());
            return Empty.getDefaultInstance();
        }
        if (events.isEmpty()) {
            return Empty.getDefaultInstance();
        }
        // Each identifier has replicas of its own
        var byIdentifier = new LinkedHashMap<Digest, List<AttachmentEvent>>();
        for (var event : events) {
            var identifier = digestAlgorithm().digest(event.getCoordinates().getIdentifier().toByteString());
            if (identifier == null) {
                throw new IllegalArgumentException("appendAttachments requires events with valid identifier");
            }
            byIdentifier.computeIfAbsent(identifier, _ -> new ArrayList<>()).add(event);
        }
        byIdentifier.forEach(this::appendAttachments);
        return Empty.getDefaultInstance();
    }

    private void appendAttachments(Digest identifier, List<AttachmentEvent> events) {
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<Empty>();
        QuorumResponseTracker<Empty> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iterator = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        try {
            iterator.iterate((link) -> link.appendAttachments(events),
                             (futureSailor, tally, link, respondingMember) -> mutate(gathered, futureSailor, respondingMember,
                                                                     identifier, isTimedOut,
                                                                      tally, link, "append kerl", () -> completeIt(result, gathered, "appendAttachments")),
                             () -> completeIt(result, gathered, "appendAttachments"), operationsFrequency);
            await(result, gathered, "appendAttachments");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DhtResourceException("appendAttachments interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error appending attachments: {} on: {}", ce.getMessage(), member.getId());
                var majority = context.quorum();
                var achieved = gathered.maxCount();
                throw new DhtQuorumException(majority, achieved, "appendAttachments");
            }
            throw new DhtResourceException("Append attachments failed", e.getCause());
        }
    }

    @Override
    public Empty appendValidations(Validations validations) {
        if (validations == null) {
            throw new IllegalArgumentException("appendValidations requires non-null validations");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "appendValidations", member.getId());
            return Empty.getDefaultInstance();
        }
        var startNanos = System.nanoTime();
        if (validations.getValidationsCount() == 0) {
            return null;  // Empty validations is allowed - return null per existing behavior
        }
        Digest identifier = digestAlgorithm().digest(validations.getCoordinates().getIdentifier().toByteString());
        if (identifier == null) {
            throw new IllegalArgumentException("appendValidations requires validations with valid identifier");
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<Empty>();
        QuorumResponseTracker<Empty> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iterator = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        try {
            iterator.iterate((link) -> link.appendValidations(validations),
                             (futureSailor, tally, link, respondingMember) -> mutate(gathered, futureSailor, respondingMember,
                                                                     identifier, isTimedOut,
                                                                      tally, link, "append kerl", () -> completeIt(result, gathered, "appendValidations")),
                             () -> completeIt(result, gathered, "appendValidations"), operationsFrequency);
            var empty = await(result, gathered, "appendValidations");
            dhtMetrics.recordWriteLatency("appendValidations", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess("appendValidations");
            return empty;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordWriteLatency("appendValidations", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("appendValidations");
            throw new DhtResourceException("appendValidations interrupted", e);
        } catch (ExecutionException e) {
            dhtMetrics.recordWriteLatency("appendValidations", System.nanoTime() - startNanos);
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error appending validations: {} on: {}", ce.getMessage(), member.getId());
                dhtMetrics.incrementQuorumFailure("appendValidations");
                var majority = context.quorum();
                var achieved = gathered.maxCount();
                throw new DhtQuorumException(majority, achieved, "appendValidations");
            }
            dhtMetrics.incrementQuorumFailure("appendValidations");
            throw new DhtResourceException("Append validations failed", e.getCause());
        }
    }

    public KERL.AppendKERL asKERL() {
        return cache;
    }

    /**
     * Clear the caches of the receiver
     */
    public void clearCache() {
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "clearCache", member.getId());
            return;
        }
        cache.clear();
    }

    public DigestAlgorithm digestAlgorithm() {
        return kerlPool.getDigestAlgorithm();
    }

    public Ani getAni() {
        return ani;
    }

    @Override
    public Attachment getAttachment(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getAttachment requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getAttachment", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        Digest identifier = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (identifier == null) {
            throw new IllegalArgumentException("getAttachment requires coordinates with valid identifier");
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<Attachment>();
        QuorumResponseTracker<Attachment> gathered = new QuorumResponseTracker<>();
        var operation = "getAttachment(%s)".formatted(EventCoordinates.from(coordinates));
        var slice = context.bftSubset(identifier);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getAttachment(coordinates),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, identifier,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        try {
            var attachment = await(result, gathered, "getAttachment");
            dhtMetrics.recordReadLatency("getAttachment", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess("getAttachment");
            return attachment;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordReadLatency("getAttachment", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("getAttachment");
            throw new DhtResourceException("getAttachment interrupted", e);
        } catch (ExecutionException e) {
            dhtMetrics.recordReadLatency("getAttachment", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("getAttachment");
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error {} : {} on: {}", operation, ce.getMessage(), member.getId());
                throw new DhtQuorumException(context.quorum(), gathered.maxCount(), operation);
            }
            throw new DhtResourceException("Get attachment failed", e.getCause());
        }
    }

    /** @return the log, without what follows an event that the delegator has not sealed */
    @Override
    public KERL_ getKERL(Ident identifier) {
        var log = getStored(identifier);
        if (log == null || log.getEventsList().stream().noneMatch(KerlDHT::isDelegated)) {
            return log;
        }
        var counted = KeyLogs.read(Identifier.from(identifier), log, digestAlgorithm())
                             .flatMap(l -> seals.counted(l, Instant.now().plus(sealTime)))
                             .orElseThrow(() -> notTold(Identifier.from(identifier)));
        return KERL_.newBuilder().addAllEvents(log.getEventsList().subList(0, counted.events().size())).build();
    }

    private static boolean isDelegated(KeyEventWithAttachments event) {
        // By the signed statement. Nothing covers the field of the event that names the delegator too
        return KeyEvent.DELEGATED_INCEPTION_TYPE.equals(event.getInception().getSpecification().getHeader().getIlk());
    }

    /** @return the log as the replicas have it, whether its seals are there or not */
    private KERL_ getStored(Ident identifier) {
        if (identifier == null) {
            throw new IllegalArgumentException("getKERL requires non-null identifier");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKERL", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        Digest digest = digestAlgorithm().digest(identifier.toByteString());
        if (digest == null) {
            throw new IllegalArgumentException("getKERL requires identifier with valid digest");
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KERL_>();
        QuorumResponseTracker<KERL_> gathered = new QuorumResponseTracker<>();
        var operation = "getKerl(%s)".formatted(Identifier.from(identifier));
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKERL(identifier),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        try {
            var k = await(result, gathered, "getKERL");
            dhtMetrics.recordReadLatency("getKerl", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess("getKerl");
            return k;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordReadLatency("getKerl", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("getKerl");
            throw new DhtResourceException("getKERL interrupted", e);
        } catch (ExecutionException e) {
            dhtMetrics.recordReadLatency("getKerl", System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure("getKerl");
            if (e.getCause() instanceof CompletionException ce) {
                log.warn("error {} : {} on: {}", operation, ce.getMessage(), member.getId());
                throw new DhtQuorumException(context.quorum(), gathered.maxCount(), operation);
            }
            throw new DhtResourceException("Get KERL failed", e.getCause());
        }
    }

    @Override
    public KeyEvent_ getKeyEvent(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getKeyEvent requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyEvent", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        if (!coordinates.isInitialized()) {
            return KeyEvent_.getDefaultInstance();
        }
        var operation = "getKeyEvent(%s)".formatted(EventCoordinates.from(coordinates));
        Digest digest = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (digest == null) {
            return KeyEvent_.getDefaultInstance();
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyEvent_>();
        QuorumResponseTracker<KeyEvent_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        result = iter.voteAsync(link -> link.getKeyEvent(coordinates), event -> nameOf(event, digestAlgorithm()),
                                context.quorum(), operationsFrequency, operationTimeout);
        return awaitQuorumRead(result, gathered, startNanos, "getKeyEvent", operation,
                               "Get key event failed");
    }

    /**
     * Members may hold copies of one event that differ in what its signature does not cover: whoever passed the event on
     * can have changed that. The signature itself is part of the name unless it is known to be good, so that a copy
     * with a bad one does not count as the event.
     */
    static Object nameOf(KeyEvent_ event, DigestAlgorithm algorithm) {
        record Name(EventCoordinates coordinates, EventCoordinates previous, Digest digest,
                    Sig signature) {
        }
        try {
            var e = ProtobufEventFactory.from(event);
            if (e == null) {
                return event;
            }
            var signature = e.getAuthentication();
            // the keys that sign an establishment event are its own. A log refuses more signatures than keys
            var good = e instanceof EstablishmentEvent establishment
            && signature.getBytes().length <= establishment.getKeys().size() && new Verifier.DefaultVerifier(
            establishment.getKeys()).verify(establishment.getSigningThreshold(), signature, e.getSignedBytes());
            return new Name(e.getCoordinates(), e.getPrevious(), e.hash(algorithm),
                            good ? null : signature.toSig().toBuilder().clearSequenceNumber().build());
        } catch (RuntimeException e) {
            log.debug("Unreadable event", e);
            return event;
        }
    }

    @Override
    public KeyState_ getKeyState(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getKeyState requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyState(EventCoords)", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getKeyState(%s)".formatted(EventCoordinates.from(coordinates));
        log.info("{} on: {}", operation, member.getId());
        Digest digest = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (digest == null) {
            return KeyState_.getDefaultInstance();
        }

        // Phase 2: Create request context for freshness validation
        var requestId = validationPipeline.generateRequestId();
        var requestContext = validationPipeline.createRequestContext(operation, digest);
        validationPipeline.storeRequestContext(requestId, requestContext);

        try {
            Instant timedOut = Instant.now().plus(operationTimeout);
            Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
            var result = new CompletableFuture<KeyState_>();
            QuorumResponseTracker<KeyState_> gathered = new QuorumResponseTracker<>();
            var slice = context.bftSubset(digest);
            var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
            iter.iterate(link -> link.getKeyState(coordinates),
                         (futureSailor, tally, destination, respondingMember) -> read(result, gathered,
                                                                                      respondingMember, tally,
                                                                                      futureSailor, digest, isTimedOut,
                                                                                      destination, operation, requestId),
                         () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
            return counted(awaitQuorumRead(result, gathered, startNanos, "getKeyStateCoords", operation,
                                           "Get key state failed"));
        } finally {
            // Clean up request context after operation completes
            validationPipeline.removeRequestContext(requestId);
        }
    }

    @Override
    public KeyState_ getKeyState(Ident identifier, ULong sequenceNumber) {
        if (identifier == null) {
            throw new IllegalArgumentException("getKeyState requires non-null identifier");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyState(Ident, ULong)", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getKeyState(%s, %s)".formatted(Identifier.from(identifier), sequenceNumber);
        log.warn("{} on: {}", operation, member.getId());
        Digest digest = digestAlgorithm().digest(identifier.toByteString());
        if (digest == null) {
            return KeyState_.getDefaultInstance();
        }
        var identAndSeq = IdentAndSeq.newBuilder()
                                     .setIdentifier(identifier)
                                     .setSequenceNumber(sequenceNumber.longValue())
                                     .build();
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyState_>();
        QuorumResponseTracker<KeyState_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKeyState(identAndSeq),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        return counted(awaitQuorumRead(result, gathered, startNanos, "getKeyStateSeq", operation,
                                       "Get key state by sequence failed"));
    }

    @Override
    public KeyState_ getKeyState(Ident identifier) {
        if (identifier == null) {
            throw new IllegalArgumentException("getKeyState requires non-null identifier");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyState(Ident)", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getKeyState(%s)".formatted(Identifier.from(identifier));
        log.info("{} on: {}", operation, member.getId());
        Digest digest = digestAlgorithm().digest(identifier.toByteString());
        if (digest == null) {
            return KeyState_.getDefaultInstance();
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyState_>();
        QuorumResponseTracker<KeyState_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKeyState(identifier),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        try {
            var state = awaitQuorumRead(result, gathered, startNanos, "getKeyState", operation,
                                        "Get key state by identifier failed");
            return isDelegated(state) ? current(countedLog(identifier)) : state;
        } catch (DhtQuorumException e) {
            // With a bias below 3 one faulty replica and one that lags are a majority
            if (gathered.size() < context.quorum() || context.getBias() < 3) {
                throw e;
            }
            // enough have answered, but not the same
            var told = readLogs(identifier, digest, timedOut).orElseThrow(() -> e);
            return told.state().isDelegated() ? current(countedLog(identifier)) : told.state().toKeyState_();
        }
    }

    @Override
    public KeyState_ getKeyStateSeqNum(IdentAndSeq request) {
        if (request == null) {
            throw new IllegalArgumentException("getKeyStateSeqNum requires non-null request");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyStateSeqNum", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var identifier = request.getIdentifier();
        var sequenceNumber = request.getSequenceNumber();
        var operation = "getKeyState(%s, %s)".formatted(Identifier.from(identifier), ULong.valueOf(sequenceNumber));
        log.warn("{} on: {}", operation, member.getId());
        if (identifier == null) {
            return KeyState_.getDefaultInstance();
        }
        Digest digest = digestAlgorithm().digest(identifier.toByteString());
        if (digest == null) {
            return KeyState_.getDefaultInstance();
        }
        var identAndSeq = IdentAndSeq.newBuilder().setIdentifier(identifier).setSequenceNumber(sequenceNumber).build();
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyState_>();
        QuorumResponseTracker<KeyState_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKeyState(identAndSeq),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        return counted(awaitQuorumRead(result, gathered, startNanos, "getKeyStateSeqNum", operation,
                                       "Get key state by sequence number failed"));
    }

    @Override
    public KeyStateWithAttachments_ getKeyStateWithAttachments(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getKeyStateWithAttachments requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyStateWithAttachments", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getKeyStateWithAttachments(%s)".formatted(EventCoordinates.from(coordinates));
        log.info("{} on: {}", operation, member.getId());
        Digest digest = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (digest == null) {
            return KeyStateWithAttachments_.getDefaultInstance();
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyStateWithAttachments_>();
        QuorumResponseTracker<KeyStateWithAttachments_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKeyStateWithAttachments(coordinates),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        var state = awaitQuorumRead(result, gathered, startNanos, "getKeyStateWithAttachments", operation,
                                    "Get key state with attachments failed");
        return counts(state.getState()) ? state : KeyStateWithAttachments_.getDefaultInstance();
    }

    @Override
    public KeyStateWithEndorsementsAndValidations_ getKeyStateWithEndorsementsAndValidations(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getKeyStateWithEndorsementsAndValidations requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getKeyStateWithEndorsementsAndValidations", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getKeyStateWithEndorsementsAndValidations(%s)".formatted(EventCoordinates.from(coordinates));
        log.info("{} on: {}", operation, member.getId());
        Digest digest = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (digest == null) {
            return KeyStateWithEndorsementsAndValidations_.getDefaultInstance();
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<KeyStateWithEndorsementsAndValidations_>();
        QuorumResponseTracker<KeyStateWithEndorsementsAndValidations_> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(digest);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKeyStateWithEndorsementsAndValidations(coordinates),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, digest,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        var state = awaitQuorumRead(result, gathered, startNanos, "getKeyStateWithEndorsementsAndValidations",
                                    operation, "Get key state with endorsements and validations failed");
        return counts(state.getState()) ? state : KeyStateWithEndorsementsAndValidations_.getDefaultInstance();
    }

    @Override
    public Validations getValidations(EventCoords coordinates) {
        if (coordinates == null) {
            throw new IllegalArgumentException("getValidations requires non-null coordinates");
        }
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "getValidations", member.getId());
            return null;
        }
        var startNanos = System.nanoTime();
        var operation = "getValidations(%s)".formatted(EventCoordinates.from(coordinates));
        log.info("{} on: {}", operation, member.getId());
        Digest identifier = digestAlgorithm().digest(coordinates.getIdentifier().toByteString());
        if (identifier == null) {
            return Validations.getDefaultInstance();
        }
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<Validations>();
        QuorumResponseTracker<Validations> gathered = new QuorumResponseTracker<>();
        var slice = context.bftSubset(identifier);
        var iter = new SliceIterator<>(context.getId().toString(), member, slice, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getValidations(coordinates),
                     (futureSailor, tally, destination, respondingMember) -> read(result, gathered, respondingMember,
                                                                        tally, futureSailor, identifier,
                                                                   isTimedOut, destination, operation),
                     () -> failedMajority(result, maxCount(gathered), operation), operationsFrequency);
        return awaitQuorumRead(result, gathered, startNanos, "getValidations", operation,
                               "Get validations failed");
    }

    public ThothByzantineStateProvider getByzantineStateProvider() {
        return byzantineProvider;
    }

    public Verifiers getVerifiers() {
        return new Verifiers() {
            @Override
            public Optional<Verifier> verifierFor(EventCoordinates coordinates) {
                return verifierFor(coordinates.getIdentifier());
            }

            @Override
            public Optional<Verifier> verifierFor(Identifier identifier) {
                return Optional.of(new KerlVerifier<>(identifier, asKERL()));
            }
        };
    }

    public void nextView(ViewChange viewChange) {
        if (!started.get()) {
            log.debug("Operation rejected - DHT stopped: {} on: {}", "nextView", member.getId());
            return;
        }
        log.info("Next view: {} context: {} on: {}", viewChange.diadem(), viewChange.context().getId(), member.getId());
        context.setContext(viewChange.context());
    }

    public void start(Duration duration) {
        start(duration, null);
    }

    public void start(Duration duration, Predicate<FernetServerInterceptor.HashedToken> validator) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        registered = context.getId();
        dhtComms.register(registered, service, validator);
        reconcileComms.register(registered, reconciliation, validator);

        // Register Byzantine provider with coordinator (Phase 5)
        if (byzantineCoordinator != null) {
            byzantineCoordinator.registerProvider(byzantineProvider);
            log.info("Registered Thoth Byzantine provider with coordinator on: {}", member.getId());
        }

        // Start connection pool monitoring
        metricsCollector.startPoolMonitoring();

        reconciliation.schedule(duration);
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping KerlDHT on: {}", member.getId());

        // 1. Stop connection pool monitoring
        metricsCollector.stopPoolMonitoring();

        // 2. Deregister Byzantine provider from coordinator (Phase 5)
        // Note: Providers use CopyOnWriteArrayList, so removal is safe during coordinator polling
        // The coordinator will stop polling this provider after its current cycle completes
        if (byzantineCoordinator != null) {
            // Coordinator doesn't expose deregister - provider lifecycle tied to DHT lifecycle
            // Reset to clear any accumulated state before shutdown
            byzantineProvider.reset();
            log.info("Reset Thoth Byzantine provider state on: {}", member.getId());
        }

        // 3. Deregister communications (prevents new inbound)
        dhtComms.deregister(registered);
        reconcileComms.deregister(registered);

        // a round of reconciliation uses the pool, which is about to go
        reconciliation.stop(shutdownTimeout.dividedBy(2));

        // 3. Wait for in-flight validations (use half of shutdown timeout to allow time for executors)
        if (!inFlightValidations.isEmpty()) {
            log.debug("Waiting for {} in-flight validations", inFlightValidations.size());
            try {
                var validationTimeout = shutdownTimeout.dividedBy(2);
                CompletableFuture.allOf(inFlightValidations.toArray(new CompletableFuture[0]))
                    .orTimeout(validationTimeout.toSeconds(), TimeUnit.SECONDS)
                    .exceptionally(ex -> null)
                    .join();
            } catch (Exception e) {
                log.warn("Timeout waiting for in-flight validations during shutdown", e);
            }
        }

        validationPipeline.closeNonceVerifier();
        shutdownExecutor(scheduler, "Scheduler");
        shutdownExecutor(validationExecutor, "Validation executor");
        connectionPool.dispose();

        log.info("KerlDHT stopped on: {}", member.getId());
    }

    @Override
    public void close() {
        stop();
    }

    private void shutdownExecutor(ExecutorService executor, String name) {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(shutdownTimeout.toSeconds(), TimeUnit.SECONDS)) {
                log.warn("{} did not terminate gracefully, forcing on: {}", name, member.getId());
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private <T> T complete(Function<ProtoKERLAdapter, T> func) {
        try {
            return func.apply(new ProtoKERLAdapter(kerl));
        } catch (InvalidKeyEventException | UnmetSigningThresholdException | UnmetWitnessThresholdException e) {
            log.info("Event refused: {} on: {}", e.getMessage(), member.getId());
            throw REFUSED.withDescription(e.getMessage()).asRuntimeException();
        } catch (MissingSealException e) {
            log.info("Not taken yet: {} on: {}", e.getMessage(), member.getId());
            throw NOT_SEALED.withDescription(e.getMessage()).asRuntimeException();
        } catch (Exception e) {
            log.error("Error completing on: {}", member.getId(), e);
            throw new DhtResourceException("Completion operation failed", e);
        }
    }

    /**
     * Ask the replicas for the log of an identifier, until their answers tell the current state
     *
     * @return the current state, or empty if the answers did not tell it in time
     */
    private Optional<KeyLogs.Log> readLogs(Ident identifier, Digest digest, Instant deadline) {
        var replicas = context.bftSubset(digest);
        var logs = new KeyLogs(Identifier.from(identifier), context.quorum(), tolerance(replicas.size()),
                               digestAlgorithm());
        return askForLogs(identifier, digest, replicas, deadline, logs::told);
    }

    /** @return the log as the replicas have it, whether its seals are there or not, or empty if they did not tell */
    private Optional<KeyLogs.Log> readLog(Identifier identifier, Instant deadline) {
        if (!started.get()) {
            return Optional.empty();
        }
        var ident = identifier.toIdent();
        try {
            // With a bias below 3 one faulty replica and one that lags are a majority, so they have to answer the same
            var log = context.getBias() < 3 ? Optional.ofNullable(getStored(ident))
                                                      .flatMap(l -> KeyLogs.read(identifier, l, digestAlgorithm()))
                                            : readLogs(ident, digestAlgorithm().digest(ident.toByteString()), deadline);
            return log.filter(l -> !l.events().isEmpty());
        } catch (DhtException e) {
            log.info("Cannot read the log of: {} on: {}", identifier, member.getId(), e);
            return Optional.empty();
        }
    }

    /** @return what counts of the log of a delegated identifier, see {@link SealedLogs} */
    private KeyLogs.Log countedLog(Ident identifier) {
        var id = Identifier.from(identifier);
        var deadline = Instant.now().plus(operationTimeout);
        return readLog(id, deadline).flatMap(l -> seals.counted(l, deadline)).orElseThrow(() -> notTold(id));
    }

    private DhtException notTold(Identifier identifier) {
        return new DhtResourceException("Cannot tell what is sealed of: %s on: %s".formatted(identifier, member.getId()));
    }

    private static KeyState_ current(KeyLogs.Log log) {
        return log.state() == null ? KeyState_.getDefaultInstance() : log.state().toKeyState_();
    }

    /** @return the state, or the default instance if it is one that the delegator has not sealed */
    private KeyState_ counted(KeyState_ state) {
        return counts(state) ? state : KeyState_.getDefaultInstance();
    }

    private boolean counts(KeyState_ state) {
        return !isDelegated(state) || countedLog(state.getCoordinates().getIdentifier()).events()
                                                                                       .contains(Digest.from(
                                                                                       state.getDigest()));
    }

    private static boolean isDelegated(KeyState_ state) {
        return state != null && state.hasDelegatingIdentifier() && !Identifier.NONE_IDENT.equals(
        state.getDelegatingIdentifier());
    }

    /** Append after the seals that the events need have been read, see {@link SealedLogs#with} */
    private List<KeyState_> appendSealed(Stream<KeyEvent> events,
                                          Function<ProtoKERLAdapter, List<KeyState_>> append) {
        List<KeyEvent> read;
        try {
            read = events.toList();
        } catch (RuntimeException e) {
            log.debug("Unreadable event on: {}", member.getId(), e); // the append says so
            read = List.of();
        }
        return seals.with(read, kerl, sealTime, () -> complete(append));
    }

    /**
     * The check for one that is met for the first time, see {@link LogComparison}. It asks the replicas of the
     * identifier. It says RETRY while this DHT is not started, or knows no replicas.
     *
     * @param limit - the time to wait for the replicas. The one that is met waits as long
     * @throws IllegalStateException if the bias of the context is less than 3: of 2t + 1 replicas only one honest one may
     *                               have an event that is stored, and the others cannot tell it from a faulty one
     */
    public FirstSight firstSight(Duration limit) {
        if (context.getBias() < 3) {
            throw new IllegalStateException("Logs cannot be compared with a bias of: " + context.getBias());
        }
        return (identifier, log) -> {
            var ident = identifier.toIdent();
            var digest = digestAlgorithm().digest(ident.toByteString());
            var replicas = context.bftSubset(digest);
            if (!started.get() || replicas.isEmpty()) {
                return FirstSight.Verdict.RETRY;
            }
            var comparison = new LogComparison(identifier, log, replicas.size(), tolerance(replicas.size()),
                                               digestAlgorithm());
            if (comparison.verdict() == FirstSight.Verdict.REFUSE) {
                return FirstSight.Verdict.REFUSE; // not valid
            }
            try {
                return askForLogs(ident, digest, replicas, Instant.now().plus(limit),
                                  answer -> Optional.of(comparison.add(answer))
                                                    .filter(v -> v != FirstSight.Verdict.RETRY)).orElse(
                FirstSight.Verdict.RETRY);
            } catch (DhtResourceException e) {
                KerlDHT.log.info("Cannot compare the log of: {} on: {}", identifier, member.getId(), e);
                return FirstSight.Verdict.RETRY;
            }
        };
    }

    /**
     * Ask the replicas for the log of an identifier, until their answers are enough
     *
     * @param enough - is given each answer, one after another, and returns the result once there is one
     * @return the result, or empty if there was none in time
     */
    private <T> Optional<T> askForLogs(Ident identifier, Digest digest, Collection<? extends Member> replicas,
                                       Instant deadline, Function<KERL_, Optional<T>> enough) {
        var operation = "readLogs(%s)".formatted(Identifier.from(identifier));
        var result = new CompletableFuture<Optional<T>>();
        var iter = new SliceIterator<>(context.getId().toString(), member, replicas, dhtComms, scheduler).atOnce();
        iter.iterate(link -> link.getKERL(identifier), (answer, tally, destination, respondingMember) -> {
            if (answer.isEmpty()) {
                logFailure(operation, digest, tally, destination);
            } else if (!validationPipeline.verifyResponseSignature(answer.get(), respondingMember, destination)) {
                reportSignature(respondingMember, destination);
            } else {
                var told = enough.apply(answer.get());
                if (told.isPresent()) {
                    result.complete(told);
                    return false;
                }
            }
            return Instant.now().isBefore(deadline);
        }, () -> result.complete(Optional.empty()), operationsFrequency);
        try {
            return result.get(Math.max(1, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DhtResourceException("%s interrupted".formatted(operation), e);
        } catch (ExecutionException e) {
            throw new DhtResourceException("%s failed".formatted(operation), e.getCause());
        } catch (TimeoutException e) {
            return Optional.empty();
        }
    }

    /** How many of the replicas can be faulty. A group with fewer members than rings has fewer replicas */
    private int tolerance(int replicas) {
        return Math.max(0, replicas - 1) / context.getBias();
    }

    /**
     * The iteration over a slice stops without saying so once the time for the operation is up, so the wait ends here:
     * with what a majority has answered by then, and with an exception if none has
     */
    private <T> T await(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, String operation)
    throws InterruptedException, ExecutionException {
        try {
            return result.get(operationTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return timeUp(result, gathered, operation);
        } catch (ExecutionException e) {
            // the iteration over the slice has a time of its own, which can be up first
            if (e.getCause() instanceof TimeoutException) {
                return timeUp(result, gathered, operation);
            }
            throw e;
        }
    }

    private <T> T timeUp(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, String operation) {
        var max = gathered.maxEntry();
        if (max != null && max.getCount() >= context.quorum()) {
            result.complete(max.getElement());
            return max.getElement();
        }
        log.warn("No majority in time for: {} on: {}", operation, member.getId());
        var timedOut = new DhtTimeoutException(operationTimeout, operation);
        result.completeExceptionally(timedOut);
        throw timedOut;
    }

    private <T> T awaitQuorumRead(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, long startNanos,
                                  String metricName, String operation, String errorMessage) {
        try {
            var value = await(result, gathered, operation);
            dhtMetrics.recordReadLatency(metricName, System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumSuccess(metricName);
            return value;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            dhtMetrics.recordReadLatency(metricName, System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure(metricName);
            throw new DhtResourceException("%s interrupted".formatted(operation), e);
        } catch (ExecutionException e) {
            dhtMetrics.recordReadLatency(metricName, System.nanoTime() - startNanos);
            dhtMetrics.incrementQuorumFailure(metricName);
            if (e.getCause() instanceof DhtException unanswered) {
                throw unanswered;
            }
            throw new DhtResourceException(errorMessage, e.getCause());
        }
    }

    /**
     * An event that a majority of the replicas refuse is refused for good: there is no majority left that could take it.
     * A replica refuses an event that conflicts with its log or is not valid. One that only lacks what the event follows
     * does not.
     *
     * @return the append, where a refusal is an answer without a state
     */
    private Function<DhtService, KeyStates> unlessRefused(CompletableFuture<KeyStates> result,
                                                          Function<DhtService, KeyStates> append) {
        var refusals = new AtomicInteger();
        var notTaken = new AtomicInteger();
        return link -> {
            try {
                return append.apply(link);
            } catch (StatusRuntimeException e) {
                var refused = e.getStatus().getCode() == REFUSED.getCode();
                if (!refused && e.getStatus().getCode() != NOT_SEALED.getCode()) {
                    throw e;
                }
                // The replica has answered, so this is no failure of it
                if (refused && refusals.incrementAndGet() >= context.quorum()) {
                    result.completeExceptionally(new InvalidKeyEventException(
                    "Refused by a majority: %s".formatted(e.getStatus().getDescription())));
                }
                if (notTaken.incrementAndGet() >= context.quorum()) {
                    result.completeExceptionally(
                    new DhtResourceException("Not taken by a majority: %s".formatted(e.getStatus().getDescription())));
                }
                return KeyStates.getDefaultInstance();
            }
        };
    }

    private <T> void completeIt(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, String operation) {
        if (result.isDone()) {
            return;
        }
        var max = gathered.maxEntry();
        var majority = context.quorum();
        if (max != null) {
            if (max.getCount() >= majority) {
                var element = max.getElement();
                dhtMetrics.recordQuorumRespondentCount(operation, gathered.size());

                try {
                    result.complete(element);
                } catch (Exception e) {
                    log.error("Unable to complete it on {}", member.getId(), e);
                }

                // Detect divergent responses (potential Byzantine behavior)
                for (var entry : gathered.allResponsesWithProviders().entrySet()) {
                    if (!entry.getKey().equals(element)) {
                        for (var provider : entry.getValue()) {
                            byzantineProvider.recordQuorumFailure(provider.getId());
                            log.debug("Member {} returned divergent response (minority)", provider.getId());
                            dhtMetrics.incrementByzantineDetection("divergent_response");
                        }
                    }
                }

                schedulePostQuorumValidation(element, operation);
                return;
            }
        } else {
            log.warn("Unable to achieve majority, max agree: 0 required: {} on: {}", majority, member.getId());
        }
        result.completeExceptionally(new DhtQuorumException(
        majority, max == null ? 0 : max.getCount(), "mutate operation"));
    }

    private boolean failedMajority(CompletableFuture<?> result, int maxAgree, String operation) {
        var majority = context.quorum();
        log.debug("Unable to achieve majority read: {}, max agree: {} required: {} on: {}", operation, maxAgree,
                  majority, member.getId());
        return result.completeExceptionally(new DhtQuorumException(
        majority, maxAgree, operation));
    }

    private void initializeSchema() {
        try {
            PooledLogs.initialize(connectionPool, "/initialize-thoth.xml");
        } catch (IllegalStateException e) {
            log.error("Unable to initialize schema on: {}", member.getId(), e);
            throw e;
        }
    }

    private int maxCount(QuorumResponseTracker<?> gathered) {
        return gathered.maxCount();
    }

    void reportSignature(Member respondingMember, DhtService destination) {
        if (validationPipeline.isSignatureFailureProven(destination)) {
            byzantineProvider.recordSignatureFailure(respondingMember.getId(),
                                                     "Response signature verification failed");
        } else {
            byzantineProvider.recordUnknownKeys(respondingMember.getId());
        }
    }

    private <T> boolean mutate(QuorumResponseTracker<T> gathered, Optional<T> futureSailor, Member respondingMember,
                               Digest identifier, Supplier<Boolean> isTimedOut, AtomicInteger tally,
                               DhtService destination, String action, Runnable complete) {
        if (futureSailor.isEmpty()) {
            logFailure(action, identifier, tally, destination);
            recordFailureSignal(destination, isTimedOut, action, identifier);
            return !isTimedOut.get();
        }
        T content = futureSailor.get();

        // Verify write acknowledgment authenticity before adding to quorum
        if (!validationPipeline.verifyWriteAcknowledgment(content, respondingMember, destination)) {
            log.warn("Write acknowledgment verification failed for {} from: {} on: {}", action,
                     respondingMember.getId(), member.getId());
            byzantineProvider.recordSignatureFailure(respondingMember.getId(),
                                                     "Write acknowledgment verification failed");
            return !isTimedOut.get();
        }

        gathered.add(content, respondingMember, byzantineProvider);
        var majority = context.quorum();
        var agreed = gathered.maxCount();
        if (tally.getAndSet(agreed) < majority && agreed >= majority) {
            // The write holds. The others usually answer right away, and have the write before the next one if they are
            // waited for, but one that does not answer must not hold up the caller
            try {
                scheduler.schedule(() -> Thread.ofVirtual().start(Utils.wrapped(complete, log)), lastAnswers.toNanos(),
                                   TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException e) {
                complete.run();
            }
        }
        logResponse(action, identifier, tally, destination);
        return !isTimedOut.get();
    }

    private <T> boolean read(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, Member respondingMember,
                             AtomicInteger tally, Optional<T> futureSailor, Digest identifier,
                             Supplier<Boolean> isTimedOut, DhtService destination, String action) {
        return read(result, gathered, respondingMember, tally, futureSailor, identifier, isTimedOut, destination,
                    action, null);
    }

    private <T> boolean read(CompletableFuture<T> result, QuorumResponseTracker<T> gathered, Member respondingMember,
                             AtomicInteger tally, Optional<T> futureSailor, Digest identifier,
                             Supplier<Boolean> isTimedOut, DhtService destination, String action, String requestId) {
        if (futureSailor.isEmpty()) {
            logFailure(action, identifier, tally, destination);
            recordFailureSignal(destination, isTimedOut, action, identifier);
            return !isTimedOut.get();
        }
        T content = futureSailor.get();
        logResponse(action, identifier, tally, destination);

        // Phase 2: Verify response signature before adding to quorum (advisory only)
        if (!validationPipeline.verifyResponseSignature(content, respondingMember, destination)) {
            log.warn("Signature verification failed for {} from: {} on: {}", action, respondingMember.getId(),
                     member.getId());
            reportSignature(respondingMember, destination);
            return !isTimedOut.get();  // Reject this response, continue with quorum
        }

        // Phase 2: Validate response freshness when requestId is provided (timestamp-based)
        if (requestId != null) {
            var requestContext = validationPipeline.getRequestContext(requestId);
            if (!validationPipeline.validateResponseFreshness(content, requestContext, respondingMember, requestId)) {
                return !isTimedOut.get();  // Reject stale response, continue with quorum
            }
        }

        // Add response with equivocation detection
        gathered.add(content, respondingMember, byzantineProvider);
        var max = gathered.maxEntry();
        if (max != null) {
            tally.set(max.getCount());
            var ctxMajority = context.quorum();
            final var majority = tally.get() >= ctxMajority;
            if (majority) {
                var element = max.getElement();
                result.complete(element);
                schedulePostQuorumValidation(element, action);
                log.debug("Majority: {} achieved: {}: {} tally: {} on: {}", max.getCount(), action, identifier,
                          tally.get(), member.getId());
                return false;
            }
        }
        return !isTimedOut.get();
    }

    private void logFailure(String action, Digest identifier, AtomicInteger tally, DhtService destination) {
        var destinationId = destination != null && destination.getMember() != null ?
                            destination.getMember().getId().toString() : "<null>";
        if (destination == null) {
            log.warn("Failed {}: {} tally: {} from: <null destination>  on: {} - this should not happen",
                     action, identifier, tally, member.getId());
        } else {
            log.debug("Failed {}: {} tally: {} from: {}  on: {}", action, identifier, tally, destinationId,
                      member.getId());
        }
    }

    private void logResponse(String action, Digest identifier, AtomicInteger tally, DhtService destination) {
        var destinationId = destination != null && destination.getMember() != null ?
                            destination.getMember().getId().toString() : "<null>";
        if (destination == null) {
            log.warn("{}: {} tally: {} from: <null destination>  on: {} - this should not happen", action,
                     identifier, tally.get(), member.getId());
        } else {
            log.trace("{}: {} tally: {} from: {}  on: {}", action, identifier, tally.get(), destinationId,
                      member.getId());
        }
    }

    private void recordFailureSignal(DhtService destination, Supplier<Boolean> isTimedOut,
                                     String action, Digest identifier) {
        if (destination != null && destination.getMember() != null) {
            if (isTimedOut.get()) {
                byzantineProvider.recordTimeout(destination.getMember().getId());
            } else {
                byzantineProvider.recordQuorumFailure(destination.getMember().getId());
            }
        } else {
            byzantineProvider.recordConnectionFailure(member.getId(),
                "Connection failure during %s for %s".formatted(action, identifier));
        }
    }

    /**
     * Check what a quorum has answered against what this member holds. More members than can be faulty have said the same,
     * so if it does not hold here, it is this member that is behind or cannot read its store. Nobody is charged for it.
     */
    private <T> void schedulePostQuorumValidation(T element, String action) {
        Runnable validation = null;
        if (element instanceof KeyState_ keyState) {
            validation = () -> {
                var result = validationPipeline.validateKeyState(keyState, Set.of());
                if (!result.valid()) {
                    validationPipeline.reportFailure(result);
                    log.warn("Advisory: KeyState validation failed but accepted response: {}", action);
                }
            };
        } else if (element instanceof KeyStates keyStates) {
            validation = () -> {
                var result = validationPipeline.validateKeyStates(keyStates, Set.of());
                if (!result.valid()) {
                    validationPipeline.reportFailure(result);
                    log.warn("Advisory: KeyStates validation failed but accepted response: {}", action);
                }
            };
        }
        if (validation != null) {
            final Runnable task = validation;
            var validationFuture = CompletableFuture.runAsync(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    log.error("Validation failed with exception", e);
                }
            }, validationExecutor);
            inFlightValidations.add(validationFuture);
            validationFuture.whenComplete((v, ex) -> inFlightValidations.remove(validationFuture));
        }
    }

    public boolean isPoolExhausted() {
        return metricsCollector.isPoolExhausted();
    }

    public static class CompletionException extends Exception {

        private static final long serialVersionUID = 1L;

        public CompletionException(String message) {
            super(message);
        }
    }

    private class Service implements ProtoKERLService {

        @Override
        public List<KeyState_> append(KERL_ kerl_) {
            log.debug("appending kerl on: {}", member.getId());
            return appendSealed(kerl_.getEventsList().stream().map(e -> ProtobufEventFactory.from(e).event()),
                                k -> k.append(kerl_));
        }

        @Override
        public List<KeyState_> append(List<KeyEvent_> events) {
            log.debug("appending events on: {}", member.getId());
            return appendSealed(events.stream().map(ProtobufEventFactory::from), k -> k.append(events));
        }

        @Override
        public List<KeyState_> append(List<KeyEvent_> events, List<AttachmentEvent> attachments) {
            log.debug("appending events and attachments on: {}", member.getId());
            return appendSealed(events.stream().map(ProtobufEventFactory::from), k -> k.append(events, attachments));
        }

        @Override
        public Empty appendAttachments(List<AttachmentEvent> attachments) {
            log.debug("append attachments on: {}", member.getId());
            return complete(k -> k.appendAttachments(attachments));
        }

        @Override
        public Empty appendValidations(Validations validations) {
            log.debug("append validations on: {}", member.getId());
            return complete(k -> k.appendValidations(conflicts.settle(validations)));
        }

        @Override
        public Attachment getAttachment(EventCoords coordinates) {
            log.trace("get attachments for coordinates on: {}", member.getId());
            return complete(k -> k.getAttachment(coordinates));
        }

        @Override
        public KERL_ getKERL(Ident identifier) {
            log.trace("get kerl for identifier on: {}", member.getId());
            return complete(k -> k.getKERL(identifier));
        }

        @Override
        public KeyEvent_ getKeyEvent(EventCoords coordinates) {
            return complete(k -> k.getKeyEvent(coordinates));
        }

        @Override
        public KeyState_ getKeyState(EventCoords coordinates) {
            log.trace("get key state for coordinates on: {}", member.getId());
            return complete(k -> k.getKeyState(coordinates));
        }

        @Override
        public KeyState_ getKeyState(Ident identifier, ULong sequenceNumber) {
            if (log.isTraceEnabled()) {
                log.trace("get key state for {}:{} on: {}", Identifier.from(identifier), sequenceNumber,
                          member.getId());
            }
            return complete(k -> k.getKeyState(identifier, sequenceNumber));
        }

        @Override
        public KeyState_ getKeyState(Ident identifier) {
            log.trace("get key state for identifier on: {}", member.getId());
            return complete(k -> k.getKeyState(identifier));
        }

        @Override
        public KeyState_ getKeyStateSeqNum(IdentAndSeq request) {
            return getKeyState(request.getIdentifier(), ULong.valueOf(request.getSequenceNumber()));
        }

        @Override
        public KeyStateWithAttachments_ getKeyStateWithAttachments(EventCoords coords) {
            log.trace("get key state with attachments for coordinates on: {}", member.getId());
            return complete(k -> k.getKeyStateWithAttachments(coords));
        }

        @Override
        public KeyStateWithEndorsementsAndValidations_ getKeyStateWithEndorsementsAndValidations(
        EventCoords coordinates) {
            log.trace("get key state with endorsements and attachments for coordinates on: {}", member.getId());
            return complete(k -> {
                final var fs = new CompletableFuture<KeyStateWithEndorsementsAndValidations_>();
                KeyStateWithAttachments_ ksa = k.getKeyStateWithAttachments(coordinates);
                var validations = complete(ks -> ks.getValidations(coordinates));

                return ksa == null ? KeyStateWithEndorsementsAndValidations_.getDefaultInstance()
                                   : KeyStateWithEndorsementsAndValidations_.newBuilder()
                                                                            .setState(ksa.getState())
                                                                            .putAllEndorsements(
                                                                            ksa.getAttachment().getEndorsementsMap())
                                                                            .addAllValidations(
                                                                            validations.getValidationsList())
                                                                            .build();
            });
        }

        @Override
        public Validations getValidations(EventCoords coordinates) {
            log.trace("get validations for coordinates on: {}", member.getId());
            return complete(k -> k.getValidations(coordinates));
        }
    }

}
