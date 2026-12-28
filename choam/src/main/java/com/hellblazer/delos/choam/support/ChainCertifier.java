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
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.Bootstrapper.SynchronizedState;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Sees to it that every block a joining node is about to replay is certified by the committee of its view. The blocks
 * have been fetched and are linked by hash, from the anchor down to the checkpoint or to genesis. The hash of a block
 * does not cover its certifications, so any one member can have left them out, and any other can supply them.
 * <p>
 * This fails if no member has the certifications of some block. That is so when the anchor is a forgery, and the node
 * can then try another.
 *
 * @author hal.hildebrand
 */
public class ChainCertifier {
    private static final Logger log          = LoggerFactory.getLogger(ChainCertifier.class);
    /* Rounds of asking the members, with nothing gained, before giving up */
    private static final int    MAX_ATTEMPTS = 5;
    private static final int    MAX_RANGE    = 99;

    private final HashedCertifiedBlock                         anchor;
    private final Parameters                                   params;
    private final BlockStore                                   store;
    private final CommonCommunications<Terminal, Concierge>    comms;
    private final ScheduledExecutorService                     scheduler;
    private final Function<Reconfigure, Committee>             committees;
    private final ConcurrentSkipListMap<ULong, Uncertified>    lacking   = new ConcurrentSkipListMap<>();
    private final AtomicInteger                                attempts  = new AtomicInteger();
    private final CompletableFuture<Void>                      certified = new CompletableFuture<>();

    /**
     * @param anchor     the highest block to replay
     * @param committees the committee of the view a reconfiguration sets up
     */
    public ChainCertifier(HashedCertifiedBlock anchor, Parameters params, BlockStore store,
                          CommonCommunications<Terminal, Concierge> comms, ScheduledExecutorService scheduler,
                          Function<Reconfigure, Committee> committees) {
        this.anchor = anchor;
        this.params = params;
        this.store = store;
        this.comms = comms;
        this.scheduler = scheduler;
        this.committees = committees;
    }

    /**
     * @param state what the node has synchronized to
     * @return the state, once the store holds the certifications of every block up to the anchor
     */
    public CompletableFuture<SynchronizedState> certify(SynchronizedState state) {
        try {
            check(state);
        } catch (RuntimeException | AssertionError e) {
            // a view that no committee can be made of
            return CompletableFuture.failedFuture(
            new Bootstrapper.Unobtainable("Cannot check the certifications below anchor: %s".formatted(anchor.hash), e));
        }
        if (lacking.isEmpty()) {
            certified.complete(null);
        } else {
            log.warn("Asking for the certifications of: {} on: {}", lacking.keySet(), params.member().getId());
            fetch();
        }
        // as stored, with the certifications found
        return certified.thenApply(_ -> state.lastCheckpoint() == null
                                        ? new SynchronizedState(stored(ULong.valueOf(0)), state.lastView(), null, null)
                                        : new SynchronizedState(state.genesis(), stored(state.lastView().height()),
                                                                stored(state.lastCheckpoint().height()),
                                                                state.checkpoint()));
    }

    /** Ask no more, and store nothing more */
    public void cancel() {
        certified.cancel(true);
        synchronized (this) {
            // A reply being stored when this was cancelled has now been stored, and no more will be
        }
    }

    /** Find the blocks that are not certified. Each view change is certified by the committee before it. */
    private void check(SynchronizedState state) {
        Committee committee;
        ULong height;
        if (state.lastCheckpoint() == null) {
            var genesis = state.genesis();
            committee = committees.apply(genesis.block.getGenesis().getInitialView());
            // more members have it than can be faulty, and the certifications do not verify once the founders have left
            height = ULong.valueOf(1);
        } else {
            var view = state.lastView().block;
            committee = committees.apply(view.hasGenesis() ? view.getGenesis().getInitialView() : view.getReconfigure());
            height = state.lastCheckpoint().height().add(1);
            checkViews(state);
        }
        for (; height.compareTo(anchor.height()) <= 0; height = height.add(1)) {
            var next = stored(height);
            check(next, committee::validate);
            if (next.block.hasReconfigure()) {
                committee = committees.apply(next.block.getReconfigure());
            }
        }
    }

    /**
     * Find which of the checkpoint and the views below it are not certified: each view by the committee of the view below
     * it, and the checkpoint by that of its view. The chain is hash linked down to the genesis block, whose hash the
     * votes of the members established, so this leaves nothing on it to the word of those members.
     */
    private void checkViews(SynchronizedState state) {
        var certified = state.lastCheckpoint();
        var view = state.lastView();
        while (true) {
            var committee = committees.apply(
            view.block.hasGenesis() ? view.block.getGenesis().getInitialView() : view.block.getReconfigure());
            check(certified, committee::validate);
            if (view.height().equals(ULong.valueOf(0))) {
                return;
            }
            certified = view;
            view = stored(ULong.valueOf(view.block.getHeader().getLastReconfig()));
        }
    }

    private void check(HashedCertifiedBlock block, Predicate<HashedCertifiedBlock> validator) {
        var uncertified = new Uncertified(block, validator);
        if (!uncertified.isCertified(block)) {
            lacking.put(block.height(), uncertified);
        }
    }

    private void fetch() {
        if (certified.isDone()) {
            return;
        }
        var sample = params.context().bftSubset(params.digestAlgorithm().random());
        new SliceIterator<>("Certifications[%s]".formatted(params.member().getId()), params.member(), sample, comms,
                            scheduler).iterate(this::request, (reply, _, _, _) -> adopt(reply), this::retry,
                                               params.gossipDuration());
    }

    private Blocks request(Terminal link) {
        if (lacking.isEmpty()) {
            return null;
        }
        var from = lacking.lastKey();
        var to = lacking.firstKey();
        if (from.subtract(to).compareTo(ULong.valueOf(MAX_RANGE)) > 0) {
            to = from.subtract(MAX_RANGE); // views can be far apart, and a member looks through only so many heights
        }
        var have = new BloomFilter.ULongBloomFilter(Entropy.nextBitsStreamLong(), params.bootstrap().maxViewBlocks() * 2,
                                                    params.combine().falsePositiveRate());
        for (var height = to; height.compareTo(from) < 0; height = height.add(1)) {
            if (!lacking.containsKey(height)) {
                have.add(height);
            }
        }
        return link.fetchBlocks(BlockReplication.newBuilder()
                                                .setBlocksBff(have.toBff())
                                                .setFrom(from.longValue())
                                                .setTo(to.longValue())
                                                .build());
    }

    private boolean adopt(Optional<Blocks> reply) {
        RuntimeException failed = null;
        synchronized (this) {
            if (certified.isDone()) {
                return false;
            }
            try {
                store(reply);
            } catch (RuntimeException e) {
                failed = e;
            }
            if (failed == null && !lacking.isEmpty()) {
                return true;
            }
        }
        if (failed != null) {
            // nobody is asked after this, so nothing else would end the attempt
            certified.completeExceptionally(new Bootstrapper.Unobtainable(
            "The certifications below anchor: %s cannot be kept".formatted(anchor.hash), failed));
            return false;
        }
        log.info("Certified the chain to: {} height: {} on: {}", anchor.hash, anchor.height(), params.member().getId());
        // What depends on this runs here and takes the locks of its own, so none may be held
        certified.complete(null);
        return false;
    }

    private void store(Optional<Blocks> reply) {
        reply.ifPresent(blocks -> {
            var supplied = new LinkedHashMap<ULong, HashedCertifiedBlock>();
            blocks.getBlocksList().stream().map(this::hashed).forEach(block -> {
                var uncertified = lacking.get(block.height());
                if (uncertified != null && !supplied.containsKey(block.height()) && uncertified.block.hash.equals(
                block.hash) && uncertified.isCertified(block)) {
                    supplied.put(block.height(), block);
                }
            });
            if (!supplied.isEmpty()) {
                store.putAll(supplied.values());
                supplied.keySet().forEach(lacking::remove);
                attempts.set(0);
            }
        });
    }

    private void retry() {
        if (certified.isDone()) {
            return;
        }
        if (attempts.incrementAndGet() >= MAX_ATTEMPTS) {
            certified.completeExceptionally(new Bootstrapper.Unobtainable(
            "No member has the certifications of: %s below anchor: %s height: %s on: %s".formatted(lacking.keySet(),
                                                                                                   anchor.hash,
                                                                                                   anchor.height(),
                                                                                                   params.member()
                                                                                                         .getId())));
            return;
        }
        scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(this::fetch, log)),
                           params.gossipDuration().toNanos(), TimeUnit.NANOSECONDS);
    }

    private HashedCertifiedBlock stored(ULong height) {
        return hashed(store.getCertifiedBlock(height));
    }

    private HashedCertifiedBlock hashed(CertifiedBlock block) {
        return new HashedCertifiedBlock(params.digestAlgorithm(), block);
    }

    private record Uncertified(HashedCertifiedBlock block, Predicate<HashedCertifiedBlock> validator) {
        /** Whether this copy of the block is certified. A certification that does not parse is none. */
        private boolean isCertified(HashedCertifiedBlock copy) {
            try {
                return validator.test(copy);
            } catch (RuntimeException e) {
                log.debug("Malformed certifications of: {} height: {}", copy.hash, copy.height(), e);
                return false;
            }
        }
    }
}
