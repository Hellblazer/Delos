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
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three of four members which rest while there is nothing to order, the fourth never starts. The slowest pace is so slow
 * that it plays no part: each write is ordered because of the units that it brings about, and nothing else goes on.
 *
 * @author hal.hildebrand
 */
public class RestingCommitteeTest {
    private static final int   EPOCH_LENGTH = 11;
    private static final short NPROC        = 4;
    private static final int   RUNNING      = 3;
    private static final int   WRITES       = 30;

    /** What a member has to say, and has not said */
    private static class Waiting implements DataSource {
        private final Queue<ByteString> writes = new ConcurrentLinkedQueue<>();
        private volatile Runnable       wake;

        @Override
        public ByteString getData() {
            var next = writes.poll();
            return next == null ? ByteString.EMPTY : next;
        }

        @Override
        public boolean hasData() {
            return !writes.isEmpty();
        }

        @Override
        public void whenFilled(Runnable wake) {
            this.wake = wake;
        }

        void offer(String write) {
            writes.add(ByteString.copyFromUtf8(write));
            wake.run();
        }
    }

    @Test
    @Timeout(240)
    public void everyWriteIsOrderedAndThenAllIsQuiet() throws Exception {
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
        var builder = Config.newBuilder().setnProc(NPROC).setNumberOfEpochs(-1).setEpochLength(EPOCH_LENGTH)
                            .setSlowestPace(Duration.ofMinutes(1));
        var prefix = UUID.randomUUID().toString();

        var controllers = new ArrayList<Ethereal>();
        var gossipers = new ArrayList<ChRbcGossip>();
        var comms = new ArrayList<Router>();
        var sources = new ArrayList<Waiting>();
        var ordered = new ArrayList<List<String>>();
        var preblocks = new AtomicInteger();
        for (short pid = 0; pid < RUNNING; pid++) {
            var com = new LocalServer(prefix, members.get(pid)).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var source = new Waiting();
            sources.add(source);
            var mine = new CopyOnWriteArrayList<String>();
            ordered.add(mine);
            var controller = new Ethereal(builder.setSigner((Signer) members.get(pid)).setPid(pid).build(), 1024 * 1024,
                                          source, (data, _) -> {
                preblocks.incrementAndGet();
                data.stream().filter(d -> !d.isEmpty()).map(ByteString::toStringUtf8).forEach(mine::add);
            }, _ -> {
            }, "Resting: " + pid, verifiers);
            controllers.add(controller);
            gossipers.add(new ChRbcGossip(context.getId(), (SigningMember) members.get(pid), members,
                                          controller.processor(), com, null,
                                          Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())));
        }
        try {
            controllers.forEach(Ethereal::start);
            comms.forEach(Router::start);
            gossipers.forEach(g -> g.start(Duration.ofMillis(5)));

            for (var i = 0; i < WRITES; i++) {
                var write = "write " + i;
                // now and then two at once, and one while the last is on its way
                sources.get(i % RUNNING).offer(write);
                if (i % 5 != 0) {
                    assertTrue(Utils.waitForCondition(20_000, 5,
                                                      () -> ordered.stream().allMatch(o -> o.contains(write))),
                               write + " is not ordered: " + ordered);
                }
            }
            assertTrue(Utils.waitForCondition(20_000, 5, () -> ordered.stream().allMatch(o -> o.size() == WRITES)));
            assertEquals(ordered.get(0), ordered.get(1));
            assertEquals(ordered.get(0), ordered.get(2));

            // what the last write brought about comes to an end
            var before = new AtomicInteger(-1);
            assertTrue(Utils.waitForCondition(10_000, 500, () -> before.getAndSet(preblocks.get()) == preblocks.get()),
                       "goes on with nothing to order");
            Thread.sleep(1_000);
            assertEquals(before.get(), preblocks.get(), "goes on with nothing to order");
        } finally {
            controllers.forEach(Ethereal::stop);
            gossipers.forEach(ChRbcGossip::stop);
            comms.forEach(e -> e.close(Duration.ofSeconds(0)));
        }
    }
}
