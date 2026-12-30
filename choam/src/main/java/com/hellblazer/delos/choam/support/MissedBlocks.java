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
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.BlockReplication;
import com.hellblazer.delos.choam.proto.Blocks;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Gets the blocks after the head from the other members, for a node that has state and has missed them. Members gossip a
 * block for a limited number of rounds, and a full queue refuses blocks, so a block missed does not come again by itself.
 * <p>
 * The blocks found do not wait in the pending queue, which others can fill. They are kept here, in order, until the
 * consumer of blocks takes them. It may store those that it has validated before it applies them. The consumer validates each as it does any
 * other, by the committee of the view it is then in. Before that, a reply is taken only if its first block follows the
 * head and is certified by the present committee, so a reply taken advances the head. When a later block of the reply
 * is refused, the rest is dropped and the members are asked again.
 * <p>
 * Members keep the blocks since their last checkpoint but one. A node that is further behind finds nothing here. When a
 * member says that it has dropped the block after the head, and none of those asked has it, all others are asked in one
 * round. If nobody has the block and more than can be faulty have dropped it, {@link #lowestKept()} tells so. A member
 * that is down may still have it, so the node goes on asking.
 *
 * @author hal.hildebrand
 */
public class MissedBlocks {
    /** As many as a member looks through for one request */
    static final         int      MAX_WINDOW = 100;
    private static final Duration MAX_DELAY  = Duration.ofSeconds(10);
    /** How long a round has before {@link #askInContact()} begins another, the first time for a block. Doubles each time */
    private static final Duration PATIENCE = Duration.ofSeconds(1);
    /** Between a block refused and the next question, so that members are not asked without pause */
    private static final Duration REFUSED_DELAY = Duration.ofMillis(500);
    private static final Logger   log        = LoggerFactory.getLogger(MissedBlocks.class);

    private final Parameters                                params;
    private final Supplier<Context<Member>>                 members;
    private final Supplier<HashedCertifiedBlock>            head;
    private final Supplier<Committee>                       committee;
    private final CommonCommunications<Terminal, Concierge> comm;
    private final ScheduledExecutorService                  scheduler;
    private final BooleanSupplier                           running;
    private final Runnable                                  otherChain;
    private final Deque<HashedCertifiedBlock>               found  = new ArrayDeque<>();
    private       Digest                                    offered; // the block last given to the consumer
    private       ULong                                     missing; // the height this node is to get past, or null
    private       boolean                                   asking;
    private       boolean                                   outdated; // the round under way began before the last ask()
    private       boolean                                   quiet; // asking for no other reason than being idle
    private       int                                       emptyRounds; // since the head was at the height missing
    private       ScheduledFuture<?>                        retry;
    private       int                                       window = MAX_WINDOW;
    private       ULong                                     resuming; // the height of the view that is to be passed, or null
    private       ULong                                     foundTo; // the height of the last block found
    private       boolean                                   told; // that the members are on another chain
    private       Digest                                    apartFrom;
    private final Map<Digest, ULong>                        dropped = new HashMap<>(); // who, in the present round, and the lowest kept
    private       boolean                                   everyone; // whether the present round asks all others
    private       int                                       tolerance; // of the members asked in the present round
    private       Behind                                    behind;
    private       int                                       round; // the last one begun. What came of those before it does not count
    private       long                                      begun; // when, by System.nanoTime()
    private       ULong                                     hurriedFor; // the height of the head at the last askInContact()
    private       int                                       hurried; // how many rounds it has begun for that
    private final Set<Digest>                               apart  = new HashSet<>(); // see adopt(Terminal, Blocks)

    /**
     * @param members   those to ask, by the newest membership this node knows
     * @param head      the last block applied
     * @param committee the committee which validates the block after it
     * @param running   whether this node has been started, and not stopped
     * @param otherChain what to do when the members are on another chain than this node
     */
    public MissedBlocks(Parameters params, Supplier<Context<Member>> members, Supplier<HashedCertifiedBlock> head,
                        Supplier<Committee> committee,
                        CommonCommunications<Terminal, Concierge> comm, ScheduledExecutorService scheduler,
                        BooleanSupplier running, Runnable otherChain) {
        this.params = params;
        this.members = members;
        this.head = head;
        this.committee = committee;
        this.comm = comm;
        this.scheduler = scheduler;
        this.running = running;
        this.otherChain = otherChain;
    }

    /**
     * Ask the members for the blocks after the head, until it has advanced and they have no more. Does nothing if that is
     * under way for this head, or if this node has no state. If they have only been asked because this node was idle, it
     * begins anew. If this node falls behind again it is for its next stall to ask.
     */
    public synchronized void ask() {
        var height = head.get().height();
        if (height == null || (height.equals(missing) && !quiet)) {
            return;
        }
        quiet = false; // what was asked while idle does not count: there may have been no later block then
        outdated = asking;
        log.info("Asking for the blocks after: {} on: {}", height, params.member().getId());
        askAfter(height);
    }

    /**
     * As {@link #ask()}, for a node with no sign that it is behind. It can have been out of contact for as long as the
     * members gossiped a block. The members are asked less and less often, down to once in {@link #MAX_DELAY}.
     */
    public synchronized void askWhileIdle() {
        var height = head.get().height();
        if (height == null || height.equals(missing)) {
            return;
        }
        quiet = true;
        log.debug("Idle, asking for the blocks after: {} on: {}", height, params.member().getId());
        askAfter(height);
    }

    /**
     * As {@link #ask()}, for a node that holds blocks above the one it lacks. It is in contact with somebody who sent them,
     * which it may not have been when it last asked: the members it called while it was cut off can take as long as a call
     * lasts not to answer, or longer, as the connection has to recover. So this does not wait for a round under way but
     * begins another, and asks those sampled at once, so that one that cannot be reached does not keep the others from
     * answering. It does so again if none has the block, after a time that doubles, as anybody can send a block for which
     * there are none below.
     */
    public synchronized void askInContact() {
        var height = head.get().height();
        if (height == null || !found.isEmpty()) {
            return;
        }
        if (!height.equals(hurriedFor)) {
            hurriedFor = height;
            hurried = 0;
        }
        var patience = hurried == 0 ? 0 : PATIENCE.toNanos() << Math.min(hurried - 1, 10);
        if (hurried > 0 && System.nanoTime() - begun < patience) {
            return;
        }
        hurried++;
        log.debug("Later blocks came, asking for those after: {} on: {}", height, params.member().getId());
        asking = false;
        outdated = false;
        if (!height.equals(missing)) {
            missing = height;
            emptyRounds = 0;
            window = MAX_WINDOW;
        }
        quiet = false;
        round(true);
    }

    private void askAfter(ULong height) {
        missing = height;
        emptyRounds = 0;
        window = MAX_WINDOW;
        round();
    }

    /**
     * This node goes on from its store. The members can have stopped at different blocks, and start at different times, so
     * the one that has the next block may be the last to start. As long as too few are at the same block to make another,
     * nothing tells this node that it is behind. So ask until there is a new view that was not found here. A block that is
     * no new view does not do: it may come from the records of a member, without a quorum to make the next.
     */
    public synchronized void resume() {
        if (head.get().height() != null) {
            resuming = viewOf(head.get());
        }
        ask();
    }

    /** @return whether the members have been asked for the block after this height, and those sampled did not have it */
    public synchronized boolean cameUpEmpty(ULong height) {
        return height.equals(missing) && emptyRounds > 0 && found.isEmpty();
    }

    /**
     * For the consumer of blocks.
     *
     * @return the block after the head if it has been found, or null. Each is answered once: one that did not advance the
     * head was refused, and what was found with it is dropped.
     */
    public synchronized HashedCertifiedBlock next() {
        if (found.isEmpty()) {
            return null;
        }
        var height = head.get().height();
        while (!found.isEmpty() && found.peek().height().compareTo(height) <= 0) {
            found.poll();
        }
        var next = found.peek();
        if (next != null && !next.hash.equals(offered)) {
            offered = next.hash;
            return next;
        }
        if (next != null) {
            log.warn("Refused a block found: {} height: {} on: {}", next.hash, next.height(), params.member().getId());
            found.clear();
            missing = height; // this node is still behind
            quiet = false;
            emptyRounds = 0;
            askAgain(REFUSED_DELAY);
            return null;
        }
        round(); // there may be more
        return null;
    }

    /** @return the blocks found after this one, in order, if it is the one that {@link #next()} has given */
    public synchronized List<HashedCertifiedBlock> after(HashedCertifiedBlock block) {
        return found.peek() == block ? found.stream().skip(1).toList() : List.of();
    }

    private synchronized void round() {
        round(false);
    }

    private synchronized void round(boolean atOnce) {
        var height = head.get().height();
        if (asking || !found.isEmpty() || height == null || !running.getAsBoolean()) {
            return;
        }
        var self = params.member().getId();
        var present = members.get();
        everyone = !dropped.isEmpty() && !everyone;
        dropped.clear();
        tolerance = present.toleranceLevel();
        var sample = everyone ? present.allMembers().filter(m -> !self.equals(m.getId())).toList()
                              : present.bftSubset(params.digestAlgorithm().random(), m -> !self.equals(m.getId()));
        if (retry != null) {
            retry.cancel(false);
            retry = null;
        }
        if (sample.isEmpty()) {
            nothingFound(height); // others may come back
            return;
        }
        final var current = ++round;
        begun = System.nanoTime();
        asking = true;
        var request = BlockReplication.newBuilder()
                                      .setFrom(height.longValue() + (everyone ? 1 : window))
                                      .setTo(height.longValue() + 1)
                                      .setBlocksBff(new BloomFilter.ULongBloomFilter(0, 1, 0.1).toBff())
                                      .setLowestFirst(true) // the block after the head is of use without the rest
                                      .build();
        var slice = new SliceIterator<>("Missed blocks[%s]".formatted(self), params.member(), sample, comm, scheduler);
        if (everyone || atOnce) {
            slice.atOnce(); // one after another would take so long that those behind have the block by the end
        }
        slice.iterate(link -> link.fetchBlocks(request), (reply, _, link, _) -> !adopt(current, reply, link),
                      () -> nothingFound(current, height), params.gossipDuration());
    }

    /** @return whether the reply has the block after the head, or comes from a round that another has replaced */
    private synchronized boolean adopt(int asked, Optional<Blocks> reply, Terminal from) {
        if (asked != round) {
            return true;
        }
        try {
            reply.ifPresent(blocks -> adopt(from, blocks));
        } catch (Throwable t) {
            // whatever a member sends, the next one is asked
            log.debug("Invalid reply on: {}", params.member().getId(), t);
            found.clear();
        }
        if (found.isEmpty()) {
            reply.ifPresent(blocks -> {
                var kept = ULong.valueOf(blocks.getLowestKept());
                if (kept.compareTo(head.get().height().add(1)) > 0) {
                    dropped.put(from.getMember().getId(), kept);
                }
            });
            return false;
        }
        log.info("Found: {} blocks after: {} on: {}", found.size(), head.get().height(), params.member().getId());
        dropped.clear(); // somebody has it, so there is no need to ask all others
        asking = false;
        outdated = false;
        offered = null;
        window = Math.min(MAX_WINDOW, window * 2);
        return true;
    }

    /**
     * More members than can be faulty may have a block at the next height that does not follow the head. One of them is
     * correct then, and this node is on another chain.
     */
    private void adopt(Terminal from, Blocks blocks) {
        var last = head.get();
        var above = blocks.getBlocksList()
                          .stream()
                          .map(cb -> new HashedCertifiedBlock(params.digestAlgorithm(), cb))
                          .sorted(Comparator.comparing(HashedCertifiedBlock::height))
                          .toList();
        for (var block : above) {
            if (block.height().compareTo(last.height()) <= 0) {
                continue;
            }
            if (found.isEmpty() && block.height().equals(last.height().add(1)) && !last.hash.equals(
            block.getPrevious())) {
                apart(last, from.getMember().getId());
                return;
            }
            if (!block.height().equals(last.height().add(1)) || !last.hash.equals(block.getPrevious())
            || !HashedBlock.hasOwnBody(block.block, params.digestAlgorithm())) {
                return;
            }
            if (found.isEmpty()) {
                var validating = committee.get();
                if (validating == null || !validating.validate(block)) {
                    return;
                }
            }
            found.add(block);
            foundTo = block.height();
            last = block;
        }
    }

    /** The height of the view that the block after this one is of */
    private static ULong viewOf(HashedCertifiedBlock block) {
        return block.block.hasGenesis() || block.block.hasReconfigure() ? block.height() : ULong.valueOf(
        block.block.getHeader().getLastReconfig());
    }

    private void apart(HashedCertifiedBlock head, Digest member) {
        if (!head.hash.equals(apartFrom)) {
            apart.clear();
            apartFrom = head.hash;
        }
        apart.add(member);
        if (!told && apart.size() > members.get().toleranceLevel()) {
            told = true;
            log.error("The members: {} are on another chain than block: {} height: {} on: {}", apart, head.hash,
                      head.height(), params.member().getId());
            otherChain.run();
        }
    }

    private synchronized void nothingFound(int round, ULong asked) {
        if (round == this.round) {
            nothingFound(asked);
        }
    }

    /** None of the members sampled had the block after this height, or none answered */
    private synchronized void nothingFound(ULong asked) {
        asking = false;
        var began = outdated;
        outdated = false;
        var height = head.get().height();
        if (missing == null) {
            return;
        }
        if (height.compareTo(missing) > 0) {
            if (quiet) {
                log.debug("Went on from: {} to: {} on: {}", missing, height, params.member().getId());
            } else {
                log.info("Went on from: {} to: {} on: {}", missing, height, params.member().getId());
            }
            if (resuming != null && viewOf(head.get()).compareTo(resuming) > 0 && (foundTo == null
            || viewOf(head.get()).compareTo(foundTo) > 0)) {
                resuming = null;
            }
            if (resuming == null) {
                missing = null;
                return;
            }
            missing = height;
            quiet = false;
            emptyRounds = 0;
        }
        if (!height.equals(asked) || began) {
            round(); // this node has stalled since, perhaps at a later head. Nobody has been asked for the block after it
            return;
        }
        emptyRounds++;
        if (everyone && dropped.size() > tolerance) {
            isBehind(height);
        }
        // It may be that no member can answer with so many blocks in one message
        window = Math.max(1, window / 2);
        log.debug("No member asked has the block after: {} rounds: {} on: {}", height, emptyRounds,
                  params.member().getId());
        var delay = params.gossipDuration().multipliedBy(1L << Math.min(emptyRounds, 10));
        askAgain(delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay);
    }

    private void isBehind(ULong height) {
        // One of so many is correct, but which is not known: only a hint
        var kept = dropped.values().stream().sorted().skip(tolerance).findFirst().orElseThrow();
        if (behind == null || !behind.height.equals(height)) {
            log.error("Cannot go on from the store: the block after: {} is dropped by: {}, who keep those from: {} on: {}",
                      height, dropped.keySet(), kept, params.member().getId());
        }
        behind = new Behind(height, kept);
    }

    /**
     * @return about the lowest block after the head that others keep, if more of them than can be faulty have dropped the one
     * that this node needs and nobody asked with them had it. Empty again when the head has advanced
     */
    public synchronized Optional<ULong> lowestKept() {
        return behind != null && behind.height.equals(head.get().height()) ? Optional.of(behind.kept) : Optional.empty();
    }

    private void askAgain(Duration delay) {
        if (!running.getAsBoolean()) {
            return;
        }
        if (retry != null) {
            retry.cancel(false);
        }
        try {
            retry = scheduler.schedule(() -> round(false), delay.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped on: {}", params.member().getId());
        }
    }

    private record Behind(ULong height, ULong kept) {
    }
}
