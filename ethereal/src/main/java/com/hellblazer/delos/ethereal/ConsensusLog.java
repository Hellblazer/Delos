/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.ethereal.proto.LogEntry;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.Consumer;

/**
 * What a member writes down of its own part in consensus. A member which stops and starts again must not contradict what
 * the others have from it: it may not make a second unit for a height, nor vote for a second unit of another member at
 * one height. So it writes each unit and vote down before anyone can learn of it, and starts from what it wrote.
 * <p>
 * An entry is written where the state it records is changed, under the lock which guards that state. {@link #sync()} is
 * called without a lock, before a message which may tell of the entries leaves this member.
 *
 * @author hal.hildebrand
 */
public interface ConsensusLog extends AutoCloseable {

    /** Of a member which does not outlive its process: it writes nothing down */
    ConsensusLog NONE = new ConsensusLog() {
        @Override
        public void append(LogEntry entry) {
        }

        @Override
        public void close() {
        }

        @Override
        public List<LogEntry> entries() {
            return List.of();
        }

        @Override
        public void sync() {
        }
    };

    /**
     * Write an entry down, after those written before it. It survives the end of this process.
     *
     * @throws java.io.UncheckedIOException if it cannot be written. What it records must then not be done
     */
    void append(LogEntry entry);

    @Override
    void close();

    /**
     * The entries that were there when the log was opened, in the order they were written, but for the units taken from
     * others. Those are had by {@link #kept} only
     */
    List<LogEntry> entries();

    /**
     * Where the units of an epoch are, those taken from others too, in the order they were written. Only of those which survive a loss of power. None if this log keeps nothing
     */
    default long[] kept(int epoch) {
        return new long[0];
    }

    /**
     * Where the entry is that says what was ordered in the epoch, -1 if there is none that survives a loss of power. All
     * units it names are {@link #kept} then
     */
    default long ordered(int epoch) {
        return -1;
    }

    /**
     * Have the listener told, once, that a write or a sync of this log has failed, at once if one already has. Closing
     * the log is not a failure. The listener is called on the thread which found the failure, which may hold locks of
     * consensus, so it must not wait for any.
     */
    default void onFailure(Consumer<UncheckedIOException> listener) {
    }

    /**
     * Read an entry again. It takes no lock that writing takes.
     *
     * @param position - one of those that {@link #kept} or {@link #ordered} gives
     * @throws java.io.UncheckedIOException if it cannot be read. The log can still be written
     */
    default LogEntry read(long position) {
        throw new UnsupportedOperationException();
    }

    /**
     * Have the entries written so far survive a loss of power
     *
     * @throws java.io.UncheckedIOException if that cannot be had. No one must then be told of them
     */
    void sync();
}
