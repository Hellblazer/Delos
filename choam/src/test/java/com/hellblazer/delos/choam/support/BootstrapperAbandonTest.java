/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.TestChain;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.archipelago.RouterImpl.CommonCommunications;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Reconfigure;
import com.hellblazer.delos.choam.proto.SignedViewMember;
import com.hellblazer.delos.choam.proto.ViewMember;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Abandoning an attempt removes what it put into the store, except at heights the node has applied since.
 *
 * @author hal.hildebrand
 */
public class BootstrapperAbandonTest {

    @TempDir
    Path directory;

    @Test
    public void keepsWhatTheNodeHasApplied() {
        var source = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = new TestChain(source);
        chain.genesis().userBlocks(5);
        var anchor = chain.getLastBlock();
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());

        var attempt = attempt(anchor, store);
        store.put(anchor); // the node applies the block at that height while the attempt runs
        attempt.abandon(anchor.height());

        assertNotNull(store.getCertifiedBlock(anchor.height()), "an applied block is not discarded");
    }

    @Test
    public void discardsWhatIsAboveTheAppliedHead() {
        var source = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var chain = new TestChain(source);
        chain.genesis().userBlocks(5);
        var anchor = chain.getLastBlock();
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());

        attempt(anchor, store).abandon(anchor.height().subtract(1));
        assertNull(store.getCertifiedBlock(anchor.height()));

        attempt(anchor, store).abandon(null);
        assertNull(store.getCertifiedBlock(anchor.height()), "a node which has applied nothing keeps nothing");
    }

    /** The assembly begins while the attempt is being abandoned: it is found and cancelled, and leaves no segments */
    @Test
    public void anAssemblyThatIsBeginningIsCancelled() throws Exception {
        var source = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open());
        var state = directory.resolve("state").toFile();
        Files.write(state.toPath(), new byte[1024]);
        var member = mock(SigningMember.class);
        when(member.getId()).thenReturn(DigestAlgorithm.DEFAULT.getLast());
        @SuppressWarnings("unchecked")
        Context<Member> context = mock(Context.class);
        when(context.getMember(any(Digest.class))).thenReturn(member);
        var seats = IntStream.range(0, 4)
                             .mapToObj(i -> ViewMember.newBuilder()
                                                      .setId(DigestAlgorithm.DEFAULT.getOrigin().prefix(i).toDigeste()))
                             .map(vm -> Join.newBuilder().setMember(SignedViewMember.newBuilder().setVm(vm)).build())
                             .toList();
        var chain = new TestChain(source, Reconfigure.newBuilder().addAllJoins(seats).build(), _ -> List.of());
        chain.genesis().userBlocks(2).checkpoint(state, 64);
        var checkpoint = chain.getLastBlock();
        chain.userBlocks(2);
        var beginning = new CountDownLatch(1);
        var abandoning = new CountDownLatch(1);
        var store = new MVBlockStore(DigestAlgorithm.DEFAULT, new MVStore.Builder().open()) {
            @Override
            public MVMap<Integer, byte[]> createCheckpoint(ULong height) {
                beginning.countDown();
                try {
                    abandoning.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return super.createCheckpoint(height);
            }
        };
        @SuppressWarnings("unchecked")
        CommonCommunications<Terminal, Concierge> comms = mock(CommonCommunications.class);
        var attempt = attempt(chain.getLastBlock(), store, member, context, comms);
        var begin = Bootstrapper.class.getDeclaredMethod("checkpointCompletion", int.class, Votes.Offer.class);
        begin.setAccessible(true);
        var offer = new Votes.Offer(checkpoint, chain.getGenesis(), DigestAlgorithm.DEFAULT.getOrigin());
        var failure = new AtomicReference<Throwable>();
        var assembly = Thread.ofPlatform().start(() -> {
            try {
                begin.invoke(attempt, 1, offer);
            } catch (InvocationTargetException e) {
                failure.set(e.getCause());
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        assertTrue(beginning.await(10, TimeUnit.SECONDS));
        var abandon = Thread.ofPlatform().start(() -> attempt.abandon(null));
        assertTrue(Utils.waitForCondition(10_000, 5, () -> abandon.getState() == Thread.State.BLOCKED));
        abandoning.countDown();
        abandon.join(10_000);
        assembly.join(10_000);

        assertNull(failure.get(), () -> Arrays.toString(failure.get().getStackTrace()));
        var field = Bootstrapper.class.getDeclaredField("assembling");
        field.setAccessible(true);
        assertTrue(((CompletableFuture<?>) field.get(attempt)).isCancelled(), "it goes on");
    }

    private Bootstrapper attempt(HashedCertifiedBlock anchor, BlockStore store) {
        return attempt(anchor, store, mock(SigningMember.class), null, null);
    }

    private Bootstrapper attempt(HashedCertifiedBlock anchor, BlockStore store, SigningMember member,
                                 Context<Member> context, CommonCommunications<Terminal, Concierge> comms) {
        var params = Parameters.newBuilder()
                               .build(RuntimeParameters.newBuilder()
                                                       .setContext(context)
                                                       .setMember(member)
                                                       .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                       .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                       .build());
        return new Bootstrapper(anchor, params, store, comms, mock(ScheduledExecutorService.class));
    }
}
