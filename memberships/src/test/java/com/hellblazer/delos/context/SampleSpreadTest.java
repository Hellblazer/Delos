/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.context;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.MockMember;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Different points on the rings have different successors, however few members there are
 *
 * @author hal.hildebrand
 */
public class SampleSpreadTest {
    private static final int SAMPLES = 200;
    private static final int MEMBERS = 10;

    private final Random       entropy = new Random(0x1638);
    private final List<Member> members = IntStream.range(0, MEMBERS)
                                                  .mapToObj(_ -> (Member) new MockMember(
                                                  DigestAlgorithm.DEFAULT.random(entropy)))
                                                  .toList();

    @Test
    public void dynamicContext() {
        // with as many rings as members every sample is all of them
        for (var cardinality : new int[] { 6, 8 }) {
            var context = context(cardinality);
            assertSpread(context, "cardinality: " + cardinality);
            assertSpread(context.asStatic(), "static, cardinality: " + cardinality);
        }
    }

    /** The two find the same members from a point on a ring, whether or not it is the id of one */
    @Test
    public void staticAsDynamic() {
        var context = context(MEMBERS);
        var fixed = context.asStatic();
        var points = new ArrayList<>(members.stream().map(Member::getId).toList());
        for (var i = 0; i < SAMPLES; i++) {
            points.add(DigestAlgorithm.DEFAULT.random(entropy));
        }
        for (var point : points) {
            assertEquals(ids(context.bftSubset(point)), ids(fixed.bftSubset(point)));
            for (var ring = 0; ring < context.getRingCount(); ring++) {
                var stop = members.get(entropy.nextInt(MEMBERS));
                assertEquals(context.successor(ring, point), fixed.successor(ring, point));
                assertEquals(context.predecessor(ring, point), fixed.predecessor(ring, point));
                assertEquals(context.successor(ring, point, m -> !m.equals(stop)),
                             fixed.successor(ring, point, m -> !m.equals(stop)));
                assertEquals(context.predecessor(ring, point, m -> !m.equals(stop)),
                             fixed.predecessor(ring, point, m -> !m.equals(stop)));
                assertEquals(ids(context.successors(ring, point, m -> m.equals(stop))),
                             ids(fixed.successors(ring, point, m -> m.equals(stop))));
                assertEquals(ids(context.predecessors(ring, point, m -> m.equals(stop))),
                             ids(fixed.predecessors(ring, point, m -> m.equals(stop))));
                assertEquals(context.rank(ring, point, stop), fixed.rank(ring, point, stop));
            }
        }
        for (var i = 0; i < 3 * MEMBERS; i++) {
            for (var ring = 0; ring < context.getRingCount(); ring++) {
                assertEquals(context.getMember(i, ring), fixed.getMember(i, ring), "member: " + i + " ring: " + ring);
            }
        }
        for (var start : members) {
            for (var stop : members) {
                for (var ring = 0; ring < context.getRingCount(); ring++) {
                    assertEquals(ids(context.betweenSuccessor(ring, start, stop)),
                                 ids(fixed.betweenSuccessor(ring, start, stop)));
                    assertEquals(ids(context.betweenPredecessors(ring, start, stop)),
                                 ids(fixed.betweenPredecessors(ring, start, stop)));
                }
            }
        }
    }

    private static List<Digest> ids(Iterable<Member> found) {
        return StreamSupport.stream(found.spliterator(), false).map(Member::getId).toList();
    }

    private DynamicContext<Member> context(int cardinality) {
        var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getOrigin(), cardinality, 0.1, 3);
        members.forEach(context::activate);
        return context;
    }

    private void assertSpread(Context<Member> context, String label) {
        var samples = new HashSet<HashSet<Digest>>();
        var seen = new HashSet<Digest>();
        for (var i = 0; i < SAMPLES; i++) {
            var ids = new HashSet<Digest>();
            context.bftSubset(DigestAlgorithm.DEFAULT.random(entropy)).forEach(m -> ids.add(m.getId()));
            samples.add(ids);
            seen.addAll(ids);
        }
        assertTrue(samples.size() > SAMPLES / 10, label + " distinct samples: " + samples.size());
        assertEquals(MEMBERS, seen.size(), label + " members sampled");
    }
}
