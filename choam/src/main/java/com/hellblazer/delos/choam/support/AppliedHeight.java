/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import org.joou.ULong;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Up to which height a node needs no blocks from gossip, which it tells the others. It drops the blocks up to the last one
 * it has applied. Without this the others would send them all the same: members publish the same block with different
 * certifications, and gossip takes those for different ones.
 * <p>
 * In a group that has had no new block for a while, the committee publishes the last one again and again, for members that
 * are behind. These may be next to none of the committee, so the other members have to pass it on, and take it for that
 * reason though they have it.
 *
 * @author hal.hildebrand
 */
public class AppliedHeight implements Supplier<Long> {
    /** Without a new block for so long, the last one is taken again */
    static final Duration QUIET = Duration.ofSeconds(5);

    private final Supplier<HashedCertifiedBlock> head;
    private final AtomicReference<Applied>       last = new AtomicReference<>();
    private final LongSupplier                   nanoTime;

    public AppliedHeight(Supplier<HashedCertifiedBlock> head) {
        this(head, System::nanoTime);
    }

    AppliedHeight(Supplier<HashedCertifiedBlock> head, LongSupplier nanoTime) {
        this.head = head;
        this.nanoTime = nanoTime;
    }

    /** @return the height, or null if this node needs any block there is */
    @Override
    public Long get() {
        var block = head.get();
        if (block == null || block.height() == null) {
            return null;
        }
        var now = nanoTime.getAsLong();
        var height = block.height();
        var applied = last.updateAndGet(l -> l != null && l.height.equals(height) ? l : new Applied(height, now));
        if (now - applied.since < QUIET.toNanos()) {
            return height.longValue();
        }
        return height.equals(ULong.MIN) ? null : height.longValue() - 1;
    }

    /** @param since when this height was first seen */
    private record Applied(ULong height, long since) {
    }
}
