/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.StringValue;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.comm.Concierge;
import com.hellblazer.delos.choam.comm.Terminal;
import com.hellblazer.delos.choam.comm.TerminalClient;
import com.hellblazer.delos.choam.comm.TerminalServer;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.choam.proto.Initial;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.ConciergeService;
import com.hellblazer.delos.choam.support.GenesisFormation;
import com.hellblazer.delos.choam.support.HashedCertifiedBlock;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.MessageAdapter;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.messaging.proto.AgedMessageOrBuilder;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Members that form a chain. Each of them makes the transactions of the genesis block for itself, as separate processes
 * do.
 *
 * @author hal.hildebrand
 */
public class FoundersTest {
    private static final int             CARDINALITY = 5;
    private static final int             DEADLINE_MS = 60_000;
    private static final DigestAlgorithm ALGO        = DigestAlgorithm.DEFAULT;

    private final List<Router>          routers  = new ArrayList<>();
    private final List<CHOAM>           founders = new ArrayList<>();
    private       List<SigningMember>   members;
    private       StaticContext<Member> context;
    private       ExecutorService       executor;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        members = IntStream.range(0, CARDINALITY)
                           .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(stereotomy.newIdentifier()))
                           .toList();
        context = new StaticContext<>(ALGO.getOrigin(), 0.2, new ArrayList<Member>(members), 3);
    }

    @AfterEach
    public void after() {
        founders.forEach(CHOAM::stop);
        routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        executor.shutdownNow();
    }

    @Test
    public void agreeOnGenesisAndTheBlockAfterIt() {
        start(_ -> CHOAM.toGenesisData(List.of(StringValue.of("schema"), StringValue.of("data"))));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> founders.stream().allMatch(f -> hash(f, 1) != null)),
                   () -> founders.stream().map(CHOAM::logState).toList().toString());
        for (int height : new int[] { 0, 1 }) {
            assertEquals(1, founders.stream().map(f -> hash(f, height)).distinct().count(), "height: " + height);
        }
    }

    /** A member that is not among those that certify genesis, and takes the block from whoever sends it */
    @Test
    public void memberRefusesGenesisWithOtherTransactions() {
        start(_ -> CHOAM.toGenesisData(List.of(StringValue.of("data"))));
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> founders.stream().allMatch(f -> hash(f, 0) != null)),
                   () -> founders.stream().map(CHOAM::logState).toList().toString());
        var genesis = founders.getFirst().getBlockStore().getCertifiedBlock(ULong.valueOf(0));
        after();
        routers.clear();
        founders.clear();

        executor = Executors.newVirtualThreadPerTaskExecutor();
        var outsider = IntStream.range(0, CARDINALITY)
                                .filter(i -> !Committee.viewFor(ALGO.getOrigin(), context).isMember(members.get(i)))
                                .findFirst()
                                .orElseThrow();
        var prefix = UUID.randomUUID().toString();
        add(prefix, outsider, _ -> List.of());
        routers.getFirst().start();
        // The others answer that they have no chain, or the outsider would wait for one and form no committee
        var answers = mock(Concierge.class);
        when(answers.sync(any(), any())).thenReturn(Initial.getDefaultInstance());
        var others = IntStream.range(0, CARDINALITY).filter(i -> i != outsider).mapToObj(i -> {
            var router = new LocalServer(prefix, members.get(i)).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                                        executor);
            router.create(members.get(i), context.getId(), answers, ConciergeService.class.getCanonicalName(),
                          r -> new TerminalServer(router.getClientIdentityProvider(), null, r),
                          TerminalClient.getCreate(null), Terminal.getLocalLoopback(members.get(i), answers));
            routers.add(router);
            return router;
        }).toList();
        var sender = members.get(outsider == 0 ? 1 : 0);
        others.stream().skip(1).forEach(Router::start);
        var router = others.getFirst();
        var sent = new CopyOnWriteArrayList<CertifiedBlock>();
        var gossip = new BoundedEpidemicGossip(context, sender, Parameters.newBuilder().getCombine(), router,
                                               null, new MessageAdapter(_ -> true, any -> ALGO.digest(any),
                                                                        _ -> List.of(), (_, any) -> any,
                                                                        AgedMessageOrBuilder::getContent));
        gossip.register(_ -> sent.forEach(gossip::publish));
        router.start();
        var member = founders.getFirst();
        member.start();
        assertTrue(Utils.waitForCondition(DEADLINE_MS, 5,
                                          () -> member.committeeState().getCommittee() instanceof GenesisFormation));
        var transactions = genesis.toBuilder();
        transactions.getBlockBuilder()
                    .getGenesisBuilder()
                    .clearInitialize()
                    .addAllInitialize(CHOAM.toGenesisData(List.of(StringValue.of("forged"))));
        var foundation = genesis.toBuilder();
        foundation.getBlockBuilder()
                  .getGenesisBuilder()
                  .setFoundation(FoundationSeal.newBuilder().setSignature(Sig.newBuilder().setCode(1)));
        sent.addAll(List.of(transactions.build(), foundation.build()));
        gossip.start(Duration.ofMillis(5));
        try {
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> gossip.recentContacts().size() > 0));
            var round = gossip.getRound();
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> gossip.getRound() > round + 20));
            assertNull(hash(member, 0));
            sent.add(genesis);
            assertTrue(Utils.waitForCondition(DEADLINE_MS, 5, () -> hash(member, 0) != null), member.logState());
        } finally {
            gossip.stop();
        }
        assertEquals(new HashedCertifiedBlock(ALGO, genesis).hash, hash(member, 0));
    }

    @Test
    public void genesisTransactionsDependOnTheirContentOnly() {
        var messages = List.of(StringValue.of("a"), StringValue.of("b"), StringValue.of("a"));
        var transactions = CHOAM.toGenesisData(messages);
        assertEquals(transactions, CHOAM.toGenesisData(messages));
        assertEquals(3, transactions.stream().map(t -> CHOAM.hashOf(t, ALGO)).distinct().count());
        for (var algorithm : SignatureAlgorithm.values()) {
            var signature = CHOAM.toGenesisData(messages, ALGO, algorithm).getFirst().getSignature();
            assertEquals(algorithm.signatureCode(), signature.getCode());
            assertEquals(algorithm.signatureLength(), signature.getSignatures(0).size());
        }
    }

    private static Digest hash(CHOAM founder, long height) {
        return founder.getBlockStore().hash(ULong.valueOf(height));
    }

    /** @param genesisData the transactions that a founder makes, by its index */
    private void start(IntFunction<List<Transaction>> genesisData) {
        var prefix = UUID.randomUUID().toString();
        IntStream.range(0, CARDINALITY).forEach(i -> add(prefix, i, genesisData));
        routers.forEach(Router::start);
        founders.forEach(CHOAM::start);
    }

    private void add(String prefix, int founder, IntFunction<List<Transaction>> genesisData) {
        var member = members.get(founder);
        var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(30), executor);
        routers.add(router);
        var params = Parameters.newBuilder()
                               .setGenerateGenesis(true)
                               .setGenesisViewId(ALGO.getOrigin())
                               .setGossipDuration(Duration.ofMillis(10))
                               .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                         .setGossipDuration(Duration.ofMillis(10))
                                                                         .build());
        params.getProducer().ethereal().setSigner(member);
        founders.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                             .setMember(member)
                                                             .setContext(context)
                                                             .setCommunications(router)
                                                             .setGenesisData(_ -> genesisData.apply(founder))
                                                             .setProcessor(RuntimeParameters.NOOP_PROCESSOR)
                                                             .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                             .build())));
    }
}
