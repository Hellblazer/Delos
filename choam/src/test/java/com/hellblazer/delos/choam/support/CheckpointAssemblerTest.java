/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.choam.support;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.CheckpointSegments;
import com.hellblazer.delos.choam.proto.Slice;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.HexBloom;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import com.hellblazer.delos.membership.SigningMember;
import org.h2.mvstore.MVStore;
import org.joou.ULong;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What an assembly takes of the replies it gets.
 *
 * @author hal.hildebrand
 */
public class CheckpointAssemblerTest {
    private static final DigestAlgorithm  ALGO   = DigestAlgorithm.DEFAULT;
    private static final ULong            HEIGHT = ULong.valueOf(3);
    /** As many as fill the filter of the crown. With a few there is no making up another that passes it */
    private static final List<ByteString> STATE  = IntStream.range(0, 100)
                                                            .mapToObj(i -> ByteString.copyFromUtf8("segment: " + i))
                                                            .toList();

    private final MVStore      mvStore = new MVStore.Builder().open();
    private final BlockStore   store = new MVBlockStore(ALGO, mvStore);
    private final List<Member> members = IntStream.range(0, 4)
                                                  .mapToObj(i -> (Member) new MockMember(ALGO.digest("member: " + i)))
                                                  .toList();
    private final HexBloom     crown = crown();

    /** A segment that is not of the checkpoint, though the crown says that it may be */
    public static Slice madeUp(int index, HexBloom crown) {
        for (int i = 0; ; i++) {
            var made = ByteString.copyFromUtf8("made up: " + i);
            if (crown.contains(CheckpointState.hashOf(ALGO, index, made))) {
                return Slice.newBuilder().setIndex(index).setBlock(made).build();
            }
        }
    }

    @Test
    public void writesNothingAfterItIsCancelled() {
        var assembler = assembler();

        assembler.assembled.cancel(false);
        assertFalse(assembler.process(reply(genuine(0)), members.get(1)));

        assertEquals(0, store.createCheckpoint(HEIGHT).size());
    }

    @Test
    public void takesASegmentOnlyInItsPlace() {
        var assembler = assembler();

        assertFalse(assembler.process(reply(genuine(0).toBuilder().setIndex(1).build(),
                                            genuine(1).toBuilder().setIndex(0).build(),
                                            genuine(2).toBuilder().setIndex(STATE.size()).build(),
                                            genuine(2).toBuilder().setIndex(-1).build()), members.get(1)));
        assertEquals(0, store.createCheckpoint(HEIGHT).size());

        assertTrue(assembler.process(genuineFrom(0), members.get(2)));
    }

    @Test
    public void takesAllFromOneWhenThoseOfSeveralAreNotOfTheCheckpoint() {
        var assembler = assembler();
        var made = reply(madeUp(0, crown));
        var genuine = genuineFrom(0);

        assertFalse(assembler.process(made, members.get(1)));
        assertFalse(assembler.process(genuine, members.get(2)));
        assertEquals(0, store.createCheckpoint(HEIGHT).size());

        // the faulty one is the first in turn
        assertFalse(assembler.process(genuine, members.get(3)));
        assertFalse(assembler.process(genuineFrom(1).toBuilder().addSegments(madeUp(0, crown)).build(), members.get(1)));
        assertEquals(0, store.createCheckpoint(HEIGHT).size());

        assertFalse(assembler.process(genuine, members.get(3)));
        assertTrue(assembler.process(genuine, members.get(2)));
        assertFalse(assembler.assembled.isDone());
    }

    @Test
    public void endsWhenNoMemberSuppliesAll() {
        var assembler = assembler();
        var made = genuineFrom(1).toBuilder().addSegments(madeUp(0, crown)).build();

        assertFalse(assembler.process(made, members.get(1)));
        for (var member : members.subList(1, 4)) {
            assertFalse(assembler.assembled.isDone());
            assertFalse(assembler.process(made, member));
        }
        assertTrue(assembler.assembled.isCompletedExceptionally());
        assertEquals(0, store.createCheckpoint(HEIGHT).size());
    }

    /** H2 would write segments that pile up in several commits at once, and a kill can damage the store then */
    @Test
    public void leavesNothingOfAReplyUnwritten() {
        mvStore.setAutoCommitDelay(0);
        var assembler = assembler();

        assertFalse(assembler.process(reply(genuine(0), genuine(1)), members.get(1)));
        assertFalse(mvStore.hasUnsavedChanges());

        assertTrue(assembler.process(genuineFrom(2), members.get(2)));
        assertFalse(mvStore.hasUnsavedChanges());
    }

    /** The disk is full, or the store has been closed. The attempt to join ends, and does not wait for more segments */
    @Test
    public void endsWhenTheStoreFails() {
        var assembler = assembler();
        store.close();
        assertFalse(assembler.process(genuineFrom(0), members.get(1)));
        assertTrue(assembler.assembled.isCompletedExceptionally());
        assertTrue(Bootstrapper.isUnobtainable(assembler.assembled.exceptionNow()));
    }

    /** What an earlier attempt left may be of another checkpoint, or have been made up */
    @Test
    public void startsFromWhatIsStoredOnlyIfItIsOfTheCheckpoint() throws Exception {
        var stored = store.createCheckpoint(HEIGHT);
        stored.put(0, STATE.get(0).toByteArray());
        stored.put(1, STATE.get(2).toByteArray());
        stored.put(STATE.size(), STATE.get(1).toByteArray());
        assembler();
        assertEquals(List.of(0), List.copyOf(stored.keySet()));

        IntStream.range(1, STATE.size()).forEach(i -> stored.put(i, STATE.get(i).toByteArray()));
        assertEquals(STATE.size(), assembler().assemble(null, null).get().state.size());
    }

    private static HexBloom crown() {
        var accumulator = new HexBloom.HexAccumulator(STATE.size(), 2, ALGO.getOrigin());
        IntStream.range(0, STATE.size()).forEach(i -> accumulator.add(CheckpointState.hashOf(ALGO, i, STATE.get(i))));
        return accumulator.build();
    }

    private CheckpointAssembler assembler() {
        var member = mock(SigningMember.class);
        when(member.getId()).thenReturn(members.getFirst().getId());
        var checkpoint = Checkpoint.newBuilder().setCount(STATE.size()).setCrown(crown.toHexBloome()).build();
        return new CheckpointAssembler(members.subList(1, 4), Duration.ofMillis(5), HEIGHT, checkpoint, ALGO.getOrigin(),
                                       member, store, null, null, 0.125, ALGO);
    }

    private static Slice genuine(int index) {
        return Slice.newBuilder().setIndex(index).setBlock(STATE.get(index)).build();
    }

    /** All from this one on */
    private static CheckpointSegments genuineFrom(int first) {
        return reply(IntStream.range(first, STATE.size()).mapToObj(CheckpointAssemblerTest::genuine).toArray(Slice[]::new));
    }

    private static CheckpointSegments reply(Slice... segments) {
        return CheckpointSegments.newBuilder().addAllSegments(List.of(segments)).build();
    }
}
