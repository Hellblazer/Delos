/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.Identifier;
import com.hellblazer.delos.thoth.grpc.reconciliation.Reconciliation;
import com.hellblazer.delos.thoth.grpc.reconciliation.ReconciliationService;
import com.hellblazer.delos.thoth.metrics.KerlDhtMetrics;
import com.hellblazer.delos.thoth.proto.Holdings;
import com.hellblazer.delos.thoth.proto.Position;
import com.hellblazer.delos.thoth.proto.Update;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages DHT reconciliation protocol — both server-side (responding to reconcile requests)
 * and client-side (driving periodic reconciliation with peers).
 * <p>
 * A member holds an identifier if it is in the BFT subset of the digest of the identifier. Every period it asks one
 * other member, each in turn, for what it lacks of one stretch of the identifiers that it holds. The one asked answers
 * with what it has stored, whether or not it still holds those: when a change of the view replaces all the holders of an
 * identifier, only the former ones have it. Where the next request to that member starts is kept for it.
 * <p>
 * When members have left, any of the others may hold more than before. Each then asks all others for what they have, with
 * {@link #PACE} rounds in a period, from one or two periods after the change on. This has limits: {@link #REQUESTS},
 * {@link #TRIES}, and one of the others that does not have the new view by then answers by the one before. What is missed is
 * left to the turns. What only members had that left before they were asked is lost to the others, until one of them comes
 * back with its store or somebody writes it again.
 * <p>
 * A member's turn comes every n - 1 periods, n the size of the context. Say that a member holds H events, of I
 * identifiers stored, and is answered with D bytes: it goes once through them in about
 * max(H / {@link KerlSpace#PAGE_EVENTS}, I / {@link KerlSpace#PAGE_IDENTIFIERS}) + D / {@link KerlSpace#MAX_REPLY_BYTES}
 * of that member's turns.
 * <p>
 * Extracted from KerlDHT to isolate reconciliation concerns. Implements the {@link Reconciliation}
 * interface for GRPC server integration.
 * </p>
 *
 * @author hal.hildebrand
 */
class DhtReconciliationService implements Reconciliation {
    /**
     * Requests are answered at once for as many members as may be faulty among those of one identifier, and for this many
     * more. No member has two of its requests answered at once, so those that may be faulty cannot take all. Each
     * answer holds one connection of the pool while it reads its stretch.
     */
    static final int SPARE_ANSWERS = 2;
    /** The rounds in one period while there are some to be asked at once, so that this costs no more in a large group */
    static final int PACE          = 32;
    /** How often one of the others is asked at once after members have left, before it is left to its turn */
    static final int REQUESTS      = 64;
    /** How often in a row one that does not answer is asked at once */
    static final int TRIES         = 3;
    /** The whole logs that are asked for in one round, at most */
    static final int WHOLE_LOGS    = 4;

    private static final Logger log          = LoggerFactory.getLogger(DhtReconciliationService.class);
    private static final Logger reconcileLog = LoggerFactory.getLogger(KerlSpace.class);

    private final Supplier<Boolean>                                            isStarted;
    private final SigningMember                                                member;
    private final DelegatedContext<Member>                                     context;
    private final KerlSpace                                                    kerlSpace;
    private final CachingKERL                                                  kerl;
    private final double                                                       fpr;
    private final DhtValidationPipeline                                        validationPipeline;
    private final ValidationConflicts                                          conflicts;
    private final KerlDhtMetrics                                               dhtMetrics;
    private final DigestAlgorithm                                              digestAlgorithm;
    private final ScheduledExecutorService                                     scheduler;
    // held for as long as a round of reconciliation runs
    private final ReentrantLock                                                round = new ReentrantLock();
    // those whose requests are being answered
    private final Set<Digest>                                                  answering = new HashSet<>();
    // where the next request to each of the others starts, and who was asked last: used only while a round is held
    private final Map<Digest, Position>                                        cursors   = new HashMap<>();
    private       Digest                                                       asked;
    // members have left since the last round
    private final AtomicBoolean                                                left      = new AtomicBoolean();
    // all of these are used only while a round is held. Those that are still to be asked at once, and those of them that
    // are left in this sweep
    private final Map<Digest, Pass>                                            toAsk     = new HashMap<>();
    private final Deque<Digest>                                                sweep     = new ArrayDeque<>();
    private       boolean                                                      unanswered;
    // how long until the others are taken to have the new view, or 0, and whether there was one more since
    private       long                                                         due;
    private       boolean                                                      again;
    // the changes of the view for which the others were to be asked at once
    private       int                                                          changes;
    private volatile boolean                                                   hasView;
    private volatile Future<?>                                                 next;

    // Late-bound: set after construction to break circular dependency with communications.create()
    private CommonCommunications<ReconciliationService, Reconciliation>        reconcileComms;

    DhtReconciliationService(Supplier<Boolean> isStarted, SigningMember member,
                             DelegatedContext<Member> context, KerlSpace kerlSpace, CachingKERL kerl, double fpr,
                             DhtValidationPipeline validationPipeline, ValidationConflicts conflicts,
                             KerlDhtMetrics dhtMetrics, DigestAlgorithm digestAlgorithm,
                             ScheduledExecutorService scheduler) {
        this.isStarted = isStarted;
        this.member = member;
        // so that the members do not all start with the same one
        this.asked = member.getId();
        this.context = context;
        this.kerlSpace = kerlSpace;
        this.kerl = kerl;
        this.fpr = fpr;
        this.validationPipeline = validationPipeline;
        this.conflicts = conflicts;
        this.dhtMetrics = dhtMetrics;
        this.digestAlgorithm = digestAlgorithm;
        this.scheduler = scheduler;
    }

    /**
     * Bind the reconciliation communications after construction.
     * Required because communications.create() needs 'this' as a parameter,
     * creating a circular dependency at construction time.
     */
    void bind(CommonCommunications<ReconciliationService, Reconciliation> reconcileComms) {
        this.reconcileComms = reconcileComms;
    }

    // ─── Reconciliation interface (server-side) ─────────────────────────────

    @Override
    public Update reconcile(Holdings holdings, Digest from) {
        // an answer that stops where the request starts: the stretch is still to be asked about
        var notNow = Update.newBuilder().setReached(holdings.getAfter()).build();
        var requester = context.getMember(from);
        if (requester == null) {
            reconcileLog.warn("Reconcile from unknown member: {} on: {}", from, member.getId());
            return notNow;
        }
        if (!admit(from)) {
            reconcileLog.debug("Not answering now: {} on: {}", from, member.getId());
            return notNow;
        }
        try {
            reconcileLog.trace("Reconcile from: {} on: {}", from, member.getId());
            var update = kerlSpace.reconcile(holdings, heldBy(requester));
            if (update.getEventsCount() > 0) {
                reconcileLog.trace("Reconcile for: {} count: {} on: {}", from, update.getEventsCount(), member.getId());
                dhtMetrics.recordReconciliationEventsSent(update.getEventsCount());
            }
            return update;
        } catch (RuntimeException e) {
            reconcileLog.error("Error during reconciliation on: {}", member.getId(), e);
            // whatever is wrong with this stretch, the requester goes on to the next
            return Update.getDefaultInstance();
        } finally {
            synchronized (answering) {
                answering.remove(from);
            }
        }
    }

    private boolean admit(Digest from) {
        synchronized (answering) {
            return answering.size() < context.toleranceLevel() + SPARE_ANSWERS && answering.add(from);
        }
    }

    // ─── Active reconciliation (client-side) ────────────────────────────────

    /**
     * Run a round every period, the next one a period after the last has ended, however that one ended
     */
    void schedule(Duration period) {
        schedule(period, period);
    }

    private void schedule(Duration period, Duration wait) {
        if (!isStarted.get()) {
            return;
        }
        try {
            // the round blocks, and the scheduler's one thread also drives the reads and writes of the DHT
            next = scheduler.schedule(() -> Thread.ofVirtual().start(() -> {
                try {
                    reconcile(period, wait);
                } catch (Throwable e) {
                    log.warn("Reconciliation failed on: {}", member.getId(), e);
                } finally {
                    schedule(period, isAtOnce() ? period.dividedBy(PACE) : period);
                }
            }), wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped on: {}", member.getId(), e);
        }
    }

    /**
     * Ask for no more rounds, and wait for one that is running
     */
    void stop(Duration timeout) {
        var scheduled = next;
        if (scheduled != null) {
            scheduled.cancel(false);
        }
        try {
            if (round.tryLock(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                round.unlock();
            } else {
                log.warn("Reconciliation is still running on: {}", member.getId());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void reconcile(Duration period, Duration waited) {
        round.lock();
        try {
            if (!isStarted.get()) {
                return;
            }
            // the members of the view as it is now
            var others = context.allMembers()
                                .filter(m -> !m.getId().equals(member.getId()))
                                .sorted(Comparator.comparing(Member::getId))
                                .toList();
            if (others.isEmpty()) {
                toAsk.clear();
                sweep.clear();
                return;
            }
            var ids = others.stream().map(Member::getId).collect(Collectors.toSet());
            cursors.keySet().retainAll(ids);
            toAsk.keySet().retainAll(ids);
            sweep.retainAll(ids);
            if (due > 0) {
                due -= waited.toNanos();
                if (due <= 0) {
                    askAll(ids);
                    due = again ? period.toNanos() : 0;
                    again = false;
                }
            }
            if (left.getAndSet(false)) {
                // The others may not have the view yet, and answer by the one before. A change does not put off the one
                // before it, or members that leave one after the other would put it off for good
                if (due > 0) {
                    again = true;
                } else {
                    due = period.toNanos();
                }
            }
            var peer = nextOf(others);
            asked = peer.getId();
            var startNanos = System.nanoTime();
            var answer = Answer.NONE;
            try (var link = reconcileComms.connect(peer)) {
                if (link != null) {
                    answer = pull(link, peer);
                }
            } catch (IOException e) {
                log.debug("Error reconciling with: {} on: {}", peer.getId(), member.getId(), e);
            } finally {
                answered(peer.getId(), answer);
                dhtMetrics.recordReconciliationLatency(System.nanoTime() - startNanos);
            }
        } finally {
            round.unlock();
        }
    }

    /**
     * The view is to change. If members have left, this one may hold identifiers from now on that only one of the others
     * still has. It does not wait for the turn of each then, as that one may leave too: see {@link #isAtOnce}.
     */
    void nextView(Context<Member> next) {
        // nobody knows how long a member was away before its first view
        if (!hasView || mayHoldMore(next)) {
            hasView = true;
            left.set(true);
        }
    }

    /**
     * A member that joins never makes another one hold more. One that leaves can do so to any: the one that takes its place
     * on a ring is passed over on the next one, if it was chosen there, and so on.
     */
    private boolean mayHoldMore(Context<Member> next) {
        return !context.isMember(member) || next.getRingCount() > context.getRingCount()
        || context.allMembers().anyMatch(m -> !next.isMember(m));
    }

    /**
     * Ask each of the others for all that it has. One that is being asked already goes on to the end, and then once more
     * from the start, as this member may want more now of what it was past.
     */
    private void askAll(Set<Digest> others) {
        changes++;
        others.forEach(id -> {
            var from = cursors.getOrDefault(id, Position.getDefaultInstance());
            var pass = toAsk.computeIfAbsent(id, _ -> new Pass(
            from.equals(Position.getDefaultInstance()) ? changes : changes - 1));
            pass.requests = 0;
        });
    }

    /** @return the one whose turn it is: of those to be asked at once if there are any, or else of all */
    private Member nextOf(List<Member> others) {
        if (!toAsk.isEmpty()) {
            if (sweep.isEmpty()) {
                // from the one after the last, so that the members do not all start with the same one
                Stream.concat(others.stream().filter(m -> m.getId().compareTo(asked) > 0),
                              others.stream().filter(m -> m.getId().compareTo(asked) <= 0))
                      .map(Member::getId)
                      .filter(toAsk::containsKey)
                      .forEach(sweep::add);
                unanswered = false;
            }
            var id = sweep.removeFirst();
            return others.stream().filter(m -> m.getId().equals(id)).findFirst().orElseThrow();
        }
        return others.stream().filter(m -> m.getId().compareTo(asked) > 0).findFirst().orElse(others.getFirst());
    }

    private void answered(Digest peer, Answer answer) {
        if (answer == Answer.NONE) {
            unanswered = true;
        }
        toAsk.computeIfPresent(peer, (_, pass) -> pass.goesOn(answer, changes) ? pass : null);
    }

    /**
     * After members have left, each of the others is asked for all that it has, with a part of a period between the rounds.
     * A sweep asks each of them once. If one has not answered, the next sweep is a period later.
     */
    private boolean isAtOnce() {
        round.lock();
        try {
            return !toAsk.isEmpty() && !(sweep.isEmpty() && unanswered);
        } finally {
            round.unlock();
        }
    }

    /** @return how much of what the peer has it was asked about by now */
    private Answer pull(ReconciliationService link, Member peer) {
        var holdings = kerlSpace.populate(Entropy.nextBitsStreamLong(),
                                          cursors.getOrDefault(peer.getId(), Position.getDefaultInstance()),
                                          heldBy(member), fpr);
        // past this stretch unless an answer says where in it to go on: nothing keeps the requests where they are
        cursors.put(peer.getId(), KerlSpace.next(holdings, Update.getDefaultInstance(), digestAlgorithm));
        var update = link.reconcile(holdings);
        if (update == null || !isStarted.get()) {
            return Answer.NONE;
        }
        // on to the next stretch whatever becomes of this one's events: what is not taken is found again next time round
        var cursor = KerlSpace.next(holdings, update, digestAlgorithm);
        cursors.put(peer.getId(), cursor);
        var answer = Answer.PART;
        if (update.hasReached() && cursor.equals(holdings.getAfter())) {
            answer = Answer.NONE; // it is busy, or has got no further
        } else if (cursor.equals(Position.getDefaultInstance())) {
            answer = Answer.ALL;
        }
        if (update.getEventsCount() == 0) {
            return answer;
        }
        reconcileLog.trace("Received: {} events in reconciliation from: {} on: {}", update.getEventsCount(),
                           link.getMember().getId(), member.getId());
        dhtMetrics.recordReconciliationEventsReceived(update.getEventsCount());
        var lacking = new ArrayList<>(take(update.getEventsList(), link.getMember().getId()));
        // The answer has a rotation, but not all of the events before it that this member lacks. Any of them, as the log
        // of the other may have a rotation that is never taken here
        Entropy.secureShuffle(lacking);
        lacking.stream().limit(WHOLE_LOGS).forEach(identifier -> pullLog(link, identifier));
        return answer;
    }

    private void pullLog(ReconciliationService link, Identifier identifier) {
        var holdings = KerlSpace.whole(digestAlgorithm.digest(identifier.toIdent().toByteString()), fpr);
        var events = new ArrayList<KeyEventWithAttachmentAndValidations_>();
        for (int i = 0; i < KerlSpace.MAX_LOG_REPLIES && isStarted.get(); i++) {
            var update = link.reconcile(holdings);
            if (update == null) {
                return;
            }
            events.addAll(update.getEventsList());
            var next = KerlSpace.next(holdings, update, digestAlgorithm);
            if (next.equals(holdings.getThrough()) || next.equals(holdings.getAfter())) {
                break;
            }
            holdings = holdings.toBuilder().setAfter(next).build();
        }
        reconcileLog.debug("Received: {} events of: {} from: {} on: {}", events.size(), identifier,
                           link.getMember().getId(), member.getId());
        if (isStarted.get()) {
            take(events, link.getMember().getId());
        }
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    /**
     * What a request asks about is up to the one that asks alone. The other may hold an identifier no longer: when a
     * change of the view replaces all of its holders, only the former ones can hand it on.
     *
     * @return whether the member is to hold the identifier placed by a digest
     */
    private Predicate<Digest> heldBy(Member holder) {
        return placement -> context.bftSubset(placement).contains(holder);
    }

    /**
     * What a peer sends is not to be trusted
     *
     * @return the identifiers of rotations that could not be taken
     */
    private Set<Identifier> take(List<KeyEventWithAttachmentAndValidations_> events, Digest from) {
        var mine = heldBy(member);
        var wanted = events.stream().filter(item -> {
            try {
                var identifier = ProtobufEventFactory.from(item.getEvent()).getIdentifier();
                return mine.test(digestAlgorithm.digest(identifier.toIdent().toByteString()));
            } catch (RuntimeException e) {
                reconcileLog.warn("Unreadable event from: {} on: {}", from, member.getId(), e);
                return false;
            }
        }).toList();
        var validated = validationPipeline.validateReconciliationBatch(wanted, from);
        return validated.isEmpty() ? Collections.emptySet() : kerlSpace.update(conflicts.settle(validated), kerl);
    }

    private enum Answer {
        /** To the end of what the peer has */
        ALL,
        /** To somewhere before the end */
        PART,
        /** It did not answer, or not now */
        NONE
    }

    /** One of the others that is asked at once */
    private static class Pass {
        /** The change of the view since which it was asked from the start */
        private int since;
        private int requests;
        private int unanswered;

        private Pass(int since) {
            this.since = since;
        }

        /** @return whether it is to be asked again at once */
        private boolean goesOn(Answer answer, int changes) {
            unanswered = answer == Answer.NONE ? unanswered + 1 : 0;
            if (answer == Answer.ALL) {
                if (since == changes) {
                    return false;
                }
                since = changes; // from the start, where the cursor is now
            }
            return ++requests < REQUESTS && unanswered < TRIES;
        }
    }
}
