/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.byzantine.ByzantineStateProvider;
import com.hellblazer.delos.membership.byzantine.IntelligenceConfig;
import com.hellblazer.delos.membership.byzantine.LayerAnomalyState;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ByzantineStateProvider implementation for the Thoth DHT layer.
 * <p>
 * Exposes KERI key event validation failures as Byzantine anomaly signals.
 * Each failure counts until it expires. Tracks these categories:
 * <ul>
 *   <li>Validation failures: Invalid signatures, out-of-sequence events, equivocation</li>
 *   <li>Signature failures: Response signature verification failures</li>
 *   <li>Quorum failures: Members failing to participate in DHT quorums</li>
 *   <li>Operation timeouts: Members consistently timing out on operations</li>
 *   <li>Connection failures: Connection failures before remote member identification (environmental anomalies)</li>
 *   <li>Unknown keys: Responses signed with keys that are not known here, as the signature says</li>
 * </ul>
 * The last four also happen to correct members. However many there are, they add up to a score of 0.5 at most.
 * </p>
 * <p>
 * <b>Thread Safety</b>:
 * This implementation is thread-safe for concurrent polling by the coordinator
 * and concurrent failure recording from DHT operations.
 * </p>
 * <p>
 * <b>Integration Points</b>:
 * Call {@link #recordValidationFailure(Identifier, String)} when validation fails.
 * Call {@link #recordSignatureFailure(Identifier, String)} when signature verification fails.
 * Call {@link #recordQuorumFailure(Identifier)} when a member fails quorum participation.
 * Call {@link #recordTimeout(Identifier)} when operations timeout for a member.
 * Call {@link #recordConnectionFailure(Identifier, String)} when connection fails before member identification.
 * </p>
 *
 * @author hal.hildebrand
 * @see ByzantineStateProvider
 * @see KerlDHT
 */
public class ThothByzantineStateProvider implements ByzantineStateProvider {

    private static final Logger log = LoggerFactory.getLogger(ThothByzantineStateProvider.class);

    private static final int MAX_FAILURE_SCORE  = 10; // Score at which anomaly = 1.0
    /** What can also happen to a correct member adds up to a warning, never to more: it proves nothing */
    private static final int MAX_UNPROVEN_SCORE = 5;
    private static final int MAX_KEPT           = 100; // of each kind, for a member
    private static final int MAX_RECENT_SIGNALS = 5;

    // Failure tracking
    private final Map<Identifier, MemberFailures> memberFailures = new ConcurrentHashMap<>();
    private final Duration                        failureExpiry;
    private final Clock                           clock;

    private enum Kind {
        VALIDATION(3, true), SIGNATURE(3, true), UNKNOWN_KEYS(2, false), QUORUM(2, false), TIMEOUT(1, false), CONNECTION(1, false);

        private final int     weight;
        private final boolean proven;

        Kind(int weight, boolean proven) {
            this.weight = weight;
            this.proven = proven;
        }
    }

    private record Failure(long number, Instant at, String signal) {
    }

    /** The failures of a member, each of which counts until it expires */
    private static class MemberFailures {
        private final Map<Kind, Deque<Failure>> failures = new EnumMap<>(Kind.class);
        private       long                      number;

        synchronized void add(Kind kind, Instant at, String signal) {
            var of = failures.computeIfAbsent(kind, _ -> new ArrayDeque<>());
            of.addLast(new Failure(number++, at, signal));
            if (of.size() > MAX_KEPT) {
                of.removeFirst();
            }
        }

        /** @return whether any are left */
        synchronized boolean expire(Instant before) {
            failures.values().forEach(of -> of.removeIf(f -> f.at.isBefore(before)));
            return failures.values().stream().anyMatch(of -> !of.isEmpty());
        }

        synchronized LayerAnomalyState state(Identifier memberId, Instant now) {
            var signals = failures.values()
                                  .stream()
                                  .flatMap(Collection::stream)
                                  .sorted(Comparator.comparingLong(Failure::number).reversed())
                                  .limit(MAX_RECENT_SIGNALS)
                                  .map(Failure::signal)
                                  .toList()
                                  .reversed();
            var score = score(true) + Math.min(MAX_UNPROVEN_SCORE, score(false));
            return new LayerAnomalyState(IntelligenceConfig.LAYER_THOTH,
                                         Math.min(1.0, (double) score / MAX_FAILURE_SCORE), now, List.copyOf(signals),
                                         "Member %s failures: validation=%d, signature=%d, unknown keys=%d, quorum=%d, timeout=%d, connection=%d".formatted(
                                         memberId, count(Kind.VALIDATION), count(Kind.SIGNATURE), count(Kind.UNKNOWN_KEYS), count(Kind.QUORUM),
                                         count(Kind.TIMEOUT), count(Kind.CONNECTION)));
        }

        private int count(Kind kind) {
            var of = failures.get(kind);
            return of == null ? 0 : of.size();
        }

        private int score(boolean proven) {
            return Arrays.stream(Kind.values()).filter(k -> k.proven == proven).mapToInt(k -> k.weight * count(k)).sum();
        }
    }

    /**
     * Create a provider with default failure expiry.
     */
    public ThothByzantineStateProvider() {
        this(Duration.ofMinutes(15));
    }

    /**
     * Create a provider with custom failure expiry.
     *
     * @param failureExpiry Duration after which a failure no longer counts
     */
    public ThothByzantineStateProvider(Duration failureExpiry) {
        this(failureExpiry, Clock.systemUTC());
    }

    ThothByzantineStateProvider(Duration failureExpiry, Clock clock) {
        this.failureExpiry = Objects.requireNonNull(failureExpiry, "failureExpiry cannot be null");
        this.clock = clock;
        log.debug("Created ThothByzantineStateProvider with expiry: {}", failureExpiry);
    }

    @Override
    public String getLayerName() {
        return IntelligenceConfig.LAYER_THOTH;
    }

    @Override
    public Map<Identifier, LayerAnomalyState> getMemberAnomalyStates() {
        var result = new HashMap<Identifier, LayerAnomalyState>();
        for (var memberId : memberFailures.keySet()) {
            getMemberState(memberId).ifPresent(state -> result.put(memberId, state));
        }
        log.trace("getMemberAnomalyStates returning {} entries", result.size());
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Optional<LayerAnomalyState> getMemberState(Identifier memberId) {
        var now = clock.instant();
        return Optional.ofNullable(unexpired(memberId, now)).map(failures -> failures.state(memberId, now));
    }

    @Override
    public int getTrackedMemberCount() {
        var now = clock.instant();
        return (int) memberFailures.keySet().stream().filter(memberId -> unexpired(memberId, now) != null).count();
    }

    @Override
    public void reset() {
        memberFailures.clear();
        log.debug("Reset ThothByzantineStateProvider state");
    }

    // ========== Recording Methods ==========

    /**
     * Record a validation failure for a member.
     * <p>
     * Called when KERI key event validation fails (invalid signature,
     * out-of-sequence event, equivocation detected).
     * </p>
     *
     * @param memberId Identifier of the member with the failure
     * @param reason   Description of the validation failure
     */
    public void recordValidationFailure(Identifier memberId, String reason) {
        record(memberId, Kind.VALIDATION, "VALIDATION_FAILURE:" + reason);
        log.debug("Recorded validation failure for {}: {}", memberId, reason);
    }

    /**
     * Record a quorum failure for a member.
     * <p>
     * Called when a member fails to participate in DHT quorum operations.
     * </p>
     *
     * @param memberId Identifier of the member that failed quorum
     */
    public void recordQuorumFailure(Identifier memberId) {
        record(memberId, Kind.QUORUM, "QUORUM_FAILURE");
        log.debug("Recorded quorum failure for {}", memberId);
    }

    /**
     * Record an operation timeout for a member.
     * <p>
     * Called when operations to this member consistently timeout.
     * </p>
     *
     * @param memberId Identifier of the member that timed out
     */
    public void recordTimeout(Identifier memberId) {
        record(memberId, Kind.TIMEOUT, "TIMEOUT");
        log.debug("Recorded timeout for {}", memberId);
    }

    /**
     * Convenience method to record validation failure using Digest.
     */
    public void recordValidationFailure(Digest memberId, String reason) {
        recordValidationFailure(new SelfAddressingIdentifier(memberId), reason);
    }

    /**
     * Convenience method to record quorum failure using Digest.
     */
    public void recordQuorumFailure(Digest memberId) {
        recordQuorumFailure(new SelfAddressingIdentifier(memberId));
    }

    /**
     * Convenience method to record timeout using Digest.
     */
    public void recordTimeout(Digest memberId) {
        recordTimeout(new SelfAddressingIdentifier(memberId));
    }

    /**
     * Record a signature verification failure for a member.
     * <p>
     * Called when response signature verification fails during DHT read operations.
     * </p>
     *
     * @param memberId Identifier of the member with the signature failure
     * @param reason   Description of the signature failure
     */
    public void recordSignatureFailure(Identifier memberId, String reason) {
        record(memberId, Kind.SIGNATURE, "SIGNATURE_FAILURE:" + reason);
        log.debug("Recorded signature failure for {}: {}", memberId, reason);
    }

    /**
     * Convenience method to record signature failure using Digest.
     */
    public void recordSignatureFailure(Digest memberId, String reason) {
        recordSignatureFailure(new SelfAddressingIdentifier(memberId), reason);
    }

    /**
     * Record a response whose signature does not verify, but says that it was made with keys that are not known here. The
     * member may have new ones, or it may only say so.
     */
    public void recordUnknownKeys(Digest memberId) {
        record(new SelfAddressingIdentifier(memberId), Kind.UNKNOWN_KEYS, "UNKNOWN_KEYS");
        log.debug("Recorded a signature with unknown keys for {}", memberId);
    }

    /**
     * Record a connection failure for a member.
     * <p>
     * Called when connection to a member fails before the remote member can be identified.
     * These failures are attributed to the local member's operational context as environmental anomalies.
     * </p>
     *
     * @param memberId Identifier of the local member experiencing the connection failure
     * @param context  Description of the operation context (e.g., "Connection failure during getKERL for identifier XYZ")
     */
    public void recordConnectionFailure(Identifier memberId, String context) {
        record(memberId, Kind.CONNECTION, "CONNECTION_FAILURE:" + context);
        log.debug("Recorded connection failure for {}: {}", memberId, context);
    }

    /**
     * Convenience method to record connection failure using Digest.
     */
    public void recordConnectionFailure(Digest memberId, String context) {
        recordConnectionFailure(new SelfAddressingIdentifier(memberId), context);
    }

    // ========== Private Methods ==========

    private void record(Identifier memberId, Kind kind, String signal) {
        memberFailures.compute(memberId, (_, held) -> {
            var failures = held == null ? new MemberFailures() : held;
            failures.add(kind, clock.instant(), signal);
            return failures;
        });
    }

    /** @return those that still count, or null if there are none, and then the member is forgotten */
    private MemberFailures unexpired(Identifier memberId, Instant now) {
        return memberFailures.computeIfPresent(memberId, (_, failures) -> failures.expire(now.minus(failureExpiry))
                                                                          ? failures : null);
    }
}
