/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three of four members which rest while there is nothing to order, the fourth never starts or comes late. The slowest pace is so slow
 * that it plays no part: each write is ordered because of the units that it brings about, and nothing else goes on.
 *
 * @author hal.hildebrand
 */
public class RestingCommitteeTest {
    private static final int   EPOCH_LENGTH = 11;
    private static final int   LATE         = 4; // two more epochs and one that comes finds the first closed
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

    private       DynamicContext<Member> context;
    private final List<Ethereal>      controllers = new ArrayList<>();
    private final List<ChRbcGossip>   gossipers   = new ArrayList<>();
    private final List<Router>        comms       = new ArrayList<>();
    private final List<Waiting>       sources     = new ArrayList<>();
    private final List<List<String>>  ordered     = new ArrayList<>();
    private final List<AtomicInteger> epochs      = new ArrayList<>(); // the newest that each has opened
    private final AtomicInteger       preblocks   = new AtomicInteger();

    @BeforeEach
    public void before() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        List<Member> members = IntStream.range(0, NPROC)
                                        .mapToObj(_ -> stereotomy.newIdentifier())
                                        .map(ControlledIdentifierMember::new)
                                        .map(e -> (Member) e)
                                        .toList();
        context = DynamicContext.newBuilder()
                                                       .setBias(3)
                                                       .setpByz(0.1)
                                                       .setId(DigestAlgorithm.DEFAULT.getOrigin())
                                                       .build();
        context.activate(members);
        var verifiers = members.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
        var builder = Config.newBuilder().setnProc(NPROC).setNumberOfEpochs(-1).setEpochLength(EPOCH_LENGTH)
                            .setSlowestPace(Duration.ofMinutes(1));
        var prefix = UUID.randomUUID().toString();
        for (short pid = 0; pid < NPROC; pid++) {
            var com = new LocalServer(prefix, members.get(pid)).router(ServerConnectionCache.newBuilder());
            comms.add(com);
            var source = new Waiting();
            sources.add(source);
            var mine = new CopyOnWriteArrayList<String>();
            ordered.add(mine);
            var newest = new AtomicInteger();
            epochs.add(newest);
            var controller = new Ethereal(builder.setSigner((Signer) members.get(pid)).setPid(pid).build(), 1024 * 1024,
                                          source, (data, _) -> {
                preblocks.incrementAndGet();
                data.stream().filter(d -> !d.isEmpty()).map(ByteString::toStringUtf8).forEach(mine::add);
            }, e -> newest.accumulateAndGet(e, Math::max), "Resting: " + pid, verifiers);
            controllers.add(controller);
            gossipers.add(new ChRbcGossip(context.getId(), (SigningMember) members.get(pid), members,
                                          controller.processor(), com, null,
                                          Executors.newScheduledThreadPool(1, Thread.ofVirtual().factory())));
        }
    }

    @AfterEach
    public void after() {
        controllers.forEach(Ethereal::stop);
        gossipers.forEach(ChRbcGossip::stop);
        comms.forEach(e -> e.close(Duration.ofSeconds(0)));
    }

    private void start(int pid) {
        controllers.get(pid).start();
        comms.get(pid).start();
        gossipers.get(pid).start(Duration.ofMillis(5));
    }

    @Test
    @Timeout(240)
    public void everyWriteIsOrderedAndThenAllIsQuiet() throws Exception {
        IntStream.range(0, RUNNING).forEach(this::start);
        for (var i = 0; i < WRITES; i++) {
            var write = "write " + i;
            // now and then two at once, and one while the last is on its way
            sources.get(i % RUNNING).offer(write);
            if (i % 5 != 0) {
                assertTrue(
                Utils.waitForCondition(20_000, 5, () -> running().allMatch(o -> o.contains(write))),
                write + " is not ordered: " + ordered);
            }
        }
        assertTrue(Utils.waitForCondition(20_000, 5, () -> running().allMatch(o -> o.size() == WRITES)));
        assertEquals(ordered.get(0), ordered.get(1));
        assertEquals(ordered.get(0), ordered.get(2));

        // what the last write brought about comes to an end
        var before = new AtomicInteger(-1);
        assertTrue(Utils.waitForCondition(10_000, 500, () -> before.getAndSet(preblocks.get()) == preblocks.get()),
                   "goes on with nothing to order");
        Thread.sleep(1_000);
        assertEquals(before.get(), preblocks.get(), "goes on with nothing to order");
    }

    /**
     * The committee cannot go on without the last member, which comes when the others are some epochs on. It may not enter
     * the newest epoch before it has ordered the first, see {@link Creator#resume}, and the others are at rest
     */
    @Test
    @Timeout(240)
    public void oneThatComesLateIsWaitedFor() throws Exception {
        var creator = (Logger) LoggerFactory.getLogger(Creator.class);
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        creator.addAppender(logged);
        try {
            IntStream.range(0, RUNNING).forEach(this::start);
            var writes = 0;
            for (; epochs.get(1).get() < LATE; writes++) {
                var write = "write " + writes;
                sources.get(writes % RUNNING).offer(write);
                assertTrue(Utils.waitForCondition(20_000, 5, () -> running().allMatch(o -> o.contains(write))), write);
            }
            gossipers.getFirst().stop();
            controllers.getFirst().stop();
            comms.getFirst().close(Duration.ZERO);

            // it is told of all but the first epoch, and so has ordered nothing when it sees the newest
            var late = controllers.getLast();
            late.start();
            assertTrue(Utils.waitForCondition(20_000, 5, () -> {
                for (var other : controllers.subList(1, RUNNING)) {
                    var told = other.processor().gossip(late.processor().gossip(context.getId()));
                    var later = told.toBuilder().clearMissings();
                    told.getMissingsList().stream().filter(m -> m.getEpoch() > 0).forEach(later::addMissings);
                    other.processor().updateFrom(late.processor().update(later.build()));
                }
                return hadToWait(logged);
            }), "setup: the late one did not have to wait");
            start(NPROC - 1);
            for (var i = 0; i < 10; i++, writes++) {
                var write = "write " + writes;
                // the late one has nothing to say until it is where the others are, as what it says in an epoch that the
                // others have ended is not ordered
                sources.get(i < 5 ? 1 + i % 2 : NPROC - 1).offer(write);
                assertTrue(
                Utils.waitForCondition(20_000, 5, () -> ordered.stream().skip(1).allMatch(o -> o.contains(write))),
                write + " is not ordered");
            }
            assertEquals(ordered.get(1), ordered.get(2));
            assertEquals(ordered.get(1), ordered.get(3), "the late one has not ordered the same");
        } finally {
            creator.detachAppender(logged);
        }
    }

    private static boolean hadToWait(ListAppender<ILoggingEvent> logged) {
        return List.of(logged.list.toArray(ILoggingEvent[]::new))
                   .stream()
                   .anyMatch(e -> e.getFormattedMessage().startsWith("Waiting to enter epoch: " + LATE));
    }

    private Stream<List<String>> running() {
        return ordered.stream().limit(RUNNING);
    }
}
