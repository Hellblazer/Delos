/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.epochProofImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.sharesDB;
import com.hellblazer.delos.ethereal.linear.Extender;
import com.hellblazer.delos.ethereal.linear.TimingRound;
import com.hellblazer.delos.ethereal.memberships.comm.EtherealMetrics;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static java.util.concurrent.Executors.newSingleThreadScheduledExecutor;

/**
 * @author hal.hildebrand
 */
public class Ethereal {

    private static final Logger                          log          = LoggerFactory.getLogger(Ethereal.class);
    // CRITICAL (Delos-d1gy): Blacklist store persists across epochs and restarts
    private final        BlacklistStore                  blacklistStore;
    private final        Config                          config;
    private final        ThreadPoolExecutor              consumer;
    private final        Creator                         creator;
    private final        AtomicInteger                   currentEpoch = new AtomicInteger(-1);
    private final        Map<Integer, epoch>             epochs       = new ConcurrentHashMap<>();
    private final        Set<Digest>                     failed       = new ConcurrentSkipListSet<>();
    private final        Queue<Unit>                     lastTiming;
    private final        int                             maxSerializedSize;
    private final        EtherealMetrics                 metrics;
    private final        Consumer<Integer>               newEpochAction;
    private final        AtomicBoolean                   started      = new AtomicBoolean();
    private final        ScheduledExecutorService        timeoutChecker;
    private final        BiConsumer<Boolean, List<Unit>> toPreblock;
    private final        Verifier[]                      verifiers;
    private final        Predicate<ByteString>           vouches;
    private volatile     boolean                         completeIt   = false;

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers,
             new BlacklistStore.InMemoryBlacklistStore(), null, _ -> true);
    }

    /**
     * @param vouches - whether this process vouches for the data of a unit another process created, see
     *                {@link Adder#Adder(int, Dag, int, Config, Set, Verifier[], BlacklistStore, EtherealMetrics,
     *                Predicate)}. It is called for every unit, those with the epoch proofs of Ethereal itself included.
     */
    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    Predicate<ByteString> vouches) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers,
             new BlacklistStore.InMemoryBlacklistStore(), null, vouches);
    }

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    BlacklistStore blacklistStore) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers, blacklistStore, null,
             _ -> true);
    }

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    BlacklistStore blacklistStore, EtherealMetrics metrics) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers, blacklistStore, metrics,
             _ -> true);
    }

    private Ethereal(String label, Config conf, int maxSerializedSize, DataSource ds,
                     BiConsumer<Boolean, List<Unit>> toPreblock, Consumer<Integer> newEpochAction,
                     Verifier[] verifiers, BlacklistStore blacklistStore, EtherealMetrics metrics,
                     Predicate<ByteString> vouches) {
        if (!Dag.validate(conf.nProc())) {
            throw new IllegalArgumentException("Invalid # of processes, unable to build quorum: " + conf.nProc());
        }
        this.config = conf;
        this.blacklistStore = blacklistStore != null ? blacklistStore : new BlacklistStore.InMemoryBlacklistStore();
        this.lastTiming = new LinkedBlockingDeque<>();
        this.toPreblock = toPreblock;
        this.newEpochAction = newEpochAction;
        this.maxSerializedSize = maxSerializedSize;
        this.metrics = metrics;
        this.verifiers = verifiers;
        this.vouches = vouches;
        this.consumer = consumer(label, conf.consumerThreadCount());

        creator = new Creator(config, ds, lastTiming, u -> {
            assert u.creator() == config.pid();
            log.trace("Sending: {} on: {}", u, config.logLabel());
            insert(u);
        }, epoch -> new epochProofImpl(config, epoch, new sharesDB(config, new ConcurrentHashMap<>())), verifiers);

        // Create scheduler for periodic timeout checks (Byzantine withholding detection)
        this.timeoutChecker = newSingleThreadScheduledExecutor(
            Thread.ofVirtual().name("Ethereal Timeout Checker[" + label + "]").factory());

        log.trace("Configured {} processes, {} consumer threads {}", config.nProc(), conf.consumerThreadCount(),
                  config.logLabel());
    }

    private static ThreadPoolExecutor consumer(String label, int threadCount) {
        return new ThreadPoolExecutor(threadCount, threadCount, 10, TimeUnit.MINUTES, new PriorityBlockingQueue<>(),
                                      Thread.ofVirtual().name("Ethereal Consumer[" + label + "]").factory(),
                                      (r, t) -> log.trace("Shutdown, cannot consume unit"));
    }

    /**
     * Return a preblock from a slice of units containing a timing round. It assumes that the timing unit is the last
     * unit in the slice, and that random source data of the timing unit starts with random bytes from the previous
     * level.
     */
    public static List<ByteString> toList(List<Unit> round) {
        var data = new ArrayList<ByteString>();
        for (Unit u : round) {
            if (!u.dealing()) {// data in dealing units doesn't come from users, these are new epoch proofs
                data.add(u.data());
            }
        }
        return data.isEmpty() ? null : data;
    }

    private static BiConsumer<Boolean, List<Unit>> blocker(BiConsumer<List<ByteString>, Boolean> blocker,
                                                           Config config) {
        final var errorHandler = config.consumerErrorHandler() != null ? config.consumerErrorHandler()
                                                                        : new ConsumerErrorHandler.Builder().build();
        return (completeIt, units) -> {
            var print = log.isTraceEnabled() ? units.stream().map(PreUnit::shortString).toList() : null;
            log.trace("Make pre block: {} on: {}", print, config.logLabel());
            List<ByteString> preBlock = toList(units);
            var timingUnit = units.getLast();
            var last = false;
            if (timingUnit.level() == config.lastLevel() && (completeIt
            || timingUnit.epoch() == config.numberOfEpochs() - 1)) {
                log.debug("Closing at last level: {} at epoch: {} on: {}", timingUnit.level(), timingUnit.epoch(),
                          config.logLabel());
                last = true;
            }
            if (preBlock != null) {
                log.trace("Emitting last: {} pre block: {} on: {}", last, print, config.logLabel());
                try {
                    blocker.accept(preBlock, last);
                    errorHandler.recordSuccess();
                } catch (Throwable t) {
                    log.error("Error consuming last: {} pre block: {} on: {}", last, print, config.logLabel(), t);
                    var action = errorHandler.handleError(t, preBlock, last);
                    if (action == ConsumerErrorHandler.ErrorAction.HALT) {
                        log.error("Consumer error handler requested HALT - stopping consensus on: {}",
                                  config.logLabel());
                        throw new ConsumerException("Consumer failed and requested halt", t);
                    }
                }
            }
        };
    }

    public void completeIt() {
        completeIt = true;
    }

    public String dump() {
        var builder = new StringBuffer();
        builder.append("****************************").append('\n');
        epochs.keySet()
              .stream()
              .sorted()
              .forEach(e -> builder.append("Epoch: ")
                                   .append(e)
                                   .append('\n')
                                   .append(epochs.get(e).adder.dump())
                                   .append('\n')
                                   .append('\n'));
        builder.append("****************************").append('\n').append('\n');
        return builder.toString();
    }

    public Processor processor() {
        return new Processor() {
            @Override
            public Gossip gossip(Digest context) {
                final var builder = Gossip.newBuilder();
                final var current = currentEpoch.get();
                epochs.entrySet()
                      .stream()
                      .filter(e -> e.getKey() >= current)
                      .forEach(e -> builder.addHaves(e.getValue().adder().have()));
                return builder.build();
            }

            @Override
            public Update gossip(Gossip gossip) {
                final var builder = Update.newBuilder();
                final var haves = new HashSet<Integer>();
                gossip.getHavesList().forEach(have -> {
                    var epoch = retreiveEpoch(have.getEpoch());
                    if (epoch != null) {
                        haves.add(epoch.id());
                        builder.addMissings(epoch.adder().updateFor(have));
                    }
                });
                final var current = currentEpoch.get();
                epochs.entrySet()
                      .stream()
                      .filter(e -> e.getKey() >= current)
                      .filter(e -> !haves.contains(e.getKey()))
                      .forEach(e -> builder.addMissings(
                      Missing.newBuilder().setEpoch(e.getKey()).setHaves(e.getValue().adder().have())));
                return builder.build();
            }

            @Override
            public Update update(Update update) {
                final var builder = Update.newBuilder();
                final var current = currentEpoch.get();
                update.getMissingsList().forEach(missing -> {
                    var epoch = retreiveEpoch(missing.getEpoch());
                    if (epoch != null) {
                        final var adder = epoch.adder();
                        if (epoch.id() >= current) {
                            adder.updateFrom(missing);
                        }
                        builder.addMissings(adder.updateFor(missing.getHaves()));
                    }
                });
                return builder.build();
            }

            @Override
            public void updateFrom(Update update) {
                final var current = currentEpoch.get();
                update.getMissingsList().forEach(missing -> {
                    if (missing.getEpoch() >= current) {
                        var epoch = retreiveEpoch(missing.getEpoch());
                        if (epoch != null) {
                            epoch.adder().updateFrom(missing);
                        }
                    }
                });
            }
        };
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        newEpoch(0);
        creator.start();

        // Schedule periodic timeout checks for Byzantine withholding detection
        var interval = config.timeoutCheckIntervalMillis();
        timeoutChecker.scheduleAtFixedRate(this::runTimeoutChecks, interval, interval, TimeUnit.MILLISECONDS);
        log.trace("Started timeout checker with {}ms interval on: {}", interval, config.logLabel());
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        log.trace("Stopping Ethereal on: {}", config.logLabel());
        completeIt();

        // Stop timeout checker first
        timeoutChecker.shutdown();
        try {
            if (!timeoutChecker.awaitTermination(1000, TimeUnit.MILLISECONDS)) {
                timeoutChecker.shutdownNow();
            }
        } catch (InterruptedException e) {
            timeoutChecker.shutdownNow();
            Thread.currentThread().interrupt();
        }

        consumer.shutdown();

        // Gracefully drain pending units with timeout
        try {
            var drained = consumer.awaitTermination(config.shutdownDrainTimeoutMillis(), TimeUnit.MILLISECONDS);
            if (!drained) {
                var pendingCount = consumer.getQueue().size();
                log.warn("Shutdown timeout after {}ms, discarding {} pending units on: {}",
                        config.shutdownDrainTimeoutMillis(), pendingCount, config.logLabel());
                consumer.getQueue().clear();
            } else {
                log.trace("Gracefully drained all pending units on: {}", config.logLabel());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted during shutdown drain, discarding pending units on: {}", config.logLabel());
            consumer.getQueue().clear();
        }

        creator.stop();
        // Use snapshot iteration for defensive programming during concurrent close
        new ArrayList<>(epochs.values()).forEach(epoch::close);
        epochs.clear();
        failed.clear();
        lastTiming.clear();
        log.trace("Ethereal stopped on: {}", config.logLabel());
    }

    private epoch createEpoch(int epoch) {
        Dag dg = new DagImpl(config, epoch);
        final var handleTimingRounds = handleTimingRounds();
        Extender ext = new Extender(dg, config);
        final var lastTU = new AtomicReference<TimingRound>();
        // Per-epoch lock to prevent TOCTOU race in timing round selection.
        // The DAG's insert() method executes afterInsert hooks outside the write lock
        // to enable concurrent hook execution. Without synchronization here, multiple
        // threads can read the same lastTU value and both invoke chooseNextTimingUnits(),
        // causing duplicate timing rounds to be output before CAS can detect the conflict.
        final var timingLock = new Object();
        dg.afterInsert(u -> {
            if (!started.get()) {
                return;
            }

            // Synchronize timing round selection to prevent duplicate outputs
            synchronized (timingLock) {
                final var current = lastTU.get();
                final var next = ext.chooseNextTimingUnits(current, handleTimingRounds);
                lastTU.set(next);  // Simple set is safe within synchronized block
            }

            // Keep consumer execution outside synchronized block to maintain async behavior
            try {
                consumer.execute(new UnitTask(u, unit -> {
                    if (!started.get()) {
                        return;
                    }

                    // the creator already knows about units created by this node.
                    if (unit.creator() != config.pid()) {
                        creator.consume(unit);
                    }
                }));
            } catch (RejectedExecutionException e) {
                // ignore
            }

        });
        final var adder = new Adder(epoch, dg, maxSerializedSize, config, failed, verifiers, blacklistStore, metrics,
                                    vouches);
        return new epoch(epoch, dg, adder, new AtomicBoolean(true));
    }

    private void finishEpoch(int epoch) {
        getEpoch(epoch).noMoreUnits();
    }

    private epochWithNewer getEpoch(int epoch) {
        final epoch e = epochs.get(epoch);
        final var currentId = currentEpoch.get();

        if (epoch == currentId) {
            return new epochWithNewer(e, false);
        }
        if (epoch > currentId) {
            return new epochWithNewer(e, true);
        }
        return new epochWithNewer(e, false);
    }

    /**
     * Waits for ordered round of units produced by Extenders and produces Preblocks based on them. Since Extenders in
     * multiple epochs can supply ordered rounds simultaneously, handleTimingRounds needs to ensure that Preblocks are
     * produced in ascending order with respect to epochs. For the last ordered round of the epoch, the timing unit
     * defining it is sent to the creator (to produce signature shares.)
     */
    private Consumer<List<Unit>> handleTimingRounds() {
        AtomicInteger current = new AtomicInteger(0);
        return round -> {
            var timingUnit = round.getLast();
            var epoch = timingUnit.epoch();

            if (timingUnit.level() >= config.lastLevel()) {
                log.trace("Last Timing: {}  on: {}", timingUnit, config.logLabel());
                lastTiming.add(timingUnit);
                finishEpoch(epoch);
            }
            if (epoch >= current.get() && timingUnit.level() <= config.lastLevel()) {
                toPreblock.accept(completeIt, round);
                log.trace("Preblock produced: {} on: {}", timingUnit, config.logLabel());
            }
            current.set(epoch);
        };
    }

    /**
     * Insert puts the provided unit directly into the corresponding epoch. If the epoch does not exist, it creates it.
     * All correctness checks (epoch proof, adder, dag checks) are skipped. This method is meant for our own units
     * only.
     */
    private void insert(Unit unit) {
        if (unit.creator() != config.pid()) {
            log.warn("Invalid unit creator: {} on: {}", unit.creator(), config.logLabel());
            return;
        }
        var ep = retrieveEpoch(unit);
        if (ep != null) {
            ep.adder().produce(unit);
            log.debug("Produced: {} {}", unit, config.logLabel());
        } else {
            log.trace("Unable to retrieve epic for Unit creator: {} epoch: {} height: {} level: {} on: {}",
                      unit.creator(), unit.epoch(), unit.height(), unit.level(), config.logLabel());
        }
    }

    /**
     * newEpoch creates and returns a new epoch object with the given EpochID. If the epoch already exists, return it.
     */
    private epoch newEpoch(int epoch) {
        //        var n = config.numberOfEpochs();
        //        if (epoch >= n) {
        //            log.trace("Finished, beyond last epoch: {} on: {}", epoch, config.logLabel());
        //            return null;
        //        }
        final var currentId = currentEpoch.get();
        epoch e = epochs.get(epoch);
        if (e == null && epoch == currentId + 1) {
            e = createEpoch(epoch);
            epochs.put(epoch, e);
            log.trace("new epoch created: {} on: {}", epoch, config.logLabel());
        }

        if (epoch == currentId + 1) {
            assert e != null;
            var prev = epochs.remove(currentId - 1);
            if (prev != null) {
                prev.close();
            }
            currentEpoch.set(epoch);

            if (newEpochAction != null) {
                newEpochAction.accept(epoch);
            }
        }
        return e;
    }

    /**
     * newEpoch creates and returns a new epoch object with the given EpochID. If the epoch already exists, return it.
     */
    private epoch retreiveEpoch(int epoch) {
        final var currentId = currentEpoch.get();
        final epoch e = epochs.get(epoch);
        if (e != null && epoch == e.id()) {
            return e;
        }
        if (e == null && epoch == currentId + 1) {
            // CRITICAL: Delegate to newEpoch() to ensure currentEpoch is updated
            // and newEpochAction callback is invoked. This fixes the bug where
            // epochs advanced via gossip bypassed the callback, preventing termination.
            return newEpoch(epoch);
        }
        return null;
    }

    /**
     * retrieveEpoch returns an epoch for the given preunit. If the preunit comes from a future epoch, it is checked for
     * new epoch proof.
     */
    private epoch retrieveEpoch(PreUnit pu) {
        var epochId = pu.epoch();
        var e = getEpoch(epochId);
        var epoch = e.epoch;
        if (e.newer) {
            if (EpochProofBuilder.epochProof(pu, config.WTKey())) {
                epoch = newEpoch(epochId);
            }
        }
        return epoch;
    }

    /**
     * Run timeout checks on all active epochs to detect Byzantine parent withholding.
     * Called periodically by the timeout checker scheduler.
     */
    private void runTimeoutChecks() {
        if (!started.get()) {
            return;
        }
        final var current = currentEpoch.get();
        epochs.entrySet()
              .stream()
              .filter(e -> e.getKey() >= current)
              .forEach(e -> {
                  try {
                      e.getValue().adder().runTimeoutCheck();
                  } catch (Exception ex) {
                      log.warn("Error running timeout check for epoch {} on: {}", e.getKey(), config.logLabel(), ex);
                  }
              });
    }

    record epoch(int id, Dag dag, Adder adder, AtomicBoolean more) {

        public void close() {
            adder.close();
            more.set(false);
        }

        public void noMoreUnits() {
            more.set(false);
        }
    }

    private record epochWithNewer(epoch epoch, boolean newer) {

        public void noMoreUnits() {
            if (epoch != null) {
                epoch.noMoreUnits();
            }
        }
    }

    private record UnitTask(Unit unit, Consumer<Unit> consumer) implements Runnable, Comparable<UnitTask> {

        @Override
        public int compareTo(UnitTask o) {
            var comp = Integer.compare(unit.epoch(), o.unit.epoch());
            if (comp != 0) {
                return comp;
            }
            comp = Integer.compare(unit.height(), o.unit.height());
            if (comp != 0) {
                return comp;
            }
            return Integer.compare(unit.creator(), o.unit.creator());
        }

        @Override
        public void run() {
            consumer.accept(unit);
        }
    }
}
