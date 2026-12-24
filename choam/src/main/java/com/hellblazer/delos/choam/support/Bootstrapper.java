/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.bloomFilters.BloomFilter.ULongBloomFilter;
import com.hellblazer.delos.choam.Committee;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * One attempt to synchronize a joining node from an anchor block.
 * <p>
 * An attempt either synchronizes, or fails with {@link Unobtainable}: nothing has been handed over, so the caller may
 * {@link #abandon()} it and try again from a later anchor. What fails after the state has been handed over, restoring
 * it or applying the blocks above it, is not an attempt's failure and is terminal.
 *
 * @author hal.hildebrand
 */
public class Bootstrapper {
    private static final Logger log = LoggerFactory.getLogger(Bootstrapper.class);
    private static final int    MAX_ANCHOR_ATTEMPTS      = 5;
    private static final int    MAX_VIEW_CHAIN_ATTEMPTS  = 5;
    private static final int    MAX_SAMPLE_ATTEMPTS      = 10;

    private final    HashedCertifiedBlock                      anchor;
    private final    CompletableFuture<Boolean>                anchorSynchronized    = new CompletableFuture<>();
    private final    CommonCommunications<Terminal, Concierge> comms;
    private final    Parameters                                params;
    private final    BlockStore                                store;
    private final    CompletableFuture<SynchronizedState>      sync                  = new CompletableFuture<>();
    private final    CompletableFuture<Boolean>                viewChainSynchronized = new CompletableFuture<>();
    private final    ScheduledExecutorService                  scheduler;
    private final    AtomicInteger                             sampleIndex           = new AtomicInteger();
    private final    AtomicInteger                             anchorAttempts        = new AtomicInteger(0);
    private final    AtomicInteger                             viewChainAttempts     = new AtomicInteger(0);
    private final    AtomicInteger                             sampleAttempts        = new AtomicInteger(0);
    /* Heights at which this attempt put a block, and what the store had there: null if nothing */
    private final    Map<ULong, HashedCertifiedBlock>          added                 = new HashMap<>();
    private          boolean                                   abandoned             = false;
    private          MVMap<Integer, byte[]>                    addedSegments;
    private volatile HashedCertifiedBlock                      checkpoint;
    private volatile CompletableFuture<CheckpointState>        assembling;
    private volatile CompletableFuture<CheckpointState>        checkpointAssembled;
    private volatile CheckpointState                           checkpointState;
    private volatile HashedCertifiedBlock                      checkpointView;
    private volatile HashedCertifiedBlock                      genesis;
    /* The state to hand over has been chosen, and no more votes are wanted */
    private volatile boolean                                   decided;

    public Bootstrapper(HashedCertifiedBlock anchor, Parameters params, BlockStore store,
                        CommonCommunications<Terminal, Concierge> bootstrapComm, ScheduledExecutorService scheduler) {
        this.anchor = anchor;
        this.params = params;
        this.store = store;
        this.comms = bootstrapComm;
        this.scheduler = scheduler;
        CertifiedBlock g = store.getCertifiedBlock(ULong.valueOf(0));
        keep(anchor);
        if (g != null) {
            genesis = new HashedCertifiedBlock(params.digestAlgorithm(), g);
            log.info("Restore using genesis: {} on: {}", genesis.hash, params.member().getId());
        } else {
            log.info("Restore using no prior state on: {}", params.member().getId());
        }
    }

    /** Whether the failure of an attempt is only that something could not be obtained */
    public static boolean isUnobtainable(Throwable t) {
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        return t instanceof Unobtainable;
    }

    /**
     * Stop this attempt and discard what it put into the store above the block the node has applied: the next attempt
     * starts from the store as this one found it. Heights the node has applied stay, whatever first put them there.
     *
     * @param applied the height of the node's head, or null if it has applied nothing
     */
    public void abandon(ULong applied) {
        sync.completeExceptionally(new CancellationException("Bootstrap abandoned"));
        var assembly = assembling;
        if (assembly != null) {
            assembly.cancel(false);
            synchronized (assembly) {
                // A reply being written when the assembly was cancelled has now been written, and no more will be
            }
        }
        synchronized (this) {
            abandoned = true;
            added.forEach((height, replaced) -> {
                if (above(height, applied)) {
                    store.remove(height);
                    if (replaced != null) {
                        store.put(replaced);
                    }
                }
            });
            added.clear();
            if (addedSegments != null) {
                if (above(checkpoint.height(), applied)) {
                    addedSegments.clear();
                }
                addedSegments = null;
            }
        }
    }

    private static boolean above(ULong height, ULong applied) {
        return applied == null || height.compareTo(applied) > 0;
    }

    public CompletableFuture<SynchronizedState> synchronize() {
        try {
            log.debug("Synchronizing from: {} previous: {} on: {}", anchor.hash, anchor.getPrevious(),
                      params.member().getId());
        } catch (RuntimeException e) {
            // Anyone can gossip such a block, and no chain can be followed down from it. Failed from the scheduler, since
            // the caller is still making the transition after which it can resynchronize
            var failure = new Unobtainable("Anchor: %s names no previous block".formatted(anchor.hash));
            scheduler.execute(() -> sync.completeExceptionally(failure));
            return sync;
        }
        scheduleSample();
        return sync;
    }

    private void anchor(AtomicReference<ULong> start, ULong end) {
        if (end.equals(ULong.valueOf(0)) && start.get().equals(ULong.valueOf(1))) {
            validateAnchor();
            return;
        }
        final var randomCut = params.digestAlgorithm().random();
        log.trace("Anchoring from: {} to: {} cut: {} on: {}", start.get(), end, randomCut, params.member().getId());

        var sample = params.context().bftSubset(randomCut);

        var iterator = new SliceIterator<>("Anchor[%s->%s:%s]".formatted(params.member().getId(), end, start.get()),
                                           params.member(), sample, comms, scheduler);
        iterator.iterate(link -> anchor(link, start, end),
                         (result, _, _, member) -> completeAnchor(result, end, start, member),
                         () -> scheduleAnchorCompletion(start, end), params.gossipDuration());
    }

    private Blocks anchor(Terminal link, AtomicReference<ULong> start, ULong end) {
        log.debug("Attempting Anchor completion ({} to {}) with: {} on: {}", start, end, link.getMember().getId(),
                  params.member().getId());
        long seed = Entropy.nextBitsStreamLong();
        BloomFilter<ULong> blocksBff = new BloomFilter.ULongBloomFilter(seed, params.bootstrap().maxViewBlocks() * 2,
                                                                        params.combine().falsePositiveRate());

        start.set(store.firstGap(start.get(), end));
        store.blocksFrom(start.get(), end, params.bootstrap().maxSyncBlocks()).forEachRemaining(blocksBff::add);
        BlockReplication replication = BlockReplication.newBuilder()
                                                       .setBlocksBff(blocksBff.toBff())
                                                       .setFrom(start.get().longValue())
                                                       .setTo(end.longValue())
                                                       .build();
        return link.fetchBlocks(replication);
    }

    /**
     * Store the blocks of the reply that continue the chain down from the anchor. A reply is the word of one member, so
     * a block is taken only if the block above it, already held, names it by hash. What it leaves out is asked for
     * again.
     */
    private void adoptAnchorChain(Blocks blocks, ULong end) {
        synchronized (this) {
            if (!abandoned) {
                linked(blocks, end);
            }
        }
    }

    private void linked(Blocks blocks, ULong end) {
        blocks.getBlocksList()
              .stream()
              .map(this::hashed)
              .filter(b -> b.height().compareTo(end) > 0 && b.height().compareTo(anchor.height()) < 0)
              .sorted(Comparator.<HashedCertifiedBlock, ULong>comparing(HashedBlock::height).reversed())
              .forEach(b -> {
                  var above = store.getBlock(b.height().add(1));
                  if (above != null && above.getPrevious().equals(b.hash)) {
                      keep(b);
                  } else {
                      log.debug("Ignoring block: {} height: {} not in the chain of anchor: {} on: {}", b.hash,
                                b.height(), anchor.hash, params.member().getId());
                  }
              });
    }

    /**
     * Store the blocks of the reply that continue the view chain down from the view of the checkpoint, by the same rule
     */
    private void adoptViewChain(Blocks blocks) {
        var offered = blocks.getBlocksList()
                            .stream()
                            .map(this::hashed)
                            .collect(Collectors.toMap(b -> b.hash, b -> b, (a, _) -> a));
        var above = checkpointView.block.getHeader();
        while (above.getLastReconfig() != 0) {
            HashedBlock below = store.getBlock(ULong.valueOf(above.getLastReconfig()));
            if (below == null) {
                var offer = offered.get(Digest.from(above.getLastReconfigHash()));
                if (offer == null) {
                    return;
                }
                keep(offer);
                below = offer;
            }
            above = below.block.getHeader();
        }
    }

    private void checkpointCompletion(int threshold, Offer elected) {
        checkpoint = elected.checkpoint;
        checkpointView = elected.view;
        // Stored before the state is assembled: the chain below the anchor ends on the checkpoint, and the view chain
        // starts from its view, and either may be complete before the state is. The votes elected the checkpoint, and
        // it names the view by hash, so neither depends on the state.
        keep(checkpoint);
        keep(checkpointView);
        assert !checkpoint.height().equals(ULong.valueOf(0)) : "Should not attempt when bootstrapping from genesis";
        var crown = HexBloom.from(checkpoint.block.getCheckpoint().getCrown());
        assert !crown.crowns().isEmpty() : "Crowns should not be empty";
        log.info("Assembling from checkpoint: {}:{} crown: {} last cp: {} on: {}", checkpoint.height(), checkpoint.hash,
                 crown.compactWrapped(), Digest.from(checkpoint.block.getHeader().getLastCheckpointHash()),
                 params.member().getId());
        var view = checkpointView.block;
        var joins = (view.hasGenesis() ? view.getGenesis().getInitialView() : view.getReconfigure()).getJoinsList();
        var committee = joins.stream()
                             .map(j -> j.getMember().getVm().getId())
                             .map(Digest::from)
                             .map(d -> params.context().getMember(d))
                             .filter(Objects::nonNull)
                             .toList();
        synchronized (this) {
            var segments = store.createCheckpoint(checkpoint.height());
            if (segments.isEmpty()) {
                addedSegments = segments;
            }
        }
        CheckpointAssembler assembler = new CheckpointAssembler(committee, params.gossipDuration(), checkpoint.height(),
                                                                checkpoint.block.getCheckpoint(), params.member(),
                                                                store, comms, params.context(),
                                                                params.combine().falsePositiveRate(),
                                                                params.digestAlgorithm());

        // assemble the checkpoint
        assembling = assembler.assemble(scheduler, params.gossipDuration());
        checkpointAssembled = assembling.thenAccept(cps -> {
            if (!cps.validate(crown, Digest.from(checkpoint.block.getHeader().getLastCheckpointHash()))) {
                throw new IllegalStateException("Cannot validate checkpoint: " + checkpoint.height());
            }
            // Validate checkpoint chain integrity to ensure blocks are complete
            store.validateCheckpointChain(checkpoint.height());
            log.info("Restored checkpoint: {} diadem: {} chain validated on: {}", checkpoint.height(),
                     crown.compactWrapped(), params.member().getId());
            checkpointState = cps;
        }).thenApply(_ -> checkpointState);
        checkpointAssembled.whenComplete((_, t) -> {
            if (t != null) {
                unobtainable(t);
            }
        });
        // reconstruct a chain to genesis
        var lastReconfig = ULong.valueOf(checkpointView.block.getHeader().getLastReconfig());
        var zero = ULong.valueOf(0);
        if (checkpointView.height().equals(zero) || lastReconfig.equals(zero)) {
            validateViewChain(); // there is nothing to fetch, but the link to genesis is still to be checked
        } else {
            scheduleViewChainCompletion(new AtomicReference<>(lastReconfig), zero);
        }
    }

    private boolean completeAnchor(Optional<Blocks> futureSailor, ULong end, AtomicReference<ULong> start,
                                   Member member) {
        if (sync.isDone() || anchorSynchronized.isDone()) {
            log.trace("Anchor synchronized isDone: {} anchor sync: {} on: {}", sync.isDone(),
                      anchorSynchronized.isDone(), params.member().getId());
            return false;
        }
        if (futureSailor.isEmpty()) {
            return true;
        }
        Blocks blocks = futureSailor.get();
        log.debug("Anchor chain completion reply ({} to {}) blocks: {} from: {} on: {}", start.get(), end,
                  blocks.getBlocksCount(), member.getId(), params.member().getId());
        try {
            adoptAnchorChain(blocks, end);
        } catch (RuntimeException e) {
            // the blocks held are those the anchor names, and one of them cannot be read
            sync.completeExceptionally(
            new Unobtainable("The chain below anchor: %s cannot be read".formatted(anchor.hash), e));
            return false;
        }
        // The block at the end, the checkpoint or genesis, was kept before the chain down to it was asked for
        if (store.firstGap(start.get(), end).equals(end)) {
            validateAnchor();
            return false;
        }
        return true;
    }

    private void completeViewChain(AtomicReference<ULong> start, ULong end) {
        var randomCut = params.digestAlgorithm().random();
        var sample = params.context().bftSubset(randomCut);

        var iterator = new SliceIterator<>("Sample[%s]".formatted(params.member().getId()), params.member(), sample,
                                           comms, scheduler);
        iterator.iterate(link -> completeViewChain(link, start, end),
                         (result, _, _, m) -> completeViewChain(result, start, end, m),
                         () -> scheduleViewChainCompletion(start, end), params.gossipDuration());
    }

    private boolean completeViewChain(Optional<Blocks> futureSailor, AtomicReference<ULong> start, ULong end,
                                      Member member) {
        if (sync.isDone() || viewChainSynchronized.isDone()) {
            log.trace("View chain synchronized isDone: {} sync: {} on: {}", sync.isDone(),
                      viewChainSynchronized.isDone(), params.member().getId());
            return false;
        }
        if (futureSailor.isEmpty()) {
            return true;
        }

        Blocks blocks = futureSailor.get();
        log.debug("View chain completion reply ({} to {}) from: {} on: {}", start.get(), end, member.getId(),
                  params.member().getId());
        adoptViewChain(blocks);
        if (store.completeFrom(start.get())) {
            validateViewChain();
            log.debug("View chain complete ({} to {}) from: {} on: {}", start.get(), end, member.getId(),
                      params.member().getId());
            return false;
        }
        return true;
    }

    private Blocks completeViewChain(Terminal link, AtomicReference<ULong> start, ULong end) {
        log.debug("Attempting view chain completion ({} to {}) with: {} on: {}", start.get(), end,
                  link.getMember().getId(), params.member().getId());
        long seed = Entropy.nextBitsStreamLong();
        ULongBloomFilter blocksBff = new BloomFilter.ULongBloomFilter(seed, params.bootstrap().maxViewBlocks() * 2,
                                                                      params.combine().falsePositiveRate());
        var lastViewChain = store.lastViewChainFrom(start.get());
        assert lastViewChain != null : "last view chain from: " + start.get() + " is null";
        start.set(lastViewChain);
        store.viewChainFrom(start.get(), end).forEachRemaining(blocksBff::add);
        BlockReplication replication = BlockReplication.newBuilder()
                                                       .setBlocksBff(blocksBff.toBff())
                                                       .setFrom(start.get().longValue())
                                                       .setTo(end.longValue())
                                                       .build();

        return link.fetchViewChain(replication);
    }

    private void computeGenesis(Map<Digest, Initial> votes) {
        try {
            resolve(votes);
        } catch (Throwable e) {
            log.error("Cannot resolve the sampled state on: {}", params.member().getId(), e);
            unobtainable(e);
        }
    }

    private void resolve(Map<Digest, Initial> votes) {
        log.info("Computing genesis with {} votes, required: {} on: {}", votes.size(),
                 params.context().toleranceLevel() + 1, params.member().getId());
        Map<Digest, Initial> valid = votes.entrySet()
                                          .stream()
                                          // Has a genesis
                                          .filter(e -> e.getValue().hasGenesis())
                                          // If restoring from known genesis...
                                          .filter(e -> genesis == null || genesis.hash.equals(
                                          hashed(e.getValue().getGenesis()).hash))
                                          .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        int threshold = params.context().toleranceLevel();
        // A stored genesis block names the chain, and says nothing of where it has reached
        if (genesis != null && valid.size() <= threshold) {
            log.info("No more than: {} votes on the state after genesis: {} on: {}", threshold, genesis.hash,
                     params.member().getId());
            scheduleSample();
            return;
        }
        var winner = genesis != null ? genesis : electGenesis(valid.values(), threshold);
        if (winner == null) {
            log.debug("No genesis winner on: {}", params.member().getId());
            scheduleSample();
            return;
        }
        var elected = electCheckpoint(winner, valid.values(), threshold);
        if (elected == null && valid.values().stream().anyMatch(Initial::hasCheckpoint)) {
            log.info("No checkpoint has more than: {} votes of: {} on: {}", threshold, valid.size(),
                     params.member().getId());
            scheduleSample();
            return;
        }
        genesis = winner;
        decided = true;
        log.info("Winner: {} checkpoint: {} on: {}", genesis.hash, elected == null ? null : elected.checkpoint.height(),
                 params.member().getId());
        keep(genesis);

        ULong anchorTo;
        // A checkpoint in the genesis view is restored like any other. The members have collected the blocks below it, so
        // the state cannot be replayed from genesis.
        boolean genesisBootstrap = elected == null || elected.checkpoint.height().equals(ULong.valueOf(0));
        if (!genesisBootstrap) {
            checkpointCompletion(threshold, elected);
            anchorTo = checkpoint.height();
        } else {
            anchorTo = ULong.valueOf(0);
        }

        anchor(new AtomicReference<>(anchor.height()), anchorTo);

        // Checkpoint must be assembled, view chain synchronized, and blocks spanning
        // the anchor block to the checkpoint must be filled
        CompletableFuture<Void> completion =
        !genesisBootstrap ? CompletableFuture.allOf(checkpointAssembled, viewChainSynchronized, anchorSynchronized)
                          : CompletableFuture.allOf(anchorSynchronized);

        if (genesisBootstrap) {
            log.info("Genesis bootstrapped on: {}", params.member().getId());
        } else {
            log.info("Checkpoint bootstrapped on: {}", params.member().getId());
        }

        completion.whenComplete((v, t) -> {
            if (t == null) {
                log.info("Synchronized to: {} from: {} last view: {} on: {}", genesis.hash,
                         checkpoint == null ? genesis.hash : checkpoint.hash,
                         checkpointView == null ? genesis.hash : checkpoint.hash, params.member().getId());
                sync.complete(new SynchronizedState(genesis, checkpointView, checkpoint, checkpointState));
            } else if (!sync.isDone()) {
                log.error("Failed synchronizing to: {} from: {} last view: {} on: {}", genesis.hash,
                          checkpoint == null ? genesis.hash : checkpoint.hash,
                          checkpointView == null ? genesis.hash : checkpoint.hash, params.member().getId(), t);
                unobtainable(t);
            }
        }).exceptionally(t -> {
            log.error("Failed synchronizing to: {} from: {} last view: {} on: {}", genesis.hash,
                      checkpoint == null ? genesis.hash : checkpoint.hash,
                      checkpointView == null ? genesis.hash : checkpoint.hash, params.member().getId(), t);
            unobtainable(t);
            return null;
        });
    }

    /**
     * End the attempt. Nothing has been handed over, so whatever went wrong, the node holds nothing it cannot discard
     * and the caller may try again from a later anchor.
     */
    private void unobtainable(Throwable t) {
        while (t instanceof CompletionException && t.getCause() != null) {
            t = t.getCause();
        }
        sync.completeExceptionally(t instanceof Unobtainable ? t : new Unobtainable(t));
    }

    private synchronized void keep(HashedCertifiedBlock block) {
        if (abandoned) {
            return;
        }
        if (!added.containsKey(block.height())) {
            var held = store.getCertifiedBlock(block.height());
            // the same block with other certifications counts as another, since the hash does not cover them
            if (held == null || !held.equals(block.certifiedBlock)) {
                added.put(block.height(), held == null ? null : hashed(held));
            }
        }
        store.put(block);
    }

    /**
     * The latest checkpoint that more voters vouch for than can be faulty, with its view. A voter vouches for the
     * checkpoint it offers and, since that block names its predecessor by hash, for the one before it. Voters that have
     * reached different checkpoints, one apart, therefore still agree on the earlier.
     */
    private Offer electCheckpoint(HashedCertifiedBlock genesis, Collection<Initial> votes, int threshold) {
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
        } catch (RuntimeException e) {
            log.warn("Ignoring offer of malformed checkpoint: {} on: {}", checkpoint.hash, params.member().getId(), e);
            return null;
        }
    }

    /** The genesis block most voters offer, if more offer it than can be faulty */
    private HashedCertifiedBlock electGenesis(Collection<Initial> votes, int threshold) {
        var offers = votes.stream().map(i -> hashed(i.getGenesis())).toList();
        var tally = offers.stream().collect(Collectors.groupingBy(g -> g.hash, Collectors.counting()));
        log.info("Tally: {} required: {} on: {}", tally, threshold + 1, params.member().getId());
        return offers.stream()
                     .filter(g -> tally.get(g.hash) > threshold)
                     .max(Comparator.comparing(g -> tally.get(g.hash)))
                     .orElse(null);
    }

    private HashedCertifiedBlock hashed(CertifiedBlock block) {
        return new HashedCertifiedBlock(params.digestAlgorithm(), block);
    }

    private void sample() {
        if (sync.isDone() || decided) {
            log.trace("Synchronization isDone: {} decided: {} on: {}", sync.isDone(), decided, params.member().getId());
            return;
        }
        HashMap<Digest, Initial> votes = new HashMap<>();
        Synchronize s = Synchronize.newBuilder().setHeight(anchor.height().longValue()).build();
        var si = sampleIndex.getAndIncrement();
        var member = params.context().getMember(si, Entropy.nextBitsStreamInt(params.context().getRingCount()));
        if (member == null) {
            log.warn("No members: {} to sample on: {}", params.context().size(), params.member().getId());
            computeGenesis(votes);
            return;
        }
        var randomCut = member.getId();
        log.info("Random cut: {} on: {}", randomCut, params.member().getId());

        var sample = params.context().bftSubset(randomCut);

        var iterator = new SliceIterator<>("Sample[%s]".formatted(params.member().getId()), params.member(), sample,
                                           comms, scheduler);
        iterator.iterate(link -> synchronize(s, link), (result, _, _, m) -> synchronize(result, votes, m),
                         () -> computeGenesis(votes), params.gossipDuration());
    }

    private void scheduleAnchorCompletion(AtomicReference<ULong> start, ULong anchorTo) {
        if (sync.isDone()) {
            return;
        }
        int attempts = anchorAttempts.incrementAndGet();
        if (attempts > MAX_ANCHOR_ATTEMPTS) {
            log.error("Anchor completion exceeded max attempts: {} on: {}", attempts, params.member().getId());
            var failure = new Unobtainable("Anchor completion failed after " + attempts + " attempts");
            sync.completeExceptionally(failure);
            anchorSynchronized.completeExceptionally(failure);
            return;
        }
        if (attempts == MAX_ANCHOR_ATTEMPTS) {
            log.warn("Anchor completion at max attempts ({}/{}), final retry on: {}", attempts, MAX_ANCHOR_ATTEMPTS, params.member().getId());
        } else if (attempts > MAX_ANCHOR_ATTEMPTS / 2) {
            log.warn("Anchor completion attempt {}/{} on: {}", attempts, MAX_ANCHOR_ATTEMPTS, params.member().getId());
        } else {
            log.info("Scheduling Anchor completion ({} to {}) attempt {}/{} duration: {} on: {}", start, anchorTo, attempts, MAX_ANCHOR_ATTEMPTS,
                     params.gossipDuration(), params.member().getId());
        }
        scheduler.schedule(() -> Thread.ofVirtual().start(Utils.wrapped(() -> {
            try {
                anchor(start, anchorTo);
            } catch (Throwable e) {
                log.error("Cannot execute anchor on: {}", params.member().getId(), e);
                unobtainable(e);
            }
        }, log)), params.gossipDuration().toNanos(), TimeUnit.NANOSECONDS);
    }

    private void scheduleSample() {
        if (sync.isDone()) {
            return;
        }
        int attempts = sampleAttempts.incrementAndGet();
        if (attempts > MAX_SAMPLE_ATTEMPTS) {
            log.error("Sample state exceeded max attempts: {} on: {}", attempts, params.member().getId());
            sync.completeExceptionally(new Unobtainable("Bootstrap sampling failed after " + attempts + " attempts"));
            return;
        }
        if (attempts == MAX_SAMPLE_ATTEMPTS) {
            log.warn("Sample state at max attempts ({}/{}), final retry on: {}", attempts, MAX_SAMPLE_ATTEMPTS, params.member().getId());
        } else if (attempts > MAX_SAMPLE_ATTEMPTS / 2) {
            log.warn("Sample state attempt {}/{} on: {}", attempts, MAX_SAMPLE_ATTEMPTS, params.member().getId());
        } else {
            log.info("Scheduling state sample attempt {}/{} on: {}", attempts, MAX_SAMPLE_ATTEMPTS, params.member().getId());
        }
        scheduler.schedule(() -> Thread.ofVirtual().start(Utils.wrapped(() -> {
            if (sync.isDone() || decided) {
                log.trace("Synchronization isDone: {} decided: {} on: {}", sync.isDone(), decided,
                          params.member().getId());
                return;
            }
            try {
                sample();
            } catch (Throwable e) {
                log.error("Unable to sample sync state on: {}", params.member().getId(), e);
                unobtainable(e);
            }
        }, log)), params.gossipDuration().toNanos(), TimeUnit.NANOSECONDS);
    }

    private void scheduleViewChainCompletion(AtomicReference<ULong> start, ULong to) {
        assert !start.get().equals(to) : "Should not schedule view chain completion on an empty interval: ["
        + start.get() + ":" + to + "]";
        if (sync.isDone()) {
            log.trace("View chain complete on: {}", params.member().getId());
            return;
        }
        int attempts = viewChainAttempts.incrementAndGet();
        if (attempts > MAX_VIEW_CHAIN_ATTEMPTS) {
            log.error("View chain completion exceeded max attempts: {} on: {}", attempts, params.member().getId());
            var failure = new Unobtainable("View chain completion failed after " + attempts + " attempts");
            sync.completeExceptionally(failure);
            viewChainSynchronized.completeExceptionally(failure);
            return;
        }
        if (attempts == MAX_VIEW_CHAIN_ATTEMPTS) {
            log.warn("View chain completion at max attempts ({}/{}), final retry on: {}", attempts, MAX_VIEW_CHAIN_ATTEMPTS, params.member().getId());
        } else if (attempts > MAX_VIEW_CHAIN_ATTEMPTS / 2) {
            log.warn("View chain completion attempt {}/{} on: {}", attempts, MAX_VIEW_CHAIN_ATTEMPTS, params.member().getId());
        } else {
            log.info("Scheduling view chain completion ({} to {}) attempt {}/{} duration: {} on: {}", start, to, attempts, MAX_VIEW_CHAIN_ATTEMPTS, params.gossipDuration(),
                     params.member().getId());
        }
        scheduler.schedule(() -> Thread.ofVirtual().start(Utils.wrapped(() -> {
            try {
                completeViewChain(start, to);
            } catch (Throwable e) {
                log.error("Cannot execute completeViewChain on: {}", params.member().getId(), e);
                unobtainable(e);
            }
        }, log)), params.gossipDuration().toNanos(), TimeUnit.NANOSECONDS);
    }

    private boolean synchronize(Optional<Initial> fs, HashMap<Digest, Initial> votes, Member member) {
        if (sync.isDone() || decided) {
            log.trace("Terminating synchronization early isDone: {} decided: {} cancelled: {} on: {}", sync.isDone(),
                      decided, member.getId(), params.member().getId());
            return false;
        }
        if (fs.isEmpty()) {
            log.trace("Empty synchronization response from: {} on: {}", member.getId(), params.member().getId());
            return true;
        }
        var vote = fs.get();
        if (vote.hasGenesis()) {
            HashedCertifiedBlock gen = new HashedCertifiedBlock(params.digestAlgorithm(), vote.getGenesis());
            if (!gen.height().equals(ULong.valueOf(0))) {
                log.error("Returned genesis: {} is not height 0 from: {} on: {}", gen.hash, member.getId(),
                          params.member().getId());
            }
            votes.put(member.getId(), vote);
            log.debug("Synchronization vote: {} count: {} from: {} recorded on: {}", gen.hash, votes.size(),
                      member.getId(), params.member().getId());
        }
        log.trace("Continuing, processed sync response from: {} on: {}", member.getId(), params.member().getId());
        return true;
    }

    private Initial synchronize(Synchronize s, Terminal link) {
        if (params.member().equals(link.getMember())) {
            return null;
        }
        log.debug("Attempting synchronization with: {} cardinality: {} on: {}", link.getMember().getId(),
                  params.context().size(), params.member().getId());
        return link.sync(s);
    }

    private void validateAnchor() {
        ULong to = checkpoint == null ? ULong.valueOf(0) : checkpoint.height();
        try {
            store.validate(anchor.height(), to);
            anchorSynchronized.complete(true);
            log.info("Anchor chain to checkpoint synchronized to: {} on: {}", to, params.member().getId());
        } catch (Throwable e) {
            log.error("Anchor chain from: {} to: {} does not validate on: {}", anchor.height(), to,
                      params.member().getId(), e);
            unobtainable(e);
            anchorSynchronized.completeExceptionally(e);
        }
    }

    private void validateViewChain() {
        if (!viewChainSynchronized.isDone()) {
            try {
                store.validateViewChain(checkpointView.height());
                validateCertifications();
                log.info("View chain synchronized on: {}", params.member().getId());
                viewChainSynchronized.complete(true);
            } catch (Throwable t) {
                log.error("View chain from: {} to: {} does not validate on: {}", checkpointView.height(), 0,
                          params.member().getId(), t);
                unobtainable(t);
                viewChainSynchronized.completeExceptionally(t);
            }
        }
    }

    /**
     * Verify that each view below the checkpoint's was installed by the committee of the view below it, and the
     * checkpoint by the committee of its view. The chain is hash linked down to the genesis block, whose hash the
     * members' votes established, so this leaves nothing on it to the word of those members.
     */
    private void validateCertifications() {
        var certified = checkpoint;
        var view = checkpointView;
        while (true) {
            validateCertification(certified, view);
            if (view.height().equals(ULong.valueOf(0))) {
                return;
            }
            certified = view;
            view = hashed(store.getCertifiedBlock(ULong.valueOf(view.block.getHeader().getLastReconfig())));
        }
    }

    /** As a committee member validates a block: more of the committee certified it than can be faulty */
    private void validateCertification(HashedCertifiedBlock block, HashedCertifiedBlock view) {
        var reconfigure = view.block.hasGenesis() ? view.block.getGenesis().getInitialView()
                                                  : view.block.getReconfigure();
        var validators = Committee.validatorsOf(reconfigure, params.context(), params.member().getId(), log);
        var metrics = params.metrics() == null ? BatchVerificationMetrics.NOOP
                                               : params.metrics().batchVerificationMetrics();
        var valid = new BatchVerificationHelper(BLSProvider.getDefault(), metrics).verifyCertifications(
        block.block.getHeader().toByteString().toByteArray(), block.certifiedBlock.getCertificationsList(), validators,
        params.member().getId());
        if (valid <= params.context().toleranceLevel()) {
            throw new IllegalStateException(
            "Block: %s height: %s has: %s certifications of the committee of view: %s".formatted(block.hash,
                                                                                               block.height(), valid,
                                                                                               view.height()));
        }
    }

    /** The checkpoint and view one member answers with, and the hash of the checkpoint before it */
    private record Offer(HashedCertifiedBlock checkpoint, HashedCertifiedBlock view, Digest preceding) {
        /** Whether this is a checkpoint block, offered with the view its header names */
        private boolean hasOwnView() {
            return checkpoint.block.hasCheckpoint() && view.hash.equals(
            Digest.from(checkpoint.block.getHeader().getLastReconfigHash()));
        }
    }

    public record SynchronizedState(HashedCertifiedBlock genesis, HashedCertifiedBlock lastView,
                                    HashedCertifiedBlock lastCheckpoint, CheckpointState checkpoint) {
    }

    /**
     * The attempt could not produce a state to hand over: something could not be obtained within its bounds, or what
     * was obtained did not validate. The anchor is unverified, as is each member's reply, so neither shows that the
     * node can never join.
     */
    public static class Unobtainable extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public Unobtainable(String message) {
            super(message);
        }

        public Unobtainable(String message, Throwable cause) {
            super(message, cause);
        }

        public Unobtainable(Throwable cause) {
            super(cause.getMessage(), cause);
        }
    }

    public static class GenesisNotResolved extends Exception {
        private static final long serialVersionUID = 1L;

    }
}
