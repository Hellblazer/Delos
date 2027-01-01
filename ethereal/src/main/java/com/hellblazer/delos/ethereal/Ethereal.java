/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.epochProofImpl;
import com.hellblazer.delos.ethereal.EpochProofBuilder.sharesDB;
import com.hellblazer.delos.ethereal.linear.Extender;
import com.hellblazer.delos.ethereal.linear.TimingRound;
import com.hellblazer.delos.ethereal.memberships.comm.EtherealMetrics;
import com.hellblazer.delos.ethereal.proto.EpochAnswer;
import com.hellblazer.delos.ethereal.proto.EpochAsked;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.Have;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.OrderedEpoch;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.utils.Entropy;
import com.hellblazer.delos.utils.Threads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * A member opens epoch e+1 when it reaches the end of e itself and deals its first unit of e+1, or when f+1 members
 * have dealt theirs: no f members, lying or not, can move it on. It goes on taking, gossiping and voting on the units of
 * e while it holds e, that is until it opens e + {@link Config#epochsHeld()}, so that members still in e do not lose its
 * vote, and can get what they lack of it. In its own gossip it names the two newest, and the first it has not wholly ordered
 * itself. It makes no units of an epoch while it has not wholly ordered the one {@link Config#epochsHeld()} - 1 before
 * it: an epoch then ends only by a quorum of members that do not halt when the next one opens, so that no more than f
 * honest ones ever do. The proof that e has ended, which a dealing carries, is checked but protects nothing with the default
 * {@link WeakThresholdKey}, which accepts any.
 * <p>
 * A member that lacks an epoch which the others have dropped has halted. It asks them for what they ordered in it and in
 * those after it that are lost as well, believes what f+1 say alike, and gets the units from their logs. Then it goes on
 * in the first epoch that is not lost. See ADR-0014, {@link LostEpochs} and {@link OrderedEpochs}.
 *
 * @author hal.hildebrand
 */
public class Ethereal {

    private static final Logger                          log          = LoggerFactory.getLogger(Ethereal.class);
    private static final int                             MOST_FAR     = 3; // the epochs out of reach asked of a peer
    private static final int                             VOTE_SIZE    = 1024; // far more than a vote with its signature has
    // CRITICAL (Delos-d1gy): Blacklist store persists across epochs and restarts
    private final        BlacklistStore                  blacklistStore;
    private final        Config                          config;
    private final        String                          consumerName;
    private volatile     ThreadPoolExecutor              consumer;
    private final        Creator                         creator;
    private final        AtomicInteger                   currentEpoch = new AtomicInteger(-1);
    private final        BitSet                          dealers      = new BitSet(); // of current+1; guarded by epochs
    // by member, its first unit of the epoch after the current one, which is not open yet, with its vote for that and
    // its commit to it; guarded by epochs
    private final        Map<Short, Missing>             early        = new HashMap<>();
    private final        Map<Integer, epoch>             epochs       = new ConcurrentHashMap<>();
    private final        Set<Digest>                     failed       = new ConcurrentSkipListSet<>();
    // by member, the newest epoch out of reach it was seen to have dealt; guarded by epochs
    private final        int[]                           farthest;
    private final        LostEpochs                      lost;
    private final        ReentrantLock                   giving       = new ReentrantLock();
    private final        OrderedEpochs                   records;
    private final        Set<Integer>                    recorded     = ConcurrentHashMap.newKeySet(); // before a restart
    private final        Queue<Unit>                     lastTiming;
    private final        int                             maxSerializedSize;
    private final        EtherealMetrics                 metrics;
    private final        Consumer<Integer>               newEpochAction;
    private final        AtomicBoolean                   started      = new AtomicBoolean();
    private final        EpochOrder                      order;
    private final        BiConsumer<Boolean, List<Unit>> toPreblock;
    private final        Verifier[]                      verifiers;
    private final        Predicate<ByteString>           vouches;
    private final        ConsensusLog                    journal;
    private volatile     int                             overtaken    = -1; // the epoch a peer was last heard past
    private volatile     int                             completedAt  = Integer.MAX_VALUE; // the last epoch or before
    private volatile     IntConsumer                     haltedAction = epoch -> {
    };
    private volatile     IntConsumer                     beginsAction = epoch -> {
    };
    private volatile     Consumer<List<ByteString>>      lostAction   = null;
    private volatile     BiConsumer<Integer, Supplier<Digest>> drawnAction = null;
    private final        List<Unit>                      dealt        = new ArrayList<>(); // of the epoch handed on
    private final        Map<Digest, Unit>               unordered    = new ConcurrentHashMap<>(); // own, with data
    private final        Map<Digest, Integer>            carrying     = new ConcurrentHashMap<>(); // epochs, not ordered
    private final        Semaphore                       wake         = new Semaphore(0);
    private volatile     ThreadFactory                   threads      = Thread.ofVirtual().factory();
    private volatile     Thread                          pacer;       // null if members do not rest
    private              boolean                         closed       = false; // guarded by epochs
    private volatile     List<Unit>                      restored; // while restoring, the units output so far
    private volatile     boolean                         restoring;
    // whether this member has restarted within these epochs and may not have caught up. See isBehind()
    private volatile     boolean                         catchingUp;
    private final        AtomicInteger                   named        = new AtomicInteger(-1); // newest epoch heard of since
    private volatile     Unit                            lastRestored; // of this member's units, null if it had none
    private volatile     Consumer<Missing>               news; // null if nobody wants to know
    private volatile     Runnable                        lacking      = () -> {
    };
    private volatile     boolean                         stopped;

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers,
             new BlacklistStore.InMemoryBlacklistStore(), null, _ -> true, ConsensusLog.NONE);
    }

    /**
     * @param vouches - whether this process vouches for the data of a unit another process created, see
     *                {@link Adder#Adder(int, Dag, int, Config, Set, Verifier[], BlacklistStore, EtherealMetrics,
     *                Predicate)}. It is also called for units with the epoch proofs of Ethereal itself.
     */
    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    Predicate<ByteString> vouches) {
        this(config, maxSerializedSize, ds, blocker, newEpochAction, label, verifiers, vouches, ConsensusLog.NONE);
    }

    /**
     * @param journal - what this member writes its part in consensus to. If it has entries, this member goes on where
     *                they end: {@link #start} produces the preblocks again which it had produced before, from the first,
     *                and the member makes no unit and casts no vote which contradicts one it had made. It is closed when
     *                this is stopped.
     */
    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    Predicate<ByteString> vouches, ConsensusLog journal) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers,
             new BlacklistStore.InMemoryBlacklistStore(), null, vouches, journal);
    }

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    BlacklistStore blacklistStore) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers, blacklistStore, null,
             _ -> true, ConsensusLog.NONE);
    }

    public Ethereal(Config config, int maxSerializedSize, DataSource ds, BiConsumer<List<ByteString>, Boolean> blocker,
                    Consumer<Integer> newEpochAction, String label, Verifier[] verifiers,
                    BlacklistStore blacklistStore, EtherealMetrics metrics) {
        this(label, config, maxSerializedSize, ds, blocker(blocker, config), newEpochAction, verifiers, blacklistStore, metrics,
             _ -> true, ConsensusLog.NONE);
    }

    private Ethereal(String label, Config conf, int maxSerializedSize, DataSource ds,
                     BiConsumer<Boolean, List<Unit>> toPreblock, Consumer<Integer> newEpochAction,
                     Verifier[] verifiers, BlacklistStore blacklistStore, EtherealMetrics metrics,
                     Predicate<ByteString> vouches, ConsensusLog journal) {
        if (!Dag.validate(conf.nProc(), conf.bias())) {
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
        this.journal = journal;
        this.farthest = new int[conf.nProc()];
        Arrays.fill(farthest, -1);
        this.records = new OrderedEpochs(journal, conf.digestAlgorithm());
        this.restoring = !journal.entries().isEmpty();
        this.catchingUp = restoring && conf.nProc() > 1;
        this.order = new EpochOrder(conf.lastLevel(), conf.logLabel(),
                                    round -> {
                                        round.forEach(u -> unordered.remove(u.hash()));
                                        if (catchingUp && round.stream().anyMatch(this::isMadeSinceRestart)) {
                                            catchingUp = false;
                                        }
                                        final var timing = round.getLast();
                                        if (timing.level() >= conf.lastLevel()) {
                                            resume(timing);
                                        }
                                        if (drawnAction != null) {
                                            // Any of the epoch before are there still if the last of it was refused
                                            dealt.removeIf(u -> u.epoch() != timing.epoch());
                                            round.stream().filter(Unit::dealing).forEach(dealt::add);
                                        }
                                        this.toPreblock.accept(timing.epoch() >= completedAt, round);
                                        draw(timing);
                                    },
                                    this::halted, this::begins, this::record);
        this.lost = new LostEpochs(conf.toleranceLevel() + 1, conf.nProc() * (conf.lastLevel() + 1), maxSerializedSize,
                                   conf.digestAlgorithm(), order::lacking, this::giveOwn, this::give, this::lost,
                                   System::nanoTime, conf.logLabel());
        this.consumerName = "Ethereal Consumer[" + label + "]";
        this.consumer = new ThreadPoolExecutor(conf.consumerThreadCount(), conf.consumerThreadCount(), 0,
                                               TimeUnit.NANOSECONDS, new PriorityBlockingQueue<>(),
                                               Thread.ofVirtual().name(consumerName).factory(), Ethereal::refused);

        creator = new Creator(config, ds, lastTiming, u -> {
            assert u.creator() == config.pid();
            log.trace("Sending: {} on: {}", u, config.logLabel());
            insert(u);
        }, epoch -> new epochProofImpl(config, epoch, new sharesDB(config, new ConcurrentHashMap<>())), verifiers,
                              this::mayEnter, order::reachable, carrying::containsValue, this::arePast, System::nanoTime);
        if (config.slowestPaceMs() > 0 && ds != null) {
            ds.whenFilled(wake::release);
        }

        log.trace("Configured {} processes, {} consumer threads {}", config.nProc(), conf.consumerThreadCount(),
                  config.logLabel());
    }

    private static void refused(Runnable task, ThreadPoolExecutor consumer) {
        log.trace("Shutdown, cannot consume unit");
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

    /**
     * This epoch, and any after it, is the last: its last preblock says so. An earlier one, whose preblocks a member
     * which lags may still be producing, is not. The caller names the epoch, since the next may be open by the time it
     * decides. It has no effect on a preblock already produced.
     */
    public synchronized void completeIt(int epoch) {
        completedAt = Math.min(completedAt, epoch);
    }

    /**
     * The current epoch, and any after it, is the last.
     *
     * @deprecated the next epoch may be open by the time the caller decides: use {@link #completeIt(int)} and name the
     * one meant
     */
    @Deprecated
    public void completeIt() {
        completeIt(currentEpoch.get());
    }

    /**
     * Set what is told that an epoch begins, in the sequence of the preblocks: after the last of the epoch before and
     * before the first of this one. The constructor's newEpochAction is told when the epoch is opened, which for a
     * member which lags is sooner. Set before {@link #start}. It is called on a thread of the consensus, as the
     * preblocks are.
     */
    public void whenEpochBegins(IntConsumer action) {
        beginsAction = Objects.requireNonNull(action);
    }

    /**
     * Set what is given the draw of each epoch, in the sequence of the preblocks: after the last of the epoch and before the
     * next begins. All members get the same, also after a restart and in an epoch that others have given them.
     * <p>
     * It is made of the values of the members at level 0, of all whose first unit was ordered in the epoch. A correct member
     * shows its value only once a quorum has ordered the epoch before, and there are always values of correct members in it.
     * So nobody can know a draw, or any part of it that would be of use, before the epoch before is ordered. That holds for
     * a member that knows its own values long before.
     * <p>
     * A faulty member can wait until it has seen the values of the others, and then keep back its own or not. That gives m
     * of them the choice among 2^m draws. One that controls all delivery can also keep out the units of up to f members in
     * all, and has far more to choose from: 4,096 draws of 13 members, 4 of them faulty.
     * <p>
     * The supplier checks the proofs of the values, so it is to be asked only for a draw that is needed. It answers null
     * if there were too few values, see {@link #drawOf}. Set before {@link #start}.
     */
    public void whenDrawn(BiConsumer<Integer, Supplier<Digest>> action) {
        drawnAction = Objects.requireNonNull(action);
    }

    /**
     * Set what is given the data of this member's units that an epoch ended without: no member outputs those, ever. Told
     * before the next epoch begins, in the sequence of the preblocks. Of units made after that, before the one after the
     * next begins. Not told of units from before a restart. Set before {@link #start}.
     */
    public void whenLost(Consumer<List<ByteString>> action) {
        lostAction = Objects.requireNonNull(action);
    }

    /**
     * Set what is told that this member has halted: it produces no preblock until others have given it an epoch, because
     * that was closed before all of it was ordered here, or because f+1 members have opened an epoch so far on that they
     * no longer hold it (another, less far on, may still). It is given that epoch. The member asks for it, and for those
     * after it that are lost too, whenever it gossips. Once it has them {@link #isHalted} no longer says that it has
     * halted, and it goes on by itself. This is told again if it halts again. If too few have the epoch in their logs
     * the member stays halted, and has to get the blocks it lacks some other way. While halted it goes on gossiping, and
     * voting in the epochs it had entered. In a later one it makes no units and votes on the first two of each creator
     * only, until it may enter it. This is called on a thread of the consensus, which may hold its locks: it must not
     * block, or call back into this.
     */
    public void whenHalted(IntConsumer action) {
        haltedAction = Objects.requireNonNull(action);
    }

    /** Whether this member has halted, see {@link #whenHalted}. It has not any more once it has got what it had lost */
    public boolean isHalted() {
        return order.isHalted();
    }

    private void halted(int epoch) {
        try {
            haltedAction.accept(epoch);
        } catch (RuntimeException e) {
            log.error("Error signalling the halt at epoch: {} on: {}", epoch, config.logLabel(), e);
        }
    }

    /**
     * What the first units of an epoch draw: a digest of all their values. A unit without a proof has none and is left out.
     * What a member adds to it does not matter to the others, unless it knows theirs.
     *
     * @return null unless there are more values than there may be faulty members, as it could be known to those otherwise
     */
    static Digest drawOf(List<Unit> dealt, LevelValues values, int faulty, DigestAlgorithm algorithm) {
        final var shown = new TreeMap<Short, Digest>();
        for (var unit : dealt) {
            final var value = values.value(unit);
            if (value != null) {
                shown.put(unit.creator(), value);
            }
        }
        if (shown.size() <= faulty) {
            return null;
        }
        final var parts = new ArrayList<ByteString>();
        shown.forEach((creator, value) -> {
            parts.add(ByteString.copyFrom(new byte[] { (byte) (creator >> 8), creator.byteValue() }));
            parts.add(ByteString.copyFrom(value.getBytes()));
        });
        return algorithm.digest(ByteString.copyFrom(parts));
    }

    private void draw(Unit timing) {
        final var action = drawnAction;
        if (action == null || timing.level() < config.lastLevel()) {
            return;
        }
        final var units = List.copyOf(dealt);
        dealt.clear();
        try {
            action.accept(timing.epoch(),
                          () -> drawOf(units, config.levelValues(), config.toleranceLevel(), config.digestAlgorithm()));
        } catch (RuntimeException e) {
            log.error("Error telling the draw of epoch: {} on: {}", timing.epoch(), config.logLabel(), e);
        }
    }

    private void begins(int epoch) {
        final var action = lostAction;
        if (action != null) {
            final var lost = unordered.values()
                                      .stream()
                                      .filter(u -> u.epoch() < epoch)
                                      .sorted(Comparator.comparing(Unit::epoch).thenComparing(Unit::height))
                                      .toList();
            lost.forEach(u -> unordered.remove(u.hash()));
            if (!lost.isEmpty()) {
                try {
                    action.accept(lost.stream().map(Unit::data).toList());
                } catch (RuntimeException e) {
                    log.error("Error telling what was lost before epoch: {} on: {}", epoch, config.logLabel(), e);
                }
            }
        }
        try {
            beginsAction.accept(epoch);
        } catch (RuntimeException e) {
            log.error("Error telling that epoch: {} begins on: {}", epoch, config.logLabel(), e);
        }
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
        final var open = openProcessor();
        return new Processor() {
            @Override
            public EpochAnswer ordered(EpochAsked asked) {
                return unlessStopped(() -> open.ordered(asked), EpochAnswer.getDefaultInstance());
            }

            @Override
            public void answered(Digest partner, EpochAsked asked, EpochAnswer answer) {
                unlessStopped(() -> {
                    open.answered(partner, asked, answer);
                    return null;
                }, null);
            }

            @Override
            public EpochAsked asks(Digest partner) {
                return unlessStopped(() -> open.asks(partner), null);
            }

            @Override
            public void sync() {
                journal.sync();
            }

            @Override
            public void whenNews(Consumer<Missing> listener) {
                news = listener;
            }

            @Override
            public void whenLacking(Runnable listener) {
                lacking = Objects.requireNonNull(listener);
            }

            @Override
            public Gossip gossip(Digest context) {
                return unlessStopped(() -> open.gossip(context), Gossip.getDefaultInstance());
            }

            @Override
            public Update gossip(Gossip gossip) {
                return unlessStopped(() -> open.gossip(gossip), Update.getDefaultInstance());
            }

            @Override
            public Update update(Update update) {
                return update(update, null);
            }

            @Override
            public Update update(Update update, Digest partner) {
                return unlessStopped(() -> open.update(update, partner), Update.getDefaultInstance());
            }

            @Override
            public boolean isAhead(Update update) {
                return open.isAhead(update);
            }

            @Override
            public long progress() {
                return open.progress();
            }

            @Override
            public void updateFrom(Update update) {
                updateFrom(update, null);
            }

            @Override
            public void updateFrom(Update update, Digest partner) {
                unlessStopped(() -> {
                    open.updateFrom(update, partner);
                    return null;
                }, null);
            }
        };
    }

    /**
     * A message can still be on its way when this stops, and finds the log closed. Nothing is said then, as nothing is
     * once this has stopped. A log that fails is a failure also then.
     */
    private <T> T unlessStopped(Supplier<T> exchange, T nothing) {
        try {
            return exchange.get();
        } catch (ClosedLogException e) {
            if (!stopped) {
                throw e;
            }
            log.trace("Stopped: {} on: {}", e.getMessage(), config.logLabel());
            return nothing;
        }
    }

    /**
     * What this member has just made. While it restores itself it says nothing, and gossip brings that to the others later
     */
    private void tell(Missing made) {
        final var listener = news;
        if (listener != null && !isSilent()) {
            listener.accept(made);
        }
    }

    private Processor openProcessor() {
        return new Processor() {
            @Override
            public EpochAnswer ordered(EpochAsked asked) {
                if (isSilent()) {
                    return EpochAnswer.getDefaultInstance();
                }
                journal.sync(); // only what a loss of power leaves is given to others
                final var builder = EpochAnswer.newBuilder().setOldest(oldest());
                if (asked.getUnits()) {
                    builder.addAllUnits(records.units(asked.getEpoch(), asked.getFrom(), new Room()));
                } else {
                    records.order(asked.getEpoch()).ifPresent(builder::setOrdered);
                }
                return builder.build();
            }

            @Override
            public void answered(Digest partner, EpochAsked asked, EpochAnswer answer) {
                if (!isSilent()) {
                    lost.answered(partner, asked, answer);
                }
            }

            @Override
            public EpochAsked asks(Digest partner) {
                return isSilent() ? null : lost.asks(partner);
            }

            @Override
            public Gossip gossip(Digest context) {
                final var builder = Gossip.newBuilder();
                if (isSilent()) {
                    lacking.run();
                    return builder.build();
                }
                final var current = currentEpoch.get();
                final var named = epochs.values().stream().filter(e -> isNamed(e.id(), current)).toList();
                named.forEach(e -> builder.addHaves(e.adder().have()));
                if (order.isHalted() || isOvertaken(current) || named.stream().anyMatch(e -> e.adder().isOverdue())) {
                    lacking.run();
                }
                if (isOvertaken(current)) {
                    builder.addHaves(nothingOf(current + 1));
                }
                journal.sync();
                return builder.build();
            }

            @Override
            public Update gossip(Gossip gossip) {
                final var builder = Update.newBuilder();
                if (isSilent()) {
                    return builder.build();
                }
                hear(gossip.getHavesList().stream().mapToInt(Have::getEpoch));
                final var haves = new HashSet<Integer>();
                final var answered = new HashMap<Adder, Have>();
                gossip.getHavesList().forEach(have -> {
                    var epoch = retreiveEpoch(have.getEpoch());
                    if (epoch != null && haves.add(epoch.id())) {
                        answered.put(epoch.adder(), have);
                    }
                });
                final var current = currentEpoch.get();
                final var asked = epochs.values()
                                        .stream()
                                        .filter(e -> !haves.contains(e.id()) && isNamed(e.id(), current))
                                        .toList();
                if (isOvertaken(current)) {
                    builder.addMissings(Missing.newBuilder().setEpoch(current + 1).setHaves(nothingOf(current + 1)));
                }
                // Epochs out of reach which this message names are asked of its sender, in this reply only. A name is no
                // evidence, and one kept would let a member naming an epoch no one has decide what is asked of the others
                gossip.getHavesList()
                      .stream()
                      .map(Have::getEpoch)
                      .filter(named -> named > current && isOutOfReach(named))
                      .distinct()
                      .limit(MOST_FAR)
                      .forEach(far -> builder.addMissings(
                      Missing.newBuilder().setEpoch(far).setHaves(nothingOf(far))));
                answer(answered, asked, builder);
                journal.sync();
                return builder.build();
            }

            @Override
            public Update update(Update update) {
                return update(update, null);
            }

            @Override
            public Update update(Update update, Digest partner) {
                final var builder = Update.newBuilder();
                if (isSilent()) {
                    return builder.build();
                }
                hear(update.getMissingsList().stream().mapToInt(Missing::getEpoch));
                final var haves = new HashMap<Adder, Have>();
                update.getMissingsList().forEach(missing -> {
                    var epoch = epochFor(missing, seatOf(partner));
                    if (epoch != null) {
                        if (epoch.adder().updateFrom(missing, seatOf(partner))) {
                            lacking.run();
                        }
                        haves.put(epoch.adder(), missing.getHaves());
                    }
                });
                answerLast(haves, builder);
                journal.sync();
                return builder.build();
            }

            @Override
            public void updateFrom(Update update) {
                updateFrom(update, null);
            }

            @Override
            public boolean isAhead(Update update) {
                return !isSilent() && update.getMissingsList().stream().anyMatch(missing -> {
                    final var epoch = retreiveEpoch(missing.getEpoch());
                    return epoch != null && epoch.adder().isPassedBy(missing.getHaves().getOutputList());
                });
            }

            @Override
            public long progress() {
                return epochs.values().stream().mapToLong(e -> e.adder().outputs()).sum();
            }

            @Override
            public void updateFrom(Update update, Digest partner) {
                if (isSilent()) {
                    return;
                }
                update.getMissingsList().forEach(missing -> {
                    var epoch = epochFor(missing, seatOf(partner));
                    if (epoch != null) {
                        epoch.adder().updateFrom(missing, seatOf(partner));
                    }
                });
            }
        };
    }

    /** @return the partner's index in the committee, or -1 if it is unknown or its connection does not prove who it is */
    private short seatOf(Digest partner) {
        return partner == null ? -1 : config.seats().getOrDefault(partner, (short) -1);
    }

    /** Whether this has nothing to say or hear: it has not caught up with its log yet, or has been stopped */
    private boolean isSilent() {
        return restoring || stopped;
    }

    /**
     * Add what the partner lacks of each epoch to a response which has all else in it, and ask for what this member lacks
     * of others. The epochs there is no room for wait for another exchange: they are drawn at random, and there is always
     * room for some.
     */
    private static void answer(Map<Adder, Have> partners, List<epoch> asked, Update.Builder response) {
        final var room = new Room();
        room.reserve(response.build());
        final var own = new HashMap<Adder, Have>();
        Room.offer(partners.keySet(), adder -> {
            var mine = adder.have();
            if (room.forHave(mine)) {
                own.put(adder, mine);
            }
        });
        Room.offer(asked, e -> {
            var mine = e.adder().have();
            if (room.forHave(mine)) {
                response.addMissings(Missing.newBuilder().setEpoch(e.id()).setHaves(mine));
            }
        });
        Room.offer(own.entrySet(), e -> response.addMissings(
        e.getKey().updateFor(partners.get(e.getKey()), e.getValue(), room)));
    }

    /**
     * Add what the partner lacks of each epoch to the last message of an exchange. Nothing comes back for it, so it does not
     * say what this member has, and has nothing in it if the partner lacks nothing: it is not sent then.
     */
    private static void answerLast(Map<Adder, Have> partners, Update.Builder last) {
        final var room = new Room();
        Room.offer(partners.entrySet(), e -> {
            final var lacked = e.getKey().lackedBy(e.getValue(), room);
            if (lacked.getUnitsCount() + lacked.getPrevotesCount() + lacked.getCommitsCount() > 0) {
                last.addMissings(lacked);
            }
        });
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (restoring) {
            restore();
        } else {
            newEpoch(0);
            creator.start();
        }
        if (config.slowestPaceMs() > 0) {
            pacer = threads.newThread(this::pace);
            pacer.start();
        }
    }

    /**
     * Have the creator look again when there is something to say, and when its last unit gets old enough. All else that ends
     * a rest comes with a unit. What is told while the creator looks is seen by the next look.
     */
    private void pace() {
        while (started.get()) {
            var rest = TimeUnit.MILLISECONDS.toNanos(config.slowestPaceMs());
            try {
                rest = creator.wake();
            } catch (Throwable e) { // without this thread the member would only follow the others
                if (stopped && e instanceof ClosedLogException) {
                    log.trace("Stopped: {} on: {}", e.getMessage(), config.logLabel());
                } else {
                    log.error("Error making a unit on: {}", config.logLabel(), e);
                }
            }
            try {
                if (wake.tryAcquire(rest, TimeUnit.NANOSECONDS)) {
                    wake.drainPermits();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Take up what this member wrote down before it stopped. The epochs are opened one after the other, each once all
     * that was written of those before it has been taken up, so the preblocks come as they did then. Until this is done
     * nothing is taken from a peer, as this member does not know yet what it has voted for.
     */
    private void restore() {
        final var byEpoch = new TreeMap<Integer, List<LogEntry>>();
        journal.entries()
               .stream()
               .filter(e -> e.getEntryCase() != LogEntry.EntryCase.NOTE)
               .forEach(e -> byEpoch.computeIfAbsent(e.getEpoch(), _ -> new ArrayList<>()).add(e));
        final var units = new ArrayList<Unit>();
        restored = units;
        final var given = new HashSet<Integer>();
        byEpoch.forEach((epoch, entries) -> {
            if (entries.stream().anyMatch(LogEntry::hasGiven)) {
                given.add(epoch);
            }
            if (entries.stream().anyMatch(e -> e.hasGiven() || e.hasOrdered())) {
                recorded.add(epoch);
            }
        });
        journal.sync(); // what is read again has to be synced
        final var newest = byEpoch.isEmpty() ? 0 : byEpoch.lastKey();
        for (int e = 0; e <= newest; e++) {
            final var open = newEpoch(e);
            // First, so that what the units of this member give of it is known already
            if (given.contains(e)) {
                giveOwn(e);
            }
            open.adder().restore(byEpoch.getOrDefault(e, List.of()));
        }
        if (given.contains(newest)) {
            newEpoch(newest + 1); // as it was when this member had been given the last
        }
        restored = null;
        final var own = units.stream().filter(u -> u.creator() == config.pid()).toList();
        log.info("Restored epoch: {} units: {} own: {} on: {}", newest, units.size(), own.size(), config.logLabel());
        if (own.isEmpty()) {
            creator.start();
        } else {
            noMoreOwnUnitsBefore(own.stream().mapToInt(Unit::epoch).max().getAsInt());
            lastRestored = own.getLast();
            creator.restore(own);
        }
        final var from = own.isEmpty() ? 0 : own.getLast().epoch();
        restoring = false;
        units.stream().filter(u -> u.epoch() >= from).forEach(this::consume);
    }

    /**
     * Whether what this member puts into its units now is not ordered soon, or not at all: it waits, or it has restarted and
     * is not in the epoch yet that others are in. Those have ended the epochs before without its units. It does not know
     * that until it has heard from one of them.
     * <p>
     * What they name is not proven, and one can name an epoch that nobody is in. That has no effect any more once a unit is
     * ordered that this member has made since the restart.
     */
    public boolean isBehind() {
        return creator.isWaiting() || catchingUp;
    }

    /** The epochs that a peer names in a message which names the newest it is in */
    private void hear(IntStream epochs) {
        if (!catchingUp) {
            return;
        }
        final var newest = epochs.max();
        if (newest.isPresent() && !creator.isBefore(named.accumulateAndGet(newest.getAsInt(), Math::max))) {
            log.info("Caught up in epoch: {} on: {}", named, config.logLabel());
            catchingUp = false;
        }
    }

    private boolean isMadeSinceRestart(Unit u) {
        final var last = lastRestored;
        return !restoring && u.creator() == config.pid() && (last == null || u.epoch() > last.epoch()
        || u.epoch() == last.epoch() && u.height() > last.height());
    }

    /**
     * Whether this member may make units of the epoch. It may not if it would halt when the one after it opens: were it one
     * of the quorum that ends this one, more than f could halt. A member whose epoch was closed on it orders no more, so it
     * soon enters none
     */
    private boolean mayEnter(int epoch) {
        return epoch - order.epoch() <= config.epochsHeld() - 2;
    }

    /** All of an epoch has been ordered: have the creator look whether it may go on, not on this thread */
    private void resume(Unit timing) {
        try {
            consumer.execute(new UnitTask(timing, _ -> {
                if (started.get()) {
                    creator.resume();
                }
            }));
        } catch (RejectedExecutionException e) {
            // ignore
        }
    }

    /** Have the creator look at a unit which was output */
    private void consume(Unit u) {
        try {
            consumer.execute(new UnitTask(u, unit -> {
                if (!started.get()) {
                    return;
                }

                // the creator already knows about units created by this node.
                if (unit.creator() != config.pid()) {
                    if (creator.consume(unit)) {
                        wake.release(); // the pacer may be waiting for the slowest pace
                    }
                }
            }));
        } catch (RejectedExecutionException e) {
            // ignore
        }
    }

    /**
     * To be told before the start: the threads that handle units count among those of the component whose scheduler this is,
     * so that it can wait for them. See {@link Threads}
     */
    public void startThreadsWith(ScheduledExecutorService scheduler) {
        consumer = Threads.pool(scheduler, consumerName, config.consumerThreadCount(), new PriorityBlockingQueue<>(),
                                Ethereal::refused);
        threads = Threads.factory(scheduler, consumerName);
    }

    public void stop() {
        if (!started.compareAndSet(true, false)) {
            return;
        }
        stopped = true; // what a partner still answers is not for this any more
        log.trace("Stopping Ethereal on: {}", config.logLabel());
        completeIt(currentEpoch.get());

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

        try {
            if (giving.tryLock(config.shutdownDrainTimeoutMillis(), TimeUnit.MILLISECONDS)) {
                giving.unlock();
            } else {
                log.warn("Still taking an epoch from others on: {}", config.logLabel());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        final var pacing = pacer;
        if (pacing != null && pacing != Thread.currentThread()) {
            wake.release();
            try {
                pacing.join(config.shutdownDrainTimeoutMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        creator.stop();
        // Closed under the lock: a message still on its way must not open an epoch which nothing would close
        final List<epoch> open;
        synchronized (epochs) {
            closed = true;
            open = new ArrayList<>(epochs.values());
            epochs.clear();
        }
        open.forEach(epoch::close);
        journal.close();
        failed.clear();
        lastTiming.clear();
        unordered.clear();
        carrying.clear();
        log.trace("Ethereal stopped on: {}", config.logLabel());
    }

    private epoch createEpoch(int epoch) {
        Dag dg = new DagImpl(config, epoch);
        final Consumer<List<Unit>> handleTimingRounds = this::handleTimingRound;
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

            // Before the round it may be ordered with
            if (config.slowestPaceMs() > 0 && !u.dealing() && u.level() < config.lastLevel() && !u.data().isEmpty()) {
                carrying.put(u.hash(), u.epoch());
            }
            try {
                // Synchronize timing round selection to prevent duplicate outputs
                synchronized (timingLock) {
                    final var current = lastTU.get();
                    final var next = ext.chooseNextTimingUnits(current, handleTimingRounds);
                    lastTU.set(next);  // Simple set is safe within synchronized block
                }
            } finally {
                // Also when the consumer of the preblocks failed: the unit has been taken. A member that restores itself
                // and does not know it for its own would make a second one in its place.
                // Keep consumer execution outside synchronized block to maintain async behavior
                final var before = restored;
                if (before != null) {
                    before.add(u);
                } else {
                    consume(u);
                }
            }
        });
        final var adder = new Adder(epoch, dg, maxSerializedSize, config, failed, verifiers, blacklistStore, metrics,
                                    vouches, journal, this::tell);
        return new epoch(epoch, dg, adder, new AtomicBoolean(true));
    }

    private void finishEpoch(int epoch) {
        getEpoch(epoch).noMoreUnits();
    }

    private epochWithNewer getEpoch(int epoch) {
        // The current id is read first: an epoch created between the two reads is then answered as newer, and newEpoch
        // returns it. Read the other way round it is neither there nor newer, and this node's own unit is lost
        final var currentId = currentEpoch.get();
        final epoch e = epochs.get(epoch);
        return new epochWithNewer(e, epoch > currentId);
    }

    /**
     * An ordered round of units from the Extender of some epoch. The last round of an epoch gives its timing unit to the
     * creator at once (to produce signature shares); the preblocks are produced in the order of the epochs, by
     * {@link EpochOrder}.
     */
    private void handleTimingRound(List<Unit> round) {
        var timingUnit = round.getLast();
        round.forEach(u -> carrying.remove(u.hash()));

        if (timingUnit.level() >= config.lastLevel()) {
            log.trace("Last Timing: {}  on: {}", timingUnit, config.logLabel());
            lastTiming.add(timingUnit);
            finishEpoch(timingUnit.epoch());
        }
        order.offer(round);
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
            // Before others can have it, and so before it can be output. From the last level on the data is this member's
            // share of the end of the epoch
            if (lostAction != null && !unit.dealing() && unit.level() < config.lastLevel() && !unit.data().isEmpty()) {
                unordered.put(unit.hash(), unit);
            }
            ep.adder().produce(unit);
            log.debug("Produced: {} {}", unit, config.logLabel());
            // A dealing says this member has left the epoch before. Until then it goes on making units of it, also after
            // it has published its share of its end
            if (unit.dealing()) {
                noMoreOwnUnitsBefore(unit.epoch());
                carrying.values().removeIf(epoch -> epoch < unit.epoch());
            }
            if (unit.dealing() && !restoring) {
                // The creator is in this epoch from now on, and has ignored what was output of it before. Of the next it
                // needs the first units, by which it moves on
                giveAgain(ep, _ -> true);
                giveAgain(epochs.get(unit.epoch() + 1), Unit::dealing);
            }
        } else {
            log.warn("Unable to retrieve epoch for own unit, dropped. creator: {} epoch: {} height: {} level: {} on: {}",
                      unit.creator(), unit.epoch(), unit.height(), unit.level(), config.logLabel());
        }
    }

    private boolean arePast(int epoch, int level) {
        final var in = epochs.get(epoch);
        return in != null && in.adder().arePast(level);
    }

    /** Have the creator look at the units of the epoch which have been output */
    private void giveAgain(epoch epoch, Predicate<Unit> which) {
        if (epoch != null) {
            epoch.dag().iterateUnits(u -> {
                if (which.test(u)) {
                    consume(u);
                }
                return true;
            });
        }
    }

    // More than one if this member passes over epochs it had lost
    private void noMoreOwnUnitsBefore(int epoch) {
        epochs.values().stream().filter(e -> e.id() < epoch).forEach(e -> e.adder().noMoreOwnUnits());
    }

    /** The oldest epoch this member still has the units and votes of */
    private int oldest() {
        return Math.max(0, currentEpoch.get() - config.epochsHeld() + 1);
    }

    /** Write down what was ordered in an epoch, before it counts as ordered */
    private void record(int epoch, OrderedEpoch all) {
        if (recorded.isEmpty() || !recorded.remove(epoch)) {
            journal.append(LogEntry.newBuilder().setEpoch(epoch).setOrdered(all).build());
        }
    }

    /** This epoch, and those before it, are not to be had any more, except from those who have ordered them */
    private void lost(int newest) {
        order.lost(newest);
        passOver();
    }

    /** If the creator is in an epoch that is lost, give it the first units of the one it can go on in */
    private void passOver() {
        final var next = order.reachable();
        if (next > 0 && !restoring && creator.isBefore(next)) {
            giveAgain(epochs.get(next), Unit::dealing);
        }
    }

    /** Take an epoch from this member's own log, false if it is not there */
    private boolean giveOwn(int epoch) {
        journal.sync();
        final var ordered = records.order(epoch);
        return ordered.isPresent() && give(epoch, ordered.get(), records.units(epoch), true);
    }

    /** Take an epoch that others have given to this member */
    private boolean give(int epoch, OrderedEpoch ordered, List<PreUnit_s> units) {
        return give(epoch, ordered, units, false);
    }

    /** {@link #stop} waits for this, as it hands rounds on */
    private boolean give(int epoch, OrderedEpoch ordered, List<PreUnit_s> units, boolean own) {
        giving.lock();
        try {
            return !stopped && takeAll(epoch, ordered, units, own);
        } finally {
            giving.unlock();
        }
    }

    private boolean takeAll(int epoch, OrderedEpoch ordered, List<PreUnit_s> units, boolean own) {
        if (!order.agrees(epoch, ordered)) {
            log.error("Epoch: {} was not ordered by the others as it was here, this member cannot go on, on: {}", epoch,
                      config.logLabel());
            return false;
        }
        if (!own) {
            // First the units: if this stops before the entry which names them, it asks for them again
            units.forEach(u -> journal.append(LogEntry.newBuilder().setEpoch(epoch).setTaken(u).build()));
            journal.append(LogEntry.newBuilder().setEpoch(epoch).setGiven(ordered).build());
            journal.sync();
        }
        final var rounds = OrderedEpochs.rounds(ordered, units, config.digestAlgorithm(), config.nProc());
        openUntil(epoch);
        if (!order.give(epoch, rounds)) {
            return true; // it is ordered already
        }
        log.info("Epoch: {} taken from {} on: {}", epoch, own ? "the log" : "others", config.logLabel());
        if (!restoring) {
            // It has ended, as it was lost, so there is one after it
            openUntil(epoch + 1);
            passOver();
        }
        return true;
    }

    private void openUntil(int epoch) {
        for (int e = currentEpoch.get() + 1; e <= epoch; e++) {
            newEpoch(e);
        }
    }

    /**
     * newEpoch creates and returns a new epoch object with the given EpochID. If the epoch already exists, return it.
     * <p>
     * A node reaches an epoch by several roads at once, its own unit and its peers' gossip, so the test and the
     * registration are one step. A second instance would replace the first, and a unit put into the first would never be
     * sent to anyone.
     */
    private epoch newEpoch(int epoch) {
        final epoch e;
        final epoch prev;
        final Map<Short, Missing> first;
        synchronized (epochs) {
            if (closed || epoch != currentEpoch.get() + 1) {
                return epochs.get(epoch);
            }
            e = createEpoch(epoch);
            epochs.put(epoch, e);
            prev = epochs.remove(epoch - config.epochsHeld());
            currentEpoch.set(epoch);
            dealers.clear();
            first = Map.copyOf(early);
            early.clear();
        }
        log.trace("new epoch created: {} on: {}", epoch, config.logLabel());
        if (prev != null) {
            prev.close();
            order.closed(prev.id());
            passOver();
        }
        // the order first: a member which does not lag is told that the epoch begins before it is told that it opened
        order.opened(epoch);
        if (newEpochAction != null) {
            newEpochAction.accept(epoch);
        }
        first.forEach((member, missing) -> {
            try {
                e.adder().updateFrom(missing, member);
            } catch (RuntimeException malformed) {
                // The epoch may be opened by this member's own first unit, and no other member may keep that from being made
                log.warn("Cannot take the first unit of: {} for epoch: {} on: {}", member, epoch, config.logLabel(),
                         malformed);
            }
        });
        return e;
    }

    /**
     * The epoch of this id, if it is open. A peer naming a later one opens nothing, except epoch 0 where there is none.
     */
    private epoch retreiveEpoch(int epoch) {
        final var currentId = currentEpoch.get();
        final epoch e = epochs.get(epoch);
        if (e != null && epoch == e.id()) {
            return e;
        }
        if (e == null && currentId == -1 && epoch == 0) {
            // CRITICAL: Delegate to newEpoch() to ensure currentEpoch is updated
            // and newEpochAction callback is invoked.
            return newEpoch(epoch);
        }
        if (epoch > currentId) {
            overtaken = currentId;
        }
        return null;
    }

    /**
     * The epoch a peer's message is for. A message for the epoch after the current one opens it only if it, with those
     * before it, carries the first units of f+1 members; then the epoch takes what its window admits.
     * Until then nothing of it is kept but who dealt, and what each member says of its own first unit:
     * that is taken once the epoch opens. Nothing is marked failed, and gossip brings the rest again. If
     * that drops an epoch not wholly ordered here, an honest member among them has dropped it too, and
     * {@link #countFarDealers} has said that this member has halted.
     */
    private epoch epochFor(Missing missing, short partner) {
        final var id = missing.getEpoch();
        final var open = retreiveEpoch(id);
        if (open != null) {
            return open;
        }
        if (id > currentEpoch.get()) {
            countFarDealers(missing, id);
        }
        if (id != currentEpoch.get() + 1) {
            if (id > currentEpoch.get()) {
                lacking.run();
            }
            return null;
        }
        final var counted = new BitSet();
        synchronized (epochs) {
            counted.or(dealers);
        }
        // signatures are verified outside the lock, and only as many as are still needed
        for (var u : missing.getUnitsList()) {
            if (counted.cardinality() > config.toleranceLevel()) {
                break;
            }
            final var creator = dealerOf(u, id, counted);
            if (creator >= 0) {
                counted.set(creator);
            }
        }
        synchronized (epochs) {
            // the current epoch only rises, so if the id is still the next one, those counted are dealers of it
            if (closed || id != currentEpoch.get() + 1) {
                return epochs.get(id);
            }
            dealers.or(counted);
            if (dealers.cardinality() <= config.toleranceLevel()) {
                final var dealing = partner >= 0 && dealers.get(partner) ? dealingOf(missing, partner) : null;
                if (dealing == null || early.putIfAbsent(partner, dealing) != null) {
                    lacking.run();
                }
                return null;
            }
        }
        return newEpoch(id);
    }

    /**
     * Whether this member names the epoch in its gossip. One it is done with is left to the peers which are not: it
     * answers those which name it, votes on the units they have made of it, and does not ask for more. Besides the
     * two newest it names only the first it is not done with, as the next is of no use to it before: so the size of a
     * message does not grow with the epochs held.
     */
    private boolean isNamed(int epoch, int current) {
        return epoch >= current - 1 || epoch == order.epoch();
    }

    /**
     * Whether one who has opened the far epoch no longer holds the first which is neither wholly ordered here nor known
     * to be lost
     */
    private boolean isOutOfReach(int far) {
        return currentEpoch.get() >= 0 && far >= order.firstWanted() + config.epochsHeld();
    }

    /**
     * The first units of an epoch out of reach. Once f+1 members have dealt such epochs one of them is honest, and no
     * longer holds the first that this member lacks. It is lost then, and those after it which that one does not hold
     * either. Nothing else is done with the units.
     */
    private void countFarDealers(Missing missing, int id) {
        if (!isOutOfReach(id)) {
            return;
        }
        final var counted = new BitSet();
        synchronized (epochs) {
            for (int i = 0; i < farthest.length; i++) {
                counted.set(i, farthest[i] >= id);
            }
        }
        final var known = counted.cardinality();
        for (var u : missing.getUnitsList()) {
            if (counted.cardinality() > config.toleranceLevel()) {
                break;
            }
            final var creator = dealerOf(u, id, counted);
            if (creator >= 0) {
                counted.set(creator);
            }
        }
        if (counted.cardinality() == known) {
            return;
        }
        final int newest;
        synchronized (epochs) {
            if (closed) {
                return;
            }
            counted.stream().forEach(i -> farthest[i] = Math.max(farthest[i], id));
            final var sorted = farthest.clone();
            Arrays.sort(sorted);
            newest = sorted[sorted.length - 1 - config.toleranceLevel()];
        }
        if (newest >= config.epochsHeld()) {
            lost(newest - config.epochsHeld());
        }
    }

    /**
     * What a member says of its own first unit: that, its vote for it and its commit to it, or null. It is no more than that, as
     * it is checked by the thread that opens the epoch, which may be the one that makes this member's units. It says all
     * three at once and only once. If a member is down the others need the commit of each, and would wait for gossip
     * <p>
     * So what is kept is at most one unit and two votes of each of f members, all for the epoch after the current one. The
     * votes are not checked here. The Adder checks them as any that come, and counts one of a member once
     */
    private Missing dealingOf(Missing missing, short partner) {
        final var id = PreUnit.id(0, partner, missing.getEpoch());
        return missing.getUnitsList()
                      .stream()
                      .filter(u -> u.getId() == id && u.getSerializedSize() <= maxSerializedSize)
                      .findFirst()
                      .map(u -> {
                          final var dealing = Missing.newBuilder().setEpoch(missing.getEpoch()).addUnits(u);
                          missing.getPrevotesList()
                                 .stream()
                                 .filter(v -> v.getVote().getUnit() == id && v.getVote().getSource() == partner
                                 && v.getSerializedSize() <= VOTE_SIZE)
                                 .findFirst()
                                 .ifPresent(dealing::addPrevotes);
                          missing.getCommitsList()
                                 .stream()
                                 .filter(c -> c.getCommit().getUnit() == id && c.getCommit().getSource() == partner
                                 && c.getSerializedSize() <= VOTE_SIZE)
                                 .findFirst()
                                 .ifPresent(dealing::addCommits);
                          return dealing.build();
                      })
                      .orElse(null);
    }

    /** The member, not among those counted, whose signed first unit of the epoch this is, or -1 */
    private int dealerOf(PreUnit_s u, int epoch, BitSet counted) {
        final var id = PreUnit.decode(u.getId());
        final var creator = id.creator();
        if (id.height() != 0 || id.epoch() != epoch || creator < 0 || creator >= config.nProc()
        || counted.get(creator) || blacklistStore.isBlacklisted(creator) || u.toByteString().size() > maxSerializedSize) {
            return -1;
        }
        // Unlike the Adder, which takes a unit where there is no verifier for its creator, this counts none
        if (verifiers == null || creator >= verifiers.length || verifiers[creator] == null) {
            return -1;
        }
        try {
            final var unit = PreUnit.from(u, config.digestAlgorithm());
            return unit.verify(verifiers) && EpochProofBuilder.epochProof(unit, config.WTKey()) ? creator : -1;
        } catch (RuntimeException e) {
            log.debug("Malformed dealing from: {} of epoch: {} on: {}", creator, epoch, config.logLabel(), e);
            return -1;
        }
    }

    /**
     * Whether a peer has named an epoch after the current one. If so this member asks for the next: by that it gets the
     * dealings which open it, also from a peer which is further on and no longer names it.
     */
    private boolean isOvertaken(int current) {
        return current >= 0 && overtaken == current && !isOutOfReach(current + 1);
    }

    /** What a member which holds nothing of an epoch says it has of it, so that a peer sends all it has */
    private static Have nothingOf(int epoch) {
        final var none = new DigestBloomFilter(Entropy.nextBitsStreamLong(), 1, 0.01).toBff();
        return Have.newBuilder()
                   .setEpoch(epoch)
                   .setHaveCommits(none)
                   .setHavePreVotes(none)
                   .setHaveUnits(none)
                   .build();
    }

    /**
     * retrieveEpoch returns an epoch for the given preunit. If the preunit comes from a future epoch, it is checked for
     * new epoch proof. Only this member's own units come this way: its dealing opens the next epoch. With the default
     * {@link WeakThresholdKey} the proof check verifies nothing; what keeps a peer from moving this member on is the f+1
     * dealings of {@link #epochFor}.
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
