/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.Empty;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import io.grpc.StatusRuntimeException;
import io.netty.util.concurrent.ImmediateExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.hellblazer.delos.choam.support.BlockBuilders.hashOf;
import static io.grpc.Status.INVALID_ARGUMENT;

/**
 * Abstract base class for committee administration in CHOAM consensus.
 * Handles common committee operations including view membership, transaction submission,
 * and join protocols.
 * <p>
 * This class is extracted from CHOAM.java (Phase 3.2) and uses a CHOAM reference to access
 * coordinator state. See Phase 3 plan's "Architectural Pattern Rationale" for justification
 * of this pattern vs explicit dependency injection.
 * </p>
 * <p>
 * Thread Safety: Thread-safe by delegation to CHOAM's StateHolder classes.
 * </p>
 *
 * @author hal.hildebrand
 */
abstract class Administration implements Committee {
    private static final Logger   log            = LoggerFactory.getLogger(Administration.class);  // F2: Own Logger
    private static final Duration JOIN_DELAY     = Duration.ofMillis(50);
    private static final Duration MAX_JOIN_DELAY = Duration.ofSeconds(1);
    private static final Duration REJOIN_DELAY   = Duration.ofSeconds(5); // once a majority has the key

    protected final CHOAM                     choam;
    protected final Digest                    viewId;
    private final   SubmissionTargets         servers;
    private final   Map<Member, Verifier>     validators;
    private final   int                       seats;

    /**
     * Construct an Administration instance.
     *
     * @param choam      CHOAM coordinator instance for accessing state
     * @param validators map of committee members to their verifiers
     * @param seats      the number of seats of the committee, with a key or without
     * @param viewId     view identifier for this committee
     */
    Administration(CHOAM choam, Map<Member, Verifier> validators, int seats, Digest viewId) {
        this.choam = choam;
        this.seats = seats;
        this.validators = validators;
        this.viewId = viewId;
        servers = new SubmissionTargets(validators.keySet(), System::nanoTime);
    }

    @Override
    public void accept(HashedCertifiedBlock hb) {
        choam.process();
    }

    @Override
    public void assemble(Assemble assemble) {
        var mid = choam.params().member().getId();
        var view = assemble.getView();
        var next = view.getCommitteeList().stream().map(Digest::from).toList();
        var isChosen = next.contains(mid);
        choam.keepConnections(isMember() ? validators.keySet() : List.of(), isChosen ? next : List.of());
        if (!isChosen) {
            log.info("Assemble view: {}; Not associate: {} in diadem: {} on: {}", viewId,
                     getClass().getSimpleName(), Digest.from(view.getDiadem()), mid);
            return;
        }
        log.info("Assemble view: {}; Associate in diadem: {} on: {}", viewId, Digest.from(view.getDiadem()), mid);
        join(view);
    }

    @Override
    public void complete() {
    }

    @Override
    public boolean isMember() {
        return validators.containsKey(choam.params().member());
    }

    @Override
    public Logger log() {
        return log;  // F2: Return own Logger, not CHOAM's
    }

    @Override
    public void nextView(Digest diadem, Context<Member> pendingView) {
        choam.viewStateHolder().addPendingView(diadem, pendingView);
        log.info("Pending context for view: {} size: {} on: {}",
                 choam.viewStateHolder().getNextViewId() == null ? "<null>" : choam.viewStateHolder().getNextViewId(), pendingView.size(),
                 choam.params().member().getId());
    }

    @Override
    public Parameters params() {
        return choam.params();
    }

    @Override
    public SubmitResult submitTxn(SubmittedTransaction submitted) {
        final var transaction = submitted.transaction();
        if (!choam.controlState().isStarted()) {
            log.trace("Failed submitting txn: {} no servers available in: {} on: {}",
                      hashOf(transaction, choam.params().digestAlgorithm()), viewId, choam.params().member().getId());
            return SubmitResult.newBuilder().setResult(SubmitResult.Result.NO_COMMITTEE).setErrorMsg("Shutdown").build();
        }
        if (!servers.hasNext()) {
            log.trace("Failed submitting txn: {} no servers available in: {} on: {}",
                      hashOf(transaction, choam.params().digestAlgorithm()), viewId, choam.params().member().getId());
            return SubmitResult.newBuilder()
                               .setResult(SubmitResult.Result.NO_COMMITTEE)
                               .setErrorMsg("no servers available")
                               .build();
        }
        Member target = servers.next();
        try (var _ = servers.ask(target); var link = choam.submissionComm().connect(target)) {
            if (link == null) {
                log.debug("No link for: {} for submitting txn on: {}", target.getId(), choam.params().member().getId());
                servers.avoid(target);
                return SubmitResult.newBuilder().setResult(SubmitResult.Result.UNAVAILABLE).build();
            }
            log.trace("Submitting txn: {} to: {} in view: {} on: {}", hashOf(transaction, choam.params().digestAlgorithm()),
                      link.getMember().getId(), viewId, choam.params().member().getId());
            var result = link.submit(transaction);
            switch (result.getResult()) {
            case NO_COMMITTEE, INACTIVE -> servers.avoid(target);
            case INVALID_SUBMIT, ERROR_SUBMITTING, INVALID_RESULT, UNRECOGNIZED -> submitted.refusedBy().add(target.getId());
            default -> {
            }
            }
            return result;
        } catch (StatusRuntimeException e) {
            submitted.answerLost().set(true); // the member may have taken it all the same
            servers.avoid(target);
            log.trace("Failed submitting txn: {} status:{} to: {} in: {} on: {}",
                      hashOf(transaction, choam.params().digestAlgorithm()), e.getStatus(), target.getId(), viewId,
                      choam.params().member().getId());
            return SubmitResult.newBuilder()
                               .setResult(SubmitResult.Result.UNAVAILABLE)
                               .setErrorMsg(e.getStatus().toString())
                               .build();
        } catch (Throwable e) {
            submitted.answerLost().set(true);
            servers.avoid(target);
            log.debug("Failed submitting txn: {} to: {} in: {} on: {}",
                      hashOf(transaction, choam.params().digestAlgorithm()), target.getId(), viewId,
                      choam.params().member().getId(), e);
            return SubmitResult.newBuilder().setResult(SubmitResult.Result.UNAVAILABLE).setErrorMsg(e.toString()).build();
        }
    }

    @Override
    public boolean validate(HashedCertifiedBlock hb) {
        return validate(hb, validators, seats);  // Calls Committee default method (no recursion: different signature)
    }

    /**
     * Have the current committee pass on this member's key for the next view. Goes on until the next view begins: the
     * members keep the key only in memory until it is ordered, and one that starts again no longer has it. Once a majority
     * has it, that is seldom.
     */
    private void join(View view) {
        if (!choam.controlState().beginJoin()) {
            // This member was chosen before in this view. That join goes on until the next view begins
            log.info("Already joining view: {} on: {}", choam.viewStateHolder().getNextViewId(),
                     choam.params().member().getId());
            return;
        }
        log.trace("Joining view: {} diadem: {} on: {}", choam.viewStateHolder().getNextViewId(),
                  Digest.from(view.getDiadem()), choam.params().member().getId());
        var next = (NextView) choam.viewStateHolder().getNext();
        var id = choam.viewStateHolder().getNextViewId().toDigeste();
        // The same every time, as the committee counts who has passed on the same, unless this member changes its keys
        Supplier<SignedViewMember> signed = () -> {
            var inView = ViewMember.newBuilder(next.signedBy(choam.params().member()))
                                   .setDiadem(view.getDiadem())
                                   .setView(id)
                                   .build();
            return SignedViewMember.newBuilder()
                                   .setVm(inView)
                                   .setSignature(choam.params().member().sign(inView.toByteString()).toSig())
                                   .build();
        };
        joinAfter(JOIN_DELAY, view, signed, signed.get(), joining(), JOIN_DELAY);
    }

    private Joining joining() {
        return new Joining(new ConcurrentSkipListSet<>(validators.keySet()), new AtomicInteger());
    }

    private void join(View view, Supplier<SignedViewMember> signed, SignedViewMember last, Joining current,
                      Duration delay) {
        if (hasEnded(last)) {
            return;
        }
        var now = last;
        try {
            now = signed.get();
        } catch (RuntimeException e) {
            log.warn("Cannot sign the join of view: {} again on: {}", viewId, choam.params().member().getId(), e);
        }
        final var svm = now;
        // nobody has the one signed with other keys
        final var joining = svm.equals(last) ? current : joining();
        try {
            join(view, joining.servers, joining.joined, svm);
        } catch (RuntimeException e) {
            log.warn("Failed join attempt, view: {} on: {}", viewId, choam.params().member().getId(), e);
        }
        if (hasEnded(svm)) {
            return;
        }
        final Joining then;
        final Duration pause;
        if (joining.joined.get() >= Committee.quorumOf(seats)) {
            log.trace("Joined: {} diadem: {} with: {} on: {}", viewId, Digest.from(view.getDiadem()), joining.joined,
                      choam.params().member().getId());
            then = joining();
            pause = REJOIN_DELAY;
        } else {
            then = joining;
            pause = delay;
        }
        var doubled = delay.multipliedBy(2);
        joinAfter(pause, view, signed, svm, then, doubled.compareTo(MAX_JOIN_DELAY) > 0 ? MAX_JOIN_DELAY : doubled);
    }

    /** On a thread of its own, as this waits for the members */
    private void joinAfter(Duration pause, View view, Supplier<SignedViewMember> signed, SignedViewMember last,
                           Joining joining, Duration delay) {
        var scheduler = choam.getScheduler();
        try {
            scheduler.schedule(
            () -> Threads.start(scheduler, Utils.wrapped(() -> join(view, signed, last, joining, delay), log)),
            pause.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.trace("Stopped, not joining: {} on: {}", viewId, choam.params().member().getId());
        }
    }

    /** The view that the member joins with this key has begun, and perhaps the join of the one after it. Or it has stopped */
    private boolean hasEnded(SignedViewMember svm) {
        return !choam.controlState().isJoinOngoing() || !choam.viewStateHolder()
                                                              .getNextViewId()
                                                              .equals(Digest.from(svm.getVm().getView()));
    }

    private void join(View view, Collection<Member> members, AtomicInteger joined, SignedViewMember svm) {
        var inView = svm.getVm();
        var sampled = new ArrayList<>(members);
        Collections.shuffle(sampled);
        log.trace("Joining view: {} diadem: {} servers: {} on: {}", viewId, Digest.from(view.getDiadem()),
                  sampled.stream().map(Member::getId).toList(), choam.params().member().getId());
        var countdown = new CountDownLatch(sampled.size());
        sampled.stream().map(m -> {
            var connection = choam.getComm().connect(m);
            log.trace("connect to: {} is: {} on: {}", m.getId(), connection, choam.params().member().getId());
            return connection;
        }).map(t -> t == null ? null : join(view, t, svm)).forEach(t -> {
            if (t == null) {
                countdown.countDown();
            } else {
                t.fs.addListener(() -> {
                    try {
                        t.fs.get();
                        // A member asked again because it was slow can answer more than once
                        if (members.remove(t.m)) {
                            joined.incrementAndGet();
                        }
                        log.trace("Joined with: {} view: {} diadem: {} on: {}", t.m.getId(),
                                  Digest.from(inView.getId()), Digest.from(view.getDiadem()),
                                  choam.params().member().getId());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException e) {
                        // Asked again: it may be starting, or not know this member yet
                        log.debug("Failed to join with: {} view: {} diadem: {} on: {}", t.m.getId(), viewId,
                                  Digest.from(view.getDiadem()), choam.params().member().getId(), e.getCause());
                    } catch (Throwable e) {
                        log.error("Failed to join with: {} view: {} diadem: {} on: {}", t.m.getId(), viewId,
                                  Digest.from(view.getDiadem()), choam.params().member().getId(), e);
                    } finally {
                        countdown.countDown();
                    }
                }, ImmediateExecutor.INSTANCE);
            }
        });
        try {
            countdown.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Attempt join(View view, Terminal t, SignedViewMember svm) {
        try {
            log.trace("Attempting to join with: {} context: {} diadem: {} on: {}", t.getMember().getId(),
                      choam.context().getId(), Digest.from(view.getDiadem()), choam.params().member().getId());
            return new Attempt(t.getMember(), t.join(svm));
        } catch (StatusRuntimeException sre) {
            log.trace("Failed join attempt: {} with: {} view: {} diadem: {} on: {}", sre.getStatus(),
                      t.getMember().getId(), choam.viewStateHolder().getNextViewId(), Digest.from(view.getDiadem()), choam.params().member().getId(),
                      sre);
        } catch (Throwable throwable) {
            log.error("Failed join attempt with: {} view: {} diadem: {} on: {}", t.getMember().getId(), choam.viewStateHolder().getNextViewId(),
                      Digest.from(view.getDiadem()), choam.params().member().getId(), throwable);
        } finally {
            try {
                t.close();
            } catch (IOException e) {
                // ignored
            }
        }
        return null;
    }

    /**
     * @param servers - the members of the committee that have not taken the key yet
     * @param joined  - the number that have
     */
    private record Joining(Collection<Member> servers, AtomicInteger joined) {
    }

    record Attempt(Member m, ListenableFuture<Empty> fs) {
    }
}
