/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock.NullBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.hellblazer.delos.choam.support.BatchVerificationHelper.MAX_ATTEMPTS_PER_WITNESS;
import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;
import static com.hellblazer.delos.cryptography.QualifiedBase64.signature;

/**
 * A founder's part in forming the genesis. There is one genesis, as each correct founder certifies one block only, ever,
 * and a quorum has to certify it. The founders are named by the {@link Founding}, so no change of the view matters here.
 * <p>
 * Each founder offers one join. Each countersigns, for every founder, the first valid join it is given. A join that a
 * quorum has countersigned is fixed, since no other of that founder can have as many. Once the joins of all founders are
 * fixed, each makes the block for itself, from those and its own configuration, and certifies it. No founder certifies a
 * block that it was sent. A founder that comes late may not know the keys that a countersignature was made with, so a join
 * is fixed for it too if more founders than can be faulty have it with those of a quorum.
 * <p>
 * All that a founder says is kept first, and is said again after a restart. Nothing is sent of its own accord: a founder
 * asks the others over and over until it has a genesis that is certified, and answers for as long as it runs. An answer
 * has the joins of others too, whole and with their countersignatures, as those they come from may be gone.
 *
 * @author hal.hildebrand
 */
public class GenesisExchange {
    private static final Logger log     = LoggerFactory.getLogger(GenesisExchange.class);
    /** Of the joins in an answer, together. The transport takes no more than 4 MB */
    static final         int    MAX_JOINS = 3 * 1024 * 1024;
    /** Of the key events in the joins of all founders. Each can become a transaction of the genesis */
    static final         int    MAX_EVENTS = 4096;
    /** Of a signature with the id of who made it, which is passed on and kept as it came */
    static final         int    MAX_CERTIFICATION = 4096;
    /**
     * How long an answer tells how far a founder is, from when it was asked. A group works for whole views before it
     * drops a block
     */
    static final         Duration MAX_AGE = Duration.ofSeconds(5);
    private static final String PURPOSE   = "the join of a founder";

    private final DigestAlgorithm                   algorithm;
    private final Set<Digest>                       asking = ConcurrentHashMap.newKeySet();
    private final CommonCommunications<Terminal, ?> comm;
    private final Consumer<Throwable>               failed;
    private final Runnable                          found;
    private final Founding                          founding;
    private final Digest                            id;
    private final Supplier<NextView>                key;
    private final Digest                            member;
    private final Parameters                        params;
    private final ConsensusRecords                  records;
    private final ScheduledExecutorService          scheduler;
    private final boolean                           signs; // or only passes on what it has, and takes the genesis

    // guarded by this
    private final Map<Digest, FoundingAnswer>             answers   = new HashMap<>(); // the last of each founder
    private final Map<Digest, Map<Digest, Certification>> certified = new HashMap<>(); // by the hash of the block
    private final Map<Digest, Member>                     known     = new HashMap<>();
    private final Map<Digest, Map<Digest, Offer>>         offers    = new TreeMap<>(); // by founder, and digest of the join
    private final Map<Digest, Long>                       asked     = new HashMap<>(); // when, for the last answer of each
    private final Map<Digest, Map<Digest, Digest>>        reported  = new HashMap<>(); // joins said to be fixed, by founder and who
    private final Set<Digest>                             silent    = new HashSet<>(); // when last asked
    private final Set<String>                             told      = new HashSet<>(); // the warnings given, see warnOnce
    private       HashedCertifiedBlock                    accepted;
    private       HashedCertifiedBlock                    vote;
    private       boolean                                 running;
    private       boolean                                 unkept; // what this member would say, so it says nothing

    /**
     * @param key    the consensus key this member offers, which has been kept
     * @param found  what to do when there is a genesis that this member can take, see {@link #genesis()}. Called again
     *               until this is stopped
     * @param failed what to do when this member can keep no more records
     * @throws java.io.UncheckedIOException if this member has a record of the founding, and it cannot be read
     */
    GenesisExchange(Parameters params, ConsensusRecords records, CommonCommunications<Terminal, ?> comm,
                    ScheduledExecutorService scheduler, Supplier<NextView> key, Runnable found,
                    Consumer<Throwable> failed) {
        this.params = params;
        this.records = records;
        this.comm = comm;
        this.scheduler = scheduler;
        this.key = key;
        this.found = found;
        this.failed = failed;
        algorithm = params.digestAlgorithm();
        founding = Objects.requireNonNull(params.founding());
        id = founding.digest(algorithm);
        member = params.member().getId();
        if (!founding.founders().contains(member)) {
            throw new IllegalArgumentException("Not a founder: " + member);
        }
        known.put(member, params.member());
        signs = canSign();
        restore();
    }

    /**
     * The genesis, once this member may take it: a quorum of the founders has certified it, or more of them than can be
     * faulty have accepted it
     */
    public synchronized Optional<HashedCertifiedBlock> genesis() {
        return Optional.ofNullable(accepted);
    }

    /**
     * Whether this member may go on from the genesis alone. It may not when the group has gone past its first checkpoint,
     * as the blocks after the genesis can be gone by then. It has to join the group instead, and has no seat in the
     * committee until the next view. The first checkpoint is the block after the genesis, and nothing is gone at that.
     * <p>
     * It takes a quorum of the founders to get to a later checkpoint, and a correct one of these is in any quorum that says
     * it has the genesis and no later checkpoint. So only those that have the genesis count, and only what they answered
     * when last asked, a short time ago.
     */
    public synchronized Onset onset() {
        if (accepted == null) {
            return Onset.UNKNOWN;
        }
        var now = answers.entrySet()
                         .stream()
                         .filter(e -> !silent.contains(e.getKey()) && isRecent(params, asked.get(e.getKey())))
                         .filter(e -> hasGenesis(e.getValue()))
                         .map(Map.Entry::getValue)
                         .toList();
        var past = now.stream().filter(a -> a.getCheckpoint() > 1).count();
        if (past > tolerance()) {
            return Onset.PAST;
        }
        return now.size() - past + 1 >= founding.quorum() ? Onset.GENESIS : Onset.UNKNOWN;
    }

    /** What this member says to one that asks, whoever that is */
    public synchronized FoundingAnswer answer(FoundingQuery query, Digest from) {
        var answer = FoundingAnswer.newBuilder();
        if (!query.getFounding().equals(id.toDigeste())) {
            if (founding.founders().contains(from)) {
                warnOnce(from, "has another founding, so its founders, settings, genesis data or nonce differ");
            }
            return answer.build();
        }
        if (unkept) {
            return answer.build();
        }
        if (accepted != null) {
            return answerWith(accepted, 0, query);
        }
        var fixed = Set.copyOf(query.getFixedList());
        var joins = new ArrayList<FoundingJoin>();
        offers.forEach((founder, of) -> {
            if (!fixed.contains(founder.toDigeste())) {
                of.values().forEach(o -> joins.add(o.toProto()));
            }
        });
        Collections.shuffle(joins); // those that do not fit are in another answer
        int size = 0;
        for (var join : joins) {
            size += join.getSerializedSize();
            if (size > MAX_JOINS) {
                break;
            }
            answer.addJoins(join);
        }
        if (vote != null) {
            answer.setVote(vote.certifiedBlock.getCertifications(0));
        }
        return answer.build();
    }

    /** The block is large, and is sent only to those that do not have it */
    static FoundingAnswer answerWith(HashedCertifiedBlock genesis, long checkpoint, FoundingQuery query) {
        var answer = FoundingAnswer.newBuilder().setCheckpoint(checkpoint);
        if (query.getGenesis().equals(genesis.hash.toDigeste())) {
            return answer.setGenesis(query.getGenesis()).build();
        }
        return answer.setAccepted(genesis.certifiedBlock).build();
    }

    /** Whether what a member has answered to a question asked then still tells how far it is */
    public static boolean isRecent(Parameters params, long askedAt) {
        return System.nanoTime() - askedAt < Math.max(MAX_AGE.toNanos(), 10 * params.gossipDuration().toNanos());
    }

    private boolean hasGenesis(FoundingAnswer answer) {
        return answer.hasAccepted() || answer.getGenesis().equals(accepted.hash.toDigeste());
    }

    public synchronized void start() {
        if (!running) {
            running = true;
            log.info("Founding: {} with: {} on: {}", id, founding.founders(), member);
            schedule(0);
        }
    }

    public synchronized void stop() {
        running = false;
    }

    /** How far this has got, for the log */
    @Override
    public synchronized String toString() {
        return "founding: %s joins: %s fixed: %s voted: %s certified by: %s accepted: %s".formatted(id, offers.keySet(),
                                                                                                    fixed().keySet(),
                                                                                                    vote == null ? null
                                                                                                                 : vote.hash,
                                                                                                    vote == null
                                                                                                    ? Set.of()
                                                                                                    : certified.getOrDefault(
                                                                                                    vote.hash, Map.of())
                                                                                                               .keySet(),
                                                                                                    accepted == null
                                                                                                    ? null
                                                                                                    : accepted.hash);
    }

    /** Take what a founder has answered. This member has kept all that it says because of it when this returns */
    void adopt(Digest from, FoundingAnswer answer, long askedAt) {
        synchronized (this) {
            if (!running || !founding.founders().contains(from)) {
                return;
            }
            if (answer.getJoinsCount() > founding.founders().size() * founding.founders().size()) {
                warnOnce(from, "passes on more joins than there can be");
                answer = answer.toBuilder().clearJoins().build();
            }
            if (answer.hasAccepted() && !isOfThis(answer.getAccepted())) {
                warnOnce(from, "offers a genesis that is not of this founding");
                answer = answer.toBuilder().clearAccepted().clearCheckpoint().build();
            }
            var last = answers.put(from, answer);
            asked.put(from, askedAt);
            silent.remove(from);
            if (accepted != null) {
                return; // the answers still tell how far the others are
            }
            var before = record();
            answer.getJoinsList().forEach(j -> {
                try {
                    take(j, from);
                } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
                    warnOnce(from, "passes on a malformed join");
                    log.debug("Malformed join from: {} on: {}", from, member, e);
                }
            });
            keepSince(before);
            try {
                certify();
            } catch (UnkeptException e) {
                throw e;
            } catch (RuntimeException e) {
                // the others may do without it, and then this member still takes the genesis
                if (told.add("certify")) {
                    log.error("Cannot make the genesis of founding: {} on: {}", id, member, e);
                }
            }
            if (answer.hasVote() && vote != null && !vouch(vote, answer.getVote(), from) && (last == null
            || !last.getVote().equals(answer.getVote())) && known(from) != null) {
                log.warn("Founder: {} certifies another genesis than: {}, or its signature is wrong: compare the genesis "
                         + "data and the build of each on: {}", from, vote.hash, member);
            }
            accept(null);
        }
    }

    /** Take a genesis that did not come from a founder, if a quorum has certified it */
    void heard(HashedCertifiedBlock block) {
        synchronized (this) {
            if (running && accepted == null && isOfThis(block.certifiedBlock)) {
                accept(block);
            }
        }
    }

    /** Each certification is verified and kept, so there are no more of each founder than are ever looked at */
    private boolean isOfThis(CertifiedBlock genesis) {
        var certifications = genesis.getCertificationsList();
        return certifications.size() <= founding.founders().size() * MAX_ATTEMPTS_PER_WITNESS
        && certifications.stream().allMatch(c -> c.getSerializedSize() <= MAX_CERTIFICATION)
        && Founding.isGenesisOf(id, genesis.getBlock(), algorithm);
    }

    /** The founders are asked over and over, and what is wrong with an answer is in the next one too */
    private void warnOnce(Digest founder, String what) {
        if (told.add(founder + what)) {
            log.warn("Founder: {} {}, founding: {} on: {}", founder, what, id, member);
        }
    }

    private boolean canSign() {
        if (!records.outlastThis() && !params.foundWithoutStore()) {
            log.error("Taking no part in founding: {} as the block store has no file. This member would not know after a "
                      + "restart what it has signed on: {}", id, member);
            return false;
        }
        var settings = params.settings();
        if (!settings.equals(founding.settings())) {
            log.error("Taking no part in founding: {} the settings and genesis data of this member are: {} and those of "
                      + "the founding: {} on: {}", id, settings, founding.settings(), member);
            return false;
        }
        return true;
    }

    private void restore() {
        records.founding(id).ifPresent(kept -> {
            kept.getJoinsList().forEach(j -> {
                var offer = new Offer(j.getJoin());
                j.getCountersignaturesList().forEach(c -> offer.countersigned.put(Digest.from(c.getId()), c));
                offersOf(offer.founder()).put(offer.digest, offer);
            });
            if (kept.hasVote()) {
                voted(kept.getVote());
            }
            log.info("Going on with: {} on: {}", this, member);
        });
    }

    private void round() {
        List<Digest> others;
        FoundingQuery query;
        synchronized (this) {
            if (!running) {
                return;
            }
            if (accepted == null) {
                signAgain();
                offer();
            }
            var ask = FoundingQuery.newBuilder()
                                   .setFounding(id.toDigeste())
                                   .addAllFixed(fixed().keySet().stream().map(Digest::toDigeste).toList());
            if (accepted != null) {
                ask.setGenesis(accepted.hash.toDigeste());
            }
            query = ask.build();
            others = founding.founders().stream().filter(f -> !f.equals(member)).toList();
        }
        found.run(); // it may have the genesis in another way
        others.forEach(f -> ask(f, query));
        schedule(params.gossipDuration().toNanos());
    }

    /** A founder that does not answer holds up nothing but the next question to it */
    private void ask(Digest founder, FoundingQuery query) {
        var to = params.context().getMember(founder);
        if (to == null) {
            unanswered(founder);
            return;
        }
        if (!asking.add(founder)) {
            return;
        }
        Thread.ofVirtual().start(() -> {
            try {
                var askedAt = System.nanoTime();
                var answer = answerOf(to, query);
                if (answer == null) {
                    unanswered(founder);
                } else {
                    adopt(founder, answer, askedAt);
                }
            } catch (UnkeptException e) {
                stop();
                failed.accept(e.getCause());
            } catch (Throwable t) {
                log.error("Cannot take the answer of founder: {} on: {}", founder, member, t);
            } finally {
                asking.remove(founder);
            }
        });
    }

    /** @return null if there is none */
    private FoundingAnswer answerOf(Member founder, FoundingQuery query) {
        try (var link = comm.connect(founder)) {
            return link == null ? null : link.found(query);
        } catch (Throwable t) {
            if (Status.fromThrowable(t).getCode() == Status.Code.RESOURCE_EXHAUSTED) {
                synchronized (this) {
                    warnOnce(founder.getId(), "is limiting its answers, or has one that is too large for the transport");
                }
            }
            log.debug("No answer from founder: {} on: {}", founder.getId(), member, t);
            return null;
        }
    }

    private synchronized void unanswered(Digest founder) {
        silent.add(founder);
    }

    private void schedule(long delay) {
        try {
            scheduler.schedule(() -> Thread.ofVirtual().start(Utils.wrapped(() -> {
                try {
                    round();
                } catch (UnkeptException e) {
                    stop();
                    failed.accept(e.getCause());
                } catch (RuntimeException e) {
                    log.error("Cannot go on with founding: {} trying again on: {}", id, member, e);
                    schedule(params.gossipDuration().toNanos());
                }
            }, log)), delay, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("Stopped on: {}", member);
        }
    }

    /**
     * Those that have not heard this member yet verify it with the keys it has now, and it may have replaced those that it
     * had. So it signs what it has said once more. It says nothing else, and its join stays as it is: another one would be
     * a second one.
     */
    private void signAgain() {
        if (!signs) {
            return;
        }
        var before = record();
        offers.values()
              .stream()
              .flatMap(joins -> joins.values().stream())
              .filter(o -> o.countersigned.containsKey(member))
              .toList()
              .forEach(this::countersign);
        if (vote != null) {
            voted(certifiedBy(vote.block));
        }
        keepSince(before);
    }

    /** This member's own join. It makes one, and only if it has none */
    private void offer() {
        if (!signs || offers.containsKey(member)) {
            return;
        }
        var before = record();
        var vm = ViewMember.newBuilder(key.get().signedBy(params.member())).setView(id.toDigeste()).build();
        var svm = SignedViewMember.newBuilder()
                                  .setVm(vm)
                                  .setSignature(params.member().sign(vm.toByteString()).toSig());
        var offer = new Offer(Join.newBuilder().setMember(svm).setKerl(params.kerl().get()).build());
        if (isTooLarge(offer.join)) {
            if (told.add("size")) {
                log.error("The key event log of this member is too long to found a group, its join has: {} bytes of: {} and: {} events of: {} on: {}",
                          offer.join.getSerializedSize(), maxJoin(), offer.join.getKerl().getEventsCount(), maxEvents(),
                          member);
            }
            return;
        }
        countersign(offer);
        offersOf(member).put(offer.digest, offer);
        keepSince(before);
        log.info("Offering join: {} for founding: {} on: {}", offer.digest, id, member);
    }

    /** @param sender the founder that has it */
    private void take(FoundingJoin from, Digest sender) {
        var join = from.getJoin();
        var offer = new Offer(join);
        var founder = offer.founder();
        if (!founding.founders().contains(founder) || !Digest.from(join.getMember().getVm().getView()).equals(id)
        || fixed().containsKey(founder)) {
            return;
        }
        if (from.getCountersignaturesCount() > founding.founders().size()
        || isTooLarge(join)) {
            warnOnce(founder, "has a join that is too large, or it was passed on with too many countersignatures");
            return;
        }
        var joins = offers.getOrDefault(founder, Map.of());
        offer = joins.getOrDefault(offer.digest, offer);
        if (isFixedBy(sender, from, offer.digest)) {
            offer.fixed = true;
            offersOf(founder).put(offer.digest, offer);
            log.info("Fixed join: {} of founder: {} by the word of others on: {}", offer.digest, founder, member);
            return;
        }
        // What the founder has countersigned is all of the join. Its signature of the member in it leaves out the events of
        // its key, so anyone could send it with others
        var held = offer.countersigned.get(founder);
        var signed = toSign(offer);
        var own = from.getCountersignaturesList()
                      .stream()
                      .filter(c -> c.getId().equals(founder.toDigeste()))
                      .filter(c -> c.equals(held) || verified(founder, c, signed))
                      .findFirst()
                      .orElse(held); // it may have signed with new keys since
        if (own == null) {
            log.debug("A join that founder: {} has not countersigned on: {}", founder, member);
            return;
        }
        var digest = offer.digest;
        var by = new TreeMap<>(offer.countersigned);
        for (var c : from.getCountersignaturesList()) {
            var signer = Digest.from(c.getId());
            if (!by.containsKey(signer) && verified(signer, c, signed)) {
                by.put(signer, c);
            }
        }
        // A quorum fixes the join. Short of that the first join that a founder has countersigned counts, so that there are
        // no more joins here than founders. One that countersigns two must not keep this member from the join that is fixed
        if (by.size() < founding.quorum()) {
            var others = joins.values().stream().filter(o -> !o.digest.equals(digest)).toList();
            by.keySet().removeIf(c -> others.stream().anyMatch(o -> o.countersigned.containsKey(c)));
        }
        if (!by.isEmpty()) {
            offer.countersigned.putAll(by);
            offer.countersigned.put(founder, own); // for those that this is passed on to
            offersOf(founder).put(offer.digest, offer);
            joins = offers.get(founder);
        }
        if (signs && !founder.equals(member) && joins.containsKey(offer.digest) && joins.values()
                                                                                        .stream()
                                                                                        .noneMatch(
                                                                                        o -> o.countersigned.containsKey(
                                                                                        member)) && isValid(offer,
                                                                                                            founder)) {
            countersign(offer);
            log.info("Countersigned join: {} of founder: {} on: {}", offer.digest, founder, member);
        }
        if (offer.countersigned.size() >= founding.quorum()) {
            log.info("Fixed join: {} of founder: {} on: {}", offer.digest, founder, member);
        }
    }

    /** A correct founder has only countersignatures that it has verified, so its word is good when it has a quorum of them */
    private boolean isFixedBy(Digest sender, FoundingJoin join, Digest digest) {
        var by = join.getCountersignaturesList()
                     .stream()
                     .map(c -> Digest.from(c.getId()))
                     .filter(founding.founders()::contains)
                     .distinct()
                     .count();
        if (by < founding.quorum()) {
            return false;
        }
        var said = reported.computeIfAbsent(Digest.from(join.getJoin().getMember().getVm().getId()), _ -> new HashMap<>());
        said.put(sender, digest);
        return said.values().stream().filter(digest::equals).count() > tolerance();
    }

    /**
     * Whether the founder has countersigned the join with the keys it has now, and its key can be used. That covers the
     * signatures in the join. They are not looked at, as the founder may have replaced its keys since it made them
     */
    private boolean isValid(Offer offer, Digest founder) {
        var vm = offer.join.getMember().getVm();
        if (!verified(founder, offer.countersigned.get(founder), toSign(offer))) {
            log.debug("Founder: {} has replaced the keys that it has countersigned its join with on: {}", founder, member);
            return false;
        }
        if (publicKey(vm.getConsensusKey()) == null || ValueKeys.of(vm) == null) {
            warnOnce(founder, "has a join without a key that can be used");
            return false;
        }
        return true;
    }

    private void countersign(Offer offer) {
        offer.countersigned.put(member, Certification.newBuilder()
                                                     .setId(member.toDigeste())
                                                     .setSignature(params.member().sign(toSign(offer)).toSig())
                                                     .build());
    }

    private ByteString toSign(Offer offer) {
        return Countersigned.newBuilder()
                            .setPurpose(PURPOSE)
                            .setFounding(id.toDigeste())
                            .setFounder(offer.founder().toDigeste())
                            .setJoin(offer.digest.toDigeste())
                            .build()
                            .toByteString();
    }

    /** Make the genesis and certify it, once the joins of all founders are fixed. This member never certifies another */
    private void certify() {
        if (!signs || vote != null) {
            return;
        }
        var joins = fixed();
        if (joins.size() < founding.founders().size()) {
            return;
        }
        var none = new NullBlock(algorithm);
        var block = CHOAM.genesis(id, joins, none, none, params, none, params.genesisData().apply(joins));
        var made = certifiedBy(block);
        keep(record().toBuilder().setVote(made).build());
        voted(made);
        log.info("Certifying genesis: {} transactions: {} founding: {} on: {}", vote.hash,
                 block.getGenesis().getInitializeCount(), id, member);
        answers.forEach((from, answer) -> vouch(vote, answer.getVote(), from));
    }

    /** The block with the certification of this member only */
    private CertifiedBlock certifiedBy(Block block) {
        return CertifiedBlock.newBuilder()
                             .setBlock(block)
                             .addCertifications(Certification.newBuilder()
                                                             .setId(member.toDigeste())
                                                             .setSignature(params.member()
                                                                                 .sign(block.getHeader().toByteString())
                                                                                 .toSig()))
                             .build();
    }

    private void voted(CertifiedBlock made) {
        vote = new HashedCertifiedBlock(algorithm, made);
        certified.computeIfAbsent(vote.hash, _ -> new TreeMap<>()).put(member, made.getCertifications(0));
    }

    /** @param heard a genesis that did not come from a founder, or null */
    private void accept(HashedCertifiedBlock heard) {
        var candidates = new HashMap<Digest, HashedCertifiedBlock>();
        var reports = new HashMap<Digest, List<CertifiedBlock>>();
        if (vote != null) {
            candidates.put(vote.hash, vote);
        }
        if (heard != null) {
            candidates.put(heard.hash, heard);
            vouch(heard);
        }
        answers.values().stream().filter(FoundingAnswer::hasAccepted).forEach(a -> {
            var block = new HashedCertifiedBlock(algorithm, a.getAccepted());
            candidates.putIfAbsent(block.hash, block);
            reports.computeIfAbsent(block.hash, _ -> new ArrayList<>()).add(a.getAccepted());
            vouch(block);
        });
        for (var candidate : candidates.values()) {
            var by = certified.getOrDefault(candidate.hash, Map.of());
            var reported = reports.getOrDefault(candidate.hash, List.of());
            if (by.size() >= founding.quorum() || reported.size() > tolerance()) {
                accept(candidate, by, reported);
                break;
            }
        }
        // a founder can report any number of blocks, one after the other
        certified.keySet().retainAll(candidates.keySet());
    }

    private void vouch(HashedCertifiedBlock block) {
        for (var c : block.certifiedBlock.getCertificationsList()) {
            try {
                vouch(block, c, Digest.from(c.getId()));
            } catch (RuntimeException | AssertionError e) { // a digest of the wrong size is an assertion
                log.debug("Malformed certification of: {} on: {}", block.hash, member, e);
            }
        }
    }

    private void accept(HashedCertifiedBlock genesis, Map<Digest, Certification> by, List<CertifiedBlock> reported) {
        var block = CertifiedBlock.newBuilder().setBlock(genesis.block);
        block.addAllCertifications(by.values());
        if (by.size() < founding.quorum()) {
            // By the word of those that accepted it, as this member does not know enough of the founders
            block.addAllCertifications(unverified(by.keySet(), reported));
        }
        accepted = new HashedCertifiedBlock(algorithm, block.build());
        log.info("Genesis: {} certified by: {} of founding: {} on: {}", accepted.hash, by.keySet(), id, member);
        if (vote != null && !vote.hash.equals(accepted.hash)) {
            log.error("The genesis: {} is not the one that this member has certified: {} on: {}", accepted.hash, vote.hash,
                      member);
        }
        Thread.ofVirtual().start(Utils.wrapped(found, log));
    }

    /**
     * The certifications of the other founders that the members report. One of these members can be faulty, so what each
     * says is kept, for those that can verify it, up to as many of each founder as they look at.
     */
    private List<Certification> unverified(Set<Digest> verified, List<CertifiedBlock> reported) {
        var others = founding.founders()
                             .stream()
                             .filter(f -> !verified.contains(f))
                             .map(Digest::toDigeste)
                             .collect(Collectors.toSet());
        var kept = new LinkedHashMap<Digeste, Set<Certification>>();
        for (var block : reported) {
            var seen = new HashSet<Digeste>();
            block.getCertificationsList()
                 .stream()
                 .filter(c -> others.contains(c.getId()) && seen.add(c.getId()))
                 .map(c -> Map.entry(kept.computeIfAbsent(c.getId(), _ -> new LinkedHashSet<>()), c))
                 .filter(e -> e.getKey().size() < MAX_ATTEMPTS_PER_WITNESS)
                 .forEach(e -> e.getKey().add(e.getValue()));
        }
        return kept.values().stream().flatMap(Set::stream).toList();
    }

    /** @return whether it is the certification of this founder for the block */
    private boolean vouch(HashedBlock block, Certification c, Digest founder) {
        var by = certified.computeIfAbsent(block.hash, _ -> new TreeMap<>());
        if (by.containsKey(founder)) {
            return true;
        }
        if (!c.getId().equals(founder.toDigeste()) || !verified(founder, c, block.block.getHeader().toByteString())) {
            return false;
        }
        by.put(founder, c);
        return true;
    }

    private boolean verified(Digest founder, Certification c, ByteString signed) {
        if (c.getSerializedSize() > MAX_CERTIFICATION) {
            return false;
        }
        if (founder.equals(member)) {
            // Its verifier also takes the keys that it has replaced, and whoever has one of them can write what this member has
            // not said. It would sign that again. What it has said itself with its present keys it can only have lost
            return c.getSignature().equals(params.member().sign(signed).toSig());
        }
        Verifier from = founding.founders().contains(founder) ? known(founder) : null;
        return from != null && from.verify(signature(c.getSignature()), signed);
    }

    /** A founder may have left again by the time that what it signed gets here */
    private Member known(Digest founder) {
        var now = params.context().getMember(founder);
        if (now != null) {
            known.putIfAbsent(founder, now);
        }
        return known.get(founder);
    }

    private Map<Digest, Join> fixed() {
        var fixed = new TreeMap<Digest, Join>();
        offers.forEach((founder, joins) -> joins.values()
                                                .stream()
                                                .filter(o -> o.fixed || o.countersigned.size() >= founding.quorum())
                                                .forEach(o -> fixed.put(founder, o.join)));
        return fixed;
    }

    private void keepSince(FoundingRecord before) {
        var now = record();
        if (!now.equals(before)) {
            keep(now);
        }
    }

    private void keep(FoundingRecord record) {
        try {
            records.keep(id, record);
        } catch (RuntimeException e) {
            unkept = true;
            throw new UnkeptException(e);
        }
    }

    private FoundingRecord record() {
        var record = FoundingRecord.newBuilder();
        offers.values().forEach(joins -> joins.values().forEach(o -> record.addJoins(o.toProto())));
        if (vote != null) {
            record.setVote(vote.certifiedBlock);
        }
        return record.build();
    }

    private Map<Digest, Offer> offersOf(Digest founder) {
        return offers.computeIfAbsent(founder, _ -> new TreeMap<>());
    }

    /** The genesis has the joins of all, and the events in them can be in its transactions again */
    private int maxJoin() {
        return MAX_JOINS / founding.founders().size() / 2;
    }

    private int maxEvents() {
        return MAX_EVENTS / founding.founders().size();
    }

    private boolean isTooLarge(Join join) {
        return join.getSerializedSize() > maxJoin() || join.getKerl().getEventsCount() > maxEvents();
    }

    private int tolerance() {
        return Committee.toleranceOf(founding.founders().size());
    }

    /** What a member that has the genesis can go on from */
    public enum Onset {
        /** too few founders have answered to tell */
        UNKNOWN,
        /** the genesis, as the founders have it and no checkpoint */
        GENESIS,
        /** a later checkpoint, as the group has made one */
        PAST
    }

    private class Offer {
        private final Map<Digest, Certification> countersigned = new TreeMap<>();
        private final Digest                     digest;
        private final Join                       join;
        private       boolean                    fixed; // by the word of others

        private Offer(Join join) {
            this.join = join;
            digest = algorithm.digest(join.toByteString());
        }

        private Digest founder() {
            return Digest.from(join.getMember().getVm().getId());
        }

        private FoundingJoin toProto() {
            return FoundingJoin.newBuilder().setJoin(join).addAllCountersignatures(countersigned.values()).build();
        }
    }

    /** What this member would say cannot be kept, so it says nothing any more */
    private static class UnkeptException extends RuntimeException {
        private UnkeptException(RuntimeException cause) {
            super(cause);
        }
    }
}
