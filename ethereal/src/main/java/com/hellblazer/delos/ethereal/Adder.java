/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.bloomFilters.BloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.ethereal.memberships.comm.EtherealMetrics;
import com.hellblazer.delos.ethereal.proto.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static com.hellblazer.delos.ethereal.Creator.parentsOnPreviousLevel;
import static com.hellblazer.delos.ethereal.PreUnit.id;

/**
 * Implements the chain Reliable Broadcast of Aleph with comprehensive Byzantine replay protection.
 * <p>
 * The public methods of the Adder correspond to the gossip replication protocol actions.
 * <p>
 * <b>Message Replay Protection Mechanisms:</b>
 * <p>
 * Ethereal defends against message replay attacks using multiple coordinated strategies:
 * <ul>
 *   <li><b>Monotonic Sequence Numbers</b>: Units contain monotonically increasing round numbers
 *       and heights. Nodes reject units with round/height values that violate monotonicity or
 *       represent already-processed states.</li>
 *   <li><b>Cryptographic Signatures</b>: Each unit is signed by its creator using Stereotomy (KERI)
 *       identity. Signatures are verified before acceptance, preventing forgery and ensuring
 *       authenticity.</li>
 *   <li><b>Equivocation Detection</b>: The {@code unitsByCreatorHeight} map tracks units by
 *       (creator, height) pairs. If a Byzantine node produces multiple different units with the
 *       same (creator, height), equivocation is detected and the creator is blacklisted.</li>
 *   <li><b>Byzantine Blacklisting</b>: The {@code blacklistStore} persistently records equivocating
 *       creators across epochs. The votes of one blacklisted are ignored from then on, and
 *       a unit of its is taken only once an honest member has committed it.</li>
 *   <li><b>Bloom Filters</b>: Efficient probabilistic data structures check if units have been
 *       previously processed without requiring expensive map lookups. Reduces replay check overhead
 *       from O(n) to O(1) expected time.</li>
 *   <li><b>Bounded Signature Caches</b>: The {@code signedCommits} and {@code signedPrevotes} maps
 *       use bounded LRU caches ({@link Config#replayCacheSize()}), so that no one can exhaust the memory with
 *       votes. By default the size follows from the number of members and levels, and is that of four epochs but
 *       a million votes at most. This holds one epoch, so its votes do not evict each other with up to 170 members and
 *       33 levels. This member's own are never evicted.</li>
 *   <li><b>Cascade Failure Recovery</b>: The {@code transientFailures} map tracks units with
 *       temporary issues (missing parents, network delays) separately from permanent Byzantine
 *       failures. Prevents cascading rejections of valid units during transient network partitions.</li>
 * </ul>
 * <p>
 * <b>Defense-in-Depth Strategy:</b>
 * <p>
 * Replay protection operates in layers:
 * <ol>
 *   <li><b>Blacklist check</b> (fastest): O(1) rejection of known Byzantine actors</li>
 *   <li><b>Bloom filter check</b>: O(1) probabilistic duplicate detection</li>
 *   <li><b>Equivocation check</b>: O(1) map lookup for (creator, height) conflicts</li>
 *   <li><b>Signature verification</b> (slowest): Cryptographic validation only for novel units</li>
 * </ol>
 * <p>
 * This layering ensures that expensive cryptographic operations are only performed on units that
 * pass all fast-path checks, preventing computational DoS attacks.
 * <p>
 * <b>Timing and Freshness:</b>
 * <p>
 * Unlike timestamp-based replay protection (which requires clock synchronization), Ethereal uses
 * logical clocks (round numbers, heights) that advance deterministically based on consensus progress.
 * This provides replay protection without timing assumptions, preserving asynchronous safety.
 * <p>
 * <b>Implementation References:</b>
 * <ul>
 *   <li>{@link #unitsByCreatorHeight} - Equivocation detection (line 67)</li>
 *   <li>{@link #blacklistStore} - Byzantine blacklisting (line 70)</li>
 *   <li>{@link #signedCommits}, {@link #signedPrevotes} - Bounded caches (lines 56-57)</li>
 *   <li>{@link #transientFailures} - Cascade recovery (line 73)</li>
 * </ul>
 * <p>
 * For architectural context, see {@code ethereal/README.md} sections on:
 * <ul>
 *   <li>Unit Structure (monotonic rounds/heights)</li>
 *   <li>Validity Requirements (signature verification, no equivocation)</li>
 *   <li>Byzantine Fault Tolerance (3f+1 threshold)</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class Adder {

    /**
     * What a member signs for a vote begins with these. A prevote and a commit are otherwise the same bytes, so that one could be
     * passed off as the other. Members which do not agree on them refuse each other's votes.
     */
    private static final ByteString PREVOTE = ByteString.copyFromUtf8("ethereal.prevote:");
    private static final ByteString COMMIT  = ByteString.copyFromUtf8("ethereal.commit:");
    /** The most bytes of a signature that is kept without a check. No algorithm makes one as large */
    private static final int        LARGEST_SIGNATURE = 512;
    /** In place of when a vote came: its signature is not valid */
    private static final long       REFUTED           = -1;

    private static final Logger                     log                = LoggerFactory.getLogger(Adder.class);
    private static final int                        MAX_COLLECTION_SIZE = 100_000; // Prevent DoS via collection exhaustion

    private final        Map<Digest, Set<Short>>    commits         = new TreeMap<>();
    private final        Config                     conf;
    private final        Dag                        dag;
    private final        int                        epoch;
    private final        Set<Digest>                failed;
    private final        ReentrantReadWriteLock     lock            = new ReentrantReadWriteLock(true);
    private final        Predicate<Missing>         news;
    private              Missing.Builder            made; // since the lock was taken, null if nothing. Guarded by it
    private final        List<Digest>               madeNames       = new ArrayList<>(); // of what was made. Guarded by it
    private final        int                        maxSize;
    private final        EtherealMetrics            metrics;
    private final        Map<Long, List<Waiting>>   missing         = new TreeMap<>();
    private final        Map<Digest, Set<Short>>    prevotes        = new TreeMap<>();
    // CRITICAL (Delos-0s4b): Bounded LRU caches prevent Byzantine DoS via signature flooding
    private final        Map<Digest, SignedCommit>  signedCommits;
    private final        Map<Digest, SignedPreVote> signedPrevotes;
    private final        Names                      namesOfCommits;
    private final        Names                      namesOfPrevotes;
    private final        Names                      namesOfUnits;
    private final        int                        toleranceLevel;
    private final        int                        quorum;
    /**
     * The votes that came from the member that cast them, and so count without a check of the signature, and when they came.
     * REFUTED once the signature was found not to be valid. Such a vote still counts here, as its member did cast it, but
     * no other can be shown it
     */
    private final        Map<Digest, Long>          unproven        = new ConcurrentHashMap<>();
    private final        long                       started         = System.nanoTime();
    /** What its own member has sent to all others a moment ago, and until when it is left to that. See {@link #isOnItsWay} */
    private final        Map<Digest, Long>          onItsWay        = new ConcurrentHashMap<>();
    private volatile     long                       forgotten; // when those that have arrived were last removed from it
    /** The heights of each creator at which this member has given its one prevote */
    private final        Map<Short, BitSet>         prevoted        = new HashMap<>();
    private final        Verifier[]                 verifiers;
    private final        Predicate<ByteString>      vouches;
    private final        ConsensusLog               journal;
    // The units held whose data this process does not vouch for, see vouchedLater()
    private final        Map<Digest, Unvouched>     unvouched       = new HashMap<>();
    private final        Map<Digest, Waiting>       waiting         = new TreeMap<>();
    private final        Map<Long, Waiting>         waitingById     = new TreeMap<>();
    private final        Map<Digest, Waiting>       waitingForRound = new TreeMap<>();
    private volatile     int                        round           = 0;
    // Set once this member makes no more units of this epoch. The round, which its own units advanced, then follows the
    // height that f+1 members have reached in the dag, so an honest one among them has: a member alone moves it no
    // further than one past that
    private              boolean                         noMoreOwnUnits;
    // A creator's units are taken at the WINDOW heights which follow what the dag holds of its chain in this epoch, and no
    // others. The window moves only as the dag gains the first of them, so the unit it is waiting for always has room,
    // whatever else the creator sends and in whatever order. A unit further on is deferred: nothing of it is kept, and as
    // have() does not name it, it is offered again. There is one unit per (creator, height), see
    // unitsByCreatorHeight, so no more than WINDOW units of a creator wait. This bounds their number, not their size.
    private static final int                        WINDOW          = 3;

    /** The most that a filter naming the votes, or the units, held may take. A response has three for each epoch */
    static final int VOTE_FILTER_BYTES = 160 * 1024;

    /**
     * One in so many answers for each member looks for all votes in the partner's filters, also for those whose sums are the
     * same. In a round there are two answers for each, so this happens every second round at some partner
     */
    private static final int CHECKS_OF_ALL = 4;

    /** The most updates that go by before this process asks again whether it vouches for a unit */
    private static final int                        MAX_UPDATES_UNASKED = 64;
    private final        int[]                      firstMissing;    // the lowest height the dag lacks, by creator
    private final        BitSet                     deferred        = new BitSet(); // creators with a unit deferred
    // A vote may name any digest, so a member could fill the vote maps with digests of units which do not exist. A
    // digest recorded while its unit is not held is charged to the member whose vote first named it, and a member is
    // charged for at most its share of the room. A digest already recorded, or whose unit is held, takes any vote.
    // What the maps hold is therefore bounded by the units waiting plus one share of the room for each member.
    private final        Charges                    prevoteCharges;
    private final        Charges                    commitCharges;

    // CRITICAL (Delos-wfz7): Track units by (creator, height) to detect equivocation
    // Byzantine nodes may produce multiple units with same (creator, height) but different content
    private final        Map<Short, Map<Integer, Digest>>  unitsByCreatorHeight = new HashMap<>();
    // CRITICAL (Delos-d1gy): Blacklist store is shared across epochs and persisted
    // Once equivocation is detected, votes from that creator are rejected, and a unit of its is taken only once an honest
    // member has committed it
    private final        BlacklistStore             blacklistStore;
    // CASCADE FAILURE RECOVERY (Delos-7p41): Track units with transient failures to retry before cascading
    // Maps hash -> Waiting for units experiencing transient failures (missing parents, network issues)
    private final        Map<Digest, Waiting>       transientFailures = new TreeMap<>();

    public Adder(int epoch, Dag dag, int maxSize, Config conf, Set<Digest> failed, Verifier[] verifiers,
                 BlacklistStore blacklistStore) {
        this(epoch, dag, maxSize, conf, failed, verifiers, blacklistStore, null);
    }

    public Adder(int epoch, Dag dag, int maxSize, Config conf, Set<Digest> failed, Verifier[] verifiers,
                 BlacklistStore blacklistStore, EtherealMetrics metrics) {
        this(epoch, dag, maxSize, conf, failed, verifiers, blacklistStore, metrics, _ -> true);
    }

    /**
     * @param vouches - whether this process vouches for the data of a unit another process created. It withholds its
     *                prevote from a unit it does not vouch for. A unit needs the prevotes of a quorum, so data that no
     *                correct process vouches for never enters the DAG of any of them. When a quorum prevotes for a unit
     *                this process does not vouch for, this process commits to it like the others, so a different answer
     *                does not make the DAGs differ. It can keep the quorum from being reached, and with it every later
     *                unit of that creator in the epoch. The answer is therefore asked for again while the prevote is
     *                withheld, and must come to be the same at all correct processes. Called without the lock held.
     */
    public Adder(int epoch, Dag dag, int maxSize, Config conf, Set<Digest> failed, Verifier[] verifiers,
                 BlacklistStore blacklistStore, EtherealMetrics metrics, Predicate<ByteString> vouches) {
        this(epoch, dag, maxSize, conf, failed, verifiers, blacklistStore, metrics, vouches, ConsensusLog.NONE, _ -> false);
    }

    /**
     * @param journal - what this member's units and votes are written to, before the lock is released and so before a
     *                peer can be told of them
     * @param news    - told of the units and votes this member makes, when it has made them and without the lock held.
     *                What the journal has of them may not be on the disk yet. Says whether it sends them to all others
     */
    Adder(int epoch, Dag dag, int maxSize, Config conf, Set<Digest> failed, Verifier[] verifiers,
          BlacklistStore blacklistStore, EtherealMetrics metrics, Predicate<ByteString> vouches,
          ConsensusLog journal, Predicate<Missing> news) {
        this.news = news;
        this.journal = journal;
        this.vouches = vouches;
        this.epoch = epoch;
        this.dag = dag;
        this.conf = conf;
        this.failed = failed;
        this.verifiers = verifiers;
        this.toleranceLevel = conf.toleranceLevel();
        this.quorum = conf.quorum();
        this.maxSize = maxSize;
        this.blacklistStore = blacklistStore;
        this.metrics = metrics;
        var share = MAX_COLLECTION_SIZE / conf.nProc();
        this.firstMissing = new int[conf.nProc()];
        this.prevoteCharges = new Charges(conf.nProc(), share);
        this.commitCharges = new Charges(conf.nProc(), share);

        // CRITICAL (Delos-0s4b): Initialize bounded LRU caches to prevent Byzantine DoS
        // Use configurable cache size (Delos-9piy) - allows tuning for deployment scenarios
        // This member's own votes are never evicted: they are made once, and no one else need have them to offer
        this.signedCommits = new BoundedLRUCache<>(conf.replayCacheSize(),
                                                   c -> c.getCommit().getSource() == conf.pid());
        this.signedPrevotes = new BoundedLRUCache<>(conf.replayCacheSize(),
                                                    p -> p.getVote().getSource() == conf.pid());
        this.namesOfCommits = new Names(() -> votesToName(signedCommits), names -> signedCommits.forEach(
        (name, c) -> names.take(name, levelOf(c.getCommit().getUnit()))), conf.nProc());
        this.namesOfPrevotes = new Names(() -> votesToName(signedPrevotes), names -> signedPrevotes.forEach(
        (name, p) -> names.take(name, levelOf(p.getVote().getUnit()))), conf.nProc());
        this.namesOfUnits = new Names(() -> conf.epochLength() * conf.nProc() * 4, names -> {
            waiting.keySet().forEach(name -> names.take(name, 0));
            dag.have(name -> names.take(name, 0));
        }, conf.nProc());
    }

    /** Votes are known by what they say, whatever the signature: whoever passes one on could change that */
    private static Digest hashOf(Commit commit, DigestAlgorithm algo) {
        return algo.digest(COMMIT, commit.toByteString());
    }

    private static Digest hashOf(PreVote vote, DigestAlgorithm algo) {
        return algo.digest(PREVOTE, vote.toByteString());
    }

    public static Signed<SignedCommit> commit(final Long id, final Digest hash, final short pid, Signer signer,
                                              DigestAlgorithm algo) {
        final var commit = Commit.newBuilder().setUnit(id).setSource(pid).setHash(hash.toDigeste()).build();
        JohnHancock signature = signer.sign(COMMIT, commit.toByteString());
        return new Signed<>(hashOf(commit, algo),
                            SignedCommit.newBuilder().setCommit(commit).setSignature(signature.toSig()).build());
    }

    public static Signed<SignedPreVote> prevote(final Long id, final Digest hash, final short pid, Signer signer,
                                                DigestAlgorithm algo) {
        final var prevote = PreVote.newBuilder().setUnit(id).setSource(pid).setHash(hash.toDigeste()).build();
        JohnHancock signature = signer.sign(PREVOTE, prevote.toByteString());
        return new Signed<>(hashOf(prevote, algo),
                            SignedPreVote.newBuilder().setVote(prevote).setSignature(signature.toSig()).build());
    }

    public void close() {
        log.trace("Closing adder epoch: {} on: {}", dag.epoch(), conf.logLabel());
        writeLocked(() -> {
            waiting.clear();
            waitingById.clear();
            waitingForRound.clear();
            signedCommits.clear();
            signedPrevotes.clear();
            unproven.clear();
            onItsWay.clear();
            namesOfCommits.forget();
            namesOfPrevotes.forget();
            namesOfUnits.forget();
            prevotes.clear();
            commits.clear();
            prevoteCharges.clear();
            commitCharges.clear();
            missing.clear();
            // Only a unit which was held is marked failed
            unitsByCreatorHeight.values().forEach(heights -> heights.values().forEach(failed::remove));
            unitsByCreatorHeight.clear();
            transientFailures.clear();
            // CRITICAL (Delos-d1gy): Do NOT clear blacklist - it persists across epochs
            // Equivocators remain blacklisted for the lifetime of the consensus instance
        });
    }

    public String dump() {
        return readLocked(() -> {
            var buff = new StringBuffer();
            buff.append('\t')
                .append("pid: ")
                .append(conf.pid())
                .append('\n')
                .append('\t')
                .append("round: ")
                .append(round)
                .append('\n')
                .append('\t')
                .append("failed: ")
                .append(failed)
                .append('\n')
                .append('\t')
                .append("missing: ")
                .append(missing)
                .append('\n')
                .append('\t')
                .append("waiting: ")
                .append(waiting.values().stream().toList())
                .append('\n')
                .append('\t')
                .append("commits: ")
                .append(commits.entrySet()
                               .stream()
                               .filter(e -> e.getValue().size() < quorum)
                               .map(e -> e.getKey() + ":" + e.getValue())
                               .toList())
                .append('\n')
                .append('\t')
                .append("prevotes: ")
                .append(prevotes.entrySet()
                                .stream()
                                .filter(e -> e.getValue().size() < quorum)
                                .map(e -> e.getKey() + ":" + e.getValue())
                                .toList());
            var units = new ArrayList<Unit>();

            dag.iterateUnits(u -> {
                if (u.epoch() == epoch) {
                    units.add(u);
                }
                return true;
            });

            units.sort(PreUnit.topologicalComparator());

            buff.append('\n').append('\n').append('\t').append("Dag Units: ").append('\n');
            units.forEach(u -> {
                buff.append('\t').append(u).append('\n');
            });
            return buff.toString();
        });
    }

    /**
     * Answer the Have state of the receiver - commits, prevotes, and proposed units
     *
     * @return the Have state of the receiver
     */
    public Have have() {
        return readLocked(() -> {
            return Have.newBuilder()
                       .setEpoch(epoch)
                       .setHaveCommits(namesOfCommits.filter())
                       .setHavePreVotes(namesOfPrevotes.filter())
                       .setHaveUnits(namesOfUnits.filter())
                       .addAllUnitSums(namesOfUnits.sums())
                       .addAllCommitSums(namesOfCommits.sums())
                       .addAllPrevoteSums(namesOfPrevotes.sums())
                       .addAllOutput(Arrays.stream(dag.maxView().heights()).map(height -> height + 1).boxed().toList())
                       .build();
        });
    }

    /**
     * Produce a Unit on this node.
     *
     * @param u - the Unit to produce
     */
    public void produce(Unit u) {
        if (u.epoch() != epoch) {
            throw new IllegalStateException("incorrect epoch: " + u + " only accepting: " + epoch);
        }
        if (dag.contains(u.hash())) {
            log.trace("Produced duplicated unit: {} on: {}", u, conf.logLabel());
            return;
        }
        writeLocked(() -> {
            assert u.creator() == conf.pid();
            round = u.height(); // follow() raises it again where this member has left the epoch
            log.trace("Producing unit: {}:{} on: {}", u.hash(), u, conf.logLabel());
            final var wpu = new Waiting(u.toPreUnit(), u.toPreUnit_s());
            write(wpu); // a unit which is held is offered to others
            hold(wpu.hash(), wpu);
            made(wpu.hash()).addUnits(wpu.serialized());
            checkIfMissing(wpu);
            prevote(wpu);
            commit(wpu);
            output(wpu);
            advance();
            follow();
        });
    }

    /** This member makes no more units of this epoch, but takes and votes on the units of others as before */
    void noMoreOwnUnits() {
        writeLocked(() -> {
            noMoreOwnUnits = true;
            follow();
        });
    }

    int round() {
        return round;
    }

    /**
     * Whether more of the others than may be faulty have made a unit above this level, by the units held here, output or
     * not
     */
    boolean arePast(int level) {
        return readLocked(() -> {
            final var past = new BitSet();
            final var heights = dag.maxView().heights();
            for (int i = 0; i < heights.length; i++) {
                past.set(i, heights[i] > level);
            }
            waiting.values().stream().filter(wpu -> wpu.height() > level).forEach(wpu -> past.set(wpu.creator()));
            past.clear(conf.pid());
            return past.cardinality() > conf.toleranceLevel();
        });
    }

    // Loops, as the units which a higher round admits may be output and so raise it again
    private void follow() {
        while (noMoreOwnUnits) {
            var heights = dag.maxView().heights().clone();
            Arrays.sort(heights);
            var reached = heights[heights.length - 1 - toleranceLevel];
            if (reached <= round) {
                return;
            }
            round = reached;
            advance();
        }
    }

    /**
     * Provide the missing state from the receiver state from the supplied update.
     *
     * @param haves - the have state of the partner
     * @return Missing based on the current state and the haves of the receiver
     */
    public Missing updateFor(Have haves) {
        var room = new Room();
        var mine = have();
        room.reserve(mine);
        return updateFor(haves, mine, room);
    }

    /** What the partner lacks, as far as there is room for it in the response, which already counts what is asked of it */
    Missing updateFor(Have haves, Have mine, Room room) {
        assert haves.getEpoch() == epoch : "Have from incorrect epoch: " + haves.getEpoch() + " expected: " + epoch
        + " on: " + conf.logLabel();
        return readLocked(() -> {
            final var builder = Missing.newBuilder();
            builder.setEpoch(epoch);
            Adder.this.update(haves, builder, room);
            return builder.setHaves(mine).build();
        });
    }

    /**
     * Update the commit, prevote and unit state from the supplied update.
     *
     * CRITICAL: Processes prevotes and commits in deterministic order (sorted by unit hash, then source)
     * to prevent Byzantine consensus divergence. All honest nodes must process votes in the same order
     * regardless of gossip message ordering.
     */
    public void updateFrom(Missing update) {
        updateFrom(update, (short) -1);
    }

    /**
     * @param partner - the index of the member that this comes from, or -1 if that is not proven. Its own votes count
     *                without a check of their signatures
     * @return whether it brought anything
     */
    boolean updateFrom(Missing update, short partner) {
        assert update.getEpoch() == epoch : "Update from incorrect epoch: " + update.getEpoch() + " expected: " + epoch
        + " on: " + conf.logLabel();
        final var proposals = proposals(update);
        final var vouchedLater = vouchedLater();
        final var took = new AtomicBoolean();
        writeLocked(() -> {
            proposals.forEach(p -> {
                if (!failed.contains(p.hash)) {
                    log.trace("propose: {} : {} on: {}", p.hash, PreUnit.decode(p.unit.getId()), conf.logLabel());
                    try {
                        propose(p.hash, p.unit, p.verified, p.vouched);
                    } catch (Equivocation e) {
                        // logged where it is found. The rest of the message is another matter, and is taken
                        log.trace("Continuing past: {} on: {}", e.getMessage(), conf.logLabel());
                    }
                    if (waiting.containsKey(p.hash) || dag.contains(p.hash)) {
                        took.set(true);
                        if (PreUnit.decode(p.unit.getId()).creator() == partner) {
                            isSent(p.hash, conf.passOnAfterMs());
                        }
                    }
                }
            });
            vouchedLater.forEach(this::vouchLater);

            // CRITICAL: Sort prevotes by (unit_hash, source) for deterministic processing order.
            // This ensures Byzantine consensus safety by guaranteeing all honest nodes process
            // votes in the same order, preventing divergence from adversarial message ordering.
            update.getPrevotesList().stream()
                .filter(pv -> namesAUnit(pv.getVote().getHash()))
                .sorted((pv1, pv2) -> {
                    var hash1 = Digest.from(pv1.getVote().getHash());
                    var hash2 = Digest.from(pv2.getVote().getHash());
                    var hashCompare = hash1.compareTo(hash2);
                    if (hashCompare != 0) {
                        return hashCompare;
                    }
                    return Short.compare((short) pv1.getVote().getSource(), (short) pv2.getVote().getSource());
                })
                .forEach(pv -> {
                    final var hash = Digest.from(pv.getVote().getHash());
                    if (failed.contains(hash) || ofAnotherEpoch(pv.getVote().getUnit())) {
                        return;
                    }
                    final var digest = hashOf(pv.getVote(), conf.digestAlgorithm());
                    var validated = new AtomicBoolean();
                    signedPrevotes.computeIfAbsent(digest, h -> {
                        validated.set(validate(pv, partner));
                        if (validated.get()) {
                            return pv;
                        } else {
                            return null;
                        }
                    });
                    if (validated.get()) {
                        came(digest, isDirect(pv.getVote().getSource(), pv.getSignature(), partner));
                        if (prevote(hash, (short) pv.getVote().getSource())) {
                            namesOfPrevotes.add(digest, levelOf(pv.getVote().getUnit()));
                            took.set(true);
                        } else {
                            signedPrevotes.remove(digest); // not had, so that it is offered again
                            unproven.remove(digest);
                        }
                    }
                });

            // CRITICAL: Sort commits by (unit_hash, source) for deterministic processing order.
            // This ensures Byzantine consensus safety by guaranteeing all honest nodes process
            // commits in the same order, preventing divergence from adversarial message ordering.
            update.getCommitsList().stream()
                .filter(c -> namesAUnit(c.getCommit().getHash()))
                .sorted((c1, c2) -> {
                    var hash1 = Digest.from(c1.getCommit().getHash());
                    var hash2 = Digest.from(c2.getCommit().getHash());
                    var hashCompare = hash1.compareTo(hash2);
                    if (hashCompare != 0) {
                        return hashCompare;
                    }
                    return Short.compare((short) c1.getCommit().getSource(), (short) c2.getCommit().getSource());
                })
                .forEach(c -> {
                    final var hash = Digest.from(c.getCommit().getHash());
                    if (failed.contains(hash) || ofAnotherEpoch(c.getCommit().getUnit())) {
                        return;
                    }
                    final var digest = hashOf(c.getCommit(), conf.digestAlgorithm());
                    var validated = new AtomicBoolean();
                    signedCommits.computeIfAbsent(digest, h -> {
                        validated.set(validate(c, partner));
                        if (validated.get()) {
                            return c;
                        } else {
                            return null;
                        }
                    });
                    if (validated.get()) {
                        came(digest, isDirect(c.getCommit().getSource(), c.getSignature(), partner));
                        if (commit(hash, (short) c.getCommit().getSource())) {
                            namesOfCommits.add(digest, levelOf(c.getCommit().getUnit()));
                            took.set(true);
                        } else {
                            signedCommits.remove(digest); // not had, so that it is offered again
                            unproven.remove(digest);
                        }
                    }
                });
            follow();
            if (unproven.size() > 3 * conf.replayCacheSize()) { // two caches full of them, and some that had to go
                unproven.keySet().removeIf(name -> !signedCommits.containsKey(name) && !signedPrevotes.containsKey(name));
            }
        });
        return took.get();
    }

    /**
     * A commit was received
     *
     * @param digest - the digest of the unit
     * @param member - the index of the member
     * @return false if the commit was refused for want of room, and so should be taken as not received
     */
    boolean commit(Digest digest, short member) {
        // CRITICAL (Delos-wfz7): Reject commits from blacklisted creators
        if (blacklistStore != null && blacklistStore.isBlacklisted(member)) {
            log.trace("Ignoring commit from blacklisted creator: {} on: {}", member, conf.logLabel());
            return true;
        }

        if (failed.contains(digest)) {
            return true;
        }
        if (dag.contains(digest)) {
            return true; // already output
        }

        var committed = commits.get(digest);
        if (committed == null) {
            if (!waiting.containsKey(digest) && !commitCharges.charge(digest, member)) {
                log.trace("Member: {} is at its share of commits, refused: {} on: {}", member, digest, conf.logLabel());
                return false;
            }
            committed = new HashSet<>();
            commits.put(digest, committed);
        }
        var wpu = waiting.get(digest);

        if (!committed.add(member)) {
            log.trace("Already committed: {} count: {} on: {}", wpu, committed.size(), conf.logLabel());
            return true;
        }
        log.trace("Committed: {} count: {} on: {}", wpu == null ? digest : wpu, committed.size(), conf.logLabel());

        if (committed.size() <= toleranceLevel) {
            return true;
        }

        // Check for an existing proposal
        if (wpu == null) {
            log.trace("Committed, but no proposal: {} count: {} on: {}", digest, committed.size(), conf.logLabel());
            return true;
        }

        switch (wpu.state()) {
        case PROPOSED: // the prevote is withheld
        case PREVOTED:
            if (committed.size() > toleranceLevel) {
                log.trace("Committing: {} on: {}", wpu, conf.logLabel());
                linkThenCommit(wpu);
            }
            break;
        case COMMITTED:
            if (committed.size() >= quorum) {
                log.trace("Outputting: {} on: {}", wpu, conf.logLabel());
                output(wpu);
            }
            break;
        default:
            log.trace("No commit action: {} count: {} on: {}", wpu, committed.size(), conf.logLabel());
            break;
        }
        return true;
    }

    /**
     * The number of creators of which a unit was offered beyond the window in this epoch. Either this node lags, or the
     * creator's units arrive without those before them, which is what withholding parents looks like.
     */
    int waitingLimitReached() {
        return deferred.cardinality();
    }

    Map<Digest, Set<Short>> getCommits() {
        return commits;
    }

    Dag getDag() {
        return dag;
    }

    Map<Long, List<Waiting>> getMissing() {
        return missing;
    }

    Map<Digest, Set<Short>> getPrevotes() {
        return prevotes;
    }

    Map<Digest, SignedCommit> getSignedCommits() {
        return signedCommits;
    }

    Map<Digest, SignedPreVote> getSignedPrevotes() {
        return signedPrevotes;
    }

    Map<Digest, Waiting> getWaiting() {
        return waiting;
    }

    Map<Long, Waiting> getWaitingById() {
        return waitingById;
    }

    Map<Digest, Waiting> getWaitingForRound() {
        return waitingForRound;
    }

    BlacklistStore getBlacklistStore() {
        return blacklistStore;
    }

    /**
     * A preVote was received
     *
     * @param digest - the digest of the unit
     * @param member - the index of the member
     * @return false if the prevote was refused for want of room, and so should be taken as not received
     */
    boolean prevote(Digest digest, short member) {
        // CRITICAL (Delos-wfz7): Reject prevotes from blacklisted creators
        if (blacklistStore != null && blacklistStore.isBlacklisted(member)) {
            log.trace("Ignoring prevote from blacklisted creator: {} on: {}", member, conf.logLabel());
            return true;
        }

        if (failed.contains(digest)) {
            return true;
        }
        if (dag.contains(digest)) {
            return true; // already output
        }

        var prepared = prevotes.get(digest);
        if (prepared == null) {
            if (!waiting.containsKey(digest) && !prevoteCharges.charge(digest, member)) {
                log.trace("Member: {} is at its share of prevotes, refused: {} on: {}", member, digest, conf.logLabel());
                return false;
            }
            prepared = new HashSet<>();
            prevotes.put(digest, prepared);
        }
        if (!prepared.add(member)) {
            return true;
        }
        var wpu = waiting.get(digest);

        // We only care if we've gotten the proposal
        if (wpu == null) {
            log.trace("Prevoted, but no proposal: {} count: {} on: {}", digest, prepared.size(), conf.logLabel());
            return true;
        }

        // We only care if the prevotes are a quorum
        if (prepared.size() < quorum) {
            return true;
        }

        log.trace("Prevoting: {} wpu: {} count: {} on: {}", digest, wpu, prepared.size(), conf.logLabel());

        switch (wpu.state()) {
        case PROPOSED: // the prevote is withheld
        case PREVOTED:
            linkThenCommit(wpu);
            break;
        case WAITING_FOR_PARENTS:
            if (wpu.parentsOutput()) {
                commit(wpu);
            }
            break;
        default:
            log.trace("No prevote action: {} prevote count: {} on: {}", wpu, prepared.size(), conf.logLabel());
            break;
        }
        return true;
    }

    /**
     * A unit has been proposed.
     *
     * @param digest - the digest identifying the unit
     * @param u      - the serialized preUnit
     */
    void propose(Digest digest, PreUnit_s u) {
        propose(digest, u, false, vouches.test(u.getData()));
    }

    private void propose(Digest digest, PreUnit_s u, boolean verified, boolean vouched) {
        if (failed.contains(digest)) {
            log.trace("Failed preunit: {} on: {}", digest, conf.logLabel());
            return;
        }
        var wpu = waiting.get(digest);
        if (wpu != null) {
            return;
        }
        final var existing = dag.get(digest);
        if (existing != null) {
            return;
        }
        final var decoded = PreUnit.decode(u.getId());
        if (decoded.creator() == conf.pid()) {
            return;
        }
        if (decoded.epoch() != epoch) {
            log.trace("Invalid epoch: {} expected {} unit: {} on: {}", decoded.epoch(), epoch, decoded,
                      conf.logLabel());
            return;
        }

        if (decoded.creator() >= conf.nProc() || decoded.creator() < 0) {
            log.debug("Invalid creator: {} on: {}", decoded, conf.nProc() - 1, conf.logLabel());
            return;
        }

        // CRITICAL (Delos-wfz7): Check if creator is blacklisted for equivocation. Its units are still taken once an
        // honest member has committed them: the others output such a unit, and build on it
        var blacklisted = blacklistStore != null && blacklistStore.isBlacklisted(decoded.creator());
        if (blacklisted && !committedByAnHonestMember(digest)) {
            log.debug("Rejecting unit from blacklisted creator: {} on: {}", decoded, conf.logLabel());
            return;
        }

        // Before the signature is verified, as a node which lags is offered these again and again. The window never moves
        // back, so no unit taken is contradicted by one beyond it. Two forks which are both beyond it are not compared
        // until it reaches them
        if (beyondWindow(decoded)) {
            return;
        }

        // CRITICAL (Delos-rfgm): Verify signature before processing
        // Byzantine nodes may attempt to inject units with forged or missing signatures
        // Nothing refused here is marked failed. The digest is that of the contents alone, so this may be a copy, with
        // another signature, of a unit which is good, and the copy must not stand in the way of the unit
        var preunit = PreUnit.from(u, digest);
        if (!wellFormed(preunit)) {
            log.warn("Malformed unit: {} heights: {} on: {}", decoded, preunit.view().heights().length,
                     conf.logLabel());
            return;
        }
        if (!verified && verifiers != null && !preunit.verify(verifiers)) {
            log.error("Signature verification failed for unit: {} from creator: {} on: {}", decoded, decoded.creator(),
                      conf.logLabel());
            return;
        }

        // What was signed, without whatever else a relay may have added to the message
        final var signed = preunit.toPreUnit_s();
        if (signed.getSerializedSize() > maxSize) {
            // The signature carries a number which is not signed. Where that is what makes this too large, it may be a
            // copy of a unit which is not, and votes forgotten here would not be sent again
            var unnumbered = signed.toBuilder();
            unnumbered.getSignatureBuilder().clearSequenceNumber();
            if (unnumbered.build().getSerializedSize() > maxSize) {
                forgetVotes(digest);
            }
            log.trace("Invalid size: {} > {} id: {} on: {}", signed.getSerializedSize(), maxSize, decoded,
                      conf.logLabel());
            return;
        }

        wpu = new Waiting(preunit, signed);

        if (!validateParents(wpu)) {
            forgetVotes(digest); // what was signed is bad, and so is every copy
            log.warn("Invalid parents: {} on: {}", decoded, conf.nProc() - 1, conf.logLabel());
            return;
        }

        // CRITICAL (Delos-wfz7): Detect equivocation - same (creator, height) with different content
        var heights = unitsByCreatorHeight.computeIfAbsent(decoded.creator(), k -> new HashMap<>());
        var existingAtHeight = heights.get(decoded.height());
        if (existingAtHeight != null) {
            // Same (creator, height) already seen - check if it's the same unit
            if (!existingAtHeight.equals(digest)) {
                // EQUIVOCATION DETECTED: Different unit at same (creator, height)
                // This is definitive proof of Byzantine behavior
                // CRITICAL (Delos-d1gy): Persist blacklist entry immediately (write-through)
                if (blacklistStore != null) {
                    blacklistStore.blacklist(decoded.creator());
                }
                journal.append(entry().setEquivocator(decoded.creator()).build());

                log.error("EQUIVOCATION DETECTED: creator={} height={} existing_hash={} new_hash={} on: {}. "
                          + "Creator blacklisted.", decoded.creator(), decoded.height(), existingAtHeight,
                          digest, conf.logLabel());
                if (!committedByAnHonestMember(digest) || !giveWay(existingAtHeight)) {
                    throw new Equivocation(
                    String.format("Equivocation detected: creator=%d height=%d produced conflicting units %s and %s",
                                  decoded.creator(), decoded.height(), existingAtHeight, digest));
                }
                blacklisted = true;
            } else {
                // Same unit proposed twice - idempotent, just return
                return;
            }
        } else if (heights.size() >= MAX_COLLECTION_SIZE) {
            log.warn("Too many heights from creator: {} on: {}", decoded.creator(), conf.logLabel());
            return;
        }

        // CRITICAL: Bound waiting collection to prevent DoS (Delos-v0k5)
        if (waiting.size() >= MAX_COLLECTION_SIZE) {
            // not marked failed: failed is for good, and there may be room for it later
            log.warn("Waiting collection exhausted ({} entries) - possible DoS attack on: {}", MAX_COLLECTION_SIZE,
                     conf.logLabel());
            return;
        }
        if (blacklisted || !vouched) {
            wpu.withholdPrevote();
        }
        hold(digest, wpu);
        if (!vouched) {
            unvouched.put(digest, new Unvouched(wpu));
        }

        // CRITICAL (Delos-wfz7): Track this unit by (creator, height) for equivocation detection
        heights.put(decoded.height(), digest);

        if (preunit.height() - 1 > round) {
            wpu.setState(State.WAITING_ON_ROUND);
            log.trace("Proposed, waiting: {} current round: {} on: {}", wpu, round, conf.logLabel());
            waitingForRound.put(digest, wpu);
            return;
        }

        log.trace("Proposed: {} on: {}", wpu, conf.logLabel());
        prevoteThenCatchUp(wpu);
    }

    /**
     * Votes are good for ever, so those of an earlier epoch can be sent again. Taken here they would use up the share of
     * the honest member which made them, and this member's own would never be evicted.
     */
    private static int levelOf(long unit) {
        return PreUnit.decode(unit).height();
    }

    private boolean ofAnotherEpoch(long unit) {
        return PreUnit.decode(unit).epoch() != epoch;
    }

    /**
     * Whether more members have committed the unit than can be faulty. An honest one among them saw a quorum prevote it,
     * or was itself brought to it by one who had, so it is the one unit at its height which any honest member will
     * output, and every honest member must. Each keeps its own commit to offer, so no one else is needed to get there.
     */
    private boolean committedByAnHonestMember(Digest digest) {
        var committed = commits.get(digest);
        return committed != null && committed.size() > toleranceLevel;
    }

    /**
     * Drop the unit held at a height where another has been committed. One which got further than this member's prevote
     * is kept, whether it has since been output or failed: it had a quorum too, so there are more faulty members than this can stand.
     */
    private boolean giveWay(Digest held) {
        var wpu = waiting.get(held);
        if (wpu == null || (wpu.state() != State.PROPOSED && wpu.state() != State.PREVOTED
        && wpu.state() != State.WAITING_ON_ROUND)) {
            return false;
        }
        remove(wpu);
        return true;
    }

    /**
     * The units of the update which can be taken now, and whether this process vouches for the data of each. Checking the
     * data can take a signature verification per transaction, so that is done without the lock, and not for units which
     * {@link #propose} refuses by their id: a node which lags is offered those again and again. Nor is it done for units
     * not signed by their creator, or named twice, so only a committee member can make this process check data, and once
     * for each unit.
     */
    private List<Proposal> proposals(Missing update) {
        // By their ids first, then by their hashes, which takes a pass over the data and so is done without the lock
        final var near = new ArrayList<PreUnit_s>();
        writeLocked(() -> update.getUnitsList().forEach(u -> {
            final var decoded = PreUnit.decode(u.getId());
            if (decoded.epoch() == epoch && decoded.creator() >= 0 && decoded.creator() < conf.nProc()
            && decoded.creator() != conf.pid() && !beyondWindow(decoded)) {
                near.add(u);
            }
        }));
        final var offered = near.stream()
                                .map(u -> new Signed<>(PreUnit.hashOf(u, conf.digestAlgorithm()), u))
                                .toList();
        final var candidates = new ArrayList<Signed<PreUnit_s>>();
        writeLocked(() -> offered.forEach(o -> {
            final var digest = o.hash;
            if (!failed.contains(digest) && !waiting.containsKey(digest) && !dag.contains(digest)
            && (blacklistStore == null || !blacklistStore.isBlacklisted(PreUnit.decode(o.signed.getId()).creator())
                || committedByAnHonestMember(digest))) {
                candidates.add(o);
            }
        }));
        final var proposals = new ArrayList<Proposal>();
        final var checked = new HashSet<Digest>();
        for (var c : candidates) {
            var preunit = PreUnit.from(c.signed, c.hash);
            if (!wellFormed(preunit) || verifiers != null && !preunit.verify(verifiers)) {
                proposals.add(new Proposal(c.hash, c.signed, false, false)); // refused, and logged, by propose
            } else if (checked.add(c.hash)) {
                proposals.add(new Proposal(c.hash, c.signed, true, vouches.test(c.signed.getData())));
            }
        }
        return proposals;
    }

    /**
     * The units held whose data this process did not vouch for, and does now. What it knows of the sources of the data
     * can lag behind that of the others. Asking can take a signature verification per transaction, so a unit is asked
     * about after 1, 2, 4 updates and so on, and then after every MAX_UPDATES_UNASKED.
     */
    private List<Waiting> vouchedLater() {
        final var due = new ArrayList<Waiting>();
        writeLocked(() -> {
            unvouched.values().removeIf(u -> waiting.get(u.unit.hash()) != u.unit || !u.unit.prevoteWithheld());
            unvouched.values().stream().filter(Unvouched::isDue).map(u -> u.unit).forEach(due::add);
        });
        return due.stream().filter(wpu -> vouches.test(wpu.serialized().getData())).toList();
    }

    /** Prevote a unit whose data this process has come to vouch for, unless a quorum did without it */
    private void vouchLater(Waiting wpu) {
        if (waiting.get(wpu.hash()) != wpu || unvouched.remove(wpu.hash()) == null
        || blacklistStore != null && blacklistStore.isBlacklisted(wpu.creator())) {
            return;
        }
        log.debug("Vouching after all for: {} on: {}", wpu, conf.logLabel());
        wpu.allowPrevote();
        if (wpu.state() == State.PROPOSED) {
            prevoteThenCatchUp(wpu);
        }
    }

    /** Digests of different sizes can not be compared: one held among those of units would fail every later look-up */
    private boolean namesAUnit(Digeste hash) {
        return hash.getType() == conf.digestAlgorithm().digestCode()
        && hash.getHashCount() == conf.digestAlgorithm().longLength();
    }

    /**
     * Whether the unit has the shape every member gives its own. The signature covers the data, the heights, the control
     * hash and the salt end to end without their lengths, so where these are not fixed the same signature is good for
     * other contents, the bytes having moved from one to the next.
     * <p>
     * A unit names the one before it. If it could skip that, it would be output without it, and a unit citing the one
     * skipped would be taken to have its parents, fail to find one, and never be tried again.
     * <p>
     * Without verifiers, which is for tests, only the heights are looked at.
     */
    private boolean wellFormed(PreUnit.preUnit unit) {
        var heights = unit.crown().heights();
        if (heights.length != conf.nProc() || Arrays.stream(heights).anyMatch(height -> height < -1)) {
            return false;
        }
        return verifiers == null || heights[unit.creator()] == unit.height() - 1
        && unit.salt().length == conf.levelValues().proofLength()
        && unit.crown().controlHash().getAlgorithm() == conf.digestAlgorithm();
    }

    /** Whether the unit is too far on to be taken yet. It is not marked failed: it is taken if offered again in time */
    private boolean beyondWindow(PreUnit.DecodedId unit) {
        var creator = unit.creator();
        while (dag.contains(id(firstMissing[creator], creator, epoch))) {
            firstMissing[creator]++;
        }
        if (unit.height() < firstMissing[creator] + WINDOW) {
            return false;
        }
        if (!deferred.get(creator)) {
            deferred.set(creator);
            log.info("Deferring units of creator: {} from height: {}, the first missing is: {} in epoch: {} on: {}",
                     creator, unit.height(), firstMissing[creator], epoch, conf.logLabel());
        }
        log.trace("Deferred: {} first missing height: {} on: {}", unit, firstMissing[creator], conf.logLabel());
        return true;
    }

    // Advance the state of the RBC by one round
    private void advance() {
        var ready = new ArrayList<Waiting>();
        var iterator = waitingForRound.entrySet().iterator();
        while (iterator.hasNext()) {
            var e = iterator.next();
            if (e.getValue().height() - 1 <= round) {
                ready.add(e.getValue());
            } else {
                log.trace("Waiting for round: {} current: {} on: {}", e.getValue(), round, conf.logLabel());
            }
        }
        ready.forEach(w -> {
            // Once only: advanced again, it would look for its parents again and forget the children waiting for it
            waitingForRound.remove(w.hash());
            log.trace("Advanced: {} clearing round: {} on: {}", w, round, conf.logLabel());
            prevoteThenCatchUp(w);
        });
    }

    /**
     * checkIfMissing sets the children() attribute of a newly created waitingPreunit, depending on if it was missing
     */
    private void checkIfMissing(Waiting wp) {
        log.trace("Checking if missing: {} on: {}", wp, conf.logLabel());
        var neededBy = missing.get(wp.id());
        if (neededBy != null) {
            wp.clearAndAdd(neededBy);
            for (var ch : wp.children()) {
                ch.decMissing();
                ch.incWaiting();
                log.trace("Found parent {} for: {} on: {}", wp, ch, conf.logLabel());
            }
            missing.remove(wp.id());
        } else {
            wp.clearChildren();
        }
    }

    /**
     * finds out which parents of a newly created WaitingPreUnit are in the dag, which are waiting, and which are
     * missing. Sets values of waitingParents() and missingParents accordingly. Additionally, returns maximal heights of
     * dag.
     */
    private int[] checkParents(Waiting wp) {
        var epoch = wp.epoch();
        var maxHeights = dag.maxView().heights();
        var heights = wp.pu().view().heights();
        for (short creator = 0; creator < heights.length; creator++) {
            var height = heights[creator];
            if (height > maxHeights[creator]) {
                long parentID = id(height, creator, epoch);
                var par = waitingById.get(parentID);
                if (par != null) {
                    wp.incWaiting();
                    par.addChild(wp);
                    log.trace("Waiting: {} for parent: {} on: {}", wp, par, conf.logLabel());
                } else {
                    if (!dag.contains(parentID)) {
                        log.trace("Missing: {} for: {} not found in DAG on: {}", PreUnit.decode(parentID), wp,
                                  conf.logLabel());
                        wp.incMissing();
                        registerMissing(parentID, wp);
                    }
                }
            }
        }
        return maxHeights;
    }

    private LogEntry.Builder entry() {
        return LogEntry.newBuilder().setEpoch(epoch);
    }

    /** Write the unit down, ahead of this member's first vote for it */
    private void write(Waiting wpu) {
        if (!wpu.isWritten()) {
            journal.append(entry().setUnit(wpu.serialized()).build());
            wpu.setWritten();
        }
    }

    /**
     * Take up what this member wrote down of this epoch before it stopped. It then holds the units it had output, those
     * it had voted for, and its own votes. The units it had not voted for come again by gossip, and so do the votes of
     * others for units that it had not output. Nothing is written, except what a last entry shows to have been left unfinished.
     *
     * @param entries - of this epoch, in the order they were written
     * @throws IllegalStateException if a unit of this member cannot be finished. It must then make no more, as the next
     *                               would be a second unit for that height
     */
    void restore(List<LogEntry> entries) {
        writeLocked(() -> {
            entries.forEach(this::restore);
            waiting.values().stream().sorted(Comparator.comparingInt(Waiting::height)).toList().forEach(wpu -> {
                if (wpu.creator() == conf.pid()) {
                    finish(wpu);
                    if (wpu.state() != State.OUTPUT) {
                        throw new IllegalStateException(
                        "Cannot finish own unit: %s in epoch: %s on: %s".formatted(wpu, epoch, conf.logLabel()));
                    }
                } else if (wpu.state() == State.PROPOSED) {
                    // This member stopped before it voted, and is free to vote for another
                    remove(wpu);
                    unitsByCreatorHeight.get(wpu.creator()).remove(wpu.height(), wpu.hash());
                }
            });
        });
    }

    private void restore(LogEntry entry) {
        switch (entry.getEntryCase()) {
        case UNIT -> {
            var unit = PreUnit.from(entry.getUnit(), conf.digestAlgorithm());
            var wpu = new Waiting(unit, entry.getUnit());
            wpu.setWritten();
            var held = unitsByCreatorHeight.computeIfAbsent(wpu.creator(), _ -> new HashMap<>())
                                           .put(wpu.height(), wpu.hash());
            if (held != null && waiting.containsKey(held)) {
                remove(waiting.get(held)); // it gave way to this one
            }
            hold(wpu.hash(), wpu);
            if (wpu.creator() == conf.pid()) {
                round = Math.max(round, wpu.height());
            }
        }
        case PREVOTE -> {
            var vote = entry.getPrevote();
            signedPrevotes.put(hashOf(vote.getVote(), conf.digestAlgorithm()), vote);
            var voted = PreUnit.decode(vote.getVote().getUnit());
            prevoted.computeIfAbsent(voted.creator(), _ -> new BitSet()).set(voted.height());
            var wpu = waiting.get(Digest.from(vote.getVote().getHash()));
            if (wpu != null) {
                wpu.setState(State.PREVOTED);
                prevotes.computeIfAbsent(wpu.hash(), _ -> new HashSet<>()).add(conf.pid());
            }
        }
        case COMMIT -> {
            var vote = entry.getCommit();
            signedCommits.put(hashOf(vote.getCommit(), conf.digestAlgorithm()), vote);
            var wpu = waiting.get(Digest.from(vote.getCommit().getHash()));
            if (wpu != null) {
                wpu.setState(State.COMMITTED);
                waitingById.put(wpu.id(), wpu);
                commits.computeIfAbsent(wpu.hash(), _ -> new HashSet<>()).add(conf.pid());
            }
        }
        case OUTPUT -> {
            var wpu = waiting.get(Digest.from(entry.getOutput()));
            if (wpu == null || !decodeParents(wpu)) {
                throw new IllegalStateException(
                "The consensus log has output of a unit it does not have, or not the parents of: %s in epoch: %s on: %s".formatted(
                Digest.from(entry.getOutput()), epoch, conf.logLabel()));
            }
            wpu.setState(State.OUTPUT);
            dag.insert(wpu.decoded());
            remove(wpu);
        }
        case EQUIVOCATOR -> blacklistStore.blacklist((short) entry.getEquivocator());
        default -> {
        }
        }
    }

    /** Do what is left to do of {@link #produce} */
    private void finish(Waiting own) {
        log.info("Finishing own unit: {} on: {}", own, conf.logLabel());
        if (own.state() == State.PROPOSED) {
            prevote(own);
        }
        if (own.state() == State.PREVOTED) {
            commit(own);
        }
        if (own.state() == State.COMMITTED) {
            output(own);
        }
    }

    private void commit(Waiting wpu) {
        try {
            write(wpu);
            if (!prevoted.computeIfAbsent(wpu.creator(), _ -> new BitSet()).get(wpu.height())
            && (blacklistStore == null || !blacklistStore.isBlacklisted(wpu.creator()))) {
                // It withheld its prevote. Others that do may lack those which brought this member here, and need its own.
                // A creator that lies may be left waiting, and one that others have output comes along by their commits
                castPrevote(wpu);
                prevotes.computeIfAbsent(wpu.hash(), _ -> new HashSet<>()).add(conf.pid());
            }
            Signed<SignedCommit> sc = commit(wpu.id(), wpu.hash(), conf.pid(), conf.signer(), conf.digestAlgorithm());
            journal.append(entry().setCommit(sc.signed()).build());
            wpu.setState(State.COMMITTED);
            signedCommits.put(sc.hash(), sc.signed());
            namesOfCommits.add(sc.hash(), levelOf(sc.signed().getCommit().getUnit()));
            made(sc.hash()).addCommits(sc.signed());
            log.trace("Committing unit: {} on: {}", wpu, conf.logLabel());
            if (metrics != null) {
                metrics.incrementUnitsCommitted();
            }
            commit(wpu.hash(), conf.pid());
        } catch (Throwable e) {
            log.error("Cannot commit unit: {} on: {}", wpu, conf.logLabel(), e);
        }
    }

    private boolean decodeParents(Waiting wp) {
        var decoded = dag.decodeParents(wp.pu());
        if (decoded.inError()) {
            switch (decoded.classification()) {
            case CORRECT:
                return true;
            case DUPLICATE_PRE_UNIT:
            case DUPLICATE_UNIT:
            case UNKNOWN_PARENTS:
                return false;
            case AMBIGUOUS_PARENTS:
            case COMPLIANCE_ERROR:
            case DATA_ERROR:
                removeFailed(wp, decoded);
                return false;
            default:
                break;
            }

            if (decoded.classification() != Correctness.DUPLICATE_UNIT) {
                removeFailed(wp, decoded);
            }
            return false;
        }
        var parents = decoded.parents();
        var digests = Stream.of(parents).map(e -> e == null ? null : e.hash()).map(e -> e).toList();
        Digest calculated = Digest.combine(conf.digestAlgorithm(), digests.toArray(new Digest[digests.size()]));
        if (!calculated.equals(wp.pu().view().controlHash())) {
            removeFailed(wp);
            log.debug("Invalid control hash witness: {} parents: {} on: {}", wp, parents, conf.logLabel());
            return false;
        }
        var freeUnit = dag.build(wp.pu(), parents);

        var err = dag.check(freeUnit);
        if (err != null) {
            removeFailed(wp, err);
            log.warn("Failed: {} check: {} on: {}", freeUnit, err, conf.logLabel());
        }
        wp.setDecoded(freeUnit);
        return true;
    }

    /** Room for all of them and some more: a filter which is overfull claims votes this member lacks */
    private int votesToName(Map<Digest, ?> votes) {
        return Math.max(conf.epochLength() * conf.nProc() * 4, votes.size() + votes.size() / 4 + 1);
    }

    /**
     * The false positive rate for a filter naming n votes or units: half of one per filter, or what keeps the filter to
     * VOTE_FILTER_BYTES. Each filter has a seed of its own, so what one hides is sent for a later one.
     */
    static double voteFpr(int n) {
        var bits = VOTE_FILTER_BYTES / 10 * 64; // a word of 64 bits is sent as a varint, which can take 10 bytes
        var ln2 = Math.log(2);
        return Math.max(1.0 / (n * 2.0), Math.exp(-ln2 * ln2 * bits / n));
    }

    /**
     * Acquire read lock for parallel read operations with metrics instrumentation.
     * Multiple threads can hold the read lock simultaneously.
     *
     * @param <T>
     * @param call
     * @return
     */
    private Missing.Builder made(Digest name) {
        if (made == null) {
            made = Missing.newBuilder().setEpoch(epoch);
        }
        madeNames.add(name);
        return made;
    }

    /** Release the lock, and tell what was made while it was held */
    private void release(ReentrantReadWriteLock.WriteLock writeLock) {
        final var done = writeLock.getHoldCount() == 1 ? made : null;
        final var names = done == null ? List.<Digest>of() : List.copyOf(madeNames);
        if (done != null) {
            made = null;
            madeNames.clear();
        }
        writeLock.unlock();
        if (done != null && news.test(done.build())) {
            names.forEach(name -> isSent(name, conf.passOnAfterMs() / 2));
        }
    }

    /** Its own member has just sent this to all others */
    private void isSent(Digest name, long millis) {
        final var now = System.nanoTime() - started;
        final var most = TimeUnit.MILLISECONDS.toNanos(conf.passOnAfterMs());
        if (now - forgotten > most) {
            forgotten = now;
            onItsWay.values().removeIf(until -> now >= until);
        }
        if (millis > 0) {
            onItsWay.put(name, now + TimeUnit.MILLISECONDS.toNanos(millis));
        }
    }

    /**
     * Whether others get this from its own member about now. It is not offered to them meanwhile, as most would get it twice.
     * What gossip brings is then mostly what was lost, and that tells it how fast to go
     */
    private boolean isOnItsWay(Digest name, long now) {
        final var until = onItsWay.get(name);
        return until != null && now < until;
    }

    /** Whether a unit is held for longer than it takes to output it, so that something of it may be lost */
    boolean isOverdue() {
        final var most = TimeUnit.MILLISECONDS.toNanos(2 * conf.passOnAfterMs());
        return readLocked(() -> waiting.values().stream().anyMatch(wpu -> wpu.isOlderThan(most)));
    }

    private <T> T readLocked(Callable<T> call) {
        var readLock = lock.readLock();
        long waitStart = System.nanoTime();
        boolean contended = !readLock.tryLock();
        if (contended) {
            if (metrics != null) {
                metrics.incrementLockContentionCount();
            }
            readLock.lock();
        }
        long holdStart = System.nanoTime();
        if (metrics != null) {
            metrics.recordAdderLockWaitDuration(holdStart - waitStart);
        }
        try {
            return call.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (metrics != null) {
                metrics.recordAdderLockHoldDuration(System.nanoTime() - holdStart);
            }
            readLock.unlock();
        }
    }

    /**
     * Exclusively lock the state of the receiver with metrics instrumentation.
     * Write lock is exclusive - no other readers or writers can proceed.
     *
     * @param <T>
     * @param call
     * @return
     */
    private <T> T writeLocked(Callable<T> call) {
        var writeLock = lock.writeLock();
        long waitStart = System.nanoTime();
        boolean contended = !writeLock.tryLock();
        if (contended) {
            if (metrics != null) {
                metrics.incrementLockContentionCount();
            }
            writeLock.lock();
        }
        long holdStart = System.nanoTime();
        if (metrics != null) {
            metrics.recordAdderLockWaitDuration(holdStart - waitStart);
        }
        try {
            return call.call();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (metrics != null) {
                metrics.recordAdderLockHoldDuration(System.nanoTime() - holdStart);
                metrics.recordBacklogSize(waiting.size());
            }
            release(writeLock);
        }
    }

    /**
     * Exclusively lock the state of the receiver with metrics instrumentation.
     * Write lock is exclusive - no other readers or writers can proceed.
     *
     * @param r
     */
    private void writeLocked(Runnable r) {
        var writeLock = lock.writeLock();
        long waitStart = System.nanoTime();
        boolean contended = !writeLock.tryLock();
        if (contended) {
            if (metrics != null) {
                metrics.incrementLockContentionCount();
            }
            writeLock.lock();
        }
        long holdStart = System.nanoTime();
        if (metrics != null) {
            metrics.recordAdderLockWaitDuration(holdStart - waitStart);
        }
        try {
            r.run();
        } finally {
            if (metrics != null) {
                metrics.recordAdderLockHoldDuration(System.nanoTime() - holdStart);
                metrics.recordBacklogSize(waiting.size());
            }
            release(writeLock);
        }
    }

    /**
     * Update the gossip builder with the missing units filtered by the supplied bloom filter indicating units already
     * known
     */
    private void missing(BloomFilter<Digest> have, Missing.Builder builder, Room room) {
        var pus = new TreeMap<Digest, PreUnit_s>();
        final var now = System.nanoTime() - started;
        dag.missing(have, pus);
        pus.keySet().removeIf(name -> isOnItsWay(name, now));
        waiting.entrySet()
               .stream()
               .filter(e -> !have.contains(e.getKey()) && !isOnItsWay(e.getKey(), now))
               .filter(e -> !failed.contains(e.getKey()))
               .forEach(e -> pus.putIfAbsent(e.getKey(), e.getValue().serialized()));
        // The partner takes the WINDOW heights which follow what it has of a creator's chain, so of the units it lacks
        // the others would only be sent again on the next exchange
        var lowest = new HashMap<Short, TreeSet<Integer>>();
        pus.values().forEach(pu -> {
            var id = PreUnit.decode(pu.getId());
            var heights = lowest.computeIfAbsent(id.creator(), c -> new TreeSet<>());
            heights.add(id.height());
            if (heights.size() > WINDOW) {
                heights.pollLast();
            }
        });
        Room.offer(pus.values(), pu -> {
            var id = PreUnit.decode(pu.getId());
            if (lowest.get(id.creator()).contains(id.height()) && room.forUnit(pu)) {
                builder.addUnits(pu);
            }
        });
    }

    /**
     * Terminal state. The waiting unit is output to the DAG the receiver maintains.
     *
     * @param wpu
     */
    private void output(Waiting wpu) {
        boolean valid = wpu.height() == 0 || wpu.height() - 1 <= round;
        assert valid : wpu + " is not <= " + round;
        if (!decodeParents(wpu)) {
            return;
        }
        journal.append(entry().setOutput(wpu.hash().toDigeste()).build());
        wpu.setState(State.OUTPUT);

        final var decoded = wpu.decoded();
        log.trace("Inserting unit: {} on: {}", decoded, conf.logLabel());

        long insertStart = System.nanoTime();
        dag.insert(decoded);
        if (metrics != null) {
            metrics.recordDagInsertDuration(System.nanoTime() - insertStart);
            metrics.incrementUnitsOutput();
        }

        for (var ch : wpu.children()) {
            ch.decWaiting();
            if (ch.state() == State.WAITING_FOR_PARENTS && ch.parentsOutput()) {
                log.trace("Parents output, committing: {} parent: {} on: {}", ch, wpu, conf.logLabel());
                // Note: commit(ch) internally calls ch.setState(COMMITTED)
                commit(ch);
            } else {
                log.trace("Continuing to wait for remaining parents: {} on: {}", ch, conf.logLabel());
            }
        }
        remove(wpu);
    }

    private void prevote(Waiting wpu) {
        write(wpu);
        castPrevote(wpu);
        wpu.setState(State.PREVOTED);
        prevote(wpu.hash(), conf.pid());
    }

    /** Sign it, write it down and tell the others */
    private void castPrevote(Waiting wpu) {
        Signed<SignedPreVote> spv = prevote(wpu.id(), wpu.hash(), conf.pid(), conf.signer(), conf.digestAlgorithm());
        journal.append(entry().setPrevote(spv.signed()).build());
        prevoted.computeIfAbsent(wpu.creator(), _ -> new BitSet()).set(wpu.height());
        signedPrevotes.put(spv.hash(), spv.signed());
        namesOfPrevotes.add(spv.hash(), levelOf(wpu.id()));
        made(spv.hash()).addPrevotes(spv.signed());
        log.trace("Prevoting unit: {} on: {}", wpu, conf.logLabel());
        if (metrics != null) {
            metrics.incrementUnitsProposed();
        }
    }

    /**
     * Prevote another member's unit, then act on the commits which came before it did. They are recorded, so none will
     * come again to move the unit, and the prevotes for it may never reach a quorum here.
     */
    private void prevoteThenCatchUp(Waiting wpu) {
        if (wpu.prevoteWithheld()) {
            var prepared = prevotes.get(wpu.hash());
            if (committedByAnHonestMember(wpu.hash()) || prepared != null && prepared.size() >= quorum) {
                linkThenCommit(wpu);
            } else {
                wpu.setState(State.PROPOSED); // until a quorum prevotes it, or more than f members commit it
                log.debug("Withholding prevote: {} on: {}", wpu, conf.logLabel());
            }
            return;
        }
        prevote(wpu);
        var committed = commits.get(wpu.hash());
        if (wpu.state() == State.PREVOTED && committed != null && committed.size() > toleranceLevel) {
            linkThenCommit(wpu);
        }
    }

    /**
     * Link the unit to its parents, then commit it if they are all output, else leave it waiting for them. A unit
     * committed without being linked is never woken when they arrive, and no later vote moves it.
     */
    private void linkThenCommit(Waiting wpu) {
        waitingById.put(wpu.id(), wpu);
        checkParents(wpu);
        checkIfMissing(wpu);
        if (wpu.parentsOutput()) {
            commit(wpu);
        } else {
            wpu.setState(State.WAITING_FOR_PARENTS);
            log.trace("Waiting for parents: {} on: {}", wpu, conf.logLabel());
        }
    }

    /**
     * registerMissing registers the fact that the given WaitingPreUnit needs an unknown unit with the given id.
     */
    private void registerMissing(long id, Waiting wp) {
        missing.computeIfAbsent(id, i -> new ArrayList<>()).add(wp);
        log.trace("missing parent: {} for: {} on: {}", PreUnit.decode(id), wp, conf.logLabel());
    }

    private void hold(Digest digest, Waiting wpu) {
        waiting.put(digest, wpu);
        namesOfUnits.add(digest, 0);
        prevoteCharges.release(digest); // the unit is here: what names it is bounded with the units
        commitCharges.release(digest);
    }

    /** Forget the parents a unit which is gone was missing, so that no record of it outlives it */
    private void forgetMissing(Waiting wp) {
        if (wp.missingParents() == 0) {
            return;
        }
        var heights = wp.pu().view().heights();
        for (short creator = 0; creator < heights.length; creator++) {
            var parentID = id(heights[creator], creator, wp.epoch());
            var neededBy = missing.get(parentID);
            if (neededBy != null && neededBy.remove(wp) && neededBy.isEmpty()) {
                missing.remove(parentID);
            }
        }
    }

    private void forgetVotes(Digest digest) {
        prevotes.remove(digest);
        commits.remove(digest);
        prevoteCharges.release(digest);
        commitCharges.release(digest);
    }

    private void remove(Waiting wpu) {
        forgetVotes(wpu.hash());
        waiting.remove(wpu.hash());
        waitingForRound.remove(wpu.hash());
        waitingById.remove(wpu.id(), wpu);
    }

    private void removeFailed(Waiting wp) {
        wp.setState(State.FAILED);
        log.warn("Failed: {} on: {}", wp, conf.logLabel());
        failed.add(wp.hash());
        remove(wp);
        forgetMissing(wp);
        for (var ch : wp.children()) {
            removeFailed(ch);
        }
    }

    private void removeFailed(Waiting wp, Object failure) {
        wp.setState(State.FAILED);
        log.warn("Failed: {} reason: {} on: {}", wp, failure, conf.logLabel());
        failed.add(wp.hash());
        remove(wp);
        forgetMissing(wp);
        for (var ch : wp.children()) {
            removeFailed(ch);
        }
    }

    /**
     * CASCADE FAILURE RECOVERY (Delos-7p41): Mark a unit as experiencing transient failure.
     * This is used for missing parents that may become available soon (network blip).
     * If the failure persists beyond parentFailureRetryTimeoutMillis, it will be promoted
     * to permanent failure with cascade to children.
     *
     * Package-private for testing.
     *
     * @param wp the waiting unit experiencing transient failure
     */
    void markTransientFailure(Waiting wp) {
        writeLocked(() -> {
            wp.markTransientFailure();
            transientFailures.put(wp.hash(), wp);
            log.debug("Marked transient failure (attempt {}): {} on: {}", wp.getTransientFailureCount(), wp,
                      conf.logLabel());
            return null;
        });
    }

    /**
     * CASCADE FAILURE RECOVERY (Delos-7p41): Resolve a transient failure.
     * Called when a previously missing parent becomes available.
     *
     * Package-private for testing.
     *
     * @param wp the waiting unit whose failure was resolved
     */
    void resolveTransientFailure(Waiting wp) {
        writeLocked(() -> {
            wp.clearTransientFailure();
            transientFailures.remove(wp.hash());
            log.debug("Resolved transient failure: {} on: {}", wp, conf.logLabel());
            return null;
        });
    }

    /**
     * CASCADE FAILURE RECOVERY (Delos-7p41): Process transient failures and promote
     * timed-out failures to permanent with cascade to children.
     *
     * Nothing schedules this.
     *
     * Package-private for testing.
     */
    void processFailureTimeouts() {
        writeLocked(() -> {
            var timedOut = new ArrayList<Waiting>();
            var timeout = conf.parentFailureRetryTimeoutMillis();

            // Find units whose transient failures have timed out
            for (var entry : transientFailures.entrySet()) {
                var wp = entry.getValue();
                if (wp.isTransientFailureTimedOut(timeout)) {
                    timedOut.add(wp);
                    log.warn(
                    "Transient failure timeout exceeded ({}ms, {} attempts): {} - promoting to permanent failure on: {}",
                    timeout, wp.getTransientFailureCount(), wp, conf.logLabel());
                }
            }

            // Promote to permanent failure and cascade
            for (var wp : timedOut) {
                transientFailures.remove(wp.hash());
                removeFailed(wp, "Transient failure timeout");
            }

            return null;
        });
    }

    /** Whether the vote is from the member that cast it. One with more to it than a signature is checked as any other */
    private static boolean isDirect(int source, Sig signature, short partner) {
        return source == partner && signature.getSerializedSize() <= LARGEST_SIGNATURE;
    }

    /** The vote is new here. It may have been here before, and have had to go */
    private void came(Digest vote, boolean direct) {
        if (direct) {
            unproven.put(vote, System.nanoTime() - started);
        } else {
            unproven.remove(vote);
        }
    }

    /** Whether the vote can be passed on, as far as is known without a check. A new one is on its way from its own member */
    private boolean mayBePassedOn(Digest vote, long now) {
        var came = unproven.get(vote);
        return came == null || came != REFUTED && now - came >= TimeUnit.MILLISECONDS.toNanos(conf.passOnAfterMs());
    }

    /** Whether others can be shown the vote. Its signature is checked once at most, and only when another lacks the vote */
    private boolean isProven(Digest vote, BooleanSupplier check) {
        if (!unproven.containsKey(vote)) {
            return true;
        }
        if (check.getAsBoolean()) {
            unproven.remove(vote);
            return true;
        }
        unproven.computeIfPresent(vote, (_, _) -> REFUTED);
        return false;
    }

    /**
     * Whether a member has use for votes for the unit now. It has if it takes the unit: that is one of the WINDOW which
     * follow those of the creator that it has output.
     * <p>
     * It has none for one that it has output. Nor do the others need it to pass these on: it committed the unit before it
     * output it, and a commit is offered by its own member for as long as the epoch is open. So the members that have
     * output a unit bring the rest there with their own commits. The votes for those further on would come long before the
     * units.
     * <p>
     * A member that comes back has the units it had output, and none of the votes of others. Without this it is sent the
     * votes of all of the epoch, and signatures are checked for each, before it gets to the first unit it lacks.
     *
     * @param output - of each creator, how many units the member has output, or what a faulty one says it has. None if it
     *               does not say
     */
    private boolean needsVotes(List<Integer> output, long unit) {
        final var id = PreUnit.decode(unit);
        final var creator = id.creator();
        if (creator < 0 || creator >= conf.nProc()) { // a vote of a faulty member may name any
            return false;
        }
        final var next = creator < output.size() ? output.get(creator) : 0;
        return id.height() >= next && id.height() - WINDOW < next;
    }

    /**
     * Provide the missing state from the receiver based on the supplied haves
     */
    private void update(Have have, Missing.Builder builder, Room room) {
        final var output = have.getOutputList();
        // now and then whatever the sums say, as a faulty member can have those of two others be the same
        final var all = ThreadLocalRandom.current().nextInt(CHECKS_OF_ALL * conf.nProc()) == 0;
        final var differingCommits = namesOfCommits.differing(all ? List.of() : have.getCommitSumsList());
        final var differingPrevotes = namesOfPrevotes.differing(all ? List.of() : have.getPrevoteSumsList());
        final var now = System.nanoTime() - started;
        var commits = new ArrayList<Signed<SignedCommit>>();
        if (Names.any(differingCommits)) {
            final var had = BloomFilter.from(have.getHaveCommits());
            signedCommits.forEach((name, c) -> {
                final var unit = c.getCommit().getUnit();
                if (differingCommits[levelOf(unit) % Names.SUMS] && needsVotes(output, unit) && mayBePassedOn(name, now)
                && !isOnItsWay(name, now) && !had.contains(name)) {
                    commits.add(new Signed<>(name, c));
                }
            });
        }
        var prevotes = new ArrayList<Signed<SignedPreVote>>();
        if (Names.any(differingPrevotes)) {
            final var had = BloomFilter.from(have.getHavePreVotes());
            signedPrevotes.forEach((name, p) -> {
                final var unit = p.getVote().getUnit();
                if (differingPrevotes[levelOf(unit) % Names.SUMS] && needsVotes(output, unit) && mayBePassedOn(name, now)
                && !isOnItsWay(name, now) && !had.contains(name)) {
                    prevotes.add(new Signed<>(name, p));
                }
            });
        }
        // This member's own votes come first: the others' may be a faulty member's, made up to fill the room
        for (var own : new boolean[] { true, false }) {
            Room.offer(commits, c -> {
                if (own == (c.signed().getCommit().getSource() == conf.pid()) && room.forVote(c.signed())
                && isProven(c.hash(), () -> isSigned(c.signed()))) {
                    builder.addCommits(c.signed());
                }
            });
            Room.offer(prevotes, p -> {
                if (own == (p.signed().getVote().getSource() == conf.pid()) && room.forVote(p.signed())
                && isProven(p.hash(), () -> isSigned(p.signed()))) {
                    builder.addPrevotes(p.signed());
                }
            });
        }
        if (Names.any(namesOfUnits.differing(all ? List.of() : have.getUnitSumsList()))) {
            final BloomFilter<Digest> pubf = BloomFilter.from(have.getHaveUnits());
            missing(pubf, builder, room);
        }
    }

    /**
     * Validate signed commit signature.
     * CRITICAL: Fails CLOSED (rejects) when verifiers unavailable.
     * Never accepts signatures when verifiers cannot validate them (fail-safe design).
     */
    private boolean validate(SignedCommit c, short partner) {
        if (verifiers == null || verifiers.length == 0) {
            log.warn("Cannot validate commit - verifiers unavailable on: {}", conf.logLabel());
            return false;  // CRITICAL FIX: Fail-closed, not fail-open
        }
        var commit = c.getCommit();
        if (!c.equals(SignedCommit.newBuilder()
                                  .setCommit(Commit.newBuilder()
                                                   .setUnit(commit.getUnit())
                                                   .setSource(commit.getSource())
                                                   .setHash(Digest.from(commit.getHash()).toDigeste()))
                                  .setSignature(JohnHancock.from(c.getSignature()).toSig())
                                  .build())) {
            log.warn("Refusing commit with more in it than a vote, from source: {} on: {}", commit.getSource(),
                     conf.logLabel());
            return false;
        }
        var source = commit.getSource();
        if (source < 0 || source >= verifiers.length) {
            log.warn("Invalid commit source: {} (verifiers length: {}) on: {}", source, verifiers.length,
                     conf.logLabel());
            return false;
        }
        var verifier = verifiers[source];
        if (verifier == null) {
            log.warn("No verifier for commit source: {} on: {}", source, conf.logLabel());
            return false;
        }
        return isDirect(source, c.getSignature(), partner) || isSigned(c);
    }

    private boolean isSigned(SignedCommit c) {
        final var commit = c.getCommit();
        final var source = commit.getSource();
        final var verifier = verifiers[source];
        var signature = JohnHancock.from(c.getSignature());
        final long startVerify = System.nanoTime();
        var valid = verifier.verify(signature, COMMIT, commit.toByteString());
        final long verifyTimeUs = (System.nanoTime() - startVerify) / 1000;
        if (!valid) {
            log.warn("Invalid commit signature from source: {} signer algo: {} verifier: {} on: {}",
                     source, conf.signer().algorithm(), verifier, conf.logLabel());
        } else {
            log.debug("Timing - commit sig verify: {}μs source={} on: {}", verifyTimeUs, source, conf.logLabel());
        }
        return valid;
    }

    /**
     * Validate signed pre-vote signature.
     * CRITICAL: Fails CLOSED (rejects) when verifiers unavailable.
     * Never accepts signatures when verifiers cannot validate them (fail-safe design).
     */
    private boolean validate(SignedPreVote pv, short partner) {
        if (verifiers == null || verifiers.length == 0) {
            log.warn("Cannot validate prevote - verifiers unavailable on: {}", conf.logLabel());
            return false;  // CRITICAL FIX: Fail-closed, not fail-open
        }
        var vote = pv.getVote();
        if (!pv.equals(SignedPreVote.newBuilder()
                                    .setVote(PreVote.newBuilder()
                                                    .setUnit(vote.getUnit())
                                                    .setSource(vote.getSource())
                                                    .setHash(Digest.from(vote.getHash()).toDigeste()))
                                    .setSignature(JohnHancock.from(pv.getSignature()).toSig())
                                    .build())) {
            log.warn("Refusing prevote with more in it than a vote, from source: {} on: {}", vote.getSource(),
                     conf.logLabel());
            return false;
        }
        var source = vote.getSource();
        if (source < 0 || source >= verifiers.length) {
            log.warn("Invalid prevote source: {} (verifiers length: {}) on: {}", source, verifiers.length,
                     conf.logLabel());
            return false;
        }
        var verifier = verifiers[source];
        if (verifier == null) {
            log.warn("No verifier for prevote source: {} on: {}", source, conf.logLabel());
            return false;
        }
        return isDirect(source, pv.getSignature(), partner) || isSigned(pv);
    }

    private boolean isSigned(SignedPreVote pv) {
        final var vote = pv.getVote();
        final var source = vote.getSource();
        final var verifier = verifiers[source];
        var signature = JohnHancock.from(pv.getSignature());
        final long startVerify = System.nanoTime();
        var valid = verifier.verify(signature, PREVOTE, vote.toByteString());
        final long verifyTimeUs = (System.nanoTime() - startVerify) / 1000;
        if (!valid) {
            log.warn("Invalid prevote signature from source: {} signer algo: {} verifier: {} on: {}",
                     source, conf.signer().algorithm(), verifier, conf.logLabel());
        } else {
            log.debug("Timing - prevote sig verify: {}μs source={} on: {}", verifyTimeUs, source, conf.logLabel());
        }
        return valid;
    }

    /**
     * A unit has a quorum of parents on the level below it, and no parent above that level. A dealing unit has none at
     * all. The Creator makes no other unit, and one that has fewer can be built without having heard of a unit that a
     * quorum voted for.
     */
    private boolean validateParents(Waiting wp) {
        int count = parentsOnPreviousLevel(wp.pu());
        var heights = wp.pu().view().heights();
        boolean result = count >= quorum && Arrays.stream(heights).allMatch(h -> h < wp.height());
        if (!result) {
            log.error("Failed validation: {} expected: {} found: {} heights: {} on: {}", wp, quorum, count, heights,
                      conf.logLabel());
        }
        return result;
    }

    /**
     * PROPOSED -> WAITING_ON_ROUND -> PREVOTED -> WAITING_FOR_PARENTS -> COMMITTED -> OUTPUT
     *
     * FAILED can occur at each state transition
     */
    public enum State {
        COMMITTED, FAILED, OUTPUT, PREVOTED, PROPOSED, WAITING_FOR_PARENTS, WAITING_ON_ROUND
    }

    /** A creator was found to have signed two units for one height */
    private static final class Equivocation extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private Equivocation(String message) {
            super(message);
        }
    }

    public record Signed<T>(Digest hash, T signed) {
    }

    /** A unit whose prevote is withheld, and when to ask again whether this process vouches for its data */
    private static final class Unvouched {
        private final Waiting unit;
        private       int     interval = 1;
        private       int     left     = 1;

        private Unvouched(Waiting unit) {
            this.unit = unit;
        }

        private boolean isDue() {
            if (--left > 0) {
                return false;
            }
            interval = Math.min(interval * 2, MAX_UPDATES_UNASKED);
            left = interval;
            return true;
        }
    }

    private record Proposal(Digest hash, PreUnit_s unit, boolean verified, boolean vouched) {
    }

    /** The digests charged to each member, of at most its share */
    private static final class Charges {
        private final Map<Digest, Short> charged = new HashMap<>();
        private final int[]              count;
        private final int                share;

        private Charges(int members, int share) {
            this.count = new int[members];
            this.share = share;
        }

        private boolean charge(Digest digest, short member) {
            if (count[member] >= share) {
                return false;
            }
            count[member]++;
            charged.put(digest, member);
            return true;
        }

        private void clear() {
            charged.clear();
            Arrays.fill(count, 0);
        }

        private void release(Digest digest) {
            var member = charged.remove(digest);
            if (member != null) {
                count[member]--;
            }
        }
    }
}
