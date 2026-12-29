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
import com.hellblazer.delos.ethereal.proto.Update;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The last of the three messages of a gossip exchange, for which nothing comes back. Two of four members are here, so they
 * have their first units and the votes on them, and make nothing more.
 *
 * @author hal.hildebrand
 */
public class LastMessageTest {
    private final List<Ethereal> members = new ArrayList<>();

    @BeforeEach
    public void before() throws Exception {
        var signers = TestMembers.four();
        var verifiers = signers.stream().map(m -> (Verifier) m).toArray(Verifier[]::new);
        for (short pid = 0; pid < 2; pid++) {
            var config = Config.newBuilder().setnProc((short) 4).setSigner(signers.get(pid)).setPid(pid).build();
            var member = new Ethereal(config, 1024 * 1024, () -> ByteString.EMPTY, (_, _) -> {
            }, _ -> {
            }, "member " + pid, verifiers);
            members.add(member);
            member.start();
        }
    }

    @AfterEach
    public void after() {
        members.forEach(Ethereal::stop);
    }

    @Test
    public void bringsWhatThePartnerLacksAndNotWhatTheMemberHas() {
        var last = lastOfAnExchange();

        assertEquals(1, last.getMissingsCount());
        assertEquals(1, last.getMissings(0).getUnitsCount(), "the partner lacks the unit of this member");
        assertTrue(last.getMissings(0).getPrevotesCount() > 0, "and its votes");
        assertFalse(last.getMissingsList().stream().anyMatch(Missing::hasHaves), "nobody reads them");
    }

    @Test
    public void isEmptyOnceThePartnerLacksNothing() {
        for (int i = 0; i < 5; i++) {
            members.get(1).processor().updateFrom(lastOfAnExchange());
        }

        assertEquals(Update.getDefaultInstance(), lastOfAnExchange());
        for (int pid = 0; pid < 2; pid++) {
            assertEquals(1, unitsOfOthers(pid), "setup: each has the unit of the other");
        }
    }

    /** What the first member sends to the second at the end */
    private Update lastOfAnExchange() {
        var first = members.get(0).processor();
        var reply = members.get(1).processor().gossip(first.gossip(DigestAlgorithm.DEFAULT.getOrigin()));
        return first.update(reply);
    }

    /** Those not ordered yet. The own one is taken at once */
    private int unitsOfOthers(int pid) {
        try {
            return TestMembers.adder(members.get(pid), 0).getWaiting().size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
