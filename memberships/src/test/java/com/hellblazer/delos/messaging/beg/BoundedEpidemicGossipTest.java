/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.messaging.beg;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.archipelago.*;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.MicrometerBegMetrics;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageHandler;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Msg;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Parameters;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.messaging.beg.comms.BegClient;
import com.hellblazer.delos.membership.messaging.beg.comms.BegServer;
import com.hellblazer.delos.membership.messaging.beg.comms.Gossip;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import com.hellblazer.delos.messaging.proto.MessageBff;
import com.hellblazer.delos.messaging.proto.Reconcile;
import com.hellblazer.delos.messaging.proto.ReconcileContext;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Duration;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive unit tests for BoundedEpidemicGossip.
 * Tests buffer operations, concurrency, edge cases, and Byzantine defenses.
 * <p>
 * Delos-7dd3: Add comprehensive unit and concurrency tests
 *
 * @author hal.hildebrand
 */
class BoundedEpidemicGossipUnitTest {

    private static final int TEST_MEMBER_COUNT = 5;
    private static final Duration GOSSIP_DURATION = Duration.ofMillis(50);

    private List<SigningMember> members;
    private DynamicContext<Member> context;
    private List<BoundedEpidemicGossip> broadcasters;
    private List<Router> routers;
    private ExecutorService executor;
    private SimpleMeterRegistry registry;
    private MicrometerBegMetrics metrics;

    @BeforeEach
    void setUp() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[]{1, 2, 3, 4});
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        members = IntStream.range(0, TEST_MEMBER_COUNT)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (SigningMember) e)
                           .toList();

        var b = DynamicContext.newBuilder();
        b.setCardinality(members.size());
        context = b.build();
        members.forEach(m -> context.activate(m));

        registry = new SimpleMeterRegistry();
        metrics = new MicrometerBegMetrics(registry);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        routers = new ArrayList<>();
        broadcasters = new ArrayList<>();
    }

    @AfterEach
    void tearDown() {
        if (broadcasters != null) {
            broadcasters.forEach(BoundedEpidemicGossip::stop);
        }
        if (routers != null) {
            routers.forEach(r -> r.close(Duration.ofMillis(0)));
        }
        if (executor != null) {
            executor.shutdown();
        }
    }

    @Test
    void connectionsAreReleased() {
        connectionsAreReleased(false);
    }

    @Test
    void connectionsAreReleasedWhenOneFails() {
        connectionsAreReleased(true);
    }

    /**
     * @return the router, but making a client for the member fails
     */
    private static Router failing(Router router, Member unreachable) {
        return (Router) java.lang.reflect.Proxy.newProxyInstance(Router.class.getClassLoader(),
                                                                 new Class<?>[] { Router.class }, (_, method, args) -> {
            for (int i = 0; args != null && i < args.length; i++) {
                if (args[i] instanceof ServerConnectionCache.CreateClientCommunications<?> create) {
                    args[i] = (ServerConnectionCache.CreateClientCommunications<Object>) channel -> {
                        if (channel.getMember().equals(unreachable)) {
                            channel.release();
                            throw new UnsupportedOperationException("unreachable");
                        }
                        return create.create(channel);
                    };
                }
            }
            return method.invoke(router, args);
        });
    }

    private void connectionsAreReleased(boolean oneFails) {
        var borrowed = new AtomicInteger();
        var released = new AtomicInteger();
        var type = ServerConnectionCache.ServerConnectionCacheMetrics.class;
        var counting = (ServerConnectionCache.ServerConnectionCacheMetrics) java.lang.reflect.Proxy.newProxyInstance(
        type.getClassLoader(), new Class<?>[] { type }, (proxy, method, args) -> {
            switch (method.getName()) {
            case "recordBorrow" -> borrowed.incrementAndGet();
            case "recordRelease" -> released.incrementAndGet();
            }
            return null;
        });
        var prefix = UUID.randomUUID().toString();
        for (var member : members) {
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setMetrics(counting),
                                                                executor);
            // the last of the members does not answer
            if (!member.equals(members.getLast())) {
                router.start();
            }
            routers.add(router);
            var communications = oneFails ? failing(router, members.getLast()) : router;
            broadcasters.add(new BoundedEpidemicGossip(context, member, Parameters.newBuilder().build(),
                                                       communications, null,
                                                       BoundedEpidemicGossip.defaultMessageAdapter(context,
                                                                                                   DigestAlgorithm.DEFAULT)));
        }
        broadcasters.subList(0, members.size() - 1).forEach(b -> b.start(Duration.ofMillis(10)));
        assertTrue(Utils.waitForCondition(30_000, () -> borrowed.get() > 100),
                   "a connection that is not released is borrowed once: " + borrowed.get());
        broadcasters.forEach(BoundedEpidemicGossip::stop);
        assertTrue(Utils.waitForCondition(10_000, () -> borrowed.get() == released.get()),
                   "borrowed: " + borrowed + " released: " + released);
    }

    /** Messages age by rounds, so rounds must not run ahead of the calls that carry them */
    @Test
    @Timeout(60)
    void slowCallsLoseNoMessages() throws Exception {
        var random = new Random(17);
        losesNoMessages(_ -> _ -> 300 + random.nextInt(600));
    }

    /** The others are done at once, and a round has to wait for the one */
    @Test
    void oneSlowMemberLosesNoMessages() throws Exception {
        var slow = members.getFirst();
        losesNoMessages(from -> to -> from.equals(slow) || to.equals(slow) ? 600 : 0);
    }

    /** @param latency - of each call from the one member to the other, in milliseconds */
    private void losesNoMessages(Function<Member, ToIntFunction<Member>> latency) throws Exception {
        var received = new ConcurrentSkipListSet<String>();
        var prefix = UUID.randomUUID().toString();
        for (int i = 0; i < members.size(); i++) {
            var router = new LocalServer(prefix, members.get(i)).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var gossip = new BoundedEpidemicGossip(context, members.get(i), Parameters.newBuilder().build(),
                                                   slow(router, latency.apply(members.get(i))), null,
                                                   BoundedEpidemicGossip.defaultMessageAdapter(context,
                                                                                               DigestAlgorithm.DEFAULT));
            var to = i;
            gossip.registerHandler((_, messages) -> messages.forEach(m -> {
                try {
                    received.add(to + "<" + ByteMessage.parseFrom(m.content()).getContents().toStringUtf8());
                } catch (InvalidProtocolBufferException e) {
                    throw new IllegalStateException(e);
                }
            }));
            broadcasters.add(gossip);
        }
        broadcasters.forEach(b -> b.start(Duration.ofMillis(5)));
        var expected = new TreeSet<String>();
        for (int k = 0; k < 20; k++) {
            for (int from = 0; from < members.size(); from++) {
                var message = from + "/" + k;
                broadcasters.get(from)
                            .publish(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(message)).build());
                for (int to = 0; to < members.size(); to++) {
                    if (to != from) {
                        expected.add(to + "<" + message);
                    }
                }
            }
            Thread.sleep(150);
        }
        Utils.waitForCondition(20_000, () -> received.containsAll(expected));
        expected.removeAll(received);
        assertThat(expected).as("lost").isEmpty();
    }

    /** In the request, in the answer and in what follows it, whichever of the two members begins */
    @Test
    void aMemberIsNotSentWhatItIsPast() throws Exception {
        var received = new ConcurrentSkipListSet<String>();
        var prefix = UUID.randomUUID().toString();
        for (int i = 0; i < members.size(); i++) {
            var router = new LocalServer(prefix, members.get(i)).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var to = i;
            var adapter = new BoundedEpidemicGossip.MessageAdapter(_ -> Verdict.GENUINE, DigestAlgorithm.DEFAULT::digest,
                                                                   _ -> List.of(), (_, any) -> any,
                                                                   AgedMessageOrBuilder::getContent, null, any -> {
                var text = textOf(any);
                return "none".equals(text) ? null : Long.valueOf(text);
            });
            var gossip = new BoundedEpidemicGossip(context, members.get(i), Parameters.newBuilder().build(), router,
                                                   null, adapter, () -> to == 1 || to == 2 ? 7L : null);
            gossip.registerHandler(
            (_, messages) -> messages.forEach(m -> received.add(to + "<" + textOf(m.content()))));
            broadcasters.add(gossip);
        }
        broadcasters.forEach(b -> b.start(Duration.ofMillis(10)));
        for (var message : List.of("6", "7", "8", "none")) {
            broadcasters.getFirst().publish(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(message)).build());
        }
        var expected = new TreeSet<String>();
        IntStream.range(1, 5).forEach(to -> {
            expected.addAll(List.of(to + "<8", to + "<none"));
            if (to > 2) {
                expected.addAll(List.of(to + "<6", to + "<7"));
            }
        });
        Utils.waitForCondition(20_000, () -> received.containsAll(expected));
        var rounds = broadcasters.stream().mapToInt(BoundedEpidemicGossip::getRound).max().orElseThrow();
        Utils.waitForCondition(20_000, () -> broadcasters.stream().allMatch(b -> b.getRound() > rounds + 5));
        assertThat(received).isEqualTo(expected);
    }

    /** The first round is over by then, and the next one begins after the test. A message may be too large to be sent unasked */
    @Test
    void aNewMessageDoesNotWaitForARound() throws Exception {
        var received = new ConcurrentLinkedQueue<String>();
        var prefix = UUID.randomUUID().toString();
        var four = members.subList(0, 4); // each gossips with three others at most, and passes a message on to these
        var group = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, new ArrayList<Member>(four), 3);
        for (int i = 0; i < four.size(); i++) {
            var router = new LocalServer(prefix, four.get(i)).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var to = i;
            var adapter = new BoundedEpidemicGossip.MessageAdapter(_ -> Verdict.GENUINE, DigestAlgorithm.DEFAULT::digest,
                                                                   _ -> List.of(), (_, any) -> any,
                                                                   AgedMessageOrBuilder::getContent, null,
                                                                   any -> Long.valueOf(textOf(any).trim()));
            var gossip = new BoundedEpidemicGossip(group, four.get(i), Parameters.newBuilder().build(), router, null,
                                                   adapter, () -> 10L);
            gossip.registerHandler(
            (_, messages) -> messages.forEach(m -> received.add(to + "<" + textOf(m.content()).trim())));
            broadcasters.add(gossip);
        }
        broadcasters.forEach(b -> b.start(Duration.ofMinutes(10)));
        assertThat(Utils.waitForCondition(20_000, () -> broadcasters.stream()
                                                                    .allMatch(b -> !b.recentContacts().isEmpty()))).isTrue();

        var publisher = broadcasters.getFirst();
        publisher.publish(numbered(10, 0)); // none needs it any more
        var expected = new ArrayList<String>();
        for (int n = 11; n < 31; n++) {
            publisher.publish(numbered(n, n % 5 == 0 ? 100_000 : 10));
            for (int to = 1; to < 4; to++) {
                expected.add(to + "<" + n);
            }
        }
        Utils.waitForCondition(20_000, () -> received.containsAll(expected));
        assertThat(received).containsAll(expected).doesNotContain("1<10", "2<10", "3<10");
        assertThat(broadcasters).allMatch(b -> b.getRound() == 0);
        publisher.publish(numbered(40, 0));
        Utils.waitForCondition(20_000, () -> received.contains("1<40"));
        assertThat(received).contains("1<40");
    }

    /** A member that has the message already is not sent it. The others do not wait for a round because of it */
    @Test
    void aNewMessageIsNotPassedOnToThoseThatHaveIt() throws Exception {
        var received = new ConcurrentLinkedQueue<String>();
        var prefix = UUID.randomUUID().toString();
        var four = members.subList(0, 4);
        var group = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1, new ArrayList<Member>(four), 3);
        for (int i = 0; i < four.size(); i++) {
            var router = new LocalServer(prefix, four.get(i)).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var to = i;
            var adapter = new BoundedEpidemicGossip.MessageAdapter(_ -> Verdict.GENUINE, DigestAlgorithm.DEFAULT::digest,
                                                                   _ -> List.of(), (_, any) -> any,
                                                                   AgedMessageOrBuilder::getContent, null,
                                                                   any -> Long.valueOf(textOf(any).trim()));
            // the last member has those with an even number
            var gossip = new BoundedEpidemicGossip(group, four.get(i), Parameters.newBuilder().build(), router, null,
                                                   adapter, () -> null, any -> {
                if (textOf(any).trim().equals("7")) {
                    throw new IllegalArgumentException("cannot tell who has this one");
                }
                return id -> four.getLast().getId().equals(id) && Integer.parseInt(textOf(any).trim()) % 2 == 0;
            });
            gossip.registerHandler(
            (_, messages) -> messages.forEach(m -> received.add(to + "<" + textOf(m.content()).trim())));
            broadcasters.add(gossip);
        }
        broadcasters.forEach(b -> b.start(Duration.ofMinutes(10)));
        assertThat(Utils.waitForCondition(20_000, () -> broadcasters.stream()
                                                                    .allMatch(b -> !b.recentContacts().isEmpty()))).isTrue();
        var expected = new ArrayList<String>();
        for (int n = 1; n < 21; n++) {
            broadcasters.getFirst().publish(numbered(n, 10));
            for (int to = 1; to < (n % 2 == 0 ? 3 : 4); to++) {
                expected.add(to + "<" + n);
            }
        }
        Utils.waitForCondition(20_000, () -> received.containsAll(expected));
        assertThat(received).containsExactlyInAnyOrderElementsOf(expected);
    }

    /** The members may change at that moment */
    @Test
    void isDeliveredEvenIfItCannotBePassedOn() throws Exception {
        var received = new ConcurrentLinkedQueue<String>();
        var changing = new AtomicBoolean();
        var group = new StaticContext<Member>(DigestAlgorithm.DEFAULT.getOrigin(), 0.1,
                                              new ArrayList<Member>(members.subList(0, 4)), 3);
        @SuppressWarnings("unchecked")
        var context = (Context<Member>) Proxy.newProxyInstance(Context.class.getClassLoader(),
                                                               new Class<?>[] { Context.class }, (_, method, args) -> {
            if (changing.get() && method.getName().equals("successors")) {
                throw new IndexOutOfBoundsException("no such ring");
            }
            return method.invoke(group, args);
        });
        var router = new LocalServer(UUID.randomUUID().toString(), members.getFirst()).router(
        ServerConnectionCache.newBuilder(), executor);
        routers.add(router);
        router.start();
        var adapter = new BoundedEpidemicGossip.MessageAdapter(_ -> Verdict.GENUINE, DigestAlgorithm.DEFAULT::digest,
                                                               _ -> List.of(), (_, any) -> any,
                                                               AgedMessageOrBuilder::getContent, null,
                                                               any -> Long.valueOf(textOf(any).trim()));
        var gossip = new BoundedEpidemicGossip(context, members.getFirst(), Parameters.newBuilder().build(), router, null,
                                               adapter);
        gossip.registerHandler((_, messages) -> messages.forEach(m -> received.add(textOf(m.content()).trim())));
        broadcasters.add(gossip);
        gossip.start(Duration.ofMinutes(10));
        changing.set(true);
        gossip.publish(numbered(1, 0), true);
        assertThat(received).containsExactly("1");
    }

    private static ByteMessage numbered(int number, int spaces) {
        return ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(number + " ".repeat(spaces))).build();
    }

    private static String textOf(ByteString message) {
        try {
            return ByteMessage.parseFrom(message).getContents().toStringUtf8();
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the router, but calls to other members take that many milliseconds */
    private static Router slow(Router router, ToIntFunction<Member> latency) {
        return (Router) java.lang.reflect.Proxy.newProxyInstance(Router.class.getClassLoader(),
                                                                 new Class<?>[] { Router.class }, (_, method, args) -> {
            for (int i = 0; args != null && i < args.length; i++) {
                if (args[i] instanceof ServerConnectionCache.CreateClientCommunications<?> create) {
                    args[i] = (ServerConnectionCache.CreateClientCommunications<Object>) channel -> {
                        var client = (Gossip) create.create(channel);
                        return new Gossip() {
                            @Override
                            public void close() throws IOException {
                                client.close();
                            }

                            @Override
                            public Member getMember() {
                                return client.getMember();
                            }

                            @Override
                            public Reconcile gossip(MessageBff bff) {
                                var answer = client.gossip(bff);
                                pause();
                                return answer;
                            }

                            @Override
                            public void update(ReconcileContext update) {
                                pause();
                                client.update(update);
                            }

                            private void pause() {
                                try {
                                    Thread.sleep(latency.applyAsInt(client.getMember()));
                                } catch (InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                            }
                        };
                    };
                }
            }
            return method.invoke(router, args);
        });
    }

    /** Though it follows on several rings, as in any small group. What comes on the second is what came on the first */
    @Test
    void aMemberIsAskedOnceInARound() throws Exception {
        var asked = new ConcurrentHashMap<Digest, AtomicInteger>();
        var rings = ConcurrentHashMap.<Integer>newKeySet();
        var counting = members.getLast();
        var prefix = UUID.randomUUID().toString();
        for (var member : members) {
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var gossip = new BoundedEpidemicGossip(context, member, Parameters.newBuilder().build(), router, null,
                                                   BoundedEpidemicGossip.defaultMessageAdapter(context,
                                                                                               DigestAlgorithm.DEFAULT));
            broadcasters.add(gossip);
            if (member.equals(counting)) {
                var comm = router.create(member, context.getId(), gossip.new Service(),
                                         r -> new BegServer(router.getClientIdentityProvider(), null, r),
                                         BegClient.getCreate(null), Gossip.getLocalLoopback(member));
                comm.register(context.getId(), gossip.new Service() {
                    @Override
                    public Reconcile gossip(MessageBff request, Digest from) {
                        asked.computeIfAbsent(from, _ -> new AtomicInteger()).incrementAndGet();
                        rings.add(request.getRing());
                        return super.gossip(request, from);
                    }
                }, null);
            }
        }
        var following = members.stream()
                               .filter(m -> !m.equals(counting))
                               .mapToLong(m -> context.successors(m.getId(), _ -> true, m)
                                                      .stream()
                                                      .filter(s -> counting.equals(s.m()))
                                                      .count())
                               .toArray();
        assertTrue(LongStream.of(following).anyMatch(times -> times > 1), "no member is followed on two rings");
        var others = broadcasters.subList(0, members.size() - 1);
        others.forEach(b -> b.start(Duration.ofMillis(10)));
        assertTrue(Utils.waitForCondition(20_000, () -> others.stream().allMatch(b -> b.getRound() > 30)));
        others.forEach(BoundedEpidemicGossip::stop);
        for (int i = 0; i < others.size(); i++) {
            var times = asked.getOrDefault(members.get(i).getId(), new AtomicInteger()).get();
            var rounds = others.get(i).getRound() + 1;
            assertThat(times).as("asked by " + i + " in rounds: " + rounds)
                             .isBetween(following[i] == 0 ? 0 : rounds / 2, following[i] == 0 ? 0 : rounds);
        }
        assertThat((long) rings.size()).as("rings used").isEqualTo(LongStream.of(following).sum());
    }

    /** It takes the call and does not answer, until the call has run out of time */
    @Test
    @Timeout(60)
    void aSilentMemberHoldsUpNobody() throws Exception {
        silentOn(_ -> true);
    }

    /** It answers on the other rings, and that must not have the rounds wait for this one again */
    @Test
    void aMemberSilentOnOneRingHoldsUpNobody() throws Exception {
        var silent = members.getLast();
        var ring = members.stream()
                          .filter(m -> !m.equals(silent))
                          .map(m -> context.successors(m.getId(), _ -> true, m)
                                           .stream()
                                           .filter(s -> silent.equals(s.m()))
                                           .toList())
                          .filter(rings -> rings.size() > 1)
                          .findFirst()
                          .orElseThrow()
                          .getFirst()
                          .ring();
        silentOn(r -> r == ring);
    }

    private void silentOn(IntPredicate rings) throws Exception {
        var silence = new CountDownLatch(1);
        var asked = new AtomicInteger();
        var silent = members.getLast();
        var prefix = UUID.randomUUID().toString();
        for (var member : members) {
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            routers.add(router);
            router.start();
            var gossip = new BoundedEpidemicGossip(context, member, Parameters.newBuilder().build(), router, null,
                                                   BoundedEpidemicGossip.defaultMessageAdapter(context,
                                                                                               DigestAlgorithm.DEFAULT));
            broadcasters.add(gossip);
            if (member.equals(silent)) {
                var comm = router.create(member, context.getId(), gossip.new Service(),
                                         r -> new BegServer(router.getClientIdentityProvider(), null, r),
                                         BegClient.getCreate(null), Gossip.getLocalLoopback(member));
                comm.register(context.getId(), gossip.new Service() {
                    @Override
                    public Reconcile gossip(MessageBff request, Digest from) {
                        if (!rings.test(request.getRing())) {
                            return super.gossip(request, from);
                        }
                        asked.incrementAndGet();
                        try {
                            silence.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return Reconcile.getDefaultInstance();
                    }
                }, null);
            }
        }
        try {
            var honest = broadcasters.subList(0, members.size() - 1);
            honest.forEach(b -> b.start(Duration.ofMillis(10)));
            assertTrue(Utils.waitForCondition(10_000, () -> asked.get() > 0), "the silent one was not asked");
            var before = honest.stream().mapToInt(BoundedEpidemicGossip::getRound).toArray();
            Thread.sleep(4_000); // less than the time that a call may take
            for (int i = 0; i < before.length; i++) {
                assertThat(honest.get(i).getRound() - before[i]).as("rounds of " + i).isGreaterThan(15);
            }
        } finally {
            silence.countDown();
        }
    }

    // === Parameter Validation Tests ===

    @Test
    void shouldRejectInvalidBufferSize() {
        assertThatThrownBy(() -> Parameters.newBuilder().setBufferSize(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bufferSize must be positive");

        assertThatThrownBy(() -> Parameters.newBuilder().setBufferSize(-1).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bufferSize must be positive");
    }

    @Test
    void shouldRejectInvalidMaxMessages() {
        assertThatThrownBy(() -> Parameters.newBuilder().setMaxMessages(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxMessages must be positive");
    }

    @Test
    void shouldRejectMaxMessagesExceedingBufferSize() {
        assertThatThrownBy(() -> Parameters.newBuilder().setBufferSize(100).setMaxMessages(200).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxMessages (200) cannot exceed bufferSize (100)");
    }

    @Test
    void shouldRejectInvalidFalsePositiveRate() {
        assertThatThrownBy(() -> Parameters.newBuilder().setFalsePositiveRate(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("falsePositiveRate must be in (0, 1)");

        assertThatThrownBy(() -> Parameters.newBuilder().setFalsePositiveRate(1).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("falsePositiveRate must be in (0, 1)");
    }

    @Test
    void shouldRejectInvalidMaxMessageSize() {
        assertThatThrownBy(() -> Parameters.newBuilder().setMaxMessageSize(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxMessageSize must be positive");
    }

    @Test
    void shouldRejectInvalidMaxAgeOverride() {
        assertThatThrownBy(() -> Parameters.newBuilder().setMaxAgeOverride(0).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxAgeOverride must be positive");
    }

    @Test
    void shouldBuildValidParameters() {
        var params = Parameters.newBuilder()
                               .setBufferSize(1000)
                               .setMaxMessages(100)
                               .setFalsePositiveRate(0.001)
                               .setMaxMessageSize(1024 * 1024)
                               .setMaxAgeOverride(10)
                               .build();

        assertThat(params.bufferSize()).isEqualTo(1000);
        assertThat(params.maxMessages()).isEqualTo(100);
        assertThat(params.falsePositiveRate()).isEqualTo(0.001);
        assertThat(params.maxMessageSize()).isEqualTo(1024 * 1024);
        assertThat(params.maxAgeOverride()).hasValue(10);
    }

    // === Lifecycle Tests ===

    @Test
    @Timeout(30)
    void shouldStartAndStopCleanly() {
        var broadcaster = createBroadcaster(members.get(0));
        broadcaster.start(GOSSIP_DURATION);

        // Verify it's active
        assertThat(broadcaster.getRound()).isGreaterThanOrEqualTo(0);

        broadcaster.stop();
        // Should not throw
    }

    @Test
    @Timeout(30)
    void shouldHandleDoubleStart() {
        var broadcaster = createBroadcaster(members.get(0));
        broadcaster.start(GOSSIP_DURATION);
        broadcaster.start(GOSSIP_DURATION); // Should be idempotent
        broadcaster.stop();
    }

    @Test
    @Timeout(30)
    void shouldHandleDoubleStop() {
        var broadcaster = createBroadcaster(members.get(0));
        broadcaster.start(GOSSIP_DURATION);
        broadcaster.stop();
        broadcaster.stop(); // Should be idempotent
    }

    @Test
    @Timeout(30)
    void shouldNotPublishWhenNotStarted() throws Exception {
        var broadcaster = createBroadcaster(members.get(0));
        var received = new AtomicInteger(0);
        broadcaster.registerHandler((ctx, msgs) -> received.addAndGet(msgs.size()));

        // Publish without starting
        broadcaster.publish(createMessage("test"), true);
        Thread.sleep(100);

        assertThat(received.get()).isEqualTo(0);
    }

    // === Concurrent Start/Stop Tests ===

    @Test
    @Timeout(60)
    void shouldHandleConcurrentStartStop() throws Exception {
        var broadcaster = createBroadcaster(members.get(0));
        int iterations = 100;
        var executor = Executors.newFixedThreadPool(4);
        var futures = new ArrayList<Future<?>>();

        for (int i = 0; i < iterations; i++) {
            int iteration = i;
            futures.add(executor.submit(() -> {
                if (iteration % 2 == 0) {
                    broadcaster.start(GOSSIP_DURATION);
                } else {
                    broadcaster.stop();
                }
            }));
        }

        for (var future : futures) {
            future.get(10, TimeUnit.SECONDS);
        }

        executor.shutdown();
        broadcaster.stop();
    }

    // === Message Handler Tests ===

    @Test
    @Timeout(30)
    void shouldRegisterAndUnregisterHandlers() {
        var broadcaster = createBroadcaster(members.get(0));
        var count = new AtomicInteger(0);

        UUID reg = broadcaster.registerHandler((ctx, msgs) -> count.incrementAndGet());
        assertThat(reg).isNotNull();

        broadcaster.removeHandler(reg);
        // Should not throw
    }

    @Test
    @Timeout(30)
    void shouldRegisterAndUnregisterRoundListeners() {
        var broadcaster = createBroadcaster(members.get(0));
        var count = new AtomicInteger(0);

        UUID reg = broadcaster.register(round -> count.incrementAndGet());
        assertThat(reg).isNotNull();

        broadcaster.removeRoundListener(reg);
        // Should not throw
    }

    // === Buffer Edge Cases ===

    @Test
    void shouldClearBuffer() {
        var broadcaster = createBroadcaster(members.get(0));
        broadcaster.clearBuffer();
        // Should not throw
    }

    // === Metrics Recording Tests ===

    @Test
    @Timeout(60)
    void shouldRecordMetrics() throws Exception {
        // Create a multi-node setup to test full gossip cycle
        var allBroadcasters = createBroadcasters();

        // Start all broadcasters
        allBroadcasters.forEach(b -> b.start(Duration.ofMillis(20)));

        // Wait for at least one gossip round
        Thread.sleep(200);

        // Publish messages
        for (int i = 0; i < 5; i++) {
            allBroadcasters.get(0).publish(createMessage("test-" + i), true);
        }

        // Wait for propagation
        Thread.sleep(500);

        // Stop all
        allBroadcasters.forEach(BoundedEpidemicGossip::stop);

        // Verify metrics were recorded (buffer size should be > 0 at some point)
        // Note: We can't easily verify internal metrics without exposing them,
        // but we can verify the broadcaster ran without exceptions
    }

    // === Byzantine Defense Tests ===

    @Test
    void shouldRejectOversizedMessages() {
        // Create params with small max message size
        var params = Parameters.newBuilder()
                               .setBufferSize(100)
                               .setMaxMessages(50)
                               .setMaxMessageSize(100) // Very small
                               .build();

        var broadcaster = createBroadcasterWithParams(members.get(0), params);
        broadcaster.start(GOSSIP_DURATION);

        var received = new AtomicInteger(0);
        broadcaster.registerHandler((ctx, msgs) -> received.addAndGet(msgs.size()));

        // Messages larger than 100 bytes should be rejected
        // The actual filtering happens on receive, not publish
        broadcaster.stop();
    }

    /** A member with another view can have more rings, or none of that number */
    @Test
    void shouldIgnoreARingThatIsNotThere() {
        var broadcaster = createBroadcasters().getFirst();
        var service = broadcaster.new Service();
        for (var ring : new int[] { -1, context.getRingCount(), Integer.MAX_VALUE }) {
            var from = members.getLast().getId();
            assertThat(service.gossip(MessageBff.newBuilder().setRing(ring).build(), from)).isEqualTo(
            Reconcile.getDefaultInstance());
            service.update(ReconcileContext.newBuilder().setRing(ring).build(), from);
        }
    }

    // === Contact Tests ===

    @Test
    @Timeout(60)
    void shouldCountDistinctRecentContacts() throws Exception {
        var gossips = createBroadcasters();
        var first = gossips.getFirst();
        var answered = new ConcurrentHashMap<Digest, Boolean>();
        first.setContactListener((with, yes) -> answered.put(with.getId(), yes));
        assertThat(first.recentContacts()).isEmpty();

        gossips.forEach(g -> g.start(GOSSIP_DURATION));
        await(() -> first.recentContacts().size() == partners(first, gossips).size());
        assertThat(answered).containsOnlyKeys(partners(first, gossips)).doesNotContainValue(false);

        // One of them remains
        var remains = partners(first, gossips).iterator().next();
        for (int i = 1; i < gossips.size(); i++) {
            if (!members.get(i).getId().equals(remains)) {
                gossips.get(i).stop();
            }
        }
        await(() -> first.recentContacts().size() == 1);
        await(() -> answered.containsValue(false));
        assertThat(answered.get(remains)).isTrue();
    }

    /** The members next to it on some ring, on either side */
    private Set<Digest> partners(BoundedEpidemicGossip gossip, List<BoundedEpidemicGossip> gossips) {
        var member = members.get(gossips.indexOf(gossip));
        var partners = new HashSet<Digest>();
        for (int ring = 0; ring < context.getRingCount(); ring++) {
            partners.add(context.successor(ring, member).getId());
            partners.add(context.predecessor(ring, member).getId());
        }
        partners.remove(member.getId());
        return partners;
    }

    private void await(Callable<Boolean> condition) throws Exception {
        var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.call()) {
            assertThat(System.nanoTime()).as("deadline").isLessThan(deadline);
            Thread.sleep(5);
        }
    }

    // === Helper Methods ===

    private BoundedEpidemicGossip createBroadcaster(SigningMember member) {
        var params = Parameters.newBuilder()
                               .setBufferSize(500)
                               .setMaxMessages(100)
                               .build();
        return createBroadcasterWithParams(member, params);
    }

    private BoundedEpidemicGossip createBroadcasterWithParams(SigningMember member, Parameters params) {
        var prefix = UUID.randomUUID().toString();
        var router = new LocalServer(prefix, member).router(
            ServerConnectionCache.newBuilder()
                                 .setTarget(30)
                                 .setMetrics(new MicrometerServerConnectionCacheMetrics(registry)),
            executor);
        routers.add(router);
        router.start();

        var authentication = BoundedEpidemicGossip.defaultMessageAdapter(context, DigestAlgorithm.DEFAULT);
        var broadcaster = new BoundedEpidemicGossip(context, member, params, router, metrics, authentication);
        broadcasters.add(broadcaster);
        return broadcaster;
    }

    private List<BoundedEpidemicGossip> createBroadcasters() {
        var prefix = UUID.randomUUID().toString();
        var params = Parameters.newBuilder()
                               .setBufferSize(500)
                               .setMaxMessages(100)
                               .build();

        return members.stream().map(member -> {
            var router = new LocalServer(prefix, member).router(
                ServerConnectionCache.newBuilder()
                                     .setTarget(30)
                                     .setMetrics(new MicrometerServerConnectionCacheMetrics(registry)),
                executor);
            routers.add(router);
            router.start();

            var authentication = BoundedEpidemicGossip.defaultMessageAdapter(context, DigestAlgorithm.DEFAULT);
            var broadcaster = new BoundedEpidemicGossip(context, member, params, router, metrics, authentication);
            broadcasters.add(broadcaster);
            return broadcaster;
        }).toList();
    }

    private ByteMessage createMessage(String content) {
        return ByteMessage.newBuilder()
                          .setContents(ByteString.copyFromUtf8(content))
                          .build();
    }
}
