/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.GenesisExchange;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.cryptography.Digest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What the members answer when asked for the chain of the group.
 * <p>
 * There is one if a member shows a genesis of the group's founding that a quorum of the founders has certified, or if
 * more members than can be faulty report the same one. The certifications do not verify any more when the founders have
 * left, or have new keys. Any other report can be made up by the member it comes from, and says nothing.
 *
 * @author hal.hildebrand
 */
public class ChainReports {
    private static final Logger log = LoggerFactory.getLogger(ChainReports.class);

    private final Set<Digest>              answered = new HashSet<>();
    private final Map<Digest, Long>        atStart  = new HashMap<>(); // when those with no more than the first checkpoint were asked
    private final Parameters               params;
    private final Set<Digest>              past     = new HashSet<>(); // those with a checkpoint after the genesis
    private final Set<Digest>              pastFirst = new HashSet<>(); // those with a later checkpoint than the first
    private final Map<Digest, Set<Digest>> reports  = new HashMap<>();
    private       HashedCertifiedBlock     genesis;

    public ChainReports(Parameters params) {
        this.params = params;
    }

    /**
     * @param answer to a request for the latest checkpoint
     * @param asked  when it was sent, by {@link System#nanoTime()}
     */
    public synchronized void add(Digest from, Initial answer, long asked) {
        answered.add(from);
        if (!answer.hasGenesis()) {
            return;
        }
        var member = params.member().getId();
        try {
            var reported = new HashedCertifiedBlock(params.digestAlgorithm(), answer.getGenesis());
            if (!params.isGenesis(reported.block)) {
                log.warn("Not a genesis of this group: {} from: {} on: {}", reported.hash, from, member);
                return;
            }
            var reporting = reports.computeIfAbsent(reported.hash, _ -> new HashSet<>());
            reporting.add(from);
            var checkpoint = answer.hasCheckpoint() ? answer.getCheckpoint().getBlock().getHeader().getHeight() : 0;
            if (checkpoint != 0) {
                past.add(from);
            }
            if (Long.compareUnsigned(checkpoint, 1) > 0) {
                pastFirst.add(from);
                atStart.remove(from);
            } else {
                atStart.put(from, asked);
            }
            if (genesis != null) {
                return;
            }
            if (reporting.size() > params.context().toleranceLevel() || Committee.isCertifiedGenesis(reported, params,
                                                                                                     log)) {
                genesis = reported;
                return;
            }
            log.warn("Genesis: {} from: {} is not certified by a quorum of the founders, and has: {} reports, "
                     + "required: {} on: {}", reported.hash, from, reporting.size(),
                     params.context().toleranceLevel() + 1, member);
        } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
            log.warn("Malformed genesis from: {} on: {}", from, member, e);
        }
    }

    /** How many members have answered, whatever they said */
    public synchronized int answered() {
        return answered.size();
    }

    /** The genesis of the chain, if the answers show that there is one */
    public synchronized Optional<HashedCertifiedBlock> genesis() {
        return Optional.ofNullable(genesis);
    }

    /** Whether the group has made a checkpoint after the genesis, so that the blocks before that can be gone */
    public synchronized boolean isPastGenesis() {
        return past.size() > params.context().toleranceLevel();
    }

    /**
     * Whether a member can go on from the genesis, as no block after it is gone. The first checkpoint is the block after
     * the genesis, and it takes a quorum of the founders to get to another. So a quorum of them says that they have not. The
     * others may be newcomers, and say nothing of how far the group is.
     */
    public synchronized boolean isAtStart() {
        if (genesis == null) {
            return false;
        }
        var founders = founders();
        return founders.stream().filter(this::isNowAtStart).count() >= Committee.quorumOf(founders.size())
        && founders.stream().filter(pastFirst::contains).count() <= Committee.toleranceOf(founders.size());
    }

    /** The founders that the genesis names, or none if the answers do not show that there is one */
    public synchronized Set<Digest> founders() {
        return genesis == null ? Set.of() : genesis.block.getGenesis()
                                                         .getInitialView()
                                                         .getJoinsList()
                                                         .stream()
                                                         .map(j -> Digest.from(j.getMember().getVm().getId()))
                                                         .collect(Collectors.toSet());
    }

    private boolean isNowAtStart(Digest founder) {
        var asked = atStart.get(founder);
        return asked != null && GenesisExchange.isRecent(params, asked);
    }

    /** Whether there is a chain whose early blocks can be gone, whatever the members not yet asked say */
    public synchronized boolean isSettled() {
        return genesis != null && isPastFirstCheckpoint();
    }

    /** Whether the group has made another checkpoint after the first, which is the block that follows the genesis */
    public synchronized boolean isPastFirstCheckpoint() {
        return pastFirst.size() > params.context().toleranceLevel();
    }
}
