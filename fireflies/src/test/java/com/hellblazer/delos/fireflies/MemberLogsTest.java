/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With one successor that can be faulty */
public class MemberLogsTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;
    private static final Digest          VIEW = ALGO.digest("view");

    private MemKERL                                        kerl;
    private MemberLogs                                     logs;
    private ControlledIdentifier<SelfAddressingIdentifier> member;

    @BeforeEach
    public void before() throws Exception {
        kerl = new MemKERL(ALGO);
        member = identifier(kerl);
        logs = new MemberLogs(ALGO);
    }

    @Test
    public void oneSuccessorIsNotEnough() {
        assertFalse(offer("a", log()));
        assertFalse(offer("a", log()));
        assertTrue(offer("b", log()));
    }

    @Test
    public void anOlderLogIsNotTakenOnceOneHasLaterKeys() {
        var old = log();
        member.rotate();
        assertFalse(offer("a", old));
        assertFalse(offer("b", log()));
        assertFalse(offer("c", old));
        assertTrue(offer("c", log()));
    }

    @Test
    public void whatWasSaidInAnotherViewDoesNotCount() {
        assertFalse(offer("a", log()));
        assertFalse(logs.agreed(ALGO.digest("next"), member.getIdentifier(), id("b"), log(), 1));
        assertFalse(offer("c", log()));
    }

    @Test
    public void theLogOfAnotherDoesNotCount() throws Exception {
        var other = identifier(new MemKERL(ALGO));
        for (var from : new String[] { "a", "b", "c" }) {
            assertFalse(logs.agreed(VIEW, other.getIdentifier(), id(from), log(), 1));
            assertFalse(offer(from, KERL_.getDefaultInstance()));
        }
    }

    private boolean offer(String from, KERL_ log) {
        return logs.agreed(VIEW, member.getIdentifier(), id(from), log, 1);
    }

    private KERL_ log() {
        var log = KERL_.newBuilder();
        kerl.kerl(member.getIdentifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).forEach(log::addEvents);
        return log.build();
    }

    private static Digest id(String name) {
        return ALGO.digest(name);
    }

    private static ControlledIdentifier<SelfAddressingIdentifier> identifier(MemKERL kerl) throws Exception {
        return new StereotomyImpl(new MemKeyStore(), kerl, SecureRandom.getInstance("SHA1PRNG")).newIdentifier();
    }
}
