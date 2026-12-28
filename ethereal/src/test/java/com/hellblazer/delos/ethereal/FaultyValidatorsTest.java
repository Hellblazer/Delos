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
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * As many validators as may be faulty are, for as long as the group runs. Of each of their units, each of the others gets
 * at random the unit, another that was signed for the same height, or nothing. The others lose messages between them, too.
 * They must order the same, and go on over several epochs.
 */
@Timeout(180)
public class FaultyValidatorsTest {
    private static final int EPOCH_LENGTH = 11;
    private static final int GOAL         = 4 * (EPOCH_LENGTH - 1);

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
    @CsvSource({ "4, 1", "4, 2", "7, 1", "7, 2", "8, 1", "10, 1" })
    public void theOthersOrderTheSame(int count, int seed) throws Exception {
        members = TestMembers.of(count);
        random = new Random(seed);
        while (faulty.size() < (count - 1) / 3) {
            faulty.add(random.nextInt(count));
        }
        for (var pid = 0; pid < count; pid++) {
            all.add(new Validator(pid));
        }
        var correct = all.stream().filter(v -> !faulty.contains(v.pid)).toList();

        for (var i = 0; i < 1500 && !correct.stream().allMatch(v -> v.preblocks.size() >= GOAL); i++) {
            round();
        }

        assertTrue(forks > 2, "setup: only " + forks + " forks were sent");
        var longest = correct.stream().map(v -> v.preblocks).max((a, b) -> a.size() - b.size()).orElseThrow();
        for (var v : correct) {
            assertEquals(longest.subList(0, v.preblocks.size()), v.preblocks, v.pid + " orders something else");
        }
        assertTrue(correct.stream().allMatch(v -> v.preblocks.size() >= GOAL),
                   "stopped at: " + correct.stream().map(v -> v.preblocks.size()).toList() + " faulty: " + faulty);
        assertFalse(correct.stream().anyMatch(v -> v.halted), "one has halted");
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

    private class Validator {
        final    Ethereal           ethereal;
        final    int                pid;
        final    List<List<String>> preblocks = new CopyOnWriteArrayList<>();
        volatile boolean            halted;

        Validator(int pid) {
            this.pid = pid;
            var config = Config.newBuilder()
                               .setnProc((short) members.size())
                               .setPid((short) pid)
                               .setEpochLength(EPOCH_LENGTH)
                               .setFastestPace(Duration.ZERO) // the test tells when it is their turn
                               .setNumberOfEpochs(-1)
                               .setConsumerThreadCount(1)
                               .setSigner(members.get(pid))
                               .build();
            var made = new int[1];
            ethereal = new Ethereal(config, 1024 * 1024,
                                    () -> ByteString.copyFromUtf8("from " + pid + ": " + made[0]++),
                                    (preblock, _) -> preblocks.add(
                                    preblock.stream().map(ByteString::toStringUtf8).toList()), _ -> {
            }, "v" + pid, members.toArray(Verifier[]::new));
            ethereal.whenHalted(_ -> halted = true);
            ethereal.start();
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
