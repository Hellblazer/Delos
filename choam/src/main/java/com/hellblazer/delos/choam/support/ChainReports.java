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
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.membership.Member;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What the members answer when asked whether there is a chain.
 * <p>
 * There is one if a member shows a genesis block that more members have certified than can be faulty, or if more members
 * than can be faulty report the same one. The certifications do not verify any more when the founders have left, or have
 * new keys. Any other report can be made up by the member it comes from, and says nothing. A member that joins asks for
 * more: that many must report the same genesis block, and its certifications must verify if there is no checkpoint yet.
 *
 * @author hal.hildebrand
 */
public class ChainReports {
    private static final Logger log = LoggerFactory.getLogger(ChainReports.class);

    private final Context<Member>          context;
    private final DigestAlgorithm          digestAlgorithm;
    private final Digest                   member;
    private final Map<Digest, Set<Digest>> reports = new HashMap<>();
    private final Set<Digest>              without = new HashSet<>();

    public ChainReports(Context<Member> context, DigestAlgorithm digestAlgorithm, Digest member) {
        this.context = context;
        this.digestAlgorithm = digestAlgorithm;
        this.member = member;
    }

    /**
     * @return whether the answers up to this one show that there is a chain
     */
    public synchronized boolean add(Digest from, Initial answer) {
        if (!answer.hasGenesis()) {
            without.add(from);
            return false;
        }
        try {
            var genesis = new HashedCertifiedBlock(digestAlgorithm, answer.getGenesis());
            if (!genesis.block.hasGenesis() || !ULong.valueOf(0).equals(genesis.height())
            || !HashedBlock.hasOwnBody(genesis.block, digestAlgorithm)) {
                log.warn("Not a genesis block: {} from: {} on: {}", genesis.hash, from, member);
                return false;
            }
            var reporting = reports.computeIfAbsent(genesis.hash, _ -> new HashSet<>());
            reporting.add(from);
            var certified = certifiers(genesis.certifiedBlock);
            var threshold = context.toleranceLevel();
            if (certified > threshold || reporting.size() > threshold) {
                return true;
            }
            log.warn("Genesis block: {} from: {} has: {} valid certifications and: {} reports, required: {} on: {}",
                     genesis.hash, from, certified, reporting.size(), threshold + 1, member);
        } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
            log.warn("Malformed genesis block from: {} on: {}", from, member, e);
        }
        return false;
    }

    /**
     * @return how many members have answered that they have no chain
     */
    public synchronized int without() {
        return without.size();
    }

    /** The members certify a genesis with the key of their identity */
    private int certifiers(CertifiedBlock genesis) {
        var header = genesis.getBlock().getHeader().toByteString();
        var certifiers = new HashSet<Digest>();
        for (var certification : genesis.getCertificationsList()) {
            var id = Digest.from(certification.getId());
            var certifier = context.getMember(id);
            if (certifier != null && certifier.verify(JohnHancock.from(certification.getSignature()), header)) {
                certifiers.add(id);
            }
        }
        return certifiers.size();
    }
}
