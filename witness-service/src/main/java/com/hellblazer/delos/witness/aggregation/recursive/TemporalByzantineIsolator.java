/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness.aggregation.recursive;

import com.hellblazer.delos.stereotomy.identifier.Identifier;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Detects Byzantine behavior across temporal epoch boundaries in RecursiveAggregateReceipts.
 * <p>
 * Analyzes member behavior patterns across multiple consensus epochs to identify:
 * - <strong>Abstinence</strong>: Member fails to participate when expected
 * - <strong>Timing attacks</strong>: Suspicious signature timing patterns (Phase 3.3)
 * - <strong>Fork attacks</strong>: Member signs different chains (Phase 3.3)
 * - <strong>Late joiners</strong>: Member appears without proper rotation (Phase 3.3)
 * <p>
 * <strong>Algorithm Complexity</strong>:
 * - isolateByzantine: O(M * n) where M=epochs, n=committee_size
 * - findFirstByzantineEpoch: O(M) linear scan
 * - getConsistentSigners: O(M * n) intersection
 * <p>
 * <strong>Current Limitations (Phase 3.2)</strong>:
 * <ul>
 *   <li>Equivocation is not found here: a chain holds one aggregate for each epoch, each epoch signs a message of
 *       its own, and an aggregate does not show what a single member signed</li>
 *   <li>An epoch without changes has no bitmap, so it says nothing about who signed</li>
 *   <li>Timing attack, fork attack, and late joiner detection reserved for Phase 3.3</li>
 * </ul>
 * <p>
 * <strong>Design Principles</strong>:
 * - Stateless: All methods are pure functions
 * - Thread-safe: Immutable results, concurrent-safe operations
 * - Incremental: Can analyze receipts of any epoch length
 * - Grace-aware: Handles key rotation periods gracefully
 * <p>
 * <strong>Usage Pattern</strong>:
 * <pre>{@code
 * var isolator = new TemporalByzantineIsolator();
 * var result = isolator.isolateByzantine(receipt, memberResolver);
 *
 * if (result.hasByzantineBehavior()) {
 *     result.indicators().forEach(indicator -> {
 *         System.out.println("Member " + indicator.member() +
 *                          " exhibited " + indicator.type() +
 *                          " in epoch " + indicator.epochNumber());
 *     });
 *
 *     // Find first epoch with issues
 *     result.firstByzantineEpoch().ifPresent(epoch ->
 *         System.out.println("Byzantine behavior started at epoch " + epoch)
 *     );
 * }
 * }</pre>
 * <p>
 * <strong>Relationship to Other Detectors</strong>:
 * - {@link com.hellblazer.delos.witness.detection.EquivocationDetector}: Real-time streaming detection
 * - {@link TemporalByzantineIsolator}: Historical cross-epoch analysis
 * <p>
 * Thread-safety: All methods are thread-safe and can be called concurrently.
 * Virtual thread compatible: No blocking I/O, no pinning operations.
 *
 * @author hal.hildebrand
 * @since Phase 3.2 (Delos-4002)
 */
public class TemporalByzantineIsolator {

    /**
     * Isolate Byzantine members by analyzing behavior across all epochs in receipt.
     * <p>
     * Detects:
     * - Abstinence: Member present in some epochs, missing in others
     * - Timing attacks: Suspicious participation patterns (Phase 3.3)
     * - Fork attacks: Member signs competing chains (Phase 3.3)
     * <p>
     * Complexity: O(M * n) where M=epoch_count, n=committee_size
     *
     * @param receipt RecursiveAggregateReceipt to analyze
     * @param memberResolver Resolver to map bitmap positions to member identifiers
     * @return ByzantineIsolationResult containing all detected anomalies
     * @throws NullPointerException if receipt or memberResolver is null
     */
    public ByzantineIsolationResult isolateByzantine(
        RecursiveAggregateReceipt receipt,
        CommitteeMemberResolver memberResolver
    ) {
        Objects.requireNonNull(receipt, "receipt cannot be null");
        Objects.requireNonNull(memberResolver, "memberResolver cannot be null");

        var indicators = new ArrayList<ByzantineMemberIndicator>();
        var signersByEpoch = signersByEpoch(receipt, memberResolver);

        // Detect abstinence: member present in some epochs, missing in others
        detectAbstinence(signersByEpoch, indicators);

        // Build member behavior profiles
        var memberBehaviors = buildMemberBehaviors(indicators, receipt.epochCount());

        // Find first Byzantine epoch
        var firstByzantineEpoch = findFirstByzantineEpochNumber(indicators);

        return new ByzantineIsolationResult(indicators, memberBehaviors, firstByzantineEpoch);
    }

    /**
     * Find the first epoch where a specific member exhibited Byzantine behavior.
     * <p>
     * Scans epochs sequentially to identify when member first deviated from
     * expected behavior. Useful for forensic analysis and root cause investigation.
     * <p>
     * Complexity: O(M) where M=epoch_count
     *
     * @param receipt RecursiveAggregateReceipt to analyze
     * @param member Member identifier to investigate
     * @param memberResolver Resolver to map bitmap positions to identifiers
     * @return Optional containing first Byzantine epoch number, empty if none found
     * @throws NullPointerException if any parameter is null
     */
    public Optional<Long> findFirstByzantineEpoch(
        RecursiveAggregateReceipt receipt,
        Identifier member,
        CommitteeMemberResolver memberResolver
    ) {
        Objects.requireNonNull(receipt, "receipt cannot be null");
        Objects.requireNonNull(member, "member cannot be null");
        Objects.requireNonNull(memberResolver, "memberResolver cannot be null");

        var result = isolateByzantine(receipt, memberResolver);

        return result.indicators().stream()
            .filter(ind -> ind.member().equals(member))
            .map(ByzantineMemberIndicator::epochNumber)
            .min(Long::compareTo);
    }

    /**
     * Get set of members who signed ALL epochs in the receipt that have a bitmap.
     * <p>
     * Returns intersection of signer sets across all epochs. Members who signed
     * every single epoch are considered "consistent" signers. Useful for:
     * - Identifying reliable committee members
     * - Detecting members with intermittent participation
     * - Establishing baseline for expected committee composition
     * <p>
     * Complexity: O(M * n) where M=epoch_count, n=committee_size
     *
     * @param receipt RecursiveAggregateReceipt to analyze
     * @param memberResolver Resolver to map bitmap positions to identifiers
     * @return Set of members who signed all epochs
     * @throws NullPointerException if receipt or memberResolver is null
     */
    public Set<Identifier> getConsistentSigners(
        RecursiveAggregateReceipt receipt,
        CommitteeMemberResolver memberResolver
    ) {
        Objects.requireNonNull(receipt, "receipt cannot be null");
        Objects.requireNonNull(memberResolver, "memberResolver cannot be null");

        var signers = signersByEpoch(receipt, memberResolver).values().iterator();
        if (!signers.hasNext()) {
            return Set.of();
        }
        var consistentSigners = new HashSet<>(signers.next());
        signers.forEachRemaining(consistentSigners::retainAll);
        return consistentSigners;
    }

    // ========== Helper Methods ==========

    /**
     * The signers of each epoch that says who they were, in the order of the epochs. A link without changes does not, so
     * it is left out: nobody is missing from it.
     */
    private SortedMap<Long, Set<Identifier>> signersByEpoch(RecursiveAggregateReceipt receipt,
                                                            CommitteeMemberResolver memberResolver) {
        var signers = new TreeMap<Long, Set<Identifier>>();
        for (var link : receipt.epochChain()) {
            if (link instanceof EpochLink.Changed changed) {
                signers.put(changed.epochNumber(),
                            extractSignersFromBitmap(changed.epochNumber(), changed.committeeContributionBitmap(),
                                                     memberResolver));
            }
        }
        return signers;
    }

    /**
     * Detect abstinence: member missing from an epoch, and present in ones before and after it.
     */
    private void detectAbstinence(SortedMap<Long, Set<Identifier>> signersByEpoch,
                                  List<ByzantineMemberIndicator> indicators) {
        var signedEpochs = new HashMap<Identifier, TreeSet<Long>>();
        signersByEpoch.forEach((epoch, signers) -> signers.forEach(
        member -> signedEpochs.computeIfAbsent(member, _ -> new TreeSet<>()).add(epoch)));

        signedEpochs.forEach((member, signed) -> {
            for (var epoch : signersByEpoch.subMap(signed.first(), signed.last()).keySet()) {
                if (!signed.contains(epoch)) {
                    indicators.add(new ByzantineMemberIndicator(member, ByzantineIndicatorType.ABSTINENCE, epoch,
                                                                "Member missing from epoch %d (present in epochs before and after)".formatted(
                                                                epoch)));
                }
            }
        });
    }

    /**
     * Build aggregate behavior profiles per member.
     */
    private Map<Identifier, ByzantineBehavior> buildMemberBehaviors(
        List<ByzantineMemberIndicator> indicators,
        int totalEpochs
    ) {
        var behaviorMap = new HashMap<Identifier, ByzantineBehavior>();

        // Group indicators by member
        var indicatorsByMember = indicators.stream()
            .collect(Collectors.groupingBy(ByzantineMemberIndicator::member));

        for (var entry : indicatorsByMember.entrySet()) {
            var member = entry.getKey();
            var memberIndicators = entry.getValue();

            var anomalousEpochs = memberIndicators.stream()
                .map(ByzantineMemberIndicator::epochNumber)
                .distinct()
                .sorted()
                .toList();

            var byzantineEpochCount = anomalousEpochs.size();
            var anomalyRate = totalEpochs > 0 ? (double) byzantineEpochCount / totalEpochs : 0.0;

            behaviorMap.put(member, new ByzantineBehavior(
                member,
                byzantineEpochCount,
                anomalyRate,
                anomalousEpochs
            ));
        }

        return behaviorMap;
    }

    /**
     * Find the earliest Byzantine epoch from indicators.
     */
    private Optional<Long> findFirstByzantineEpochNumber(List<ByzantineMemberIndicator> indicators) {
        return indicators.stream()
            .map(ByzantineMemberIndicator::epochNumber)
            .min(Long::compareTo);
    }

    /**
     * Extract member identifiers from signer bitmap.
     */
    private Set<Identifier> extractSignersFromBitmap(
        long epochNumber,
        byte[] bitmap,
        CommitteeMemberResolver memberResolver
    ) {
        var signers = new HashSet<Identifier>();

        for (int byteIndex = 0; byteIndex < bitmap.length; byteIndex++) {
            byte b = bitmap[byteIndex];
            for (int bitIndex = 0; bitIndex < 8; bitIndex++) {
                if ((b & (1 << bitIndex)) != 0) {
                    var bitmapPosition = byteIndex * 8 + bitIndex;
                    var memberOpt = memberResolver.resolveMember(epochNumber, bitmapPosition);
                    memberOpt.ifPresent(signers::add);
                }
            }
        }

        return signers;
    }
}
