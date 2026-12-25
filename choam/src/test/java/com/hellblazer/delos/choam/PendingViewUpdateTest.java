/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.fsm.Combine;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.support.*;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * An update of the pending views which lands while another is being applied is not lost. Each test makes the other
 * update arrive between the writer's read of the views and its write, which is where a read-then-write loses it.
 *
 * @author hal.hildebrand
 */
public class PendingViewUpdateTest {
    private final Digest        initial    = DigestAlgorithm.DEFAULT.digest("initial view");
    private final Digest        newer      = DigestAlgorithm.DEFAULT.digest("newer view");
    private final Digest        concurrent = DigestAlgorithm.DEFAULT.digest("concurrent view");
    private final AtomicBoolean landed     = new AtomicBoolean();

    private Router          router;
    private Parameters      params;
    private CHOAM           choam;
    private CHOAM           observed;
    private ViewStateHolder holder;
    private Context<Member> context;

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, 4)
                                        .mapToObj(_ -> (Member) new ControlledIdentifierMember(
                                        stereotomy.newIdentifier()))
                                        .toList();
        context = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, new ArrayList<>(members), 3);
        var member = (SigningMember) members.getFirst();
        router = new LocalServer(UUID.randomUUID().toString(), member).router(
        ServerConnectionCache.newBuilder().setTarget(4));
        params = Parameters.newBuilder()
                           .setGenesisViewId(DigestAlgorithm.DEFAULT.getOrigin())
                           .build(RuntimeParameters.newBuilder()
                                                   .setContext(context)
                                                   .setMember(member)
                                                   .setCommunications(router)
                                                   .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                   .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                   .build());
        choam = new CHOAM(params);
        choam.viewStateHolder().setPendingViews(ImmutablePendingViews.EMPTY.add(initial, context));

        // Land the concurrent update right after the first read of the pending views through the observed objects
        holder = spy(choam.viewStateHolder());
        observed = spy(choam);
        doAnswer(invocation -> thenLand((ImmutablePendingViews) invocation.callRealMethod())).when(holder)
                                                                                            .getPendingViews();
        doAnswer(invocation -> thenLand((ImmutablePendingViews) invocation.callRealMethod())).when(observed)
                                                                                            .getPendingViews();
        doReturn(holder).when(observed).viewStateHolder();
        doNothing().when(observed).transitionsNextView();
    }

    @AfterEach
    public void after() {
        if (router != null) {
            router.close(Duration.ofSeconds(0));
        }
    }

    @Test
    public void administrationKeepsAConcurrentUpdate() {
        var validators = new HashMap<Member, Verifier>();
        validators.put(params.member(), params.member());
        var committee = new Administration(observed, validators, validators.size(), initial) {
            @Override
            public void complete() {
            }

            @Override
            public boolean isMember() {
                return true;
            }

            @Override
            public boolean validate(HashedCertifiedBlock hb) {
                return true;
            }
        };

        committee.nextView(newer, context);

        assertHolds(initial, newer, concurrent);
    }

    @Test
    public void genesisFormationKeepsAConcurrentUpdate() {
        var committee = new GenesisFormation(observed, LoggerFactory.getLogger(PendingViewUpdateTest.class));

        committee.nextView(newer, context);

        assertHolds(initial, newer, concurrent);
    }

    @Test
    public void synchronizerKeepsAConcurrentUpdate() {
        var committee = new CommitteeSynchronizer(observed, new HashMap<>(), 0,
                                                  LoggerFactory.getLogger(PendingViewUpdateTest.class));

        committee.nextView(newer, context);

        assertHolds(initial, newer, concurrent);
    }

    @Test
    public void reconfigurationKeepsAConcurrentUpdate() {
        choam.viewStateHolder().addPendingView(newer, context);
        var coordinator = new ReconfigurationCoordinator(holder, holder.viewStateLock, mock(CommitteeStateHolder.class),
                                                         mock(BlockChainStateHolder.class),
                                                         mock(ControlStateHolder.class), mock(Session.class), params,
                                                         mock(Combine.Transitions.class),
                                                         mock(ReconfigurationCallbacks.class));

        // The empty reconfiguration is refused, after the pending views have been advanced
        try {
            coordinator.reconfigure(newer, Reconfigure.getDefaultInstance());
        } catch (AssertionError | IllegalStateException e) {
            LoggerFactory.getLogger(PendingViewUpdateTest.class).debug("Refused", e);
        }

        assertHolds(newer, concurrent);
    }

    /** The views still hold everything expected, after the concurrent update has been applied */
    private void assertHolds(Digest... expected) {
        // A writer which never reads the views before it writes has no window for the update to land in
        thenLand(null);
        var held = choam.viewStateHolder().getPendingViews().views().keySet();
        assertTrue(held.containsAll(List.of(expected)), "held: " + held + " expected: " + List.of(expected));
    }

    private ImmutablePendingViews thenLand(ImmutablePendingViews read) {
        if (landed.compareAndSet(false, true)) {
            choam.viewStateHolder().addPendingView(concurrent, context);
        }
        return read;
    }
}
