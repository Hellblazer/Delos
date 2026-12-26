/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.witness.aggregation.recursive;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.bls.BLSAggregate;
import com.hellblazer.delos.cryptography.bls.BLSOperations;
import com.hellblazer.delos.cryptography.bls.BLSPublicKey;
import com.hellblazer.delos.cryptography.bls.BLSSignature;
import com.hellblazer.delos.stereotomy.EventCoordinates;
import com.hellblazer.delos.witness.aggregation.HierarchicalAggregate;
import com.hellblazer.delos.witness.aggregation.TreeNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;

/**
 * Validator for recursive aggregate proofs.
 * <p>
 * Verifies the integrity of {@link RecursiveAggregateReceipt} and {@link HistoricalProofPath}
 * by checking cryptographic signatures, chain linking, and tree structure consistency.
 * <p>
 * <strong>Verification Pipeline</strong>:
 * <ol>
 *   <li><strong>Structure validation</strong>: Basic format and field consistency checks</li>
 *   <li><strong>Chain integrity</strong>: Sequential epochs and cryptographic linking</li>
 *   <li><strong>Tree verification</strong>: Hierarchical aggregation signatures via BLS</li>
 *   <li><strong>Byzantine isolation</strong>: Identify corrupt nodes if verification fails</li>
 * </ol>
 * <p>
 * <strong>Usage Pattern</strong>:
 * <pre>{@code
 *   var validator = new RecursiveProofValidator();
 *   var rootHashLookup = epoch -> computeRootHash(epoch);
 *
 *   // Verify full receipt structure and chain
 *   var result = validator.verifyReceipt(receipt, rootHashLookup);
 *   if (!result.isValid()) {
 *       System.err.println("Receipt invalid: " + result.getFailureReason());
 *   }
 *
 *   // Identify structural issues in tree
 *   var invalidNodes = validator.findInvalidNodes(receipt.baseAggregate().root());
 *   if (!invalidNodes.isEmpty()) {
 *       System.err.println("Found " + invalidNodes.size() + " invalid nodes");
 *   }
 *
 *   // Verify selective proof path structure
 *   var pathResult = validator.verifyPath(path);
 *   if (pathResult.isValid()) {
 *       System.out.println("Path structure valid for epoch " + path.targetEpoch());
 *   }
 * }</pre>
 * <p>
 * <strong>Complexity</strong>:
 * - Full receipt: O(M * log n) where M = epoch count, n = committee count
 * - Path verification: O(log n) operations
 * - Byzantine isolation: O(M + log n) checks
 * <p>
 * <strong>Thread-safety</strong>: Stateless validator, thread-safe for concurrent verification.
 *
 * @author hal.hildebrand
 * @since Phase 1C-2-B
 */
public class RecursiveProofValidator {

    private static final byte[] EPOCH_DOMAIN = "delos.witness.epoch".getBytes(StandardCharsets.UTF_8);

    private final IntUnaryOperator threshold;

    /** Requires more than two thirds of each committee */
    public RecursiveProofValidator() {
        this(k -> 2 * k / 3 + 1);
    }

    /**
     * @param threshold how many members of a committee of the given size have to sign
     */
    public RecursiveProofValidator(IntUnaryOperator threshold) {
        this.threshold = Objects.requireNonNull(threshold, "threshold cannot be null");
    }

    /**
     * What the members of a committee sign for an epoch: the event, the epoch and the root hash of the epoch before,
     * together, so that no signature is of use for another of these.
     */
    public static byte[] epochMessage(EventCoordinates event, long epochNumber, Digest previousRootHash) {
        var eventBytes = event.toEventCoords().toByteArray();
        var rootHash = previousRootHash.getBytes();
        var buffer = ByteBuffer.allocate(EPOCH_DOMAIN.length + 4 + eventBytes.length + 8 + rootHash.length);
        buffer.put(EPOCH_DOMAIN).putInt(eventBytes.length).put(eventBytes).putLong(epochNumber).put(rootHash);
        return DigestAlgorithm.DEFAULT.digest(buffer.array()).getBytes();
    }

    /**
     * Verify a complete RecursiveAggregateReceipt.
     * <p>
     * Performs structural and chain validation including:
     * - Receipt structure consistency
     * - Epoch chain integrity
     * - Hash binding validation
     * - Tree structure verification
     * <p>
     * Note: Cryptographic signature verification requires access to committee keys
     * and is deferred to specific validation contexts (e.g., witness validation).
     *
     * @param receipt The receipt to verify
     * @param rootHashLookup Function to get computed root hash for epochs
     * @return ValidationResult with detailed information on success/failure
     * @throws NullPointerException if any parameter is null
     */
    public ValidationResult verifyReceipt(
        RecursiveAggregateReceipt receipt,
        Function<Long, Digest> rootHashLookup
    ) {
        Objects.requireNonNull(receipt, "receipt cannot be null");
        Objects.requireNonNull(rootHashLookup, "rootHashLookup cannot be null");

        // Step 1: Validate receipt structure
        var structureValidation = receipt.validateChainIntegrity();
        if (!structureValidation.isValid()) {
            return structureValidation;
        }

        // Step 2: Validate epoch chain if present
        if (!receipt.getEpochChain().isEmpty()) {
            var chainValidation = EpochLinkValidator.validateChain(
                receipt.getEpochChain(),
                rootHashLookup
            );
            if (!chainValidation.isValid()) {
                return chainValidation;
            }
        }

        // Step 3: Verify hierarchical aggregate structure
        var baseValidation = verifyHierarchicalAggregate(receipt.baseAggregate());
        if (!baseValidation.isValid()) {
            return baseValidation;
        }

        // Step 4: Verify epoch chain structure (if any)
        for (var link : receipt.getEpochChain()) {
            if (link instanceof EpochLink.Changed changed) {
                // Verify structural consistency of changed epochs
                if (changed.aggregatedSignature() == null) {
                    return ValidationResult.invalid("Changed epoch %d has null signature".formatted(link.epochNumber()));
                }
                if (changed.committeeContributionBitmap().length == 0) {
                    return ValidationResult.invalid("Changed epoch %d has empty bitmap".formatted(link.epochNumber()));
                }
            }
        }

        return ValidationResult.valid();
    }

    /**
     * Verify a historical proof path for selective verification.
     * <p>
     * Validates that the path correctly represents consensus state at target epoch
     * without requiring full receipt verification.
     * <p>
     * Verification steps:
     * 1. Path structure validation
     * 2. Node consistency checks
     * 3. Epoch boundary validation
     * <p>
     * Note: Cryptographic signature verification requires access to committee keys
     * and is deferred to specific validation contexts.
     *
     * @param path The proof path to verify
     * @return ValidationResult
     * @throws NullPointerException if path is null
     */
    public ValidationResult verifyPath(HistoricalProofPath path) {
        Objects.requireNonNull(path, "path cannot be null");

        // Step 1: Validate path structure
        var structureValidation = path.validatePathStructure();
        if (!structureValidation.isValid()) {
            return structureValidation;
        }

        // Step 2: Verify node consistency along path
        for (var node : path.pathNodes()) {
            var nodeValidation = verifyPathNode(node);
            if (!nodeValidation.isValid()) {
                return nodeValidation;
            }
        }

        // Step 3: Validate target epoch is reachable
        var lastNode = path.leafNode();
        if (lastNode instanceof ProofPathNode.CommitteeNode committee) {
            // Leaf node should correspond to target epoch
            if (committee.epochNumber() != path.targetEpoch()) {
                return ValidationResult.invalid(
                    "Leaf node epoch %d does not match target epoch %d".formatted(
                        committee.epochNumber(),
                        path.targetEpoch()
                    )
                );
            }
        }

        return ValidationResult.valid();
    }

    /**
     * Verify a hierarchical aggregate's tree structure.
     * <p>
     * Recursively validates tree node consistency and structure.
     *
     * @param aggregate The aggregate to verify
     * @return ValidationResult
     */
    public ValidationResult verifyHierarchicalAggregate(HierarchicalAggregate aggregate) {
        Objects.requireNonNull(aggregate, "aggregate cannot be null");

        // Verify root node structure
        return verifyTreeNode(aggregate.root());
    }

    /**
     * Identify invalid nodes in a hierarchical tree.
     * <p>
     * Recursively checks which subtrees have structural issues, enabling
     * logarithmic Byzantine member isolation.
     *
     * @param node The tree node to check
     * @return List of nodes with structural issues (empty if tree is valid)
     */
    public List<TreeNode> findInvalidNodes(TreeNode node) {
        var invalidNodes = new ArrayList<TreeNode>();

        if (!verifyTreeNode(node).isValid()) {
            invalidNodes.add(node);

            // Check children for intermediate nodes
            if (node instanceof TreeNode.IntermediateNode intermediate) {
                for (var child : intermediate.children()) {
                    invalidNodes.addAll(findInvalidNodes(child));
                }
            }
        }

        return invalidNodes;
    }

    /**
     * Verify a single tree node's structure.
     * <p>
     * For leaf nodes, validates signer count and bitmap.
     * For intermediate nodes, validates children and structure.
     *
     * @param node The node to verify
     * @return ValidationResult
     */
    private ValidationResult verifyTreeNode(TreeNode node) {
        Objects.requireNonNull(node, "node cannot be null");

        return switch (node) {
            case TreeNode.LeafNode leaf -> {
                // Validate leaf node structure
                if (leaf.signerCount() <= 0) {
                    yield ValidationResult.invalid("Leaf node has invalid signer count: " + leaf.signerCount());
                }
                if (leaf.signerBitmap().length == 0) {
                    yield ValidationResult.invalid("Leaf node has empty signer bitmap");
                }
                if (leaf.aggregatedSignature() == null) {
                    yield ValidationResult.invalid("Leaf node has null aggregated signature");
                }
                yield ValidationResult.valid();
            }

            case TreeNode.IntermediateNode intermediate -> {
                // Verify intermediate node structure
                if (intermediate.children().isEmpty()) {
                    yield ValidationResult.invalid("Intermediate node has no children");
                }
                if (intermediate.totalSignerCount() <= 0) {
                    yield ValidationResult.invalid("Intermediate node has invalid signer count");
                }
                if (intermediate.aggregatedSignature() == null) {
                    yield ValidationResult.invalid("Intermediate node has null aggregated signature");
                }

                // Recursively verify children have consistent depth
                final int expectedChildDepth = intermediate.depth() + 1;
                for (var child : intermediate.children()) {
                    if (child.depth() != expectedChildDepth) {
                        yield ValidationResult.invalid(
                            "Child depth %d does not match expected %d".formatted(
                                child.depth(), expectedChildDepth));
                    }
                    var childValidation = verifyTreeNode(child);
                    if (!childValidation.isValid()) {
                        yield childValidation;
                    }
                }

                yield ValidationResult.valid();
            }
        };
    }

    /**
     * Verify a single proof path node.
     *
     * @param node The node to verify
     * @return ValidationResult
     */
    private ValidationResult verifyPathNode(ProofPathNode node) {
        return switch (node) {
            case ProofPathNode.EpochBoundary boundary -> {
                // Epoch boundary nodes represent transitions between epochs
                // Validation ensures epoch numbers are sequential
                if (boundary.epochTransition() < 0) {
                    yield ValidationResult.invalid("Invalid epoch transition: " + boundary.epochTransition());
                }
                yield ValidationResult.valid();
            }

            case ProofPathNode.CommitteeNode committee -> {
                // Committee nodes contain aggregated signatures
                if (committee.committeeIndex() < 0) {
                    yield ValidationResult.invalid("Invalid committee index: " + committee.committeeIndex());
                }
                if (committee.bitmap().length == 0) {
                    yield ValidationResult.invalid("Committee node has empty bitmap");
                }
                if (committee.signature() == null) {
                    yield ValidationResult.invalid("Committee node has null signature");
                }
                yield ValidationResult.valid();
            }

            case ProofPathNode.IntermediateAggregation intermediate -> {
                // Intermediate aggregation nodes represent tree internal nodes
                if (intermediate.childHashes().isEmpty()) {
                    yield ValidationResult.invalid("Intermediate aggregation has no child hashes");
                }
                if (intermediate.aggregatedSignature() == null) {
                    yield ValidationResult.invalid("Intermediate aggregation has null signature");
                }
                yield ValidationResult.valid();
            }
        };
    }

    // ========== BLS Cryptographic Verification Methods ==========

    /**
     * Verify a complete RecursiveAggregateReceipt with BLS cryptographic verification.
     * <p>
     * Extends structural validation with cryptographic verification of all signatures
     * in the receipt including epoch links and hierarchical aggregates.
     * <p>
     * <strong>Verification Steps</strong>:
     * <ol>
     *   <li>Structural validation via {@link #verifyReceipt(RecursiveAggregateReceipt, Function)}</li>
     *   <li>BLS verification of each changed epoch link in chain</li>
     *   <li>BLS verification of base hierarchical aggregate tree</li>
     * </ol>
     * <p>
     * <strong>Message Semantics</strong>:
     * For receipt verification, the message parameter represents the serialized
     * {@link com.hellblazer.delos.stereotomy.EventCoordinates} or event digest
     * that was signed by all committees across all epochs.
     * <p>
     * <strong>Grace Period Handling</strong>:
     * During key rotation, verification attempts active committee keys first. If verification
     * fails and grace period is active, deprecated keys are tried via {@code gracePeriodLookup}.
     * <p>
     * <strong>Example</strong>:
     * <pre>{@code
     * var keyResolver = new CachedKeyResolver(committeeState);
     * var graceLookup = rotationManager::getDeprecatedKeys;
     * var rootHashLookup = epoch -> computeRootHash(epoch);
     * var message = eventCoordinates.toByteArray();
     *
     * var result = validator.verifyReceiptBLS(receipt, keyResolver, rootHashLookup, graceLookup);
     * if (result instanceof ValidationResult.VerificationFailure failure) {
     *     System.err.println("BLS verification failed at epoch " + failure.epochNumber());
     * }
     * }</pre>
     * <p>
     * <strong>Complexity</strong>: O(M * log n) where M = epoch count, n = committee size
     *
     * @param receipt The receipt to verify
     * @param keyResolver Committee key resolver for BLS verification
     * @param rootHashLookup Function to get computed root hash for epochs
     * @param gracePeriodLookup Lookup for deprecated keys during grace period
     * @return ValidationResult with detailed success/failure information
     * @throws NullPointerException if any parameter is null
     */
    public ValidationResult verifyReceiptBLS(
        RecursiveAggregateReceipt receipt,
        RecursiveKeyResolver keyResolver,
        Function<Long, Digest> rootHashLookup,
        GracePeriodKeyLookup gracePeriodLookup
    ) {
        Objects.requireNonNull(receipt, "receipt cannot be null");
        Objects.requireNonNull(keyResolver, "keyResolver cannot be null");
        Objects.requireNonNull(rootHashLookup, "rootHashLookup cannot be null");
        Objects.requireNonNull(gracePeriodLookup, "gracePeriodLookup cannot be null");

        // Step 1: Structural validation first
        var structuralResult = verifyReceipt(receipt, rootHashLookup);
        if (!structuralResult.isValid()) {
            return structuralResult;
        }

        if (!receipt.event().equals(receipt.baseAggregate().event())) {
            return ValidationResult.invalid("The base aggregate is of another event");
        }

        // Step 2: Verify each changed epoch link's BLS signature
        for (var link : receipt.getEpochChain()) {
            if (link instanceof EpochLink.Changed) {
                var epochMessage = epochMessage(receipt.event(), link.epochNumber(), link.previousRootHash());
                var linkResult = verifyEpochLinkBLS(link, keyResolver, epochMessage, gracePeriodLookup);
                if (!linkResult.isValid()) {
                    return linkResult;
                }
            }
            // Unchanged links have no new signature to verify
        }

        // Step 3: Verify base hierarchical aggregate (thread rootHashLookup for leaf message construction)
        var aggregateResult = verifyHierarchicalAggregateBLS(
            receipt.baseAggregate(),
            keyResolver,
            rootHashLookup,
            gracePeriodLookup
        );
        if (!aggregateResult.isValid()) {
            return aggregateResult;
        }

        return ValidationResult.valid();
    }

    /**
     * Verify a historical proof path with BLS cryptographic verification.
     * <p>
     * Validates proof path structure and cryptographically verifies all signatures
     * along the path from root to target committee.
     * <p>
     * <strong>Verification Steps</strong>:
     * <ol>
     *   <li>Structural validation via {@link #verifyPath(HistoricalProofPath)}</li>
     *   <li>Each node is a child of the one before, up to {@link HistoricalProofPath#rootSignatureHash()}, which the
     *   caller compares with a root it knows</li>
     *   <li>BLS verification of the committee the path leads to</li>
     * </ol>
     * <p>
     * <strong>Message Semantics</strong>:
     * The message parameter must be the original message that was signed by the
     * committee at the target epoch. This is typically the event digest or
     * serialized event coordinates.
     * <p>
     * <strong>Example</strong>:
     * <pre>{@code
     * var path = extractor.extractPath(receipt, targetEpoch);
     * var message = eventCoordinates.toByteArray();
     * var result = validator.verifyPathBLS(path, keyResolver, message, graceLookup);
     *
     * if (result instanceof ValidationResult.KeyResolutionFailure failure) {
     *     System.err.println("Keys not found for epoch " + failure.epochNumber());
     * }
     * }</pre>
     * <p>
     * <strong>Complexity</strong>: O(log n) operations where n = committee count
     *
     * @param path The proof path to verify
     * @param keyResolver Committee key resolver for BLS verification
     * @param message The original message that was signed (event digest/coordinates)
     * @param gracePeriodLookup Lookup for deprecated keys during grace period
     * @return ValidationResult with detailed success/failure information
     * @throws NullPointerException if any parameter is null
     */
    public ValidationResult verifyPathBLS(
        HistoricalProofPath path,
        RecursiveKeyResolver keyResolver,
        byte[] message,
        GracePeriodKeyLookup gracePeriodLookup
    ) {
        Objects.requireNonNull(path, "path cannot be null");
        Objects.requireNonNull(keyResolver, "keyResolver cannot be null");
        Objects.requireNonNull(message, "message cannot be null");
        Objects.requireNonNull(gracePeriodLookup, "gracePeriodLookup cannot be null");

        // Step 1: Structural validation first
        var structuralResult = verifyPath(path);
        if (!structuralResult.isValid()) {
            return structuralResult;
        }

        if (!(path.leafNode() instanceof ProofPathNode.CommitteeNode)) {
            return ValidationResult.invalid("The path does not lead to a committee, so nobody has signed it");
        }

        var links = verifyPathLinks(path);
        if (!links.isValid()) {
            return links;
        }

        // Step 2: Verify the committees. The other nodes are sums, which nobody signs
        for (var committee : path.getCommitteeNodes()) {
            var result = verifyCommittee(committee.signature(), committee.bitmap(), committee.epochNumber(),
                                         committee.committeeIndex(), message, keyResolver, gracePeriodLookup);
            if (!result.isValid()) {
                return result;
            }
        }

        return ValidationResult.valid();
    }

    /**
     * Verify a single epoch link's BLS aggregated signature.
     * <p>
     * For changed epochs, verifies the aggregated signature against committee keys.
     * For unchanged epochs, returns valid immediately (no new signature).
     * <p>
     * <strong>Message Semantics</strong>:
     * The message parameter for epoch links is typically constructed as:
     * {@link #epochMessage}, which binds the event and the epoch to the chain.
     * <p>
     * <strong>Grace Period Flow</strong>:
     * <ol>
     *   <li>Attempt verification with active committee keys</li>
     *   <li>If fails and grace period active, try deprecated keys</li>
     *   <li>If both fail, return VerificationFailure with GRACE_PERIOD_EXPIRED reason</li>
     * </ol>
     * <p>
     * <strong>Example</strong>:
     * <pre>{@code
     * var link = EpochLink.changed(5, prevHash, aggregate, bitmap, 100, timestamp);
     * var message = RecursiveProofValidator.epochMessage(event, 5, prevHash);
     * var result = validator.verifyEpochLinkBLS(link, keyResolver, message, graceLookup);
     *
     * if (result.isValid()) {
     *     System.out.println("Epoch link verified");
     * }
     * }</pre>
     * <p>
     * <strong>Complexity</strong>: O(1) per epoch link
     *
     * @param link The epoch link to verify
     * @param keyResolver Committee key resolver
     * @param message The message that was signed (epoch digest)
     * @param gracePeriodLookup Lookup for deprecated keys
     * @return ValidationResult indicating success or failure with specific reason
     * @throws NullPointerException if any parameter is null
     */
    public ValidationResult verifyEpochLinkBLS(
        EpochLink link,
        RecursiveKeyResolver keyResolver,
        byte[] message,
        GracePeriodKeyLookup gracePeriodLookup
    ) {
        Objects.requireNonNull(link, "link cannot be null");
        Objects.requireNonNull(keyResolver, "keyResolver cannot be null");
        Objects.requireNonNull(message, "message cannot be null");
        Objects.requireNonNull(gracePeriodLookup, "gracePeriodLookup cannot be null");

        // Pattern match on epoch link type
        return switch (link) {
            case EpochLink.Unchanged _ ->
                // No signature to verify for unchanged epochs
                ValidationResult.valid();

            // epoch-level aggregation uses committee 0
            case EpochLink.Changed changed -> verifyCommittee(changed.aggregatedSignature().aggregatedSignature(),
                                                              changed.aggregatedSignature().signerBitmap(),
                                                              link.epochNumber(), 0, message, keyResolver,
                                                              gracePeriodLookup);
        };
    }

    /**
     * Verify a hierarchical aggregate tree with BLS cryptographic verification.
     * <p>
     * Recursively verifies all BLS signatures in the hierarchical aggregate tree,
     * from root through intermediate nodes to leaf committees.
     * <p>
     * <strong>Verification Flow</strong>:
     * <ol>
     *   <li>Structural validation via {@link #verifyHierarchicalAggregate(HierarchicalAggregate)}</li>
     *   <li>Recursive BLS verification starting from root node</li>
     *   <li>Each committee is there once, and enough of its members have signed {@link #epochMessage} for the event of
     *   the aggregate</li>
     *   <li>Each other node is the sum of its children</li>
     * </ol>
     * <p>
     * <strong>Example</strong>:
     * <pre>{@code
     * var aggregate = receipt.baseAggregate();
     * var result = validator.verifyHierarchicalAggregateBLS(aggregate, keyResolver, rootHashLookup, graceLookup);
     *
     * if (!result.isValid()) {
     *     // Identify which subtree failed
     *     var invalidNodes = validator.findInvalidNodes(aggregate.root());
     *     System.err.println("Found " + invalidNodes.size() + " invalid nodes");
     * }
     * }</pre>
     * <p>
     * <strong>Complexity</strong>: O(log n) tree traversal where n = committee count
     *
     * @param aggregate The hierarchical aggregate to verify
     * @param keyResolver Committee key resolver
     * @param rootHashLookup Function to get computed root hash for epochs (for leaf message construction)
     * @param gracePeriodLookup Lookup for deprecated keys
     * @return ValidationResult indicating success or failure
     * @throws NullPointerException if any parameter is null
     */
    public ValidationResult verifyHierarchicalAggregateBLS(
        HierarchicalAggregate aggregate,
        RecursiveKeyResolver keyResolver,
        Function<Long, Digest> rootHashLookup,
        GracePeriodKeyLookup gracePeriodLookup
    ) {
        Objects.requireNonNull(aggregate, "aggregate cannot be null");
        Objects.requireNonNull(keyResolver, "keyResolver cannot be null");
        Objects.requireNonNull(rootHashLookup, "rootHashLookup cannot be null");
        Objects.requireNonNull(gracePeriodLookup, "gracePeriodLookup cannot be null");

        // Structural validation first
        var structuralResult = verifyHierarchicalAggregate(aggregate);
        if (!structuralResult.isValid()) {
            return structuralResult;
        }

        // Recursively verify root node and all children (rootHashLookup threaded for leaf message construction)
        return verifyTreeNodeBLS(aggregate.root(), aggregate.event(), new HashSet<>(), keyResolver, rootHashLookup,
                                 gracePeriodLookup);
    }

    private record Committee(long epoch, int index) {
    }

    private ValidationResult verifyTreeNodeBLS(TreeNode node, EventCoordinates event, Set<Committee> seen,
                                               RecursiveKeyResolver keyResolver,
                                               Function<Long, Digest> rootHashLookup,
                                               GracePeriodKeyLookup gracePeriodLookup) {
        return switch (node) {
            case TreeNode.LeafNode leaf -> {
                var epoch = leaf.committeeEpoch();
                if (!seen.add(new Committee(epoch, leaf.index()))) {
                    yield ValidationResult.invalid(
                    "Committee %d of epoch %d is there twice".formatted(leaf.index(), epoch));
                }
                if (leaf.signerCount() != BitSet.valueOf(leaf.signerBitmap()).cardinality()) {
                    yield ValidationResult.invalid(
                    "Committee %d of epoch %d does not have the number of signers it claims".formatted(leaf.index(),
                                                                                                       epoch));
                }
                var rootHash = rootHashLookup.apply(epoch);
                if (rootHash == null) {
                    yield ValidationResult.invalid("The root hash of epoch %d is not known".formatted(epoch));
                }
                yield verifyCommittee(leaf.aggregatedSignature(), leaf.signerBitmap(), epoch, leaf.index(),
                                      epochMessage(event, epoch, rootHash), keyResolver, gracePeriodLookup);
            }
            case TreeNode.IntermediateNode intermediate -> {
                for (var child : intermediate.children()) {
                    var result = verifyTreeNodeBLS(child, event, seen, keyResolver, rootHashLookup, gracePeriodLookup);
                    if (!result.isValid()) {
                        yield result;
                    }
                }
                var sum = BLSOperations.aggregateSignatures(
                intermediate.children().stream().map(RecursiveProofValidator::signatureOf).toList());
                yield sum.aggregatedSignature().equals(intermediate.aggregatedSignature()) ? ValidationResult.valid()
                                                                                           : ValidationResult.invalid(
                "The node at depth %d is not the sum of its children".formatted(intermediate.depth()));
            }
        };
    }

    private static BLSSignature signatureOf(TreeNode node) {
        return switch (node) {
            case TreeNode.LeafNode leaf -> leaf.aggregatedSignature();
            case TreeNode.IntermediateNode intermediate -> intermediate.aggregatedSignature();
        };
    }

    /**
     * Whether enough members of a committee have signed the message, with their keys or, within the grace period, with
     * those they had before.
     */
    private ValidationResult verifyCommittee(BLSSignature signature, byte[] bitmap, long epoch, int committee,
                                             byte[] message, RecursiveKeyResolver keyResolver,
                                             GracePeriodKeyLookup gracePeriodLookup) {
        var format = verifySignatureFormat(signature);
        if (!format.isValid()) {
            return format;
        }
        List<BLSPublicKey> keys;
        try {
            keys = keyResolver.getCommitteeKeys(epoch, committee);
        } catch (Exception e) {
            return new ValidationResult.KeyResolutionFailure("Key resolver error: " + e.getMessage(), epoch, committee,
                                                             KeyResolutionReason.KEY_RESOLVER_ERROR);
        }
        if (keys == null || keys.isEmpty()) {
            return new ValidationResult.KeyResolutionFailure(
            "No keys found for committee %d of epoch %d".formatted(committee, epoch), epoch, committee,
            KeyResolutionReason.KEYS_NOT_FOUND);
        }
        var aggregate = new BLSAggregate(signature, bitmap);
        if (hasSigned(keys, message, aggregate)) {
            return ValidationResult.valid();
        }
        var deprecated = gracePeriodLookup.getDeprecatedKeys(epoch, committee);
        if (deprecated.isEmpty()) {
            return new ValidationResult.VerificationFailure(
            "Not signed by enough members of committee %d of epoch %d".formatted(committee, epoch), committee, epoch,
            BLSVerificationReason.AGGREGATE_MISMATCH);
        }
        if (hasSigned(deprecated, message, aggregate)) {
            return ValidationResult.valid();
        }
        return new ValidationResult.VerificationFailure(
        "Not signed by enough members of committee %d of epoch %d, with their former keys either".formatted(committee,
                                                                                                            epoch),
        committee, epoch, BLSVerificationReason.GRACE_PERIOD_EXPIRED);
    }

    private boolean hasSigned(List<BLSPublicKey> keys, byte[] message, BLSAggregate aggregate) {
        var signers = BitSet.valueOf(aggregate.signerBitmap());
        return signers.length() <= keys.size() && signers.cardinality() >= Math.max(1, threshold.applyAsInt(
        keys.size())) && BLSOperations.verifyAggregate(keys, message, aggregate);
    }

    /**
     * Validate BLS signature format before cryptographic verification.
     * <p>
     * Performs pre-verification checks on signature structure:
     * <ul>
     *   <li>Signature is non-null</li>
     *   <li>Signature byte length is exactly 96 (BLS-12-381 G2 compressed)</li>
     * </ul>
     * <p>
     * This is a fast structural check performed before expensive cryptographic
     * verification. Catches malformed signatures early in the verification pipeline.
     * <p>
     * <strong>Example</strong>:
     * <pre>{@code
     * var signature = leaf.aggregatedSignature();
     * var formatResult = verifySignatureFormat(signature);
     * if (!formatResult.isValid()) {
     *     System.err.println("Invalid signature format");
     *     return formatResult;
     * }
     * // Proceed with cryptographic verification
     * }</pre>
     * <p>
     * <strong>Complexity</strong>: O(1) - constant time check
     *
     * @param signature The BLS signature to validate
     * @return ValidationResult.Valid if format is correct, InvalidSignatureFormat otherwise
     */
    private ValidationResult verifySignatureFormat(BLSSignature signature) {
        if (signature == null) {
            return new ValidationResult.InvalidSignatureFormat(
                "Signature is null",
                signature,
                -1
            );
        }

        var bytes = signature.toBytes();
        if (bytes.length != BLSSignature.COMPRESSED_SIZE) {
            return new ValidationResult.InvalidSignatureFormat(
                "Signature length invalid: expected " + BLSSignature.COMPRESSED_SIZE +
                ", got " + bytes.length,
                signature,
                -1
            );
        }

        return ValidationResult.valid();
    }

    /** Each node of the path is a child of the one before, and the first is the one the path names as its root */
    private static ValidationResult verifyPathLinks(HistoricalProofPath path) {
        var expected = List.of(path.rootSignatureHash());
        for (var node : path.pathNodes()) {
            var hash = switch (node) {
                case ProofPathNode.EpochBoundary _ -> null;
                case ProofPathNode.CommitteeNode committee -> TreeNode.hash(committee.signature(), List.of());
                case ProofPathNode.IntermediateAggregation intermediate -> TreeNode.hash(
                intermediate.aggregatedSignature(), intermediate.childHashes());
            };
            if (hash == null) {
                continue;
            }
            if (!expected.contains(hash)) {
                return ValidationResult.invalid("A node of the path is not a child of the one before");
            }
            if (node instanceof ProofPathNode.IntermediateAggregation intermediate) {
                expected = intermediate.childHashes();
            }
        }
        return ValidationResult.valid();
    }
}
