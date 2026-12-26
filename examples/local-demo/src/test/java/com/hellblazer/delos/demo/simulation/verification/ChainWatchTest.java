/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo.simulation.verification;

import com.hellblazer.delos.demo.simulation.verification.ChainWatch.NodeChain;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the watch over the chains of a cluster finds wrong
 */
class ChainWatchTest {

    private static class Node {
        long    height;
        boolean halted;
        boolean silent;
        String  chain = "main";
        long    from;

        Optional<NodeChain> at(long asked) {
            return silent ? Optional.empty() : Optional.of(new NodeChain(height, halted,
                                                                         asked < from || asked > height
                                                                         ? Optional.empty()
                                                                         : Optional.of(chain + asked)));
        }
    }

    private final TreeMap<String, Node> cluster = new TreeMap<>();
    private final ChainWatch            watch   = new ChainWatch(new ChainWatch.Nodes() {
        @Override
        public Optional<NodeChain> chain(String node, long height) {
            return cluster.get(node).at(height);
        }

        @Override
        public List<String> names() {
            return List.copyOf(cluster.keySet());
        }
    }, 3, Duration.ofMinutes(5));

    private Instant now = Instant.parse("2026-01-01T00:00:00Z");

    ChainWatchTest() {
        for (var name : List.of("a", "b", "c")) {
            cluster.put(name, new Node());
        }
    }

    private List<String> after(int minutes) {
        now = now.plus(Duration.ofMinutes(minutes));
        return watch.check(now);
    }

    @Test
    void aChainThatGrowsOnEveryNodeIsFine() {
        for (int i = 0; i < 10; i++) {
            cluster.get("a").height += 100;
            cluster.get("b").height += 90;
            cluster.get("c").height += 95;
            assertEquals(List.of(), after(4));
        }
        assertTrue(watch.ready());
    }

    @Test
    void theClusterIsReadyWhenEveryNodeHasAChain() {
        cluster.get("c").height = -1;
        after(0);
        assertFalse(watch.ready());
        cluster.get("c").height = 0;
        after(1);
        assertTrue(watch.ready());
    }

    @Test
    void anotherBlockAtTheSameHeightIsFoundAtOnce() {
        cluster.values().forEach(node -> node.height = 7);
        cluster.get("b").height = 9;
        cluster.get("b").chain = "fork";
        assertEquals(List.of("Different blocks at height 7: {fork7=[b], main7=[a, c]}"), after(0));
    }

    @Test
    void aNodeThatDroppedTheBlockHasNoSay() {
        cluster.values().forEach(node -> node.height = 7);
        cluster.get("a").height = 300;
        cluster.get("a").from = 200;
        assertEquals(List.of(), after(0));
    }

    @Test
    void aNodeThatStaysBehindOrIsGoneIsFound() {
        after(0);
        for (int i = 0; i < 2; i++) {
            cluster.get("a").height += 10;
            cluster.get("c").silent = true;
            var wrong = after(3);
            assertEquals(i == 0 ? 0 : 2, wrong.size(), wrong.toString());
            if (i == 1) {
                assertTrue(wrong.getFirst().startsWith("b does not go on, at height 0"), wrong.toString());
                assertTrue(wrong.getLast().startsWith("c does not answer, at height 0"), wrong.toString());
            }
        }
    }

    @Test
    void aNodeThatHaltedIsFoundAtOnce() {
        cluster.get("b").halted = true;
        assertEquals(List.of("b has halted at height 0"), after(0));
    }

    private List<String> atTheEnd(Map<String, Long> before) {
        assertEquals(List.of(), watch.check(now));
        return watch.missing(before);
    }

    @Test
    void atTheEndEveryNodeAnswersAndHasGoneOn() {
        cluster.values().forEach(node -> node.height = 7);
        after(0);
        var before = watch.heights();
        assertEquals(3, atTheEnd(before).size(), "none has gone on");
        cluster.values().forEach(node -> node.height = 8);
        assertEquals(List.of(), atTheEnd(before));

        cluster.get("b").silent = true;
        assertEquals(List.of(), after(1), "it has more time as long as there is a next check");
        assertEquals(List.of("b has no chain to show at the end"), atTheEnd(before));
        cluster.get("b").silent = false;
        cluster.get("b").height = 7;
        assertEquals(List.of("b does not go on at the end, at height 7"), atTheEnd(before));
    }

    @Test
    void whatIsNotComparedIsNotFoundRight() {
        cluster.values().forEach(node -> node.height = 7);
        after(0);
        assertTrue(watch.compared());
        cluster.get("a").silent = true;
        cluster.get("b").silent = true;
        assertEquals(List.of(), after(1));
        assertFalse(watch.compared());
        cluster.get("c").silent = true;
        assertEquals(List.of(), after(1));
        assertFalse(watch.compared());
        assertTrue(atTheEnd(watch.heights()).contains("The chains could not be compared at the end"));
    }

    @Test
    void aNodeThatNeverCameIsMissedAtTheEnd() {
        cluster.remove("c");
        cluster.values().forEach(node -> node.height = 7);
        assertEquals(List.of("Only 2 of 3 nodes are there at the end"), atTheEnd(Map.of()));
    }

    @Test
    void theErrorsOfTheNodesAreFound() {
        var logs = """
                   delos-kernel1      | 2026-01-01T00:00:01.1Z 2026-01-01 00:00:01.100 [main] INFO  c.h.d.choam.CHOAM - an ERROR of - another
                   delos-kernel1      | 2026-01-01T00:00:02.1Z 2026-01-01 00:00:02.100 [Linear[[00] on: [a2]]] ERROR c.h.d.choam.CHOAM - first
                   local-demo-node-1  | 2026-01-01T00:00:03.1Z 2026-01-01 00:00:03.100 [virtual-1] ERROR c.h.d.choam.CHOAM - second
                   delos-prometheus   | 2026-01-01T00:00:03.1Z ts=2026-01-01T00:00:03.100Z level=error component=tsdb
                   """;
        var errors = ComposeNodes.errors(logs.lines());
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.getFirst().startsWith("2 errors of c.h.d.choam.CHOAM, the first: delos-kernel1"), errors.toString());
        assertTrue(errors.getFirst().endsWith("first"), errors.toString());
    }

    @Test
    void theAnswerOfANodeIsRead() {
        assertEquals(new NodeChain(12, false, Optional.of("Fabc=")), NodeChain.parse("height=12\nhalted=false\nhash=Fabc=\n"));
        assertEquals(new NodeChain(-1, true, Optional.empty()), NodeChain.parse("height=-1\nhalted=true\nhash=\n"));
        assertThrows(IllegalArgumentException.class, () -> NodeChain.parse("not found"));
    }
}
