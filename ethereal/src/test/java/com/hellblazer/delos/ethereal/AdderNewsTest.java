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
import com.hellblazer.delos.ethereal.Dag.DagImpl;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A member tells of the units and votes it makes, once each and as one message for what it makes at once. It does not tell
 * of what others made, nor again of what it had made before a restart.
 *
 * @author hal.hildebrand
 */
public class AdderNewsTest {

    @Test
    public void tellsOfWhatItMakes() throws Exception {
        var members = TestMembers.of(4);
        var config = Config.newBuilder()
                           .setnProc((short) 4)
                           .setBias(3)
                           .setPid((short) 0)
                           .setSigner(members.get(0))
                           .setEpochLength(11)
                           .setDigestAlgorithm(DigestAlgorithm.DEFAULT)
                           .build();
        var told = new ArrayList<Missing>();
        var adder = adder(config, told);

        var own = TestMembers.dealing(4, 0, 0, ByteString.EMPTY, members.get(0));
        adder.produce(own);
        assertEquals(1, told.size(), "not one message for what was made at once");
        var first = told.removeFirst();
        assertEquals(List.of(own.toPreUnit_s()), first.getUnitsList());
        assertEquals(1, first.getPrevotesCount());
        assertEquals(0, first.getPrevotes(0).getVote().getSource());

        var other = TestMembers.dealing(4, 1, 0, ByteString.EMPTY, members.get(1));
        var update = Missing.newBuilder().setEpoch(0).addUnits(other.toPreUnit_s()).build();
        adder.updateFrom(update);
        assertEquals(1, told.size());
        var vote = told.removeFirst();
        assertEquals(0, vote.getUnitsCount(), "told of the unit of another");
        assertEquals(other.hash().toDigeste(), vote.getPrevotes(0).getVote().getHash());
        assertEquals(0, vote.getPrevotes(0).getVote().getSource());

        adder.updateFrom(update);
        assertEquals(List.of(), told, "told again");

        // what it said before a restart is with gossip
        var again = adder(config, told);
        again.restore(List.of(LogEntry.newBuilder()
                                                                          .setPrevote(first.getPrevotes(0))
                                                                          .build()));
        assertEquals(List.of(), told);
    }

    /** Otherwise most of it would come twice. Once it has had the time to arrive, gossip offers what may have been lost */
    @Test
    public void whatIsSentToAllIsNotOfferedMeanwhile() throws Exception {
        var members = TestMembers.of(4);
        var own = TestMembers.dealing(4, 0, 0, ByteString.EMPTY, members.get(0));
        var other = TestMembers.dealing(4, 1, 0, ByteString.EMPTY, members.get(1));
        var others = Missing.newBuilder().setEpoch(0).addUnits(other.toPreUnit_s()).build();

        for (var isSent : new boolean[] { true, false }) {
            var adder = adder(config(members, Duration.ofSeconds(10)), isSent);
            adder.produce(own);
            var offered = adder.updateFor(TestMembers.have(config(members, Duration.ZERO), 0));
            assertEquals(isSent ? 0 : 1, offered.getUnitsCount());
            assertEquals(isSent ? 0 : 1, offered.getPrevotesCount());

            // from its creator, which sends it to all, and from another
            assertTrue(adder.updateFrom(others, (short) (isSent ? 1 : 2)));
            offered = adder.updateFor(TestMembers.have(config(members, Duration.ZERO), 0));
            assertEquals(isSent ? 0 : 2, offered.getUnitsCount());
            assertFalse(adder.updateFrom(others, (short) 1), "it was here already");
        }

        var soon = adder(config(members, Duration.ofMillis(200)), true);
        soon.produce(own);
        soon.updateFrom(others, (short) 1);
        assertTrue(Utils.waitForCondition(10_000, 5, () -> {
            var offered = soon.updateFor(TestMembers.have(config(members, Duration.ZERO), 0));
            return offered.getUnitsCount() == 2 && offered.getPrevotesCount() == 2;
        }));
    }

    /** No quorum votes for the unit */
    @Test
    public void aUnitThatIsNotOutputIsOverdue() throws Exception {
        var members = TestMembers.of(4);
        var adder = adder(config(members, Duration.ofMillis(100)), true);
        assertFalse(adder.isOverdue());
        var before = System.nanoTime();
        var other = TestMembers.dealing(4, 1, 0, ByteString.EMPTY, members.get(1));
        adder.updateFrom(Missing.newBuilder().setEpoch(0).addUnits(other.toPreUnit_s()).build(), (short) 1);
        assertTrue(Utils.waitForCondition(10_000, 1, adder::isOverdue));
        assertTrue(System.nanoTime() - before >= 200_000_000L);
    }

    /** One further than the three units of a creator that are taken at a time has more for this member at once */
    @Test
    public void isPassedByOneThatHasOutputThreeMoreOfACreator() throws Exception {
        var adder = adder(config(TestMembers.of(4), Duration.ofSeconds(10)), true);
        var own = adder.have().getOutputList();
        assertEquals(4, own.size());
        assertFalse(adder.isPassedBy(own));
        assertFalse(adder.isPassedBy(own.stream().map(i -> i + 2).toList()));
        assertTrue(adder.isPassedBy(List.of(own.get(0), own.get(1), own.get(2) + 3, own.get(3))));
        assertFalse(adder.isPassedBy(List.of()), "one that does not say");
    }

    private static Config config(List<SigningMember> members, Duration passOnAfter) {
        return Config.newBuilder()
                     .setnProc((short) 4)
                     .setPid((short) 0)
                     .setSigner(members.get(0))
                     .setPassOnAfter(passOnAfter)
                     .build();
    }

    private static Adder adder(Config config, boolean isSent) {
        return new Adder(0, new DagImpl(config, 0), 1024 * 1024, config, new HashSet<>(), null,
                         new BlacklistStore.InMemoryBlacklistStore(), null, _ -> true, ConsensusLog.NONE, _ -> isSent);
    }

    private Adder adder(Config config, List<Missing> told) {
        var adder = new Adder[1];
        adder[0] = new Adder(0, new DagImpl(config, 0), 1024 * 1024, config, new HashSet<>(), null,
                             new BlacklistStore.InMemoryBlacklistStore(), null, _ -> true, ConsensusLog.NONE, made -> {
            // whoever is told can ask, on another thread, which would wait for ever if the lock was held
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> adder[0].have());
            told.add(made);
            return true;
        });
        return adder[0];
    }
}
