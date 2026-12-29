/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal.memberships;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.ClosedLogException;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Sends the units and votes a member makes to all others at once, so that these do not wait for a turn of the gossip to get
 * them. Gossip goes on as before and repairs what is lost here: a message that fails is not sent again, and what a member
 * takes too slowly is dropped.
 *
 * @author hal.hildebrand
 */
class Push {
    /** The most messages on their way to one member. With one only, what is made just after it was sent waits for a round trip */
    static final         int    MOST_CALLS = 4;
    /** The most bytes that wait for one member. A unit can have more than half of it */
    static final         int    MOST_BYTES = 7 * 512 * 1024;
    private static final Logger log        = LoggerFactory.getLogger(Push.class);

    private final    Digest                   id;
    private final    Runnable                 lacking;
    private final    Digest                   member;
    private final    List<Outbox>             outboxes;
    private final    ScheduledExecutorService scheduler;
    private final    Sender                   sender;
    private volatile boolean                  stopped;
    private final    Runnable                 sync;

    /**
     * @param sync    - returns when all this member has made so far outlasts it
     * @param lacking - told when another takes messages again after some were lost, so that it lacks what these had
     */
    Push(Digest id, Digest member, Collection<Member> others, Sender sender, Runnable sync, Runnable lacking,
         ScheduledExecutorService scheduler) {
        this.lacking = lacking;
        this.id = id;
        this.member = member;
        this.sender = sender;
        this.sync = sync;
        this.scheduler = scheduler;
        outboxes = others.stream().map(Outbox::new).toList();
    }

    void stop() {
        stopped = true;
    }

    /** Returns at once */
    void tell(Missing made) {
        if (!stopped) {
            outboxes.forEach(o -> o.add(made));
        }
    }

    @FunctionalInterface
    interface Sender {
        /** @return false if the member cannot be reached */
        boolean send(Member to, Update made);
    }

    private class Outbox {
        private final Member              to;
        private final ArrayDeque<Missing> waiting = new ArrayDeque<>(); // guarded by this
        private       int                 bytes; // of those waiting
        private       int                 calls;
        private       boolean             lost; // some of it, since the last message that was taken

        private Outbox(Member to) {
            this.to = to;
        }

        private void add(Missing made) {
            synchronized (this) {
                waiting.add(made);
                bytes += made.getSerializedSize();
                while (bytes > MOST_BYTES) {
                    bytes -= waiting.poll().getSerializedSize();
                    lost = true;
                }
                if (waiting.isEmpty() || calls >= MOST_CALLS) {
                    return; // one of those calls takes it when it returns
                }
                calls++;
            }
            Threads.start(scheduler, Utils.wrapped(this::send, log));
        }

        private void send() {
            var ended = false;
            try {
                for (var next = next(); next != null; next = next()) {
                    sync.run();
                    if (!sender.send(to, next)) {
                        drop();
                    } else if (hadLost()) {
                        lacking.run();
                    }
                }
                ended = true;
            } catch (ClosedLogException e) {
                log.trace("Closed: {} on: {}", id, member);
            } finally {
                if (!ended) {
                    synchronized (this) {
                        calls--;
                    }
                }
            }
        }

        /** All that waits, as one message. If there is nothing, this call has ended */
        private synchronized Update next() {
            if (waiting.isEmpty() || stopped) {
                calls--;
                return null;
            }
            final var epochs = new TreeMap<Integer, Missing.Builder>();
            waiting.forEach(m -> epochs.computeIfAbsent(m.getEpoch(), e -> Missing.newBuilder().setEpoch(e))
                                       .addAllUnits(m.getUnitsList())
                                       .addAllPrevotes(m.getPrevotesList())
                                       .addAllCommits(m.getCommitsList()));
            waiting.clear();
            bytes = 0;
            final var update = Update.newBuilder();
            epochs.values().forEach(update::addMissings);
            return update.build();
        }

        /** What has gathered meanwhile is of no more use to a member that does not answer than what was lost */
        private synchronized void drop() {
            waiting.clear();
            bytes = 0;
            lost = true;
        }

        private synchronized boolean hadLost() {
            final var had = lost;
            lost = false;
            return had;
        }
    }
}
