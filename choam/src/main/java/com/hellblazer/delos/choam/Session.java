/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.Message;
import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.internal.EmptyMetricRegistry;
import com.hellblazer.delos.choam.proto.SubmitResult;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.TransactionOrBuilder;
import com.hellblazer.delos.choam.support.ExponentialBackoffPolicy;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.InvalidTransaction;
import com.hellblazer.delos.choam.support.SubmittedTransaction;
import com.hellblazer.delos.choam.support.TransactionFailed;
import com.hellblazer.delos.choam.support.BatchVerificationHelper;
import com.hellblazer.delos.cryptography.*;
import com.hellblazer.delos.cryptography.bls.BLSProvider;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import com.hellblazer.delos.utils.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Submits the transactions of a member.
 * <p>
 * A transaction is of the view it is submitted in, and names it. The committee of the view puts it into a block once at
 * most, however often it is offered, and that of any other view not at all. So the session offers a transaction again, to
 * another member, for as long as it has no result: a member that took it may have stopped, or fallen out of consensus,
 * and would not say so. A transaction that was not executed when its view ends never is. The session then submits its
 * content in the new view.
 *
 * @author hal.hildebrand
 */
public class Session {

    /** How long to wait for the result of a transaction that a member took, before another is given it. Doubles each time */
    static final Duration OFFER_AGAIN = Duration.ofSeconds(3);
    /** Up to this */
    static final Duration OFFER_AGAIN_MAX = Duration.ofSeconds(24);

    private final static Logger log = LoggerFactory.getLogger(Session.class);

    private final Limiter<Void>                                limiter;
    private final Parameters                                   params;
    private final Function<SubmittedTransaction, SubmitResult> service;
    private final Map<Digest, Submission<?>>                   submitted = new ConcurrentHashMap<>();
    private final Set<Submission<?>>                           executing = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Entered>                     entered   = new AtomicReference<>();
    private final ScheduledExecutorService                     scheduler;
    private final NonceTracker                                 nonceTracker;
    // The nonces of a member that starts again in a view are to be others than before, whatever the tracker has kept
    private final int                                          firstNonce = Entropy.nextSecureInt();
    private volatile boolean                                   closed;

    public Session(Parameters params, Function<SubmittedTransaction, SubmitResult> service,
                   ScheduledExecutorService scheduler) {
        this.params = params;
        this.service = service;
        final var metrics = params.metrics();
        this.limiter = params.txnLimiterBuilder()
                             .build(params.member().getId().shortString(),
                                    metrics == null ? EmptyMetricRegistry.INSTANCE : metrics.getMetricRegistry(
                                    params.context().getId().shortString() + ".txnLimiter"));
        this.scheduler = scheduler;

        // Initialize nonce tracker for the nonces of this member's transactions
        var nonceStoreFile = new File(System.getProperty("user.home"),
                                      ".delos/nonces/" + params.member().getId().shortString() + ".mv.db");
        nonceStoreFile.getParentFile().mkdirs();
        this.nonceTracker = NonceTracker.create(nonceStoreFile);
        log.debug("Initialized nonce tracker for member {} (persistence: {})",
                 params.member().getId(), FeatureFlags.NONCE_PERSISTENCE.isEnabled());
    }

    /**
     * @param view - the hash of the block that began the view the transaction is for
     */
    public static Transaction transactionOf(Digest source, int nonce, Digest view, Message message, Signer signer) {
        var transaction = Transaction.newBuilder()
                                     .setSource(source.toDigeste())
                                     .setNonce(nonce)
                                     .setView(view.toDigeste())
                                     .setContent(message.toByteString());
        return transaction.setSignature(signer.sign(signedBy(transaction)).toSig()).build();
    }

    public static boolean verify(Transaction transaction, Verifier verifier) {
        return verifier.verify(JohnHancock.of(transaction.getSignature()), signedBy(transaction));
    }

    /** What the source signs. The lengths tell where each part ends */
    private static ByteBuffer[] signedBy(TransactionOrBuilder transaction) {
        var source = transaction.getSource().toByteString();
        var view = transaction.getView().toByteString();
        var numbers = ByteBuffer.allocate(12).putInt(source.size()).putInt(transaction.getNonce()).putInt(view.size()).flip();
        return new ByteBuffer[] { numbers, source.asReadOnlyByteBuffer(), view.asReadOnlyByteBuffer(),
                                  transaction.getContent().asReadOnlyByteBuffer() };
    }

    /**
     * Batch verify multiple transactions using BLS batch verification where possible.
     * <p>
     * Each transaction is verified against its corresponding verifier. BLS-capable
     * transactions are batched for better performance; others are verified individually.
     * <p>
     * Note: Unlike block certification batch verification (same message, multiple signers),
     * transaction batch verification uses different messages per transaction. BLS supports
     * this via aggregate verification.
     *
     * @param transactions list of transactions to verify
     * @param verifiers    list of verifiers (one per transaction, same order)
     * @return array of verification results (true/false for each transaction)
     * @throws IllegalArgumentException if lists have different sizes
     */
    public static boolean[] verifyBatch(List<Transaction> transactions, List<Verifier> verifiers) {
        if (transactions.size() != verifiers.size()) {
            throw new IllegalArgumentException(
                "Transaction and verifier lists must have same size: " + transactions.size() + " vs " + verifiers.size());
        }

        if (transactions.isEmpty()) {
            return new boolean[0];
        }

        var results = new boolean[transactions.size()];
        var blsEntries = new ArrayList<TransactionEntry>();
        var nonBlsEntries = new ArrayList<TransactionEntry>();

        // Separate BLS-capable from non-BLS
        for (int i = 0; i < transactions.size(); i++) {
            var entry = new TransactionEntry(i, transactions.get(i), verifiers.get(i));
            if (BatchVerificationHelper.isBLSCapable(entry.verifier)) {
                blsEntries.add(entry);
            } else {
                nonBlsEntries.add(entry);
            }
        }

        // Batch verify BLS transactions if there are enough
        if (blsEntries.size() >= 3) {
            var publicKeys = new ArrayList<byte[]>();
            var messages = new ArrayList<byte[]>();
            var signatures = new ArrayList<byte[]>();

            for (var entry : blsEntries) {
                var key = entry.verifier.getKey();
                if (key == null) {
                    nonBlsEntries.add(entry);
                    continue;
                }
                publicKeys.add(key.getEncoded());
                messages.add(buildTransactionMessage(entry.transaction));

                var sig = JohnHancock.of(entry.transaction.getSignature());
                if (sig.getBytes().length > 0) {
                    signatures.add(sig.getBytes()[0]);
                } else {
                    nonBlsEntries.add(entry);
                }
            }

            if (publicKeys.size() == signatures.size() && !publicKeys.isEmpty()) {
                try {
                    boolean allValid = BLSProvider.getDefault().batchVerify(publicKeys, messages, signatures);
                    if (allValid) {
                        // Mark all BLS entries as valid
                        for (var entry : blsEntries) {
                            if (entry.verifier.getKey() != null) {
                                results[entry.index] = true;
                            }
                        }
                    } else {
                        // Batch failed - verify individually
                        for (var entry : blsEntries) {
                            results[entry.index] = verify(entry.transaction, entry.verifier);
                        }
                    }
                } catch (Exception e) {
                    // Batch verification error - fall back to individual
                    log.debug("Batch transaction verification failed, falling back to individual", e);
                    for (var entry : blsEntries) {
                        results[entry.index] = verify(entry.transaction, entry.verifier);
                    }
                }
            } else {
                // Size mismatch - verify individually
                nonBlsEntries.addAll(blsEntries.stream()
                                               .filter(e -> e.verifier.getKey() != null)
                                               .toList());
            }
        } else {
            // Too few for batch
            nonBlsEntries.addAll(blsEntries);
        }

        // Individually verify non-BLS transactions
        for (var entry : nonBlsEntries) {
            results[entry.index] = verify(entry.transaction, entry.verifier);
        }

        return results;
    }

    private static byte[] buildTransactionMessage(Transaction transaction) {
        var parts = signedBy(transaction);
        var message = ByteBuffer.allocate(Stream.of(parts).mapToInt(ByteBuffer::remaining).sum());
        Stream.of(parts).forEach(message::put);
        return message.array();
    }

    private record TransactionEntry(int index, Transaction transaction, Verifier verifier) {}

    /**
     * Attempt, and again when an attempt fails. The first attempt is made by the caller. Each later one has a thread of its
     * own: an attempt may wait for another member, and the thread that fails one may be the one that executes blocks or
     * changes the view.
     */
    public static <T> CompletableFuture<T> retryNesting(Supplier<CompletableFuture<T>> supplier, int maxRetries) {
        return retryNesting(supplier, maxRetries, task -> Thread.ofVirtual().start(task));
    }

    private static <T> CompletableFuture<T> retryNesting(Supplier<CompletableFuture<T>> supplier, int maxRetries,
                                                         Executor threads) {
        CompletableFuture<T> cf = supplier.get();
        for (int i = 0; i < maxRetries; i++) {
            final var attempt = i;
            cf = cf.exceptionallyComposeAsync(e -> {
                if (e instanceof CompletionException ce) {
                    log.info("resubmitting after attempt: {} exception: {}", attempt + 1, ce.toString());
                } else {
                    log.info("resubmitting after attempt: {} exception: {}", attempt + 1, e.toString());
                }
                return supplier.get();
            }, threads);
        }
        return cf;
    }

    /** Cancel what is submitted, and take no more: whoever waited for a result may submit again as soon as it is cancelled */
    public void cancelAll() {
        closed = true;
        submitted.values().forEach(submission -> submission.result.cancel(true));
        executing.forEach(submission -> submission.result.cancel(true));
    }

    /**
     * Take up a view without having executed all that came before it. What was submitted in an earlier one is cancelled, as
     * this member cannot tell whether that was executed.
     */
    public void setView(HashedCertifiedBlock v) {
        entered.updateAndGet(e -> new Entered(v, e == null ? 0 : e.gaps + 1));
        // what the sender does then is not for the thread that changes the view
        earlier().forEach(submission -> Threads.start(scheduler, () -> submission.result.cancel(true)));
    }

    /** Take up the next view, all of the one before having been executed. What is submitted from now on is of it */
    public void enter(HashedCertifiedBlock v) {
        entered.updateAndGet(e -> new Entered(v, e == null ? 0 : e.gaps));
    }

    /**
     * Submit in the present view what was submitted before and not executed. This goes to the committee of the view, which has
     * to be in place.
     */
    public void carryOver() {
        earlier().forEach(submission -> Threads.start(scheduler, Utils.wrapped(submission::offerNow, log)));
    }

    private List<Submission<?>> earlier() {
        var height = entered.get().view.height();
        return submitted.values().stream().filter(s -> s.signed.view().compareTo(height) < 0).toList();
    }

    /**
     * Submit a transaction. It is executed once at most. This returns once a member has answered, or the submission has
     * ended, and after {@link #OFFER_AGAIN} at the latest.
     *
     * @param transaction - the Message to submit as a transaction
     * @param timeout     - of the submission, null for that of the parameters. A submission that ends with it may be executed
     *                    nevertheless
     * @return onCompletion - the future result of the submitted transaction
     * @throws InvalidTransaction - if the submitted transaction is invalid in any way
     */
    public <T> CompletableFuture<T> submit(Message transaction, Duration timeout) throws InvalidTransaction {
        var in = entered.get();
        if (in == null) {
            throw new InvalidTransaction("No view available");
        }
        var submission = new Submission<T>(transaction, in);
        submission.start(timeout == null ? params.submitTimeout() : timeout);
        return submission.result;
    }

    /**
     * Submit a transaction, and submit its content again if that fails for any reason: a timeout, or a failure of the
     * execution. Each attempt is a transaction of its own, and one that failed may still be executed, so with retries > 0
     * the content can be executed more than once.
     *
     * @param transaction - the Message to submit as a transaction
     * @param retries     - how many times to submit again after a failed attempt
     * @param timeout     - non-null timeout of the transaction
     * @return onCompletion - the future result of the submitted transaction
     * @throws InvalidTransaction - if the submitted transaction is invalid in any way
     */
    public <T> CompletableFuture<T> submit(Message transaction, int retries, Duration timeout)
    throws InvalidTransaction {
        return retryNesting(() -> {
            try {
                return submit(transaction, timeout);
            } catch (InvalidTransaction e) {
                throw new IllegalStateException("Invalid txn", e);
            }
        }, retries, task -> Threads.start(scheduler, task));
    }

    public int submitted() {
        return submitted.size();
    }

    /** The transaction is about to be executed. From now on it is not offered again */
    SubmittedTransaction complete(Digest hash) {
        var submission = submitted.get(hash);
        if (submission == null) {
            return null;
        }
        executing.add(submission); // first, so that cancelAll finds it in one or the other
        if (!submitted.remove(hash, submission)) {
            executing.remove(submission);
            return null;
        }
        submission.result.whenComplete((_, _) -> executing.remove(submission));
        log.trace("Completed: {} on: {}", hash, params.member().getId());
        return submission.signed;
    }

    /**
     * @param asking run once a member is about to be asked, as the limiter can hold the offer until then. False if none is
     *               to be asked any more
     * @return null if none was asked
     */
    private Offer offer(SubmittedTransaction stx, BooleanSupplier asking) {
        var listener = limiter.acquire(null);
        if (listener.isEmpty()) {
            log.debug("Transaction submission: {} rejected on: {}", stx.hash(), params.member().getId());
            if (params.metrics() != null) {
                params.metrics().transactionSubmittedFail();
            }
            // the transaction stays open: the caller schedules another try
            return new Offer(SubmitResult.newBuilder().setResult(SubmitResult.Result.RATE_LIMITED).build(), listener, null);
        }
        log.debug("Submitting txn: {} on: {}", stx.hash(), params.member().getId());
        Offer made = null;
        try {
            if (asking.getAsBoolean()) {
                made = ask(stx, listener);
            }
            return made;
        } finally {
            if (made == null) { // nobody was asked, or an Error was thrown
                listener.get().onIgnore();
            }
        }
    }

    /**
     * A call that ends in a RuntimeException is one without an answer: the member may have the transaction, and it is
     * offered again
     */
    private Offer ask(SubmittedTransaction stx, Optional<Limiter.Listener> listener) {
        try {
            return new Offer(service.apply(stx), listener, null);
        } catch (RuntimeException e) {
            log.warn("Unable to submit txn: {} on: {}", stx.hash(), params.member().getId(), e);
            stx.answerLost().set(true);
            return new Offer(SubmitResult.newBuilder()
                                         .setResult(SubmitResult.Result.UNAVAILABLE)
                                         .setErrorMsg(e.toString())
                                         .build(), listener, e);
        }
    }

    private record Offer(SubmitResult result, Optional<Limiter.Listener> limiter, RuntimeException thrown) {
    }

    /**
     * @param gaps - how often this member took up a view without having executed all before it
     */
    private record Entered(HashedCertifiedBlock view, int gaps) {
    }

    /** What the sender waits for: one transaction at a time, of the view the session is in */
    private final class Submission<T> {
        private final    Message                  content;
        private final    CompletableFuture<T>     result     = new CompletableFuture<>();
        private final    long                     startNanos = params.metrics() != null ? System.nanoTime() : 0;
        private volatile SubmittedTransaction     signed;
        private volatile boolean                  taken; // by a member, at some time
        // guarded by this
        private          ExponentialBackoffPolicy backoff    = params.submitPolicy().build();
        private          Duration                 again      = OFFER_AGAIN;
        private          Entered                  in;
        private          boolean                  mayBeTaken; // the transaction as it is signed now
        private          int                      unanswered; // offers of the same
        private          boolean                  failed; // said to be so, as no member may have it. None may get it then
        private          ScheduledFuture<?>       next;
        private          int                      turn; // of the last offer begun. What an earlier one comes to is of no interest
        private          SubmitResult.Result      refusal; // the last answer with which it was not taken
        private          RuntimeException         thrown; // by the last call that did, to tell the sender

        private Submission(Message content, Entered in) {
            this.content = content;
            this.in = in;
            this.signed = sign();
        }

        private SubmittedTransaction sign() {
            var id = params.member().getId();
            var transaction = transactionOf(id, firstNonce + nonceTracker.getAndIncrement(id), in.view.hash, content,
                                            params.member());
            return new SubmittedTransaction(in.view.height(), CHOAM.hashOf(transaction, params.digestAlgorithm()),
                                            transaction, result, startNanos);
        }

        private void start(Duration timeout) {
            submitted.put(signed.hash(), this);
            // however it ends: a submission may fail, or be cancelled, before a member has taken it
            var ended = result.whenComplete((_, t) -> ended(t));
            var deadline = schedule(this::timedOut, timeout);
            result.whenComplete((_, _) -> {
                if (deadline != null) {
                    deadline.cancel(true);
                }
            });
            firstOffer(ended);
        }

        /**
         * The sender waits until a member has answered, so that it does not submit faster than the members take it. It does
         * not wait for a member that does not answer: another is asked meanwhile, and the result may come from there.
         */
        private void firstOffer(CompletableFuture<T> ended) {
            var answered = new CompletableFuture<Void>();
            Threads.start(scheduler, () -> {
                try {
                    offerNow();
                    answered.complete(null);
                } catch (Throwable e) { // the sender may be gone
                    log.error("Unable to offer txn: {} on: {}", signed.hash(), params.member().getId(), e);
                    answered.completeExceptionally(e);
                }
            });
            try {
                CompletableFuture.anyOf(answered, ended).get(OFFER_AGAIN.toNanos(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | CancellationException | TimeoutException e) {
                // the sender learns from the result how the submission ends
            }
            if (answered.isCompletedExceptionally()) {
                switch (answered.exceptionNow()) {
                case Error e -> throw e;
                case RuntimeException e -> throw e;
                case Throwable e -> throw new IllegalStateException(e);
                }
            }
        }

        private void ended(Throwable t) {
            synchronized (this) {
                submitted.remove(signed.hash(), this);
                if (next != null) {
                    next.cancel(true);
                }
            }
            if (params.metrics() == null) {
                return;
            }
            if (t instanceof CancellationException) {
                params.metrics().transactionCancelled();
            }
            if (taken || t == null) {
                params.metrics().recordTransactionLatencyDuration(System.nanoTime() - startNanos);
                params.metrics().transactionComplete(t);
            }
        }

        private void timedOut() {
            boolean unknown;
            String offers;
            var timeout = new TimeoutException("Transaction timeout");
            synchronized (this) {
                unknown = mayBeTaken || unanswered > 0;
                offers = "%s offers, the last answer: %s".formatted(turn, refusal);
                failed = !unknown;
                if (thrown != null) {
                    timeout.initCause(thrown);
                }
            }
            if (taken || unknown) {
                log.debug("Timeout of txn: {} on: {}", signed.hash(), params.member().getId());
                result.completeExceptionally(timeout);
            } else {
                if (params.metrics() != null) {
                    params.metrics().transactionSubmitRetriesExhausted();
                }
                result.completeExceptionally(new TransactionFailed("Submission retries exhausted, " + offers));
            }
        }

        /** Neither a result nor another answer has come for as long as was waited: wait longer the next time */
        private void offerAgain() {
            synchronized (this) {
                var longer = again.multipliedBy(2);
                again = longer.compareTo(OFFER_AGAIN_MAX) < 0 ? longer : OFFER_AGAIN_MAX;
            }
            offerNow();
        }

        /** Offer the transaction to a member, whatever else is scheduled or under way */
        private void offerNow() {
            final int mine;
            final SubmittedTransaction transaction;
            try {
                synchronized (this) {
                    if (!isOpen()) {
                        return;
                    }
                    mine = ++turn;
                    transaction = signed;
                    if (next != null) {
                        next.cancel(false);
                    }
                }
            } catch (RuntimeException e) {
                result.completeExceptionally(e); // not under the lock: this runs what the sender does then
                return;
            }
            if (mine > 1 && params.metrics() != null) {
                params.metrics().transactionSubmitRetry();
            }
            log.trace("Submitting: {} on: {}", transaction.hash(), params.member().getId());
            var offer = offer(transaction, () -> asked(transaction, mine));
            if (offer == null) {
                return;
            }
            var pause = answered(transaction, offer);
            synchronized (this) {
                if (pause != null && mine == turn && !result.isDone()) {
                    if (next != null) {
                        next.cancel(false);
                    }
                    next = schedule(this::offerNow, pause);
                }
            }
        }

        /**
         * A member may not answer for long, or at all. It is not waited for longer than for a result
         *
         * @return false if no member is to be asked any more
         */
        private synchronized boolean asked(SubmittedTransaction transaction, int asking) {
            if (failed || result.isDone()) {
                return false;
            }
            if (transaction == signed) {
                unanswered++;
            }
            if (asking == turn) {
                next = schedule(this::offerAgain, again);
            }
            return true;
        }

        /**
         * Whether the transaction is still to be offered. If the view it is of has ended, there is another in its place.
         *
         * @throws CancellationException if this member has stopped, or cannot tell whether the transaction was executed
         */
        private boolean isOpen() {
            var now = entered.get();
            if (closed || now.gaps != in.gaps) {
                throw new CancellationException();
            }
            if (result.isDone()) {
                return false;
            }
            if (now.view.hash.equals(in.view.hash)) {
                return submitted.get(signed.hash()) == this; // else it is being executed
            }
            if (!submitted.remove(signed.hash(), this)) {
                return false;
            }
            in = now;
            backoff = params.submitPolicy().build(); // the refusals were by the committee of the view before
            again = OFFER_AGAIN;
            mayBeTaken = false;
            refusal = null;
            unanswered = 0;
            signed = sign();
            submitted.put(signed.hash(), this);
            if (closed) {
                throw new CancellationException(); // it may not have been seen when all were cancelled
            }
            if (result.isDone()) {
                submitted.remove(signed.hash(), this);
                return false;
            }
            return true;
        }

        /**
         * Whether the submission fails, as more members than can be faulty have refused the transaction. One that refuses may
         * also only not know the source yet. If a member may have taken the transaction, it may be executed whatever others
         * say, and it is not refused.
         */
        private synchronized boolean isRefused(SubmittedTransaction transaction) {
            final var refused = transaction == signed && !mayBeTaken && unanswered == 0
            && transaction.refusedBy().size() > params.context().toleranceLevel();
            failed |= refused;
            return refused;
        }

        /** @return how long to wait before it is offered again, null if that is settled */
        private Duration answered(SubmittedTransaction transaction, Offer offer) {
            var metrics = params.metrics();
            if (offer.limiter.isPresent()) {
                synchronized (this) {
                    if (offer.thrown != null) {
                        thrown = offer.thrown;
                    }
                    if (transaction == signed) {
                        unanswered--;
                        taken |= offer.result.getResult() == SubmitResult.Result.PUBLISHED;
                        // a member that answers that it is unavailable has not taken it
                        mayBeTaken |= offer.result.getResult() == SubmitResult.Result.PUBLISHED
                        || transaction.answerLost().get();
                    }
                }
            }
            switch (offer.result.getResult()) {
            case PUBLISHED -> {
                offer.limiter.get().onSuccess();
                if (metrics != null) {
                    metrics.transactionSubmittedSuccess();
                }
                return null; // scheduled when it was asked
            }
            case RATE_LIMITED -> {
                if (metrics != null) {
                    metrics.transactionSubmitRateLimited();
                }
                // by this session, or by the member
                offer.limiter.ifPresent(Limiter.Listener::onDropped);
            }
            case BUFFER_FULL -> {
                if (metrics != null) {
                    metrics.transactionSubmittedBufferFull();
                }
                offer.limiter.get().onDropped();
            }
            case INACTIVE, NO_COMMITTEE -> {
                if (metrics != null) {
                    metrics.transactionSubmittedInvalidCommittee();
                }
                offer.limiter.get().onDropped();
            }
            case UNAVAILABLE -> {
                if (metrics != null) {
                    metrics.transactionSubmittedUnavailable();
                }
                offer.limiter.get().onIgnore();
            }
            case INVALID_SUBMIT, ERROR_SUBMITTING -> {
                if (metrics != null) {
                    metrics.transactionSubmissionError();
                }
                offer.limiter.get().onIgnore();
                if (isRefused(transaction)) {
                    result.completeExceptionally(
                    new TransactionFailed("Invalid submission: " + offer.result.getErrorMsg()));
                    return null;
                }
            }
            default -> {
                if (metrics != null) {
                    metrics.transactionSubmittedInvalidResult();
                }
                offer.limiter.get().onIgnore();
                if (isRefused(transaction)) {
                    result.completeExceptionally(
                    new TransactionFailed("Unrecognized or invalid result: " + offer.result.getErrorMsg()));
                    return null;
                }
            }
            }
            synchronized (this) {
                if (transaction != signed) {
                    return null; // the pauses are those of the view after, in which it was offered already
                }
                refusal = offer.result.getResult();
                var pause = backoff.nextBackoff();
                log.debug("Not taken: {} because: {} {} trying again in: {} ms on: {}", signed.hash(),
                          offer.result.getResult(), offer.result.getErrorMsg(), pause.toMillis(),
                          params.member().getId());
                return pause;
            }
        }

        /** On a thread of its own: the limiter may block, and others depend on the thread of the scheduler */
        private ScheduledFuture<?> schedule(Runnable action, Duration delay) {
            try {
                return scheduler.schedule(() -> Threads.start(scheduler, Utils.wrapped(action, log)), delay.toMillis(),
                                          TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                return null; // this member is stopping, and then cancels all
            }
        }
    }
}
