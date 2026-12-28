/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.stereotomy;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.Verifiers.Standing;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.event.Seal;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import com.hellblazer.delos.stereotomy.identifier.SelfAddressingIdentifier;
import com.hellblazer.delos.stereotomy.identifier.spec.InteractionSpecification;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.hellblazer.delos.stereotomy.event.protobuf.ProtobufEventFactory;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author hal.hildebrand
 */
public class KnownKeysTest {
    private static final int    ALL       = 100;
    private static final int    OWNER     = 1;
    private static final String STATEMENT = "This is mine";

    private MemKERL    copy;
    private KnownKeys  known;
    private Controller owner;

    @BeforeEach
    public void before() throws Exception {
        copy = new MemKERL(DigestAlgorithm.DEFAULT);
        known = new KnownKeys(copy);
        owner = new Controller(OWNER);
    }

    @Test
    public void aReplacedKeyDoesNotCount() {
        assertTrue(known.verifierFor(owner.identifier()).isEmpty());
        assertTrue(learn(owner));
        var kept = known.verifierFor(owner.identifier()).orElseThrow();
        var old = owner.sign();
        assertTrue(kept.verify(old, STATEMENT));

        owner.id.rotate();
        assertFalse(kept.verify(owner.sign(), STATEMENT), "the rotation is not known yet");
        assertTrue(learn(owner));
        assertTrue(kept.verify(owner.sign(), STATEMENT));
        assertFalse(kept.verify(old, STATEMENT));
        assertEquals(copy.getKeyState(owner.identifier()).getKeys(), kept.getKeys());
    }

    @Test
    public void whereAnEstablishmentEventStands() throws Exception {
        var first = owner.establishment();
        assertEquals(Standing.UNKNOWN, known.standing(owner.identifier(), first));
        learn(owner);
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), first));
        owner.interact();
        assertFalse(learn(owner));
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), first));

        owner.id.rotate();
        var second = owner.establishment();
        assertEquals(Standing.LATER, known.standing(owner.identifier(), second));
        learn(owner);
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), second));
        assertEquals(Standing.REPLACED, known.standing(owner.identifier(), first));

        assertEquals(Standing.LATER, known.standing(owner.identifier(), new EstablishmentSeal(7, second.digest())));
        assertEquals(Standing.REPLACED, known.standing(owner.identifier(), new EstablishmentSeal(1, second.digest())));
    }

    @Test
    public void aSignatureTellsWhetherItsKeysAreKnown() {
        var id = owner.identifier();
        var first = owner.sign();
        assertFalse(known.isMadeWithKnownKeys(id, first), "nothing is known yet");
        learn(owner);
        assertTrue(known.isMadeWithKnownKeys(id, first));
        owner.id.rotate();
        var second = owner.sign();
        assertFalse(known.isMadeWithKnownKeys(id, second), "the rotation is not known yet");
        learn(owner);
        assertTrue(known.isMadeWithKnownKeys(id, second));
        assertFalse(known.isMadeWithKnownKeys(id, first), "its keys are replaced");
        owner.interact();
        learn(owner);
        assertTrue(known.isMadeWithKnownKeys(id, second), "an interaction leaves the keys as they are");
        assertTrue(known.isMadeWithKnownKeys(id, owner.sign()));
    }

    /** The other one has the next key too and commits to another one after it */
    @Test
    public void theFirstRotationIsKept() throws Exception {
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        assertNotEquals(owner.establishment(), thief.establishment());
        learn(owner);
        assertFalse(learn(thief));
        assertEquals(Optional.of(owner.establishment()), known.establishment(owner.identifier()));
        assertEquals(Standing.REPLACED, known.standing(owner.identifier(), thief.establishment()));
    }

    /** A thief has stored interactions here. That of the owner is refused, but the rotation comes before all of them */
    @Test
    public void aRotationIsTakenAfterAnEventThatIsRefused() throws Exception {
        var thief = new Controller(OWNER);
        thief.interact();
        thief.interact();
        learn(thief);
        var interacting = new Controller(OWNER);
        interacting.interact();
        owner.id.rotate();
        var log = KERL_.newBuilder()
                       .addEvents(interacting.log().getEvents(1))
                       .addEvents(owner.log().getEvents(1))
                       .build();
        assertTrue(known.learn(owner.identifier(), log));
        assertEquals(Optional.of(owner.establishment()), known.establishment(owner.identifier()));
    }

    @Test
    public void aStrangerIsKeptOnlyOnceAViewInstallsIt() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
        assertTrue(known.verifierFor(id).orElseThrow().verify(owner.sign(), STATEMENT));
        assertEquals(1, known.eventsAfter(id, null, ALL).getEventsCount());
        assertNull(copy.getKeyState(id));

        // it may rotate before that
        owner.id.rotate();
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));

        known.keep(List.of(id, new Controller(OWNER + 1).identifier()));
        assertEquals(1, copy.getKeyState(id).getLastEstablishmentEvent().getSequenceNumber().longValue());
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));

        owner.id.rotate();
        assertTrue(learn(owner));
        assertEquals(2, copy.getKeyState(id).getLastEstablishmentEvent().getSequenceNumber().longValue());
    }

    @Test
    public void aStrangerIsComparedWithWhatOthersHave() throws Exception {
        var id = owner.identifier();
        var verdict = new AtomicReference<>(Verdict.RETRY);
        var compared = new AtomicInteger();
        known = new KnownKeys(copy, (_, _) -> {
            compared.incrementAndGet();
            return verdict.get();
        });
        assertEquals(Verdict.RETRY, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));
        verdict.set(Verdict.REFUSE);
        assertEquals(Verdict.REFUSE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));

        verdict.set(Verdict.TAKE);
        assertEquals(Verdict.REFUSE, known.meet(new Controller(OWNER + 1).identifier(), owner.log(), saidBy(owner)));
        assertEquals(Verdict.REFUSE, known.meet(id, KERL_.getDefaultInstance(), saidBy(owner)));
        assertEquals(2, compared.get(), "what is not valid in itself needs no comparison");
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(3, compared.get(), "only the first sight is compared");
    }

    /** With the replaced key of one that is known here */
    @Test
    public void whatIsKnownIsNotMetAgain() throws Exception {
        var thief = new Controller(OWNER);
        known = new KnownKeys(copy, (_, _) -> fail("nobody has to be asked"));
        owner.id.rotate();
        learn(owner);
        thief.rotateToOtherKeys();
        known.meet(owner.identifier(), thief.log(), saidBy(thief));
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), owner.establishment()));
        assertEquals(Standing.REPLACED, known.standing(owner.identifier(), thief.establishment()));
    }

    /** Whoever has a key that was revealed may come first, before the replicas have the log of the owner */
    @Test
    public void aStrangerIsComparedAgainWhenAnotherLogComes() throws Exception {
        var id = owner.identifier();
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        var refused = new AtomicReference<KERL_>();
        known = new KnownKeys(copy, (_, log) -> log.equals(refused.get()) ? Verdict.REFUSE : Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, thief.log(), saidBy(thief)));
        assertEquals(Verdict.REFUSE, known.meet(id, owner.log(), saidBy(owner)), "nobody can tell which is right");
        assertEquals(Standing.CURRENT, known.standing(id, thief.establishment()));

        refused.set(thief.log());
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
        assertEquals(Verdict.REFUSE, known.meet(id, thief.log(), saidBy(thief)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    @Test
    public void whileTheOneHeldCannotBeComparedTheOtherTriesAgain() throws Exception {
        var id = owner.identifier();
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        var ofThief = new AtomicReference<>(Verdict.TAKE);
        known = new KnownKeys(copy, (_, log) -> log.equals(thief.log()) ? ofThief.get() : Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, thief.log(), saidBy(thief)));
        ofThief.set(Verdict.RETRY);
        assertEquals(Verdict.RETRY, known.meet(id, owner.log(), saidBy(owner)));
        assertFalse(known.compareAgain(id));
        assertEquals(Standing.CURRENT, known.standing(id, thief.establishment()));
        ofThief.set(Verdict.REFUSE);
        assertTrue(known.compareAgain(id));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));
        assertFalse(known.compareAgain(id));
    }

    /** The answer is about the log that was compared, and not about the one that took its place meanwhile */
    @Test
    public void whatIsLearnedDuringAComparisonIsComparedToo() throws Exception {
        var id = owner.identifier();
        var first = owner.log();
        var refused = new AtomicBoolean();
        known = new KnownKeys(copy, (_, log) -> {
            if (!refused.get() || !log.equals(first)) {
                return Verdict.TAKE;
            }
            known.learn(id, owner.log());
            return Verdict.REFUSE;
        });
        assertEquals(Verdict.TAKE, known.meet(id, first, saidBy(owner)));
        owner.id.rotate();
        refused.set(true);
        assertFalse(known.compareAgain(id));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    @Test
    public void whatOthersAgreeOnTakesThePlaceOfAStranger() throws Exception {
        var id = owner.identifier();
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, thief.log(), saidBy(thief)));
        assertFalse(known.adopt(id, KERL_.getDefaultInstance()));
        assertTrue(known.adopt(id, owner.log()));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    @Test
    public void strangersDoNotTakeAllMemory() throws Exception {
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE, 4 * owner.log().getSerializedSize() + 40);
        var second = new Controller(OWNER + 1);
        var third = new Controller(OWNER + 2);
        var others = List.of(second, third, new Controller(OWNER + 3), new Controller(OWNER + 4));
        for (var c : List.of(owner, others.get(0), others.get(1), others.get(2), others.get(3))) {
            assertEquals(Verdict.TAKE, known.meet(c.identifier(), c.log(), saidBy(c)));
            assertEquals(Standing.CURRENT, known.standing(c.identifier(), c.establishment()));
        }
        assertEquals(Standing.UNKNOWN, known.standing(owner.identifier(), owner.establishment()));
        assertEquals(Standing.CURRENT, known.standing(second.identifier(), second.establishment()));
        assertEquals(Verdict.TAKE, known.meet(owner.identifier(), owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), owner.establishment()));
    }

    @Test
    public void largeLogsDoNotPushOutTheOthers() throws Exception {
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE, 100 * owner.log().getSerializedSize());
        assertEquals(Verdict.TAKE, known.meet(owner.identifier(), owner.log(), saidBy(owner)));
        for (int i = 1; i <= 8; i++) {
            var large = new Controller(OWNER + i);
            while (large.log().getSerializedSize() < 20 * owner.log().getSerializedSize()) {
                large.interact();
            }
            assertEquals(Verdict.TAKE, known.meet(large.identifier(), large.log(), saidBy(large)));
            assertEquals(Standing.CURRENT, known.standing(large.identifier(), large.establishment()));
        }
        assertEquals(Standing.CURRENT, known.standing(owner.identifier(), owner.establishment()));
    }

    /** It may have made room for others when its later keys come, and nobody has compared this log */
    @Test
    public void oneThatIsNotKnownIsNotLearned() {
        var id = owner.identifier();
        assertFalse(known.learn(id, _ -> owner.log()));
        assertNull(copy.getKeyState(id));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));
    }

    /** Else one that passes on a note could bring another log for it, and that of the owner would be refused after it */
    @Test
    public void theLogOfAStrangerHasToVerifyWhatItSaid() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        thief.rotateToOtherKeys();
        assertEquals(Verdict.REFUSE, known.meet(id, thief.log(), saidBy(owner)));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    @Test
    public void theLogOfAStrangerComesInParts() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        for (int i = 0; i < 5; i++) {
            owner.interact();
        }
        owner.id.rotate();
        var other = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT));
        other.learn(id, owner.log());
        var asked = new AtomicInteger();
        assertEquals(Verdict.TAKE, known.meet(id, after -> {
            asked.incrementAndGet();
            return other.eventsAfter(id, after, 3);
        }, saidBy(owner)));
        assertEquals(4, asked.get());
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    /** One that sends the same again, or a little each time, is not asked forever */
    @Test
    public void aSourceWithoutAnEndIsLeft() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        var asked = new AtomicInteger();
        assertEquals(Verdict.REFUSE, known.meet(id, _ -> {
            asked.incrementAndGet();
            return owner.log();
        }, saidBy(owner)));
        assertEquals(2, asked.get());

        asked.set(0);
        assertEquals(Verdict.REFUSE, known.meet(id, _ -> {
            assertTrue(asked.incrementAndGet() < 1_000, "asked forever");
            owner.interact();
            return KERL_.newBuilder().addEvents(owner.log().getEvents(asked.get() - 1)).build();
        }, saidBy(owner)));
        assertEquals(Standing.UNKNOWN, known.standing(id, owner.establishment()));
    }

    /** What a stranger adds later counts too */
    @Test
    public void aStrangerDoesNotGrowWithoutLimit() throws Exception {
        var id = owner.identifier();
        var first = owner.establishment();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE, 12 * owner.log().getSerializedSize());
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        for (int i = 0; i < 20; i++) {
            owner.interact();
        }
        assertEquals(Verdict.REFUSE, known.meet(id, owner.log(), saidBy(owner)));
        owner.id.rotate();
        assertFalse(learn(owner));
        assertEquals(Standing.CURRENT, known.standing(id, first));
        assertEquals(Verdict.REFUSE, new KnownKeys(copy, (_, _) -> Verdict.TAKE,
                                                   2 * owner.log().getSerializedSize()).meet(id, owner.log(),
                                                                                             saidBy(owner)),
                     "one may not take the place of all others");
    }

    /** It could go on forever, whether the one it is about is a stranger or not */
    @Test
    public void nobodyIsAskedForeverAboutLaterKeys() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        known.meet(id, owner.log(), saidBy(owner));
        for (int i = 0; i < 2; i++) {
            var asked = new AtomicInteger();
            var next = owner.log().getEventsCount();
            assertFalse(known.learn(id, _ -> {
                assertTrue(asked.incrementAndGet() < 1_000, "asked forever");
                owner.interact();
                return KERL_.newBuilder().addEvents(owner.log().getEvents(next + asked.get() - 1)).build();
            }));
            assertTrue(asked.get() > 1);
            owner = new Controller(OWNER);
            known.keep(List.of(id));
        }
    }

    /** The copy has other interactions, so it refuses these until the rotation comes. They are not tried each time */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void whatIsRefusedIsNotTriedWithEachAnswer(boolean rotations) throws Exception {
        var tried = new AtomicInteger();
        copy = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                tried.incrementAndGet();
                return super.append(event);
            }
        };
        known = new KnownKeys(copy);
        var thief = new Controller(OWNER);
        thief.interact();
        learn(thief);
        tried.set(0);
        var forger = new Controller(OWNER);
        var asked = new AtomicInteger();
        assertFalse(known.learn(owner.identifier(), _ -> {
            asked.incrementAndGet();
            var next = forger.log().getEventsCount();
            if (rotations) {
                forger.id.rotate();
            }
            forger.interact();
            var answer = KERL_.newBuilder();
            forger.log().getEventsList().stream().skip(next).forEach(answer::addEvents);
            if (rotations) {
                answer.getEventsBuilder(0).getRotationBuilder().getCommonBuilder().clearAuthentication();
            }
            return answer.build();
        }));
        assertEquals(rotations ? 1 : 100, asked.get(), "asked");
        assertTrue(tried.get() <= 3, "tried: " + tried);
    }

    /** An event that cannot be read is left out, and the others are taken */
    @Test
    public void whatCannotBeReadIsLeftOut() throws Exception {
        learn(owner);
        owner.interact();
        owner.id.rotate();
        var log = owner.log();
        var unreadable = log.getEvents(2).toBuilder();
        unreadable.getRotationBuilder().getSpecificationBuilder().getHeaderBuilder().setIlk("nonsense");
        var answer = KERL_.newBuilder()
                          .addEvents(log.getEvents(1))
                          .addEvents(unreadable)
                          .addEvents(log.getEvents(2))
                          .build();
        assertTrue(known.learn(owner.identifier(), _ -> answer));
        assertEquals(Optional.of(owner.establishment()), known.establishment(owner.identifier()));
    }

    /** Whoever has the next key too is refused, whether the log is presented or learned */
    @Test
    public void theFirstLogOfAStrangerIsKept() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        var before = owner.log();
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        known.meet(id, owner.log(), saidBy(owner));
        known.meet(id, thief.log(), saidBy(thief));
        assertFalse(learn(thief));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));

        known.meet(id, before, _ -> true);
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()), "an older one takes nothing back");
        owner.id.rotate();
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    @Test
    public void oneThatCannotBeStoredStaysAStranger() {
        var id = owner.identifier();
        var full = new AtomicBoolean(true);
        copy = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                if (full.get()) {
                    throw new IllegalStateException("disk full");
                }
                return super.append(event);
            }
        };
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        known.meet(id, owner.log(), saidBy(owner));
        assertThrows(IllegalStateException.class, () -> known.keep(List.of(id)));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
        full.set(false);
        known.keep(List.of(id));
        assertNotNull(copy.getKeyState(id));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    /** The copy has a part of the log then, and later keys can come before the rest is stored */
    @Test
    public void oneThatIsStoredInPartGoesOn() {
        var id = owner.identifier();
        var left = new AtomicInteger(1);
        copy = new MemKERL(DigestAlgorithm.DEFAULT) {
            @Override
            public KeyState append(KeyEvent event) {
                if (left.getAndDecrement() <= 0) {
                    throw new IllegalStateException("disk full");
                }
                return super.append(event);
            }
        };
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        owner.id.rotate();
        known.meet(id, owner.log(), saidBy(owner));
        assertThrows(IllegalStateException.class, () -> known.keep(List.of(id)));
        assertNotNull(copy.getKeyState(id));

        owner.id.rotate();
        assertTrue(learn(owner));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
        owner.id.rotate();
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        known.adopt(id, owner.log());
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
        left.set(100);
        known.keep(List.of(id));
        assertEquals(3, copy.getKeyState(id).getSequenceNumber().intValue());
    }

    /** What the copy has is first, and the other one does not stay for that */
    @Test
    public void aStrangerThatTheCopyRefusesIsDropped() throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        var thief = new Controller(OWNER);
        owner.id.rotate();
        thief.rotateToOtherKeys();
        known.meet(id, thief.log(), saidBy(thief));
        owner.kerl.kerl(id).forEach(e -> copy.append(e.event()));
        known.keep(List.of(id));
        assertEquals(Standing.CURRENT, known.standing(id, owner.establishment()));
    }

    /** A rotation can follow an interaction that is not the one before it in the log */
    @Test
    public void eachEventOfAStrangerFollowsTheOneBefore() throws Exception {
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        var other = new Controller(OWNER);
        other.interact();
        owner.interact();
        owner.id.rotate();
        var log = owner.log().toBuilder().setEvents(1, other.log().getEvents(1)).build();
        assertNotEquals(owner.log(), log);
        assertEquals(Verdict.REFUSE, known.meet(owner.identifier(), log, _ -> true));
        assertEquals(Verdict.TAKE, known.meet(owner.identifier(), owner.log(), _ -> true));
    }

    /** Somebody may still have its verifier */
    @Test
    public void aStrangerThatIsGoneVerifiesNothing() throws Exception {
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE, 4 * owner.log().getSerializedSize() + 40);
        known.meet(owner.identifier(), owner.log(), saidBy(owner));
        var verifier = known.verifierFor(owner.identifier()).orElseThrow();
        assertTrue(verifier.verify(owner.sign(), STATEMENT));
        for (int i = 1; i < 5; i++) {
            var other = new Controller(OWNER + i);
            known.meet(other.identifier(), other.log(), saidBy(other));
        }
        assertFalse(verifier.verify(owner.sign(), STATEMENT));
        assertTrue(verifier.getKeys().isEmpty());
    }

    private static Predicate<Verifiers> saidBy(Controller owner) {
        var signature = owner.sign();
        return verifiers -> verifiers.verifierFor(owner.identifier()).orElseThrow().verify(signature, STATEMENT);
    }

    @Test
    public void theEventsOfAnotherAreNotTaken() throws Exception {
        assertFalse(known.learn(new Controller(OWNER + 1).identifier(), owner.log()));
        assertTrue(known.establishment(owner.identifier()).isEmpty());
        assertFalse(known.learn(owner.identifier(), KERL_.getDefaultInstance()));
    }

    @Test
    public void theEventsThatTheKeysNeed() {
        assertEquals(0, known.eventsAfter(owner.identifier(), null, ALL).getEventsCount());
        learn(owner);
        var first = owner.establishment().digest();
        assertEquals(0, known.eventsAfter(owner.identifier(), first, ALL).getEventsCount());
        owner.interact();
        owner.id.rotate();
        owner.id.rotate();
        owner.interact(); // tells nothing of the keys
        learn(owner);

        var after = known.eventsAfter(owner.identifier(), first, ALL).getEventsList();
        assertEquals(owner.log().getEventsList().subList(1, 4).stream().map(e -> e.getEventCase()).toList(),
                     after.stream().map(e -> e.getEventCase()).toList());
        assertEquals(after.subList(0, 2), known.eventsAfter(owner.identifier(), first, 2).getEventsList());
        assertEquals(4, known.eventsAfter(owner.identifier(), null, ALL).getEventsCount());
        assertEquals(4, known.eventsAfter(owner.identifier(), Digest.NONE, ALL).getEventsCount());

        var other = new KnownKeys(new MemKERL(DigestAlgorithm.DEFAULT));
        assertTrue(other.learn(owner.identifier(), known.eventsAfter(owner.identifier(), null, ALL)));
        assertEquals(Optional.of(owner.establishment()), other.establishment(owner.identifier()));
    }

    @Test
    public void theKeysAreFoundAfterManyEvents() throws Exception {
        learn(owner);
        for (int i = 0; i < 7; i++) {
            owner.interact();
        }
        owner.id.rotate();
        var source = new KnownKeys(owner.kerl);
        assertTrue(known.learn(owner.identifier(), after -> source.eventsAfter(owner.identifier(), after, 3)));
        assertEquals(Optional.of(owner.establishment()), known.establishment(owner.identifier()));
        assertFalse(known.learn(owner.identifier(), after -> source.eventsAfter(owner.identifier(), after, 3)));

        owner.interact();
        var asked = new AtomicInteger();
        assertFalse(known.learn(owner.identifier(), after -> {
            assertTrue(asked.incrementAndGet() < 3, "one that repeats itself is asked forever");
            return owner.log();
        }));

        // each goes on from the one before, but the copy has another event at the first place
        var thief = new Controller(OWNER);
        asked.set(0);
        assertFalse(known.learn(owner.identifier(), after -> {
            assertTrue(asked.incrementAndGet() < 3, "one that makes up events is asked forever");
            thief.interact();
            return KERL_.newBuilder().addEvents(thief.log().getEvents(asked.get())).build();
        }));
    }

    /** Whether a view has taken it in, or not yet */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void oneThatIsFarBehindGetsAllThatItNeeds(boolean kept) throws Exception {
        var id = owner.identifier();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        if (kept) {
            known.keep(List.of(id));
        }
        for (int i = 0; i < 10; i++) {
            owner.interact();
            owner.id.rotate();
        }
        var source = new KnownKeys(owner.kerl);
        assertEquals(Verdict.TAKE, known.meet(id, after -> source.eventsAfter(id, after, 3), saidBy(owner)));
        assertEquals(Optional.of(owner.establishment()), known.establishment(id));
    }

    /** The rotation follows the interactions of the owner, and the copy has others in their place */
    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 3, ALL })
    public void aRotationComesWithTheInteractionsBeforeIt(int limit) throws Exception {
        var thief = new Controller(OWNER);
        for (int i = 0; i < 4; i++) {
            thief.interact();
        }
        learn(thief);
        for (int i = 0; i < 3; i++) {
            owner.interact();
        }
        owner.id.rotate();
        var source = new KnownKeys(owner.kerl);
        assertTrue(known.learn(owner.identifier(), after -> source.eventsAfter(owner.identifier(), after, limit)));
        assertEquals(Optional.of(owner.establishment()), known.establishment(owner.identifier()));
        assertEquals(owner.log().getEventsList(), known.eventsAfter(owner.identifier(), null, ALL).getEventsList());
    }

    /** The same if they come at once, and if the identifier was a stranger while the copy got the others */
    @Test
    public void whatIsKeptReplacesTheInteractionsOfAnother() throws Exception {
        var id = owner.identifier();
        for (int i = 0; i < 2; i++) {
            owner.interact();
        }
        owner.id.rotate();
        known = new KnownKeys(copy, (_, _) -> Verdict.TAKE);
        assertEquals(Verdict.TAKE, known.meet(id, owner.log(), saidBy(owner)));
        var thief = new Controller(OWNER);
        thief.interact();
        thief.log().getEventsList().forEach(e -> copy.append(ProtobufEventFactory.from(e).event()));
        known.keep(List.of(id));
        assertEquals(Optional.of(owner.establishment()), known.establishment(id));
        assertEquals(owner.log().getEventsList(), known.eventsAfter(id, null, ALL).getEventsList());
    }

    private boolean learn(Controller controller) {
        return known.learn(controller.identifier(), controller.log());
    }

    /** Those with one seed have the same identifier and the same next key */
    private static class Controller {
        private final SecureRandom                                   entropy;
        private final ControlledIdentifier<SelfAddressingIdentifier> id;
        private final MemKERL                                        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        private       int                                            interactions;

        private Controller(int seed) throws Exception {
            entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, (byte) seed });
            id = new StereotomyImpl(new MemKeyStore(), kerl, entropy).newIdentifier();
        }

        private EstablishmentSeal establishment() {
            return new KnownKeys(kerl).establishment(identifier()).orElseThrow();
        }

        private SelfAddressingIdentifier identifier() {
            return id.getIdentifier();
        }

        private void interact() {
            var seal = Seal.DigestSeal.construct(DigestAlgorithm.DEFAULT.digest(toString() + interactions++));
            id.seal(InteractionSpecification.newBuilder().addAllSeals(List.of(seal)));
        }

        private KERL_ log() {
            var log = KERL_.newBuilder();
            kerl.kerl(identifier()).stream().map(KERL.EventWithAttachments::toKeyEvente).forEach(log::addEvents);
            return log.build();
        }

        private void rotateToOtherKeys() {
            entropy.setSeed(new byte[] { 1 });
            id.rotate();
        }

        private JohnHancock sign() {
            return id.getSigner().sign(STATEMENT);
        }
    }
}
