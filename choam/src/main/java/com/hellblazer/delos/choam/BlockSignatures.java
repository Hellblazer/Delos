/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.BlockCertifier;
import com.hellblazer.delos.choam.comm.BlockCertifierClient;
import com.hellblazer.delos.choam.comm.BlockCertifierServer;
import com.hellblazer.delos.choam.comm.BlockCertifierService;
import com.hellblazer.delos.choam.proto.Uncertified;
import com.hellblazer.delos.choam.proto.Validate;
import com.hellblazer.delos.choam.proto.Validations;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.ethereal.ClosedLogException;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import io.grpc.StatusRuntimeException;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * How the members of a committee exchange their signatures on the blocks they make. A block follows from what consensus
 * has ordered, so all make the same, and the signatures need no order: each member sends its own to every other as soon as
 * it has made the block.
 * <p>
 * A signature that does not arrive is not sent for ever. The member that still lacks a majority for a block asks the others
 * for all the signatures they have on it, one after the other, until it has one or its own chain has the block. The others
 * answer until their committee is retired, and those that have been retired have the blocks of the view.
 *
 * @author hal.hildebrand
 */
class BlockSignatures implements BlockCertifierService {
    /** The most signatures in one message, and the most a member keeps for one it cannot reach */
    static final         int      MOST_SENT    = 512;
    /** The most blocks a member asks for at once */
    static final         int      MOST_ASKED   = 64;
    /** The most bytes of one signature with its names. One is about 150 */
    static final         int      MOST_BYTES   = 1024;
    /** The most of one member that wait for blocks this one has not made */
    static final         int      MOST_WAITING = 1_000;
    /** The most messages on their way to one member. With one only, the next signature would wait for a round trip */
    static final         int      MOST_CALLS   = 4;
    /** How long a member waits for the signatures on a block it has made before it asks for them */
    static final         Duration PATIENCE     = Duration.ofMillis(500);
    private static final int      MOST_ANSWERED = 2 * 1024 * 1024; // bytes
    private static final Duration FIRST_DELAY   = Duration.ofMillis(50);
    private static final Duration LONGEST_DELAY = Duration.ofSeconds(5);
    private static final Logger   log           = LoggerFactory.getLogger(BlockSignatures.class);

    private final Blocks                                                blocks;
    private final CommonCommunications<BlockCertifier, BlockCertifierService> comm;
    private final Digest                                                context;
    private final Digest                                                member;
    private final int                                                   mostWaiting;
    private final Map<Digest, Peer>                                     peers = new HashMap<>(); // not changed once made
    private final List<Peer>                                            turns;
    private final ScheduledExecutorService                              scheduler;
    private final ViewContext                                           view;
    private       ScheduledFuture<?>                                    asking; // guarded by this
    private       int                                                   next; // of the turns, used by one thread at a time
    private volatile boolean                                            stopped;
    private volatile boolean                                            synced; // all that was signed before the stop

    /**
     * @param mostWaiting - the most signatures that wait for blocks this member has not made, of all members together. As many
     *                    as this allows if it is not positive
     */
    BlockSignatures(ViewContext view, ScheduledExecutorService scheduler, int mostWaiting, Blocks blocks) {
        this.view = view;
        this.blocks = blocks;
        this.scheduler = scheduler;
        final var params = view.params();
        context = view.context().getId();
        member = params.member().getId();
        view.membership().stream().filter(m -> !m.getId().equals(member)).forEach(m -> peers.put(m.getId(), new Peer(m)));
        this.mostWaiting = mostWaiting <= 0 ? MOST_WAITING : Math.clamp(mostWaiting / Math.max(1, peers.size()), 1, MOST_WAITING);
        turns = new ArrayList<>(peers.values());
        Collections.shuffle(turns);
        // Last: another member that is ahead in this view may send at once
        final Router communications = params.communications();
        comm = communications.create(params.member(), context, this, getClass().getCanonicalName(),
                                     r -> new BlockCertifierServer(communications.getClientIdentityProvider(), r),
                                     BlockCertifierClient.getCreate(params.callTimeout()),
                                     BlockCertifier.getLocalLoopback(params.member(), this));
    }

    /** Ask from now on for the signatures that are lacking */
    synchronized void start() {
        if (stopped || asking != null || turns.isEmpty()) {
            return;
        }
        asking = scheduler.scheduleWithFixedDelay(new Runnable() {
            private final AtomicBoolean busy = new AtomicBoolean();

            @Override
            public void run() {
                if (busy.compareAndSet(false, true)) {
                    Threads.start(scheduler, Utils.wrapped(() -> {
                        try {
                            ask();
                        } finally {
                            busy.set(false);
                        }
                    }, log));
                }
            }
        }, PATIENCE.toNanos(), PATIENCE.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * The first to have the last block of a view certified leaves first. Its signature may be on its way still, or may have
     * failed to arrive, so what has not been sent is sent once more. After that the others get the block from its chain.
     */
    synchronized void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        try {
            blocks.sync();
            synced = true;
            peers.values().forEach(Peer::sendLast);
        } catch (RuntimeException e) {
            log.debug("Not sending the last signatures of: {} on: {}", context, member, e);
        }
        comm.deregister(context);
        if (asking != null) {
            asking.cancel(false);
        }
    }

    /** Send this member's signature to all others. It leaves only once the log that says so is on the disk */
    void send(Validate own) {
        peers.values().forEach(peer -> peer.send(own));
    }

    /**
     * The signatures that came before this member made the block, which are not verified yet. They are given once. One that
     * comes while this is called is either among them or finds the block, if {@link Blocks#made} has it by now.
     */
    List<Validate> waiting(Digest hash) {
        return peers.values().stream().map(p -> p.take(hash)).filter(Objects::nonNull).toList();
    }

    @Override
    public void certify(Validations signatures, Digest from) {
        final var peer = peers.get(from);
        if (peer == null) {
            log.warn("Signatures from: {} which is not a member of: {} on: {}", from, context, member);
            return;
        }
        if (peer.received.incrementAndGet() > MOST_CALLS + 1) {
            peer.received.decrementAndGet();
            return; // it does not send more at once, with one for the last. What is lost here, this member asks for
        }
        try {
            for (var signature : signatures.getValidationsList().stream().limit(MOST_SENT).toList()) {
                if (!take(signature, peer)) {
                    log.debug("Invalid signature from: {} in: {} on: {}", from, context, member);
                    return;
                }
            }
        } finally {
            peer.received.decrementAndGet();
        }
    }

    @Override
    public Validations lacking(Uncertified asked, Digest from) {
        final var peer = peers.get(from);
        if (peer == null) {
            log.warn("Asked for signatures by: {} which is not a member of: {} on: {}", from, context, member);
            return Validations.getDefaultInstance();
        }
        if (!peer.asking.compareAndSet(false, true)) {
            return Validations.getDefaultInstance();
        }
        try {
            final var answer = Validations.newBuilder();
            final var answered = new HashSet<Digest>();
            var room = MOST_ANSWERED;
            for (var block : asked.getBlocksList().stream().limit(MOST_ASKED).toList()) {
                final var hash = view.wellFormed("hash", () -> Digest.from(block.getHash()));
                if (hash == null) {
                    break;
                }
                if (!answered.add(hash)) {
                    continue;
                }
                for (var signature : blocks.signaturesOf(ULong.valueOf(block.getHeight()), hash)) {
                    room -= signature.getSerializedSize() + 8;
                    if (room < 0) {
                        break;
                    }
                    answer.addValidations(signature);
                }
            }
            blocks.sync(); // this member's own can be among them
            return answer.build();
        } finally {
            peer.asking.set(false);
        }
    }

    /** @return false if it is not a signature of this member */
    private boolean take(Validate signature, Peer from) {
        if (signature.getSerializedSize() > MOST_BYTES) {
            return false;
        }
        final var signer = view.wellFormed("signer", () -> Digest.from(signature.getWitness().getId()));
        final var hash = view.wellFormed("hash", () -> Digest.from(signature.getHash()));
        if (hash == null || !from.member.getId().equals(signer)) {
            return false;
        }
        if (blocks.made(hash) == null) {
            // Nothing can be said about it without the block, but that it is from this member
            from.keep(hash, signature);
            if (blocks.made(hash) == null || from.take(hash) == null) {
                return true;
            }
            // the block was made meanwhile, and whoever made it did not find this
        }
        return add(hash, List.of(signature)) || blocks.has(hash, signer);
    }

    /** @return whether there was a valid one that was lacking */
    private boolean add(Digest hash, List<Validate> signatures) {
        final var block = blocks.made(hash);
        if (block == null) {
            return false;
        }
        final var lacking = signatures.stream().filter(s -> {
            final var signer = view.wellFormed("signer", () -> Digest.from(s.getWitness().getId()));
            return signer != null && !blocks.has(hash, signer);
        }).toList();
        final var valid = view.validateBatch(block, lacking);
        if (valid.isEmpty()) {
            return false;
        }
        blocks.signed(hash, valid);
        return true;
    }

    /**
     * Ask one member, and go on with it only while it brings a majority for all it is asked for. One that answers slowly, or
     * with a few signatures each time, would otherwise keep this member from the others.
     */
    private void ask() {
        if (stopped) {
            return;
        }
        var lacking = blocks.lacking(PATIENCE);
        if (lacking.isEmpty()) {
            return;
        }
        final var peer = turns.get(next++ % turns.size());
        try (var link = comm.connect(peer.member)) {
            while (link != null && !stopped && !lacking.isEmpty()) {
                final var asked = new HashSet<Digest>();
                final var request = Uncertified.newBuilder();
                lacking.stream()
                       .sorted(Comparator.comparing(HashedBlock::height))
                       .limit(MOST_ASKED)
                       .forEach(b -> {
                           asked.add(b.hash);
                           request.addBlocks(Uncertified.Made.newBuilder()
                                                             .setHash(b.hash.toDigeste())
                                                             .setHeight(b.height().longValue()));
                       });
                log.debug("Asking: {} for signatures on: {} blocks of: {} on: {}", peer.member.getId(), asked.size(),
                          context, member);
                final var answered = new HashMap<Digest, List<Validate>>();
                link.lacking(request.build()).getValidationsList().forEach(s -> {
                    final var hash = view.wellFormed("hash", () -> Digest.from(s.getHash()));
                    if (hash != null && asked.contains(hash) && s.getSerializedSize() <= MOST_BYTES) {
                        final var of = answered.computeIfAbsent(hash, _ -> new ArrayList<>());
                        if (of.size() <= peers.size()) {
                            of.add(s);
                        }
                    }
                });
                answered.forEach(this::add);
                lacking = blocks.lacking(PATIENCE);
                if (lacking.stream().anyMatch(b -> asked.contains(b.hash))) {
                    return;
                }
            }
        } catch (StatusRuntimeException | IOException e) {
            log.debug("Cannot ask: {} for signatures of: {}: {} on: {}", peer.member.getId(), context, e.getMessage(),
                      member);
        }
    }

    /** What the member has made of the blocks */
    interface Blocks {
        boolean has(Digest hash, Digest signer);

        /** @return the blocks made at least this long ago which lack a majority and are not in this member's chain */
        List<HashedBlock> lacking(Duration patience);

        /** @return the block if this member has made it, and still has it, else null */
        HashedBlock made(Digest hash);

        /** @return all signatures this member has on the block */
        Collection<Validate> signaturesOf(ULong height, Digest hash);

        /** These signatures are valid */
        void signed(Digest hash, Map<Member, Validate> signatures);

        /** Have what this member has signed outlast it */
        void sync();
    }

    /** Another member of the committee */
    private class Peer {
        private final AtomicBoolean                   asking   = new AtomicBoolean();
        private final Member                          member;
        private final AtomicInteger                   received = new AtomicInteger(); // messages being taken now
        private final LinkedHashMap<Digest, Validate> unsent   = new LinkedHashMap<>(); // guarded by itself
        private final LinkedHashMap<Digest, Validate> waiting  = new LinkedHashMap<>(); // guarded by itself
        private       int                             calls; // guarded by unsent
        private       Duration                        delay    = FIRST_DELAY; // guarded by unsent
        private       boolean                         resting; // after a failure, guarded by unsent

        private Peer(Member member) {
            this.member = member;
        }

        /** The oldest goes if there are too many. This member asks for it, should it make the block */
        private void keep(Digest hash, Validate signature) {
            synchronized (waiting) {
                waiting.putIfAbsent(hash, signature);
                if (waiting.size() > mostWaiting) {
                    waiting.pollFirstEntry();
                }
            }
        }

        private Validate take(Digest hash) {
            synchronized (waiting) {
                return waiting.remove(hash);
            }
        }

        private void send(Validate own) {
            if (stopped) {
                return;
            }
            synchronized (unsent) {
                unsent.put(Digest.from(own.getHash()), own);
                if (unsent.size() > MOST_SENT) {
                    unsent.pollFirstEntry();
                }
                if (resting || calls >= MOST_CALLS) {
                    return; // it goes with the next
                }
                calls++;
            }
            Threads.start(scheduler, Utils.wrapped(this::sendAll, log));
        }

        private void sendAll() {
            var ended = false;
            try {
                var last = stopped;
                for (var batch = next(); batch != null; batch = next()) {
                    if (!sent(batch)) {
                        failed(batch, last);
                    }
                    last = stopped;
                }
                ended = true;
            } finally {
                if (!ended) {
                    synchronized (unsent) {
                        calls--;
                    }
                }
            }
        }

        /** All that waits. If there is nothing, or the member rests, this call has ended */
        private List<Validate> next() {
            synchronized (unsent) {
                if (unsent.isEmpty() || resting) {
                    calls--;
                    return null;
                }
                final var batch = List.copyOf(unsent.values());
                unsent.clear();
                return batch;
            }
        }

        private boolean sent(List<Validate> batch) {
            try {
                blocks.sync();
            } catch (ClosedLogException e) {
                if (!synced) {
                    return false;
                }
            }
            try (var link = comm.connect(member)) {
                if (link == null) {
                    return false;
                }
                link.certify(Validations.newBuilder().addAllValidations(batch).build());
                synchronized (unsent) {
                    delay = FIRST_DELAY;
                }
                return true;
            } catch (StatusRuntimeException | IOException e) {
                log.debug("Cannot send: {} signatures of: {} to: {}: {} on: {}", batch.size(), context, member.getId(),
                          e.getMessage(), BlockSignatures.this.member);
                return false;
            }
        }

        /**
         * It may not have begun the view yet, or be down. These go again after a while, before any made since. Once this
         * member has stopped they go again at once, and only what was on its way before that
         */
        private void failed(List<Validate> batch, boolean last) {
            final Duration wait;
            synchronized (unsent) {
                if (last) {
                    return;
                }
                batch.reversed().forEach(v -> unsent.putFirst(Digest.from(v.getHash()), v));
                while (unsent.size() > MOST_SENT) {
                    unsent.pollFirstEntry();
                }
                if (stopped) {
                    resting = false;
                    return;
                }
                if (resting) {
                    return;
                }
                resting = true;
                wait = delay;
                delay = delay.multipliedBy(2).compareTo(LONGEST_DELAY) < 0 ? delay.multipliedBy(2) : LONGEST_DELAY;
            }
            try {
                scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(this::again, log)), wait.toNanos(),
                                   TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException e) {
                log.trace("Closed: {} on: {}", context, BlockSignatures.this.member);
            }
        }

        /** Without waiting for the end of a rest */
        private void sendLast() {
            synchronized (unsent) {
                if (unsent.isEmpty()) {
                    return;
                }
                resting = false;
                calls++;
            }
            Threads.start(scheduler, Utils.wrapped(this::sendAll, log));
        }

        private void again() {
            synchronized (unsent) {
                resting = false;
                calls++;
            }
            sendAll();
        }
    }
}
