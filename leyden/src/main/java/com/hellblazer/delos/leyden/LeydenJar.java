/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.leyden;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Ordering;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.server.FernetServerInterceptor;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.leyden.comm.binding.*;
import com.hellblazer.delos.leyden.comm.reconcile.*;
import com.hellblazer.delos.leyden.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.ring.SliceIterator;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Hex;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.type.LongDataType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.TemporalAmount;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * @author hal.hildebrand
 **/
public class LeydenJar {
    public static final  Duration DEFAULT_TOMBSTONE_RETENTION = Duration.ofHours(1);
    public static final  String   LEYDEN_JAR                  = "Leyden-Jar";
    private static final Logger   log                         = LoggerFactory.getLogger(LeydenJar.class);
    private static final String   DIGESTS                     = "Digests";
    private static final String   TOMBSTONES                  = "Tombstones";

    private final Context<Member>                                                              context;
    private final RouterImpl.CommonCommunications<ReconciliationClient, ReconciliationService> reconComms;
    private final RouterImpl.CommonCommunications<BinderClient, BinderService>                 binderComms;
    private final DigestAlgorithm                                                              algorithm;
    private final double                                                                       fpr;
    private final SigningMember                                                                member;
    private final MVMap<Digest, Bound>                                                         bottled;
    private final MVMap<Digest, Digest>                                                        digests;
    /** Removed keys, and the time until which reconciliation may not give them back */
    private final MVMap<Digest, Long>                                                          tombstones;
    private final Duration                                                                     tombstoneRetention;
    private final Object                                                                       mvMapLock = new Object();
    private final AtomicBoolean                                                                started   = new AtomicBoolean();
    private final NavigableMap<Digest, List<ConsensusState>>                                   pending   = new ConcurrentSkipListMap<>();
    private final Borders                                                                      borders;
    private final Reconciled                                                                   recon;
    private final TemporalAmount                                                               operationTimeout;
    private final Duration                                                                     operationsFrequency;
    private final OpValidator                                                                  validator;
    private final Object                                                                       schedulerLock = new Object();
    // the members still to reconcile with before starting over
    private final Queue<Member>                                                                partners      = new ConcurrentLinkedQueue<>();
    private volatile ScheduledExecutorService                                                  scheduler;

    public LeydenJar(OpValidator validator, TemporalAmount operationTimeout, SigningMember member,
                     Context<Member> context, Duration operationsFrequency, Router communications, double fpr,
                     DigestAlgorithm algorithm, MVStore store, ReconciliationMetrics metrics,
                     BinderMetrics binderMetrics) {
        this(validator, operationTimeout, member, context, operationsFrequency, communications, fpr, algorithm, store,
             metrics, binderMetrics, DEFAULT_TOMBSTONE_RETENTION);
    }

    /**
     * @param tombstoneRetention how long a member that was told to remove a key refuses to take it back through
     *                           reconciliation
     */
    public LeydenJar(OpValidator validator, TemporalAmount operationTimeout, SigningMember member,
                     Context<Member> context, Duration operationsFrequency, Router communications, double fpr,
                     DigestAlgorithm algorithm, MVStore store, ReconciliationMetrics metrics,
                     BinderMetrics binderMetrics, Duration tombstoneRetention) {
        this.tombstoneRetention = Objects.requireNonNull(tombstoneRetention, "tombstoneRetention");
        this.validator = validator;
        this.context = context;
        this.member = member;
        this.algorithm = algorithm;
        recon = new Reconciled();
        this.operationTimeout = operationTimeout;
        this.operationsFrequency = operationsFrequency;
        // An operation asks its members in turn, so one that does not answer must leave time for the others
        var answerTimeout = Duration.between(Instant.EPOCH, Instant.EPOCH.plus(operationTimeout))
                                    .dividedBy(context.getRingCount() + 1);
        reconComms = communications.create(member, context.getId(), recon,
                                           ReconciliationService.class.getCanonicalName(),
                                           r -> new ReconciliationServer(r, communications.getClientIdentityProvider(),
                                                                         metrics), c -> Reckoning.getCreate(c, metrics, answerTimeout),
                                           Reckoning.getLocalLoopback(recon, member));

        borders = new Borders();
        binderComms = communications.create(member, context.getId(), borders, BinderService.class.getCanonicalName(),
                                            r -> new BinderServer(r, communications.getClientIdentityProvider(),
                                                                  binderMetrics), c -> Bind.getCreate(c, binderMetrics, answerTimeout),
                                            Bind.getLocalLoopback(borders, member));
        this.fpr = fpr;
        bottled = store.openMap(LEYDEN_JAR, new MVMap.Builder<Digest, Bound>().keyType(new DigestDatatype(algorithm))
                                                                              .valueType(new BoundDatatype()));
        digests = store.openMap(DIGESTS, new MVMap.Builder<Digest, Digest>().keyType(new DigestDatatype(algorithm))
                                                                            .valueType(new DigestDatatype(algorithm)));
        tombstones = store.openMap(TOMBSTONES,
                                   new MVMap.Builder<Digest, Long>().keyType(new DigestDatatype(algorithm))
                                                                    .valueType(LongDataType.INSTANCE));
    }

    /**
     * Bind the key to the value on the members that hold the key. Returns once all of them have been asked, or the
     * operation timeout has passed, provided enough of them accepted.
     *
     * @throws IllegalStateException  if the receiver is not running
     * @throws NoSuchElementException if not enough members accepted the binding within the operation timeout
     * @throws CancellationException  if the calling thread is interrupted. Its interrupt status remains set, and the
     *                                binding may or may not have been made
     */
    public void bind(Binding bound) {
        var key = bound.getBound().getKey();
        log.info("Bind: {} on: {}", Hex.hex(key.toByteArray()), member.getId());
        var hash = algorithm.digest(key);
        var sample = context.bftSubset(hash);
        change("Bind", hash, sample, context.toleranceLevel() + 1, link -> link.bind(bound));
    }

    /**
     * Answer the binding of the key, as agreed by the members that hold it
     *
     * @throws IllegalStateException  if the receiver is not running
     * @throws NoSuchElementException if not enough members agreed within the operation timeout
     * @throws CancellationException  if the calling thread is interrupted. Its interrupt status remains set
     */
    public Bound get(Key keyAndToken) {
        var scheduler = running();
        var hash = algorithm.digest(keyAndToken.getKey());
        log.info("Get: {} on: {}", hash, member.getId());
        Instant timedOut = Instant.now().plus(operationTimeout);
        Supplier<Boolean> isTimedOut = () -> Instant.now().isAfter(timedOut);
        var result = new CompletableFuture<Bound>();
        var gathered = HashMultiset.<Bound>create();

        var sample = context.bftSubset(hash);

        var iterator = new SliceIterator<>("Bind[%s on: %s]".formatted(hash, member.getId()), member, sample,
                                           binderComms, scheduler);
        iterator.iterate(null, link -> {
                             var bound = link.get(keyAndToken);
                             log.debug("Get {}: bound: <{}:{}> from: {} on: {}", hash, bound.getKey().toStringUtf8(),
                                       bound.getValue().toStringUtf8(), link.getMember().getId(), member.getId());
                             return bound;
                         }, (r, tally, comm, m) -> read(result, gathered, tally, r, hash, isTimedOut, m, "Get"),
                         () -> failedMajority(result, maxCount(gathered)), operationsFrequency,
                         () -> failedMajority(result, maxCount(gathered)));
        return await(result, timedOut);
    }

    public void start(Duration gossip) {
        start(gossip, null);
    }

    public void start(Duration gossip, Predicate<FernetServerInterceptor.HashedToken> validator) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        log.info("Starting context: {}:{} on: {}", context.getId(), System.identityHashCode(context), member.getId());

        synchronized (schedulerLock) {
            // Create new scheduler instance (necessary for clean restart after stop)
            scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory());

            binderComms.register(context.getId(), borders, validator);
            reconComms.register(context.getId(), recon, validator);
            schedule(gossip, scheduler);
        }
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        log.info("Stopping: {}", member.getId());
        binderComms.deregister(context.getId());
        reconComms.deregister(context.getId());

        synchronized (schedulerLock) {
            // Shut down scheduler and wait for termination
            if (scheduler != null) {
                scheduler.shutdown();
                try {
                    if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                        log.warn("Scheduler did not terminate within timeout, forcing shutdown on: {}", member.getId());
                        scheduler.shutdownNow();
                        if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                            log.error("Scheduler failed to terminate on: {}", member.getId());
                        }
                    }
                } catch (InterruptedException e) {
                    log.warn("Interrupted while waiting for scheduler termination on: {}", member.getId());
                    scheduler.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Remove the binding of the key from the members that hold it. Returns once all of them have been asked, or the
     * operation timeout has passed, provided enough of them removed it. A member that removed the key does not take it
     * back through reconciliation for the tombstone retention.
     *
     * @throws IllegalStateException  if the receiver is not running
     * @throws NoSuchElementException if not enough members removed it within the operation timeout
     * @throws CancellationException  if the calling thread is interrupted. Its interrupt status remains set, and the
     *                                binding may or may not have been removed
     */
    public void unbind(Key keyAndToken) {
        // The members that bind() gave the binding to are those of the digest of the key alone
        var hash = algorithm.digest(keyAndToken.getKey());
        log.info("Unbind: {} on: {}", hash, member.getId());
        var sample = context.bftSubset(hash);
        // no more than the tolerated number of members may be left holding the key
        var required = Math.max(context.toleranceLevel() + 1, sample.size() - context.toleranceLevel());
        change("Unbind", hash, sample, required, link -> link.unbind(keyAndToken));
    }

    private void add(Digest hash, Bound bound, Digest digest) {
        synchronized (mvMapLock) {
            var existing = digests.get(hash);
            if (existing == null || !existing.equals(digest)) {
                bottled.put(hash, bound);
                digests.put(hash, digest);
                forgetPending(hash);
                log.info("Add: <{}> on: {}", bound.getKey().toStringUtf8(), member.getId());
            }
        }
    }

    /**
     * Wait for the result of an operation, no longer than the time at which the operation times out
     */
    private <T> T await(CompletableFuture<T> result, Instant timedOut) {
        try {
            return result.get(Math.max(0, Duration.between(Instant.now(), timedOut).toNanos()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            var cancelled = new CancellationException("Interrupted on: " + member.getId());
            cancelled.initCause(e);
            throw cancelled;
        } catch (TimeoutException e) {
            throw new NoSuchElementException("Operation timed out on: " + member.getId());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * The members that share a key are placed by its hash on each ring, so they may be anywhere in the context. Each of
     * the other members gets its turn, in random order, before any of them gets another.
     */
    private Member nextPartner() {
        if (partners.isEmpty()) {
            var others = new ArrayList<>(context.allMembers().filter(m -> !member.equals(m)).toList());
            Collections.shuffle(others);
            partners.addAll(others);
        }
        return partners.poll();
    }

    private void failedMajority(CompletableFuture<?> result, int maxAgree) {
        result.completeExceptionally(new NoSuchElementException(
        "Unable to achieve majority read, max: %s required: %s on: %s".formatted(maxAgree, context.majority(),
                                                                                 member.getId())));
    }

    /**
     * Forget what was counted towards replicating bindings of the key. The caller holds the mvMapLock
     */
    private void forgetPending(Digest hash) {
        pending.values()
               .forEach(states -> states.removeIf(cs -> algorithm.digest(cs.binding.getKey()).equals(hash)));
        pending.values().removeIf(List::isEmpty);
    }

    /**
     * @return true if bind() would give the member the binding of the key
     */
    private boolean holds(Digest holder, Digest hash) {
        return context.bftSubset(hash).stream().anyMatch(m -> m.getId().equals(holder));
    }

    /**
     * Send a change to every member that holds a key. The change stands if the required number of them accepted it
     */
    private void change(String op, Digest hash, SequencedSet<Member> sample, int required,
                        Consumer<BinderClient> request) {
        var scheduler = running();
        Instant timedOut = Instant.now().plus(operationTimeout);
        var result = new CompletableFuture<Void>();
        var accepted = new AtomicInteger();
        Supplier<NoSuchElementException> failed = () -> new NoSuchElementException(
        "%s not accepted by enough members, accepted: %s required: %s on: %s".formatted(op, accepted.get(), required,
                                                                                       member.getId()));
        var iterator = new SliceIterator<>("%s[%s on: %s]".formatted(op, hash, member.getId()), member, sample,
                                           binderComms, scheduler);
        iterator.iterate(null, link -> {
                             request.accept(link);
                             return "";
                         }, (r, tally, comm, m) -> {
                             if (r.isPresent()) {
                                 tally.set(accepted.incrementAndGet());
                             }
                             return Instant.now().isBefore(timedOut);
                         }, () -> {
                             if (accepted.get() >= required) {
                                 result.complete(null);
                             } else {
                                 result.completeExceptionally(failed.get());
                             }
                         }, operationsFrequency, null);
        try {
            await(result, timedOut);
        } catch (NoSuchElementException e) {
            // a member that does not answer does not undo what enough others accepted
            if (accepted.get() < required) {
                throw failed.get();
            }
        }
    }

    private <T> Multiset.Entry<T> max(HashMultiset<T> gathered) {
        return gathered.entrySet().stream().max(Ordering.natural().onResultOf(Multiset.Entry::getCount)).orElse(null);
    }

    private int maxCount(HashMultiset<?> gathered) {
        final var max = gathered.entrySet().stream().max(Ordering.natural().onResultOf(Multiset.Entry::getCount));
        return max.isEmpty() ? 0 : max.get().getCount();
    }

    /**
     * @return the bloom filter of the digests of the bindings this member has
     */
    private Biff populate(long seed) {
        synchronized (mvMapLock) {
            var have = new BloomFilter.DigestBloomFilter(seed, Math.max(digests.size(), 100), fpr);
            digests.values().forEach(have::add);
            return have.toBff();
        }
    }

    /**
     * Drop the tombstones whose retention has passed
     */
    private void purgeTombstones() {
        var now = Instant.now().toEpochMilli();
        synchronized (mvMapLock) {
            var lapsed = new ArrayList<Digest>();
            tombstones.keyIterator(algorithm.getOrigin()).forEachRemaining(d -> {
                var lapses = tombstones.get(d);
                if (lapses != null && lapses <= now) {
                    lapsed.add(d);
                }
            });
            lapsed.forEach(tombstones::remove);
        }
    }

    private <B> boolean read(CompletableFuture<B> result, HashMultiset<B> gathered, AtomicInteger tally,
                             Optional<B> futureSailor, Digest hash, Supplier<Boolean> isTimedOut, Member m, String op) {
        if (futureSailor.isEmpty()) {
            log.debug("{}: {} empty from: {}  on: {}", op, hash, m.getId(), member.getId());
            return !isTimedOut.get();
        }
        var content = futureSailor.get();
        log.debug("{}: {} from: {}  on: {}", op, hash, m.getId(), member.getId());
        gathered.add(content);
        var max = max(gathered);
        if (max != null) {
            tally.set(max.getCount());
            if (max.getCount() > context.toleranceLevel()) {
                result.complete(max.getElement());
                log.debug("Majority {}: {} achieved: {} on: {}", op, max.getCount(), hash, member.getId());
                return false;
            }
        }
        return !isTimedOut.get();
    }

    private Update reconcile(ReconciliationClient link) {
        log.debug("Reconciliation with: {} on: {} ", link.getMember().getId(), member.getId());
        return link.reconcile(Intervals.newBuilder().setHave(populate(Entropy.nextBitsStreamLong())).build());
    }

    private void reconcile(Update update, ReconciliationClient link) {
        if (!started.get()) {
            return;
        }
        if (update == null) {
            log.trace("Received no events in interval reconciliation from: {} on: {}", link.getMember().getId(),
                      member.getId());
            return;
        }
        try {
            log.trace("Received: {} events in interval reconciliation from: {} on: {}", update.getBindingsCount(),
                      link.getMember().getId(), member.getId());
            update(update.getBindingsList(), link.getMember().getId());
        } catch (NoSuchElementException e) {
            log.debug("null interval reconciliation with {} on: {}", link.getMember().getId(), member.getId(),
                      e.getCause());
        }
    }

    private void reconcile(ScheduledExecutorService scheduler, Duration duration) {
        if (!started.get()) {
            return;
        }

        try {
            purgeTombstones();
            var partner = nextPartner();
            if (partner == null) {
                return;
            }
            try (var link = reconComms.connect(partner)) {
                if (link != null) {
                    reconcile(reconcile(link), link);
                }
            } catch (IOException e) {
                log.debug("Error closing link to: {} on: {}", partner.getId(), member.getId(), e);
            } catch (StatusRuntimeException e) {
                log.debug("Cannot reconcile with: {} on: {}", partner.getId(), member.getId(), e);
            }
        } finally {
            schedule(duration, scheduler);
        }
    }

    /**
     * Reconcile with our partner
     *
     * @param have    - the digests of the bindings the partner already has
     * @param partner - the id of the partner
     * @return the Update.Builder of the bindings that the partner should hold and does not have
     */
    private Update.Builder reconcile(Biff have, Digest partner) {
        var biff = BloomFilter.<Digest>from(have);
        var missing = new HashMap<Digest, Bound>();
        synchronized (mvMapLock) {
            digests.entrySet().stream().filter(e -> !biff.contains(e.getValue())).forEach(e -> {
                var bound = bottled.get(e.getKey());
                if (bound != null) {
                    missing.put(e.getKey(), bound);
                }
            });
        }
        var update = Update.newBuilder();
        missing.forEach((hash, bound) -> {
            if (holds(partner, hash)) {
                update.addBindings(bound);
            }
        });
        return update;
    }

    /**
     * @return the scheduler of the running receiver
     */
    private ScheduledExecutorService running() {
        var current = scheduler;
        if (!started.get() || current == null) {
            throw new IllegalStateException("Leyden jar is not running on: " + member.getId());
        }
        return current;
    }

    private void schedule(Duration duration, ScheduledExecutorService scheduler) {
        // Prevent scheduling if stopped or scheduler is shutting down
        if (!started.get() || scheduler.isShutdown()) {
            return;
        }
        try {
            scheduler.schedule(Utils.wrapped(() -> reconcile(scheduler, duration), log), duration.toNanos(),
                               TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Scheduler shutdown between check and schedule - this is expected during stop()
            log.trace("Scheduler rejected task (shutting down) on: {}", member.getId());
        }
    }

    private void update(List<Bound> bindings, Digest from) {
        if (bindings.isEmpty()) {
            log.trace("No bindings to update: {} on: {}", from, member.getId());
            return;
        }

        log.trace("Events to update: {} on: {}", bindings.size(), member.getId());
        for (var bound : bindings) {
            var hash = algorithm.digest(bound.getKey());
            // Only the members that bind() gives a binding to take it, as those are the ones that unbind() reaches, and
            // only what they say of it counts
            if (!holds(member.getId(), hash) || !holds(from, hash)) {
                continue;
            }
            if (!validator.validateBind(bound)) {
                log.warn("Invalid binding: {} from: {} on: {}", hash, from, member.getId());
                continue;
            }
            synchronized (mvMapLock) {
                replicate(hash, bound, from);
            }
        }
    }

    /**
     * Count the member as holding the binding, and take it once so many do that one of them is honest. A binding that was
     * bound is held by that many, and one that was removed by fewer. The caller holds the mvMapLock
     */
    private void replicate(Digest hash, Bound bound, Digest from) {
        var lapses = tombstones.get(hash);
        if (lapses != null && lapses > Instant.now().toEpochMilli()) {
            return; // removed
        }
        var existing = digests.get(hash);
        var digest = algorithm.digest(bound.toByteString());
        if (existing != null && existing.equals(digest)) {
            return;
        }
        var states = pending.computeIfAbsent(digest, k -> new CopyOnWriteArrayList<>());
        for (var cs : states) {
            if (cs.test(bound, from)) {
                if (cs.count() > context.toleranceLevel()) {
                    add(hash, bound, digest);
                    pending.remove(digest);
                }
                return;
            }
        }
        states.add(new ConsensusState(bound, from));
    }

    public interface OpValidator {
        boolean validateBind(Bound bound);

        boolean validateGet(byte[] key);

        boolean validateUnbind(byte[] key);
    }

    private static class ConsensusState {
        private final Bound        binding;
        private final List<Digest> members = new ArrayList<>();

        ConsensusState(Bound binding, Digest from) {
            this.binding = binding;
            members.add(from);
        }

        int count() {
            return members.size();
        }

        /**
         * Test the binding against the receiver's.  If the from id is not already in the members set, add it
         *
         * @param binding - the replicated Bound
         * @param from    - the Digest id of the originating member
         * @return true if the binding equals the receiver's binding, false if not
         */
        boolean test(Bound binding, Digest from) {
            if (!this.binding.equals(binding)) {
                return false;
            }
            for (var m : members) {
                if (m.equals(from)) {
                    return true;
                }
            }
            members.add(from);
            return true;
        }
    }

    private class Reconciled implements ReconciliationService {

        @Override
        public Update reconcile(Intervals intervals, Digest from) {
            if (!context.isMember(from)) {
                log.warn("Invalid reconcile, not a member: {} on: {}", from, member.getId());
                return Update.getDefaultInstance();
            }
            var builder = LeydenJar.this.reconcile(intervals.getHave(), from);
            builder.setHave(populate(Entropy.nextBitsStreamLong()));
            log.trace("Reconcile for: {} count: {} on: {}", from, builder.getBindingsCount(), member.getId());
            return builder.build();
        }

        @Override
        public void update(Updating update, Digest from) {
            LeydenJar.this.update(update.getBindingsList(), from);
        }
    }

    private class Borders implements BinderService {

        private void checkMember(Digest from) {
            if (!context.isMember(from)) {
                log.warn("Refused, not a member: {} on: {}", from, member.getId());
                throw new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not a member"));
            }
        }

        @Override
        public void bind(Binding request, Digest from) {
            checkMember(from);
            var bound = request.getBound();
            if (!validator.validateBind(bound)) {
                log.warn("Invalid Bind Token on: {}", member.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
            }
            var hash = algorithm.digest(bound.getKey());
            log.debug("Bind: {} on: {}", hash, member.getId());
            synchronized (mvMapLock) {
                tombstones.remove(hash);
                forgetPending(hash);
                bottled.put(hash, bound);
                var digest = algorithm.digest(bound.toByteString());
                digests.put(hash, digest);
            }
        }

        @Override
        public Bound get(Key request, Digest from) {
            checkMember(from);
            if (!validator.validateGet(request.getKey().toByteArray())) {
                log.warn("Invalid Get Token on: {}", member.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
            }
            var hash = algorithm.digest(request.getKey());
            synchronized (mvMapLock) {
                var bound = bottled.getOrDefault(hash, Bound.getDefaultInstance());
                log.debug("Get: {} bound: {} on: {}", hash, bound != null, member.getId());
                return bound;
            }
        }

        @Override
        public void unbind(Key request, Digest from) {
            checkMember(from);
            if (!validator.validateUnbind(request.getKey().toByteArray())) {
                log.warn("Invalid Unbind Token on: {}", member.getId());
                throw new StatusRuntimeException(Status.INVALID_ARGUMENT);
            }
            var hash = algorithm.digest(request.getKey());
            log.debug("Remove: {} on: {}", hash, member.getId());
            synchronized (mvMapLock) {
                tombstones.put(hash, Instant.now().plus(tombstoneRetention).toEpochMilli());
                bottled.remove(hash);
                digests.remove(hash);
                forgetPending(hash);
            }
        }
    }
}
