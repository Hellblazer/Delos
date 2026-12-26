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
import org.junit.jupiter.api.Test;

import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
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
    private final CompletableFuture<Binding.Bound>    gateway  = new CompletableFuture<>();
    private final CompletableFuture<Boolean>          complete = new CompletableFuture<>();
    private final Binding                             binding  = binding();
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

    /** The first gateway makes up a member, or its keys. It takes another honest one to go on */
    @Test
    public void theKeysAreThoseThatTwoGatewaysHave() throws Exception {
        var owner = owner();
        var before = owner.log();
        var thief = owner();
        owner.id().rotate();
        thief.id().seal(InteractionSpecification.newBuilder());
        thief.id().rotate();
        var known = new KnownKeys(new MemKERL(ALGO));
        logs = new GatewayLogs(known, 2, ALGO);
        var remaining = new AtomicInteger(4);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note()), thief.log()), remaining);
        reply(withKeys(gateway(view, owner.note()), owner.log()), remaining);
        assertFalse(complete.isDone(), "both name the same view, but one of them lies");
        reply(withKeys(gateway(view, owner.note()), before), remaining); // this one is behind, and fits both
        assertTrue(known.establishment(owner.id().getIdentifier()).isEmpty());
    }

    @Test
    public void theLaterKeysAreTakenIfAnotherHasABeginning() throws Exception {
        var owner = owner();
        var before = owner.log();
        owner.id().rotate();
        var known = new KnownKeys(new MemKERL(ALGO));
        logs = new GatewayLogs(known, 2, ALGO);
        var remaining = new AtomicInteger(3);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note()), before, before), remaining);
        assertFalse(complete.isDone(), "one gateway counts once");
        reply(withKeys(gateway(view, owner.note()), owner.log()), remaining);
        assertEquals(true, complete.getNow(null));
        assertEquals(1, known.establishment(owner.id().getIdentifier()).orElseThrow().sequenceNumber());
    }

    /** Else those that withhold the keys could hold up the join: it goes on without them at the last answer */
    @Test
    public void theLastAnswerDecides() throws Exception {
        var owner = owner();
        var known = new KnownKeys(new MemKERL(ALGO));
        logs = new GatewayLogs(known, 2, ALGO);
        var remaining = new AtomicInteger(3);
        var view = diadem(owner.member());

        reply(withKeys(gateway(view, owner.note()), owner.log()), remaining);
        reply(gateway(view, note("stranger")), remaining);
        assertFalse(complete.isDone());
        reply(withKeys(gateway(view, note("stranger")), owner.log()), remaining);
        assertEquals(true, complete.getNow(null));
        assertTrue(known.establishment(owner.id().getIdentifier()).isPresent());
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

        private SignedNote note() {
            var note = GatewayReplyTest.note().toBuilder();
            note.getNoteBuilder().setIdentifier(id.getIdentifier().toIdent());
            return note.build();
        }
    }

    private static Gateway withKeys(Gateway gateway, KERL_... keys) {
        return gateway.toBuilder().addAllKeys(List.of(keys)).build();
    }

    private void reply(Gateway reply, AtomicInteger remaining) {
        binding.complete(new MockMember(ALGO.digest("gateway")), gateway, trusts, new HashSet<>(), logs, VIEW, 2, complete,
                         remaining, Futures.immediateFuture(reply), new AtomicInteger());
    }

    private static HexBloome diadem(String content) {
        return diadem(ALGO.digest(content));
    }

    private static HexBloome diadem(Digest member) {
        return HexBloom.construct(1, Stream.of(member), ALGO.getOrigin(), 2).toHexBloome();
    }

    private static Gateway gateway(HexBloome diadem, SignedNote successor) {
        return Gateway.newBuilder()
                      .addInitialSeedSet(note())
                      .setTrust(BootstrapTrust.newBuilder().setDiadem(diadem).addSuccessors(successor))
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
        return new Binding(mock(View.class), List.of(), Duration.ofMillis(5),
                           (DynamicContext<Participant>) mock(DynamicContext.class), null, node,
                           Parameters.newBuilder().build(), null, ALGO, null);
    }
}
