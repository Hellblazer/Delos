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
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final AtomicBoolean               completed  = new AtomicBoolean();
    private       List<SigningMember>         members;
    private       Context<Member>             context;
    private       Parameters                  params;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, 4)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        members.forEach(m -> keys.put(m, SignatureAlgorithm.DEFAULT.generateKeyPair(entropy)));
        context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, new ArrayList<Member>(members),
                                            3);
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

        members.subList(0, 3).forEach(m -> deliverKey(assembly, m));
        epochs(assembly, 40);
        assertTrue(completed.get());

        assertEquals(4, reconfigure(assembly).getJoinsCount(), "the selected committee keeps its size");
    }

    private ViewAssembly assembly(ImmutablePendingViews pending) {
        var validators = new HashMap<Member, Verifier>();
        keys.forEach((m, kp) -> validators.put(m, new DefaultVerifier(kp.getPublic())));
        var pendingViews = new PendingViews(pending);
        var viewContext = new ViewContext(context, params, () -> pendingViews, signer(members.getFirst()), validators,
                                          mock(BlockProducer.class));
        var assembly = new ViewAssembly(nextViewId, viewContext, _ -> {
        }, new CompletableFuture<>()) {
            @Override
            boolean complete() {
                var result = super.complete();
                completed.compareAndSet(false, result);
                return result;
            }
        };
        assembly.start();
        // Every member proposes the same view, the one selected from
        var views = Assemblies.newBuilder();
        keys.keySet().forEach(m -> {
            var proposal = Views.newBuilder()
                                .setMember(m.getId().toDigeste())
                                .setVid(nextViewId.toDigeste())
                                .addViews(new PendingViews(ImmutablePendingViews.EMPTY.add(diadem, context)).last()
                                                                                                         .getView(
                                                                                                         nextViewId))
                                .build();
            views.addViews(SignedViews.newBuilder()
                                      .setViews(proposal)
                                      .setSignature(signer(m).sign(proposal.toByteString()).toSig()));
        });
        assembly.assemble(List.of(views.build()));
        return assembly;
    }

    /** The member's join, carried to consensus by the first member of the current committee */
    private void deliverKey(ViewAssembly assembly, SigningMember member) {
        var publicKey = bs(keys.get(member).getPublic());
        var vm = ViewMember.newBuilder()
                           .setId(member.getId().toDigeste())
                           .setView(nextViewId.toDigeste())
                           .setConsensusKey(publicKey)
                           .setSignature(member.sign(publicKey.toByteString()).toSig())
                           .build();
        var svm = SignedViewMember.newBuilder()
                                  .setVm(vm)
                                  .setSignature(member.sign(vm.toByteString()).toSig())
                                  .build();
        var join = SignedJoin.newBuilder()
                             .setMember(members.getFirst().getId().toDigeste())
                             .setJoin(svm)
                             .setSignature(signer(members.getFirst()).sign(svm.toByteString()).toSig())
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
