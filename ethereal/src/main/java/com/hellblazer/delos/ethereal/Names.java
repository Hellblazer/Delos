/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.utils.Entropy;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * The filter that names what a member has of one kind, votes or units, to those it gossips with. To make one takes a hash
 * of each name for each of the filter's bits, and a member gossips with all others in a round. So a filter is kept and
 * added to, and made anew once others were found to have something else as often as there are members: it can hide
 * something that this member lacks, and the next one, which has a seed of its own, does not hide the same.
 * <p>
 * Nearly all that a member has, the others have too. To find that out from a filter takes a hash of each name again, so
 * sums of the names of each level go with it, and what is of a level with the same sum is not looked for.
 * <p>
 * That is how it is for units. For votes, {@link Votes} has the sums, and says when to make the filter anew.
 *
 * @author hal.hildebrand
 */
class Names {
    /** Levels with a sum of their own. Those above share the sums of the first */
    static final int SUMS = 64;

    /** What a member has, and the level of the unit it is about */
    @FunctionalInterface
    interface Taker {
        void take(Digest name, int level);
    }

    private final Consumer<Taker>   all;
    private final IntSupplier       room;
    private final long[]            sums = new long[SUMS];
    private final int               uses;
    private       Biff              biff; // null if something was added since
    private       DigestBloomFilter filter;
    private       int               left; // to add before the filter hides more than it may
    private       int               used; // how often another had something else than the filter names

    /**
     * @param room - for how many names to make a filter now, at least as many as there are
     * @param all  - tells all names there are. Called by whoever asks for the filter
     * @param uses - how often another has something else before the filter is made anew
     */
    Names(IntSupplier room, Consumer<Taker> all, int uses) {
        this.room = room;
        this.all = all;
        this.uses = uses;
    }

    /** This member has something more. To be called after it is one of all, and not while another asks for the filter */
    synchronized void add(Digest name, int level) {
        if (filter == null) {
            return;
        }
        if (left-- <= 0) {
            forget();
            return;
        }
        filter.add(name);
        sums[level % SUMS] += name.getLongs()[0];
        biff = null;
    }

    synchronized void forget() {
        filter = null;
        biff = null;
    }

    synchronized Biff filter() {
        renew();
        if (biff == null) {
            biff = filter.toBff();
        }
        return biff;
    }

    /** The sum of each level, without those above the last that has any */
    synchronized List<Long> sums() {
        renew();
        return toSend(sums);
    }

    /** Without those above the last that has any */
    static List<Long> toSend(long[] sums) {
        var top = SUMS;
        while (top > 0 && sums[top - 1] == 0) {
            top--;
        }
        return Arrays.stream(sums, 0, top).boxed().toList();
    }

    /**
     * The levels at which a member with these sums has something else than this one, or all if there are no sums. Whoever
     * can choose names can have two sums be the same, so now and then an answer has to be given without sums. That counts as
     * something else, so the filter of this member is also replaced in the end when all sums are the same.
     */
    synchronized boolean[] differing(List<Long> others) {
        renew();
        final var differing = differing(sums, others);
        if (any(differing)) {
            used++;
        }
        if (used >= uses) {
            forget();
        }
        return differing;
    }

    /** The levels at which others have not the same sums as these, or all if there are none of others */
    static boolean[] differing(long[] sums, List<Long> others) {
        final var differing = new boolean[SUMS];
        for (int i = 0; i < SUMS; i++) {
            differing[i] = others.isEmpty() || sums[i] != (i < others.size() ? others.get(i) : 0);
        }
        return differing;
    }

    static boolean any(boolean[] levels) {
        for (boolean level : levels) {
            if (level) {
                return true;
            }
        }
        return false;
    }

    private void renew() {
        if (filter == null) {
            final var n = room.getAsInt();
            final var fresh = new DigestBloomFilter(Entropy.nextBitsStreamLong(), n, Adder.voteFpr(n));
            used = 0;
            left = n;
            Arrays.fill(sums, 0);
            all.accept((name, level) -> {
                fresh.add(name);
                sums[level % SUMS] += name.getLongs()[0];
                left--;
            });
            filter = fresh;
        }
    }
}
