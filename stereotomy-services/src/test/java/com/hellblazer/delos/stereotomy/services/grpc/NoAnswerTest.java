/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy.services.grpc;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RoutableService;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.ServerConnectionCache.CreateClientCommunications;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.protocols.ClientIdentity;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.Binding;
import com.hellblazer.delos.stereotomy.event.proto.EventCoords;
import com.hellblazer.delos.stereotomy.event.proto.Ident;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.proto.KeyEvent_;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.stereotomy.services.grpc.binder.BinderClient;
import com.hellblazer.delos.stereotomy.services.grpc.binder.BinderServer;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLClient;
import com.hellblazer.delos.stereotomy.services.grpc.kerl.KERLServer;
import com.hellblazer.delos.stereotomy.services.grpc.observer.EventObserver;
import com.hellblazer.delos.stereotomy.services.grpc.observer.EventObserverClient;
import com.hellblazer.delos.stereotomy.services.grpc.observer.EventObserverServer;
import com.hellblazer.delos.stereotomy.services.grpc.resolver.ResolverClient;
import com.hellblazer.delos.stereotomy.services.grpc.resolver.ResolverServer;
import com.hellblazer.delos.stereotomy.services.grpc.validation.EventValidationClient;
import com.hellblazer.delos.stereotomy.services.grpc.validation.EventValidationServer;
import com.hellblazer.delos.stereotomy.services.proto.ProtoBinder;
import com.hellblazer.delos.stereotomy.services.proto.ProtoEventValidation;
import com.hellblazer.delos.stereotomy.services.proto.ProtoKERLService;
import com.hellblazer.delos.stereotomy.services.proto.ProtoResolver;
import io.grpc.BindableService;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.lang.reflect.Proxy;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The member that is asked never answers. The caller hears of that when its time is up */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
public class NoAnswerTest {
    private static final Duration TIMEOUT = Duration.ofMillis(300);

    private final CountDownLatch          end       = new CountDownLatch(1);
    private final BlockingQueue<Duration> remaining = new LinkedBlockingQueue<>(); // of each call that came in

    private ControlledIdentifierMember caller;
    private Router                     callers;
    private ControlledIdentifierMember silent;
    private Router                     silents;

    @AfterEach
    public void after() {
        end.countDown();
        callers.close(Duration.ZERO);
        silents.close(Duration.ZERO);
    }

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        silent = new ControlledIdentifierMember(stereotomy.newIdentifier());
        caller = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var prefix = UUID.randomUUID().toString();
        silents = new LocalServer(prefix, silent).router(ServerConnectionCache.newBuilder());
        callers = new LocalServer(prefix, caller).router(ServerConnectionCache.newBuilder());
        silents.start();
        callers.start();
    }

    @Test
    public void binder() {
        ClientIdentity identity = () -> caller.getId();
        var client = connect(ProtoBinder.class, r -> new BinderServer(r, identity, null),
                             BinderClient.getCreate(TIMEOUT, null));
        late(() -> client.bind(Binding.getDefaultInstance()).get());
        late(() -> client.unbind(Ident.getDefaultInstance()).get());
    }

    @Test
    public void keyLog() {
        var client = connect(ProtoKERLService.class, r -> new KERLServer(r, null), KERLClient.getCreate(TIMEOUT, null));
        // The time is that of each call, and not of all calls since the client was made
        for (int i = 0; i < 2; i++) {
            late(() -> client.getKERL(Ident.getDefaultInstance()));
            late(() -> client.getKeyState(EventCoords.getDefaultInstance()));
            late(() -> client.append(KERL_.getDefaultInstance()));
            late(() -> client.append(List.of(KeyEvent_.getDefaultInstance())));
        }
    }

    /** It does not wait for the answers, so nobody hears that there are none. But the calls end */
    @Test
    public void observer() throws Exception {
        ClientIdentity identity = () -> caller.getId();
        var client = connect(EventObserver.class, r -> new EventObserverServer(r, identity, null),
                             EventObserverClient.getCreate(TIMEOUT, null));
        for (var publish : List.<Runnable>of(() -> client.publish(KERL_.getDefaultInstance(), List.of()),
                                             () -> client.publishAttachments(List.of()),
                                             () -> client.publishEvents(List.of(), List.of()))) {
            publish.run();
            var left = remaining.poll(10, TimeUnit.SECONDS);
            assertNotNull(left, "no call");
            assertTrue(left.compareTo(TIMEOUT) <= 0, "a call without a deadline");
        }
    }

    @Test
    public void resolver() {
        var client = connect(ProtoResolver.class, r -> new ResolverServer(r, null),
                             ResolverClient.getCreate(TIMEOUT, null));
        late(() -> client.lookup(Ident.getDefaultInstance()));
    }

    @Test
    public void validation() {
        var client = connect(ProtoEventValidation.class, r -> new EventValidationServer(r, null),
                             EventValidationClient.getCreate(TIMEOUT, null));
        late(() -> client.validate(KeyEvent_.getDefaultInstance()).get());
    }

    // to the member that is asked, whose service holds each call until the test is over
    private <S, C extends Link> C connect(Class<S> type, Function<RoutableService<S>, BindableService> server,
                                          CreateClientCommunications<C> client) {
        var service = type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (_, m, _) -> {
            if (m.getDeclaringClass() == Object.class) {
                return m.getName().equals("toString") ? type.getName() : null;
            }
            var deadline = Context.current().getDeadline();
            remaining.add(deadline == null ? ChronoUnit.FOREVER.getDuration()
                                           : Duration.ofNanos(deadline.timeRemaining(TimeUnit.NANOSECONDS)));
            end.await();
            return null;
        }));
        var context = DigestAlgorithm.DEFAULT.getOrigin();
        silents.create(silent, context, service, type.getName(), server, null, null);
        return callers.create(caller, context, service, type.getName(), server, client, null).connect(silent);
    }

    private void late(Executable call) {
        var start = System.nanoTime();
        var failure = assertThrows(Exception.class, call);
        var cause = failure instanceof ExecutionException e ? e.getCause() : failure;
        assertEquals(Status.Code.DEADLINE_EXCEEDED,
                     assertInstanceOf(StatusRuntimeException.class, cause).getStatus().getCode());
        assertTrue(System.nanoTime() - start >= TIMEOUT.toNanos() / 2, "it was over at once");
    }
}
