/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static com.hellblazer.delos.ethereal.TestMembers.adder;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A validator cut off while the others go further on than the window of units it takes from each catches up by gossip,
 * with signed units and votes, and then takes part again
 *
 * @author hal.hildebrand
 */
@Timeout(120)
public class LaggingValidatorTest {
    private static final int LAG    = 9;
    private static final int WINDOW = 3;

    private List<SigningMember> members;

    private final List<Validator> all     = new ArrayList<>();
    private final Random          entropy = new Random(0x1457);

    private static Object field(Class<?> type, Object target, String name) throws ReflectiveOperationException {
        var f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @AfterEach
    public void after() {
        all.forEach(v -> v.ethereal.stop());
    }

    @ParameterizedTest
    @CsvSource({ "4, AS_SENT", "4, SHUFFLED", "4, VOTES_FIRST", "5, AS_SENT", "5, SHUFFLED", "5, VOTES_FIRST" })
    public void catchesUpAndOrdersWhatTheOthersDid(int size, Delivery delivery) throws Exception {
        members = TestMembers.of(size);
        for (var pid = 0; pid < size; pid++) {
            all.add(new Validator(pid));
        }
        var late = all.getLast();
        var others = all.subList(0, size - 1);
        for (var i = 0; i < 2; i++) {
            round(all, late, Delivery.AS_SENT);
        }

        var before = late.height();
        for (var i = 0; i < 100 && !(lowest(others) >= before + LAG
                                     && others.getFirst().preblocks.size() > late.preblocks.size()); i++) {
            round(others, late, Delivery.AS_SENT);
        }
        assertTrue(lowest(others) >= before + LAG, "setup: the others did not go on");
        assertEquals(before, late.height(), "setup: the validator was not cut off");
        var missed = others.getFirst().units().keySet();
        assertFalse(late.units().keySet().containsAll(missed));
        var ordered = List.copyOf(others.getFirst().preblocks);
        assertTrue(ordered.size() > late.preblocks.size(), "setup: nothing was ordered meanwhile");

        assertTrue(isAhead(others.getFirst(), late), "the late one does not see that another is ahead");
        assertFalse(isAhead(late, others.getFirst()));
        assertFalse(isAhead(others.getLast(), others.getFirst()));
        var progress = late.ethereal.processor().progress();

        if (delivery == Delivery.VOTES_FIRST) {
            for (var i = 0; i < 2; i++) {
                round(all, late, delivery);
            }
            // the votes may complete what it held when it was cut off, and no more
            assertTrue(late.height() <= before + WINDOW, "setup: units came with the votes");
        }
        var then = delivery == Delivery.VOTES_FIRST ? Delivery.AS_SENT : delivery;
        for (var i = 0; i < 100 && !(late.units().keySet().containsAll(missed)
                                     && late.preblocks.size() >= ordered.size()); i++) {
            round(all, late, then);
        }
        assertTrue(late.units().keySet().containsAll(missed), "units are still missing: " + late.height());

        assertTrue(late.ethereal.processor().progress() >= progress + LAG);
        assertFalse(isAhead(others.getFirst(), late), "it goes on although it has caught up");

        // It makes units again, and the others build on them
        var own = late.heightOf(late.pid);
        var goal = ordered.size() + 3;
        for (var i = 0; i < 100 && !(all.stream().allMatch(v -> v.preblocks.size() >= goal)
                                     && others.stream().allMatch(v -> v.heightOf(late.pid) > own)); i++) {
            round(all, late, then);
        }
        for (var v : all) {
            assertTrue(v.preblocks.size() >= goal, v.pid + " stopped at " + v.preblocks.size());
            assertTrue(v.pid == late.pid || v.heightOf(late.pid) > own, "no new unit of the late validator at " + v.pid);
            assertEquals(List.of(0), v.opened, "setup: the epoch ended");
            var common = Math.min(v.preblocks.size(), late.preblocks.size());
            assertEquals(v.preblocks.subList(0, common), late.preblocks.subList(0, common));
            var theirs = v.units();
            late.units().forEach((hash, unit) -> assertEquals(unit, theirs.getOrDefault(hash, unit)));
        }
        assertEquals(ordered, late.preblocks.subList(0, ordered.size()));
    }

    private int lowest(List<Validator> of) throws Exception {
        var lowest = Integer.MAX_VALUE;
        for (var v : of) {
            lowest = Math.min(lowest, v.height());
        }
        return lowest;
    }

    /** Whether the member would go on with the other after an exchange with it */
    private boolean isAhead(Validator other, Validator member) {
        return member.ethereal.processor()
                              .isAhead(other.ethereal.processor()
                                                     .gossip(member.ethereal.processor()
                                                                            .gossip(DigestAlgorithm.DEFAULT.getOrigin())));
    }

    /** An exchange between each two of those given, in which the late one gets units and votes as said */
    private void round(List<Validator> among, Validator late, Delivery delivery) throws Exception {
        for (var from : among) {
            for (var to : among) {
                if (from == to) {
                    continue;
                }
                var reply = to.ethereal.processor()
                                       .gossip(from.ethereal.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                var back = from.ethereal.processor().update(from == late ? delivery.of(reply, entropy) : reply);
                to.ethereal.processor().updateFrom(to == late ? delivery.of(back, entropy) : back);
                for (var v : among) {
                    v.quiesce();
                    v.checkWindow();
                }
            }
        }
    }

    enum Delivery {
        AS_SENT, SHUFFLED, VOTES_FIRST;

        private Update of(Update u, Random entropy) {
            if (this == AS_SENT) {
                return u;
            }
            var changed = u.toBuilder().clearMissings();
            for (var m : u.getMissingsList()) {
                var units = new ArrayList<>(this == VOTES_FIRST ? List.of() : m.getUnitsList());
                Collections.shuffle(units, entropy);
                changed.addMissings(Missing.newBuilder(m).clearUnits().addAllUnits(units));
            }
            return changed.build();
        }
    }

    private class Validator {
        final int                pid;
        final Ethereal           ethereal;
        final List<Integer>      opened    = new CopyOnWriteArrayList<>();
        final List<List<String>> preblocks = new CopyOnWriteArrayList<>();

        Validator(int pid) {
            this.pid = pid;
            var config = Config.newBuilder()
                               .setnProc((short) members.size())
                               .setPid((short) pid)
                               .setEpochLength(60)
                               .setNumberOfEpochs(-1)
                               .setFastestPace(Duration.ZERO) // the test tells when it is their turn
                               .setConsumerThreadCount(1)
                               .setSigner(members.get(pid))
                               .build();
            var made = new AtomicInteger();
            ethereal = new Ethereal(config, 1024 * 1024,
                                    () -> ByteString.copyFromUtf8(pid + ":" + made.incrementAndGet()),
                                    (preblock, _) -> preblocks.add(
                                    preblock.stream().map(ByteString::toStringUtf8).toList()), opened::add, "v" + pid,
                                    members.toArray(Verifier[]::new));
            ethereal.start();
        }

        /** What is held of each creator is within the heights which follow its chain in the dag */
        void checkWindow() throws ReflectiveOperationException {
            var adder = adder(ethereal, 0);
            var heights = adder.getDag().maxView().heights();
            var held = new int[members.size()];
            for (var w : adder.getWaiting().values()) {
                held[w.creator()]++;
                assertTrue(w.height() > heights[w.creator()] && w.height() <= heights[w.creator()] + WINDOW,
                           pid + " holds " + w + " with the dag at " + Arrays.toString(heights));
            }
            assertTrue(Arrays.stream(held).allMatch(h -> h <= WINDOW), pid + " holds " + Arrays.toString(held));
        }

        /** The height of the chain it holds least of, but for that of the validator which lags */
        int height() throws ReflectiveOperationException {
            return Arrays.stream(adder(ethereal, 0).getDag().maxView().heights(), 0, members.size() - 1).min().getAsInt();
        }

        int heightOf(int creator) {
            try {
                return adder(ethereal, 0).getDag().maxView().heights()[creator];
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }

        Map<Digest, ByteString> units() throws ReflectiveOperationException {
            var units = new HashMap<Digest, ByteString>();
            adder(ethereal, 0).getDag().iterateUnits(u -> {
                units.put(u.hash(), u.toPreUnit_s().toByteString());
                return true;
            });
            return units;
        }

        void quiesce() throws ReflectiveOperationException {
            var consumer = (ThreadPoolExecutor) field(Ethereal.class, ethereal, "consumer");
            while (consumer.getTaskCount() != consumer.getCompletedTaskCount()) {
                Thread.yield();
            }
        }
    }
}
