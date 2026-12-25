/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Counts what the members answer a joining node with. Each answer is the word of one member.
 *
 * @param member the joining node, for logging
 * @author hal.hildebrand
 */
record Votes(DigestAlgorithm digestAlgorithm, Digest member) {
    private static final Logger log = LoggerFactory.getLogger(Votes.class);

    /**
     * The latest checkpoint that more voters vouch for than can be faulty, with its view. A voter vouches for the
     * checkpoint it offers and, since that block names its predecessor by hash, for the one before it. Voters that have
     * reached different checkpoints, one apart, therefore still agree on the earlier.
     */
    Offer electCheckpoint(HashedCertifiedBlock genesis, Collection<Initial> votes, int threshold) {
        var offers = votes.stream()
                          .filter(Initial::hasCheckpoint)
                          .filter(i -> genesis.hash.equals(hashed(i.getGenesis()).hash))
                          .map(i -> offer(genesis, i))
                          .filter(Objects::nonNull)
                          .toList();
        var tally = new HashMap<Digest, Integer>();
        for (var offer : offers) {
            tally.merge(offer.checkpoint.hash, 1, Integer::sum);
            if (!offer.checkpoint.hash.equals(genesis.hash)) {
                tally.merge(offer.preceding, 1, Integer::sum);
            }
        }
        return offers.stream()
                     .filter(o -> tally.get(o.checkpoint.hash) > threshold)
                     .max(Comparator.comparing(o -> o.checkpoint.height()))
                     .orElse(null);
    }

    /**
     * What this vote offers, or null if that is not a checkpoint with its view. It is the word of one member, and no
     * reason to fail.
     */
    private Offer offer(HashedCertifiedBlock genesis, Initial vote) {
        var checkpoint = hashed(vote.getCheckpoint());
        try {
            var offer = new Offer(checkpoint, hashed(vote.getCheckpointView()),
                                  Digest.from(checkpoint.block.getHeader().getLastCheckpointHash()));
            return checkpoint.hash.equals(genesis.hash) || offer.hasOwnView() ? offer : null;
        } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
            log.warn("Ignoring offer of malformed checkpoint: {} on: {}", checkpoint.hash, member, e);
            return null;
        }
    }

    /** The genesis block most voters offer, if more offer it than can be faulty */
    HashedCertifiedBlock electGenesis(Collection<Initial> votes, int threshold) {
        var offers = votes.stream().map(i -> hashed(i.getGenesis())).toList();
        var tally = offers.stream().collect(Collectors.groupingBy(g -> g.hash, Collectors.counting()));
        log.info("Tally: {} required: {} on: {}", tally, threshold + 1, member);
        return offers.stream()
                     .filter(g -> tally.get(g.hash) > threshold)
                     .max(Comparator.comparing(g -> tally.get(g.hash)))
                     .orElse(null);
    }

    private HashedCertifiedBlock hashed(CertifiedBlock block) {
        return new HashedCertifiedBlock(digestAlgorithm, block);
    }

    /** The checkpoint and view one member answers with, and the hash of the checkpoint before it */
    record Offer(HashedCertifiedBlock checkpoint, HashedCertifiedBlock view, Digest preceding) {
        /** Whether this is a checkpoint block, offered with the view its header names */
        private boolean hasOwnView() {
            return checkpoint.block.hasCheckpoint() && view.hash.equals(
            Digest.from(checkpoint.block.getHeader().getLastReconfigHash()));
        }
    }
}
