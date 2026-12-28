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
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.choam.proto.Synchronize;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Finds the block to join a chain from: the highest that more members hold than can be faulty.
 * <p>
 * A joining node hears of blocks by gossip. It does not know the committee yet, so it cannot tell a forged one, or a
 * genuine one that is long past. It therefore takes nothing from them but that there is a chain. The members vote for
 * their latest checkpoint, and are then asked which blocks they hold above it.
 *
 * @author hal.hildebrand
 */
public class AnchorElection {
    private static final Logger log          = LoggerFactory.getLogger(AnchorElection.class);
    /* Rounds of asking the members for their latest checkpoint before giving up */
    private static final int    MAX_ATTEMPTS = 10;
    /* Rounds of asking for higher blocks while too few members answer to tell that there are none */
    private static final int    MAX_ROUNDS   = 10;
    /* The heights a member looks through for one request */
    private static final int    WINDOW       = 100;
    private static final Synchronize LATEST_CHECKPOINT = Synchronize.newBuilder()
                                                                   .setHeight(ULong.MAX.longValue())
                                                                   .build();

    private final HashedCertifiedBlock                      genesis;
    private final Parameters                                params;
    private final CommonCommunications<Terminal, Concierge> comms;
    private final ScheduledExecutorService                  scheduler;
    private final CompletableFuture<HashedCertifiedBlock>   elected  = new CompletableFuture<>();
    private       int                                       attempts = 0;
    /* The most members that showed the chain in one of the attempts */
    private       int                                       shown    = 0;

    /**
     * @param genesis the genesis block, if this node has it, or null
     */
    public AnchorElection(HashedCertifiedBlock genesis, Parameters params,
                          CommonCommunications<Terminal, Concierge> comms, ScheduledExecutorService scheduler) {
        this.genesis = genesis;
        this.params = params;
        this.comms = comms;
        this.scheduler = scheduler;
    }

    /**
     * @return the block elected, which is the latest checkpoint, or the genesis block, if there is none above it. Fails
     * with {@link Bootstrapper.Unobtainable} if the members do not agree on one
     */
    public CompletableFuture<HashedCertifiedBlock> elect() {
        schedule(this::vote);
        return elected;
    }

    public void cancel() {
        elected.cancel(true);
    }

    /** Ask a sample of the members at the same time, so that those that do not answer delay it once, then act on the answers */
    private <T> void ask(Function<Terminal, T> request,
                         Consumer<Map<Member, T>> then) {
        var answers = new HashMap<Member, T>();
        new SliceIterator<>("Anchor[%s]".formatted(params.member().getId()), params.member(),
                            params.context().bftSubset(params.digestAlgorithm().random()), comms, scheduler).atOnce().iterate(
        link -> params.member().equals(link.getMember()) ? null : request.apply(link), (reply, _, _, member) -> {
            synchronized (answers) {
                reply.ifPresent(answer -> answers.put(member, answer));
            }
            return !elected.isDone();
        }, () -> schedule(() -> {
            Map<Member, T> all;
            synchronized (answers) {
                all = Map.copyOf(answers);
            }
            then.accept(all);
        }), params.gossipDuration());
    }

    private void schedule(Runnable action) {
        scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(() -> {
            if (elected.isDone()) {
                return;
            }
            try {
                action.run();
            } catch (Throwable t) {
                log.error("Cannot elect an anchor on: {}", params.member().getId(), t);
                elected.completeExceptionally(new Bootstrapper.Unobtainable(t));
            }
        }, log)), params.gossipDuration().toNanos(), TimeUnit.NANOSECONDS);
    }

    private void vote() {
        if (++attempts > MAX_ATTEMPTS) {
            elected.completeExceptionally(
            new Bootstrapper.Unobtainable(
            "No agreement on a checkpoint after %s attempts. At most %s members showed the chain at once, and more than %s have to agree: the tolerance of a context of %s rings and %s members. The founders alone cannot let anybody in if there are no more of them than that".formatted(
            MAX_ATTEMPTS, shown, params.context().toleranceLevel(), params.context().getRingCount(),
            params.context().size())));
            return;
        }
        ask(link -> link.sync(LATEST_CHECKPOINT), answers -> count(answers.values()));
    }

    private void count(Collection<Initial> answers) {
        var threshold = params.context().toleranceLevel();
        var votes = new Votes(params.digestAlgorithm(), params.member().getId());
        var valid = answers.stream()
                           .filter(Initial::hasGenesis)
                           .filter(i -> params.isGenesis(i.getGenesis().getBlock()))
                           .filter(i -> genesis == null || genesis.hash.equals(
                           new HashedCertifiedBlock(params.digestAlgorithm(), i.getGenesis()).hash))
                           .toList();
        shown = Math.max(shown, valid.size());
        var origin = votes.electGenesis(valid, threshold);
        var checkpoint = origin == null ? null : votes.electCheckpoint(origin, valid, threshold);
        if (origin == null || checkpoint == null && valid.stream().anyMatch(Initial::hasCheckpoint)) {
            log.info("No checkpoint has more than: {} votes of: {} on: {}", threshold, valid.size(),
                     params.member().getId());
            schedule(this::vote);
            return;
        }
        climb(checkpoint == null ? origin : checkpoint.checkpoint(), new HashMap<>(), 1);
    }

    /**
     * Look above a block that is held for the highest one that is. The chain may grow all the while: the block elected
     * need not be the head, as the blocks after it come by gossip. It must not be one that the members have left behind,
     * since they collect the blocks between their checkpoints. So each member says, with the blocks it holds, which
     * checkpoint is its latest. If more members than can be faulty have one above the highest block found, the vote is
     * taken again.
     * <p>
     * The members are asked for the held block too, since one that has no chain, as when it is joining as well, also has
     * nothing above.
     *
     * @param answers what members with the chain have answered about this block so far
     */
    private void climb(HashedCertifiedBlock held, Map<Member, Holding> answers, int round) {
        var none = new BloomFilter.ULongBloomFilter(Entropy.nextBitsStreamLong(), WINDOW,
                                                    params.combine().falsePositiveRate());
        var top = held.height().add(WINDOW - 1);
        var fromHeld = BlockReplication.newBuilder()
                                       .setBlocksBff(none.toBff())
                                       .setFrom(top.longValue())
                                       .setTo(held.height().longValue())
                                       .build();
        // The checkpoint is asked for after the blocks, so that it shows if they were collected in the meantime
        ask(link -> {
            var blocks = link.fetchBlocks(fromHeld);
            return new Holding(blocks, link.sync(LATEST_CHECKPOINT));
        }, (Map<Member, Holding> latest) -> {
            latest.forEach((member, holding) -> {
                if (holding.blocks.getBlocksCount() > 0 || holding.isPast(held.height())) {
                    answers.put(member, holding);
                }
            });
            var highest = highestHeld(held.height(), answers).orElse(held);
            var threshold = params.context().toleranceLevel();
            if (answers.values().stream().filter(h -> h.isPast(highest.height())).count() > threshold) {
                log.info("The members have left height: {} behind on: {}", highest.height(), params.member().getId());
                schedule(this::vote);
            } else if (highest.height().equals(top)) {
                climb(highest, new HashMap<>(), 1);
            } else if (answers.size() < 2 * threshold + 1 && round < MAX_ROUNDS) {
                // Of 2t + 1 members, more than t are correct, and would have shown a block that all of them hold
                climb(held, answers, round + 1);
            } else if (answers.size() <= threshold) {
                elected.completeExceptionally(new Bootstrapper.Unobtainable(
                "Only %s members say what they hold from: %s".formatted(answers.size(), held.height())));
            } else {
                log.info("Elected anchor: {} height: {} on: {}", highest.hash, highest.height(),
                         params.member().getId());
                elected.complete(highest);
            }
        });
    }

    private Optional<HashedCertifiedBlock> highestHeld(ULong floor, Map<Member, Holding> answers) {
        var offered = new HashMap<Digest, HashedCertifiedBlock>();
        var holders = new HashMap<Digest, Set<Member>>();
        answers.forEach((member, holding) -> holding.blocks.getBlocksList().forEach(cb -> {
            var block = new HashedCertifiedBlock(params.digestAlgorithm(), cb);
            if (block.height().compareTo(floor) > 0 && block.height().compareTo(floor.add(WINDOW)) < 0) {
                offered.put(block.hash, block);
                holders.computeIfAbsent(block.hash, _ -> new HashSet<>()).add(member);
            }
        }));
        return offered.values()
                      .stream()
                      .filter(b -> holders.get(b.hash).size() > params.context().toleranceLevel())
                      .max(Comparator.comparing(HashedCertifiedBlock::height));
    }

    /** The blocks a member holds of those asked for, and its latest checkpoint */
    private record Holding(Blocks blocks, Initial latest) {
        private boolean isPast(ULong height) {
            return latest.hasCheckpoint()
            && ULong.valueOf(latest.getCheckpoint().getBlock().getHeader().getHeight()).compareTo(height) > 0;
        }
    }
}
