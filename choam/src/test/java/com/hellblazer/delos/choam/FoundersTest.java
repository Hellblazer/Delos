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
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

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
