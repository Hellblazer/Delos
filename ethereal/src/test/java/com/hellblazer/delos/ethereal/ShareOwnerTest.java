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
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Verifier;
import com.hellblazer.delos.ethereal.proto.EpochProof;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Proof;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.joou.ULong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A share of the end of an epoch counts only for the member which sent it. With the default
 * {@link WeakThresholdKey}, which verifies no share, one member could otherwise send as many as the threshold asks for
 * and move another on by itself.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
public class ShareOwnerTest {

    private static final int LEVELS = 14; // past the last level, 10, of an epoch of 11

    private static List<SigningMember> members;

    @BeforeAll
    public static void members() throws Exception {
        members = TestMembers.four();
    }

    private static ByteString share(int owner) {
        return share(owner, PreUnit.id(10, (short) 0, 0));
    }

    private static ByteString share(int owner, long encodedId) {
        return EpochProof.newBuilder()
                         .setOwner(owner)
                         .setSignature(new JohnHancock(SignatureAlgorithm.DEFAULT, new byte[0], ULong.MIN).toSig())
                         .setMsg(Proof.newBuilder()
                                      .setEncodedId(encodedId)
                                      .setHash(DigestAlgorithm.DEFAULT.digest("the end of epoch 0").toDigeste()))
                         .build()
                         .toByteString();
    }

    /** One member sends the shares of three, one in each of three units past the last level */
    @Test
    public void oneMembersSharesInTheNamesOfOthersDoNotEndTheEpoch() throws Exception {
        var opened = run((creator, level) -> creator == 1 && level > 10 ? share(level - 10) : ByteString.EMPTY);

        assertEquals(List.of(0), opened);
    }

    /** The control: the same units, three members each sending its own share, do end it */
    @Test
    public void theSharesOfThreeMembersEndTheEpoch() throws Exception {
        var opened = run((creator, level) -> level == 11 ? share(creator) : ByteString.EMPTY);

        assertEquals(List.of(0, 1), opened);
    }

    /**
     * The third share signs the right hash over another id, of another epoch. Counted with the other two it ends the
     * epoch with a proof member 0's own dealing is refused for, and member 0 is left with no unit in the next epoch.
     */
    @Test
    public void aShareOverAnotherIdDoesNotSpoilTheDealing() throws Exception {
        var spoiled = share(3, PreUnit.id(10, (short) 0, 5));
        var dealt = new ArrayList<Integer>();
        var opened = run((creator, level) -> {
            if (creator == 3) {
                return level == 11 ? spoiled : level == 12 ? share(creator) : ByteString.EMPTY;
            }
            return level == 11 ? share(creator) : ByteString.EMPTY;
        }, ethereal -> {
            try {
                dealt.add(TestMembers.adder(ethereal, 1).getDag().maxView().heights()[0]);
            } catch (NullPointerException e) {
                // there is no epoch 1, as the assertion of the epochs opened says
            }
        });

        assertEquals(List.of(0, 1), opened);
        assertEquals(List.of(0), dealt, "the height of member 0's unit in epoch 1");
    }

    private List<Integer> run(Data data) throws Exception {
        return run(data, _ -> {
        });
    }

    /**
     * Member 0 is given levels 0 to 13 of members 1 to 3, with the data given for each, and takes all of them
     *
     * @return the epochs member 0 opened
     */
    private List<Integer> run(Data data, Then then) throws Exception {
        var config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setPid((short) 0)
                           .setEpochLength(11)
                           .setNumberOfEpochs(-1)
                           .setSigner(members.get(0))
                           .build();
        var opened = new CopyOnWriteArrayList<Integer>();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, opened::add, "shares", members.toArray(Verifier[]::new));
        try {
            ethereal.start();
            var units = new ArrayList<Unit>();
            var previous = new Unit[4];
            for (var level = 0; level < LEVELS; level++) {
                var made = new Unit[4];
                for (var creator = 1; creator < 4; creator++) {
                    made[creator] = PreUnit.newFreeUnit((short) creator, 0, previous.clone(), level,
                                                        data.of(creator, level), DigestAlgorithm.DEFAULT,
                                                        members.get(creator));
                    units.add(made[creator]);
                }
                previous = made;
            }
            var update = withVotes(units);
            var adder = TestMembers.adder(ethereal, 0);
            var consumer = consumer(ethereal);
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (!units.stream().allMatch(u -> adder.getDag().contains(u.hash()))
            || consumer.getTaskCount() != consumer.getCompletedTaskCount()) {
                assertTrue(System.nanoTime() < deadline, "member 0 did not take every unit");
                ethereal.processor().updateFrom(update);
                Thread.yield();
            }
            then.on(ethereal);
            return List.copyOf(opened);
        } finally {
            ethereal.stop();
        }
    }

    private static ThreadPoolExecutor consumer(Ethereal ethereal) throws ReflectiveOperationException {
        var field = Ethereal.class.getDeclaredField("consumer");
        field.setAccessible(true);
        return (ThreadPoolExecutor) field.get(ethereal);
    }

    /** The units, with the prevotes and commits of members 1 to 3 for each */
    private static Update withVotes(List<Unit> units) {
        var missing = Missing.newBuilder().setEpoch(0).setHaves(TestMembers.have(Config.newBuilder()
                                                                                      .setnProc((short) 4)
                                                                                      .setSigner(members.get(0))
                                                                                      .build(), 0));
        for (var u : units) {
            missing.addUnits(u.toPreUnit_s());
            for (short m = 1; m < 4; m++) {
                missing.addPrevotes(Adder.prevote(u.id(), u.hash(), m, members.get(m), DigestAlgorithm.DEFAULT)
                                         .signed());
                missing.addCommits(Adder.commit(u.id(), u.hash(), m, members.get(m), DigestAlgorithm.DEFAULT).signed());
            }
        }
        return Update.newBuilder().addMissings(missing).build();
    }

    private interface Then {
        void on(Ethereal ethereal) throws Exception;
    }

    private interface Data {
        ByteString of(int creator, int level);
    }
}
