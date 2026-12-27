/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.archipelago.ManagedServerChannel;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.comm.TxnSubmission;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.proto.Synchronize;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.CallOptions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * How long a call to another member may take is a setting
 *
 * @author hal.hildebrand
 */
public class CallTimeoutTest {

    @Test
    public void callsTakeAsLongAsConfigured() throws Exception {
        for (var limit : limits(Parameters.newBuilder().setCallTimeout(Duration.ofSeconds(60)))) {
            assertTrue(limit > 50_000 && limit <= 60_000, "limit: " + limit);
        }
    }

    @Test
    public void callsTakeTenSecondsByDefault() throws Exception {
        for (var limit : limits(Parameters.newBuilder())) {
            assertTrue(limit > 5_000 && limit <= 10_000, "limit: " + limit);
        }
    }

    @Test
    public void refusesWhatIsOutOfRange() {
        for (var limit : List.of(Duration.ofMillis(99), Duration.ofMinutes(5).plusMillis(1))) {
            var params = Parameters.newBuilder().setCallTimeout(limit);
            assertThrows(IllegalArgumentException.class, () -> params.build(null));
        }
    }

    /** @return the limits of a call to the terminal, and of a submission */
    private static List<Long> limits(Parameters.Builder params) throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        var members = IntStream.range(0, 4)
                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                               .toList();
        var context = new StaticContext<>(DigestAlgorithm.DEFAULT.getOrigin(), 0.2, members, 3);
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getOrigin()));
        params.getProducer().ethereal().setSigner(members.getFirst());
        var router = mock(Router.class, RETURNS_MOCKS);
        var choam = new CHOAM(params.build(Parameters.RuntimeParameters.newBuilder()
                                                                       .setMember(members.getFirst())
                                                                       .setCommunications(router)
                                                                       .setProcessor((_, _, _, _) -> {
                                                                       })
                                                                       .setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER)
                                                                       .setContext(context)
                                                                       .build()));
        try {
            CreateClientCommunications<Terminal> terminal = clients(router, Terminal.class);
            CreateClientCommunications<TxnSubmission> submission = clients(router, TxnSubmission.class);
            return List.of(limitOf(channel -> terminal.create(channel).sync(Synchronize.getDefaultInstance())),
                           limitOf(channel -> submission.create(channel).submit(Transaction.getDefaultInstance())));
        } finally {
            choam.stop();
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static <T extends Link> CreateClientCommunications<T> clients(Router router, Class<T> link) {
        ArgumentCaptor<CreateClientCommunications<T>> clients = ArgumentCaptor.forClass(
        CreateClientCommunications.class);
        verify(router).create(any(), any(), any(), any(), any(), clients.capture(), any(link));
        return clients.getValue();
    }

    /** @return the milliseconds that the call may take, as the channel sees it */
    private static long limitOf(Consumer<ManagedServerChannel> call) {
        var channel = mock(ManagedServerChannel.class, CALLS_REAL_METHODS);
        var options = new AtomicReference<CallOptions>();
        doAnswer(i -> {
            options.set(i.getArgument(1));
            throw new IllegalStateException("not connected");
        }).when(channel).newCall(any(), any());
        assertThrows(IllegalStateException.class, () -> call.accept(channel));
        return options.get().getDeadline().timeRemaining(TimeUnit.MILLISECONDS);
    }
}
