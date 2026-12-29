/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.proto.Biff;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * The votes of one kind that a member has in an epoch, found by the unit they are about.
 * <p>
 * An epoch can have thousands of levels, and a member has use for the votes of a few of them only: those for the units
 * that follow what it has output. So what two members have is compared there and nowhere else. What it costs them to
 * gossip then does not grow with the epoch, whatever votes for older units one of them has and the other lacks, as after
 * a restart.
 * <p>
 * Changed with the write lock of the Adder held, and read with its read lock.
 *
 * @author hal.hildebrand
 */
class Votes<V> {
    /**
     * How many times as many heights as a member takes votes for are named by a new filter. Votes that were pushed can be
     * for units further on, and would be sent again if they were not named once the member gets there
     */
    private static final int AHEAD = 5;

    /** An id has 16 bits for it */
    private static final int MAX_HEIGHT = 0xffff;

    private final BoundedLRUCache<Digest, V>  all;
    private final Map<Long, Map<Digest, V>>   byUnit = new HashMap<>();
    private final int                         epoch;
    private final Names                       names;
    private final short                       nProc;
    private final ToLongFunction<V>           unit;
    private final int                         window;
    private       int                         told; // how often the filter was given to another

    /**
     * @param epoch  - of all votes
     * @param window - for how many heights of each creator a member has use for votes
     * @param size   - how many votes to keep, besides those always kept
     * @param unit   - the id of the unit that a vote is about
     * @param kept   - whether to keep a vote always
     * @param output - of each creator, how many units this member has output now
     */
    Votes(int epoch, Config conf, int window, int size, ToLongFunction<V> unit, Predicate<V> kept,
          Supplier<List<Integer>> output) {
        this.epoch = epoch;
        this.nProc = conf.nProc();
        this.window = window;
        this.unit = unit;
        this.all = new BoundedLRUCache<>(size, kept, this::gone);
        this.names = new Names(() -> {
            final var count = new int[1];
            each(output.get(), AHEAD * window, (_, _) -> count[0]++);
            // what there is of the units in the making, and no more than there was room for when all votes were named
            final var usual = Math.min(2L * window * nProc * nProc, 4L * conf.epochLength() * nProc);
            return (int) Math.max(usual, 2L * count[0]);
        }, taker -> each(output.get(), AHEAD * window, (name, _) -> taker.take(name, 0)), nProc);
    }

    /** All votes, by name. One that is put here is not found by its unit, nor told of, before it is added */
    Map<Digest, V> all() {
        return all;
    }

    void add(Digest name) {
        final var vote = all.containsKey(name) ? all.get(name) : null;
        if (vote == null) {
            return; // had to go at once
        }
        byUnit.computeIfAbsent(unit.applyAsLong(vote), _ -> new HashMap<>()).put(name, vote);
        names.add(name, 0);
    }

    void clear() {
        all.clear();
        byUnit.clear();
        names.forget();
    }

    /**
     * The filter that names what this member has. It may leave out votes for units it has output. As it can hide something
     * that this member lacks, all others get one of another seed next time.
     */
    synchronized Biff filter() {
        if (told++ >= nProc) {
            names.forget();
            told = 1;
        }
        return names.filter();
    }

    /** Of each level, the sum of the names of the votes that a member which has output this has use for */
    long[] sums(List<Integer> output) {
        final var sums = new long[Names.SUMS];
        each(output, window, (name, vote) -> sums[levelOf(vote)] += name.getLongs()[0]);
        return sums;
    }

    /**
     * The votes that a member has use for and may lack.
     *
     * @param output - of each creator, how many units the member has output, or what a faulty one says it has. None if it
     *               does not say
     * @param sums   - what the member has of these votes
     */
    void differing(List<Integer> output, List<Long> sums, BiConsumer<Digest, V> work) {
        final var differing = Names.differing(sums(output), sums);
        if (Names.any(differing)) {
            each(output, window, (name, vote) -> {
                if (differing[levelOf(vote)]) {
                    work.accept(name, vote);
                }
            });
        }
    }

    private int levelOf(V vote) {
        return PreUnit.decode(unit.applyAsLong(vote)).height() % Names.SUMS;
    }

    /** Each vote for the units that follow what is output, that many of each creator */
    private void each(List<Integer> output, int heights, BiConsumer<Digest, V> work) {
        for (short creator = 0; creator < nProc; creator++) {
            final long next = creator < output.size() ? output.get(creator) : 0;
            for (long height = Math.max(0, next); height < next + heights && height <= MAX_HEIGHT; height++) {
                final var votes = byUnit.get(PreUnit.id((int) height, creator, epoch));
                if (votes != null) {
                    votes.forEach(work);
                }
            }
        }
    }

    private void gone(Digest name, V vote) {
        byUnit.computeIfPresent(unit.applyAsLong(vote), (_, votes) -> {
            votes.remove(name);
            return votes.isEmpty() ? null : votes;
        });
    }
}
