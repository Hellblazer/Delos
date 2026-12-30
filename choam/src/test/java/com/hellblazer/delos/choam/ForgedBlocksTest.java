/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam;

import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.CertifiedBlock;
import com.hellblazer.delos.choam.proto.Certification;
import com.hellblazer.delos.choam.proto.Executions;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.context.StaticContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip.Verdict;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.test.proto.ByteMessage;
import com.hellblazer.delos.utils.Utils;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A member of a running group gossips blocks that it has made up
 *
 * @author hal.hildebrand
 */
public class ForgedBlocksTest {
    private static final DigestAlgorithm ALGO        = DigestAlgorithm.DEFAULT;
    private static final int             CARDINALITY = 4;
    private static final String          FORGED      = "forged";

    private List<CHOAM>     choams;
    private List<Router>    routers;
    private ExecutorService executor;

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var origin = ALGO.getOrigin();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(ALGO), entropy);
        List<SigningMember> members = IntStream.range(0, CARDINALITY)
                                               .mapToObj(_ -> (SigningMember) new ControlledIdentifierMember(
                                               stereotomy.newIdentifier()))
                                               .toList();
        var context = new StaticContext<>(origin, 0.2, members, 3);
        // The view does not change: of a block of the next one, a member that is still in this one cannot tell
        var params = Parameters.newBuilder()
                               .setGossipDuration(Duration.ofMillis(5))
                               .setProducer(ProducerParameters.newBuilder()
                                                              .setGossipDuration(Duration.ofMillis(5))
                                                              .setBatchInterval(Duration.ofMillis(15))
                                                              .setEthereal(Config.newBuilder()
                                                                                 .setNumberOfEpochs(100_000)
                                                                                 .setEpochLength(33))
                                                              .build())
                               .setCheckpointBlockDelta(100_000);
        params.setFoundWithoutStore(true)
              .setFounding(Founders.among(context, params.settings(_ -> List.of()), origin.prefix(entropy.nextLong())));
        var prefix = UUID.randomUUID().toString();
        routers = members.stream()
                         .map(m -> (Router) new LocalServer(prefix, m).router(
                         ServerConnectionCache.newBuilder().setTarget(CARDINALITY), executor))
                         .toList();
        choams = IntStream.range(0, CARDINALITY).mapToObj(i -> {
            params.getProducer().ethereal().setSigner(members.get(i));
            return new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                           .setMember(members.get(i))
                                                           .setCommunications(routers.get(i))
                                                           .setProcessor((_, _, _, f) -> {
                                                               if (f != null) {
                                                                   f.completeAsync(() -> null, executor);
                                                               }
                                                           })
                                                           .setRestorer(RuntimeParameters.NOOP_RESTORER)
                                                           .setContext(context)
                                                           .build()));
        }).toList();
    }

    @AfterEach
    public void after() {
        if (choams != null) {
            choams.forEach(CHOAM::stop);
        }
        if (routers != null) {
            routers.forEach(r -> r.close(Duration.ofSeconds(0)));
        }
        if (executor != null) {
            executor.shutdown();
        }
    }

    private void start() {
        routers.forEach(Router::start);
        choams.forEach(CHOAM::start);
        assertTrue(Utils.waitForCondition(60_000, 100, () -> choams.stream().allMatch(CHOAM::active)),
                   "committee did not become active");
    }

    private void submit(CHOAM member, String content) throws Exception {
        member.getSession()
              .submit(ByteMessage.newBuilder().setContents(ByteString.copyFromUtf8(content)).build(),
                      Duration.ofSeconds(20))
              .get(30, TimeUnit.SECONDS);
    }

    /** @return a block with the body that its header names, that follows the head of the member */
    private static CertifiedBlock forge(CHOAM member, long height, long view, int nonce, List<Certification> certifications) {
        var head = member.blockChainState().getHead();
        var body = Executions.newBuilder()
                             .addExecutions(Transaction.newBuilder()
                                                       .setNonce(nonce)
                                                       .setContent(ByteString.copyFromUtf8(FORGED)))
                             .build();
        var header = HashedBlock.buildHeader(ALGO, body, head.hash, ULong.valueOf(height), ULong.MIN, ALGO.getOrigin(),
                                             ULong.valueOf(view), member.blockChainState().getView().hash);
        return CertifiedBlock.newBuilder()
                             .setBlock(Block.newBuilder().setHeader(header).setExecutions(body))
                             .addAllCertifications(certifications)
                             .build();
    }

    private static boolean isForged(ByteString content) {
        try {
            var block = CertifiedBlock.parseFrom(content).getBlock();
            return block.hasExecutions() && block.getExecutions()
                                                 .getExecutionsList()
                                                 .stream()
                                                 .anyMatch(t -> t.getContent().toStringUtf8().equals(FORGED));
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void onlyWhatTheCommitteeCertifiesIsGenuine() throws Exception {
        start();
        var member = choams.getFirst();
        submit(member, "one");
        var state = member.blockChainState();
        var head = state.getHead().certifiedBlock;
        var height = state.getHead().height().longValue();
        var view = state.getView().height().longValue();
        var signatures = head.getCertificationsList();

        assertEquals(Verdict.GENUINE, member.judge(head));
        assertEquals(Verdict.GENUINE, member.judge(state.getGenesis().certifiedBlock));
        assertEquals(Verdict.FALSE, member.judge(forge(member, height, view, 1, signatures)), "another at the head");
        assertEquals(Verdict.FALSE, member.judge(forge(member, 0, 0, 1, signatures)), "another genesis");
        assertEquals(Verdict.FALSE, member.judge(forge(member, height + 1, view, 1, List.of())), "not certified");
        assertEquals(Verdict.FALSE, member.judge(forge(member, height + 1, view, 1, signatures)),
                     "with the signatures of another");
        assertEquals(Verdict.FALSE, member.judge(forge(member, height + 1, height + 1, 1, signatures)),
                     "in the view that it would begin");
        assertEquals(Verdict.UNKNOWN, member.judge(forge(member, height + 9, height + 5, 1, signatures)),
                     "of a later view");
    }

    /** Else one block could be made into any number of others, each as genuine */
    @Test
    public void aGenuineBlockHasNoMadeUpCertifications() throws Exception {
        start();
        var member = choams.getFirst();
        submit(member, "one");
        var head = member.blockChainState().getHead().certifiedBlock;
        var genesis = member.blockChainState().getGenesis().certifiedBlock;
        var made = Certification.newBuilder()
                                .setId(ALGO.getLast().toDigeste())
                                .setSignature(head.getCertifications(0).getSignature())
                                .build();

        var more = head.toBuilder();
        while (more.getCertificationsCount() <= CARDINALITY) {
            more.addCertifications(made);
        }
        assertEquals(Verdict.FALSE, member.judge(more.build()), "more than the committee can give");
        assertEquals(Verdict.FALSE, member.judge(head.toBuilder().clearCertifications().addCertifications(made).build()),
                     "of the head, with a made up one alone");
        assertEquals(Verdict.UNKNOWN, member.judge(genesis.toBuilder().clearCertifications().addCertifications(made).build()),
                     "of the block that began the view, with a made up one alone");
        assertEquals(Verdict.UNKNOWN, member.judge(genesis.toBuilder().clearCertifications().build()),
                     "of the block that began the view, with none");
        var reversed = genesis.toBuilder().clearCertifications();
        genesis.getCertificationsList().reversed().forEach(reversed::addCertifications);
        assertEquals(Verdict.GENUINE, member.judge(reversed.build()), "in another order");

        var large = made.toBuilder().setSignature(Sig.newBuilder().addSignatures(ByteString.copyFrom(new byte[4096])));
        var any = CHOAM.gossipAdapter(ALGO, _ -> Verdict.GENUINE).verifier();
        assertEquals(Verdict.GENUINE, any.apply(head.toByteString()));
        assertEquals(Verdict.FALSE, any.apply(head.toBuilder().addCertifications(large).build().toByteString()),
                     "with one that is too large");
    }

    /** Before a member is in a view it can only tell which block is the genesis */
    @Test
    public void nothingIsKnownBeforeTheStart() {
        var member = choams.getFirst();
        var block = CertifiedBlock.newBuilder()
                                  .setBlock(Block.newBuilder()
                                                 .setHeader(HashedBlock.buildHeader(ALGO, Executions.getDefaultInstance(),
                                                                                    ALGO.getOrigin(), ULong.valueOf(1),
                                                                                    ULong.MIN, ALGO.getOrigin(),
                                                                                    ULong.MIN, ALGO.getOrigin())))
                                  .build();
        assertEquals(Verdict.UNKNOWN, member.judge(block));
    }

    /** For the heights that the others need next. They would crowd out the genuine blocks where these wait */
    @Test
    public void aFloodOfForgedBlocksReachesNoOne() throws Exception {
        start();
        var liar = choams.getLast();
        var correct = choams.subList(0, CARDINALITY - 1);
        var delivered = new AtomicInteger();
        var genuine = new AtomicInteger();
        correct.forEach(c -> c.combine.registerHandler((_, messages) -> messages.forEach(
        m -> (isForged(m.content()) ? delivered : genuine).incrementAndGet())));
        var flooding = new AtomicBoolean(true);
        var forged = new AtomicInteger();
        var flood = Thread.ofVirtual().start(() -> {
            while (flooding.get()) {
                var state = liar.blockChainState();
                var height = state.getHead().height().longValue();
                var view = state.getView().height().longValue();
                var signatures = state.getHead().certifiedBlock.getCertificationsList();
                for (int i = 0; i < 10; i++) {
                    liar.combine.publish(forge(liar, height + 1 + i % 5, view, forged.incrementAndGet(), signatures));
                }
                Utils.waitForCondition(10, 10, () -> !flooding.get());
            }
        });
        try {
            for (int i = 0; i < 50; i++) {
                submit(correct.get(i % correct.size()), "tx " + i);
            }
        } finally {
            flooding.set(false);
            flood.join();
        }
        assertTrue(forged.get() > 100, "forged: " + forged);
        assertTrue(genuine.get() > 0, "genuine: " + genuine);
        assertEquals(0, delivered.get(), "delivered of: " + forged);
    }
}
