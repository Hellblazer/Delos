/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.MessageLite;
import com.hellblazer.delos.choam.proto.Assemblies;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.UnitData;
import com.hellblazer.delos.choam.proto.Validate;
import com.hellblazer.delos.ethereal.DataSource;
import com.hellblazer.delos.membership.Member;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collection;
import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * What a committee member puts into its units. An epoch has a fixed number of units that carry transactions, each up to
 * the most bytes and transactions allowed. What comes when they have all been made waits for the next epoch. No more than
 * fills the units of one epoch may wait: beyond that transactions are refused, and those who submit them slow down. The
 * last epoch that carries any takes what its own units have room for.
 *
 * @author hal.hildebrand
 */
public class TxDataSource implements DataSource {

    private final static Logger log = LoggerFactory.getLogger(TxDataSource.class);

    /**
     * The most bytes of transactions in one unit, whatever the parameters say: a unit, and the votes sent with it, have
     * to fit into one message, and gRPC refuses those over 4 MiB.
     */
    public static final  int MAX_BATCH_BYTES = 2 * 1024 * 1024;
    /** What a unit may hold besides its transactions: assemblies, validations, and what consensus adds to its data */
    private static final int UNIT_OVERHEAD   = 256 * 1024;
    /** The most of the assemblies, and of the validations, that go into one unit. The others wait for the next */
    private static final int SHARE           = 112 * 1024;

    private final Duration                   batchInterval;
    private final AtomicBoolean              draining    = new AtomicBoolean();
    private final int                        maxBatchByteSize;
    private final Member                     member;
    private final ChoamMetrics               metrics;
    private final BatchingQueue<Transaction> processing;
    private final BlockingQueue<Assemblies>  assemblies  = new LinkedBlockingQueue<>();
    private final BlockingQueue<Validate>    validations = new LinkedBlockingQueue<>();
    private final Queue<Transaction>         again       = new ConcurrentLinkedQueue<>();
    private final BooleanSupplier            busy;
    private volatile boolean                 refused; // a transaction, for which the next epoch or committee has room
    private volatile Runnable                wake; // null if members do not rest

    public TxDataSource(Member member, int maxElements, ChoamMetrics metrics, int maxBatchByteSize,
                        Duration batchInterval, int maxBatchCount) {
        this(member, maxElements, metrics, maxBatchByteSize, batchInterval, maxBatchCount, () -> false);
    }

    /**
     * @param busy - whether the member has reason to go on fast though nothing waits here. Tell {@link #wake} once it has
     */
    public TxDataSource(Member member, int maxElements, ChoamMetrics metrics, int maxBatchByteSize,
                        Duration batchInterval, int maxBatchCount, BooleanSupplier busy) {
        this.busy = busy;
        this.member = member;
        this.maxBatchByteSize = Math.min(maxBatchByteSize, MAX_BATCH_BYTES);
        this.batchInterval = batchInterval;
        processing = new BatchingQueue<Transaction>(maxElements, maxBatchCount, TxDataSource::sizeOf,
                                                    this.maxBatchByteSize);
        this.metrics = metrics;
    }

    /**
     * The size up to which members take a unit of another, given the most bytes of transactions in one. All members of a
     * committee have to use the same, as a unit that some of them refuse can hold up consensus.
     */
    public static int maxUnitSize(int maxBatchByteSize) {
        return Math.min(maxBatchByteSize, MAX_BATCH_BYTES) + UNIT_OVERHEAD;
    }

    /** What the transaction takes in a unit, its tag and length included */
    private static int sizeOf(Transaction txn) {
        return CodedOutputStream.computeMessageSize(UnitData.TRANSACTIONS_FIELD_NUMBER, txn);
    }

    /** Move as many of those waiting as there is room for, and one at least */
    private static <T extends MessageLite> void move(BlockingQueue<T> waiting, Consumer<T> taker) {
        var room = SHARE;
        var next = waiting.peek();
        for (var first = true; next != null; first = false, next = waiting.peek()) {
            room -= next.getSerializedSize() + 8; // tag and length
            if (room < 0 && !first) {
                return;
            }
            taker.accept(waiting.poll());
        }
    }

    public void close() {
        if (metrics != null) {
            metrics.dropped(processing.size(), validations.size(), assemblies.size());
        }
        log.debug("Closing with remaining txns: {}({}:{}) validations: {} assemblies: {} on: {}", processing.size(),
                  processing.added(), processing.taken(), validations.size(), assemblies.size(), member.getId());
    }

    public void drain() {
        draining.set(true);
        log.debug("Draining with remaining txns: {}({}:{}) on: {}", processing.size(), processing.added(),
                  processing.taken(), member.getId());
    }

    @Override
    public boolean hasData() {
        return !assemblies.isEmpty() || !validations.isEmpty() || busy.getAsBoolean()
        || (!draining.get() && (refused || getRemainingTransactions() > 0));
    }

    @Override
    public void whenFilled(Runnable wake) {
        this.wake = wake;
    }

    /** Have a member that rests look whether it has reason to go on */
    public void wake() {
        final var waker = wake;
        if (waker != null) {
            waker.run();
        }
    }

    /** What comes after a unit was made has the next made at once where members rest, so none waits for it */
    private Duration patience() {
        return wake == null ? batchInterval : Duration.ZERO;
    }

    @Override
    public ByteString getData() {
        var builder = UnitData.newBuilder();
        if (!draining.get() && !takeAgain(builder)) {
            try {
                var batch = processing.take(patience());
                if (batch != null) {
                    builder.addAllTransactions(batch);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ByteString.EMPTY;
            }
        }
        fill(builder);
        if (draining.get() && builder.getAssembliesCount() == 0 && builder.getValidationsCount() == 0) {
            var target = System.currentTimeMillis() + patience().toMillis();
            while (System.currentTimeMillis() < target) {
                fill(builder);
                if (builder.getAssembliesCount() > 0 || builder.getValidationsCount() > 0) {
                    break;
                }
                try {
                    Thread.sleep(1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        ByteString bs = builder.build().toByteString();
        if (metrics != null) {
            metrics.publishedBatch(builder.getTransactionsCount(), bs.size(), builder.getValidationsCount(),
                                   builder.getAssembliesCount());
        }
        log.trace("Unit data: {} txns, {} validations, {} assemblies totalling: {} bytes  on: {}",
                  builder.getTransactionsCount(), builder.getValidationsCount(), builder.getAssembliesCount(),
                  bs.size(), member.getId());
        return bs;
    }

    /** Whether the transaction fits into a unit at all */
    public boolean fits(Transaction txn) {
        return sizeOf(txn) <= maxBatchByteSize;
    }

    public int getRemainingReassemblies() {
        return assemblies.size();
    }

    public int getRemainingTransactions() {
        return processing.size() + again.size();
    }

    public int getRemainingValidations() {
        return validations.size();
    }

    public boolean offer(Assemblies assemblies) {
        return woken(this.assemblies.offer(assemblies));
    }

    public boolean offer(Transaction txn) {
        if (!draining.get()) {
            final var offered = processing.offer(txn);
            if (!offered) {
                refused = true;
            }
            wake();
            return offered;
        } else {
            log.trace("Rejecting txn: {} on: {}", txn, member.getId());
            return false;
        }
    }

    public boolean offer(Validate generateValidation) {
        return woken(validations.offer(generateValidation));
    }

    /**
     * A new epoch: the number of units that may carry transactions applies afresh. Transactions accepted and not yet put
     * into a unit are kept for the new epoch, as their submitters were told they were published.
     */
    public void reset() {
        log.debug("Resetting with remaining txns: {}({}:{}) validations: {} assemblies: {} on: {}", processing.size(),
                  processing.added(), processing.taken(), validations.size(), assemblies.size(), member.getId());
        processing.renew();
        refused = false;
    }

    /**
     * The epoch after this one may carry no transactions. Until it begins, those the units of this one have no room for are
     * refused.
     */
    public void lastEpoch() {
        processing.last();
    }

    /**
     * These were in units which consensus has ended without. Their submitters were told they were published, so they are
     * taken before any other, however many there are already.
     */
    public void offerAgain(Collection<Transaction> transactions) {
        again.addAll(transactions);
        wake();
    }

    private boolean woken(boolean offered) {
        if (offered) {
            wake();
        }
        return offered;
    }

    /** @return whether there were any. As many as there is room for, and one at least, as each was in a unit before */
    private boolean takeAgain(UnitData.Builder unit) {
        var room = maxBatchByteSize;
        for (var next = again.peek(); next != null; next = again.peek()) {
            room -= sizeOf(next);
            if (room < 0 && unit.getTransactionsCount() > 0) {
                break;
            }
            unit.addTransactions(again.poll());
        }
        return unit.getTransactionsCount() > 0;
    }

    private void fill(UnitData.Builder unit) {
        move(assemblies, unit::addAssemblies);
        move(validations, unit::addValidations);
    }
}
