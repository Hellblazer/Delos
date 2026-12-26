/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.thoth;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.stereotomy.ControlledIdentifier;
import com.hellblazer.delos.stereotomy.KERL;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The current state from the logs of four replicas, of which one can be faulty
 */
public class KeyLogsTest {
    private static final KERL_ UNKNOWN = KERL_.getDefaultInstance();

    private Controller owner;

    @BeforeEach
    public void before() throws Exception {
        owner = new Controller(1);
    }

    @Test
    public void theNewestLogOfAMajority() {
        var first = owner.log();
        owner.id.rotate();
        var second = owner.log();
        owner.id.rotate();
        assertEquals(owner.state(), current(first, second, owner.log()).orElseThrow());
        assertEquals(owner.state(), current(owner.log(), UNKNOWN, first).orElseThrow());
        // not stored yet, as no two honest replicas have it
        assertEquals(state(first), current(UNKNOWN, UNKNOWN, first, owner.log()).orElseThrow());
        assertEquals(owner.state(), current(UNKNOWN, UNKNOWN, owner.log(), first).orElseThrow());
    }

    @Test
    public void anInteractionNeedsAnHonestReplica() throws Exception {
        var old = owner.log();
        owner.interact();
        assertEquals(Optional.empty(), current(old, old, owner.log()).filter(owner.state()::equals));
        assertEquals(Optional.empty(), current(old, owner.log(), UNKNOWN));
        assertEquals(owner.state(), current(old, owner.log(), owner.log()).orElseThrow());
        everyOrder(owner.state(), true, old, owner.log(), owner.log(), owner.log());
    }

    /** With the stolen current key the thief goes on from the event that is stored */
    @Test
    public void noInteractionOfAThiefAfterAStoredEvent() throws Exception {
        var old = owner.log();
        var thief = new Controller(1);
        owner.id.rotate();
        thief.id.rotate();
        assertEquals(owner.state(), thief.state());
        thief.interact();
        everyOrder(owner.state(), false, thief.log(), old, owner.log(), owner.log());
        everyOrder(owner.state(), false, thief.log(), UNKNOWN, owner.log(), owner.log());
        everyOrder(owner.state(), true, thief.log(), owner.log(), owner.log(), owner.log());
    }

    /** A log with a later rotation does not have the interactions that this one supersedes */
    @Test
    public void aRotationIsNoWordForTheInteractionsItSupersedes() throws Exception {
        var old = owner.log();
        var thief = new Controller(1);
        thief.interact();
        owner.id.rotate();
        owner.interact();
        assertEquals(Optional.empty(), current(old, owner.log(), UNKNOWN, thief.log()));
    }

    @Test
    public void lessThanAMajorityTellsNothing() {
        assertEquals(Optional.empty(), current(owner.log(), owner.log()));
        assertEquals(Optional.empty(), current(UNKNOWN, UNKNOWN, UNKNOWN, UNKNOWN));
        assertEquals(Optional.empty(), current());
    }

    /** The owner's rotation is stored, at two honest replicas at least. The others have the thief's, or an older log */
    @Test
    public void noConflictingRotationOnceOneIsStored() throws Exception {
        var old = owner.log();
        var thief = new Controller(1);
        thief.rotateToOtherKeys();
        thief.id.rotate();
        owner.id.rotate();
        everyOrder(owner.state(), false, thief.log(), thief.log(), owner.log(), owner.log());
        everyOrder(owner.state(), false, thief.log(), old, owner.log(), owner.log());
        everyOrder(owner.state(), true, thief.log(), owner.log(), owner.log(), owner.log());
        owner.id.rotate();
        everyOrder(owner.state(), false, thief.log(), thief.log(), owner.log(), owner.log());
    }

    @Test
    public void noConflictingInteractionOnceOneIsStored() throws Exception {
        var old = owner.log();
        var thief = new Controller(1);
        for (int i = 0; i < 3; i++) {
            thief.interact();
        }
        owner.interact();
        everyOrder(owner.state(), false, thief.log(), thief.log(), owner.log(), owner.log());
        everyOrder(owner.state(), false, thief.log(), old, owner.log(), owner.log());
        everyOrder(owner.state(), true, thief.log(), owner.log(), owner.log(), owner.log());
    }

    /** A key that was replaced can still sign interactions */
    @Test
    public void aRotationSupersedesInteractions() throws Exception {
        var thief = new Controller(1);
        for (int i = 0; i < 3; i++) {
            thief.interact();
        }
        owner.id.rotate();
        everyOrder(owner.state(), true, thief.log(), thief.log(), owner.log(), owner.log());
        assertEquals(owner.state(), current(thief.log(), thief.log(), owner.log()).orElseThrow());
        owner.id.rotate();
        assertEquals(owner.state(), current(thief.log(), thief.log(), owner.log()).orElseThrow());
    }

    @Test
    public void twoLogsThatBothGoOnFromAMajorityConflict() throws Exception {
        var old = owner.log();
        var thief = new Controller(1);
        thief.rotateToOtherKeys();
        owner.id.rotate();
        var logs = logs();
        for (var a : List.of(thief.log(), owner.log(), old)) {
            logs.add(a);
        }
        assertEquals(Optional.empty(), logs.add(old));
    }

    @Test
    public void logsThatDoNotProveThemselvesAreLeftOut() throws Exception {
        var old = owner.log();
        var inception = owner.state();
        owner.id.rotate();
        var log = owner.log();
        var other = new Controller(2);
        other.id.rotate();
        var twice = old.toBuilder().addEvents(old.getEvents(0)).build();
        var gap = KERL_.newBuilder().addEvents(log.getEvents(1)).build();
        var rotation = log.getEvents(1).getRotation();
        var signature = old.getEvents(0).getInception().getCommon().getAuthentication();
        var forged = log.toBuilder()
                        .setEvents(1, log.getEvents(1)
                                         .toBuilder()
                                         .setRotation(rotation.toBuilder()
                                                              .setCommon(rotation.getCommon()
                                                                                 .toBuilder()
                                                                                 .setAuthentication(signature))))
                        .build();
        for (var bad : List.of(twice, gap, forged, other.log())) {
            assertEquals(Optional.empty(), current(bad, bad, bad));
            assertEquals(Optional.empty(), current(old, old, bad));
            assertEquals(inception, current(bad, old, old, old).orElseThrow());
        }
    }

    /** @return the first state that the answers tell, in their order */
    private Optional<KeyState> current(KERL_... answers) {
        var logs = logs();
        for (var a : answers) {
            var state = logs.add(a);
            if (state.isPresent()) {
                return state;
            }
        }
        return Optional.empty();
    }

    private void everyOrder(KeyState expected, boolean always, KERL_... answers) {
        for (int a = 0; a < 4; a++) {
            for (int b = 0; b < 4; b++) {
                for (int c = 0; c < 4; c++) {
                    if (a == b || b == c || a == c) {
                        continue;
                    }
                    var state = current(answers[a], answers[b], answers[c], answers[6 - a - b - c]);
                    if (always || state.isPresent()) {
                        assertEquals(expected, state.orElseThrow(), "order: " + a + b + c);
                    }
                }
            }
        }
    }

    private KeyState state(KERL_ log) {
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        log.getEventsList().forEach(e -> kerl.append(ProtobufEventFactory.from(e).event()));
        return kerl.getKeyState(owner.id.getIdentifier());
    }

    private KeyLogs logs() {
        return new KeyLogs(owner.id.getIdentifier(), 3, 1, DigestAlgorithm.DEFAULT);
    }

    /** Controllers with the same seed begin with the same keys */
    private static class Controller {
        private final MemKERL                                        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        private final SecureRandom                                   entropy;
        private final ControlledIdentifier<SelfAddressingIdentifier> id;

        private Controller(int seed) throws Exception {
            entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, (byte) seed });
            id = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        }

        private void interact() {
            id.seal(InteractionSpecification.newBuilder()
                                            .addAllSeals(List.of(Seal.DigestSeal.construct(
                                            DigestAlgorithm.DEFAULT.digest(toString())))));
        }

        private KERL_ log() {
            var log = KERL_.newBuilder();
            kerl.kerl(id.getIdentifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).forEach(log::addEvents);
            return log.build();
        }

        /** The next key is the one that all with this seed have, the one after it is not */
        private void rotateToOtherKeys() {
            entropy.setSeed(new byte[] { 1 });
            id.rotate();
        }

        private KeyState state() {
            return kerl.getKeyState(id.getIdentifier());
        }
    }
}
