/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness.aggregation;

import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.cryptography.bls.BLSSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Verifies aggregates of several committees that have signed the same message, and finds what is wrong with one.
 * <p>
 * An aggregate is valid if every committee in it is known and is there once, every intermediate node is the sum of its
 * children, and the root is the signature of all members of these committees. That takes one pairing check, whatever the
 * number of committees. It says that all of them have signed. It does not say so of the signature at each leaf, as two
 * wrong ones can add up: whoever takes a leaf by itself verifies it with {@link #verifySubtree(TreeNode)}.
 *
 * @author hal.hildebrand
 * @since 1.0 (Phase 1C-2-A)
 */
public final class HierarchicalAggregateValidator {

    private static final Logger log = LoggerFactory.getLogger(HierarchicalAggregateValidator.class);

    private final BLSProvider provider;
    private final Map<Long, List<byte[]>> publicKeysPerCommittee;
    private final byte[] message;
    private long verificationCount = 0;

    /**
     * Create validator for hierarchical aggregates.
     *
     * @param provider BLS provider for signature verification
     * @param publicKeysPerCommittee Map from committee epoch to list of public keys
     * @param message Message that was signed
     * @throws NullPointerException if any parameter is null
     */
    public HierarchicalAggregateValidator(
        BLSProvider provider,
        Map<Long, List<byte[]>> publicKeysPerCommittee,
        byte[] message
    ) {
        this.provider = Objects.requireNonNull(provider, "provider cannot be null");
        this.publicKeysPerCommittee = Objects.requireNonNull(publicKeysPerCommittee, "publicKeysPerCommittee cannot be null");
        this.message = Objects.requireNonNull(message, "message cannot be null");
    }

    /**
     * @return true if all members of as many committees as the aggregate claims have signed the message
     */
    public boolean verify(HierarchicalAggregate aggregate) {
        return aggregate != null && leaves(aggregate.root()).size() == aggregate.leafCommitteeCount() && verifySubtree(
        aggregate.root());
    }

    /**
     * Find what is wrong with an aggregate: a committee whose signature is not valid, else a node that is not the sum of
     * its children, or one that has a committee twice.
     *
     * @return the first such node, or empty if the aggregate is valid
     */
    public Optional<TreeNode> findByzantineNode(HierarchicalAggregate aggregate) {
        if (aggregate == null || verify(aggregate)) {
            return Optional.empty();
        }
        return Optional.of(findInvalid(aggregate.root()).orElse(aggregate.root()));
    }

    /**
     * @return true if all members of the committees below this node, or of the committee that it is, have signed
     */
    public boolean verifySubtree(TreeNode node) {
        if (node == null) {
            return false;
        }
        var committees = new HashSet<Long>();
        var publicKeys = new ArrayList<byte[]>();
        for (var leaf : leaves(node)) {
            var keys = publicKeysPerCommittee.get(leaf.committeeEpoch());
            if (keys == null || keys.isEmpty()) {
                log.warn("No public keys for committee epoch {}", leaf.committeeEpoch());
                return false;
            }
            if (!committees.add(leaf.committeeEpoch())) {
                log.debug("Committee {} is there twice", leaf.committeeEpoch());
                return false;
            }
            publicKeys.addAll(keys);
        }
        if (!isSum(node)) {
            return false;
        }
        verificationCount++;
        return provider.verifyAggregate(publicKeys, message, signatureOf(node).compressedBytes());
    }

    /**
     * Get number of signature verifications performed.
     * <p>
     * Useful for performance monitoring.
     *
     * @return Cumulative verification count
     */
    public long getVerificationCount() {
        return verificationCount;
    }

    /**
     * Reset verification counter.
     */
    public void resetVerificationCount() {
        verificationCount = 0;
    }

    private static BLSSignature signatureOf(TreeNode node) {
        return switch (node) {
            case TreeNode.LeafNode leaf -> leaf.aggregatedSignature();
            case TreeNode.IntermediateNode intermediate -> intermediate.aggregatedSignature();
        };
    }

    private static List<TreeNode.LeafNode> leaves(TreeNode node) {
        return switch (node) {
            case TreeNode.LeafNode leaf -> List.of(leaf);
            case TreeNode.IntermediateNode intermediate -> intermediate.children()
                                                                       .stream()
                                                                       .flatMap(child -> leaves(child).stream())
                                                                       .toList();
        };
    }

    /** Whether this node and all below it are the sums of their children */
    private boolean isSum(TreeNode node) {
        return switch (node) {
            case TreeNode.LeafNode _ -> true;
            case TreeNode.IntermediateNode intermediate -> {
                var children = intermediate.children().stream().map(c -> signatureOf(c).compressedBytes()).toList();
                if (!Arrays.equals(intermediate.aggregatedSignature().compressedBytes(),
                                   provider.aggregateSignatures(children))) {
                    log.debug("Not the sum of its children, at depth {}", intermediate.depth());
                    yield false;
                }
                yield intermediate.children().stream().allMatch(this::isSum);
            }
        };
    }

    private Optional<TreeNode> findInvalid(TreeNode node) {
        if (verifySubtree(node)) {
            return Optional.empty();
        }
        if (node instanceof TreeNode.IntermediateNode intermediate) {
            for (var child : intermediate.children()) {
                var found = findInvalid(child);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.of(node);
    }
}
