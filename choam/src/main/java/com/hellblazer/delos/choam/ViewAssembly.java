/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.chiralbehaviors.tron.Fsm;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Sets;
import com.hellblazer.delos.choam.fsm.Reconfiguration;
import com.hellblazer.delos.choam.fsm.Reconfiguration.Reconfigure;
import com.hellblazer.delos.choam.fsm.Reconfiguration.Transitions;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.ethereal.Dag;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.PublicKey;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.hellblazer.delos.choam.ViewContext.print;
import static com.hellblazer.delos.cryptography.QualifiedBase64.publicKey;
import static com.hellblazer.delos.cryptography.QualifiedBase64.signature;

/**
 * View reconfiguration. Attempts to create a new view reconfiguration. The protocol comes to an agreement on the
 * underlying Context membership view diadem and thus the membership of the next assembly.  Members propose their
 * current views and reach 2/3 agreement on the diadem.  The next assembly members are contacted to retrieve their view
 * keys and signed commitments on such.  Protocol terminates after this next slate of members stabilizes or the last
 * epoch occurs.
 * <p>
 * Every member of the committee must come to the same slate, also one that has restarted and knows other members than the
 * rest do. So the choice of the view, and which joins are taken, depend only on what consensus has ordered. What a member
 * knows by itself decides only what it proposes and which joins it passes on.
 * <p>
 * Members of the chosen committee can be dead, and with fewer keys than a quorum there is no next view. So after some
 * epochs without enough of them the members propose and vote again, for a committee picked by another cut of the views
 * they know by then. An epoch ends only when a quorum has moved consensus on: the majority, and no clock, decides that a
 * member is too slow. Each wait is twice as long as the one before, and until there is another choice the committee
 * chosen last can still complete.
 * <p>
 * Members can also be gone from the group, which more members of the committee than can be faulty have to say, see
 * {@link GoneMembers}. No key is waited for from those. If one of the chosen committee is gone, that is given up while there
 * is time, and the members choose again: a committee with a dead member from its beginning tolerates a fault less.
 *
 * @author hal.hildebrand
 */
public class ViewAssembly {

    private final static Logger                        log           = LoggerFactory.getLogger(ViewAssembly.class);
    /* By diadem, and views of one diadem by content, so that no choice depends on the order of a hash table */
    private final static Comparator<View>              ORDER         = Comparator.<View, Digest>comparing(
    v -> Digest.from(v.getDiadem())).thenComparing(View::toByteString, ByteString.unsignedLexicographicalComparator());
    /* Epochs to wait for the keys of the first committee chosen, and the most to wait for those of a later one */
    static final         int                           FIRST_WAIT    = 8;
    static final         int                           LONGEST_WAIT  = 64;
    /*
     * Epochs to wait for the keys still lacking once there are enough, as a seat without a key is a fault less that the next
     * committee tolerates. A member outside of this one gets the block that tells of the choice by gossip, or after it was
     * cut off for a moment with others that it missed, and then sends its key: about 2 seconds. This committee goes on with
     * transactions meanwhile. If the member is gone, it is only that much later that the next one takes over
     */
    static final         int                           KEYS_WAIT     = 12;
    /* New attempts, without news of the membership, after which more of them in haste are of little use */
    static final         int                           LAST_IN_HASTE = 6;
    /* Choices given up in a view because a member is gone, as long as enough others are left */
    static final         int                           MOST_GIVEN_UP = 2;
    protected final      Transitions                   transitions;
    private final        Digest                        nextViewId;
    private final        Map<Digest, Views>            viewProposals = new ConcurrentHashMap<>();
    /* By member of this committee, the last views it has proposed in any attempt, also if they came after the vote */
    private final        Map<Digest, Views>            latest        = new HashMap<>();
    private final        Map<Digest, SignedViewMember> proposals     = new ConcurrentHashMap<>();
    private final        Consumer<Assemblies>          publisher;
    private final        Map<Digest, Join>             slate         = new HashMap<>();
    private final        ViewContext                   view;
    private final        Consumer<Vue>                 onConsensus;
    private final        AtomicInteger                 countdown     = new AtomicInteger();
    /* By member of the next committee, the joins that this member has verified */
    private final        Map<Digest, SignedJoin>       joins         = new ConcurrentHashMap<>();
    /* By member of this committee, the joins it has passed on, by the member that joins */
    private final        Map<Digest, Map<Digest, SignedViewMember>> relayed = new HashMap<>();
    /* The joins taken, also of members which only an earlier choice has seated */
    private final        Map<Digest, SignedViewMember> taken         = new HashMap<>();
    private volatile     Vue                           selected;
    private              boolean                       voted;
    private              boolean                       electing      = true; // the proposals of this attempt count
    private              int                           attempt;
    /* Where the rings are cut to pick the committee: another place in each attempt. Null until that has been drawn */
    private volatile     Digest                        cut;
    private              int                           unchosen; // epochs in which there was no committee to choose
    /* New attempts since this member last knew of another view, and the newest it knew then. For its pace only */
    private volatile     int                           vain;
    private volatile     Digest                        newest;
    private              int                           wait          = FIRST_WAIT; // epochs until the next attempt
    private              long                          number; // of the last proposal of this member
    private final        GoneMembers                   members;
    private              int                           timesGivenUp;
    private volatile     boolean                       givenUp; // the committee chosen last, so it cannot complete

    /**
     * @param cut         where the rings are cut to pick the committee, in the first attempt
     * @param onConsensus told of the committee chosen, and of each that takes its place because too few of it have joined
     */
    public ViewAssembly(Digest nextViewId, Digest cut, ViewContext vc, Consumer<Assemblies> publisher,
                        Consumer<Vue> onConsensus) {
        view = vc;
        this.nextViewId = nextViewId;
        this.cut = Objects.requireNonNull(cut);
        this.publisher = publisher;
        this.onConsensus = onConsensus;
        members = new GoneMembers((vc.roster().size() - 1) / 3);

        final Fsm<Reconfiguration, Transitions> fsm = Fsm.construct(new Recon(), Transitions.class,
                                                                    Reconfigure.AWAIT_ASSEMBLY, true);
        this.transitions = fsm.getTransitions();
        fsm.setName("View Assembly%s on: %s".formatted(nextViewId, params().member().getId()));
        log.debug("View reconfiguration from: {} to: {} on: {}", view.context().getId(), nextViewId,
                  params().member().getId());
    }

    public Map<Digest, Join> getSlate() {
        return slate;
    }

    /**
     * Pass on the join of a member of the next committee, if this member can verify it.
     *
     * @return false if it cannot, which may change: this member may not know the other yet
     */
    public boolean joined(SignedViewMember viewMember) {
        final var mid = Digest.from(viewMember.getVm().getId());
        final var held = joins.get(mid);
        if (held != null && held.getJoin().equals(viewMember)) {
            return true;
        }
        if (!verify(mid, viewMember)) {
            return false;
        }
        var join = SignedJoin.newBuilder()
                             .setMember(params().member().getId().toDigeste())
                             .setJoin(viewMember)
                             .setSignature(view.sign(viewMember).toSig())
                             .build();
        joins.put(mid, join);
        if (selected != null) {
            publisher.accept(Assemblies.newBuilder().addJoins(join).build());
        }
        return true;
    }

    public void start() {
        transitions.fsm().enterStartState();
    }

    void assemble(List<Assemblies> asses) {
        if (asses.isEmpty()) {
            return;
        }
        var viewz = asses.stream().flatMap(a -> a.getViewsList().stream()).toList();
        var joinz = asses.stream().flatMap(a -> a.getJoinsList().stream()).toList();
        log.debug("Assemblies: {} joins: {} views: {} on: {}", asses.size(), joinz.size(), viewz.size(),
                  params().member().getId());

        joinz.stream().filter(SignedJoin::hasJoin).forEach(join -> view.wellFormed("join", () -> {
            relayed(join);
            return join;
        }));
        asses.stream()
             .flatMap(a -> a.getGoneList().stream())
             .filter(SignedGone::hasGone)
             .forEach(gone -> view.wellFormed("list of members gone", () -> {
                 said(gone);
                 return gone;
             }));
        if (selected != null && !joinz.isEmpty()) {
            transitions.checkAssembly();
        }

        var views = viewz.stream().filter(SignedViews::hasViews).toList();
        if (views.isEmpty()) {
            return;
        }
        log.debug("Assembling views: {} on: {}", views.size(), params().member().getId());

        views.forEach(svs -> view.wellFormed("views", () -> {
            proposed(svs);
            return svs;
        }));
        if (!isElecting()) {
            log.trace("Already voted, views are for the next vote: {} on: {}", views.size(), params().member().getId());
            return;
        }
        if (viewProposals.size() >= majority()) {
            if (selected == null) {
                transitions.proposed();
            } // else the vote is at the end of the epoch
        } else {
            log.trace("Incomplete view proposals: {} is less than majority: {} views: {} on: {}", viewProposals.size(),
                      majority(), viewProposals.keySet().stream().sorted().toList(),
                      params().member().getId());
        }
    }

    private void proposed(SignedViews svs) {
        var views = svs.getViews();
        var from = Digest.from(views.getMember());
        // no correct member proposes more than it keeps
        if (views.getViewsCount() > ImmutablePendingViews.MAX_VIEWS || !view.validate(svs)) {
            log.warn("Invalid views: {} from: {} on: {}",
                     views.getViewsList().stream().map(v -> Digest.from(v.getDiadem())).toList(), from,
                     params().member().getId());
            return;
        }
        // read here, where a malformed one does no harm, and not first when the vote is counted
        views.getViewsList().forEach(v -> v.getCommitteeList().forEach(Digest::from));
        latest.merge(from, views, (held, v) -> v.getNumber() > held.getNumber() ? v : held);
        if (!isElecting() || views.getAttempt() != attempt) {
            log.trace("Views of: {} for attempt: {} in: {} on: {}", from, views.getAttempt(), attempt,
                      params().member().getId());
            return;
        }
        log.debug("Adding views: {} from: {} on: {}",
                  views.getViewsList().stream().map(v -> Digest.from(v.getDiadem())).toList(), from,
                  params().member().getId());
        viewProposals.merge(from, views, (held, v) -> v.getNumber() > held.getNumber() ? v : held);
    }

    private void said(SignedGone signed) {
        var gone = signed.getGone();
        var by = Digest.from(gone.getMember());
        if (!nextViewId.equals(Digest.from(gone.getVid())) || !view.validate(signed)) {
            log.warn("Invalid list of members gone, from: {} on: {}", by, params().member().getId());
            return;
        }
        members.said(by, gone);
    }

    /** Whether members of this committee are gone, so that it is to end as soon as there is another */
    boolean hasLostSeats() {
        return members.gone().stream().anyMatch(view.roster()::containsKey);
    }

    /** Whether more members will count as gone with the next epoch */
    boolean hasNews() {
        return members.hasNews();
    }

    /** The committee chosen last will not take over, though it may have been settled */
    protected void givenUp() {
    }

    boolean complete() {
        if (selected == null) {
            log.error("Cannot complete view assembly: {} as selected is null on: {}", nextViewId,
                      params().member().getId());
            transitions.failed();
            return false;
        }
        if (proposals.size() < required()) {
            log.error("Cannot complete view assembly: {} proposed: {} required: {} on: {}", nextViewId,
                      proposals.keySet().stream().sorted().toList(), required(), params().member().getId());
            transitions.failed();
            return false;
        }
        proposals.forEach((d, svm) -> slate.put(d, Join.newBuilder().setMember(svm).build()));

        // Fill out the proposals with the unreachable members of the next assembly
        var missing = Sets.difference(selected.assembly, proposals.keySet());
        if (!missing.isEmpty()) {
            log.info("Missing proposals: {} on: {}", missing.stream().sorted().toList(), params().member().getId());
            missing.forEach(m -> slate.put(m, Join.newBuilder()
                                                  .setMember(SignedViewMember.newBuilder()
                                                                             .setVm(ViewMember.newBuilder()
                                                                                              .setId(m.toDigeste())
                                                                                              .setView(
                                                                                              nextViewId.toDigeste())))
                                                  .build()));
        }
        assert slate.size() == selected.assembly.size() : "Invalid slate: " + slate.size() + " expected: "
        + selected.assembly.size();
        log.debug("View Assembly: {} completed assembly: {} on: {}", nextViewId,
                  slate.keySet().stream().sorted().toList(), params().member().getId());
        transitions.complete();
        return true;
    }

    /**
     * The keys the assembly waits for: at least the majority of the view, and at least the quorum of the seats, which is
     * the larger when the view has more rings than three faults in four need (see {@link Committee#quorumOf(int)})
     */
    private int required() {
        return Math.max(selected.majority, Committee.quorumOf(selected.assembly.size()));
    }

    /**
     * Take the join of a member of the next committee once more members of this one than can be faulty have passed on the
     * same. One of them is correct, and has verified it. Joins ordered before the view is chosen are not from correct
     * members, which wait for that, see {@link #joined(SignedViewMember)}.
     */
    private void relayed(SignedJoin join) {
        var svm = join.getJoin();
        final var mid = Digest.from(svm.getVm().getId());
        if (selected == null || !selected.assembly.contains(mid) || proposals.containsKey(mid)
        || !nextViewId.equals(Digest.from(svm.getVm().getView())) || !view.validate(join)) {
            return;
        }
        relayed.computeIfAbsent(Digest.from(join.getMember()), _ -> new HashMap<>()).put(mid, svm);
        var by = relayed.values().stream().filter(from -> svm.equals(from.get(mid))).count();
        if (by > (view.roster().size() - 1) / 3) {
            log.debug("Join of: {} on: {}", print(svm, params().digestAlgorithm()), params().member().getId());
            taken.put(mid, svm);
            proposals.put(mid, svm);
        }
    }

    /**
     * An epoch begins. While no view has been chosen the members propose again, as the views they know of change, and
     * vote again over what has been ordered by now. Likewise once the members of the chosen view have had their time to
     * join, and too few have.
     */
    void newEpoch() {
        newEpoch(true);
    }

    /** @param canChoose whether there is time to choose the next committee again, also if it was settled */
    void newEpoch(boolean canChoose) {
        members.newEpoch();
        if (canChoose && isToBeGivenUp()) {
            giveUp();
        } else if (countdown.get() > 1 && isNobodyToWaitFor()) {
            countdown.set(1);
        }
        var again = voted;
        var current = countdown.decrementAndGet();
        if (current == 0) {
            transitions.countdownCompleted();
        }
        if (selected == null) {
            if (again) {
                vote();
            }
            if (selected == null && ++unchosen % LONGEST_WAIT == 0) {
                countInVain(); // as good as an attempt
            }
        } else if (isElecting()) {
            if (viewProposals.size() >= majority()) {
                vote();
            }
        } else if (lacksKeys() && --wait <= 0) {
            chooseAgain();
            log.info("Too few keys: {} required: {} for: {} choosing again, attempt: {} on: {}",
                     proposals.keySet().stream().sorted().toList(), required(), nextViewId, attempt,
                     params().member().getId());
        }
        offerAgain();
    }

    /**
     * Whether nothing is left but to wait for members to come: the committees of several attempts had too few, or no view
     * known for as long has enough members for a committee. Epochs that
     * follow each other fast bring none, and all are kept until the next view is entered. The joins of members that come
     * are something to say, so they are not held up by a rest, and with enough of them there is none. Once this member
     * knows of another view there are as many attempts in haste again: those who came may be in none of the committees
     * chosen so far, nor in the next.
     */
    boolean isWaitingLong() {
        return vain > LAST_IN_HASTE && (selected == null || lacksKeys()) && Objects.equals(newest, newest());
    }

    /** Whether members of the committee chosen last are gone. Not if the members vote on another already */
    private boolean isToBeGivenUp() {
        if (selected == null || isElecting()) {
            return false;
        }
        var gone = Sets.intersection(selected.assembly, members.gone()).size();
        return gone > 0 && (timesGivenUp < MOST_GIVEN_UP || selected.assembly.size() - gone < required());
    }

    private void giveUp() {
        log.info("Members gone: {} of the next committee: {} for: {} choosing again, attempt: {} on: {}",
                 Sets.intersection(selected.assembly, members.gone()), selected, nextViewId, attempt + 1,
                 params().member().getId());
        timesGivenUp++;
        givenUp = true;
        slate.clear();
        givenUp();
        countdown.set(-1);
        chooseAgain();
        transitions.givenUp();
    }

    private void chooseAgain() {
        attempt++;
        cut = null;
        countInVain();
        electing = true;
        viewProposals.clear();
    }

    /** Whether there are enough keys, and those still lacking are of members that are gone */
    private boolean isNobodyToWaitFor() {
        return selected != null && !lacksKeys() && selected.assembly.stream()
                                                                    .filter(id -> !proposals.containsKey(id))
                                                                    .allMatch(members.gone()::contains);
    }

    private void countInVain() {
        var now = newest();
        vain = Objects.equals(newest, now) ? vain + 1 : 1;
        newest = now;
    }

    private Digest newest() {
        var last = view.pendingViews().last();
        return last == null ? null : last.diadem();
    }

    /** Whether the committee chosen last has too few keys to complete */
    private boolean lacksKeys() {
        return selected != null && (givenUp || proposals.size() < required());
    }

    /** Whether the proposals of views count. Not if the committee chosen has got its keys while there was another vote */
    private boolean isElecting() {
        return electing && (selected == null || lacksKeys());
    }

    /**
     * What the members have drawn in the epoch that is over. An attempt takes the first draw after it began, so nobody knows
     * the committee it is about before the ones before it have failed.
     *
     * @param draw gives the draw, null if there is none, and the attempt then waits for that of the next epoch
     */
    void drawn(Supplier<Digest> draw) {
        if (cut != null) {
            return;
        }
        var of = draw.get();
        if (of == null) {
            log.warn("Nothing drawn for attempt: {} of: {} on: {}", attempt, nextViewId, params().member().getId());
            return;
        }
        cut = CommitteeDraw.cut(of, params().digestAlgorithm());
        offerAgain();
    }

    /** Offer what this member has to say and has not been ordered. It may have been lost at the end of an epoch */
    void offerAgain() {
        var mid = params().member().getId();
        tellOfGone();
        if (isElecting() && cut != null) {
            var views = views();
            var ordered = viewProposals.get(mid);
            if (ordered == null || !views.equals(ordered.toBuilder().clearNumber().build())) {
                propose(views);
            }
        }
        if (selected == null) {
            return;
        }
        var ordered = relayed.getOrDefault(mid, Map.of());
        var again = Assemblies.newBuilder();
        joins.forEach((id, join) -> {
            if (selected.assembly.contains(id) && !proposals.containsKey(id)
            && !join.getJoin().equals(ordered.get(id))) {
                again.addJoins(join);
            }
        });
        if (again.getJoinsCount() > 0) {
            publisher.accept(again.build());
        }
    }

    /**
     * Tell the others which members of this committee and of the next are not in the newest view of the group that this
     * member knows, if that is not what it said last. Nothing is gained by it if there are too few for another committee.
     * <p>
     * This member may be behind, so that some of them are not in its view yet. They are gone only if it has known them.
     */
    void tellOfGone() {
        var newest = view.pendingViews().last();
        if (newest == null) {
            return;
        }
        var last = members.lastOf(params().member().getId());
        var before = last == null ? Set.<Digest>of() : last.gone();
        var chosen = selected;
        var gone = Stream.concat(view.roster().keySet().stream(),
                                 chosen == null ? Stream.<Digest>of() : chosen.assembly.stream())
                         .filter(id -> !newest.context().isMember(id))
                         .filter(id -> before.contains(id) || view.hasKnown(id))
                         .collect(Collectors.toCollection(TreeSet::new));
        if (gone.equals(before) || !isCommittee(newest.getView(nextViewId))) {
            return;
        }
        var list = Gone.newBuilder()
                       .setMember(params().member().getId().toDigeste())
                       .setVid(nextViewId.toDigeste())
                       .setNumber(last == null ? 1 : last.number() + 1)
                       .addAllGone(gone.stream().map(Digest::toDigeste).toList())
                       .build();
        log.info("Not in the group any more: {} on: {}", gone, params().member().getId());
        publisher.accept(Assemblies.newBuilder()
                                   .addGone(SignedGone.newBuilder().setGone(list).setSignature(view.sign(list).toSig()))
                                   .build());
    }

    /**
     * Seat the committee of the chosen view as the proposals have it. More members than can be faulty have proposed the
     * very same view in this attempt, so a correct member has found this committee and majority. This member may not know
     * that view, nor all of its members.
     */
    private void select(View winner) {
        var chosen = new Vue(Digest.from(winner.getDiadem()),
                             winner.getCommitteeList().stream().map(Digest::from).collect(Collectors.toUnmodifiableSet()),
                             winner.getMajority());
        var previous = selected;
        var again = givenUp;
        givenUp = false;
        electing = false;
        wait = Math.min(LONGEST_WAIT, FIRST_WAIT << Math.min(attempt - timesGivenUp, 16));
        if (previous != null && previous.assembly.equals(chosen.assembly)) {
            log.debug("Selected the same: {} attempt: {} on: {}", chosen, attempt, params().member().getId());
            if (again) {
                transitions.checkAssembly();
            }
            return;
        }
        proposals.clear();
        taken.forEach((id, join) -> {
            if (chosen.assembly.contains(id)) {
                proposals.put(id, join);
            }
        });
        selected = chosen;
        log.debug("Selected: {} attempt: {} on: {}", chosen, attempt, params().member().getId());
        onConsensus.accept(chosen);
        if (previous == null) {
            vain = 0; // these have not been waited for yet
            transitions.viewAcquired();
        } else {
            transitions.checkAssembly();
        }
        offerAgain();
    }

    private boolean checkAssembly() {
        if (selected == null || givenUp) {
            return false;
        }
        if (proposals.size() == selected.assembly.size() || isNobodyToWaitFor()) {
            transitions.certified();
            return true;
        }
        return false;
    }

    private Parameters params() {
        return view.params();
    }

    private void propose(Views vs, List<View> majorities, Multiset<View> consensus) {
        var lastIndex = -1;
        View last = null;
        for (var v : majorities) {
            // The view as the member listed it: another of the same diadem is another view
            var i = vs.getViewsList().indexOf(v);
            if (i > lastIndex) {
                last = v;
                lastIndex = i;
            }
        }
        if (last != null) {
            consensus.add(last);
        }
    }

    /** The views the next committee can be chosen from, as this member knows them. Not all have enough members for one */
    private Views views() {
        var known = view.pendingViews().getViews(cut);
        var fit = known.getViewsList().stream().filter(ViewAssembly::isCommittee).toList();
        return known.clearViews()
                    .addAllViews(fit)
                    .setMember(params().member().getId().toDigeste())
                    .setVid(nextViewId.toDigeste())
                    .setAttempt(attempt)
                    .build();
    }

    /** Whether consensus can run in the committee of the view */
    private static boolean isCommittee(View view) {
        return Dag.validate((int) view.getCommitteeList().stream().distinct().count());
    }

    /** Those of this committee. The membership that a member knows can be another, and the choice must not depend on it */
    private int majority() {
        return Committee.quorumOf(view.roster().size());
    }

    private void propose(Views known) {
        var ordered = viewProposals.get(params().member().getId());
        number = Math.max(number, ordered == null ? 0 : ordered.getNumber()) + 1;
        var views = known.toBuilder().setNumber(number).build();
        log.debug("Proposing for: {} views: {} on: {}", nextViewId,
                  views.getViewsList().stream().map(v -> Digest.from(v.getDiadem())).toList(),
                  params().member().getId());
        publisher.accept(Assemblies.newBuilder()
                                   .addViews(
                                   SignedViews.newBuilder().setViews(views).setSignature(view.sign(views).toSig()))
                                   .build());
    }

    /** Whether this member knows the one that joins, by any view it has, and the join is signed by that */
    private boolean verify(Digest mid, SignedViewMember svm) {
        var seats = selected;
        if (!nextViewId.equals(Digest.from(svm.getVm().getView())) || seats != null && !seats.assembly.contains(mid)) {
            log.trace("Not of the next committee: {} on: {}", mid, params().member().getId());
            return false;
        }
        PubKey encoded = svm.getVm().getConsensusKey();
        PublicKey consensusKey = publicKey(encoded);
        var verified = consensusKey != null && Stream.concat(Stream.of(params().context()),
                                                             view.pendingViews().contexts())
                                                     .map(context -> context.getMember(mid))
                                                     .filter(Objects::nonNull)
                                                     .anyMatch(m -> m.verify(JohnHancock.from(svm.getSignature()),
                                                                             svm.getVm().toByteString()) && m.verify(
                                                     signature(svm.getVm().getSignature()), encoded.toByteString()))
        && ValueKeys.of(svm.getVm()) != null;
        log.trace("Join of: {} verified: {} on: {}", mid, verified, params().member().getId());
        return verified;
    }

    /**
     * The choice of a split vote, one where no view is the latest of a majority: of the views which are the latest of
     * some member, the one which is the latest of the most members, and of those the one with the lowest diadem.
     * <p>
     * Every correct node computes the same choice. Views and epochs reach the assembly in the order consensus gives
     * them, so correct nodes vote over the same proposals, and the choice depends only on what those hold: the counts,
     * and the order of diadems, never the order in which the proposals are read.
     * <p>
     * The view chosen is the latest of fewer than a majority. A majority still knows it, and more members than can be
     * faulty propose it, since only such views are counted here. What the split leaves open is which of those views is the
     * newest.
     */
    private View mostProposed(Multiset<View> latest) {
        return latest.entrySet()
                     .stream()
                     .min(Comparator.<Multiset.Entry<View>>comparingInt(e -> e.getCount())
                                    .reversed()
                                    .thenComparing(Multiset.Entry::getElement, ORDER))
                     .map(Multiset.Entry::getElement)
                     .orElseThrow();
    }

    private void vote() {
        voted = true;
        Multiset<View> candidates = HashMultiset.create();
        // However often a member lists a view, it is one vote for it
        viewProposals.values()
                     .forEach(v -> candidates.addAll(
                     v.getViewsList().stream().filter(ViewAssembly::isCommittee).collect(Collectors.toSet())));
        var majority = majority();
        // A member whose proposal was late for this vote may have shown before that it knows a view. The committee, which
        // is another in each attempt, is then as more members propose it now than can be faulty
        Multiset<Digest> knows = HashMultiset.create();
        latest.values()
              .forEach(v -> knows.addAll(
              v.getViewsList().stream().map(w -> Digest.from(w.getDiadem())).collect(Collectors.toSet())));
        var faulty = (view.roster().size() - 1) / 3;
        var majorities = candidates.entrySet()
                                   .stream()
                                   .filter(e -> e.getCount() >= majority || e.getCount() > faulty && knows.count(
                                   Digest.from(e.getElement().getDiadem())) >= majority)
                                   .map(Multiset.Entry::getElement)
                                   .sorted(ORDER)
                                   .toList();
        if (majorities.isEmpty()) {
            log.info("No majority views: {} on: {}", candidates.entrySet()
                                                               .stream()
                                                               .map(e -> "%s:%s".formatted(e.getCount(), Digest.from(
                                                               e.getElement().getDiadem())))
                                                               .toList(), params().member().getId());
            return;
        }
        if (log.isTraceEnabled()) {
            log.trace("Majority views: {} on: {}", majorities.stream().map(v -> Digest.from(v.getDiadem())).toList(),
                      params().member().getId());
        }
        Multiset<View> consensus = HashMultiset.create();
        viewProposals.values().forEach(vs -> propose(vs, majorities, consensus));
        var ratification = consensus.entrySet()
                                    .stream()
                                    .filter(e -> e.getCount() >= majority)
                                    .map(Multiset.Entry::getElement)
                                    .sorted(ORDER)
                                    .toList();
        if (consensus.isEmpty()) {
            log.debug("No consensus views on: {}", params().member().getId());
            return;
        } else if (log.isTraceEnabled()) {
            log.debug("Consensus views: {} on: {}", ratification.stream().map(v -> Digest.from(v.getDiadem())).toList(),
                      params().member().getId());
        }
        var winner = ratification.isEmpty() ? mostProposed(consensus) : ratification.getFirst();
        select(winner);
    }

    public record Vue(Digest diadem, Set<Digest> assembly, int majority) {
        @Override
        public String toString() {
            return "View{" + "diadem=" + diadem + ", assembly=" + assembly.stream().sorted().toList() + '}';
        }
    }

    private class Recon implements Reconfiguration {
        @Override
        public void certify() {
            countdown.set(-1);
            if (proposals.size() == selected.assembly.size() || isNobodyToWaitFor()) {
                log.info("Certifying: {} majority: {} of: {} slate: {}  on: {}", nextViewId, selected.majority,
                         nextViewId, proposals.keySet().stream().sorted().toList(), params().member().getId());
                transitions.certified();
            } else {
                countdown.set(4);
                log.debug("Not certifying: {} majority: {} slate: {} of: {} on: {}", nextViewId, selected.majority,
                          proposals.keySet().stream().sorted().toList(), nextViewId, params().member().getId());
            }
        }

        public void checkAssembly() {
            if (ViewAssembly.this.checkAssembly()) {
                return;
            }
            if (selected != null && !lacksKeys()) {
                transitions.chill();
            } else {
                log.trace("Check assembly: {} on: {}", proposals.size(), params().member().getId());
            }
        }

        public void checkViews() {
            countdown.set(-1);
            vote();
        }

        @Override
        public void chill() {
            countdown.set(-1);
            if (!ViewAssembly.this.checkAssembly()) {
                countdown.set(KEYS_WAIT);
            }
        }

        @Override
        public void complete() {
            countdown.set(-1);
            ViewAssembly.this.complete();
        }

        @Override
        public void convened() {
            if (viewProposals.size() == view.roster().size()) {
                transitions.proposed();
            } else {
                countdown.set(2);
            }
        }

        @Override
        public void failed() {
            countdown.set(-1);
            view.onFailure();
            log.debug("Failed view assembly for: {} on: {}", nextViewId, params().member().getId());
        }

        @Override
        public void finish() {
            countdown.set(-1);
        }

        @Override
        public void publishViews() {
            propose(views());
        }
    }
}
