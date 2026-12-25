/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.protobuf.Empty;
import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.BlockProducer;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.comm.TerminalClient;
import com.hellblazer.delos.choam.comm.TerminalServer;
import com.hellblazer.delos.choam.proto.*;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.choam.support.ImmutablePendingViews;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.proto.PubKey;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;

import java.security.KeyPair;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.hellblazer.delos.cryptography.QualifiedBase64.bs;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author hal.hildebrand
 */
public class GenesisAssemblyTest {
    static {
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            LoggerFactory.getLogger(GenesisAssemblyTest.class).error("Error on thread: {}", t.getName(), e);
        });
    }

    private Predicate<GenesisAssembly> before = _ -> true; // for the first founder, before any starts

    private Predicate<List<GenesisAssembly>> after = _ -> true;

    private Duration late = Duration.ZERO; // the first founder starts so much later than the others

    @Test
    public void everyFounderPublishesTheSame() throws Exception {
        var messages = List.of(StringValue.of("schema"), StringValue.of("data"));
        after = founders -> founders.stream().allMatch(GenesisAssembly::hasCertified)
        && founders.stream().noneMatch(GenesisAssembly::giveUp);
        // each makes the transactions for itself, as separate processes do
        var published = form(_ -> CHOAM.toGenesisData(messages), (_, block) -> block, p -> p.size() == 4);
        assertEquals(4, published.size());
        assertEquals(1, new HashSet<>(published.values()).size(), published.toString());
    }

    /** It forms another one then, and must have no part in this one */
    @Test
    public void aFounderThatHasGivenItUpDoesNotCertifyIt() throws Exception {
        var certifying = ConcurrentHashMap.<Digest>newKeySet();
        var since = new AtomicLong();
        before = GenesisAssembly::giveUp;
        after = founders -> founders.stream().filter(GenesisAssembly::hasCertified).count() == 3;
        assertEquals(Map.of(), form(m -> {
            certifying.add(m.getId());
            since.set(System.nanoTime());
            return CHOAM.toGenesisData(List.of(StringValue.of("data")));
        }, (_, block) -> block, p -> !p.isEmpty()
        || certifying.size() >= 3 && System.nanoTime() - since.get() > TimeUnit.SECONDS.toNanos(3)));
    }

    /** The others would be several epochs on by then, and hold neither the first ones nor the joins in them */
    @Test
    public void aFounderMayStartLate() throws Exception {
        late = Duration.ofSeconds(20);
        assertEquals(4, form(_ -> CHOAM.toGenesisData(List.of(StringValue.of("data"))), (_, block) -> block,
                             p -> p.size() == 4).size());
    }

    @Test
    public void foundersWithOtherDataPublishNone() throws Exception {
        var odd = new AtomicBoolean(true);
        assertPublishNone(_ -> CHOAM.toGenesisData(List.of(StringValue.of(odd.getAndSet(false) ? "other" : "data"))),
                          (_, block) -> block);
    }

    /** The header that the other build makes names something else */
    @Test
    public void foundersOfTwoBuildsPublishNone() throws Exception {
        var earlier = new AtomicInteger(2);
        assertPublishNone(_ -> CHOAM.toGenesisData(List.of(StringValue.of("data"))), (_, block) -> {
            if (earlier.getAndDecrement() <= 0) {
                return block;
            }
            var former = block.toBuilder();
            former.getHeaderBuilder()
                  .setBodyHash(DigestAlgorithm.DEFAULT.digest(block.getGenesis().getInitialView().toByteString())
                                                      .toDigeste());
            return former.build();
        });
    }

    /** No chain comes of it, and each of the founders tells its operator why */
    private void assertPublishNone(Function<Member, List<Transaction>> genesisData,
                                   BiFunction<Member, Block, Block> build) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(GenesisAssembly.class);
        var told = ConcurrentHashMap.<String>newKeySet();
        var appender = new AppenderBase<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getMessage().contains("certifies another genesis than")) {
                    told.add(event.getArgumentArray()[event.getArgumentArray().length - 1].toString());
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            var published = form(genesisData, build, p -> !p.isEmpty() || told.size() == 4);
            assertEquals(Map.of(), published);
            assertEquals(4, told.size());
        } finally {
            logger.detachAppender(appender);
        }
    }

    /**
     * @param genesisData the transactions that a founder makes. Called once by each
     * @param build       what the build of a founder makes of its block. Called once by each
     * @param until       ends the formation, given the blocks published
     * @return the hash of the block that each founder has published
     */
    private Map<Digest, Digest> form(Function<Member, List<Transaction>> genesisData,
                                     BiFunction<Member, Block, Block> build,
                                     Predicate<Map<Digest, Digest>> until) throws Exception {
        var published = new ConcurrentHashMap<Digest, Digest>();
        Digest viewId = DigestAlgorithm.DEFAULT.getOrigin().prefix(2);
        int cardinality = 5;
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);

        List<Member> members = IntStream.range(0, cardinality)
                                        .mapToObj(i -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();
        var base = new StaticContext<>(viewId, 0.2, members, 3);
        var committee = Committee.viewFor(viewId, base);

        Parameters.Builder params = Parameters.newBuilder()
                                              .setGenesisViewId(DigestAlgorithm.DEFAULT.getLast())
                                              .setGenerateGenesis(true)
                                              .setProducer(ProducerParameters.newBuilder()
                                                                             .setGossipDuration(Duration.ofMillis(100))
                                                                             .build())
                                              .setGossipDuration(Duration.ofMillis(10));

        Map<Member, GenesisAssembly> genii = new HashMap<>();

        Map<Member, Concierge> servers = members.stream().collect(Collectors.toMap(m -> m, m -> mock(Concierge.class)));

        servers.forEach((m, s) -> {
            when(s.join(any(SignedViewMember.class), any(Digest.class))).then((Answer<Empty>) invocation -> {
                KeyPair keyPair = params.getViewSigAlgorithm().generateKeyPair();
                final PubKey consensus = bs(keyPair.getPublic());
                return Empty.getDefaultInstance();
            });
        });

        final var prefix = UUID.randomUUID().toString();
        Map<Member, Router> communications = members.stream()
                                                    .collect(Collectors.toMap(m -> m,
                                                                              m -> new LocalServer(prefix, m).router(
                                                                              ServerConnectionCache.newBuilder())));
        var comms = members.stream()
                           .collect(Collectors.toMap(m -> m, m -> communications.get(m)
                                                                                .create(m, base.getId(), servers.get(m),
                                                                                        servers.get(m)
                                                                                               .getClass()
                                                                                               .getCanonicalName(),
                                                                                        r -> new TerminalServer(
                                                                                        communications.get(m)
                                                                                                      .getClientIdentityProvider(),
                                                                                        null, r),
                                                                                        TerminalClient.getCreate(null),
                                                                                        Terminal.getLocalLoopback(
                                                                                        (SigningMember) m,
                                                                                        servers.get(m)))));
        committee.getAllMembers().forEach(m -> {
            SigningMember sm = (SigningMember) m;
            Router router = communications.get(m);
            params.getProducer().ethereal().setSigner(sm);
            var built = params.build(
            Parameters.RuntimeParameters.newBuilder().setContext(base).setMember(sm).setCommunications(router).setProcessor(Parameters.RuntimeParameters.NOOP_PROCESSOR).setRestorer(Parameters.RuntimeParameters.NOOP_RESTORER).build());
            BlockProducer reconfigure = new BlockProducer() {

                @Override
                public Block checkpoint() {
                    return null;
                }

                @Override
                public Block genesis(Map<Digest, Join> joining, Digest nextViewId, HashedBlock previous) {
                    return build.apply(m, CHOAM.genesis(viewId, joining, previous, previous, built, previous,
                                                        genesisData.apply(m)));
                }

                @Override
                public void onFailure() {
                    // do nothing
                }

                @Override
                public Block produce(ULong height, Digest prev, Assemble assemble, HashedBlock checkpoint) {
                    return null;
                }

                @Override
                public Block produce(ULong height, Digest prev, Executions executions, HashedBlock checkpoint) {
                    return null;
                }

                @Override
                public void publish(Digest hash, CertifiedBlock cb, boolean beacon) {
                    published.put(m.getId(), HashedBlock.hash(cb.getBlock(), DigestAlgorithm.DEFAULT));
                }

                @Override
                public Block reconfigure(Map<Digest, Join> joining, Digest nextViewId, HashedBlock previous,
                                         HashedBlock checkpoint) {
                    return null;
                }
            };
            var immutablePending = ImmutablePendingViews.EMPTY.add(base.getId(), base);
            var pending = new PendingViews(immutablePending);
            var view = new GenesisContext(committee, () -> pending, built, sm, reconfigure);

            KeyPair keyPair = params.getViewSigAlgorithm().generateKeyPair();
            final PubKey consensus = bs(keyPair.getPublic());
            var vm = ViewMember.newBuilder()
                               .setId(m.getId().toDigeste())
                               .setView(params.getGenesisViewId().toDigeste())
                               .setConsensusKey(consensus)
                               .setSignature(((Signer) m).sign(consensus.toByteString()).toSig())
                               .build();
            var svm = SignedViewMember.newBuilder()
                                      .setVm(vm)
                                      .setSignature(((SigningMember) m).sign(vm.toByteString()).toSig())
                                      .build();
            genii.put(m, new GenesisAssembly(view, comms.get(m), svm, m.getId().toString(),
                                             Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())));
        });

        try {
            communications.values().forEach(Router::start);
            var founders = List.copyOf(genii.values());
            assertTrue(before.test(founders.getFirst()));
            founders.subList(1, founders.size()).forEach(GenesisAssembly::start);
            Thread.sleep(late.toMillis());
            founders.getFirst().start();
            assertTrue(Utils.waitForCondition(60_000, 5, () -> until.test(published)), "published: " + published);
            assertTrue(after.test(founders));
        } finally {
            communications.values().forEach(r -> r.close(Duration.ofSeconds(0)));
            genii.values().forEach(GenesisAssembly::stop);
        }
        return Map.copyOf(published);
    }
}
