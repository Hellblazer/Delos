/*
 * Copyright (c) 2020, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnsafeByteOperations;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.CheckpointReplication;
import com.hellblazer.delos.choam.proto.CheckpointSegments;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

/**
 * Gathers the segments of a checkpoint from the members of its view. A segment is taken if the crown of the checkpoint may
 * have it, which a member can bring about for a segment of its own making. That shows once all are there. They are then
 * discarded, and gathered again from one member at a time, until one has supplied all of them.
 *
 * @author hal.hildebrand
 */
public class CheckpointAssembler {
    /* Consecutive rounds of the committee without a new segment before the assembly is given up */
    private static final int    MAX_STALLED_ROUNDS = 10;
    private static final Logger log                = LoggerFactory.getLogger(CheckpointAssembler.class);

    final CompletableFuture<CheckpointState>                assembled = new CompletableFuture<>();
    private final Checkpoint                                checkpoint;
    private final CommonCommunications<Terminal, Concierge> comms;
    private final Context<Member>                           context;
    private final DigestAlgorithm                           digestAlgorithm;
    private final double                                    fpr;
    private final Duration                                  frequency;
    private final ULong                                     height;
    private final SigningMember                             member;
    private final MVMap<Integer, byte[]>                    state;
    private final HexBloom                                  diadem;
    private final List<Member>                              committee;
    private final AtomicInteger                             stalledRounds = new AtomicInteger();
    private final Digest                                    initial;
    /* Those who may yet supply all segments, once segments of several did not make up the checkpoint */
    private final Deque<Member>                             suppliers     = new ArrayDeque<>();
    /* The only one to take segments from, or null for any */
    private volatile Member                                 supplier;
    private volatile int                                    assembledSegments;

    /**
     * @param initial the hash of the checkpoint before this one, from which the crown starts
     */
    public CheckpointAssembler(List<Member> committee, Duration frequency, ULong height, Checkpoint checkpoint,
                               Digest initial, SigningMember member, BlockStore store, CommonCommunications<Terminal, Concierge> comms,
                               Context<Member> context, double falsePositiveRate, DigestAlgorithm digestAlgorithm) {
        this.committee = new ArrayList<>(committee);
        committee.stream().filter(m -> !m.equals(member)).forEach(suppliers::add);
        this.initial = initial;
        this.height = height;
        this.member = member;
        this.checkpoint = checkpoint;
        this.comms = comms;
        this.context = context;
        this.fpr = falsePositiveRate;
        this.digestAlgorithm = digestAlgorithm;
        this.frequency = frequency;
        state = store.createCheckpoint(height);
        diadem = HexBloom.from(checkpoint.getCrown());
        // of an earlier attempt, that may have been for another checkpoint of this height
        new ArrayList<>(state.keySet()).stream()
                                       .filter(i -> !accepts(i, UnsafeByteOperations.unsafeWrap(state.get(i))))
                                       .forEach(state::remove);
        assembledSegments = state.size();
    }

    public CompletableFuture<CheckpointState> assemble(ScheduledExecutorService scheduler, Duration duration) {
        var stored = new CheckpointState(checkpoint, state);
        if (state.size() == checkpoint.getCount()) {
            if (stored.validate(diadem, initial)) {
                assembled(stored);
                return assembled;
            }
            state.clear();
            assembledSegments = 0;
        }
        gossip(scheduler, duration);
        return assembled;
    }

    /** Whether the checkpoint may have this segment. The crown can be wrong when it says so, but not when it does not */
    private boolean accepts(int index, ByteString segment) {
        return index >= 0 && index < checkpoint.getCount() && diadem.contains(
        CheckpointState.hashOf(digestAlgorithm, index, segment));
    }

    private void assembled(CheckpointState cs) {
        log.info("Assembled checkpoint: {} segments: {} crown: {} on: {}", height, checkpoint.getCount(),
                 diadem.compactWrapped(), member.getId());
        assembled.complete(cs);
    }

    private CheckpointReplication buildRequest() {
        long seed = Entropy.nextBitsStreamLong();
        BloomFilter<Integer> segmentsBff = new BloomFilter.IntBloomFilter(seed, checkpoint.getCount(), fpr);
        IntStream.range(0, checkpoint.getCount()).filter(i -> state.containsKey(i)).forEach(i -> {
            segmentsBff.add(i);
        });
        return CheckpointReplication.newBuilder()
                                    .setCheckpoint(height.longValue())
                                    .setCheckpointSegments(segmentsBff.toBff())
                                    .build();
    }

    private boolean gossip(Optional<CheckpointSegments> futureSailor, Member from) {
        if (futureSailor.isEmpty()) {
            return true;
        }
        if (process(futureSailor.get(), from)) {
            CheckpointState cs = new CheckpointState(checkpoint, state);
            assembled(cs);
            return false;
        }
        return true;
    }

    private void gossip(ScheduledExecutorService scheduler, Duration duration) {
        if (assembled.isDone()) {
            return;
        }
        log.info("Assembly of checkpoint: {} segments: {} crown: {} on: {}", height, checkpoint.getCount(),
                 diadem.compactWrapped(), member.getId());

        var ringer = new SliceIterator<>("Assembly[%s:%s]".formatted(diadem.compactWrapped(), member.getId()), member,
                                         committee, comms, scheduler);
        ringer.iterate((link) -> {
            log.debug("Requesting Seeding from: {} on: {}", link.getMember().getId(), member.getId());
            return gossip(link);
        }, (result, _, _, from) -> gossip(result, from), () -> {
            if (!assembled.isDone() && progressing()) {
                scheduler.schedule(
                () -> Threads.start(scheduler, Utils.wrapped(() -> gossip(scheduler, duration), log)),
                duration.toMillis(), TimeUnit.MILLISECONDS);
            }
        }, duration);

    }

    private CheckpointSegments gossip(Terminal link) {
        if (member.equals(link.getMember())) {
            log.trace("Ignoring loopback checkpoint assembly gossip on: {}", link.getMember(), member.getId());
            return null;
        }
        var only = supplier;
        if (only != null && !only.equals(link.getMember())) {
            return null;
        }
        log.debug("Checkpoint assembly gossip with: {} on: {}", link.getMember(), member.getId());
        return link.fetch(buildRequest());
    }

    /** Complete the assembly exceptionally once the committee has stopped supplying segments */
    private boolean progressing() {
        var have = state.size();
        if (have > assembledSegments) {
            assembledSegments = have;
            stalledRounds.set(0);
            return true;
        }
        if (stalledRounds.incrementAndGet() < MAX_STALLED_ROUNDS) {
            return true;
        }
        synchronized (assembled) {
            if (supplier != null) {
                nextSupplier();
                return !assembled.isDone();
            }
        }
        assembled.completeExceptionally(new Bootstrapper.Unobtainable(
        "Checkpoint: %s assembled: %s of: %s segments, no more in %s rounds".formatted(height, have,
                                                                                        checkpoint.getCount(),
                                                                                        MAX_STALLED_ROUNDS)));
        return false;
    }

    /**
     * Write the segments of a reply into the store, unless the assembly is over. A reply may arrive after the assembly
     * was abandoned, when the store is no longer this attempt's to write. Held on the future so that whoever cancels it
     * can wait out a write in progress.
     *
     * @return true if the checkpoint is complete
     */
    boolean process(CheckpointSegments segments, Member from) {
        synchronized (assembled) {
            if (assembled.isDone() || (supplier != null && !supplier.equals(from))) {
                return false;
            }
            try {
                return add(segments);
            } catch (RuntimeException e) {
                // nobody is asked after this, so nothing else would end the assembly
                assembled.completeExceptionally(
                new Bootstrapper.Unobtainable("Checkpoint: %s cannot be kept".formatted(height), e));
                return false;
            }
        }
    }

    private boolean add(CheckpointSegments segments) {
        segments.getSegmentsList().forEach(segment -> {
            if (accepts(segment.getIndex(), segment.getBlock())) {
                state.computeIfAbsent(segment.getIndex(), i -> segment.getBlock().toByteArray());
            }
        });
        // Waits until it is written. Left to itself, H2 has several commits under way when segments come faster than the disk
        // takes them, and a store whose process is killed then may not open again
        state.getStore().commit();
        if (state.size() < checkpoint.getCount()) {
            return false;
        }
        if (new CheckpointState(checkpoint, state).validate(diadem, initial)) {
            return true;
        }
        log.warn("Checkpoint: {} has segments that are not of it, from: {} on: {}", height,
                 supplier == null ? "several" : supplier.getId(), member.getId());
        nextSupplier();
        return false;
    }

    /** Discard the segments, and take them from the next member that has not failed to supply all of them */
    private void nextSupplier() {
        state.clear();
        assembledSegments = 0;
        stalledRounds.set(0);
        supplier = suppliers.poll();
        if (supplier == null) {
            assembled.completeExceptionally(
            new Bootstrapper.Unobtainable("Checkpoint: %s, no member supplies all segments".formatted(height)));
        }
    }
}
