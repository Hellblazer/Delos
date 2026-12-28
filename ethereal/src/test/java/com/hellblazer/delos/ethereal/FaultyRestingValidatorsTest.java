/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A committee at rest with as many faulty members as there may be. Of each of their units, each of the others gets at
 * random the unit, another that was signed for the same height, or nothing, and messages get lost between the others too.
 * The slowest pace is a minute, much more than a write may take here: were the others to wait for a faulty member, or for
 * one another, a write would not be ordered in time. Once all are ordered they rest again, and the next write wakes them.
 * That is so as the faulty ones rest like the others. One that does not keeps all awake.
 */
@Timeout(180)
public class FaultyRestingValidatorsTest {
    private static final int EPOCH_LENGTH = 11;
    private static final int IN_TIME      = 20_000; // millis
    private static final int WRITES       = 40;

    private final List<Validator>        all    = new ArrayList<>();
    private final TreeSet<Integer>       faulty = new TreeSet<>();
    /** What a validator was sent once of a unit, it is sent again */
    private final Map<String, PreUnit_s> sent   = new HashMap<>();
    private       int                    forks;
    private       List<SigningMember>    members;
    private       Random                 random;

    @AfterEach
    public void after() {
        all.forEach(v -> v.ethereal.stop());
    }

    @ParameterizedTest
    @CsvSource({ "4, 1", "4, 2", "7, 1" })
    public void whatTheOthersWriteIsOrderedInTime(int count, int seed) throws Exception {
        members = TestMembers.of(count);
        random = new Random(seed);
        while (faulty.size() < (count - 1) / 3) {
            faulty.add(random.nextInt(count));
        }
        for (var pid = 0; pid < count; pid++) {
            all.add(new Validator(pid));
        }
        var correct = all.stream().filter(v -> !faulty.contains(v.pid)).toList();

        for (var i = 0; i < WRITES; i++) {
            // now and then one while the last is on its way, and one of a faulty member, which need not be ordered
            correct.get(random.nextInt(correct.size())).source.offer("write " + i);
            if (i % 5 == 0) {
                all.get(faulty.first()).source.offer("faulty " + i);
            } else {
                roundsUntilOrdered(i + 1, correct);
            }
        }

        assertTrue(forks > 2, "setup: only " + forks + " forks were sent");
        for (var v : correct) {
            assertEquals(correct.getFirst().ordered, v.ordered, v.pid + " orders something else");
        }
        assertFalse(correct.stream().anyMatch(v -> v.halted), "one has halted");

        rest(correct);
        correct.getLast().source.offer("write to those at rest");
        roundsUntilOrdered(WRITES + 1, correct);
        rest(correct);
    }

    /** What the last write brought about comes to an end */
    private void rest(List<Validator> correct) throws Exception {
        var before = -1;
        var quiet = 0;
        for (var i = 0; i < 2000 && quiet < 100; i++) {
            round();
            Thread.sleep(1);
            var now = correct.stream().mapToInt(v -> v.preblocks.get()).sum();
            quiet = now == before ? quiet + 1 : 0;
            before = now;
        }
        assertEquals(100, quiet, "goes on with nothing to order");
    }

    private void roundsUntilOrdered(int writes, List<Validator> correct) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(IN_TIME);
        while (!correct.stream().allMatch(v -> v.writes() == writes)) {
            assertTrue(System.nanoTime() < deadline,
                       "not ordered in time, of: " + writes + " have: " + correct.stream().map(Validator::writes).toList()
                       + " faulty: " + faulty);
            round();
        }
    }

    /** What the one sends to the other */
    private Update sent(Validator from, Validator to, Update update) {
        if (!faulty.contains(from.pid) || faulty.contains(to.pid)) {
            return update;
        }
        var changed = update.toBuilder().clearMissings();
        for (var m : update.getMissingsList()) {
            var units = new ArrayList<PreUnit_s>();
            for (var u : m.getUnitsList()) {
                var id = PreUnit.decode(u.getId());
                if (!faulty.contains((int) id.creator())) {
                    units.add(u);
                    continue;
                }
                var given = sent.computeIfAbsent(u.getId() + " to " + to.pid, _ -> switch (random.nextInt(4)) {
                    case 0 -> PreUnit_s.getDefaultInstance();
                    case 1 -> fork(u, id.creator());
                    default -> u;
                });
                if (!given.equals(PreUnit_s.getDefaultInstance())) {
                    units.add(given);
                }
            }
            changed.addMissings(Missing.newBuilder(m).clearUnits().addAllUnits(units));
        }
        return changed.build();
    }

    private PreUnit_s fork(PreUnit_s unit, short creator) {
        forks++;
        var view = PreUnit.from(unit, DigestAlgorithm.DEFAULT).view();
        var data = ByteString.copyFromUtf8("fork " + random.nextInt(2));
        return unit.toBuilder()
                   .setData(data)
                   .setSignature(
                   PreUnit.sign(members.get(creator), unit.getId(), view, data, unit.getSalt().toByteArray()).toSig())
                   .build();
    }

    private void round() throws Exception {
        for (var from : all) {
            for (var to : all) {
                if (from == to || random.nextInt(10) < 3) {
                    continue;
                }
                try {
                    var reply = to.ethereal.processor()
                                           .gossip(
                                           from.ethereal.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                    var back = from.ethereal.processor().update(sent(to, from, reply));
                    if (random.nextInt(10) > 0) {
                        to.ethereal.processor().updateFrom(sent(from, to, back));
                    }
                } catch (IllegalStateException e) {
                    // as the gossip service does
                }
                for (var v : all) {
                    v.quiesce();
                }
            }
        }
    }

    /** What a member has to say, and has not said */
    private static class Waiting implements DataSource {
        private final    Queue<ByteString> writes = new ConcurrentLinkedQueue<>();
        private volatile Runnable          wake;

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
            offer(ByteString.copyFromUtf8(write));
        }

        void offer(ByteString write) {
            writes.add(write);
            wake.run();
        }
    }

    private class Validator {
        final    Ethereal      ethereal;
        final    List<String>  ordered   = new CopyOnWriteArrayList<>();
        final    int           pid;
        final    AtomicInteger preblocks = new AtomicInteger();
        final    Waiting       source    = new Waiting();
        volatile boolean       halted;

        Validator(int pid) {
            this.pid = pid;
            var config = Config.newBuilder()
                               .setnProc((short) members.size())
                               .setPid((short) pid)
                               .setEpochLength(EPOCH_LENGTH)
                               .setNumberOfEpochs(-1)
                               .setConsumerThreadCount(1)
                               .setSlowestPace(Duration.ofMinutes(1))
                               .setSigner(members.get(pid))
                               .build();
            ethereal = new Ethereal(config, 1024 * 1024, source, (preblock, _) -> {
                preblock.stream().filter(d -> !d.isEmpty()).map(ByteString::toStringUtf8).forEach(ordered::add);
                preblocks.incrementAndGet();
            }, _ -> {
            }, "v" + pid, members.toArray(Verifier[]::new));
            ethereal.whenHalted(_ -> halted = true);
            // as a producer does
            ethereal.whenLost(lost -> lost.forEach(source::offer));
            ethereal.start();
        }

        /** Those of the correct members */
        int writes() {
            return (int) ordered.stream().filter(w -> w.startsWith("write")).count();
        }

        void quiesce() throws ReflectiveOperationException {
            var field = Ethereal.class.getDeclaredField("consumer");
            field.setAccessible(true);
            var consumer = (ThreadPoolExecutor) field.get(ethereal);
            while (consumer.getTaskCount() != consumer.getCompletedTaskCount()) {
                Thread.yield();
            }
        }
    }
}
