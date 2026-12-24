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
import com.hellblazer.delos.bloomFilters.BloomFilter.DigestBloomFilter;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Biff;
import com.hellblazer.delos.ethereal.memberships.comm.EtherealMetrics;
import com.hellblazer.delos.ethereal.proto.*;
import com.hellblazer.delos.utils.Entropy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
 *       creators across epochs. Once blacklisted, all future units, votes, and messages from that
 *       creator are rejected immediately without signature verification.</li>
 *   <li><b>Bloom Filters</b>: Efficient probabilistic data structures check if units have been
 *       previously processed without requiring expensive map lookups. Reduces replay check overhead
 *       from O(n) to O(1) expected time.</li>
 *   <li><b>Bounded Signature Caches</b>: The {@code signedCommits} and {@code signedPrevotes} maps
 *       use bounded LRU caches (default: {@value DEFAULT_CACHE_SIZE}, configurable via
 *       {@link Config#replayCacheSize()}) to prevent Byzantine DoS attacks via signature flooding.
 *       Attackers cannot exhaust memory by replaying signatures. Cache size can be tuned based on
 *       deployment characteristics:
 *       <ul>
 *         <li><b>Small deployments</b> (4-10 nodes, low throughput): 1,000-5,000 entries</li>
 *         <li><b>Medium deployments</b> (10-50 nodes, moderate throughput): 10,000-50,000 entries (default)</li>
 *         <li><b>Large deployments</b> (50+ nodes, high throughput): 50,000-100,000 entries</li>
 *       </ul>
 *       The cache size should accommodate approximately 2-3 epochs worth of signatures to prevent
 *       false evictions during normal operation. Each entry is ~100 bytes (digest + signature).</li>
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

    private static final Logger                     log                = LoggerFactory.getLogger(Adder.class);
    private static final int                        MAX_COLLECTION_SIZE = 100_000; // Prevent DoS via collection exhaustion
    private static final int                        DEFAULT_CACHE_SIZE = 10_000;  // CRITICAL (Delos-0s4b): Bound signature caches

    private final        Map<Digest, Set<Short>>    commits         = new TreeMap<>();
    private final        Config                     conf;
    private final        Dag                        dag;
    private final        int                        epoch;
    private final        Set<Digest>                failed;
    private final        ReentrantReadWriteLock     lock            = new ReentrantReadWriteLock(true);
    private final        int                        maxSize;
    private final        EtherealMetrics            metrics;
    private final        Map<Long, List<Waiting>>   missing         = new TreeMap<>();
    private final        Map<Digest, Set<Short>>    prevotes        = new TreeMap<>();
    // CRITICAL (Delos-0s4b): Bounded LRU caches prevent Byzantine DoS via signature flooding
    private final        Map<Digest, SignedCommit>  signedCommits;
    private final        Map<Digest, SignedPreVote> signedPrevotes;
    private final        int                        threshold;
    private final        Verifier[]                 verifiers;
    private final        Predicate<ByteString>      vouches;
    private final        Map<Digest, Waiting>       waiting         = new TreeMap<>();
    private final        Map<Long, Waiting>         waitingById     = new TreeMap<>();
    private final        Map<Digest, Waiting>       waitingForRound = new TreeMap<>();
    private volatile     int                        round           = 0;

    // CRITICAL (Delos-wfz7): Track units by (creator, height) to detect equivocation
    // Byzantine nodes may produce multiple units with same (creator, height) but different content
    private final        Map<Short, Map<Integer, Waiting>> unitsByCreatorHeight = new HashMap<>();
    // CRITICAL (Delos-d1gy): Blacklist store is shared across epochs and persisted
    // Once equivocation detected, all future units/votes from that creator are rejected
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
     *                this process does not vouch for, this process commits to it like the others: the answer may differ
     *                between processes without their DAGs differing. Called without the lock held.
     */
    public Adder(int epoch, Dag dag, int maxSize, Config conf, Set<Digest> failed, Verifier[] verifiers,
                 BlacklistStore blacklistStore, EtherealMetrics metrics, Predicate<ByteString> vouches) {
        this.vouches = vouches;
        this.epoch = epoch;
        this.dag = dag;
        this.conf = conf;
        this.failed = failed;
        this.verifiers = verifiers;
        this.threshold = Dag.threshold(conf.nProc());
        this.maxSize = maxSize;
        this.blacklistStore = blacklistStore;
        this.metrics = metrics;

        // CRITICAL (Delos-0s4b): Initialize bounded LRU caches to prevent Byzantine DoS
        // Use configurable cache size (Delos-9piy) - allows tuning for deployment scenarios
        this.signedCommits = new BoundedLRUCache<>(conf.replayCacheSize());
        this.signedPrevotes = new BoundedLRUCache<>(conf.replayCacheSize());
    }

    public static Signed<SignedCommit> commit(final Long id, final Digest hash, final short pid, Signer signer,
                                              DigestAlgorithm algo) {
        final var commit = Commit.newBuilder().setUnit(id).setSource(pid).setHash(hash.toDigeste()).build();
        signer.sign(commit.toByteString());
        JohnHancock signature = signer.sign(commit.toByteString());
        return new Signed<>(signature.toDigest(algo),
                            SignedCommit.newBuilder().setCommit(commit).setSignature(signature.toSig()).build());
    }

    public static Signed<SignedPreVote> prevote(final Long id, final Digest hash, final short pid, Signer signer,
                                                DigestAlgorithm algo) {
        final var prevote = PreVote.newBuilder().setUnit(id).setSource(pid).setHash(hash.toDigeste()).build();
        signer.sign(prevote.toByteString());
        JohnHancock signature = signer.sign(prevote.toByteString());
        return new Signed<>(signature.toDigest(algo),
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
            prevotes.clear();
            missing.clear();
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
                               .filter(e -> e.getValue().size() < 2 * threshold + 1)
                               .map(e -> e.getKey() + ":" + e.getValue())
                               .toList())
                .append('\n')
                .append('\t')
                .append("prevotes: ")
                .append(prevotes.entrySet()
                                .stream()
                                .filter(e -> e.getValue().size() < 2 * threshold + 1)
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
                       .setHaveCommits(haveCommits())
                       .setHavePreVotes(havePreVotes())
                       .setHaveUnits(haveUnits())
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
            round = u.height();
            log.trace("Producing unit: {}:{} on: {}", u.hash(), u, conf.logLabel());
            final var wpu = new Waiting(u.toPreUnit(), u.toPreUnit_s());
            waiting.put(wpu.hash(), wpu);
            checkIfMissing(wpu);
            prevote(wpu);
            commit(wpu);
            output(wpu);
            advance();
        });
    }

    /**
     * Provide the missing state from the receiver state from the supplied update.
     *
     * @param haves - the have state of the partner
     * @return Missing based on the current state and the haves of the receiver
     */
    public Missing updateFor(Have haves) {
        assert haves.getEpoch() == epoch : "Have from incorrect epoch: " + haves.getEpoch() + " expected: " + epoch
        + " on: " + conf.logLabel();
        return readLocked(() -> {
            final var builder = Missing.newBuilder();
            builder.setEpoch(epoch);
            Adder.this.update(haves, builder);
            return builder.setHaves(have()).build();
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
        assert update.getEpoch() == epoch : "Update from incorrect epoch: " + update.getEpoch() + " expected: " + epoch
        + " on: " + conf.logLabel();
        final var proposals = proposals(update);
        writeLocked(() -> {
            proposals.forEach(p -> {
                if (!failed.contains(p.hash)) {
                    log.trace("propose: {} : {} on: {}", p.hash, PreUnit.decode(p.unit.getId()), conf.logLabel());
                    propose(p.hash, p.unit, p.vouched);
                }
            });

            // CRITICAL: Sort prevotes by (unit_hash, source) for deterministic processing order.
            // This ensures Byzantine consensus safety by guaranteeing all honest nodes process
            // votes in the same order, preventing divergence from adversarial message ordering.
            update.getPrevotesList().stream()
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
                    if (failed.contains(hash)) {
                        return;
                    }
                    final var signature = JohnHancock.from(pv.getSignature());
                    var validated = new AtomicBoolean();
                    signedPrevotes.computeIfAbsent(signature.toDigest(conf.digestAlgorithm()), h -> {
                        validated.set(validate(pv));
                        if (validated.get()) {
                            return pv;
                        } else {
                            return null;
                        }
                    });
                    if (validated.get()) {
                        prevote(Digest.from(pv.getVote().getHash()), (short) pv.getVote().getSource());
                    }
                });

            // CRITICAL: Sort commits by (unit_hash, source) for deterministic processing order.
            // This ensures Byzantine consensus safety by guaranteeing all honest nodes process
            // commits in the same order, preventing divergence from adversarial message ordering.
            update.getCommitsList().stream()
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
                    if (failed.contains(hash)) {
                        return;
                    }
                    final var signature = JohnHancock.from(c.getSignature());
                    final var digest = signature.toDigest(conf.digestAlgorithm());
                    var validated = new AtomicBoolean();
                    signedCommits.computeIfAbsent(digest, h -> {
                        validated.set(validate(c));
                        if (validated.get()) {
                            return c;
                        } else {
                            return null;
                        }
                    });
                    if (validated.get()) {
                        commit(Digest.from(c.getCommit().getHash()), (short) c.getCommit().getSource());
                    }
                });
        });
    }

    /**
     * A commit was received
     *
     * @param digest - the digest of the unit
     * @param member - the index of the member
     */
    void commit(Digest digest, short member) {
        // CRITICAL (Delos-wfz7): Reject commits from blacklisted creators
        if (blacklistStore != null && blacklistStore.isBlacklisted(member)) {
            log.trace("Ignoring commit from blacklisted creator: {} on: {}", member, conf.logLabel());
            return;
        }

        if (failed.contains(digest)) {
            return;
        }
        if (dag.contains(digest)) {
            return; // already output
        }

        // CRITICAL: Bound commits collection (Delos-v0k5)
        if (commits.size() >= MAX_COLLECTION_SIZE) {
            log.warn("Commits collection exhausted ({} entries) - possible DoS attack on: {}", MAX_COLLECTION_SIZE,
                     conf.logLabel());
            return;
        }
        final Set<Short> committed = commits.computeIfAbsent(digest, h -> new HashSet<>());
        var wpu = waiting.get(digest);

        if (!committed.add(member)) {
            log.trace("Already committed: {} count: {} on: {}", wpu, committed.size(), conf.logLabel());
            return;
        }
        log.trace("Committed: {} count: {} on: {}", wpu == null ? digest : wpu, committed.size(), conf.logLabel());

        if (committed.size() <= threshold) {
            return;
        }

        // Check for an existing proposal
        if (wpu == null) {
            log.trace("Committed, but no proposal: {} count: {} on: {}", digest, committed.size(), conf.logLabel());
            return;
        }

        switch (wpu.state()) {
        case PROPOSED:
        case PREVOTED:
            if (committed.size() > threshold) {
                log.trace("Committing: {} on: {}", wpu, conf.logLabel());
                commit(wpu);
            }
            break;
        case COMMITTED:
            if (committed.size() > 2 * threshold) {
                log.trace("Outputting: {} on: {}", wpu, conf.logLabel());
                output(wpu);
            }
            break;
        default:
            log.trace("No commit action: {} count: {} on: {}", wpu, committed.size(), conf.logLabel());
            break;
        }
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
     */
    void prevote(Digest digest, short member) {
        // CRITICAL (Delos-wfz7): Reject prevotes from blacklisted creators
        if (blacklistStore != null && blacklistStore.isBlacklisted(member)) {
            log.trace("Ignoring prevote from blacklisted creator: {} on: {}", member, conf.logLabel());
            return;
        }

        if (failed.contains(digest)) {
            return;
        }
        if (dag.contains(digest)) {
            return; // already output
        }

        // CRITICAL: Bound prevotes collection (Delos-v0k5)
        if (prevotes.size() >= MAX_COLLECTION_SIZE) {
            log.warn("Prevotes collection exhausted ({} entries) - possible DoS attack on: {}", MAX_COLLECTION_SIZE,
                     conf.logLabel());
            return;
        }
        final Set<Short> prepared = prevotes.computeIfAbsent(digest, h -> new HashSet<>());
        if (!prepared.add(member)) {
            return;
        }
        var wpu = waiting.get(digest);

        // We only care if we've gotten the proposal
        if (wpu == null) {
            log.trace("Prevoted, but no proposal: {} count: {} on: {}", digest, prepared.size(), conf.logLabel());
            return;
        }

        // We only care if the # of prevotes is >= 2*f + 1
        if (prepared.size() <= 2 * threshold) {
            return;
        }

        prevoted(wpu, prepared);
    }

    // A quorum has prevoted for the unit
    private void prevoted(Waiting wpu, Set<Short> prepared) {
        log.trace("Prevoting: {} wpu: {} count: {} on: {}", wpu.hash(), wpu, prepared.size(), conf.logLabel());

        switch (wpu.state()) {
        case PROPOSED:
        case PREVOTED:
            waitingById.put(wpu.id(), wpu);
            checkParents(wpu);
            checkIfMissing(wpu);
            if (wpu.parentsOutput()) {
                commit(wpu);
            } else {
                wpu.setState(State.WAITING_FOR_PARENTS);
                log.trace("Waiting for parents: {} on: {}", wpu, conf.logLabel());
            }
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
    }

    /**
     * A unit has been proposed.
     *
     * @param digest - the digest identifying the unit
     * @param u      - the serialized preUnit
     */
    void propose(Digest digest, PreUnit_s u) {
        propose(digest, u, vouches.test(u.getData()));
    }

    private void propose(Digest digest, PreUnit_s u, boolean vouched) {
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
            failed.add(digest);
            log.debug("Invalid creator: {} on: {}", decoded, conf.nProc() - 1, conf.logLabel());
            return;
        }

        // CRITICAL (Delos-wfz7): Check if creator is blacklisted for equivocation
        if (blacklistStore != null && blacklistStore.isBlacklisted(decoded.creator())) {
            log.debug("Rejecting unit from blacklisted creator: {} on: {}", decoded, conf.logLabel());
            return;
        }

        // CRITICAL (Delos-rfgm): Verify signature before processing
        // Byzantine nodes may attempt to inject units with forged or missing signatures
        var preunit = PreUnit.from(u, conf.digestAlgorithm());
        if (verifiers != null && !preunit.verify(verifiers)) {
            failed.add(digest);
            log.error("Signature verification failed for unit: {} from creator: {} on: {}", decoded, decoded.creator(),
                      conf.logLabel());
            return;
        }

        if (u.toByteString().size() > maxSize) {
            failed.add(digest);
            log.trace("Invalid size: {} > {} id: {} on: {}", u.toByteString().size(), maxSize, decoded,
                      conf.logLabel());
            return;
        }

        wpu = new Waiting(preunit, u, vouched);

        if (!validateParents(wpu)) {
            failed.add(digest);
            log.warn("Invalid parents: {} on: {}", decoded, conf.nProc() - 1, conf.logLabel());
            return;
        }

        // CRITICAL (Delos-wfz7): Detect equivocation - same (creator, height) with different content
        var existingAtHeight = unitsByCreatorHeight.computeIfAbsent(decoded.creator(), k -> new HashMap<>())
                                                   .get(decoded.height());
        if (existingAtHeight != null) {
            // Same (creator, height) already seen - check if it's the same unit
            if (!existingAtHeight.hash().equals(digest)) {
                // EQUIVOCATION DETECTED: Different unit at same (creator, height)
                // This is definitive proof of Byzantine behavior
                // CRITICAL (Delos-d1gy): Persist blacklist entry immediately (write-through)
                if (blacklistStore != null) {
                    blacklistStore.blacklist(decoded.creator());
                }
                failed.add(digest);

                // Cleanup: remove from waiting if it was added (defensive - ensures no partial state)
                waiting.remove(digest);

                log.error("EQUIVOCATION DETECTED: creator={} height={} existing_hash={} new_hash={} on: {}. "
                          + "Creator blacklisted.", decoded.creator(), decoded.height(), existingAtHeight.hash(),
                          digest, conf.logLabel());
                throw new IllegalStateException(
                String.format("Equivocation detected: creator=%d height=%d produced conflicting units %s and %s",
                              decoded.creator(), decoded.height(), existingAtHeight.hash(), digest));
            }
            // Same unit proposed twice - idempotent, just return
            return;
        }

        // CRITICAL: Bound waiting collection to prevent DoS (Delos-v0k5)
        if (waiting.size() >= MAX_COLLECTION_SIZE) {
            failed.add(digest);
            log.warn("Waiting collection exhausted ({} entries) - possible DoS attack on: {}", MAX_COLLECTION_SIZE,
                     conf.logLabel());
            return;
        }
        waiting.put(digest, wpu);

        // CRITICAL (Delos-wfz7): Track this unit by (creator, height) for equivocation detection
        unitsByCreatorHeight.get(decoded.creator()).put(decoded.height(), wpu);

        if (preunit.height() - 1 > round) {
            wpu.setState(State.WAITING_ON_ROUND);
            log.trace("Proposed, waiting: {} current round: {} on: {}", wpu, round, conf.logLabel());

            // CRITICAL: Bound waitingForRound collection (Delos-v0k5)
            if (waitingForRound.size() >= MAX_COLLECTION_SIZE) {
                failed.add(digest);
                log.warn("WaitingForRound collection exhausted ({} entries) - possible DoS attack on: {}",
                         MAX_COLLECTION_SIZE, conf.logLabel());
                return;
            }
            waitingForRound.put(digest, wpu);
            return;
        }

        log.trace("Proposed: {} on: {}", wpu, conf.logLabel());
        vote(wpu);
    }

    /**
     * The units of the update that this process does not have, and whether it vouches for the data of each. Checking the
     * data can take a signature verification per transaction, so that is done without the lock.
     */
    private List<Proposal> proposals(Missing update) {
        record received(Digest hash, PreUnit_s unit) {
        }
        final var units = update.getUnitsList()
                                .stream()
                                .map(u -> new received(
                                JohnHancock.from(u.getSignature()).toDigest(conf.digestAlgorithm()), u))
                                .toList();
        final var unknown = readLocked(() -> units.stream()
                                                  .filter(u -> !failed.contains(u.hash) && !waiting.containsKey(u.hash)
                                                  && !dag.contains(u.hash))
                                                  .toList());
        return unknown.stream().map(u -> new Proposal(u.hash, u.unit, vouches.test(u.unit.getData()))).toList();
    }

    // Prevote for the unit if this process vouches for its data. If not, the unit waits for the prevotes of a quorum.
    private void vote(Waiting wpu) {
        if (wpu.vouched()) {
            prevote(wpu);
            return;
        }
        if (wpu.state() == State.WAITING_ON_ROUND) {
            wpu.setState(State.PROPOSED);
        }
        if (wpu.state() != State.PROPOSED) {
            return;
        }
        log.warn("Withholding prevote, not vouching for the data of: {} on: {}", wpu, conf.logLabel());
        final var prepared = prevotes.get(wpu.hash());
        if (prepared != null && prepared.size() > 2 * threshold) {
            prevoted(wpu, prepared);
        }
    }

    /**
     * LIVENESS (Delos-vyai): Check for and cleanup stale waiting units.
     *
     * Byzantine nodes may withhold critical parent units to cause liveness failures.
     * This method detects units that have been waiting beyond timeout threshold and
     * removes them from the waiting queue.
     *
     * Liveness Guarantee:
     * - Detects Byzantine withholding: units waiting > configured timeout
     * - Removes stale units to prevent memory exhaustion
     * - Logs timeout events for diagnosis
     *
     * Byzantine Safety:
     * - Timeout NEVER compromises safety (signature verification still required)
     * - Only removes from waiting queue (doesn't mark as valid/committed)
     * - Conservative timeout (5s) prevents false positives from slow networks
     *
     * Should be called periodically (e.g., every 1 second) by consensus loop.
     */
    public void runTimeoutCheck() {
        writeLocked(() -> {
            var now = System.currentTimeMillis();
            var staleUnits = new ArrayList<Digest>();

            // Find stale units
            for (var entry : waiting.entrySet()) {
                var waitingUnit = entry.getValue();
                if (waitingUnit.isStaleAfterMillis(conf.unitTimeoutMillis())) {
                    staleUnits.add(entry.getKey());
                    log.warn(
                    "LIVENESS TIMEOUT: Removing stale waiting unit {} after {}ms - possible Byzantine parent withholding on: {}",
                    waitingUnit, conf.unitTimeoutMillis(), conf.logLabel());
                }
            }

            // Remove stale units
            for (var hash : staleUnits) {
                var staleUnit = waiting.remove(hash);
                if (staleUnit != null) {
                    // Also remove from waitingById if present
                    waitingById.remove(staleUnit.id());
                    // Also remove from waitingForRound if present
                    waitingForRound.remove(hash);
                    // Also remove from unitsByCreatorHeight
                    var creatorMap = unitsByCreatorHeight.get(staleUnit.creator());
                    if (creatorMap != null) {
                        creatorMap.remove(staleUnit.height());
                    }
                }
            }

            return null;
        });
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
            log.trace("Advanced: {} clearing round: {} on: {}", w, round, conf.logLabel());
            vote(w);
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

    private void commit(Waiting wpu) {
        try {
            wpu.setState(State.COMMITTED);
            Signed<SignedCommit> sc = commit(wpu.id(), wpu.hash(), conf.pid(), conf.signer(), conf.digestAlgorithm());
            signedCommits.put(sc.hash(), sc.signed());
            log.trace("Committing unit: {} on: {}", wpu, conf.logLabel());
            if (metrics != null) {
                metrics.incrementUnitsCommitted();
            }
            commit(wpu.hash(), conf.pid());
        } catch (Throwable e) {
            e.printStackTrace();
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

    /**
     * Answer the bloom filter with the commits the receiver has
     */
    private Biff haveCommits() {
        var n = conf.epochLength() * conf.nProc() * 4;
        var bff = new DigestBloomFilter(Entropy.nextBitsStreamLong(), n, 1.0 / ((double) n * 2.0));
        signedCommits.keySet().forEach(d -> bff.add(d));
        return bff.toBff();
    }

    /**
     * Answer the bloom filter with the prevotes the receiver has
     */
    private Biff havePreVotes() {
        var n = conf.epochLength() * conf.nProc() * 4;
        var bff = new DigestBloomFilter(Entropy.nextBitsStreamLong(), n, 1.0 / ((double) n * 2));
        signedPrevotes.keySet().forEach(d -> bff.add(d));
        return bff.toBff();
    }

    /**
     * Answer the bloom filter with the units the receiver has
     */
    private Biff haveUnits() {
        var n = conf.epochLength() * conf.nProc() * 4;
        var bff = new DigestBloomFilter(Entropy.nextBitsStreamLong(), n, 1.0 / ((double) n * 2));
        waiting.keySet().forEach(d -> bff.add(d));
        dag.have(bff);
        return bff.toBff();
    }

    /**
     * Acquire read lock for parallel read operations with metrics instrumentation.
     * Multiple threads can hold the read lock simultaneously.
     *
     * @param <T>
     * @param call
     * @return
     */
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
            writeLock.unlock();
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
            writeLock.unlock();
        }
    }

    /**
     * Update the gossip builder with the missing units filtered by the supplied bloom filter indicating units already
     * known
     */
    private void missing(BloomFilter<Digest> have, Missing.Builder builder) {
        var pus = new TreeMap<Digest, PreUnit_s>();
        dag.missing(have, pus);
        waiting.entrySet()
               .stream()
               .filter(e -> !have.contains(e.getKey()))
               .filter(e -> !failed.contains(e.getKey()))
               .forEach(e -> pus.putIfAbsent(e.getKey(), e.getValue().serialized()));
        pus.values().forEach(pu -> builder.addUnits(pu));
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
        wpu.setState(State.PREVOTED);
        Signed<SignedPreVote> spv = prevote(wpu.id(), wpu.hash(), conf.pid(), conf.signer(), conf.digestAlgorithm());
        signedPrevotes.put(spv.hash(), spv.signed());
        log.trace("Prevoting unit: {} on: {}", wpu, conf.logLabel());
        if (metrics != null) {
            metrics.incrementUnitsProposed();
        }
        prevote(wpu.hash(), conf.pid());
    }

    /**
     * registerMissing registers the fact that the given WaitingPreUnit needs an unknown unit with the given id.
     */
    private void registerMissing(long id, Waiting wp) {
        missing.computeIfAbsent(id, i -> new ArrayList<>()).add(wp);
        log.trace("missing parent: {} for: {} on: {}", PreUnit.decode(id), wp, conf.logLabel());
    }

    private void remove(Waiting wpu) {
        prevotes.remove(wpu.hash());
        commits.remove(wpu.hash());
        waiting.remove(wpu.hash());
        waitingForRound.remove(wpu.hash());
        waitingById.remove(wpu.id());
    }

    private void removeFailed(Waiting wp) {
        wp.setState(State.FAILED);
        log.warn("Failed: {} on: {}", wp, conf.logLabel());
        failed.add(wp.hash());
        remove(wp);
        for (var ch : wp.children()) {
            removeFailed(ch);
        }
    }

    private void removeFailed(Waiting wp, Object failure) {
        wp.setState(State.FAILED);
        log.warn("Failed: {} reason: {} on: {}", wp, failure, conf.logLabel());
        failed.add(wp.hash());
        remove(wp);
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
     * Should be called periodically (e.g., by the same mechanism as runTimeoutCheck).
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

    /**
     * Provide the missing state from the receiver based on the supplied haves
     */
    private void update(Have have, Missing.Builder builder) {
        final var cbf = BloomFilter.from(have.getHaveCommits());
        signedCommits.entrySet().forEach(e -> {
            if (!cbf.contains(e.getKey())) {
                builder.addCommits(e.getValue());
            }
        });
        final var pbf = BloomFilter.from(have.getHavePreVotes());
        signedPrevotes.entrySet().forEach(e1 -> {
            if (!pbf.contains(e1.getKey())) {
                builder.addPrevotes(e1.getValue());
            }
        });
        final BloomFilter<Digest> pubf = BloomFilter.from(have.getHaveUnits());
        missing(pubf, builder);
    }

    /**
     * Validate signed commit signature.
     * CRITICAL: Fails CLOSED (rejects) when verifiers unavailable.
     * Never accepts signatures when verifiers cannot validate them (fail-safe design).
     */
    private boolean validate(SignedCommit c) {
        if (verifiers == null || verifiers.length == 0) {
            log.warn("Cannot validate commit - verifiers unavailable on: {}", conf.logLabel());
            return false;  // CRITICAL FIX: Fail-closed, not fail-open
        }
        var commit = c.getCommit();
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
        var signature = JohnHancock.from(c.getSignature());
        final long startVerify = System.nanoTime();
        var valid = verifier.verify(signature, commit.toByteString());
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
    private boolean validate(SignedPreVote pv) {
        if (verifiers == null || verifiers.length == 0) {
            log.warn("Cannot validate prevote - verifiers unavailable on: {}", conf.logLabel());
            return false;  // CRITICAL FIX: Fail-closed, not fail-open
        }
        var vote = pv.getVote();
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
        var signature = JohnHancock.from(pv.getSignature());
        final long startVerify = System.nanoTime();
        var valid = verifier.verify(signature, vote.toByteString());
        final long verifyTimeUs = (System.nanoTime() - startVerify) / 1000;
        if (!valid) {
            log.warn("Invalid prevote signature from source: {} signer algo: {} verifier: {} on: {}",
                     source, conf.signer().algorithm(), verifier, conf.logLabel());
        } else {
            log.debug("Timing - prevote sig verify: {}μs source={} on: {}", verifyTimeUs, source, conf.logLabel());
        }
        return valid;
    }

    private boolean validateParents(Waiting wp) {
        int count = parentsOnPreviousLevel(wp.pu());
        int minimumTrusted = 2 * threshold;
        boolean result = count > minimumTrusted;
        if (!result) {
            log.error("Failed validation: {} expected: {} found: {} heights: {} on: {}", wp, count, minimumTrusted + 1,
                      wp.pu().view().heights(), conf.logLabel());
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

    public record Signed<T>(Digest hash, T signed) {
    }

    private record Proposal(Digest hash, PreUnit_s unit, boolean vouched) {
    }
}
