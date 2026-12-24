/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.membership.Member;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Helper class for batch BLS signature verification in CHOAM.
 * <p>
 * Provides efficient batch verification for block certifications by:
 * - Detecting BLS-capable verifiers
 * - Batching BLS signatures for verification
 * - Falling back to individual verification for non-BLS or on failure
 * <p>
 * Thread-safe: All methods are reentrant.
 *
 * @author hal.hildebrand
 */
public class BatchVerificationHelper {
    private static final Logger log = LoggerFactory.getLogger(BatchVerificationHelper.class);

    // Minimum batch size for batch verification (below this, individual is faster)
    private static final int MIN_BATCH_SIZE = 3;

    /**
     * A block can list a witness any number of times. A genuine certification listed later than this for its witness
     * does not count.
     */
    private static final int MAX_ATTEMPTS_PER_WITNESS = 3;

    private final BLSProvider provider;
    private final BatchVerificationMetrics metrics;
    private final BatchVerificationConfig config;
    private final AtomicLong batchVerifications = new AtomicLong();
    private final AtomicLong individualVerifications = new AtomicLong();
    private final AtomicLong batchFailures = new AtomicLong();

    /**
     * Create batch verification helper with default BLS provider, no metrics, and disabled config.
     */
    public BatchVerificationHelper() {
        this(BLSProvider.getDefault(), BatchVerificationMetrics.NOOP, BatchVerificationConfig.ENABLED);
    }

    /**
     * Create batch verification helper with specified BLS provider and no metrics.
     *
     * @param provider BLS cryptographic provider
     */
    public BatchVerificationHelper(BLSProvider provider) {
        this(provider, BatchVerificationMetrics.NOOP, BatchVerificationConfig.ENABLED);
    }

    /**
     * Create batch verification helper with specified BLS provider and metrics.
     *
     * @param provider BLS cryptographic provider
     * @param metrics  metrics collector for verification operations
     */
    public BatchVerificationHelper(BLSProvider provider, BatchVerificationMetrics metrics) {
        this(provider, metrics, BatchVerificationConfig.ENABLED);
    }

    /**
     * Create batch verification helper with full configuration.
     *
     * @param provider BLS cryptographic provider
     * @param metrics  metrics collector for verification operations
     * @param config   feature flag and circuit breaker configuration
     */
    public BatchVerificationHelper(BLSProvider provider, BatchVerificationMetrics metrics, BatchVerificationConfig config) {
        this.provider = Objects.requireNonNull(provider, "provider cannot be null");
        this.metrics = metrics != null ? metrics : BatchVerificationMetrics.NOOP;
        this.config = config != null ? config : BatchVerificationConfig.ENABLED;
    }

    /**
     * Check if a verifier supports BLS batch verification.
     * <p>
     * A verifier supports BLS if:
     * - It has a single public key (getKey() returns non-null)
     * - The key algorithm is BLS-12-381
     *
     * @param verifier The verifier to check
     * @return true if BLS batch verification is supported
     */
    public static boolean isBLSCapable(Verifier verifier) {
        if (verifier == null) {
            return false;
        }
        var key = verifier.getKey();
        if (key == null) {
            return false;
        }
        var algorithm = SignatureAlgorithm.lookup(key);
        return algorithm == SignatureAlgorithm.BLS_12_381;
    }

    /**
     * Verify block certifications using batch verification where possible.
     * <p>
     * Strategy:
     * 1. Separate certifications into BLS-capable and non-BLS
     * 2. Batch verify BLS certifications if count >= MIN_BATCH_SIZE
     * 3. Individually verify non-BLS certifications
     * 4. On batch failure, fall back to individual verification
     * 5. If the certification of a witness is not valid, try the next one listed for it, up to {@value MAX_ATTEMPTS_PER_WITNESS}
     *
     * @param message    The message that was signed (block header bytes)
     * @param certifications List of certifications to verify
     * @param validators Map of member to verifier
     * @param memberId   Member ID for logging
     * @return Number of members with a valid certification
     */
    public int verifyCertifications(
        byte[] message,
        List<Certification> certifications,
        Map<Member, Verifier> validators,
        Digest memberId
    ) {
        if (certifications == null || certifications.isEmpty()) {
            return 0;
        }

        // A member counts once, however often it is listed. Which of its certifications is genuine shows only when they are
        // verified: anyone who passes the block on can have put another before it.
        var listed = new LinkedHashMap<Digest, SequencedSet<Certification>>();
        for (var cert : certifications) {
            Digest wid;
            try {
                wid = new Digest(cert.getId());
            } catch (RuntimeException e) {
                log.debug("Certification by no one: {} on: {}", e.getMessage(), memberId);
                continue;
            }
            var attempts = listed.computeIfAbsent(wid, _ -> new LinkedHashSet<>());
            if (attempts.size() < MAX_ATTEMPTS_PER_WITNESS) {
                attempts.add(cert);
            }
        }

        var witnesses = new HashMap<Digest, Member>();
        validators.keySet().forEach(m -> witnesses.put(m.getId(), m));
        var pending = new ArrayList<Attempts>();
        listed.forEach((wid, attempts) -> {
            var witness = witnesses.get(wid);
            if (witness == null) {
                log.debug("Witness not found: {} on: {}", wid, memberId);
                return;
            }
            var verifier = validators.get(witness);
            if (verifier == null || verifier == Verifier.NO_VERIFIER) {
                log.debug("No verifier for witness: {} on: {}", wid, memberId);
                return;
            }
            pending.add(new Attempts(witness, verifier, wid, attempts.iterator()));
        });

        var valid = new HashSet<Digest>();
        while (!pending.isEmpty()) {
            verify(message, pending.stream().map(Attempts::next).toList(), memberId, valid);
            pending.removeIf(a -> valid.contains(a.witnessId) || !a.certifications.hasNext());
        }
        return valid.size();
    }

    /**
     * Verify one certification of each of a number of witnesses.
     *
     * @param valid receives the witnesses whose certification is valid
     */
    private void verify(byte[] message, List<CertificationEntry> entries, Digest memberId, Set<Digest> valid) {
        // Separate BLS-capable from non-BLS
        var blsCerts = new ArrayList<CertificationEntry>();
        var nonBlsCerts = new ArrayList<CertificationEntry>();
        for (var entry : entries) {
            if (isBLSCapable(entry.verifier)) {
                blsCerts.add(entry);
            } else {
                nonBlsCerts.add(entry);
            }
        }

        // Batch verify BLS certifications if enabled and circuit breaker allows
        if (blsCerts.size() >= MIN_BATCH_SIZE && config.shouldUseBatchVerification()) {
            batchVerifyBLS(message, blsCerts, memberId, valid);
        } else {
            // Batch disabled, circuit open, or too few for batch - verify individually
            if (blsCerts.size() >= MIN_BATCH_SIZE && !config.shouldUseBatchVerification()) {
                log.trace("Batch verification skipped (disabled or circuit open) on: {}", memberId);
            }
            nonBlsCerts.addAll(blsCerts);
        }

        // Individually verify non-BLS (and BLS that didn't batch)
        verifyIndividually(message, nonBlsCerts, memberId, valid);
    }

    /**
     * Batch verify BLS certifications.
     */
    private void batchVerifyBLS(byte[] message, List<CertificationEntry> entries, Digest memberId,
                                Set<Digest> valid) {
        var publicKeys = new ArrayList<byte[]>();
        var messages = new ArrayList<byte[]>();
        var signatures = new ArrayList<byte[]>();

        var batchableEntries = new ArrayList<CertificationEntry>();
        var fallbackEntries = new ArrayList<CertificationEntry>();

        for (var entry : entries) {
            var key = entry.verifier.getKey();
            if (key == null) {
                log.debug("No public key for witness: {} on: {}", entry.witnessId, memberId);
                fallbackEntries.add(entry);
                continue;
            }

            // not parsed here, since that throws on a malformed signature
            var sig = entry.certification.getSignature();
            if (sig.getSignaturesCount() == 0) {
                log.debug("Invalid signature format from witness: {} on: {}", entry.witnessId, memberId);
                fallbackEntries.add(entry);
                continue;
            }

            publicKeys.add(key.getEncoded());
            messages.add(message);
            signatures.add(sig.getSignatures(0).toByteArray());
            batchableEntries.add(entry);
        }

        verifyIndividually(message, fallbackEntries, memberId, valid);

        // If no batchable entries, we're done
        if (batchableEntries.isEmpty()) {
            return;
        }

        long startNanos = System.nanoTime();
        try {
            boolean allValid = provider.batchVerify(publicKeys, messages, signatures);
            long latencyNanos = System.nanoTime() - startNanos;
            batchVerifications.incrementAndGet();
            metrics.recordBatchVerification(batchableEntries.size(), latencyNanos, allValid);

            // Record for circuit breaker
            config.recordOperation(allValid);

            if (allValid) {
                log.trace("Batch verified {} BLS certifications on: {}", batchableEntries.size(), memberId);
                batchableEntries.forEach(entry -> valid.add(entry.witnessId));
            } else {
                // Batch failed - identify individual failures
                log.debug("Batch verification failed, falling back to individual on: {}", memberId);
                batchFailures.incrementAndGet();
                metrics.recordBatchFallback(batchableEntries.size(), "batch_failed");
                verifyIndividually(message, batchableEntries, memberId, valid);
            }
        } catch (Exception e) {
            long latencyNanos = System.nanoTime() - startNanos;
            log.warn("Batch verification error, falling back to individual on: {}", memberId, e);
            batchFailures.incrementAndGet();
            metrics.recordBatchVerification(batchableEntries.size(), latencyNanos, false);
            metrics.recordBatchFallback(batchableEntries.size(), "exception");

            // Record failure for circuit breaker
            config.recordOperation(false);

            verifyIndividually(message, batchableEntries, memberId, valid);
        }
    }

    /**
     * Verify certifications individually (fallback path).
     */
    private void verifyIndividually(byte[] message, List<CertificationEntry> entries, Digest memberId,
                                    Set<Digest> valid) {
        for (var entry : entries) {
            if (verifyIndividual(message, entry, memberId)) {
                valid.add(entry.witnessId);
            }
        }
    }

    /**
     * Verify a single certification.
     */
    private boolean verifyIndividual(byte[] message, CertificationEntry entry, Digest memberId) {
        individualVerifications.incrementAndGet();

        long startNanos = System.nanoTime();
        boolean verified;
        try {
            verified = entry.verifier.verify(new JohnHancock(entry.certification.getSignature()), message);
        } catch (RuntimeException e) {
            log.debug("Malformed signature of witness: {} on: {}", entry.witnessId, memberId, e);
            verified = false;
        }
        long latencyNanos = System.nanoTime() - startNanos;

        metrics.recordIndividualVerification(latencyNanos, verified);

        if (!verified) {
            log.debug("Verification failed for witness: {} on: {}", entry.witnessId, memberId);
        }
        return verified;
    }

    // Metrics accessors

    public long getBatchVerifications() {
        return batchVerifications.get();
    }

    public long getIndividualVerifications() {
        return individualVerifications.get();
    }

    public long getBatchFailures() {
        return batchFailures.get();
    }

    public void resetMetrics() {
        batchVerifications.set(0);
        individualVerifications.set(0);
        batchFailures.set(0);
    }

    /**
     * Get the metrics collector for this helper.
     *
     * @return the metrics collector, never null
     */
    public BatchVerificationMetrics getMetrics() {
        return metrics;
    }

    /**
     * Check if batch verification is healthy based on metrics.
     *
     * @return true if healthy (failure rate < 1%, avg latency < 10ms)
     */
    public boolean isHealthy() {
        return metrics.isHealthy() && !config.isCircuitOpen();
    }

    /**
     * Get the configuration for this helper.
     *
     * @return the configuration, never null
     */
    public BatchVerificationConfig getConfig() {
        return config;
    }

    /**
     * Check if batch verification is currently enabled.
     * <p>
     * Returns false if:
     * - Feature flag is disabled
     * - Circuit breaker is open
     *
     * @return true if batch verification would be attempted
     */
    public boolean isBatchEnabled() {
        return config.isEnabled() && !config.isCircuitOpen();
    }

    /**
     * Check if the circuit breaker is open (batch verification disabled due to failures).
     *
     * @return true if circuit breaker has tripped
     */
    public boolean isCircuitOpen() {
        return config.isCircuitOpen();
    }

    /**
     * Reset the circuit breaker to allow batch verification again.
     * <p>
     * Use with caution - typically for recovery after investigating failures.
     */
    public void resetCircuitBreaker() {
        config.resetCircuitBreaker();
    }

    /**
     * Internal record for certification processing.
     */
    private record CertificationEntry(
        Certification certification,
        Member witness,
        Verifier verifier,
        Digest witnessId
    ) {}

    /** The certifications of a witness that are still to be verified, until one of them is valid */
    private record Attempts(Member witness, Verifier verifier, Digest witnessId, Iterator<Certification> certifications) {
        private CertificationEntry next() {
            return new CertificationEntry(certifications.next(), witness, verifier, witnessId);
        }
    }
}
