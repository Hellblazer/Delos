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
import com.hellblazer.delos.ethereal.proto.PreUnit_s;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One validator of four signs two units for one height, and sends one of them to a single honest validator and the other
 * to the rest. That validator must still order what the rest do.
 */
@Timeout(120)
public class EquivocatingValidatorTest {
    private static final int FAULTY = 1;
    private static final int VICTIM = 0;

    private final List<Validator>     all = new ArrayList<>();
    private       Digest              agreed;
    private       PreUnit_s           fork;
    private       List<SigningMember> members;

    @AfterEach
    public void after() {
        all.forEach(v -> v.ethereal.stop());
    }

    @BeforeEach
    public void before() throws Exception {
        members = TestMembers.of(4);
        for (var pid = 0; pid < 4; pid++) {
            all.add(new Validator(pid));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 4 })
    public void theOneSentTheOtherUnitStillOrdersWhatTheRestDo(int height) throws Exception {
        var honest = all.stream().filter(v -> v.pid != FAULTY).toList();
        var victim = all.get(VICTIM);

        for (var i = 0; i < 100 && fork == null; i++) {
            round(height);
        }
        assertNotNull(fork, "setup: no fork was sent");
        assertTrue(victim.adder().getBlacklistStore().isBlacklisted((short) FAULTY)
                   || victim.adder().getWaiting().containsKey(PreUnit.from(fork, DigestAlgorithm.DEFAULT).hash()),
                   "setup: the fork was not taken");
        var goal = honest.stream().mapToInt(v -> v.preblocks.size()).max().getAsInt() + 5;
        for (var i = 0; i < 150 && !honest.stream().allMatch(v -> v.preblocks.size() >= goal); i++) {
            round(height);
        }

        for (var v : honest) {
            assertTrue(v.preblocks.size() >= goal, v.pid + " stopped at " + v.preblocks.size() + " of " + goal);
            var common = Math.min(v.preblocks.size(), victim.preblocks.size());
            assertEquals(v.preblocks.subList(0, common), victim.preblocks.subList(0, common));
        }
        // Either the rest had committed the other unit before they saw the fork, or none of them ever output it
        var output = all.get(2).adder().getDag().contains(agreed);
        System.getLogger(getClass().getName()).log(System.Logger.Level.INFO, "height: {0} output: {1}", height, output);
        for (var v : honest) {
            assertEquals(output, v.adder().getDag().contains(agreed), v.pid + " differs on the unit the rest were sent");
        }
        assertTrue(victim.adder().getBlacklistStore().isBlacklisted((short) FAULTY));
    }

    /** Until the victim has the fork, it is sent that in place of the unit the rest get */
    private Update forked(Update update, int height) {
        var changed = update.toBuilder().clearMissings();
        for (var m : update.getMissingsList()) {
            var units = new ArrayList<PreUnit_s>();
            for (var u : m.getUnitsList()) {
                var id = PreUnit.decode(u.getId());
                if (fork == null && id.creator() == FAULTY && id.height() == height) {
                    var unit = PreUnit.from(u, DigestAlgorithm.DEFAULT);
                    agreed = unit.hash();
                    var data = ByteString.copyFromUtf8("for the victim");
                    var salt = u.getSalt().toByteArray();
                    fork = u.toBuilder()
                            .setData(data)
                            .setSignature(
                            PreUnit.sign(members.get(FAULTY), u.getId(), unit.view(), data, salt).toSig())
                            .build();
                    units.add(fork);
                } else {
                    units.add(u);
                }
            }
            changed.addMissings(Missing.newBuilder(m).clearUnits().addAllUnits(units));
        }
        return changed.build();
    }

    private void round(int height) throws Exception {
        for (var from : all) {
            for (var to : all) {
                if (from == to) {
                    continue;
                }
                var reply = to.ethereal.processor()
                                       .gossip(from.ethereal.processor().gossip(DigestAlgorithm.DEFAULT.getOrigin()));
                try {
                    var back = from.ethereal.processor().update(from.pid == VICTIM ? forked(reply, height) : reply);
                    to.ethereal.processor().updateFrom(to.pid == VICTIM ? forked(back, height) : back);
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
        final Ethereal           ethereal;
        final int                pid;
        final List<List<String>> preblocks = new CopyOnWriteArrayList<>();

        Validator(int pid) {
            this.pid = pid;
            var config = Config.newBuilder()
                               .setnProc((short) members.size())
                               .setPid((short) pid)
                               .setEpochLength(60)
                               .setFastestPace(Duration.ZERO) // the test tells when it is their turn
                               .setNumberOfEpochs(-1)
                               .setConsumerThreadCount(1)
                               .setSigner(members.get(pid))
                               .build();
            ethereal = new Ethereal(config, 1024 * 1024, () -> ByteString.copyFromUtf8("from " + pid),
                                    (preblock, _) -> preblocks.add(
                                    preblock.stream().map(ByteString::toStringUtf8).toList()), _ -> {
            }, "v" + pid, members.toArray(Verifier[]::new));
            ethereal.start();
        }

        Adder adder() throws ReflectiveOperationException {
            return TestMembers.adder(ethereal, 0);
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
