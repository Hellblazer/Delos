/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.common.collect.HashMultiset;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.proto.HexBloome;
import com.hellblazer.delos.fireflies.View.Node;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.proto.BootstrapTrust;
import com.hellblazer.delos.fireflies.proto.Gateway;
import com.hellblazer.delos.fireflies.proto.SignedNote;
import com.hellblazer.delos.membership.MockMember;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;

import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a joining member does with the replies of its gateways. Every reply counts, or the round never ends and the
 * member neither joins nor tries again.
 *
 * @author hal.hildebrand
 */
public class GatewayReplyTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;
    private static final Digest          VIEW = ALGO.digest("view");

    private final HashMultiset<Binding.Bootstrapping> trusts   = HashMultiset.create();
    private final HashSet<SignedNote>                 seeds    = new HashSet<>();
    private final CompletableFuture<Binding.Bound>    gateway  = new CompletableFuture<>();
    private final CompletableFuture<Boolean>          complete = new CompletableFuture<>();
    private final Binding                             binding  = binding();
    private final AtomicBoolean                       letIn     = new AtomicBoolean();
    private final AtomicInteger                       toldLetIn = new AtomicInteger();
    private int present = 2;
    private Digest askedFor = VIEW;
    private       GatewayLogs                         logs     = new GatewayLogs(Verifiers.NONE, 2, ALGO);

    @Test
    public void aGatewayWithADiademThatCannotBeReadIsCounted() {
        var malformed = HexBloome.newBuilder().addCrowns(ALGO.digest("a").toDigeste().toBuilder().setType(99)).build();
        var remaining = new AtomicInteger(3);

        reply(gateway(malformed, note()), remaining);
        assertEquals(2, remaining.get());
        reply(gateway(diadem("one"), note()), remaining);
        reply(gateway(diadem("one"), note()), remaining);

        assertEquals(true, complete.getNow(null));
        assertTrue(gateway.isDone());
    }

    /** The notes of the first reply with a diadem stand for all that have it */
    @Test
    public void notesThatCannotBeReadDoNotStandForThoseOfOthers() {
        var malformed = note().toBuilder();
        malformed.getNoteBuilder().getCurrentViewBuilder().setType(99).addHash(1);
        var remaining = new AtomicInteger(3);

        reply(gateway(diadem("one"), malformed.build()), remaining);
        reply(gateway(diadem("one"), note()), remaining);
        reply(gateway(diadem("one"), note()), remaining);

        assertEquals(true, complete.getNow(null));
        assertEquals(1, gateway.getNow(null).successors().size());
    }

    /** Else it is found unreadable in the change to the view that is joined, which then never ends */
    @Test
    public void aNoteWithKeysThatCannotBeReadIsRefused() {
        var malformed = note().toBuilder();
        malformed.getNoteBuilder().getEstablishmentBuilder().getDigestBuilder().setType(99).addHash(1);
        var remaining = new AtomicInteger(3);

        reply(gateway(diadem("one"), malformed.build()), remaining);
        assertEquals(2, remaining.get());
        assertTrue(trusts.isEmpty());
    }

    @Test
    public void aNoteOfNobodyIsRefused() {
        var malformed = note().toBuilder();
        malformed.getNoteBuilder().clearIdentifier();
        var remaining = new AtomicInteger(3);

        reply(gateway(diadem("one"), malformed.build()), remaining);
        assertEquals(2, remaining.get());
        assertTrue(trusts.isEmpty());
    }

    /** The crowns are right, so the view has the right name, but the joining member would wait for one more forever */
    @Test
    public void aGatewayCannotChangeTheCardinalityForOthers() {
        var remaining = new AtomicInteger(3);
        var one = diadem("one");

        reply(gateway(one.toBuilder().setCardinality(one.getCardinality() + 1).build(), note()), remaining);
        reply(gateway(one, note()), remaining);
        assertFalse(complete.isDone());
        reply(gateway(one, note()), remaining);

        assertEquals(1, gateway.getNow(null).view().getCardinality());
    }

    /** The others may have refused it for want of a place, and answer if they are asked again */
    @Test
    public void theFirstAnswerForAnotherViewIsTold() {
        var remaining = new AtomicInteger(4);
        askedFor = Binding.Chained.of(linked(ALGO.digest("link")).getTrust()).link();
        reply(linked(ALGO.digest("link")), remaining);
        assertEquals(0, toldLetIn.get(), "that is the view that it asked for");
        askedFor = VIEW;
        reply(linked(ALGO.digest("false")), remaining);
        reply(linked(ALGO.digest("other")), remaining);
        assertEquals(1, toldLetIn.get());
        assertFalse(complete.isDone());
    }

    /** Else the joining member would refuse the votes of the others on the next view */
    @Test
    public void aGatewayCannotChangeTheLinkForOthers() {
        var remaining = new AtomicInteger(3);

        reply(linked(ALGO.digest("false")), remaining);
        reply(linked(ALGO.digest("link")), remaining);
        assertFalse(complete.isDone());
        reply(linked(ALGO.digest("link")), remaining);

        assertEquals(ALGO.digest("link"), gateway.getNow(null).chained().history());
    }

    /** Else the joining member could take a view that it has voted in for a later one */
    @Test
    public void aGatewayCannotChangeTheHeightForOthers() {
        var remaining = new AtomicInteger(3);
        var higher = linked(ALGO.digest("link")).toBuilder();
        higher.getTrustBuilder().setHeight(7);

        reply(higher.build(), remaining);
        reply(linked(ALGO.digest("link")), remaining);
        assertFalse(complete.isDone());
        reply(linked(ALGO.digest("link")), remaining);

        assertEquals(0, gateway.getNow(null).chained().height());
    }

    @Test
    public void gatewaysWithoutALinkAreCountedAndNotBelieved() {
        var remaining = new AtomicInteger(3);

        for (int i = 0; i < 3; i++) {
            reply(linked(null), remaining);
        }

        assertEquals(0, remaining.get());
        assertEquals(false, complete.getNow(null));
        assertFalse(gateway.isDone());
    }

    @Test
    public void theMembersKnownToAnyOfThemAreUsedAndNoOthers() {
        var remaining = new AtomicInteger(3);
        var both = HexBloom.construct(2, Stream.of(ALGO.digest("one"), ALGO.digest("two")), ALGO.getOrigin(), 2)
                           .toHexBloome();

        reply(gateway(both, note("stranger")), remaining);
        reply(gateway(both, note("two")), remaining);

        assertEquals(List.of(ALGO.digest("two")),
                     gateway.getNow(null).successors().stream().map(NoteWrapper::getId).toList());
        assertEquals(List.of(ALGO.digest("one")),
                     gateway.getNow(null).initialSeedSet().stream().map(NoteWrapper::getId).toList());
    }

    @Test
    public void gatewaysThatDisagreeEndTheRound() {
        var remaining = new AtomicInteger(3);

        for (var diadem : List.of("one", "two", "three")) {
            reply(gateway(diadem(diadem), note()), remaining);
        }

        assertEquals(false, complete.getNow(null), "the round never ends");
        assertFalse(gateway.isDone());
    }

    /** The one that lies goes on from the log that an honest one has, with keys that nobody else has seen */
    @Test
    public void oneGatewayCannotAddKeys() throws Exception {
        var owner = owner();
        var before = owner.log();
        owner.id().rotate();
        var known = keepingLogs();
        var remaining = new AtomicInteger(3);
        var view = diadem(owner.member());
        var note = owner.note(0);

        reply(withKeys(gateway(view, note), owner.log(), owner.log()), remaining);
        reply(withKeys(gateway(view, note), before), remaining);
        assertEquals(true, complete.getNow(null), "both have the first keys, and the note is signed with these");
        assertEquals(0, known.establishment(owner.id().getIdentifier()).orElseThrow().sequenceNumber());
    }

    /** Two name the view, but only one has the keys */
    @Test
    public void oneGatewayAloneIsNotBelieved() throws Exception {
        var owner = owner();
        var known = keepingLogs();
        var remaining = new AtomicInteger(4);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note(0)), owner.log(), owner.log()), remaining);
        reply(gateway(view, owner.note(0)), remaining);
        assertFalse(complete.isDone());
        assertTrue(known.establishment(owner.id().getIdentifier()).isEmpty());

        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        assertEquals(true, complete.getNow(null));
        assertTrue(known.establishment(owner.id().getIdentifier()).isPresent());
    }

    /** One of the two that name the view sends a successor that nobody else knows: it could be the one that lies */
    @Test
    public void theSuccessorsOfAnHonestGatewayAreWaitedFor() throws Exception {
        var owner = owner();
        keepingLogs();
        var remaining = new AtomicInteger(4);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, note("stranger")), owner.log()), remaining);
        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        assertFalse(complete.isDone());
        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        assertEquals(true, complete.getNow(null));
    }

    /** The current keys have to be agreed on to verify the note */
    @Test
    public void aNoteWithLaterKeysIsNotEnough() throws Exception {
        var owner = owner();
        var before = owner.log();
        owner.id().rotate();
        keepingLogs();
        var remaining = new AtomicInteger(4);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note(1)), before), remaining);
        reply(withKeys(gateway(view, owner.note(1)), owner.log()), remaining);
        assertFalse(complete.isDone());
        reply(withKeys(gateway(view, owner.note(1)), owner.log()), remaining);
        assertEquals(true, complete.getNow(null));
    }

    /** What follows the last keys could be made up by the gateway */
    @Test
    public void aLogThatDoesNotEndWithKeysIsNotRead() throws Exception {
        var owner = owner();
        owner.id().seal(InteractionSpecification.newBuilder());
        var known = keepingLogs();
        var remaining = new AtomicInteger(2);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        assertEquals(false, complete.getNow(null));
        assertTrue(known.establishment(owner.id().getIdentifier()).isEmpty());
    }

    /** A rotation can follow an interaction that is not the one before it in the log */
    @Test
    public void aLogWithAnotherEventInItIsNotRead() throws Exception {
        var owner = owner();
        var other = owner();
        owner.id().seal(InteractionSpecification.newBuilder());
        other.id()
             .seal(InteractionSpecification.newBuilder()
                                           .addAllSeals(List.of(Seal.DigestSeal.construct(ALGO.digest("other")))));
        owner.id().rotate();
        var log = owner.log().toBuilder().setEvents(1, other.log().getEvents(1)).build();
        assertNotEquals(owner.log(), log);
        keepingLogs();
        var view = diadem(owner.member());

        var remaining = new AtomicInteger(2);
        reply(withKeys(gateway(view, owner.note(2)), log), remaining);
        reply(withKeys(gateway(view, owner.note(2)), log), remaining);
        assertEquals(false, complete.getNow(null));
    }

    /** Else one that withholds the keys, or never answers, could keep the member out */
    @Test
    public void theLastAnswerDecidesWhateverItIs() throws Exception {
        var owner = owner();
        var known = keepingLogs();
        var remaining = new AtomicInteger(3);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note(0)), owner.log()), remaining);
        reply(withKeys(gateway(view, note("stranger")), owner.log()), remaining);
        assertFalse(complete.isDone());
        reply(Futures.immediateFailedFuture(new StatusRuntimeException(Status.DEADLINE_EXCEEDED)), remaining);
        assertEquals(true, complete.getNow(null));
        assertTrue(known.establishment(owner.id().getIdentifier()).isPresent());
    }

    /** A part of a log would end with keys that are replaced, and one that is too large does not keep out the others */
    @Test
    public void logsAreSentWhole() throws Exception {
        var owner = owner();
        for (int i = 0; i < 101; i++) {
            owner.id().seal(InteractionSpecification.newBuilder());
        }
        owner.id().rotate();
        var known = keepingLogs();
        known.learn(owner.id().getIdentifier(), owner.log());
        var other = new Owner(new StereotomyImpl(new MemKeyStore(), owner.kerl(), new SecureRandom()).newIdentifier(),
                              owner.kerl());
        known.learn(other.id().getIdentifier(), other.log());
        var both = List.of(owner.id().getIdentifier(), other.id().getIdentifier());

        assertEquals(List.of(owner.log(), other.log()), GatewayLogs.of(both, known, 1 << 21));
        assertEquals(List.of(other.log()), GatewayLogs.of(both, known, owner.log().getSerializedSize() - 1));
    }

    /** One that sends no successors does not end the round with a view whose members cannot be verified */
    @Test
    public void aGatewayWithoutSuccessorsDoesNotDecide() throws Exception {
        keepingLogs();
        var remaining = new AtomicInteger(2);
        var view = diadem(owner().member());
        reply(gateway(view, owner().note(0)), remaining);
        var none = gateway(view, owner().note(0)).toBuilder();
        none.getTrustBuilder().clearSuccessors();
        reply(none.build(), remaining);
        assertEquals(false, complete.getNow(null));
    }

    /** The list says whose votes count in the view, so one gateway cannot name others there */
    @Test
    public void theGatewaysHaveToAgreeOnTheObservers() {
        var remaining = new AtomicInteger(3);
        reply(listing("one run"), remaining);
        reply(listing("another run"), remaining);
        assertFalse(complete.isDone(), "one gateway is not enough");
        reply(listing("one run"), remaining);

        assertEquals(true, complete.getNow(null));
        assertEquals(ByteString.copyFromUtf8("one run"),
                     gateway.getNow(null).chained().listed(ALGO.digest("observer")).run());
    }

    private static Gateway listing(String run) {
        var gateway = gateway(diadem("one"), note()).toBuilder();
        gateway.getTrustBuilder()
               .addObservers(new Observing(ALGO.digest("observer"), null, ByteString.copyFromUtf8(run)).toProto());
        return gateway.build();
    }

    private KnownKeys keepingLogs() {
        var known = new KnownKeys(new MemKERL(ALGO));
        logs = new GatewayLogs(known, 2, ALGO);
        return known;
    }

    /** Always the same identifier with the same next keys */
    private static Owner owner() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var kerl = new MemKERL(ALGO);
        return new Owner(new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier(), kerl);
    }

    private record Owner(ControlledIdentifier<SelfAddressingIdentifier> id, MemKERL kerl) {
        private KERL_ log() {
            return KERL_.newBuilder()
                        .addAllEvents(kerl.kerl(id.getIdentifier())
                                          .stream()
                                          .map(KERL.EventWithAttachments::toKeyEvente)
                                          .toList())
                        .build();
        }

        private Digest member() {
            return id.getIdentifier().getDigest();
        }

        /** @param place - of the establishment event that it names */
        private SignedNote note(int place) {
            var note = GatewayReplyTest.note().toBuilder();
            note.getNoteBuilder()
                .setIdentifier(id.getIdentifier().toIdent())
                .getEstablishmentBuilder()
                .setSequenceNumber(place)
                .setDigest(kerl.kerl(id.getIdentifier()).get(place).event().hash(ALGO).toDigeste());
            return note.build();
        }
    }

    /** Fewer may not know that the others are about to leave this member out of the view that it is in */
    @Test
    public void theViewThatWasAskedForNeedsMoreAnswers() {
        present = 3;
        var same = linked(VIEW);
        askedFor = Binding.Chained.of(same.getTrust()).link();
        var remaining = new AtomicInteger(4);
        reply(same, remaining);
        reply(same, remaining);
        assertFalse(gateway.isDone(), "two are enough for a new view only");
        reply(same, remaining);
        assertTrue(gateway.isDone());
    }

    /**
     * The rest may have voted to leave the member out. An attempt that failed can still be for that if those votes and the
     * ones that are not seen could install it, and one sees as many votes as install a view
     */
    @Test
    public void tooFewAreLeftToLeaveOutAMemberThatGoesOn() {
        assertEquals(3, Binding.present(4, 1, 4, false, true));
        assertEquals(2, Binding.present(4, 1, 4, true, true), "or one that is silent keeps an observer out");
        assertEquals(5, Binding.present(7, 2, 7, false, true));
        assertEquals(4, Binding.present(7, 2, 7, true, true));
        for (int bias = 3; bias <= 7; bias++) {
            for (int t = 1; t <= 8; t++) {
                var rings = bias * t + 1;
                var majority = View.viewMajority(rings, t);
                for (int listed = majority; listed <= rings; listed++) {
                    for (var observer : new boolean[] { true, false }) {
                        var others = observer ? listed - 1 : listed;
                        var needed = Math.max(t + 1, Binding.present(rings, t, listed, observer, true));
                        assertTrue(needed <= others, "nobody could go on");
                        for (int seen = majority; seen <= listed; seen++) {
                            assertTrue(Math.min(others - needed, seen) + listed - seen < majority,
                                       "rings: " + rings + " listed: " + listed + " needed: " + needed);
                        }
                    }
                }
            }
        }
    }

    /** The others would have given up on it. But those of a view that needs the member do not, however slow they are */
    @Test
    public void aLateAnswerCountsOnlyIfNoViewCanDoWithoutTheMember() {
        assertEquals(Integer.MAX_VALUE, Binding.present(4, 1, 4, false, false));
        assertEquals(Integer.MAX_VALUE, Binding.present(4, 1, 4, true, false));
        assertEquals(Integer.MAX_VALUE, Binding.present(4, 1, 3, false, false));
        assertEquals(Binding.present(4, 1, 3, true, true), Binding.present(4, 1, 3, true, false));
    }

    /** Whichever of the two is longer, as for those that wait for the member */
    @Test
    public void theAnswersOfARoundCountForAQuarterOfTheTime() {
        assertEquals(Duration.ofMillis(1250), Binding.answersCount(Duration.ofSeconds(5), Duration.ofMillis(5), 9));
        assertEquals(Duration.ofMillis(2025), Binding.answersCount(Duration.ofSeconds(5), Duration.ofMillis(100), 9));
        assertEquals(Duration.ofMillis(2025), Binding.answersCount(Duration.ZERO, Duration.ofMillis(100), 9));
        assertEquals(Duration.ofMillis(3500), Binding.answersCount(Duration.ZERO, Duration.ofMillis(100), 14));
    }

    @Test
    public void aNewViewNeedsNoMoreAnswersThanBefore() {
        present = 3;
        var next = linked(ALGO.digest("the next one"));
        var remaining = new AtomicInteger(4);
        reply(next, remaining);
        reply(next, remaining);
        assertTrue(gateway.isDone());
    }

    private static Gateway withKeys(Gateway gateway, KERL_... keys) {
        return gateway.toBuilder().addAllKeys(List.of(keys)).build();
    }

    private void reply(Gateway reply, AtomicInteger remaining) {
        reply(Futures.immediateFuture(reply), remaining);
    }

    private void reply(ListenableFuture<Gateway> reply, AtomicInteger remaining) {
        binding.complete(new MockMember(ALGO.digest("gateway")),
                         new Binding.Round(askedFor, 2, _ -> present, remaining, new AtomicInteger(), gateway, complete, trusts, seeds,
                                           logs, letIn, _ -> toldLetIn.incrementAndGet()), reply);
    }

    private static HexBloome diadem(String content) {
        return diadem(ALGO.digest(content));
    }

    private static HexBloome diadem(Digest member) {
        return HexBloom.construct(1, Stream.of(member), ALGO.getOrigin(), 2).toHexBloome();
    }

    private static Gateway linked(Digest link) {
        var gateway = gateway(diadem("one"), note()).toBuilder();
        if (link == null) {
            gateway.getTrustBuilder().clearLink();
        } else {
            gateway.getTrustBuilder().setLink(link.toDigeste());
        }
        return gateway.build();
    }

    private static Gateway gateway(HexBloome diadem, SignedNote successor) {
        return Gateway.newBuilder()
                      .addInitialSeedSet(note())
                      .setTrust(BootstrapTrust.newBuilder()
                                             .setDiadem(diadem)
                                             .setLink(ALGO.getOrigin().toDigeste())
                                             .addSuccessors(successor))
                      .build();
    }

    private static SignedNote note() {
        return note("one");
    }

    private static SignedNote note(String member) {
        var note = SignedNote.newBuilder().setSignature(SignatureAlgorithm.NULL_SIGNATURE.nullSignature().toSig());
        note.getNoteBuilder()
            .setMask(ByteString.EMPTY)
            .setCurrentView(VIEW.toDigeste())
            .setIdentifier(new SelfAddressingIdentifier(ALGO.digest(member)).toIdent());
        return note.build();
    }

    @SuppressWarnings("unchecked")
    private static Binding binding() {
        var node = mock(Node.class);
        when(node.getId()).thenReturn(ALGO.digest("joining"));
        var view = mock(View.class);
        when(view.isStarted()).thenReturn(true);
        return new Binding(view, List.of(), Duration.ofMillis(5),
                           (DynamicContext<Participant>) mock(DynamicContext.class), null, node,
                           Parameters.newBuilder().build(), null, ALGO, null);
    }
}
