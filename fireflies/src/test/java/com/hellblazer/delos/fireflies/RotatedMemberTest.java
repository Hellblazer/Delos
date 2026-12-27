/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.context.DynamicContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.fireflies.proto.EstablishedBy;
import com.hellblazer.delos.fireflies.proto.Join;
import com.hellblazer.delos.fireflies.proto.KeyEventsAfter;
import com.hellblazer.delos.fireflies.proto.Note;
import com.hellblazer.delos.fireflies.proto.SignedNote;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.event.KeyEvent;
import com.hellblazer.delos.stereotomy.KeyState;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.EventValidation;
import com.hellblazer.delos.stereotomy.FirstSight;
import com.hellblazer.delos.stereotomy.FirstSight.Verdict;
import com.hellblazer.delos.stereotomy.KnownKeys;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.delos.utils.Utils;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Members whose keys are replaced while the view runs. Each has its own copy of the key logs, and starts with the
 * inceptions of all
 *
 * @author hal.hildebrand
 */
public class RotatedMemberTest {
    private static final int CARDINALITY = 5;

    /** What each member finds when it compares the log of a stranger with those of others */
    private volatile FirstSight strangers = (_, _) -> Verdict.REFUSE;

    /** The place of a member that never gets enough answers to take a log. It can still find that one is false */
    private volatile int cannotCompare = -1;
    private volatile int cannotStore = -1; // the index of one whose copy takes nothing

    private final List<Runnable>                   closing = new ArrayList<>();
    private final List<MemKERL>                    copies  = new ArrayList<>();
    private final List<KnownKeys>                  known   = new ArrayList<>();
    private final List<ControlledIdentifierMember> members = new ArrayList<>();
    private final List<View>                       views   = new ArrayList<>();
    private       ExecutorService                  executor;

    @AfterEach
    public void after() {
        views.forEach(View::stop);
        closing.forEach(Runnable::run);
        executor.shutdown();
    }

    @BeforeEach
    public void before() throws Exception {
        executor = Executors.newVirtualThreadPerTaskExecutor();
        var prefix = UUID.randomUUID().toString();
        var gatewayPrefix = UUID.randomUUID().toString();
        for (int i = 0; i < CARDINALITY; i++) {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 1, (byte) i });
            members.add(new ControlledIdentifierMember(
            new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier()));
        }
        for (var member : members) {
            var comms = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder(), executor);
            var gateway = new LocalServer(gatewayPrefix, member).router(ServerConnectionCache.newBuilder(), executor);
            comms.start();
            gateway.start();
            closing.add(() -> {
                comms.close(Duration.ofSeconds(0));
                gateway.close(Duration.ofSeconds(0));
            });
            var index = copies.size();
            var copy = new MemKERL(DigestAlgorithm.DEFAULT) {
                @Override
                public KeyState append(KeyEvent event) {
                    if (index == cannotStore) {
                        throw new IllegalStateException("disk full");
                    }
                    return super.append(event);
                }
            };
            copies.add(copy);
            var keys = new KnownKeys(copy, (id, log) -> {
                var verdict = strangers.compare(id, log);
                return index == cannotCompare && verdict == Verdict.TAKE ? Verdict.RETRY : verdict;
            });
            known.add(keys);
            DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                                .setBias(3)
                                                                .setpByz(0.1)
                                                                .setCardinality(CARDINALITY)
                                                                .build();
            views.add(new View(context, member, "0", EventValidation.NONE, keys, comms, Parameters.newBuilder().build(),
                               gateway, DigestAlgorithm.DEFAULT, null));
        }
    }

    /** Nobody knows another one. One has replaced its keys before, which only itself knows */
    @Test
    public void strangersFormAView() throws Exception {
        strangers = (_, _) -> Verdict.TAKE;
        members.get(2).getIdentifier().rotate();
        form();
        assertTrue(Utils.waitForCondition(30_000, () -> known.stream()
                                                            .allMatch(k -> members.stream()
                                                                                  .allMatch(m -> knows(k, m)))),
                   "some do not know the keys of all");
        // Once they are members they are no strangers any more
        assertTrue(Utils.waitForCondition(30_000, () -> copies.stream()
                                                             .allMatch(c -> members.stream()
                                                                                   .allMatch(m -> c.getKeyState(
                                                                                   m.getIdentifier()
                                                                                    .getIdentifier()) != null))),
                   "the logs of some are not kept");
    }

    @Test
    public void whatCouldNotBeStoredIsStoredLater() throws Exception {
        strangers = (_, _) -> Verdict.TAKE;
        cannotStore = 1;
        form();
        var copy = copies.get(1);
        var last = members.getLast().getIdentifier().getIdentifier();
        assertTrue(Utils.waitForCondition(30_000, () -> knows(known.get(1), members.getLast())));
        assertNull(copy.getKeyState(last));
        cannotStore = -1;
        assertTrue(Utils.waitForCondition(30_000, () -> members.stream()
                                                               .allMatch(m -> copy.getKeyState(m.getIdentifier()
                                                                                                .getIdentifier())
                                                               != null)), "a restart would forget some");
    }

    /** Else it would be refused forever: the observers know only the keys that it had before */
    @Test
    public void aKnownMemberJoinsWithNewKeys() throws Exception {
        introduce();
        members.getLast().getIdentifier().rotate();
        form();
        assertTrue(known.stream().allMatch(k -> knows(k, members.getLast())));
    }

    /** The others take one that joins later. No gateway sends its log to those that are members already */
    @Test
    public void whoCannotCompareGoesByItsSuccessors() throws Exception {
        strangers = (_, _) -> Verdict.TAKE;
        formWithoutLast();
        cannotCompare = 1;
        joinLast();
        assertTrue(Utils.waitForCondition(30_000, () -> knows(known.get(1), members.getLast())),
                   "it does not know the keys of the one that joined");
        assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                             .allMatch(v -> v.getContext().activeCount()
                                                             == CARDINALITY)), "one was voted out");
    }

    /**
     * It came before the others had the log of the owner. One of the members cannot take that of the owner when it
     * joins, so it still has the false one when the view installs it
     */
    @Test
    public void aFalseLogThatIsHeldGivesWayToThatOfTheOneThatJoins() throws Exception {
        var member = members.getLast();
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 6, 1, CARDINALITY - 1 });
        var thief = new ControlledIdentifierMember(
        new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier());
        assertEquals(member.getId(), thief.getId());
        entropy.setSeed(new byte[] { 1 });
        thief.getIdentifier().rotate();
        member.getIdentifier().rotate();
        var stolen = thief.kerl();

        strangers = (_, _) -> Verdict.TAKE;
        formWithoutLast();
        for (var keys : known.subList(1, CARDINALITY - 1)) {
            assertEquals(Verdict.TAKE, keys.meet(member.getIdentifier().getIdentifier(), stolen, _ -> true));
        }
        strangers = (_, log) -> log.equals(stolen) ? Verdict.REFUSE : Verdict.TAKE;
        cannotCompare = 1;
        joinLast();
        assertTrue(Utils.waitForCondition(30_000, () -> known.stream().allMatch(k -> knows(k, member))),
                   "some have the false keys");
        assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                             .allMatch(v -> v.getContext().activeCount()
                                                             == CARDINALITY)), "one was voted out");
    }

    /** The first answers do not tell enough */
    @Test
    public void aJoinIsTriedAgainWhenTheKeysCannotBeCompared() throws Exception {
        var asked = new AtomicInteger();
        strangers = (_, _) -> asked.incrementAndGet() <= 3 ? Verdict.RETRY : Verdict.TAKE;
        form();
        assertTrue(asked.get() > 3);
    }

    /** An observer that the joiner did not ask itself has its keys from the one that passes the join on */
    @Test
    public void anObserverIsGivenTheKeysOfTheJoiner() throws Exception {
        strangers = (_, _) -> Verdict.TAKE;
        var view = lone(views.getFirst());
        var service = view.new Service();
        var observer = members.getFirst().getId();
        var joiner = members.getLast();
        var join = Join.newBuilder()
                       .setView(view.currentView().toDigeste())
                       .setNote(views.getLast().getNode().getNote().getWrapped());
        var refused = assertThrows(StatusRuntimeException.class, () -> service.enjoin(join.build(), observer));
        assertEquals(Status.Code.INVALID_ARGUMENT, refused.getStatus().getCode());

        try {
            service.enjoin(join.setKeys(joiner.kerl()).build(), observer);
        } catch (StatusRuntimeException e) {
            assertNotEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode(), "its note is of another view");
        }
        assertTrue(knows(known.getFirst(), joiner));
    }

    @Test
    public void oneWithConflictingKeysIsNotAdmitted() throws Exception {
        var refused = members.getLast().getIdentifier().getIdentifier();
        strangers = (id, _) -> id.equals(refused) ? Verdict.REFUSE : Verdict.TAKE;
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        lone(views.getFirst());
        var joined = new CountDownLatch(CARDINALITY - 2);
        var last = new CountDownLatch(1);
        views.getLast().start(last::countDown, Duration.ofMillis(5), seeds);
        views.subList(1, CARDINALITY - 1).forEach(v -> v.start(joined::countDown, Duration.ofMillis(5), seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
        assertFalse(last.await(2, TimeUnit.SECONDS));
        assertTrue(known.getFirst().establishment(refused).isEmpty());
        assertEquals(CARDINALITY - 1, views.getFirst().getContext().activeCount());
    }

    private static boolean knows(KnownKeys keys, ControlledIdentifierMember member) {
        return keys.establishment(member.getIdentifier().getIdentifier())
                   .equals(Optional.of(EstablishmentSeal.of(member.getEvent(), DigestAlgorithm.DEFAULT)));
    }

    /** Nobody but the member has the rotation when it makes its note */
    @Test
    public void allTakeTheNoteWithTheNewKeys() throws Exception {
        start();
        var view = views.getFirst().getCurrentViewId();
        var rotated = members.getLast();
        var thief = rotated.getIdentifier().getSigner();
        var old = views.getLast().getNode().getNote();

        rotated.getIdentifier().rotate();
        var node = views.getLast().getNode();
        // It does so by itself, soon
        assertTrue(Utils.waitForCondition(30_000, () -> node.getNote().getEstablishment().sequenceNumber() == 1));
        assertEquals(0, node.getNote().getEpoch());
        var others = views.subList(0, CARDINALITY - 1);
        assertTrue(Utils.waitForCondition(30_000, () -> others.stream()
                                                             .map(v -> noteOf(v, rotated))
                                                             .allMatch(n -> n.getEstablishment().sequenceNumber()
                                                             == 1)), "the new note is not everywhere");
        for (var keys : known) {
            assertEquals(node.getNote().getEstablishment(),
                         keys.establishment(rotated.getIdentifier().getIdentifier()).orElseThrow());
        }

        var stolen = note(old, thief, Long.MAX_VALUE - 1, "elsewhere", old.getEstablishment());
        var renamed = note(old, thief, Long.MAX_VALUE - 1, "elsewhere", node.getNote().getEstablishment());
        for (var v : others) {
            assertFalse(v.addToView(stolen));
            assertFalse(v.addToView(renamed));
        }
        assertFalse(views.getLast().addToView(stolen));
        assertEquals("0", node.getNote().getEndpoint());
        views.forEach(v -> assertEquals(CARDINALITY, v.getContext().activeCount()));
        views.forEach(v -> assertEquals(view, v.getCurrentViewId()));
    }

    /** The owner says nothing after its rotation, and only one member has it */
    @Test
    public void aMemberThatPassesOnAnOldNoteIsToldOfTheRotation() throws Exception {
        rotatesUnheard(false);
    }

    /** Whoever has it does not take part in what concerns the owner any more */
    @Test
    public void alsoByAMemberThatShunnedTheOwner() throws Exception {
        rotatesUnheard(true);
    }

    private void rotatesUnheard(boolean shunned) throws Exception {
        start();
        var rotated = members.getLast();
        var id = rotated.getIdentifier().getIdentifier();
        rotated.getIdentifier().rotate();
        var now = EstablishmentSeal.of(rotated.getEvent(), DigestAlgorithm.DEFAULT);
        if (shunned) {
            for (var name : List.of("shunned", "banned")) { // for what it did, or its next note would end it
                var field = View.class.getDeclaredField(name);
                field.setAccessible(true);
                ((Set<Digest>) field.get(views.get(1))).add(rotated.getId());
            }
        }
        assertTrue(known.get(1).learn(id, rotated.kerl()));
        assertTrue(Utils.waitForCondition(30_000, () -> known.stream()
                                                            .allMatch(k -> k.establishment(id)
                                                                            .orElseThrow()
                                                                            .equals(now))),
                   "some still take the old key");
        // The owner heard of it from the others, before it made a note
        assertTrue(Utils.waitForCondition(30_000, () -> now.equals(
        views.getLast().getNode().getNote().getEstablishment())), "the owner has no note that the others take");
    }

    /** With other verifiers the others may take what the member did not sign, and it has to answer that */
    @Test
    public void aMemberAnswersWhatTheOthersTake() throws Exception {
        var view = loneWithoutLogs(members.getFirst());
        var node = view.getNode();
        var forged = note(node.getNote(), members.getLast().getIdentifier().getSigner(), 7, "elsewhere",
                          new EstablishmentSeal(-1, node.getNote().getEstablishment().digest()));
        assertTrue(view.addToView(forged));
        assertEquals("0", node.getNote().getEndpoint());
        assertTrue(view.follows(node.getNote(), forged), "the place it names is not checked, so it must not count");

        var epoch = node.getNote().getEpoch();
        members.getFirst().getIdentifier().rotate();
        node.nextNote();
        assertEquals(1, node.getNote().getEstablishment().sequenceNumber());
        assertEquals(epoch + 1, node.getNote().getEpoch());
    }

    /** With the current key a thief can choose the epoch, but not once it is replaced */
    @Test
    public void newKeysComeBeforeAnyEpoch() throws Exception {
        introduce();
        var view = lone(views.getFirst());
        var member = members.getLast();
        var node = views.getLast().getNode();
        var first = node.getNote();
        var stolen = note(first, member.getIdentifier().getSigner(), Long.MAX_VALUE - 1, "elsewhere",
                          first.getEstablishment());
        view.getContext().activate(view.new Participant(first));
        assertTrue(view.addToView(stolen));
        assertEquals("elsewhere", noteOf(view, member).getEndpoint());

        member.getIdentifier().rotate();
        node.nextNote();
        assertFalse(view.addToView(node.getNote()), "the rotation is not known here");
        known.getFirst().learn(member.getIdentifier().getIdentifier(), member.kerl());
        assertTrue(view.addToView(node.getNote()));
        assertEquals("0", noteOf(view, member).getEndpoint());
        assertFalse(view.addToView(stolen));
        assertEquals("0", noteOf(view, member).getEndpoint());

        var current = member.getIdentifier().getSigner();
        for (var number : new long[] { 0, 1, 99 }) {
            assertFalse(view.addToView(note(first, current, 7, "0", new EstablishmentSeal(number, stolen.getHash()))),
                        "it names keys that did not sign it: " + number);
        }
    }

    @Test
    public void nothingFollowsTheHighestEpoch() {
        var view = views.getFirst();
        var member = members.getLast();
        var first = views.getLast().getNode().getNote();
        view.getContext().activate(view.new Participant(first));
        assertFalse(view.addToView(
        note(first, member.getIdentifier().getSigner(), Long.MAX_VALUE, "0", first.getEstablishment())));
        assertFalse(views.getLast().addToView(
        note(first, member.getIdentifier().getSigner(), Long.MAX_VALUE, "0", first.getEstablishment())));
    }

    @Test
    public void onlyMembersAreGivenKeyEvents() {
        introduce();
        var service = views.getFirst().new Service();
        var asker = members.getLast();
        var asked = members.get(1);
        var all = KeyEventsAfter.newBuilder().setIdentifier(asked.getIdentifier().getIdentifier().toIdent()).build();
        var refused = assertThrows(StatusRuntimeException.class, () -> service.keyEvents(all, asker.getId()));
        assertEquals(Status.Code.PERMISSION_DENIED, refused.getStatus().getCode());

        views.getFirst().getContext().activate(views.getFirst().new Participant(views.getLast().getNode().getNote()));
        assertEquals(asked.kerl(), service.keyEvents(all, asker.getId()));
        var known = EstablishmentSeal.of(asked.getEvent(), DigestAlgorithm.DEFAULT).digest();
        assertEquals(0, service.keyEvents(all.toBuilder().setAfter(known.toDigeste()).build(), asker.getId())
                               .getEventsCount());
    }

    /** From before a restart, or made by a thief */
    @Test
    public void aMemberTakesOnlyTheEpochOfANoteAboutItself() {
        var view = views.getLast();
        var node = view.getNode();
        var own = members.getLast().getIdentifier().getSigner();
        var other = members.getFirst().getIdentifier().getSigner();
        var first = node.getNote();

        assertFalse(view.addToView(note(first, other, 7, "elsewhere", first.getEstablishment())));
        assertEquals(first, node.getNote());
        assertFalse(view.addToView(note(first, own, 7, "elsewhere",
                                        new EstablishmentSeal(1, first.getEstablishment().digest()))));
        assertEquals(first, node.getNote());

        assertTrue(view.addToView(note(first, own, 7, "elsewhere", first.getEstablishment())));
        assertEquals(8, node.getNote().getEpoch());
        assertEquals("0", node.getNote().getEndpoint());
        assertFalse(view.addToView(note(first, own, 7, "elsewhere", first.getEstablishment())));
        assertEquals(8, node.getNote().getEpoch());
    }

    /** The others will not pass on the one it has */
    @Test
    public void aMemberThatFindsItsKeysReplacedMakesANote() {
        var view = views.getLast();
        var node = view.getNode();
        var first = node.getNote();
        members.getLast().getIdentifier().rotate();
        assertTrue(view.addToView(first));
        assertEquals(1, node.getNote().getEstablishment().sequenceNumber());
        assertTrue(view.verify(node.getNote()));
    }

    /** Two observers have different notes of one joiner */
    @Test
    public void theLatestNoteOfAJoinerIsKept() throws Exception {
        introduce();
        var one = lone(views.getFirst());
        var joiner = members.getLast();
        var note = views.getLast().getNode();
        note.nextNote(one.currentView());
        var before = note.getNote();
        note.nextNote(one.currentView());
        var after = note.getNote();
        assertTrue(one.follows(after, before));

        assertTrue(one.addJoin(before.getWrapped()));
        var filter = one.viewManagement.getJoinsBff(1, 0.000001);
        assertTrue(filter.contains(before.getHash()));
        assertFalse(filter.contains(after.getHash()), "nobody would send the later one");
        assertTrue(one.addJoin(after.getWrapped()));
        assertFalse(one.addJoin(before.getWrapped()));
        assertFalse(one.addJoin(after.getWrapped()));
        assertTrue(one.viewManagement.getJoinsBff(1, 0.000001).contains(after.getHash()));
        assertEquals(List.of(after.getWrapped()),
                     one.viewManagement.processJoins(filter, 0.000001).getUpdatesList());
        assertEquals(Set.of(joiner.getId()), one.viewManagement.joins());
    }

    private View loneWithoutLogs(ControlledIdentifierMember member) throws Exception {
        var comms = new LocalServer(UUID.randomUUID().toString(), member).router(ServerConnectionCache.newBuilder(),
                                                                                 executor);
        var gateway = new LocalServer(UUID.randomUUID().toString(), member).router(ServerConnectionCache.newBuilder(),
                                                                                   executor);
        comms.start();
        gateway.start();
        closing.add(() -> {
            comms.close(Duration.ofSeconds(0));
            gateway.close(Duration.ofSeconds(0));
        });
        DynamicContext<Participant> context = DynamicContext.<Participant>newBuilder()
                                                            .setBias(3)
                                                            .setpByz(0.1)
                                                            .setCardinality(CARDINALITY)
                                                            .build();
        var view = new View(context, member, "0", EventValidation.NONE, Verifiers.NONE, comms,
                            Parameters.newBuilder().build(), gateway, DigestAlgorithm.DEFAULT, null);
        views.add(view);
        return lone(view);
    }

    private View lone(View view) throws Exception {
        var started = new CountDownLatch(1);
        view.start(started::countDown, Duration.ofMillis(50), List.of());
        assertTrue(started.await(30, TimeUnit.SECONDS));
        return view;
    }

    private NoteWrapper note(NoteWrapper like, Signer signer, long epoch, String endpoint, EstablishmentSeal keys) {
        var note = Note.newBuilder(like.getWrapped().getNote())
                       .setEpoch(epoch)
                       .setEndpoint(endpoint)
                       .setEstablishment(EstablishedBy.newBuilder()
                                                      .setSequenceNumber(keys.sequenceNumber())
                                                      .setDigest(keys.digest().toDigeste()))
                       .build();
        ByteString signed = note.toByteString();
        return new NoteWrapper(
        SignedNote.newBuilder().setNote(note).setSignature(signer.sign(signed).toSig()).build(),
        DigestAlgorithm.DEFAULT);
    }

    private NoteWrapper noteOf(View view, ControlledIdentifierMember member) {
        return view.getContext().getMember(member.getId()).getNote();
    }

    private void start() throws Exception {
        introduce();
        form();
    }

    /** Give each the logs of all */
    private void introduce() {
        known.forEach(keys -> members.forEach(m -> keys.learn(m.getIdentifier().getIdentifier(), m.kerl())));
    }

    private void formWithoutLast() throws Exception {
        lone(views.getFirst());
        var joined = new CountDownLatch(CARDINALITY - 2);
        views.subList(1, CARDINALITY - 1).forEach(v -> v.start(joined::countDown, Duration.ofMillis(5), seed()));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
        assertTrue(Utils.waitForCondition(30_000, () -> views.subList(0, CARDINALITY - 1)
                                                             .stream()
                                                             .allMatch(v -> v.getContext().activeCount()
                                                             == CARDINALITY - 1)), "not all are there");
    }

    private void joinLast() throws Exception {
        var last = new CountDownLatch(1);
        views.getLast().start(last::countDown, Duration.ofMillis(5), seed());
        assertTrue(last.await(60, TimeUnit.SECONDS), "did not join");
    }

    private List<Seed> seed() {
        return List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
    }

    private void form() throws Exception {
        var gossip = Duration.ofMillis(5);
        lone(views.getFirst());
        var seeds = List.of(new Seed(members.getFirst().getIdentifier().getIdentifier(), "0"));
        var joined = new CountDownLatch(CARDINALITY - 1);
        views.subList(1, CARDINALITY).forEach(view -> view.start(joined::countDown, gossip, seeds));
        assertTrue(joined.await(60, TimeUnit.SECONDS), "did not form");
        assertTrue(Utils.waitForCondition(30_000, () -> views.stream()
                                                            .allMatch(v -> v.getContext().activeCount() == CARDINALITY
                                                            && v.getCurrentViewId()
                                                                .equals(views.getFirst().getCurrentViewId()))),
                   "the views differ");
    }
}
