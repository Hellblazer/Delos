/*
 * Copyright (c) 2019, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.context;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.cert.Certificates;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.Util;
import com.hellblazer.delos.membership.impl.MemberImpl;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * @author hal.hildebrand
 * @since 220
 */
public class RingTest {

    private static final int    MEMBER_COUNT = 10;
    private static final byte[] PROTO        = new byte[32];

    private static List<Member>           members;
    private        DynamicContext<Member> context;

    @BeforeAll
    public static void beforeClass() {
        members = new ArrayList<>();
        for (int i = 1; i <= MEMBER_COUNT; i++) {
            Member m = createMember(i);
            members.add(m);
        }
        members.sort(Comparator.naturalOrder());
    }

    private static Member createMember(int i) {
        byte[] hash = PROTO.clone();
        hash[0] = (byte) i;
        KeyPair keyPair = SignatureAlgorithm.ED_25519.generateKeyPair();
        var notBefore = Instant.now();
        var notAfter = Instant.now().plusSeconds(10_000);
        Digest id = new Digest(DigestAlgorithm.DEFAULT, hash);
        X509Certificate generated = Certificates.selfSign(false, Utils.encode(id, "foo.com", i, keyPair.getPublic()),
                                                          keyPair, notBefore, notAfter, Collections.emptyList());
        return new MemberImpl(id, generated, generated.getPublicKey());
    }

    @BeforeEach
    public void before() {
        Random entropy = new Random(0x1638);
        byte[] id = new byte[32];
        entropy.nextBytes(id);
        context = new DynamicContextImpl<Member>(new Digest(DigestAlgorithm.DEFAULT, id), members.size(), 0.2, 2);
        members.forEach(m -> context.activate(m));

        Collections.sort(members, new Comparator<Member>() {
            @Override
            public int compare(Member o1, Member o2) {
                return context.hashFor(o1, 0).compareTo(context.hashFor(o2, 0));
            }
        });
    }

    @Test
    public void betweenPredecessor() {
        int start = 5;
        int stop = 3;
        int index = start - 1;

        for (Member test : context.betweenPredecessors(0, members.get(start), members.get(stop))) {
            if (index == -1) {
                index = members.size() - 1; // wrap around
            }
            assertEquals(test, members.get(index), "index: " + index + " not equals");
            index--;
        }

        start = 3;
        stop = 5;
        index = start - 1;

        for (Member test : context.betweenPredecessors(0, members.get(start), members.get(stop))) {
            if (index == -1) {
                index = members.size() - 1; // wrap around
            }
            assertEquals(index, members.indexOf(test));
            index--;
        }
    }

    @Test
    public void betweenSuccessor() {
        int start = 5;
        int stop = 3;
        int index = start + 1;

        for (Member test : context.betweenSuccessor(0, members.get(start), members.get(stop))) {
            if (index == members.size()) {
                index = 0; // wrap around
            }
            assertEquals(members.get(index), test, "error at index: " + index);
            index++;
        }
    }

    @Test
    public void theChanceOfFewFaultsIsThatOfTheBinomial() {
        assertEquals(0.972, Util.binomialc(1, 3, 0.1), 1e-12);
        assertEquals(0.9477, Util.binomialc(1, 4, 0.1), 1e-12);
        assertEquals(0.729, Util.binomialc(0, 3, 0.1), 1e-12);
        assertEquals(1.0, Util.binomialc(3, 3, 0.1), 1e-12);
        assertEquals(1.0, Util.binomialc(2, 3, 0.0), 1e-12);
        assertEquals(0.0, Util.binomialc(2, 3, 1.0), 1e-12);
        assertEquals(1.0, Util.binomialc(3, 3, 1.0), 1e-12);
    }

    /** The least number that keeps the chance of too many faults below the target, counted exactly */
    @Test
    public void theRingsAreAsManyAsTheTargetNeeds() {
        for (int bias : new int[] { 2, 3 }) {
            for (double pByz : new double[] { 0.01, 0.1, 0.15, 0.2, 0.25 }) {
                for (int cardinality : new int[] { 4, 5, 7, 10, 13, 20, 50, 100 }) {
                    var most = (cardinality - 1) / bias;
                    var expected = 1;
                    while (expected < most && tooMany(expected, bias * expected + 1, pByz) > 0.99999 / cardinality) {
                        expected++;
                    }
                    assertEquals(expected, Context.minMajority(pByz, cardinality, 0.99999, bias),
                                 "bias: " + bias + " pByz: " + pByz + " cardinality: " + cardinality);
                }
            }
        }
        assertEquals(1, Context.minMajority(0.1, 20, 0.99999, 2));
        assertEquals(2, Context.minMajority(0.1, 100, 0.99999, 2));
        assertEquals(4, Context.minMajority(0.1, 100, 0.99999, 3));
        // too few members to reach the target
        assertEquals(2, Context.minMajority(0.2, 7, 0.99999, 3));
    }

    @Test
    public void noNumberOfRingsIsEnoughWhenTooManyAreFaulty() {
        assertThrows(IllegalArgumentException.class, () -> Context.minMajority(0.34, 100, 0.99999, 3));
        assertThrows(IllegalArgumentException.class, () -> Context.minMajority(0.5, 100, 0.99999, 2));
        assertThrows(IllegalArgumentException.class, () -> Context.minMajority(0.1, 3, 0.99999, 3), "too few members");
    }

    /** @return the probability that more than t of n are faulty */
    private static double tooMany(int t, int n, double p) {
        var sum = 0.0;
        for (int i = t + 1; i <= n; i++) {
            var ways = 1.0;
            for (int j = 0; j < i; j++) {
                ways = ways * (n - j) / (j + 1);
            }
            sum += ways * Math.pow(p, i) * Math.pow(1 - p, n - i);
        }
        return sum;
    }

    @Test
    public void incrementBreaksTwoThirdsMajority() {
        double epsilon = 0.99999;
        double[] probabilityByzantine = new double[] { 0.01, 0.10, 0.15, 0.20 };

        for (double pByz : probabilityByzantine) {
            int tPrev = 0;
            for (int card = 4; card < 10_000; card++) {
                try {
                    var t = Context.minMajority(pByz, card, epsilon, 3);
                    if (t != tPrev) {
                        System.out.printf("Bias: 3 T: %s K: %s Pbyz: %s Cardinality: %s%n", t, (3 * t) + 1, pByz, card);
                    }
                    tPrev = t;
                } catch (Exception e) {
                    System.out.printf("Cannot calulate Pbyz: %s Cardinality: %s%n", pByz, card);
                }
            }
        }
    }

    @Test
    public void predecessor() {
        Member predecessor = context.predecessor(0, members.get(6));
        assertEquals(5, members.indexOf(predecessor));
        assertEquals(members.size() - 1, members.indexOf(context.predecessor(0, members.get(0))));
    }

    @Test
    public void predecessors() {
        Collection<Member> predecessors = context.streamPredecessors(0, members.get(5),
                                                                     m -> m.equals(members.get(members.size() - 3)))
                                                 .collect(Collectors.toList());
        assertFalse(predecessors.isEmpty());
        assertEquals(7, predecessors.size());
    }

    @Test
    public void rank() {
        assertEquals(members.size() - 2, context.rank(0, members.get(0), members.get(members.size() - 1)));

        assertEquals(members.size() - 2,
                     context.rank(0, members.get(members.size() - 1), members.get(members.size() - 2)));

        assertEquals(members.size() - 2, context.rank(0, members.get(1), members.get(0)));

        assertEquals(7, context.rank(0, members.get(5), members.get(3)));

        assertEquals(4, context.rank(0, members.get(2), members.get(7)));
    }

    @Test
    public void successor() {
        assertEquals(5, members.indexOf(context.successor(0, members.get(4))));
        assertEquals(0, members.indexOf(context.successor(0, members.get(members.size() - 1))));

        for (int i = 0; i < members.size(); i++) {
            int successor = (i + 1) % members.size();
            assertEquals(successor, members.indexOf(context.successor(0, members.get(i))));
        }
    }

    @Test
    public void successors() {
        Collection<Member> successors = context.streamSuccessors(0, members.get(5), m -> m.equals(members.get(3)))
                                               .collect(Collectors.toList());
        assertFalse(successors.isEmpty());
        assertEquals(7, successors.size());
    }

    @Test
    public void testRingCalculation() {
        double epsilon = 0.99999;
        double[] probabilityByzantine = new double[] { 0.01, 0.10, 0.15, 0.20, 0.25, 0.33 };
        int[] cardinality = new int[] { 10, 100, 1_000, 10_000, 1_000_000, 10_000_000 };

        for (double pByz : probabilityByzantine) {
            for (int card : cardinality) {
                int t = Context.minMajority(pByz, card, epsilon);
                System.out.printf("Bias: 2 T: %s K: %s Pbyz: %s Cardinality: %s%n", t, (2 * t) + 1, pByz, card);
            }
        }
    }

    @Test
    public void testRingCalculationTwoThirdsMajority() {
        double epsilon = 0.99999;
        double[] probabilityByzantine = new double[] { 0.01, 0.10, 0.15, 0.20 };
        int[] cardinality = new int[] { 10, 100, 1_000, 10_000, 1_000_000, 10_000_000 };

        for (double pByz : probabilityByzantine) {
            for (int card : cardinality) {
                try {
                    int t = Context.minMajority(pByz, card, epsilon, 3);
                    System.out.printf("Bias: 3 T: %s K: %s Pbyz: %s Cardinality: %s%n", t, (3 * t) + 1, pByz, card);
                } catch (Exception e) {
                    System.out.printf("Cannot calulate Pbyz: %s Cardinality: %s%n", pByz, card);
                }
            }
        }
    }

    @Test
    public void theRing() {

        assertEquals(members.size(), context.size());

        for (int start = 0; start < members.size(); start++) {
            int index = start + 1;
            for (Member member : context.traverse(0, members.get(start))) {
                if (index == members.size()) {
                    index = 0; // wrap around
                }
                assertEquals(members.get(index), member);
                index++;
            }
        }
    }

    /** Also where the way from the one to the other goes over the top of the ring */
    @Test
    public void isBetween() {
        for (int r = 0; r < context.getRingCount(); r++) {
            var ring = List.copyOf(((DynamicContextImpl<Member>) context).rings().toList().get(r).members());
            var size = ring.size();
            for (int p = 0; p < size; p++) {
                for (int i = 0; i < size; i++) {
                    for (int s = 0; s < size; s++) {
                        var expected = i == p || i == s || p == s
                        || Math.floorMod(i - p, size) < Math.floorMod(s - p, size);
                        assertEquals(expected, context.isBetween(r, ring.get(p), ring.get(i), ring.get(s)),
                                     "ring: %s predecessor: %s item: %s successor: %s".formatted(r, p, i, s));
                    }
                }
            }
        }
    }
}
