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
import com.hellblazer.delos.cryptography.proto.Sig;
import com.hellblazer.delos.ethereal.proto.LogEntry;
import com.hellblazer.delos.ethereal.proto.LogEntry.EntryCase;
import com.hellblazer.delos.ethereal.proto.Missing;
import com.hellblazer.delos.ethereal.proto.Update;
import com.hellblazer.delos.membership.SigningMember;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * A vote that comes from the member that cast it counts before its signature is checked, and is not passed on until then.
 * The last members of a committee are the ones that lie: they sign their votes so that no other can be shown them.
 *
 * @author hal.hildebrand
 */
public class DirectVotesTest {
    private static final DigestAlgorithm ALGO = DigestAlgorithm.DEFAULT;

    private final AtomicInteger       checks     = new AtomicInteger();
    private final Set<Integer>        doubting   = new HashSet<>(); // those that do not vouch for any data
    private       List<SigningMember> members;
    private       List<Adder>         nodes;
    private       List<Dag>           dags;

    private void committee(int size) throws Exception {
        committee(size, Duration.ZERO);
    }

    private void committee(int size, Duration passOnAfter) throws Exception {
        members = TestMembers.of(size);
        nodes = new ArrayList<>();
        dags = new ArrayList<>();
        var verifiers = members.stream().map(this::counted).toArray(Verifier[]::new);
        for (int i = 0; i < size; i++) {
            final var pid = i;
            var config = config(i, passOnAfter);
            var dag = new Dag.DagImpl(config, 0);
            dags.add(dag);
            nodes.add(new Adder(0, dag, 1024 * 1024, config, new HashSet<>(), verifiers,
                                new BlacklistStore.InMemoryBlacklistStore(), null, _ -> !doubting.contains(pid)));
        }
    }

    private Config config(int pid, Duration passOnAfter) {
        return Config.newBuilder()
                     .setnProc((short) members.size())
                     .setPid((short) pid)
                     .setSigner(members.get(pid))
                     .setPassOnAfter(passOnAfter)
                     .build();
    }

    private Verifier counted(SigningMember member) {
        return mock(Verifier.class, call -> {
            if (call.getMethod().getName().equals("verify")) {
                checks.incrementAndGet();
            }
            try {
                return call.getMethod().invoke(member, call.getRawArguments());
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    private Unit dealing(int creator, String data) {
        return TestMembers.dealing(members.size(), creator, 0, ByteString.copyFromUtf8(data), members.get(creator));
    }

    private static Missing.Builder missing() {
        return Missing.newBuilder().setEpoch(0);
    }

    private Missing prevoteOf(int member, Unit unit, int signer) {
        return missing().addPrevotes(
        Adder.prevote(unit.id(), unit.hash(), (short) member, members.get(signer), ALGO).signed()).build();
    }

    private Missing commitOf(int member, Unit unit, int signer) {
        return missing().addCommits(
        Adder.commit(unit.id(), unit.hash(), (short) member, members.get(signer), ALGO).signed()).build();
    }

    /** What a member lacks of another, from that one itself */
    private void gossip(int from, int to) {
        nodes.get(to).updateFrom(nodes.get(from).updateFor(nodes.get(to).have()), (short) from);
    }

    /** Often enough for every filter to be replaced */
    private void gossipAmong(int... those) {
        for (int round = 0; round < 50; round++) {
            for (int from : those) {
                for (int to : those) {
                    if (from != to) {
                        gossip(from, to);
                    }
                }
            }
        }
    }

    /** What is passed on to one that has nothing */
    private Missing passedOn(int from) {
        return nodes.get(from).updateFor(TestMembers.have(config(0, Duration.ZERO), 0));
    }

    @Test
    public void countsWithoutACheckOnlyFromItsOwnMember() throws Exception {
        committee(4);
        var unit = dealing(1, "unit");
        var a = nodes.getFirst();
        a.updateFrom(missing().addUnits(unit.toPreUnit_s()).build(), (short) 1);
        checks.set(0);

        a.updateFrom(prevoteOf(3, unit, 1), (short) 2);
        assertFalse(a.getPrevotes().get(unit.hash()).contains((short) 3), "a forged vote of another member");
        a.updateFrom(commitOf(3, unit, 1), (short) 2);
        assertNull(a.getCommits().get(unit.hash()), "a forged commit of another member");
        assertEquals(2, checks.get());

        a.updateFrom(prevoteOf(3, unit, 3)); // it is not known who sent it
        assertTrue(a.getPrevotes().get(unit.hash()).contains((short) 3));
        assertEquals(3, checks.get());

        a.updateFrom(prevoteOf(1, unit, 1), (short) 1);
        assertTrue(a.getPrevotes().get(unit.hash()).contains((short) 1));
        assertEquals(3, checks.get(), "checked");
    }

    @Test
    public void whatCannotBeShownIsNotPassedOnAndCheckedOnce() throws Exception {
        committee(4);
        var unit = dealing(1, "unit");
        var a = nodes.getFirst();
        a.updateFrom(prevoteOf(2, unit, 2), (short) 2);
        a.updateFrom(prevoteOf(3, unit, 1), (short) 3);
        a.updateFrom(commitOf(2, unit, 2), (short) 2);
        a.updateFrom(commitOf(3, unit, 1), (short) 3);
        assertEquals(Set.of((short) 2, (short) 3), a.getPrevotes().get(unit.hash()));
        assertEquals(Set.of((short) 2, (short) 3), a.getCommits().get(unit.hash()));
        assertEquals(0, checks.get());

        for (int i = 0; i < 5; i++) {
            var sent = passedOn(0);
            assertEquals(List.of(2), sent.getPrevotesList().stream().map(p -> p.getVote().getSource()).toList());
            assertEquals(List.of(2), sent.getCommitsList().stream().map(c -> c.getCommit().getSource()).toList());
        }
        assertEquals(4, checks.get(), "not once for each vote");

    }

    @Test
    public void aNewVoteIsLeftToItsOwnMemberToSend() throws Exception {
        committee(4, Duration.ofSeconds(10));
        var unit = dealing(1, "unit");
        var a = nodes.getFirst();
        a.updateFrom(prevoteOf(2, unit, 2), (short) 2);
        a.updateFrom(prevoteOf(3, unit, 3), (short) 2);
        assertEquals(1, checks.get());

        assertEquals(List.of(3), passedOn(0).getPrevotesList().stream().map(p -> p.getVote().getSource()).toList());
        assertEquals(1, checks.get(), "checked to pass it on");
    }

    /**
     * Of seven, two lie and two doubt the data. One of these is brought to commit by votes of the liars that it cannot show.
     * The others need its prevote then, or a unit that one honest member outputs is missing at the others
     */
    @Test
    public void oneThatCommitsGivesItsPrevoteToo() throws Exception {
        committee(7);
        doubting.addAll(Set.of(0, 4));
        var unit = dealing(1, "unit");
        nodes.get(1).produce(unit);
        gossipAmong(0, 1, 2, 3, 4);
        assertFalse(nodes.getFirst().getPrevotes().get(unit.hash()).contains((short) 0));
        for (int liar = 5; liar < 7; liar++) {
            nodes.getFirst().updateFrom(prevoteOf(liar, unit, 1), (short) liar);
        }
        assertTrue(nodes.getFirst().getCommits().get(unit.hash()).contains((short) 0));

        doubting.clear();
        gossipAmong(0, 1, 2, 3, 4);
        for (int i = 0; i < 5; i++) {
            assertTrue(dags.get(i).contains(unit.hash()), "not output by: " + i);
        }
    }

    /** Also when it stopped between the two */
    @Test
    public void prevotesOnceAndBeforeItsCommit() throws Exception {
        committee(4);
        doubting.add(0);
        var unit = dealing(1, "unit");
        var log = new ArrayList<LogEntry>();
        var a = logged(log);
        a.updateFrom(missing().addUnits(unit.toPreUnit_s()).build(), (short) 1);
        a.updateFrom(commitOf(1, unit, 1), (short) 1);
        assertEquals(List.of(), log);
        a.updateFrom(commitOf(2, unit, 2), (short) 2);
        assertEquals(List.of(EntryCase.UNIT, EntryCase.PREVOTE, EntryCase.COMMIT, EntryCase.OUTPUT), kinds(log));

        var after = new ArrayList<LogEntry>();
        var again = logged(after);
        again.restore(log.subList(0, 2));
        again.updateFrom(commitOf(1, unit, 1), (short) 1);
        again.updateFrom(commitOf(2, unit, 2), (short) 2);
        assertEquals(List.of(EntryCase.COMMIT, EntryCase.OUTPUT), kinds(after));
    }

    private Adder logged(List<LogEntry> log) {
        return logged(0, log);
    }

    private Adder logged(int pid, List<LogEntry> log) {
        var journal = mock(ConsensusLog.class);
        doAnswer(call -> log.add(call.getArgument(0))).when(journal).append(any());
        var config = config(pid, Duration.ZERO);
        return new Adder(0, new Dag.DagImpl(config, 0), 1024 * 1024, config, new HashSet<>(),
                         members.toArray(Verifier[]::new), new BlacklistStore.InMemoryBlacklistStore(), null,
                         _ -> !doubting.contains(pid), journal, _ -> {
        });
    }

    private static List<EntryCase> kinds(List<LogEntry> log) {
        return log.stream().map(LogEntry::getEntryCase).toList();
    }

    @Test
    public void aLargeSignatureIsChecked() throws Exception {
        committee(4);
        var unit = dealing(1, "unit");
        var a = nodes.getFirst();
        var large = Sig.newBuilder()
                       .setCode(members.get(2).algorithm().signatureCode())
                       .addSignatures(ByteString.copyFrom(new byte[1024 * 1024]))
                       .build();
        var vote = prevoteOf(2, unit, 2).getPrevotes(0).toBuilder().setSignature(large);
        var commit = commitOf(2, unit, 2).getCommits(0).toBuilder().setSignature(large);
        a.updateFrom(missing().addPrevotes(vote).addCommits(commit).build(), (short) 2);

        assertTrue(a.getSignedPrevotes().isEmpty(), "kept");
        assertTrue(a.getSignedCommits().isEmpty(), "kept");
    }

    /** The members are known by their ids, and one that has no seat is not taken for another */
    @Test
    public void onlyFromTheMemberThatHasTheSeat() throws Exception {
        committee(4);
        var seats = new HashMap<Digest, Short>();
        members.forEach(m -> seats.put(m.getId(), (short) members.indexOf(m)));
        var stranger = seats.keySet().stream().filter(id -> seats.get(id) == 3).findFirst().orElseThrow();
        seats.remove(stranger);
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0)).setSeats(seats).build();
        var ethereal = new Ethereal(config, 1024 * 1024, mock(DataSource.class), (_, _) -> {
        }, _ -> {
        }, "seats", members.toArray(Verifier[]::new));
        ethereal.start();
        try {
            var unit = dealing(1, "unit");
            var adder = TestMembers.adder(ethereal, 0);
            var unsigned = Update.newBuilder().addMissings(prevoteOf(2, unit, 1)).build();
            for (var partner : new Digest[] { null, stranger, members.get(1).getId() }) {
                ethereal.processor().updateFrom(unsigned, partner);
                assertNull(adder.getPrevotes().get(unit.hash()), "counted from: " + partner);
            }
            ethereal.processor().updateFrom(unsigned, members.get(2).getId());
            assertEquals(Set.of((short) 2), adder.getPrevotes().get(unit.hash()));
        } finally {
            ethereal.stop();
        }
    }

    /** Units that wait to be output count, and those of one member do not */
    @Test
    public void othersArePastALevelOnceMoreThanOneIs() throws Exception {
        committee(4);
        var node = nodes.getFirst();
        assertFalse(node.arePast(-1));
        node.produce(dealing(0, "own"));
        node.updateFrom(missing().addUnits(dealing(1, "unit 1").toPreUnit_s()).build(), (short) 1);
        assertFalse(node.arePast(-1), "one that lies could tell");
        node.updateFrom(missing().addUnits(dealing(2, "unit 2").toPreUnit_s()).build(), (short) 2);
        assertEquals(List.of(1, 0, 0, 0), node.have().getOutputList());
        assertTrue(node.arePast(-1));
        assertFalse(node.arePast(0));
    }

    /** Units above the first level have come, and are output after those that let this member make its unit there */
    @Test
    public void asksForDataAtOnceWhileUnitsAboveWaitToBeOutput() throws Exception {
        committee(4);
        var asked = new LinkedBlockingQueue<String>();
        var source = new DataSource() {
            @Override
            public ByteString getData() {
                asked.add("waits");
                return ByteString.EMPTY;
            }

            @Override
            public ByteString getDataAtOnce() {
                asked.add("at once");
                return ByteString.EMPTY;
            }
        };
        var config = Config.newBuilder().setnProc((short) 4).setPid((short) 0).setSigner(members.get(0))
                           .setSlowestPace(Duration.ZERO).build();
        var ethereal = new Ethereal(config, 1024 * 1024, source, (_, _) -> {
        }, _ -> {
        }, "behind", members.toArray(Verifier[]::new));
        ethereal.start();
        try {
            var adder = TestMembers.adder(ethereal, 0);
            var levels = new ArrayList<Unit[]>();
            levels.add(new Unit[] { null, dealing(1, "unit 1"), dealing(2, "unit 2"), dealing(3, "unit 3") });
            for (int level = 1; level < 3; level++) {
                var units = new Unit[4];
                for (int i = 1; i < 4; i++) {
                    units[i] = PreUnit.newFreeUnit((short) i, 0, levels.getLast().clone(), level, ByteString.EMPTY, ALGO,
                                                   members.get(i));
                }
                levels.add(units);
            }
            for (var units : levels) {
                for (int i = 1; i < 4; i++) {
                    adder.updateFrom(missing().addUnits(units[i].toPreUnit_s()).build(), (short) i);
                }
            }
            assertTrue(asked.isEmpty(), "nothing of the others is output");

            for (int i = 1; i < 4; i++) {
                for (int voter = 1; voter < 4; voter++) {
                    adder.updateFrom(commitOf(voter, levels.getFirst()[i], voter), (short) voter);
                }
            }
            assertEquals("at once", asked.poll(10, TimeUnit.SECONDS));
        } finally {
            ethereal.stop();
        }
    }

    /** All stopped after they had voted and before any had committed */
    @Test
    public void prevotesFromBeforeARestartAreSent() throws Exception {
        committee(4);
        var logs = List.of(new ArrayList<LogEntry>(), new ArrayList<LogEntry>(), new ArrayList<LogEntry>());
        for (int i = 1; i < 4; i++) {
            nodes.set(i, logged(i, logs.get(i - 1)));
        }
        var units = IntStream.range(1, 4).mapToObj(i -> dealing(i, "unit " + i)).toList();
        units.forEach(u -> nodes.get(u.creator()).produce(u));
        for (int i = 1; i < 4; i++) { // each gets the units, and none the votes: all have prevoted, none committed
            for (var u : units) {
                if (u.creator() != i) {
                    nodes.get(i).updateFrom(missing().addUnits(u.toPreUnit_s()).build(), (short) u.creator());
                }
            }
        }
        for (int i = 1; i < 4; i++) {
            var again = logged(i, new ArrayList<>());
            again.restore(List.copyOf(logs.get(i - 1)));
            nodes.set(i, again);
        }
        gossipAmong(1, 2, 3);
        for (int i = 1; i < 4; i++) {
            assertEquals(List.of(0, 1, 1, 1), nodes.get(i).have().getOutputList());
        }
    }

    /** With sums over more than that, those of two members can differ until the epoch ends */
    @Test
    public void sumsAreOfWhatFollowsTheOutput() throws Exception {
        committee(4);
        var units = IntStream.range(0, 4).mapToObj(i -> dealing(i, "unit " + i)).toList();
        units.forEach(u -> nodes.get(u.creator()).produce(u));
        gossipAmong(0, 1, 2, 3);
        var have = nodes.get(0).have();
        assertEquals(List.of(1, 1, 1, 1), have.getOutputList());
        assertEquals(List.of(), have.getCommitSumsList(), "commits of what is output");
        assertEquals(List.of(), have.getPrevoteSumsList(), "prevotes of what is output");
    }

    /** It would have to check each of them, and the one that sends them each it had not checked yet */
    @Test
    public void oneThatIsBackIsSentNoVotesForWhatItHasOutput() throws Exception {
        committee(4);
        var log = new ArrayList<LogEntry>();
        nodes.set(0, logged(log));
        var units = IntStream.range(0, 3).mapToObj(i -> dealing(i, "unit " + i)).toList();
        units.forEach(u -> nodes.get(u.creator()).produce(u));
        gossipAmong(0, 1, 2);
        assertEquals(3, kinds(log).stream().filter(k -> k == EntryCase.OUTPUT).count());

        var again = logged(new ArrayList<>());
        again.restore(List.copyOf(log));
        assertEquals(List.of(1, 1, 1, 0), again.have().getOutputList());
        assertTrue(again.arePast(-1), "by what is output");
        // it had not got to this one
        var late = dealing(3, "late");
        for (int i = 1; i < 3; i++) {
            nodes.get(i).updateFrom(missing().addUnits(late.toPreUnit_s()).build(), (short) 3);
        }
        final var nobodys = 0xffffL << 16; // its creator is -1
        assertEquals(new PreUnit.DecodedId(0, (short) -1, 0), PreUnit.decode(nobodys));
        nodes.get(1).updateFrom(missing().addPrevotes(
        Adder.prevote(nobodys, ALGO.digest("none"), (short) 3, members.get(3), ALGO).signed()).build(),
                                (short) 3);
        nodes.set(0, again);
        checks.set(0);
        var sent = nodes.get(1).updateFor(again.have());
        assertEquals(Set.of(late.id()),
                     sent.getPrevotesList().stream().map(p -> p.getVote().getUnit()).collect(Collectors.toSet()));
        assertEquals(List.of(), sent.getCommitsList());
        assertEquals(0, checks.get(), "checked votes that nobody lacks");

        gossipAmong(0, 1, 2);
        assertEquals(List.of(1, 1, 1, 1), again.have().getOutputList());
    }

    /** Those that have output a unit are sent no votes for it again, and one that lacks it gets what it needs of them */
    @Test
    public void oneThatWasAwayOutputsWhatOthersHadBeforeTheyRestarted() throws Exception {
        committee(4);
        var logs = List.of(new ArrayList<LogEntry>(), new ArrayList<LogEntry>());
        nodes.set(1, logged(1, logs.get(0)));
        nodes.set(2, logged(2, logs.get(1)));
        var units = IntStream.range(1, 4).mapToObj(i -> dealing(i, "unit " + i)).toList();
        units.forEach(u -> nodes.get(u.creator()).produce(u));
        gossipAmong(1, 2, 3);

        for (int i = 1; i < 3; i++) {
            var again = logged(i, new ArrayList<>());
            again.restore(List.copyOf(logs.get(i - 1)));
            assertEquals(List.of(0, 1, 1, 1), again.have().getOutputList());
            nodes.set(i, again);
        }
        gossipAmong(1, 2);
        assertEquals(Set.of((short) 1), nodes.get(1).getSignedCommits().values().stream().map(
        c -> (short) c.getCommit().getSource()).collect(Collectors.toSet()));

        gossipAmong(0, 1, 2); // the last one is gone
        assertEquals(List.of(0, 1, 1, 1), nodes.get(0).have().getOutputList());
    }

    /** The units come a few at a time, and so do the votes for them */
    @Test
    public void votesAreSentForTheUnitsTakenNext() throws Exception {
        committee(4);
        var a = nodes.getFirst();
        for (int height = 0; height < 6; height++) {
            var id = PreUnit.id(height, (short) 1, 0);
            var hash = ALGO.digest("unit " + height);
            a.updateFrom(missing().addPrevotes(Adder.prevote(id, hash, (short) 2, members.get(2), ALGO).signed())
                                  .addCommits(Adder.commit(id, hash, (short) 2, members.get(2), ALGO).signed())
                                  .build(), (short) 2);
        }
        var have = TestMembers.have(config(1, Duration.ZERO), 0);
        assertEquals(Set.of(0, 1, 2), heights(a.updateFor(have)));
        assertEquals(Set.of(0, 1, 2), heights(a.updateFor(have.toBuilder().clearOutput().build())));
        assertEquals(Set.of(2, 3, 4), heights(a.updateFor(have.toBuilder().clearOutput().addAllOutput(List.of(0, 2, 0, 0)).build())));
        assertEquals(Set.of(5), heights(a.updateFor(have.toBuilder().clearOutput().addAllOutput(List.of(0, 5, 0, 0)).build())));
        for (int told : new int[] { Integer.MIN_VALUE, -9, 6, Integer.MAX_VALUE }) {
            assertEquals(Set.of(), heights(a.updateFor(have.toBuilder().clearOutput().addAllOutput(List.of(0, told)).build())));
        }
    }

    private static Set<Integer> heights(Missing sent) {
        var prevoted = sent.getPrevotesList().stream().map(p -> PreUnit.decode(p.getVote().getUnit()).height()).collect(
        Collectors.toSet());
        var committed = sent.getCommitsList().stream().map(c -> PreUnit.decode(c.getCommit().getUnit()).height()).collect(
        Collectors.toSet());
        assertEquals(prevoted, committed);
        return prevoted;
    }

    /** One that has prevoted another unit at the height commits what an honest one has, and prevotes no second time */
    @Test
    public void givesOnePrevoteAtAHeight() throws Exception {
        committee(4);
        var one = dealing(3, "one");
        var other = dealing(3, "other");
        var a = nodes.getFirst();
        a.updateFrom(missing().addUnits(one.toPreUnit_s()).build(), (short) 3);
        a.updateFrom(commitOf(1, other, 1), (short) 1);
        a.updateFrom(commitOf(2, other, 2), (short) 2);
        a.updateFrom(missing().addUnits(other.toPreUnit_s()).build(), (short) 1);

        assertTrue(dags.getFirst().contains(other.hash()));
        assertEquals(1, a.getSignedPrevotes().values().stream().filter(p -> p.getVote().getSource() == 0).count());
        assertEquals(1, a.getSignedCommits().values().stream().filter(c -> c.getCommit().getSource() == 0).count());
    }

    /**
     * Of seven, two lie and two are cut off. The other three output units with votes of the liars that they cannot show. When
     * the two are back, they get there with the votes of the three
     */
    @Test
    public void thoseCutOffComeAlongWithoutTheVotesOfLiars() throws Exception {
        committee(7);
        var units = IntStream.range(0, 3).mapToObj(i -> dealing(i, "unit " + i)).toList();
        units.forEach(u -> nodes.get(u.creator()).produce(u));
        for (var unit : units) {
            for (int to = 0; to < 3; to++) {
                for (int liar = 5; liar < 7; liar++) {
                    nodes.get(to).updateFrom(prevoteOf(liar, unit, 0), (short) liar);
                    nodes.get(to).updateFrom(commitOf(liar, unit, 0), (short) liar);
                }
            }
        }
        gossipAmong(0, 1, 2);
        for (var unit : units) {
            for (int i = 0; i < 3; i++) {
                assertTrue(dags.get(i).contains(unit.hash()), "not output by: " + i);
            }
            assertFalse(dags.get(3).contains(unit.hash()));
        }

        gossipAmong(0, 1, 2, 3, 4);
        for (var unit : units) {
            for (int i = 3; i < 5; i++) {
                assertTrue(dags.get(i).contains(unit.hash()), "not output by: " + i);
            }
        }
    }
}
