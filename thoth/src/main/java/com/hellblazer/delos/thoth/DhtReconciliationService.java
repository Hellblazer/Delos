/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.stereotomy.caching.CachingKERL;
import com.hellblazer.delos.stereotomy.event.proto.KeyEventWithAttachmentAndValidations_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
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
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Manages DHT reconciliation protocol — both server-side (responding to reconcile requests)
 * and client-side (driving periodic reconciliation with peers).
 * <p>
 * A member holds an identifier if it is in the BFT subset of the digest of the identifier. Every period it asks one
 * other member, chosen at random, for what it lacks of one stretch of the identifiers that it holds, and the next period
 * goes on where that one ended. Any other member may share some of them. A member that lacks H events and is answered
 * with D bytes goes once through the order in about H / {@link KerlSpace#PAGE_EVENTS} + D /
 * {@link KerlSpace#MAX_REPLY_BYTES} rounds.
 * <p>
 * Extracted from KerlDHT to isolate reconciliation concerns. Implements the {@link Reconciliation}
 * interface for GRPC server integration.
 * </p>
 *
 * @author hal.hildebrand
 */
class DhtReconciliationService implements Reconciliation {
    /** The requests answered at once, at most: each holds a connection while it reads its stretch */
    static final int ANSWERING = 2;

    private static final Logger log          = LoggerFactory.getLogger(DhtReconciliationService.class);
    private static final Logger reconcileLog = LoggerFactory.getLogger(KerlSpace.class);

    private final Supplier<Boolean>                                            isStarted;
    private final SigningMember                                                member;
    private final DelegatedContext<Member>                                     context;
    private final KerlSpace                                                    kerlSpace;
    private final CachingKERL                                                  kerl;
    private final double                                                       fpr;
    private final DhtValidationPipeline                                        validationPipeline;
    private final KerlDhtMetrics                                               dhtMetrics;
    private final DigestAlgorithm                                              digestAlgorithm;
    private final ScheduledExecutorService                                     scheduler;
    // held for as long as a round of reconciliation runs
    private final ReentrantLock                                                round = new ReentrantLock();
    private final Semaphore                                                    answering = new Semaphore(ANSWERING);
    // where the next round starts, used only while a round is held
    private       Position                                                     cursor    = Position.getDefaultInstance();
    private volatile Future<?>                                                 next;

    // Late-bound: set after construction to break circular dependency with communications.create()
    private CommonCommunications<ReconciliationService, Reconciliation>        reconcileComms;

    DhtReconciliationService(Supplier<Boolean> isStarted, SigningMember member,
                             DelegatedContext<Member> context, KerlSpace kerlSpace, CachingKERL kerl, double fpr,
                             DhtValidationPipeline validationPipeline,
                             KerlDhtMetrics dhtMetrics, DigestAlgorithm digestAlgorithm,
                             ScheduledExecutorService scheduler) {
        this.isStarted = isStarted;
        this.member = member;
        this.context = context;
        this.kerlSpace = kerlSpace;
        this.kerl = kerl;
        this.fpr = fpr;
        this.validationPipeline = validationPipeline;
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
        if (!answering.tryAcquire()) {
            reconcileLog.debug("Too many requests to answer: {} on: {}", from, member.getId());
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
            return notNow;
        } finally {
            answering.release();
        }
    }

    // ─── Active reconciliation (client-side) ────────────────────────────────

    /**
     * Run a round every period, the next one a period after the last has ended, however that one ended
     */
    void schedule(Duration period) {
        if (!isStarted.get()) {
            return;
        }
        try {
            // the round blocks, and the scheduler's one thread also drives the reads and writes of the DHT
            next = scheduler.schedule(() -> Thread.ofVirtual().start(() -> {
                try {
                    reconcile();
                } catch (Throwable e) {
                    log.warn("Reconciliation failed on: {}", member.getId(), e);
                } finally {
                    schedule(period);
                }
            }), period.toNanos(), TimeUnit.NANOSECONDS);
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

    private void reconcile() {
        round.lock();
        try {
            if (!isStarted.get()) {
                return;
            }
            // the members of the view as it is now
            var others = context.allMembers().filter(m -> !m.getId().equals(member.getId())).toList();
            if (others.isEmpty()) {
                return;
            }
            // not in turn: a stretch would keep meeting the same member
            var peer = others.get(Entropy.nextBitsStreamInt(others.size()));
            var startNanos = System.nanoTime();
            try (var link = reconcileComms.connect(peer)) {
                if (link != null) {
                    pull(link);
                }
            } catch (IOException e) {
                log.debug("Error reconciling with: {} on: {}", peer.getId(), member.getId(), e);
            } finally {
                dhtMetrics.recordReconciliationLatency(System.nanoTime() - startNanos);
            }
        } finally {
            round.unlock();
        }
    }

    private void pull(ReconciliationService link) {
        var holdings = kerlSpace.populate(Entropy.nextBitsStreamLong(), cursor, heldBy(member), fpr);
        var update = link.reconcile(holdings);
        if (update == null || !isStarted.get()) {
            return;
        }
        // on to the next stretch whatever becomes of this one's events: what is not taken is found again next time round
        cursor = KerlSpace.next(holdings, update);
        if (update.getEventsCount() == 0) {
            return;
        }
        reconcileLog.trace("Received: {} events in reconciliation from: {} on: {}", update.getEventsCount(),
                           link.getMember().getId(), member.getId());
        dhtMetrics.recordReconciliationEventsReceived(update.getEventsCount());
        take(update.getEventsList(), link.getMember().getId());
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    /**
     * @return whether the member holds the identifier placed by a digest
     */
    private Predicate<Digest> heldBy(Member holder) {
        return placement -> context.bftSubset(placement).contains(holder);
    }

    /**
     * What a peer sends is not to be trusted
     */
    private void take(List<KeyEventWithAttachmentAndValidations_> events, Digest from) {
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
        if (!validated.isEmpty()) {
            kerlSpace.update(validated, kerl);
        }
    }
}
