/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.memberships.ChRbcGossip;
import com.hellblazer.delos.ethereal.proto.Gossip;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Members which stop and start again go on with the consensus they were in, and none contradicts what it had sent.
 *
 * @author hal.hildebrand
 */
public class EtherealRestartTest {
    private static final int    EPOCH_LENGTH = 11;
    private static final short  NPROC        = 4;
    private static final Digest CONTEXT      = DigestAlgorithm.DEFAULT.getOrigin();

    private static List<Member> members;
    private static Verifier[]   verifiers;

    private final AtomicInteger sequence = new AtomicInteger();
    @TempDir
    private       Path          dir;

    @BeforeAll
    public static void members() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 6, 6 });
        var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
        members = IntStream.range(0, NPROC)
                           .mapToObj(_ -> stereotomy.newIdentifier())
                           .map(ControlledIdentifierMember::new)
                           .map(e -> (Member) e)
                           .toList();
        verifiers = members.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, what);
            Thread.sleep(5);
        }
    }

    /** The log has one unit of its member for each height, and its votes at each height are for one unit */
    private static void assertNoContradiction(List<LogEntry> entries, short pid) {
        var units = new HashMap<Long, Digest>();
        var prevotes = new HashMap<Long, Digest>();
        var commits = new HashMap<Long, Digest>();
        for (var e : entries) {
            switch (e.getEntryCase()) {
            case UNIT -> {
                var unit = PreUnit.from(e.getUnit(), DigestAlgorithm.DEFAULT);
                if (unit.creator() == pid) {
                    var before = units.put(unit.id(), unit.hash());
                    assertNull(before, "a second unit: " + unit + " of: " + pid);
                }
            }
            case PREVOTE -> {
                var vote = e.getPrevote().getVote();
                var hash = Digest.from(vote.getHash());
                var before = prevotes.put(vote.getUnit(), hash);
                assertTrue(before == null || before.equals(hash), "prevotes for two units, by: " + pid);
            }
            case COMMIT -> {
                var vote = e.getCommit().getCommit();
                var hash = Digest.from(vote.getHash());
                var before = commits.put(vote.getUnit(), hash);
                assertTrue(before == null || before.equals(hash), "commits to two units, by: " + pid);
            }
            default -> {
            }
            }
        }
        assertFalse(units.isEmpty());
    }

    private static void assertPrefix(List<String> shorter, List<String> longer, String message) {
        var common = Math.min(shorter.size(), longer.size());
        assertEquals(shorter.subList(0, common), longer.subList(0, common), message);
    }

    @Test
    @Timeout(240)
    public void allStopAndGoOn() throws Exception {
        var before = IntStream.range(0, NPROC).mapToObj(_ -> List.<String>of()).toList();
        for (int run = 0; run < 6; run++) {
            var prefix = UUID.randomUUID().toString();
            var nodes = new ArrayList<Node>();
            for (short pid = 0; pid < NPROC; pid++) {
                nodes.add(new Node(pid, prefix));
            }
            try {
                nodes.forEach(Node::start);
                // stop at another place in an epoch each time
                var goal = before.stream().mapToInt(List::size).max().getAsInt() + 5 + run;
                await("stuck in run: " + run + " at: " + nodes.stream().map(n -> n.preblocks.size()).toList()
                      + " of: " + goal, () -> nodes.stream().allMatch(n -> n.preblocks.size() >= goal));
            } finally {
                nodes.forEach(Node::stop);
            }
            for (int i = 0; i < NPROC; i++) {
                var now = nodes.get(i).preblocks;
                assertTrue(now.size() >= before.get(i).size());
                assertPrefix(before.get(i), now, "not what it had produced before, member: " + i + " run: " + run);
                assertPrefix(nodes.getFirst().preblocks, now, "members differ: " + i + " run: " + run);
            }
            before = nodes.stream().map(n -> List.copyOf(n.preblocks)).toList();
        }
        for (short pid = 0; pid < NPROC; pid++) {
            assertNoContradiction(entriesOf(pid), pid);
        }
    }

    @Test
    @Timeout(240)
    public void oneStopsAndGoesOnWithTheOthers() throws Exception {
        var prefix = UUID.randomUUID().toString();
        var nodes = new ArrayList<Node>();
        for (short pid = 0; pid < NPROC; pid++) {
            nodes.add(new Node(pid, prefix));
        }
        try {
            nodes.forEach(Node::start);
            for (short pid = 0; pid < NPROC; pid++) {
                var goal = nodes.stream().mapToInt(n -> n.preblocks.size()).max().getAsInt() + 5;
                await("stuck before member: " + pid + " stops",
                      () -> nodes.stream().allMatch(n -> n.preblocks.size() >= goal));
                nodes.get(pid).stop();
                var had = List.copyOf(nodes.get(pid).preblocks);
                nodes.set(pid, new Node(pid, prefix));
                nodes.get(pid).start();
                assertPrefix(had, nodes.get(pid).preblocks, "member: " + pid);
            }
            var goal = nodes.stream().mapToInt(n -> n.preblocks.size()).max().getAsInt() + 5;
            await("stuck at the end", () -> nodes.stream().allMatch(n -> n.preblocks.size() >= goal));
        } finally {
            nodes.forEach(Node::stop);
        }
        for (short pid = 0; pid < NPROC; pid++) {
            assertPrefix(nodes.getFirst().preblocks, nodes.get(pid).preblocks, "members differ: " + pid);
            assertNoContradiction(entriesOf(pid), pid);
        }
    }

    /** Wherever in its log a member stopped, it does not contradict what it wrote before that */
    @Test
    @Timeout(240)
    public void contradictsNothingWhereverItStopped() throws Exception {
        var prefix = UUID.randomUUID().toString();
        var nodes = new ArrayList<Node>();
        for (short pid = 0; pid < NPROC; pid++) {
            nodes.add(new Node(pid, prefix));
        }
        try {
            nodes.forEach(Node::start);
            await("too slow", () -> nodes.stream().allMatch(n -> n.preblocks.size() >= 14)); // in the second epoch
        } finally {
            nodes.forEach(Node::stop);
        }
        var pid = (short) 1;
        var entries = entriesOf(pid);
        for (int count = 1; count <= entries.size(); count++) {
            var log = new MemoryLog(entries.subList(0, count));
            var produced = new CopyOnWriteArrayList<String>();
            var controller = controller(pid, log, produced);
            controller.start();
            // Let it make the unit it can with what it has
            var consumed = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20);
            while (System.nanoTime() < consumed) {
                controller.processor().gossip(CONTEXT);
                Thread.sleep(2);
            }
            controller.stop();
            assertNoContradiction(log.written, pid);
            assertPrefix(produced, nodes.get(pid).preblocks, "stopped after: " + count);
        }
    }

    /** A member does not go on if it cannot finish a unit of its own, lest it make a second at that height */
    @Test
    @Timeout(60)
    public void anOwnUnitWhichCannotBeFinishedIsNotMadeAgain() throws Exception {
        var pid = (short) 0;
        var first = new MemoryLog(List.of());
        var controller = controller(pid, first, new CopyOnWriteArrayList<>());
        controller.start();
        controller.stop();
        var unit = first.written.stream()
                                .filter(e -> e.getEntryCase() == LogEntry.EntryCase.UNIT)
                                .findFirst()
                                .orElseThrow();
        // as if stopped with the unit written, on a log which then takes no commit
        MemoryLog log = new MemoryLog(List.of(unit)) {
            @Override
            public void append(LogEntry entry) {
                if (entry.getEntryCase() == LogEntry.EntryCase.COMMIT) {
                    throw new UncheckedIOException(new IOException("no room"));
                }
                super.append(entry);
            }
        };
        var logged = new ListAppender<ILoggingEvent>();
        logged.start();
        var adder = (Logger) LoggerFactory.getLogger(Adder.class);
        adder.addAppender(logged);
        var restarted = controller(pid, log, new CopyOnWriteArrayList<>());
        Throwable thrown = null;
        try {
            restarted.start();
        } catch (Throwable t) {
            thrown = t;
        } finally {
            restarted.stop();
            adder.detachAppender(logged);
        }

        assertEquals(1, log.written.stream().filter(e -> e.getEntryCase() == LogEntry.EntryCase.UNIT).count(),
                     "a unit was made though the one before it is not done");
        assertInstanceOf(IllegalStateException.class, thrown);
        assertTrue(logged.list.stream()
                              .anyMatch(e -> e.getLevel() == Level.ERROR && e.getThrowableProxy() != null
                              && e.getThrowableProxy().getCause() != null
                              && "no room".equals(e.getThrowableProxy().getCause().getMessage())),
                   "the failure to commit is not logged: " + logged.list);
    }

    /** The log is closed when consensus stops, and a message on its way then is no failure. While it runs that is one, and a log that fails always */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void aMessageWhichFindsTheLogClosedIsAnsweredWithNothing(boolean closed) {
        var stopping = new AtomicBoolean();
        var controller = new Ethereal[1];
        var log = new ConsensusLog() {
            @Override
            public void append(LogEntry entry) {
            }

            @Override
            public void close() {
            }

            @Override
            public List<LogEntry> entries() {
                return List.of();
            }

            @Override
            public void sync() {
                if (stopping.get()) {
                    controller[0].stop(); // in the middle of the exchange
                }
                throw closed ? new ClosedLogException(dir) : new UncheckedIOException(new IOException("no room"));
            }
        };
        controller[0] = controller((short) 0, log, new CopyOnWriteArrayList<>());
        var processor = controller[0].processor();
        controller[0].start();
        try {
            assertThrows(UncheckedIOException.class, () -> processor.gossip(CONTEXT));
            assertThrows(UncheckedIOException.class, () -> processor.gossip(Gossip.getDefaultInstance()));
            assertThrows(UncheckedIOException.class, () -> processor.update(Update.getDefaultInstance()));
            stopping.set(true);
            if (closed) {
                assertEquals(Update.getDefaultInstance(), processor.update(Update.getDefaultInstance()));
            } else {
                assertThrows(UncheckedIOException.class, () -> processor.update(Update.getDefaultInstance()));
            }
        } finally {
            controller[0].stop();
        }
    }

    private Ethereal controller(short pid, ConsensusLog log, List<String> preblocks) {
        var config = Config.newBuilder()
                           .setnProc(NPROC)
                           .setNumberOfEpochs(-1)
                           .setEpochLength(EPOCH_LENGTH)
                           .setSigner((Signer) members.get(pid))
                           .setPid(pid)
                           .build();
        DataSource ds = () -> ByteString.copyFromUtf8(pid + ":" + sequence.incrementAndGet());
        var controller = new Ethereal(config, 1024 * 1024, ds, (data, _) -> preblocks.add(
        String.join(",", data.stream().map(ByteString::toStringUtf8).toList())), _ -> {
        }, "Restart: " + pid, verifiers, _ -> true, log);
        // the draws are to be the same as well, and in the same places
        controller.whenDrawn((epoch, draw) -> preblocks.add("draw of " + epoch + ": " + draw.get()));
        return controller;
    }

    private List<LogEntry> entriesOf(short pid) {
        try (var log = new FileConsensusLog(dir.resolve("log-" + pid))) {
            return log.entries();
        }
    }

    private static class MemoryLog implements ConsensusLog {
        private final List<LogEntry> entries;
        private final List<LogEntry> written;

        private MemoryLog(List<LogEntry> entries) {
            this.entries = List.copyOf(entries);
            written = new CopyOnWriteArrayList<>(entries);
        }

        @Override
        public void append(LogEntry entry) {
            written.add(entry);
        }

        @Override
        public void close() {
        }

        @Override
        public List<LogEntry> entries() {
            return entries;
        }

        @Override
        public void sync() {
        }
    }

    private class Node {
        private final Router                   comm;
        private final Ethereal                 controller;
        private final ChRbcGossip              gossiper;
        private final List<String>             preblocks = new CopyOnWriteArrayList<>();
        private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1, Thread.ofVirtual()
                                                                                                     .factory());

        private Node(short pid, String prefix) {
            comm = new LocalServer(prefix, members.get(pid)).router(ServerConnectionCache.newBuilder());
            controller = controller(pid, new FileConsensusLog(dir.resolve("log-" + pid)), preblocks);
            gossiper = new ChRbcGossip(CONTEXT, (SigningMember) members.get(pid), members, controller.processor(), comm,
                                       null, scheduler);
        }

        private void start() {
            controller.start();
            comm.start();
            gossiper.start(Duration.ofMillis(5));
        }

        private void stop() {
            // as a process which is killed: nothing goes out any more, whatever else is still done
            comm.close(Duration.ZERO);
            gossiper.stop();
            controller.stop();
            scheduler.shutdownNow();
        }
    }
}
