/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package org.h2.util;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The clock of a replicated state machine: the height of the block and the count of transactions in it, which all members
 * have alike. As an {@link Instant}, a block is a second, and a transaction in it a microsecond, the precision that
 * CURRENT_TIMESTAMP has. It never goes back while the height grows by one with each block.
 * <p>
 * Both are in one atomic value, so that a reader never sees the count of one block with the height of another.
 *
 * @author hal.hildebrand
 */
public class BlockClock extends Clock {
    private static final long TXN_MASK   = 0xFFFFFFFFL;
    private static final long LAST_MICRO = 999_999L;

    /** the height in the upper 32 bits, the count of transactions in the lower ones */
    private final AtomicLong state;
    private final ZoneId     zoneId;

    public BlockClock() {
        this(ZoneOffset.UTC);
    }

    public BlockClock(ZoneId zoneId) {
        this(zoneId, new AtomicLong());
    }

    private BlockClock(ZoneId zoneId, AtomicLong state) {
        this.zoneId = zoneId;
        this.state = state;
    }

    @Override
    public ZoneId getZone() {
        return zoneId;
    }

    /** The next block starts, and has no transactions yet */
    public void incrementHeight() {
        state.updateAndGet(s -> ((s >>> 32) + 1) << 32);
    }

    /** The next transaction of the block starts */
    public void incrementTxn() {
        state.updateAndGet(s -> (s & TXN_MASK) == TXN_MASK ? s : s + 1);
    }

    /** The height and the count of transactions, read at once */
    public BlockTime blockTime() {
        long s = state.get();
        return new BlockTime(s >>> 32, s & TXN_MASK);
    }

    /** The time that SQL sees. Transactions after the first 999,999 of a block have the time of that one */
    @Override
    public Instant instant() {
        var time = blockTime();
        return Instant.ofEpochSecond(time.height(), Math.min(time.txn(), LAST_MICRO) * 1_000L);
    }

    public long getHeight() {
        return blockTime().height();
    }

    public long getTxn() {
        return blockTime().txn();
    }

    /** The same clock in another zone: it goes on with this one */
    @Override
    public Clock withZone(ZoneId zone) {
        return zoneId.equals(zone) ? this : new BlockClock(zone, state);
    }
}
