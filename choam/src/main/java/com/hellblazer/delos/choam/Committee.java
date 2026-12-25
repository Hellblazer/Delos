/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.proto.SubmitResult.Result;
import com.hellblazer.delos.choam.support.BatchVerificationHelper;
import com.hellblazer.delos.choam.support.BatchVerificationMetrics;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.ethereal.Dag;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;

import java.util.OptionalInt;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;
import static io.grpc.Status.ABORTED;

/**
 * @author hal.hildebrand
 */
public interface Committee {

    /**
     * The least number of keyed validators a committee of n seats may be formed with: n - floor((n-1)/3), all but the
     * members it tolerates as faulty ({@link Config#quorum(int, double)} with the bias of 3 that {@link #viewFor} gives a committee). That is 3 of 4, 4 of 5, 5 of 7 and 6 of 8.
     * <p>
     * A seat without a key stays a seat, and is one of those faults. Safety is unchanged, since every quorum is counted
     * over all n seats. Availability is not: with k keyless seats the committee tolerates f - k further faults for as
     * long as it serves, and at k = f one more failure halts production, and rotation with it, since rotation needs this
     * committee. A selected member which never returns stays seated until a later rotation. With f+1 selected members
     * absent the assembly cannot complete, and {@link ViewAssembly} selects again after a wait. Genesis needs all n.
     */
    static int quorumOf(int committeeSize) {
        return Config.quorum(committeeSize, 3);
    }

    /**
     * The faults that a committee of n seats tolerates. The signatures of more members than that are those of a correct one
     * at least. This is of the seats of the committee and not of the group it was chosen from: the group may have another
     * size by the time a block is made, and any size by the time that it is checked.
     */
    static int toleranceOf(int committeeSize) {
        return committeeSize - quorumOf(committeeSize);
    }

    /**
     * The verifiers of the seated members which published a consensus key. The committee keeps every seat of the
     * reconfiguration: a member without a key has no verifier and signs nothing.
     *
     * @throws IllegalStateException if fewer than {@link #quorumOf(int)} seats have a key
     */
    static Map<Member, Verifier> validatorsOf(Reconfigure reconfigure, Context<Member> context, Digest member,
                                              Logger log) {
        assert Dag.validate(reconfigure.getJoinsCount()) : "Reconfigure joins: %s is not BFT".formatted(
        reconfigure.getJoinsCount());

        var validators = new HashMap<Member, Verifier>();
        int excluded = 0;

        for (var e : reconfigure.getJoinsList()) {
            var id = new Digest(e.getMember().getVm().getId());
            var m = context.getMember(id);
            Member memberKey = m != null ? m : new MockMember(id);
            var vm = e.getMember().getVm();

            if (vm.hasConsensusKey()) {
                validators.put(memberKey, new DefaultVerifier(publicKey(vm.getConsensusKey())));
            } else {
                log.warn("Validator {} missing consensus key, excluded from committee on: {}",
                         Digest.from(vm.getId()), member);
                excluded++;
            }
        }

        if (excluded > 0) {
            log.warn("Excluded {} validators missing consensus keys ({} remaining of {} total) on: {}",
                     excluded, validators.size(), reconfigure.getJoinsCount(), member);
            if (validators.size() < quorumOf(reconfigure.getJoinsCount())) {
                throw new IllegalStateException(
                    String.format("Insufficient BFT validators: %d remaining of %d after excluding %d missing keys on: %s",
                                 validators.size(), reconfigure.getJoinsCount(), excluded, member));
            }
        }

        assert !validators.isEmpty() : "No validators in this reconfiguration of: " + context.getId();
        return validators;
    }

    /**
     * Create a view based on the cut of the supplied hash across the rings of the base context
     */
    static Context<Member> viewFor(Digest hash, Context<? super Member> baseContext) {
        Set<Member> successors = (Set<Member>) baseContext.bftSubset(hash);
        var newView = new StaticContext<>(hash, baseContext.getProbabilityByzantine(), 3, successors,
                                          baseContext.getEpsilon(), successors.size());
        return newView;
    }

    void accept(HashedCertifiedBlock next);

    default void assemble(Assemble assemble) {
    }

    void complete();

    boolean isMember();

    default void join(SignedViewMember nextView, Digest from) {
        log().trace("Error joining by: {} view: {} diadem: {} invalid committee: {} on: {}", from,
                    Digest.from(nextView.getVm().getView()), Digest.from(nextView.getVm().getView()),
                    this.getClass().getSimpleName(), params().member().getId());
        throw new StatusRuntimeException(ABORTED);
    }

    Logger log();

    void nextView(Digest diadem, Context<Member> pendingView);

    Parameters params();

    default void regenerate() {
        throw new IllegalStateException("Should not be called on this implementation");
    }

    default SubmitResult submit(Transaction request) {
        log().debug("Cannot submit txn, inactive committee: {} on: {}", getClass().getSimpleName(),
                    params().member().getId());
        return SubmitResult.newBuilder().setResult(Result.INACTIVE).build();
    }

    default SubmitResult submitTxn(Transaction transaction) {
        log().debug("Cannot process txn, inactive committee: {} on: {}", getClass().getSimpleName(),
                    params().member().getId());
        return SubmitResult.newBuilder().setResult(Result.UNAVAILABLE).build();
    }

    boolean validate(HashedCertifiedBlock hb);

    default boolean validate(HashedCertifiedBlock hb, Certification c, Map<Member, Verifier> validators) {
        Parameters params = params();
        Digest wid = new Digest(c.getId());
        var witness = params.context().getMember(wid);
        if (witness == null) {
            log().debug("Witness does not exist: {} in: {} validating: {} on: {}", wid, params.context().getId(), hb,
                        params.member().getId());
            return false;
        }
        var verify = validators.get(witness);
        if (verify == null) {
            log().debug("Witness: {} is not a validator for: {} validating: {} on: {}", wid, params.context().getId(),
                        hb, params.member().getId());
            return false;
        }

        final boolean verified = verify.verify(new JohnHancock(c.getSignature()), hb.block.getHeader().toByteString());
        if (!verified) {
            log().debug("Failed verification: {} hash: {} height: {} using: {} : {} on: {}", hb.block.getBodyCase(),
                        hb.hash, hb.height(), witness.getId(), verify, params.member().getId());
        } else if (log().isTraceEnabled()) {
            log().trace("Verified: {} hash: {} height: {} using: {} : {} on: {}", hb.block.getBodyCase(), hb.hash,
                        hb.height(), witness.getId(), verify, params.member().getId());
        }
        return verified;
    }

    /**
     * @param validators the seated members that have a key
     * @param seats      the number of seats of the committee, with a key or without
     */
    default boolean validate(HashedCertifiedBlock hb, Map<Member, Verifier> validators, int seats) {
        return certified(hb, validators, toleranceOf(seats) + 1);
    }

    /** @param required how many of the validators must have certified the block */
    private boolean certified(HashedCertifiedBlock hb, Map<Member, Verifier> validators, int required) {
        Parameters params = params();
        var certifications = hb.certifiedBlock.getCertificationsList();
        log().trace("Validating block: {} hash: {} height: {} certs: {} on: {}", hb.block.getBodyCase(), hb.hash,
                    hb.height(),
                    certifications.stream().map(c -> new Digest(c.getId())).toList(),
                    params.member().getId());

        // The certifications sign the header, so they vouch for the body only through the hash of it the header names
        if (!HashedBlock.hasOwnBody(hb.block, params.digestAlgorithm())) {
            log().warn("Body of block: {} hash: {} height: {} is not the one its header names on: {}",
                       hb.block.getBodyCase(), hb.hash, hb.height(), params.member().getId());
            return false;
        }

        // Use batch verification for BLS signatures where possible
        // Get metrics from params if available for proper metrics accumulation
        var metrics = params.metrics() != null
                      ? params.metrics().batchVerificationMetrics()
                      : BatchVerificationMetrics.NOOP;
        var helper = new BatchVerificationHelper(BLSProvider.getDefault(), metrics);
        byte[] message = hb.block.getHeader().toByteString().toByteArray();
        int valid = helper.verifyCertifications(message, certifications, validators, params.member().getId());

        log().trace("Validate: {} height: {} count: {} needed: {} on: {}", hb.hash, hb.height(), valid, required,
                    params.member().getId());
        return valid >= required;
    }

    /**
     * Whether the committee that a genesis block names has certified it. That will do for a block that something else
     * vouches for: more members report it than can be faulty, or it is the first of a chain that has been checked.
     */
    default boolean validateRegeneration(HashedCertifiedBlock hb) {
        return validateRegeneration(hb, false);
    }

    /** @param byAll whether every founder that this member knows must have certified it */
    default boolean validateRegeneration(HashedCertifiedBlock hb, boolean byAll) {
        if (!Objects.requireNonNull(hb.block).hasGenesis()) {
            return false;
        }
        // During Genesis, block certifications are signed with member identity keys
        // (not consensus keys) because consensus keys haven't been exchanged yet.
        // Use member identity verifiers for validation.
        var reconfigure = hb.block.getGenesis().getInitialView();
        try {
            var validators = identityValidatorsOf(reconfigure, params().context(), params().member().getId(), log());
            if (validators.isEmpty()) {
                return false;
            }
            final int enough = toleranceOf(reconfigure.getJoinsCount()) + 1;
            final int known = (int) validators.values().stream().filter(v -> v != Verifier.NO_VERIFIER).count();
            return certified(hb, validators, byAll ? Math.max(known, enough) : enough);
        } catch (IllegalStateException e) {
            // VERIFIER_VALIDATION is enabled and a member is missing from context.
            // This indicates a Byzantine or malformed genesis block.
            log().error("Genesis validation rejected: member missing from context: {} on: {}",
                        e.getMessage(), params().member().getId());
            return false;
        }
    }

    /**
     * Create validators using member identity keys (for Genesis validation).
     * During Genesis, blocks are signed with member identity keys, not consensus keys.
     */
    static Map<Member, Verifier> identityValidatorsOf(Reconfigure reconfigure, Context<Member> context, Digest member,
                                                       Logger log) {
        assert Dag.validate(reconfigure.getJoinsCount()) : "Reconfigure joins: %s is not BFT".formatted(
        reconfigure.getJoinsCount());

        var validators = new HashMap<Member, Verifier>();
        int excluded = 0;

        for (var e : reconfigure.getJoinsList()) {
            var id = new Digest(e.getMember().getVm().getId());
            var m = context.getMember(id);

            if (m == null) {
                if (FeatureFlags.VERIFIER_VALIDATION.isEnabled()) {
                    // Exclude member without identity verifier — no NO_VERIFIER bypass
                    log.warn("Member {} missing identity verifier, excluded on: {}", id, member);
                    excluded++;
                } else {
                    validators.put(new MockMember(id), Verifier.NO_VERIFIER);
                }
            } else {
                validators.put(m, (Verifier) m);
            }
        }

        if (excluded > 0) {
            log.warn("Excluded {} members missing identity verifiers ({} remaining of {} total) on: {}",
                     excluded, validators.size(), reconfigure.getJoinsCount(), member);
            if (!Dag.validate(validators.size())) {
                throw new IllegalStateException(
                    String.format("Insufficient BFT validators: %d remaining of %d after excluding %d missing identity on: %s",
                                 validators.size(), reconfigure.getJoinsCount(), excluded, member));
            }
        }

        assert !validators.isEmpty() : "No validators in this reconfiguration of: " + context.getId();
        return validators;
    }

    /** The epoch the consensus of this committee's member did not get past, if it has halted */
    default OptionalInt halted() {
        return OptionalInt.empty();
    }

}
