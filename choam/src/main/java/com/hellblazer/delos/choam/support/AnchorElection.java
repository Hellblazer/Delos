/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Finds a block to join from that more members hold than can be faulty.
 * <p>
 * A joiner cannot check a block it hears of by gossip, as it does not know the committee yet, so anyone can have it start
 * from a forged one. Once an attempt has failed it therefore asks the members which blocks they hold, up from a block
 * their votes have established.
 *
 * @author hal.hildebrand
 */
public class AnchorElection {
    private static final Logger log    = LoggerFactory.getLogger(AnchorElection.class);
    /* The heights a member looks through for one request */
    private static final int    WINDOW = 100;

    private final HashedCertifiedBlock                              base;
    private final Parameters                                        params;
    private final CommonCommunications<Terminal, Concierge>         comms;
    private final ScheduledExecutorService                          scheduler;
    private final CompletableFuture<Optional<HashedCertifiedBlock>> elected = new CompletableFuture<>();
    private       HashedCertifiedBlock                              highest;

    /**
     * @param base the checkpoint, or genesis block, the members have voted for
     */
    public AnchorElection(HashedCertifiedBlock base, Parameters params, CommonCommunications<Terminal, Concierge> comms,
                          ScheduledExecutorService scheduler) {
        this.base = base;
        this.params = params;
        this.comms = comms;
        this.scheduler = scheduler;
        // the genesis block is nothing to join from
        this.highest = base.height().equals(ULong.valueOf(0)) ? null : base;
    }

    /**
     * @return the highest block found that more members hold than can be faulty. None, if there is none above genesis
     */
    public CompletableFuture<Optional<HashedCertifiedBlock>> elect() {
        ask(base.height().add(WINDOW));
        return elected;
    }

    private void ask(ULong from) {
        var holders = new HashMap<Digest, Set<Digest>>();
        var offered = new HashMap<Digest, HashedCertifiedBlock>();
        var sample = params.context().bftSubset(params.digestAlgorithm().random());
        new SliceIterator<>("Anchor[%s]".formatted(params.member().getId()), params.member(), sample, comms,
                            scheduler).iterate(link -> request(link, from), (reply, _, _, member) -> {
            synchronized (this) {
                reply.ifPresent(blocks -> tally(blocks, member, from, holders, offered));
            }
            return true;
        }, () -> Thread.ofVirtual().start(Utils.wrapped(() -> count(from, holders, offered), log)),
                                               params.gossipDuration());
    }

    private void count(ULong from, Map<Digest, Set<Digest>> holders, Map<Digest, HashedCertifiedBlock> offered) {
        try {
            decide(from, holders, offered);
        } catch (Throwable t) {
            elected.completeExceptionally(t);
        }
    }

    private synchronized void decide(ULong from, Map<Digest, Set<Digest>> holders,
                                     Map<Digest, HashedCertifiedBlock> offered) {
        var threshold = params.context().toleranceLevel();
        var found = offered.values()
                           .stream()
                           .filter(b -> holders.get(b.hash).size() > threshold)
                           .max(Comparator.comparing(HashedCertifiedBlock::height));
        found.ifPresent(b -> highest = b);
        if (found.isPresent() && found.get().height().equals(from)) {
            ask(from.add(WINDOW));
            return;
        }
        log.info("Elected anchor: {} height: {} on: {}", highest == null ? null : highest.hash,
                 highest == null ? null : highest.height(), params.member().getId());
        elected.complete(Optional.ofNullable(highest));
    }

    private Blocks request(Terminal link, ULong from) {
        if (params.member().equals(link.getMember())) {
            return null;
        }
        var none = new BloomFilter.ULongBloomFilter(Entropy.nextBitsStreamLong(), WINDOW,
                                                    params.combine().falsePositiveRate());
        return link.fetchBlocks(BlockReplication.newBuilder()
                                                .setBlocksBff(none.toBff())
                                                .setFrom(from.longValue())
                                                .setTo(base.height().add(1).longValue())
                                                .build());
    }

    private void tally(Blocks blocks, Member member, ULong from, Map<Digest, Set<Digest>> holders,
                       Map<Digest, HashedCertifiedBlock> offered) {
        for (var cb : blocks.getBlocksList()) {
            try {
                var block = new HashedCertifiedBlock(params.digestAlgorithm(), cb);
                if (block.height().compareTo(base.height()) > 0 && block.height().compareTo(from) <= 0
                && HashedBlock.hasOwnBody(block.block, params.digestAlgorithm())) {
                    offered.putIfAbsent(block.hash, block);
                    holders.computeIfAbsent(block.hash, _ -> new HashSet<>()).add(member.getId());
                }
            } catch (RuntimeException e) {
                log.debug("Malformed block from: {} on: {}", member.getId(), params.member().getId(), e);
            }
        }
    }
}
