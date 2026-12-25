/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.common.collect.Collections2;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.cryptography.proto.Digeste;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer.SignerImpl;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.cryptography.Verifier.DefaultVerifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.KeyPair;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * The next committee when some of its members provide no consensus key. Four seats, so three keys are the least which
 * tolerate one faulty member.
 *
 * @author hal.hildebrand
 */
public class ViewAssemblyQuorumTest {
    private final Digest                      diadem     = DigestAlgorithm.DEFAULT.getOrigin().prefix("view");
    private final Digest                      nextViewId = DigestAlgorithm.DEFAULT.getOrigin().prefix("next view");
    private final Map<SigningMember, KeyPair> keys       = new LinkedHashMap<>();
    private       long                        proposals; // that each member has made
    private final AtomicBoolean               completed  = new AtomicBoolean();
    private final List<Assemblies>            offered    = new ArrayList<>(); // to consensus, by this member
    private       List<SigningMember>         members;
    private       Context<Member>             context;
    private       Parameters                  params;

    @BeforeEach
    public void before() throws Exception {
        seats(4, new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, membersOf(4), 3));
    }

    private ArrayList<Member> membersOf(int count) throws NoSuchAlgorithmException {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, count)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        keys.clear();
        members.forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        return new ArrayList<>(members);
    }

    private void seats(int count, StaticContext<Member> of) {
        assertEquals(count, of.getRingCount(), "a committee seats every member");
        context = of;
        params = Parameters.newBuilder()
                           .build(RuntimeParameters.newBuilder()
                                                   .setContext(context)
                                                   .setMember(members.getFirst())
                                                   .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
    }

    @Test
    public void waitsForAQuorumOfKeys() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));

        deliverKey(assembly, members.get(0));
        deliverKey(assembly, members.get(1));
        epochs(assembly, 40);
        assertFalse(completed.get(), "two keys of four seats tolerate no fault");

        deliverKey(assembly, members.get(2)); // the key arrives
        epochs(assembly, 40);
        assertTrue(completed.get(), "three keys of four seats tolerate one fault");

        var reconfigure = reconfigure(assembly);
        assertEquals(4, reconfigure.getJoinsCount(), "the committee keeps its size");
        var validators = Committee.validatorsOf(reconfigure, context, members.getFirst().getId(),
                                                LoggerFactory.getLogger(ViewAssemblyQuorumTest.class));
        assertEquals(3, validators.size());
        assertFalse(validators.containsKey(members.get(3)), "no key, no vote");
    }

    @Test
    public void seatsAMemberWhichHasLeftTheLatestView() {
        var later = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                              new ArrayList<Member>(members.subList(0, 3)), 3);
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context)
                                                           .add(diadem.prefix("later"), later));

        members.forEach(m -> deliverKey(assembly, m));
        epochs(assembly, 40);
        assertTrue(completed.get());

        var reconfigure = reconfigure(assembly);
        assertEquals(4, reconfigure.getJoinsCount(), "the selected committee keeps its size");
        assertEquals(4, Committee.validatorsOf(reconfigure, context, members.getFirst().getId(),
                                               LoggerFactory.getLogger(ViewAssemblyQuorumTest.class)).size(),
                     "the join of a member of the selected view verifies, though the latest view does not have it");
    }

    /**
     * With 7 rings and a bias of 2 the majority is 4 and the quorum of 7 seats is 5: keys from a majority are not enough
     */
    @Test
    public void waitsForAQuorumOfKeysWhenTheMajorityIsLess() throws Exception {
        seats(7, new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), membersOf(7), (short) 7, 2,
                                           Context.DEFAULT_EPSILON, 0.3, 7));
        assertEquals(4, context.majority());
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));

        members.subList(0, 4).forEach(m -> deliverKey(assembly, m));
        epochs(assembly, 40);
        assertFalse(completed.get(), "four keys of seven seats are fewer than a committee is formed with");

        deliverKey(assembly, members.get(4));
        epochs(assembly, 40);
        assertTrue(completed.get());
        assertEquals(5, Committee.validatorsOf(reconfigure(assembly), context, members.getFirst().getId(),
                                               LoggerFactory.getLogger(ViewAssemblyQuorumTest.class)).size());
    }

    /** A member which holds another view under the diadem than the majority proposed still comes to their committee */
    @Test
    public void seatsTheViewThatWasProposedAndNotTheOneItHolds() {
        var proposed = view(diadem);
        var fewer = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                              new ArrayList<Member>(members.subList(0, 3)), 3);
        var held = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, fewer));
        var selected = new CompletableFuture<ViewAssembly.Vue>();

        assembly(() -> held, selected, everyMemberProposes(List.of(proposed)));

        assertEquals(proposed.getMajority(), selected.join().majority());
        assertEquals(proposed.getCommitteeList().stream().map(Digest::from).collect(Collectors.toSet()),
                     selected.join().assembly());
    }

    /** What one member passes on may not verify. Another has to have passed on the same */
    @Test
    public void takesAJoinOnceMoreHavePassedItOnThanCanBeFaulty() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        var join = joinOf(members.get(3));

        relay(assembly, join, members.get(0));
        relay(assembly, join, members.get(0));
        members.subList(0, 3).forEach(m -> deliverKey(assembly, m));
        epochs(assembly, 40);
        assertTrue(completed.get());

        assertFalse(assembly.getSlate().get(members.get(3).getId()).getMember().getVm().hasConsensusKey(),
                    "taken from one member");
    }

    /** Consensus cannot run in three seats. A member alone with such a view proposes none, and none is chosen */
    @Test
    public void choosesNoViewThatIsTooSmallForACommittee() {
        var three = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                              new ArrayList<Member>(members.subList(0, 3)), 3);
        var pending = new AtomicReference<>(new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, three)));
        var selected = new CompletableFuture<ViewAssembly.Vue>();
        var small = pending.get().last().getView(nextViewId);
        assertEquals(3, small.getCommitteeCount());

        var assembly = assembly(pending::get, selected, everyMemberProposes(List.of(small)));
        epochs(assembly, 10);

        assertFalse(selected.isDone());
        assertTrue(offered.stream().flatMap(a -> a.getViewsList().stream()).allMatch(
        v -> v.getViews().getViewsCount() == 0), "proposed it");

        pending.set(new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, three).add(diadem.prefix("four"), context)));
        epochs(assembly, 1);
        var proposal = offered.getLast().getViews(0).getViews();
        assertEquals(List.of(view(diadem.prefix("four"))), proposal.getViewsList(), "the member has come back");

        propose(assembly, everyMemberProposes(proposal.getViewsList()));
        epochs(assembly, 1);
        assertEquals(diadem.prefix("four"), selected.join().diadem());
    }

    /** Members which start again at different times know different views at first. They vote until they agree */
    @Test
    public void votesAgainWhenNoViewHasAMajority() {
        var one = List.of(view(diadem));
        var other = List.of(view(diadem.prefix("other")));
        var held = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context));
        var selected = new CompletableFuture<ViewAssembly.Vue>();

        var assembly = assembly(() -> held, selected, List.of(one, one, other, other));
        epochs(assembly, 5);
        assertFalse(selected.isDone(), "two against two");

        propose(assembly, everyMemberProposes(other));
        assertFalse(selected.isDone(), "every member votes at the same point, when an epoch begins");
        epochs(assembly, 1);
        assertEquals(diadem.prefix("other"), selected.join().diadem());
    }

    /** Any member can put the proposal another has signed in a unit of its own, also one that is no longer meant */
    @Test
    public void anOlderProposalDoesNotTakeThePlaceOfANewerOne() {
        var one = List.of(view(diadem));
        var held = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context));
        var selected = new CompletableFuture<ViewAssembly.Vue>();

        var assembly = assembly(() -> held, selected, List.of(one, one, List.of(), List.of()));
        epochs(assembly, 5);
        assertFalse(selected.isDone(), "two of four");
        var third = List.copyOf(keys.keySet()).get(2); // one of the two that proposed none
        propose(assembly, third, one, 2);
        propose(assembly, third, List.of(), 1);
        epochs(assembly, 1);

        assertEquals(diadem, selected.join().diadem());
    }

    /** What the last units of an epoch carry can be lost, so it is offered until it has been ordered */
    @Test
    public void offersItsJoinsUntilTheyAreOrdered() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        var join = joinOf(members.get(1));
        assertTrue(assembly.joined(join));
        assertEquals(List.of(join), offeredJoins());
        assertTrue(assembly.joined(join), "asked again");
        assertEquals(1, offeredJoins().size());

        epochs(assembly, 1);
        assertEquals(List.of(join, join), offeredJoins());

        relay(assembly, join, members.getFirst()); // this member
        epochs(assembly, 3);
        assertEquals(2, offeredJoins().size(), "offered though it has been ordered");
    }

    /** This member may not know another yet, when it has just started. The other asks again */
    @Test
    public void refusesAJoinItCannotVerify() {
        var three = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                              new ArrayList<Member>(members.subList(0, 3)), 3);
        var known = new AtomicReference<>(new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, three)));
        params = Parameters.newBuilder()
                           .build(RuntimeParameters.newBuilder()
                                                   .setContext(three)
                                                   .setMember(members.getFirst())
                                                   .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
        var assembly = assembly(known::get, new CompletableFuture<>(), everyMemberProposesDiadem(diadem));
        epochs(assembly, 2);
        var late = joinOf(members.get(3));

        assertFalse(assembly.joined(late));
        assertTrue(offeredJoins().isEmpty());

        known.set(new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context)));
        assertTrue(assembly.joined(late));
        assertEquals(List.of(late), offeredJoins());
        var forged = late.toBuilder().setSignature(members.getFirst().sign(late.getVm().toByteString()).toSig()).build();
        assertFalse(assembly.joined(forged));
    }

    /** A member's join may not verify, or may arrive when the slate is made: neither disturbs the assembly */
    @Test
    public void ignoresAJoinWhichDoesNotVerify() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        members.subList(0, 3).forEach(m -> deliverKey(assembly, m));

        deliverForgery(assembly, members.get(3)); // while waiting for the rest of the committee
        epochs(assembly, 40);
        assertTrue(completed.get());
        deliverForgery(assembly, members.get(3)); // after the slate is made

        assertEquals(4, reconfigure(assembly).getJoinsCount());
    }

    /** Without the key a member's units have no value for the vote on timing units */
    @Test
    public void ignoresAJoinWithoutAProvenValueKey() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        members.subList(0, 3).forEach(m -> deliverKey(assembly, m));
        var late = members.get(3);
        var join = joinOf(late).getVm();
        for (var vm : List.of(join.toBuilder().clearValueKey().clearValueKeyProof().build(),
                              join.toBuilder().setValueKeyProof(joinOf(members.getFirst()).getVm().getValueKeyProof()).build())) {
            var svm = SignedViewMember.newBuilder()
                                      .setVm(vm)
                                      .setSignature(late.sign(vm.toByteString()).toSig())
                                      .build();
            members.subList(0, 2).forEach(by -> relay(assembly, svm, by));
        }
        epochs(assembly, 40);

        assertTrue(completed.get());
        assertFalse(assembly.getSlate().get(late.getId()).getMember().getVm().hasConsensusKey(), "the join is taken");
    }

    /** One member's unit is ordered as it is. What is ordered with it still counts */
    @Test
    public void aMalformedJoinIsLeftOutByItself() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        var by = members.getFirst().getId().toDigeste();
        var unknown = Digeste.newBuilder().setType(99);
        var malformed = Assemblies.newBuilder();
        malformed.addJoins(SignedJoin.newBuilder()
                                     .setMember(by)
                                     .setJoin(joinOf(members.get(1)))
                                     .setSignature(Sig.newBuilder().setCode(99)));
        malformed.addJoins(SignedJoin.newBuilder().setMember(unknown).setJoin(joinOf(members.get(1))));
        malformed.addJoins(SignedJoin.newBuilder()
                                     .setMember(by)
                                     .setJoin(SignedViewMember.newBuilder()
                                                              .setVm(ViewMember.newBuilder().setId(unknown))));
        var genuine = Assemblies.newBuilder();
        for (var member : members) {
            var join = joinOf(member);
            members.subList(0, 2)
                   .forEach(m -> genuine.addJoins(SignedJoin.newBuilder()
                                                            .setMember(m.getId().toDigeste())
                                                            .setJoin(join)
                                                            .setSignature(
                                                            signer(m).sign(join.toByteString()).toSig())));
        }

        assembly.assemble(List.of(malformed.build(), genuine.build()));
        epochs(assembly, 40);
        assertTrue(completed.get());
    }

    @Test
    public void malformedViewsAreLeftOutByThemselves() {
        var held = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context));
        var selected = new CompletableFuture<ViewAssembly.Vue>();
        var one = List.of(view(diadem));
        var seat = List.of(view(diadem).toBuilder().addCommittee(Digeste.newBuilder().setType(99)).build());
        var assembly = assembly(() -> held, selected, List.of(seat, List.of(), List.of(), List.of()));
        var signers = List.copyOf(keys.keySet());
        var proposed = Assemblies.newBuilder();
        proposed.addViews(signed(signers.getFirst(), one, 2).toBuilder().setSignature(Sig.newBuilder().setCode(99)));
        signers.subList(1, 4).forEach(m -> proposed.addViews(signed(m, one, 2)));

        assembly.assemble(List.of(proposed.build()));
        epochs(assembly, 2);
        assertEquals(diadem, selected.join().diadem());
    }

    /** Proposals split so that no view is the latest of a majority: every node takes the same one of them */
    @Test
    public void takesTheLowestDiademOfASplitVote() {
        var sorted = Stream.of(diadem, diadem.prefix("other")).sorted().toList();
        var low = sorted.get(0);
        var high = sorted.get(1);
        var selected = vote(List.of(List.of(low, high), List.of(low, high), List.of(high, low), List.of(high, low)));

        assertEquals(low, selected);
    }

    /** The view most members propose wins a split vote, whatever its diadem */
    @Test
    public void takesTheMostProposedViewOfASplitVote() {
        var sorted = Stream.of(diadem, diadem.prefix("other"), diadem.prefix("third")).sorted().toList();
        var low = sorted.get(0);
        var mid = sorted.get(1);
        var high = sorted.get(2);
        var selected = vote(List.of(List.of(low, mid, high), List.of(low, mid, high), List.of(mid, high, low),
                                    List.of(high, low, mid)));

        assertEquals(high, selected);
    }

    /**
     * One member contributes at most one vote per view. This one lists a view of its own making as often as a majority
     * needs. The view has the diadem that every other member proposes, but asks for the keys of one member only.
     * Repeated with the seats in other orders, since the order in which equal candidates are considered is that of their
     * hash codes.
     */
    @Test
    public void countsAViewOnceForAMember() {
        var genuine = view(diadem);
        for (var seats : Collections2.permutations(genuine.getCommitteeList())) {
            var forged = genuine.toBuilder().setMajority(1).clearCommittee().addAllCommittee(seats).build();
            var held = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context));
            var proposed = keys.keySet()
                               .stream()
                               .map(m -> m.equals(members.getLast()) ? Collections.nCopies(context.majority(), forged)
                                                                     : List.of(genuine))
                               .toList();
            var selected = new CompletableFuture<ViewAssembly.Vue>();
            assembly(() -> held, selected, proposed);
            assertEquals(genuine.getMajority(), selected.join().majority(), "selected the view of one member");
        }
    }

    /** However often a member lists a view, it is one vote: a single member does not make a view a majority */
    @Test
    public void countsAMemberOnceForAView() {
        var diadems = List.of(diadem, diadem.prefix("other"), diadem.prefix("third"));
        var pending = ImmutablePendingViews.EMPTY;
        for (var d : diadems) {
            pending = pending.add(d, context);
        }
        var held = new PendingViews(pending);
        var repeated = view(diadems.get(0));
        var selected = new CompletableFuture<ViewAssembly.Vue>();

        assembly(() -> held, selected, List.of(List.of(repeated, repeated, repeated), List.of(view(diadems.get(1))),
                                               List.of(view(diadems.get(1))), List.of(view(diadems.get(2)))));

        assertFalse(selected.isDone(), () -> "selected: " + selected.join());
    }

    /** A member which left and came back is seated: the view announced last is the one taken */
    @Test
    public void takesTheViewAMemberRejoined() {
        var without = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2,
                                                new ArrayList<Member>(members.subList(0, 3)), 3);
        for (var i = 0; i < 8; i++) {
            var whole = diadem.prefix("whole " + i);
            var pending = new PendingViews(ImmutablePendingViews.EMPTY.add(whole, context)
                                                                      .add(diadem.prefix("less " + i), without)
                                                                      .add(whole, context));
            var proposed = pending.getViews(nextViewId).getViewsList();
            var consensus = new CompletableFuture<ViewAssembly.Vue>();
            assembly(() -> pending, consensus, everyMemberProposes(proposed));

            assertEquals(whole, consensus.join().diadem());
        }
    }

    /** With or without the validation of verifiers, a seat without a key has a verifier which accepts nothing */
    @Test
    public void aSeatWithoutAKeyAcceptsNothing() {
        var assembly = assembly(ImmutablePendingViews.EMPTY.add(diadem, context));
        members.subList(0, 3).forEach(m -> deliverKey(assembly, m));
        epochs(assembly, 40);
        var absent = members.get(3);
        var message = nextViewId.toDigeste().toByteString();

        for (var validating : List.of("true", "false")) {
            System.setProperty(FeatureFlags.VERIFIER_VALIDATION.getSystemProperty(), validating);
            try {
                var verifier = Committee.validatorsOf(reconfigure(assembly), context, members.getFirst().getId(),
                                                      LoggerFactory.getLogger(ViewAssemblyQuorumTest.class))
                                        .get(absent);
                if (verifier != null) {
                    assertFalse(verifier.verify(signer(absent).sign(message), message), validating);
                    assertFalse(verifier.verify(absent.sign(message), message), validating);
                }
            } finally {
                System.clearProperty(FeatureFlags.VERIFIER_VALIDATION.getSystemProperty());
            }
        }
    }

    /** The diadem selected when member i proposes the views of the i-th list, the last of each being its latest */
    private Digest vote(List<List<Digest>> proposals) {
        var pending = ImmutablePendingViews.EMPTY;
        for (var d : proposals.getFirst()) {
            pending = pending.add(d, context);
        }
        var held = new PendingViews(pending);
        var views = new ArrayList<List<View>>();
        proposals.forEach(diadems -> views.add(diadems.stream().map(d -> view(d)).toList()));
        var consensus = new CompletableFuture<ViewAssembly.Vue>();
        assembly(() -> held, consensus, views);
        return consensus.join().diadem();
    }

    private View view(Digest of) {
        return new PendingViews(ImmutablePendingViews.EMPTY.add(of, context)).last().getView(nextViewId);
    }

    private List<List<View>> everyMemberProposesDiadem(Digest of) {
        return everyMemberProposes(List.of(view(of)));
    }

    private List<List<View>> everyMemberProposes(List<View> views) {
        return keys.keySet().stream().map(_ -> views).toList();
    }

    private ViewAssembly assembly(ImmutablePendingViews pending) {
        var held = new PendingViews(pending);
        return assembly(() -> held, new CompletableFuture<>(), everyMemberProposesDiadem(diadem));
    }

    private ViewAssembly assembly(Supplier<PendingViews> pendingViews, CompletableFuture<ViewAssembly.Vue> consensus,
                                  List<List<View>> proposed) {
        var validators = new HashMap<Member, Verifier>();
        keys.forEach((m, kp) -> validators.put(m, new DefaultVerifier(kp.getPublic())));
        var viewContext = new ViewContext(context, params, pendingViews, signer(members.getFirst()), validators,
                                          mock(BlockProducer.class));
        var assembly = new ViewAssembly(nextViewId, viewContext, offered::add, consensus::complete) {
            @Override
            boolean complete() {
                var result = super.complete();
                completed.compareAndSet(false, result);
                return result;
            }
        };
        assembly.start();
        propose(assembly, proposed);
        return assembly;
    }

    private List<SignedViewMember> offeredJoins() {
        return offered.stream().flatMap(a -> a.getJoinsList().stream()).map(SignedJoin::getJoin).toList();
    }

    private void propose(ViewAssembly assembly, List<List<View>> proposed) {
        var views = Assemblies.newBuilder();
        var i = 0;
        proposals++;
        for (var m : keys.keySet()) {
            views.addViews(signed(m, proposed.get(i++), proposals));
        }
        assembly.assemble(List.of(views.build()));
    }

    private void propose(ViewAssembly assembly, SigningMember member, List<View> proposed, long number) {
        assembly.assemble(List.of(Assemblies.newBuilder().addViews(signed(member, proposed, number)).build()));
    }

    private SignedViews signed(SigningMember member, List<View> proposed, long number) {
        var proposal = Views.newBuilder()
                            .setMember(member.getId().toDigeste())
                            .setVid(nextViewId.toDigeste())
                            .addAllViews(proposed)
                            .setNumber(number)
                            .build();
        return SignedViews.newBuilder()
                          .setViews(proposal)
                          .setSignature(signer(member).sign(proposal.toByteString()).toSig())
                          .build();
    }

    /** The member's join, passed on by as many members of the current committee as it takes */
    private void deliverKey(ViewAssembly assembly, SigningMember member) {
        var join = joinOf(member);
        members.subList(0, (members.size() - 1) / 3 + 1).forEach(by -> relay(assembly, join, by));
    }

    private void relay(ViewAssembly assembly, SignedViewMember join, SigningMember by) {
        assembly.assemble(List.of(Assemblies.newBuilder()
                                            .addJoins(SignedJoin.newBuilder()
                                                                .setMember(by.getId().toDigeste())
                                                                .setJoin(join)
                                                                .setSignature(
                                                                signer(by).sign(join.toByteString()).toSig()))
                                            .build()));
    }

    private SignedViewMember joinOf(SigningMember member) {
        var publicKey = bs(keys.get(member).getPublic());
        var vm = ValueKeysTest.name(ViewMember.newBuilder()
                           .setId(member.getId().toDigeste())
                           .setView(nextViewId.toDigeste())
                           .setConsensusKey(publicKey)
                           .setSignature(member.sign(publicKey.toByteString()).toSig())).build();
        return SignedViewMember.newBuilder()
                               .setVm(vm)
                               .setSignature(member.sign(vm.toByteString()).toSig())
                               .build();
    }

    /** A join in the name of the member, signed by another */
    private void deliverForgery(ViewAssembly assembly, SigningMember member) {
        var publicKey = bs(keys.get(member).getPublic());
        var vm = ValueKeysTest.name(ViewMember.newBuilder()
                           .setId(member.getId().toDigeste())
                           .setView(nextViewId.toDigeste())
                           .setConsensusKey(publicKey)).build();
        var other = members.getFirst();
        var svm = SignedViewMember.newBuilder()
                                  .setVm(vm)
                                  .setSignature(other.sign(vm.toByteString()).toSig())
                                  .build();
        var join = SignedJoin.newBuilder()
                             .setMember(other.getId().toDigeste())
                             .setJoin(svm)
                             .setSignature(signer(other).sign(svm.toByteString()).toSig())
                             .build();
        assembly.assemble(List.of(Assemblies.newBuilder().addJoins(join).build()));
    }

    private void epochs(ViewAssembly assembly, int count) {
        for (var i = 0; i < count; i++) {
            assembly.newEpoch();
        }
    }

    private Reconfigure reconfigure(ViewAssembly assembly) {
        var builder = Reconfigure.newBuilder().setId(nextViewId.toDigeste());
        assembly.getSlate().keySet().stream().sorted().map(assembly.getSlate()::get).forEach(builder::addJoins);
        return builder.build();
    }

    private SignerImpl signer(SigningMember member) {
        return new SignerImpl(keys.get(member).getPrivate(), ULong.MIN);
    }
}
