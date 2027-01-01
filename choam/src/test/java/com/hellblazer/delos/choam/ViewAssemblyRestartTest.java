/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.DynamicContextImpl;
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

import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * The assembly of a member that has restarted, and whose membership does not have all of the next committee yet. It gets
 * the same input in the same order as the assembly of a member that knows them all. The slate goes into the block that
 * ends the view, so the two must be the same: members with another slate certify another block.
 */
public class ViewAssemblyRestartTest {
    private final Digest                      diadem     = DigestAlgorithm.DEFAULT.getOrigin().prefix("view");
    private final Digest                      nextViewId = DigestAlgorithm.DEFAULT.getOrigin().prefix("next view");
    private final Map<SigningMember, KeyPair> keys       = new LinkedHashMap<>();
    private       List<SigningMember>         members;
    private       SigningMember               late;
    private       View                        view;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, 4)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        members.forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        late = members.getLast();
        view = new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, contextOf(members))).last()
                                                                                           .getView(nextViewId);
        assertEquals(4, view.getCommitteeCount(), "the committee seats every member");
    }

    /** The control: a restarted member that knows all the others */
    @Test
    public void aRestartedMemberWhichKnowsAllComesToTheSameSlate() {
        var running = running();
        var restarted = restarted(contextOf(members));

        everyKey().forEach(join -> deliver(join, running, restarted));
        epochs(running, restarted);

        assertTrue(running.completed);
        assertTrue(restarted.completed);
        assertEquals(running.getSlate(), restarted.getSlate());
    }

    /** The join was ordered, and the member had not verified it when it stopped */
    @Test
    public void aMemberNotKnownYetDoesNotChangeTheSlate() {
        var running = running();
        var restarted = restarted(contextOf(members.subList(0, 3)));

        everyKey().forEach(join -> deliver(join, running, restarted));
        epochs(running, restarted);

        assertSameSlate(running, restarted);
    }

    /**
     * As above, and the membership has the late member by the time its join is ordered, though not yet when the next
     * view was selected
     */
    @Test
    public void aMemberWhichIsKnownBeforeItsJoinIsOrderedIsSeated() {
        var running = running();
        var context = contextOf(members.subList(0, 3));
        var restarted = restarted(context);
        assertTrue(restarted.selected.isDone());

        context.activate(late);
        everyKey().forEach(join -> deliver(join, running, restarted));
        epochs(running, restarted);

        assertTrue(restarted.completed, "it knows every member of the next committee");
        assertSameSlate(running, restarted);
    }

    private void assertSameSlate(Assembly running, Assembly restarted) {
        assertTrue(running.completed);
        assertEquals(4, withKeys(running).size(), "all four joins verify at the member that knows all");
        assertTrue(restarted.completed, "it does not wait for the member to be known");
        assertEquals(withKeys(running), withKeys(restarted),
                     "the same joins in the same order, late member: " + late.getId());
        assertEquals(running.getSlate(), restarted.getSlate());
    }

    private Set<Digest> withKeys(Assembly assembly) {
        var ids = new TreeSet<Digest>();
        assembly.getSlate().forEach((id, join) -> {
            if (join.getMember().getVm().hasConsensusKey()) {
                ids.add(id);
            }
        });
        return ids;
    }

    private DynamicContextImpl<Member> contextOf(Collection<? extends Member> known) {
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 4, 0.2, 3);
        known.forEach(context::activate);
        return context;
    }

    private void deliver(SignedJoin join, Assembly... to) {
        for (var assembly : to) {
            assembly.assemble(List.of(Assemblies.newBuilder().addJoins(join).build()));
        }
    }

    private void epochs(Assembly... of) {
        for (var i = 0; i < 40; i++) {
            for (var assembly : of) {
                assembly.newEpoch();
            }
        }
    }

    private List<SignedJoin> everyKey() {
        return members.stream()
                      .flatMap(m -> members.subList(0, 2).stream().map(by -> keyOf(m, by)))
                      .toList();
    }

    /** The member's join, passed on by a member of the current committee */
    private SignedJoin keyOf(SigningMember member, SigningMember by) {
        var publicKey = bs(keys.get(member).getPublic());
        var vm = ValueKeysTest.name(ViewMember.newBuilder()
                           .setId(member.getId().toDigeste())
                           .setView(nextViewId.toDigeste())
                           .setConsensusKey(publicKey)
                           .setSignature(member.sign(publicKey.toByteString()).toSig())).build();
        var svm = SignedViewMember.newBuilder()
                                  .setVm(vm)
                                  .setSignature(member.sign(vm.toByteString()).toSig())
                                  .build();
        return SignedJoin.newBuilder()
                         .setMember(by.getId().toDigeste())
                         .setJoin(svm)
                         .setSignature(signer(by).sign(svm.toByteString()).toSig())
                         .build();
    }

    /** A member that has not stopped: it holds the view it proposed */
    private Assembly running() {
        var context = contextOf(members);
        return assembly(context, ImmutablePendingViews.EMPTY.add(diadem, context));
    }

    /** A member that has stopped after it proposed the view, and holds the membership it has begun with again */
    private Assembly restarted(DynamicContextImpl<Member> context) {
        return assembly(context, ImmutablePendingViews.EMPTY.add(context.getId(), context));
    }

    private Assembly assembly(DynamicContextImpl<Member> context, ImmutablePendingViews pending) {
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(members.getFirst())
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        var validators = new HashMap<Member, Verifier>();
        keys.forEach((m, kp) -> validators.put(m, new DefaultVerifier(kp.getPublic())));
        var held = new PendingViews(pending);
        var assembly = new Assembly(new ViewContext(context, params, () -> held, signer(members.getFirst()), validators,
                                                    mock(BlockProducer.class)));
        assembly.start();
        var views = Assemblies.newBuilder();
        for (var m : members) {
            var proposal = Views.newBuilder()
                                .setMember(m.getId().toDigeste())
                                .setVid(nextViewId.toDigeste())
                                .addViews(view)
                                .build();
            views.addViews(SignedViews.newBuilder()
                                      .setViews(proposal)
                                      .setSignature(signer(m).sign(proposal.toByteString()).toSig()));
        }
        assembly.assemble(List.of(views.build()));
        for (var i = 0; i < 2 && !assembly.selected.isDone(); i++) { // the time it waits for more proposals
            assembly.newEpoch();
        }
        return assembly;
    }

    private SignerImpl signer(SigningMember member) {
        return new SignerImpl(keys.get(member).getPrivate(), ULong.MIN);
    }

    private class Assembly extends ViewAssembly {
        private final CompletableFuture<Vue> selected;
        private       boolean                completed;

        private Assembly(ViewContext context) {
            this(context, new CompletableFuture<>());
        }

        private Assembly(ViewContext context, CompletableFuture<Vue> selected) {
            super(nextViewId, nextViewId, context, _ -> {
            }, selected::complete);
            this.selected = selected;
        }

        @Override
        boolean complete() {
            completed = super.complete();
            return completed;
        }
    }
}
