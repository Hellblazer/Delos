/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSAggregate;
import com.hellblazer.delos.cryptography.bls.BLSSignature;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.witness.aggregation.AccumulationResult;
import com.hellblazer.delos.witness.aggregation.BLSReceiptAggregator;
import com.hellblazer.delos.witness.aggregation.SignatureFormat;
import com.hellblazer.delos.witness.aggregation.SignatureAccumulator;
import com.hellblazer.delos.witness.aggregation.storage.AggregateReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.RecursiveReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.StorageException;
import com.hellblazer.delos.witness.aggregation.storage.memory.InMemoryAggregateReceiptStore;
import com.hellblazer.delos.witness.aggregation.storage.memory.InMemoryRecursiveReceiptStore;
import com.hellblazer.delos.witness.metrics.BLSMetrics;
import com.hellblazer.delos.witness.migration.MigrationPhase;
import com.hellblazer.delos.witness.receipt.AggregateWitnessReceipt;
import com.hellblazer.delos.witness.validation.RuntimeByzantineValidator;
import com.hellblazer.delos.witness.validation.ValidationStatus;
import com.hellblazer.delos.witness.validation.graceful.DegradedThresholdCalculator;
import com.hellblazer.delos.witness.validation.graceful.SignatureBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.hellblazer.delos.cryptography.QualifiedBase64.qb64;

/**
 * Witness receipt manager for M-of-N threshold receipt collection.
 * <p>
 * Coordinates receipt collection across witness committee:
 * - Collects witness signatures for events
 * - Tracks collection state (signatures, threshold achievement)
 * - Manages in-flight collections during view changes
 * - Provides drain period for graceful transitions
 * </p>
 * <p>
 * Thread-safe: Uses concurrent collections and read-write locks.
 * </p>
 */
public class WitnessReceiptManager {

    private static final Logger log = LoggerFactory.getLogger(WitnessReceiptManager.class);

    /**
     * Buffer key for tracking buffered BLS signatures.
     * Used to store committeeIndex for each buffered signature during view transitions.
     */
    private record BufferKey(EventCoordinates event, Identifier member) {}

    private final WitnessParameters parameters;
    private final SignatureFormat signatureFormat;
    private final MigrationPhase migrationPhase;
    private final BLSReceiptAggregator blsAggregator;
    private final ReadWriteLock lock;

    // Graceful degradation support (nullable for backward compatibility)
    private final SignatureBuffer signatureBuffer;
    private final Supplier<Boolean> isViewChangeActive;
    private final DegradedThresholdCalculator degradedCalculator;

    // Metrics support (nullable for backward compatibility)
    private final BLSMetrics metrics;

    // Receipt storage (Phase 3.4.5 - storage integration)
    private final AggregateReceiptStore aggregateReceiptStore;
    private final RecursiveReceiptStore recursiveReceiptStore;

    // Phase 1A-3-C.1: Runtime Byzantine quorum enforcement (nullable)
    private volatile RuntimeByzantineValidator byzantineValidator;

    /** Null if whoever brings the signatures has verified them */
    private volatile SignatureCheck signatureCheck;

    // Phase 1A: Fireflies gossip broadcaster for receipt propagation (nullable)
    private volatile com.hellblazer.delos.witness.gossip.ReceiptGossipBroadcaster gossipBroadcaster;

    // Map: EventCoordinates -> CollectionState
    private final Map<CollectionKey, CollectionState> collections = new ConcurrentHashMap<>();
    private final List<Consumer<AggregateWitnessReceipt>> receiptListeners = new CopyOnWriteArrayList<>();

    // Map: BufferKey -> committeeIndex (for buffered BLS signatures)
    private final Map<BufferKey, Integer> committeeIndexMap = new ConcurrentHashMap<>();

    /**
     * Create receipt manager with parameters (backward compatible constructor).
     *
     * @param parameters Witness configuration (threshold, drain period, signature format, etc.)
     */
    public WitnessReceiptManager(WitnessParameters parameters) {
        this(parameters, null, null, null);
    }

    /**
     * Create receipt manager with graceful degradation support.
     *
     * @param parameters Witness configuration (threshold, drain period, signature format, etc.)
     * @param signatureBuffer Signature buffer for buffering during view changes (nullable)
     * @param isViewChangeActive Supplier to check if view change is active (nullable)
     * @param degradedCalculator Calculator for degraded thresholds during Byzantine detection (nullable)
     */
    public WitnessReceiptManager(
        WitnessParameters parameters,
        SignatureBuffer signatureBuffer,
        Supplier<Boolean> isViewChangeActive,
        DegradedThresholdCalculator degradedCalculator
    ) {
        this(parameters, signatureBuffer, isViewChangeActive, degradedCalculator, null);
    }

    /**
     * Create receipt manager with graceful degradation and metrics support.
     *
     * @param parameters Witness configuration (threshold, drain period, signature format, etc.)
     * @param signatureBuffer Signature buffer for buffering during view changes (nullable)
     * @param isViewChangeActive Supplier to check if view change is active (nullable)
     * @param degradedCalculator Calculator for degraded thresholds during Byzantine detection (nullable)
     * @param metrics BLS metrics collector (nullable)
     */
    public WitnessReceiptManager(
        WitnessParameters parameters,
        SignatureBuffer signatureBuffer,
        Supplier<Boolean> isViewChangeActive,
        DegradedThresholdCalculator degradedCalculator,
        BLSMetrics metrics
    ) {
        this(parameters, signatureBuffer, isViewChangeActive, degradedCalculator, metrics, null, null);
    }

    /**
     * Create receipt manager with storage integration (Phase 3.4.5).
     *
     * @param parameters Witness configuration (threshold, drain period, signature format, etc.)
     * @param signatureBuffer Signature buffer for buffering during view changes (nullable)
     * @param isViewChangeActive Supplier to check if view change is active (nullable)
     * @param degradedCalculator Calculator for degraded thresholds during Byzantine detection (nullable)
     * @param metrics BLS metrics collector (nullable)
     * @param aggregateReceiptStore Storage for aggregate receipts (nullable, defaults to in-memory)
     * @param recursiveReceiptStore Storage for recursive receipts (nullable, defaults to in-memory)
     */
    public WitnessReceiptManager(
        WitnessParameters parameters,
        SignatureBuffer signatureBuffer,
        Supplier<Boolean> isViewChangeActive,
        DegradedThresholdCalculator degradedCalculator,
        BLSMetrics metrics,
        AggregateReceiptStore aggregateReceiptStore,
        RecursiveReceiptStore recursiveReceiptStore
    ) {
        this.parameters = Objects.requireNonNull(parameters, "parameters required");
        this.signatureFormat = parameters.signatureFormat();
        this.migrationPhase = parameters.migrationPhase();

        // Create BLS aggregator if BLS supported (pass metrics for instrumentation)
        this.blsAggregator = (migrationPhase == MigrationPhase.DUAL || migrationPhase == MigrationPhase.BLS_ONLY)
            ? new BLSReceiptAggregator(Duration.ofMinutes(10), metrics)
            : null;

        this.lock = new ReentrantReadWriteLock();

        // Graceful degradation support (nullable for feature flag pattern)
        this.signatureBuffer = signatureBuffer;
        this.isViewChangeActive = isViewChangeActive;
        this.degradedCalculator = degradedCalculator;

        // Metrics support (nullable for backward compatibility)
        this.metrics = metrics;

        // Receipt storage (nullable, fallback to in-memory)
        this.aggregateReceiptStore = aggregateReceiptStore != null
            ? aggregateReceiptStore
            : new InMemoryAggregateReceiptStore();
        this.recursiveReceiptStore = recursiveReceiptStore != null
            ? recursiveReceiptStore
            : new InMemoryRecursiveReceiptStore();
    }

    /**
     * Set the RuntimeByzantineValidator for pre-validation enforcement.
     * <p>
     * Phase 1A-3-C.1: When set, signature submissions are pre-validated for:
     * <ul>
     *   <li>Committee membership</li>
     *   <li>Early quorum rejection</li>
     *   <li>Byzantine member rejection</li>
     * </ul>
     *
     * @param validator The validator instance (nullable to disable)
     */
    public void setByzantineValidator(RuntimeByzantineValidator validator) {
        this.byzantineValidator = validator;
    }

    /**
     * Count only the BLS signatures that pass the check. Without one the caller has to have verified them: a receipt with
     * one wrong signature never verifies, and it is stored. A collection that was begun without the check begins again,
     * unless it is complete
     */
    public void setSignatureCheck(SignatureCheck check) {
        this.signatureCheck = check;
    }

    /**
     * @return the check of BLS signatures, or null if there is none
     */
    public SignatureCheck getSignatureCheck() {
        return signatureCheck;
    }

    /** Whether the signature may count: ACCEPTED, or why not. Asked again for the seat when it is counted */
    private ValidationStatus check(EventCoordinates event, Identifier member, int seat, BLSSignature signature) {
        var check = signatureCheck;
        var status = check == null ? ValidationStatus.ACCEPTED
                                   : !hasSeat(check.committee(event), member, seat)
                                     ? ValidationStatus.REJECTED_NOT_IN_COMMITTEE
                                     : check.verify(event, member, signature) ? ValidationStatus.ACCEPTED
                                                                              : ValidationStatus.REJECTED_INVALID_SIGNATURE;
        if (metrics != null) {
            switch (status) {
            case REJECTED_NOT_IN_COMMITTEE -> metrics.incrementRejectedNotInCommittee();
            case REJECTED_INVALID_SIGNATURE -> metrics.incrementRejectedInvalidSignature();
            default -> {
            }
            }
        }
        return status;
    }

    private static boolean hasSeat(List<Identifier> committee, Identifier member, int seat) {
        return seat < committee.size() && committee.get(seat).equals(member);
    }

    /**
     * The committee that the signatures of the event have to be of, null if they are not checked. The signatures that were
     * collected from another one are dropped, unless there were enough: one receipt cannot be of two committees. With the
     * lock
     */
    private List<Identifier> presentCommittee(EventCoordinates event) {
        var check = signatureCheck;
        if (check == null) {
            return null;
        }
        var committee = check.committee(event);
        var key = new CollectionKey(event, SignatureFormat.BLS_12_381);
        var state = collections.get(key);
        if (state != null && !state.isThresholdAchieved() && !committee.equals(state.committee)) {
            log.info("Collecting the signatures of event: {} again, its committee has changed", event);
            collections.remove(key);
            blsAggregator.removeAccumulation(event);
            forgetValidation(event);
        }
        return committee;
    }

    private void dropThoseOfAnotherCommittee(EventCoordinates event) {
        if (signatureCheck == null) {
            return;
        }
        lock.writeLock().lock();
        try {
            presentCommittee(event);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private CollectionState collection(EventCoordinates event, List<Identifier> committee) {
        return collections.computeIfAbsent(new CollectionKey(event, SignatureFormat.BLS_12_381), _ -> {
            var state = new CollectionState(SignatureFormat.BLS_12_381, parameters.threshold());
            state.committee = committee;
            return state;
        });
    }

    /**
     * Get the RuntimeByzantineValidator.
     *
     * @return The validator or null if not configured
     */
    public RuntimeByzantineValidator getByzantineValidator() {
        return byzantineValidator;
    }

    /**
     * Set the ReceiptGossipBroadcaster for receipt propagation.
     * <p>
     * Phase 1A: When set, receipts are broadcast via Fireflies gossip
     * when M-of-N threshold is achieved. Enables:
     * <ul>
     *   <li>Anti-entropy reconciliation across witnesses</li>
     *   <li>Distributed receipt queries</li>
     *   <li>Receipt propagation for non-committee members</li>
     * </ul>
     *
     * @param broadcaster The broadcaster instance (nullable to disable)
     */
    public void setGossipBroadcaster(com.hellblazer.delos.witness.gossip.ReceiptGossipBroadcaster broadcaster) {
        this.gossipBroadcaster = broadcaster;
    }

    /**
     * Get the ReceiptGossipBroadcaster.
     *
     * @return The broadcaster or null if not configured
     */
    public com.hellblazer.delos.witness.gossip.ReceiptGossipBroadcaster getGossipBroadcaster() {
        return gossipBroadcaster;
    }

    /**
     * Add witness Ed25519 signature to receipt collection for event.
     * <p>
     * Signatures are deduplicated by member - each member can contribute one signature.
     * Nothing is verified here, neither the signature nor who the member is: the caller has done that.
     * They stay in memory: there is no aggregate receipt of them to store. An event takes none any more once its BLS
     * signatures are dropped and its receipt is in the store.
     * </p>
     *
     * @param event  Event coordinates being witnessed
     * @param member Witness member who signed
     * @param signature Signature digest
     * @throws IllegalStateException if Ed25519 is not supported in current migration phase
     */
    public void addSignature(EventCoordinates event, Identifier member, Digest signature) {
        // Check if Ed25519 is supported in current phase
        if (migrationPhase == MigrationPhase.BLS_ONLY) {
            throw new IllegalStateException("Ed25519 signatures not supported in BLS_ONLY phase");
        }

        Objects.requireNonNull(event, "event required");
        Objects.requireNonNull(member, "member required");
        Objects.requireNonNull(signature, "signature required");

        lock.writeLock().lock();
        try {
            if (blsAggregator != null && isStored(event)) {
                return;
            }
            var key = new CollectionKey(event, SignatureFormat.ED25519);
            var state = collections.computeIfAbsent(key, k ->
                new CollectionState(SignatureFormat.ED25519, parameters.threshold())
            );

            // Add signature, deduplicating by member
            state.addSignature(member, signature);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Add BLS signature for an event.
     * <p>
     * Used during DUAL and BLS_ONLY phases for signature aggregation. See
     * {@link #setSignatureCheck(SignatureCheck)} for who verifies the signature. If the committee of the event has changed
     * since the last one, the signatures so far are dropped, and the members have to be asked again.
     * </p>
     *
     * @param event Event coordinates being witnessed
     * @param member Committee member identifier
     * @param committeeIndex Member's index in committee
     * @param signature BLS signature from member
     * @throws IllegalStateException if BLS is not supported in current migration phase
     * @throws NullPointerException if any required parameter is null
     * @throws IllegalArgumentException if committeeIndex < 0, or the signature does not pass the check
     */
    public void addBLSSignature(
        EventCoordinates event,
        Identifier member,
        int committeeIndex,
        BLSSignature signature
    ) {
        // Check if BLS is supported in current phase (before validation)
        if (migrationPhase == MigrationPhase.INIT) {
            throw new IllegalStateException("BLS signatures not supported in INIT phase");
        }

        Objects.requireNonNull(event, "event required");
        Objects.requireNonNull(member, "member required");
        Objects.requireNonNull(signature, "signature required");

        if (committeeIndex < 0) {
            throw new IllegalArgumentException("committeeIndex must be >= 0, got: " + committeeIndex);
        }

        var asked = signatureCheck;
        var status = check(event, member, committeeIndex, signature);
        if (status != ValidationStatus.ACCEPTED) {
            throw new IllegalArgumentException("Signature from " + member + ": " + status);
        }

        // Start latency measurement
        var startNanos = System.nanoTime();
        var thresholdMet = false;

        lock.writeLock().lock();
        try {
            if (isStored(event)) {
                if (metrics != null) {
                    metrics.incrementRejectedLate();
                }
                return;
            }
            // Get or create collection state for this event
            var committee = presentCommittee(event);
            // the view or the check may have changed just now
            if (committee != null && !hasSeat(committee, member, committeeIndex)) {
                throw new IllegalArgumentException("Signature from " + member + ": the committee has changed");
            }
            if (asked != signatureCheck) {
                status = check(event, member, committeeIndex, signature);
                if (status != ValidationStatus.ACCEPTED) {
                    throw new IllegalArgumentException("Signature from " + member + ": " + status);
                }
            }
            var state = collection(event, committee);

            // Accumulate in BLS aggregator
            var result = blsAggregator.accumulate(
                event,
                member,
                committeeIndex,
                signature,
                parameters.threshold(),
                parameters.epoch()
            );

            // Handle accumulation result
            switch (result) {
                case AccumulationResult.Accumulated acc -> {
                    state.recordSignature(member);
                    // Record successful accumulation latency
                    recordLatency(startNanos);
                    // Update active accumulator count
                    updateActiveAccumulators();
                }
                case AccumulationResult.ThresholdMet tm -> {
                    state.recordSignature(member);
                    state.markThresholdMet(tm.snapshot());
                    thresholdMet = true;
                    // Record successful accumulation latency
                    recordLatency(startNanos);
                    // Record completion
                    if (metrics != null) {
                        metrics.recordCompletedAccumulation();
                    }
                    // Update active accumulator count
                    updateActiveAccumulators();
                }
                case AccumulationResult.AlreadyPresent ap -> {
                    // Duplicate, ignore (idempotent)
                    if (metrics != null) {
                        metrics.incrementRejectedDuplicate();
                    }
                }
                case AccumulationResult.LateSigner ls -> {
                    // Late signer, ignore (already met threshold)
                    if (metrics != null) {
                        metrics.incrementRejectedLate();
                    }
                }
                case AccumulationResult.InvalidSignature is -> {
                    throw new IllegalArgumentException(
                        "Invalid signature from " + member + ": " + is.reason()
                    );
                }
                case AccumulationResult.EpochMismatch em -> {
                    if (metrics != null) {
                        metrics.incrementRejectedEpoch();
                    }
                    throw new IllegalArgumentException(
                        "Epoch mismatch from " + member +
                        ": expected " + em.expectedEpoch() +
                        ", got " + em.providedEpoch()
                    );
                }
                case AccumulationResult.ViewRefMismatch vm -> {
                    if (metrics != null) {
                        metrics.incrementRejectedViewRef();
                    }
                    throw new IllegalArgumentException(
                        "ViewRef mismatch from " + member
                    );
                }
                case AccumulationResult.Buffered buf -> {
                    // Phase 1C-3-C (Delos-3961): Buffer signature during view change
                    if (signatureBuffer != null && isViewChangeActive != null && isViewChangeActive.get()) {
                        // Store signature in buffer
                        var position = signatureBuffer.buffer(
                            member,
                            signature.toBytes(),
                            new byte[0], // message placeholder (not needed for replay)
                            event,
                            parameters.epoch()
                        );

                        // Store committeeIndex for replay
                        var bufferKey = new BufferKey(event, member);
                        committeeIndexMap.put(bufferKey, committeeIndex);

                        log.debug("Signature buffered for member {} at position {} during view change " +
                                  "(epoch {}, expected replay epoch {})",
                                  member, position, parameters.epoch(), buf.expectedReplayEpoch());
                    } else {
                        // Buffer feature not enabled or not during view change - signature will be dropped
                        log.warn("Signature from {} cannot be buffered (buffer: {}, viewChange: {})",
                                 member, signatureBuffer != null,
                                 isViewChangeActive != null && isViewChangeActive.get());
                    }
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
        if (thresholdMet) {
            finish(event);
        }
    }

    /**
     * Validate and add BLS signature with pre-validation enforcement.
     * <p>
     * Phase 1A-3-C.1: Runtime Byzantine quorum enforcement.
     * Performs pre-validation before accumulation:
     * <ul>
     *   <li>Committee membership check</li>
     *   <li>Early quorum rejection</li>
     *   <li>Byzantine member rejection</li>
     * </ul>
     * Returns detailed ValidationStatus instead of throwing exceptions.
     *
     * @param event Event coordinates being witnessed
     * @param member Committee member identifier
     * @param committeeIndex Member's index in committee
     * @param signature BLS signature from member
     * @return ValidationStatus indicating result of validation and accumulation
     * @throws IllegalStateException if BLS is not supported in current migration phase
     */
    public ValidationStatus validateAndAddBLSSignature(
        EventCoordinates event,
        Identifier member,
        int committeeIndex,
        BLSSignature signature
    ) {
        // Check if BLS is supported in current phase (before validation)
        if (migrationPhase == MigrationPhase.INIT) {
            throw new IllegalStateException("BLS signatures not supported in INIT phase");
        }

        Objects.requireNonNull(event, "event required");
        Objects.requireNonNull(member, "member required");
        Objects.requireNonNull(signature, "signature required");

        if (committeeIndex < 0) {
            throw new IllegalArgumentException("committeeIndex must be >= 0, got: " + committeeIndex);
        }

        // before the validator is asked, as it remembers who has signed
        dropThoseOfAnotherCommittee(event);

        // Phase 1A-3-C.1: Pre-validation if validator configured
        if (byzantineValidator != null) {
            var validationResult = byzantineValidator.validate(event, member);
            if (!validationResult.status().isAccepted()) {
                log.debug("Pre-validation rejected {} for event {}: {}",
                          member, event, validationResult.reason());

                // Update metrics based on rejection type
                if (metrics != null) {
                    switch (validationResult.status()) {
                        case REJECTED_NOT_IN_COMMITTEE -> metrics.incrementRejectedNotInCommittee();
                        case REJECTED_DUPLICATE -> metrics.incrementRejectedDuplicate();
                        case REJECTED_QUORUM_MET -> metrics.incrementRejectedLate();
                        case REJECTED_BYZANTINE -> metrics.incrementRejectedByzantine();
                        default -> { /* no specific metric */ }
                    }
                }

                return validationResult.status();
            }
        }

        var asked = signatureCheck;
        var status = check(event, member, committeeIndex, signature);
        if (status != ValidationStatus.ACCEPTED) {
            log.warn("Signature from {} for event {}: {}", member, event, status);
            return status;
        }

        // Start latency measurement
        var startNanos = System.nanoTime();
        var thresholdMet = false;

        lock.writeLock().lock();
        try {
            if (isStored(event)) {
                forgetValidation(event);
                if (metrics != null) {
                    metrics.incrementRejectedLate();
                }
                return ValidationStatus.REJECTED_QUORUM_MET;
            }
            // Get or create collection state for this event
            var committee = presentCommittee(event);
            // the view or the check may have changed just now
            if (committee != null && !hasSeat(committee, member, committeeIndex)) {
                return ValidationStatus.REJECTED_NOT_IN_COMMITTEE;
            }
            if (asked != signatureCheck) {
                status = check(event, member, committeeIndex, signature);
                if (status != ValidationStatus.ACCEPTED) {
                    return status;
                }
            }
            var state = collection(event, committee);

            // Accumulate in BLS aggregator
            var result = blsAggregator.accumulate(
                event,
                member,
                committeeIndex,
                signature,
                parameters.threshold(),
                parameters.epoch()
            );

            // Handle accumulation result and return ValidationStatus
            return switch (result) {
                case AccumulationResult.Accumulated acc -> {
                    state.recordSignature(member);
                    recordLatency(startNanos);
                    updateActiveAccumulators();

                    // Record acceptance in validator
                    if (byzantineValidator != null) {
                        byzantineValidator.recordAccepted(event, member);
                    }

                    yield ValidationStatus.ACCEPTED;
                }
                case AccumulationResult.ThresholdMet tm -> {
                    state.recordSignature(member);
                    state.markThresholdMet(tm.snapshot());
                    thresholdMet = true;
                    recordLatency(startNanos);
                    if (metrics != null) {
                        metrics.recordCompletedAccumulation();
                    }
                    updateActiveAccumulators();

                    // Record acceptance and quorum in validator
                    if (byzantineValidator != null) {
                        byzantineValidator.recordAccepted(event, member);
                        byzantineValidator.recordQuorumMet(event);
                    }

                    yield ValidationStatus.ACCEPTED;
                }
                case AccumulationResult.AlreadyPresent ap -> {
                    if (metrics != null) {
                        metrics.incrementRejectedDuplicate();
                    }
                    yield ValidationStatus.REJECTED_DUPLICATE;
                }
                case AccumulationResult.LateSigner ls -> {
                    if (metrics != null) {
                        metrics.incrementRejectedLate();
                    }
                    yield ValidationStatus.REJECTED_QUORUM_MET;
                }
                case AccumulationResult.InvalidSignature is -> {
                    if (metrics != null) {
                        metrics.incrementRejectedInvalidSignature();
                    }
                    log.warn("Invalid signature from {} for event {}: {}",
                             member, event, is.reason());
                    yield ValidationStatus.REJECTED_INVALID_SIGNATURE;
                }
                case AccumulationResult.EpochMismatch em -> {
                    if (metrics != null) {
                        metrics.incrementRejectedEpoch();
                    }
                    yield ValidationStatus.REJECTED_EPOCH_MISMATCH;
                }
                case AccumulationResult.ViewRefMismatch vm -> {
                    if (metrics != null) {
                        metrics.incrementRejectedViewRef();
                    }
                    yield ValidationStatus.REJECTED_VIEW_MISMATCH;
                }
                case AccumulationResult.Buffered buf -> {
                    // Buffer signature during view change
                    if (signatureBuffer != null && isViewChangeActive != null && isViewChangeActive.get()) {
                        var position = signatureBuffer.buffer(
                            member,
                            signature.toBytes(),
                            new byte[0],
                            event,
                            parameters.epoch()
                        );
                        var bufferKey = new BufferKey(event, member);
                        committeeIndexMap.put(bufferKey, committeeIndex);
                        log.debug("Signature buffered for member {} at position {}", member, position);
                    }
                    yield ValidationStatus.BUFFERED;
                }
            };
        } finally {
            lock.writeLock().unlock();
            if (thresholdMet) {
                finish(event);
            }
        }
    }

    /**
     * Record signature receipt latency in microseconds.
     *
     * @param startNanos Start time in nanoseconds
     */
    /**
     * Have the listener called with each aggregate receipt when its signatures reach the threshold. The receipt is in the
     * store by then, unless the store failed. A listener may see the receipt of an event again: when the store had lost or
     * dropped it, and enough signatures came once more
     */
    public void addReceiptListener(Consumer<AggregateWitnessReceipt> listener) {
        receiptListeners.add(Objects.requireNonNull(listener, "listener required"));
    }

    /** Store the receipt, then tell of it. Called without the lock */
    private void finish(EventCoordinates event) {
        store(event);
        announce(event);
    }

    /** The key of the event's receipt: two events for the same place in a log have a receipt each */
    static String keyOf(EventCoordinates event) {
        return qb64(DigestAlgorithm.DEFAULT.digest(event.toEventCoords().toByteString()));
    }

    /** Put the finished receipt of the event into the store. One that the store does not take stays in memory */
    private void store(EventCoordinates event) {
        var state = collections.get(new CollectionKey(event, SignatureFormat.BLS_12_381));
        if (state == null || state.storedAt != null) {
            return;
        }
        collectedReceipt(event).ifPresent(receipt -> {
            try {
                aggregateReceiptStore.store(keyOf(event), receipt);
                state.storedAt = Instant.now();
            } catch (StorageException e) {
                log.warn("Cannot store the receipt of event: {}, it stays in memory", event, e);
            }
        });
    }

    /**
     * End the collection for the event. The thread that brought the last signature stores the receipt after it has given up
     * the lock, so it may come later: a finished receipt is stored here first, with the lock, and the collection stays if
     * the store does not take it. The next cleanup tries again
     */
    private void endCollection(EventCoordinates event) {
        lock.writeLock().lock();
        try {
            if (blsAggregator != null) {
                store(event);
                var state = collections.get(new CollectionKey(event, SignatureFormat.BLS_12_381));
                if (state != null && state.isThresholdAchieved() && state.storedAt == null) {
                    return;
                }
            }
            dropCollection(event);
        } finally {
            lock.writeLock().unlock();
        }
    }

    private Optional<AggregateWitnessReceipt> storedReceipt(EventCoordinates event) {
        try {
            return aggregateReceiptStore.retrieve(keyOf(event));
        } catch (StorageException e) {
            log.warn("Cannot read the stored receipt of event: {}", event, e);
            return Optional.empty();
        }
    }

    /**
     * Whether nothing is collected for the event because it has its receipt. It takes no more signatures then. Asked with
     * the lock where a collection is started, or one that ends at that moment would be followed by another. If the store
     * cannot be read, the signatures are collected again, and the store keeps the receipt it has
     */
    public boolean isStored(EventCoordinates event) {
        return !collections.containsKey(new CollectionKey(event, SignatureFormat.BLS_12_381))
               && storedReceipt(event).isPresent();
    }

    /** Whether the signatures of the event have reached the threshold, now or before */
    public boolean isWitnessed(EventCoordinates event) {
        return getCollectionState(event).isThresholdAchieved() || storedReceipt(event).isPresent();
    }

    /**
     * The events whose receipts have been in the store for the time given, so that their signatures can go. Tries again to
     * store those that the store did not take. Collections of Ed25519 signatures are not among them: they have no
     * aggregate receipt to store
     */
    public List<EventCoordinates> finished(Duration age) {
        var finished = collections.entrySet()
                                  .stream()
                                  .filter(e -> e.getKey().format() == SignatureFormat.BLS_12_381)
                                  .filter(e -> e.getValue().isThresholdAchieved())
                                  .toList();
        finished.forEach(e -> store(e.getKey().event()));
        var latest = Instant.now().minus(age);
        return finished.stream().filter(e -> {
            var stored = e.getValue().storedAt;
            return stored != null && !stored.isAfter(latest);
        }).map(e -> e.getKey().event()).toList();
    }

    /**
     * Tell the listeners of the event's receipt. Called without the lock
     */
    private void announce(EventCoordinates event) {
        if (receiptListeners.isEmpty()) {
            return;
        }
        getAggregateReceipt(event).ifPresent(receipt -> receiptListeners.forEach(listener -> {
            try {
                listener.accept(receipt);
            } catch (RuntimeException e) {
                log.warn("Receipt listener failed for event: {}", event, e);
            }
        }));
    }

    private void recordLatency(long startNanos) {
        if (metrics != null) {
            var endNanos = System.nanoTime();
            var latencyMicros = (endNanos - startNanos) / 1000;
            metrics.recordReceiptLatency(latencyMicros);
        }
    }

    /**
     * Update active accumulator count metric.
     */
    private void updateActiveAccumulators() {
        if (metrics != null && blsAggregator != null) {
            var activeCount = blsAggregator.metrics().activeAccumulators();
            metrics.setActiveAccumulators(activeCount);
        }
    }

    /**
     * Get BLS aggregate signature for an event if threshold met.
     * <p>
     * Returns aggregate only when threshold signatures have been accumulated.
     * Returns empty if threshold not met, event unknown, or BLS not supported.
     *
     * @param event Event coordinates
     * @return Optional containing BLS aggregate if available
     * @throws NullPointerException if event is null
     */
    public Optional<BLSAggregate> getBLSAggregate(EventCoordinates event) {
        Objects.requireNonNull(event, "event required");

        // Return empty if BLS not supported in current phase
        if (blsAggregator == null) {
            return Optional.empty();
        }

        return blsAggregator.getAggregate(event);
    }

    /**
     * Get count of in-flight BLS signature accumulations.
     * <p>
     * Returns number of events with active BLS signature accumulation.
     * Distinct from getInFlightCount() which tracks all collections (Ed25519 + BLS).
     *
     * @return Count of active BLS accumulations, 0 if BLS not supported
     */
    public int getBLSInFlightCount() {
        // Return 0 if BLS not supported in current phase
        if (blsAggregator == null) {
            return 0;
        }

        return blsAggregator.metrics().activeAccumulators();
    }

    /**
     * Get aggregate witness receipt for an event if threshold met.
     * <p>
     * Combines BLS aggregate signature with metadata for network transmission.
     * It is made of the signatures in memory, or read from the store if they are gone.
     * Returns empty if threshold not met, event unknown, or BLS not supported.
     *
     * @param event Event coordinates
     * @return Optional containing aggregate receipt if available
     * @throws NullPointerException if event is null
     */
    public Optional<AggregateWitnessReceipt> getAggregateReceipt(EventCoordinates event) {
        Objects.requireNonNull(event, "event required");

        // Return empty if BLS not supported in current phase
        if (blsAggregator == null) {
            return Optional.empty();
        }

        return collectedReceipt(event).or(() -> storedReceipt(event));
    }

    private Optional<AggregateWitnessReceipt> collectedReceipt(EventCoordinates event) {
        // Get BLS aggregate
        var aggregateOpt = blsAggregator.getAggregate(event);
        if (aggregateOpt.isEmpty()) {
            return Optional.empty();
        }

        // Get collection state for snapshot
        lock.readLock().lock();
        try {
            var key = new CollectionKey(event, SignatureFormat.BLS_12_381);
            var state = collections.get(key);
            if (state == null) {
                return Optional.empty();
            }

            // Get BLS snapshot for signer indices
            var snapshotOpt = state.getBLSSnapshot();
            if (snapshotOpt.isEmpty()) {
                return Optional.empty();
            }

            var snapshot = snapshotOpt.get();

            // Create AggregateWitnessReceipt
            return Optional.of(new AggregateWitnessReceipt(
                event,
                aggregateOpt.get(),
                snapshot.signerIndices(),
                SignatureFormat.BLS_12_381,
                state.finishedAt,
                (int) parameters.epoch()
            ));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get current collection state for event: the one that is furthest, if there are signatures of both formats.
     *
     * @param event Event coordinates
     * @return Collection state (signature count, threshold achievement)
     */
    public CollectionState getCollectionState(EventCoordinates event) {
        lock.readLock().lock();
        try {
            return Arrays.stream(SignatureFormat.values())
                         .map(format -> collections.get(new CollectionKey(event, format)))
                         .filter(Objects::nonNull)
                         .max(Comparator.comparing(CollectionState::isThresholdAchieved)
                                        .thenComparing(CollectionState::signatureCount))
                         .orElseGet(() -> new CollectionState(signatureFormat, parameters.threshold()));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Mark collection as complete (remove from in-flight tracking). One that has its signatures, and whose receipt the
     * store does not take, stays until the store does
     *
     * @param event Event coordinates
     */
    public void completeCollection(EventCoordinates event) {
        endCollection(event);
    }

    /**
     * Forget the signatures collected for the event, so that a new collection counts them again
     */
    public void dropCollection(EventCoordinates event) {
        lock.writeLock().lock();
        try {
            removeCollections(event);
            if (blsAggregator != null) {
                blsAggregator.removeAccumulation(event);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Forget the signatures collected for the event, unless they have reached the threshold
     *
     * @return false if they have
     */
    public boolean dropUnwitnessed(EventCoordinates event) {
        lock.writeLock().lock();
        try {
            if (getCollectionState(event).isThresholdAchieved()) {
                return false;
            }
            dropCollection(event);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Forget the collections that have not reached their threshold in the time given. For the others see
     * {@link #finished(Duration)}
     *
     * @return the number of collections forgotten
     */
    public int dropUnfinished(Duration age) {
        var oldest = Instant.now().minus(age);
        lock.writeLock().lock();
        try {
            var unfinished = collections.entrySet()
                                        .stream()
                                        .filter(e -> !e.getValue().isThresholdAchieved())
                                        .filter(e -> !e.getValue().createdAt.isAfter(oldest))
                                        .map(Map.Entry::getKey)
                                        .toList();
            for (var key : unfinished) {
                collections.remove(key);
                if (key.format() == SignatureFormat.BLS_12_381 && blsAggregator != null) {
                    blsAggregator.removeAccumulation(key.event());
                    forgetValidation(key.event());
                }
            }
            return unfinished.size();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * The same as {@link #completeCollection(EventCoordinates)}, and tells the other members of the receipt.
     * <p>
     * Phase 1A: If gossip broadcaster is configured, broadcasts aggregate receipt
     * to Fireflies overlay for anti-entropy and distributed queries.
     *
     * @param event Event coordinates
     */
    public void completeBLSCollection(EventCoordinates event) {
        Objects.requireNonNull(event, "event required");

        endCollection(event);

        // Phase 1A: Broadcast the receipt, from memory or the store (if broadcaster configured)
        if (gossipBroadcaster != null) {
            try {
                var aggregateOpt = getAggregateReceipt(event);
                if (aggregateOpt.isPresent()) {
                    gossipBroadcaster.broadcast(event, aggregateOpt.get());
                    log.debug("Broadcast aggregate receipt for event: {}", event);
                }
            } catch (Exception e) {
                // Don't fail completion on broadcast error (best-effort)
                log.warn("Failed to broadcast receipt for event {}: {}", event, e.getMessage());
            }
        }

    }

    /**
     * Get count of in-flight collections.
     * Used to track receipt collection progress during view changes.
     *
     * @return Number of active collections
     */
    public int getInFlightCount() {
        lock.readLock().lock();
        try {
            return (int) collections.keySet().stream().map(CollectionKey::event).distinct().count();
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * Get M-of-N threshold for receipt validity.
     *
     * @return Signature threshold
     */
    public int getThreshold() {
        return parameters.threshold();
    }

    /**
     * Get drain period for graceful view changes.
     * Allows in-flight collections to complete during member transitions.
     *
     * @return Drain period duration
     */
    public Duration getDrainPeriod() {
        return parameters.drainPeriod();
    }

    /**
     * Get aggregate receipt store (Phase 3.4.5).
     * <p>
     * Provides access to persistent storage for AggregateWitnessReceipt instances.
     * Used for testing and direct storage access if needed.
     *
     * @return Aggregate receipt store instance (never null)
     */
    public AggregateReceiptStore getAggregateReceiptStore() {
        return aggregateReceiptStore;
    }

    /**
     * Get recursive receipt store (Phase 3.4.5).
     * <p>
     * Provides access to persistent storage for RecursiveAggregateReceipt instances.
     * Used for testing and direct storage access if needed.
     *
     * @return Recursive receipt store instance (never null)
     */
    public RecursiveReceiptStore getRecursiveReceiptStore() {
        return recursiveReceiptStore;
    }

    /**
     * Drain buffered signatures after view change completes.
     * <p>
     * Replays buffered signatures from the previous epoch, excluding Byzantine members.
     * Clears both the signature buffer and committee index map for the drained epoch.
     * </p>
     * <p>
     * This method is called after a view change completes to replay signatures that
     * were buffered during the transition period. Byzantine members detected during
     * the view change are excluded from replay.
     * </p>
     *
     * @param newEpoch New epoch number after view change
     * @param byzantineMembers Set of members detected as Byzantine (excluded from replay)
     */
    public void drainBuffer(long newEpoch, Set<Identifier> byzantineMembers) {
        if (signatureBuffer == null) {
            // Buffer feature not enabled - no-op
            return;
        }

        var previousEpoch = newEpoch - 1;
        var bufferedSignatures = signatureBuffer.getForEpoch(previousEpoch);

        if (bufferedSignatures.isEmpty()) {
            log.debug("No buffered signatures to drain for epoch {}", previousEpoch);
            return;
        }

        log.info("Draining {} buffered signatures from epoch {} to epoch {}",
                 bufferedSignatures.size(), previousEpoch, newEpoch);

        var replayedCount = 0;
        var skippedCount = 0;
        var completed = new ArrayList<EventCoordinates>();

        lock.writeLock().lock();
        try {
            for (var buffered : bufferedSignatures) {
                var member = buffered.memberId();
                var event = buffered.event();

                // Check if member should be included (exclude Byzantine members)
                if (degradedCalculator != null &&
                    !degradedCalculator.shouldInclude(member, byzantineMembers)) {
                    log.debug("Skipping buffered signature from Byzantine member {} for event {}",
                              member, event);
                    skippedCount++;
                    continue;
                }

                // Retrieve committeeIndex from map
                var bufferKey = new BufferKey(event, member);
                if (isStored(event)) {
                    log.debug("Skipping buffered signature from member {}: event {} has its receipt", member, event);
                    committeeIndexMap.remove(bufferKey);
                    skippedCount++;
                    continue;
                }
                var committeeIndex = committeeIndexMap.get(bufferKey);

                if (committeeIndex == null) {
                    log.warn("Missing committeeIndex for buffered signature from {} for event {} - skipping",
                             member, event);
                    skippedCount++;
                    continue;
                }

                // Reconstruct BLSSignature from bytes
                var signatureBytes = buffered.signature();
                BLSSignature signature;
                try {
                    signature = BLSSignature.fromBytes(signatureBytes);
                } catch (Exception e) {
                    log.error("Failed to reconstruct BLSSignature from buffered bytes for member {} - skipping",
                              member, e);
                    skippedCount++;
                    continue;
                }

                var committee = presentCommittee(event);
                if (check(event, member, committeeIndex, signature) != ValidationStatus.ACCEPTED) {
                    log.warn("Skipping buffered signature from member {} for event {}: it does not count", member, event);
                    committeeIndexMap.remove(bufferKey);
                    skippedCount++;
                    continue;
                }

                // Replay the buffered signature by re-accumulating
                try {
                    var result = blsAggregator.accumulate(
                        event,
                        member,
                        committeeIndex,
                        signature,
                        parameters.threshold(),
                        newEpoch  // Use new epoch for replay
                    );

                    // Handle replay result
                    switch (result) {
                        case AccumulationResult.Accumulated acc -> {
                            replayedCount++;
                            var state = collection(event, committee);
                            state.recordSignature(member);
                        }
                        case AccumulationResult.ThresholdMet tm -> {
                            replayedCount++;
                            var state = collection(event, committee);
                            state.recordSignature(member);
                            state.markThresholdMet(tm.snapshot());
                            completed.add(event);
                        }
                        case AccumulationResult.AlreadyPresent ap -> {
                            // Duplicate during replay - acceptable, just skip
                            log.debug("Duplicate signature from {} during drain - already present", member);
                        }
                        default -> {
                            // Other results (InvalidSignature, EpochMismatch, etc.) - log and skip
                            log.warn("Unexpected result during buffered signature replay from {}: {}",
                                     member, result.getClass().getSimpleName());
                            skippedCount++;
                        }
                    }
                } catch (Exception e) {
                    log.error("Failed to replay buffered signature from {} for event {}",
                              member, event, e);
                    skippedCount++;
                }

                // Clean up committeeIndex map entry
                committeeIndexMap.remove(bufferKey);
            }
        } finally {
            lock.writeLock().unlock();
        }

        // Clear buffered signatures for drained epoch
        signatureBuffer.clearEpoch(previousEpoch);
        completed.forEach(this::finish);

        log.info("Drain complete: {} replayed, {} skipped", replayedCount, skippedCount);
    }

    /** Signatures of different formats do not add up to one receipt, so each format has a collection of its own */
    private record CollectionKey(EventCoordinates event, SignatureFormat format) {
    }

    private void removeCollections(EventCoordinates event) {
        for (var format : SignatureFormat.values()) {
            collections.remove(new CollectionKey(event, format));
        }
        forgetValidation(event);
    }

    /** What the validator knows of the signers of an event is of no use without the signatures */
    private void forgetValidation(EventCoordinates event) {
        var validator = byzantineValidator;
        if (validator != null) {
            validator.clearEventState(event);
        }
    }

    /**
     * Collection state tracker for single event.
     * Supports both Ed25519 and BLS12-381 signature formats.
     */
    public static class CollectionState {
        private final SignatureFormat format;
        private final int threshold;
        private final Set<Identifier> signers = ConcurrentHashMap.newKeySet();
        private final Instant createdAt = Instant.now();
        private volatile SignatureAccumulator.Snapshot blsSnapshot;
        private volatile boolean thresholdAchieved = false;
        private volatile long finishedAt;
        private volatile Instant storedAt;
        private volatile List<Identifier> committee; // the signatures are of, null if they are not checked

        /**
         * Create collection state for given format.
         *
         * @param format Signature format (ED25519 or BLS_12_381)
         * @param threshold Required signature count
         */
        public CollectionState(SignatureFormat format, int threshold) {
            this.format = Objects.requireNonNull(format, "format required");
            this.threshold = threshold;
        }

        /**
         * Add Ed25519 signature from member (deduplicated by member).
         */
        public void addSignature(Identifier member, Digest signature) {
            boolean isNew = signers.add(member);
            if (isNew && signers.size() >= threshold) {
                thresholdAchieved = true;
            }
        }

        /**
         * Record a signer for BLS mode (signature already validated by aggregator).
         */
        public void recordSignature(Identifier member) {
            signers.add(member);
        }

        /**
         * Mark threshold met with BLS snapshot for aggregation.
         */
        public void markThresholdMet(SignatureAccumulator.Snapshot snapshot) {
            this.blsSnapshot = Objects.requireNonNull(snapshot, "snapshot required");
            this.finishedAt = System.currentTimeMillis();
            this.thresholdAchieved = true;
        }

        /**
         * Get number of signatures collected.
         */
        public int signatureCount() {
            return signers.size();
        }

        /**
         * Check if threshold achieved.
         */
        public boolean isThresholdAchieved() {
            return thresholdAchieved && signers.size() >= threshold;
        }

        /**
         * Get set of signers (member identifiers).
         */
        public Set<Identifier> getSigners() {
            return Set.copyOf(signers);
        }

        /**
         * Get signature format for this collection.
         */
        public SignatureFormat getFormat() {
            return format;
        }

        /**
         * Get BLS snapshot if available.
         * Present only when threshold met in BLS mode.
         */
        public Optional<SignatureAccumulator.Snapshot> getBLSSnapshot() {
            return Optional.ofNullable(blsSnapshot);
        }

        /**
         * Get number of signers (for test compatibility).
         */
        public int signerCount() {
            return signers.size();
        }
    }
}
