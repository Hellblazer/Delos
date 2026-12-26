/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.Assemble;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.View;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.choam.support.ControlStateHolder;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.choam.support.ViewStateHolder;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A member joins the next view once a majority of the current committee has taken its join.
 *
 * @author hal.hildebrand
 */
public class AdministrationJoinTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final ViewStateHolder views = new ViewStateHolder(null);
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final Map<Member, List<SettableFuture<Empty>>> asked = new ConcurrentHashMap<>();
    private final List<SignedViewMember> joins = new CopyOnWriteArrayList<>();

    @AfterEach
    public void after() {
        scheduler.shutdownNow();
    }

    /** A member that is slow to answer is asked again, and then answers both times. That is one member. */
    @Test
    public void countsAMemberOnceHoweverOftenItAnswers() throws Exception {
        var members = members();
        var control = new ControlStateHolder();
        var administration = administration(members, control);
        administration.assemble(choosing(members));
        try {
            var slow = members.subList(0, 2);
            var silent = members.subList(2, 4);
            await(silent, 2);
            await(slow, 2);
            slow.forEach(m -> asked.get(m).forEach(f -> f.set(Empty.getDefaultInstance())));

            await(silent, 3);
            assertTrue(control.isJoinOngoing());

            asked.get(silent.getFirst()).getLast().set(Empty.getDefaultInstance());
            asked.get(silent.getLast()).getLast().set(Empty.getDefaultInstance());
            // A majority has it, and the members are asked anew now and then: they may have stopped and lost it
            var before = asked.get(slow.getFirst()).size();
            assertEquals(2, before, "asked again after it had answered");
            await(slow, 3);
            assertTrue(control.isJoinOngoing(), "until the next view begins");

            // The view has begun, and the join of the one after it as well before this one was looked at again
            views.setNextViewId(ALGO.digest("the view after"));
            Thread.sleep(1_000);
            before = asked.get(slow.getFirst()).size();
            Thread.sleep(12_000); // longer than it waits for answers, and then until it asks again
            assertEquals(before, asked.get(slow.getFirst()).size(), "asked for a view that has begun");
        } finally {
            control.endJoin();
        }
    }

    /** Another block chooses a committee for the same view, with this member in it again */
    @Test
    public void joinsOnceHoweverOftenItIsChosen() throws Exception {
        var members = members();
        var control = new ControlStateHolder();
        var administration = administration(members, control);
        administration.assemble(choosing(members));
        administration.assemble(choosing(members));
        try {
            await(members, 1);
            members.forEach(m -> asked.get(m).forEach(f -> f.set(Empty.getDefaultInstance())));
            Thread.sleep(1_000); // a second join would have begun with the first
            members.forEach(m -> assertEquals(1, asked.get(m).size(), "asked twice"));
        } finally {
            control.endJoin();
        }
    }

    /** The others verify with its present keys, the key for the view stays the same */
    @Test
    public void joinsWithItsNewKeysAfterARotation() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 7 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var joiner = members.getFirst();
        var control = new ControlStateHolder();
        var administration = administration(members, control);
        administration.assemble(Assemble.newBuilder()
                                        .setView(View.newBuilder()
                                                     .setDiadem(ALGO.getOrigin().toDigeste())
                                                     .setMajority(3)
                                                     .addAllCommittee(
                                                     members.stream().map(m -> m.getId().toDigeste()).toList()))
                                        .build());
        try {
            await(members, 1);
            assertTrue(joins.stream().allMatch(j -> isSigned(j, joiner)));
            // a majority has it, and has to be asked again nevertheless
            asked.values().forEach(of -> of.forEach(f -> f.set(Empty.getDefaultInstance())));
            var before = joins.getFirst();
            ((ControlledIdentifierMember) joiner).getIdentifier().rotate();
            assertFalse(isSigned(before, joiner));
            assertTrue(Utils.waitForCondition(20_000, () -> joins.stream()
                                                                .filter(j -> isSigned(j, joiner))
                                                                .count() >= members.size()));
            assertEquals(before.getVm().getConsensusKey(), joins.getLast().getVm().getConsensusKey());
        } finally {
            control.endJoin();
        }
    }

    private static List<SigningMember> members() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        return IntStream.range(0, 4)
                        .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                        .toList();
    }

    private static Assemble choosing(List<SigningMember> members) {
        return Assemble.newBuilder()
                       .setView(View.newBuilder()
                                    .setDiadem(ALGO.getOrigin().toDigeste())
                                    // that of the next committee, which may be the larger
                                    .setMajority(9)
                                    .addAllCommittee(members.stream().map(m -> m.getId().toDigeste()).toList()))
                       .build();
    }

    private static boolean isSigned(SignedViewMember join, Member member) {
        var vm = join.getVm();
        // the present keys only, the member itself still takes what it signed before
        var by = new Verifier.DefaultVerifier(((ControlledIdentifierMember) member).getIdentifier().getKeys());
        return by.verify(JohnHancock.from(join.getSignature()), vm.toByteString()) && by.verify(
        JohnHancock.from(vm.getSignature()), vm.getConsensusKey().toByteString());
    }

    private void await(List<SigningMember> members, int times) {
        assertTrue(Utils.waitForCondition(60_000, 5, () -> members.stream()
                                                                  .allMatch(m -> asked.get(m).size() >= times)),
                   () -> "Not asked: " + times + " times, but: " + asked.values().stream().map(List::size).toList());
    }

    private Administration administration(List<SigningMember> members, ControlStateHolder control) {
        members.forEach(m -> asked.put(m, new CopyOnWriteArrayList<>()));
        var context = new StaticContext<Member>(ALGO.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
        var params = Parameters.newBuilder()
                               .build(Parameters.RuntimeParameters.newBuilder()
                                                                  .setContext(context)
                                                                  .setMember(members.getFirst())
                                                                  .setProcessor(
                                                                  Parameters.RuntimeParameters.NOOP_PROCESSOR)
                                                                  .setRestorer(
                                                                  Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                  .build());
        views.setNextViewId(ALGO.getLast());
        views.setNext(new NextView(ViewMember.newBuilder().setId(members.getFirst().getId().toDigeste()).build(), null, null));
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        when(comms.connect(any())).thenAnswer(connect -> {
            var to = connect.getArgument(0, Member.class);
            var client = mock(Terminal.class);
            when(client.getMember()).thenReturn(to);
            when(client.join(any())).thenAnswer(join -> {
                joins.add(join.getArgument(0));
                var reply = SettableFuture.<Empty>create();
                asked.get(to).add(reply);
                return reply;
            });
            return client;
        });
        var choam = mock(CHOAM.class);
        when(choam.params()).thenReturn(params);
        when(choam.context()).thenReturn(params.context());
        when(choam.controlState()).thenReturn(control);
        when(choam.getScheduler()).thenReturn(scheduler);
        when(choam.viewStateHolder()).thenReturn(views);
        doReturn(comms).when(choam).getComm();
        Map<Member, Verifier> validators = members.stream().collect(Collectors.toMap(m -> m, m -> m));
        return new Administration(choam, validators, validators.size(), new Digest(ALGO, new byte[ALGO.digestLength()])) {
            @Override
            public boolean validate(HashedCertifiedBlock hb) {
                return true;
            }
        };
    }
}
