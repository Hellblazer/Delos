/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.messaging.proto.ByteMessage;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three of four members order data through short epochs, the fourth never starts: every step needs all three.
 *
 * @author hal.hildebrand
 */
public class EtherealDeadMemberTest {
    private static final int   EPOCH_LENGTH = 11;
    private static final int   EPOCHS       = 4;
    private static final short NPROC        = 4;
    private static final int   RUNNING      = 3;

    @Test
    @Timeout(240)
    public void threeOfFourKeepProducingThroughEpochs() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, NPROC)
                                        .mapToObj(_ -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();
        DynamicContext<Member> context = DynamicContext.newBuilder()
                                                       .setBias(3)
                                                       .setpByz(0.1)
                                                       .setId(DigestAlgorithm.DEFAULT.getOrigin())
                                                       .build();
        context.activate(members);
        var verifiers = members.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
        var builder = Config.newBuilder().setnProc(NPROC).setNumberOfEpochs(-1).setEpochLength(EPOCH_LENGTH);
        var prefix = UUID.randomUUID().toString();

        var controllers = new ArrayList<Ethereal>();
        var gossipers = new ArrayList<ChRbcGossip>();
        var comms = new ArrayList<Router>();
        var epochs = new ArrayList<AtomicInteger>();
        var preblocks = new ArrayList<AtomicInteger>();
        var reached = new CountDownLatch(RUNNING);
        for (short pid = 0; pid < RUNNING; pid++) {
            var epoch = new AtomicInteger();
            var blocks = new AtomicInteger();
            epochs.add(epoch);
            preblocks.add(blocks);
            var com = new LocalServer(prefix, members.get(pid)).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var sequence = new AtomicInteger();
            var self = pid;
            DataSource ds = () -> ByteMessage.newBuilder()
                                             .setContents(ByteString.copyFromUtf8(
                                             self + ":" + sequence.incrementAndGet()))
                                             .build()
                                             .toByteString();
            var controller = new Ethereal(builder.setSigner((Signer) members.get(pid)).setPid(pid).build(), 1024 * 1024,
                                          ds, (_, _) -> blocks.incrementAndGet(), e -> {
                epoch.set(e);
                if (e == EPOCHS) {
                    reached.countDown();
                }
            }, "Dead member: " + pid, verifiers);
            controllers.add(controller);
            gossipers.add(new ChRbcGossip(context.getId(), (SigningMember) members.get(pid), members,
                                          controller.processor(), com, null,
                                          Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())));
        }
        try {
            controllers.forEach(Ethereal::start);
            comms.forEach(Router::start);
            gossipers.forEach(g -> g.start(Duration.ofMillis(5)));

            // An epoch opens only once the one before it has reached its last timing unit
            assertTrue(reached.await(180, TimeUnit.SECONDS), "stopped at epochs: " + epochs + " preblocks: " + preblocks);
            preblocks.forEach(count -> assertTrue(count.get() >= EPOCHS * EPOCH_LENGTH / 2,
                                                  "too few preblocks: " + preblocks));
        } finally {
            controllers.forEach(Ethereal::stop);
            gossipers.forEach(ChRbcGossip::stop);
            comms.forEach(e -> e.close(Duration.ofSeconds(0)));
        }
    }
}
