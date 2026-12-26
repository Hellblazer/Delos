/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo.simulation.verification;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Watches the chains of the nodes of a cluster: that they are one chain, and that it grows on every node.
 *
 * @author hal.hildebrand
 */
public class ChainWatch {

    /** What a node says of its chain. The hash is that of the block it was asked for, if it still has it */
    public record NodeChain(long height, boolean halted, Optional<String> hash) {

        /** Reads the answer of a node, lines of key=value */
        public static NodeChain parse(String answer) {
            var values = new HashMap<String, String>();
            answer.lines().map(line -> line.split("=", 2)).filter(pair -> pair.length == 2)
                  .forEach(pair -> values.put(pair[0], pair[1]));
            if (!values.containsKey("height")) {
                throw new IllegalArgumentException("No chain in: " + answer);
            }
            return new NodeChain(Long.parseLong(values.get("height")), Boolean.parseBoolean(values.get("halted")),
                                 Optional.ofNullable(values.get("hash")).filter(hash -> !hash.isBlank()));
        }
    }

    /** The nodes that are watched */
    public interface Nodes {
        List<String> names() throws Exception;

        /** The chain of the node, with the hash of its block at the height, or empty if the node does not answer */
        Optional<NodeChain> chain(String node, long height);
    }

    private record Growth(long height, Instant since) {
    }

    private       int                 compared;
    private final int                 expected;
    private final Map<String, Growth> growth = new TreeMap<>();
    /** The heights of those that answered the last check */
    private final Map<String, Long>   heads  = new TreeMap<>();
    private final Nodes               nodes;
    private final Duration            patience;

    /**
     * @param expected how many nodes there are
     * @param patience how long the chain of a node may stay as it is
     */
    public ChainWatch(Nodes nodes, int expected, Duration patience) {
        this.nodes = nodes;
        this.expected = expected;
        this.patience = patience;
    }

    /** The height each node had when its chain last grew */
    public synchronized Map<String, Long> heights() {
        var heights = new TreeMap<String, Long>();
        growth.forEach((node, last) -> heights.put(node, last.height));
        return heights;
    }

    /** Whether every node is there and has a chain */
    public synchronized boolean ready() {
        return heights().values().stream().filter(height -> height >= 0).count() >= expected;
    }

    /** Whether the last check had the chains of two nodes to compare. What it found right is little without */
    public synchronized boolean compared() {
        return compared > 1;
    }

    /**
     * What the last check would let pass because there is time, at the end when there is none: each node has to have
     * answered, and to have gone on.
     *
     * @param before the heights each has to be above
     * @return what is wrong, empty if nothing is
     */
    public synchronized List<String> missing(Map<String, Long> before) {
        var wrong = new ArrayList<String>();
        if (growth.size() < expected) {
            wrong.add("Only %s of %s nodes are there at the end".formatted(growth.size(), expected));
        }
        growth.forEach((node, last) -> {
            if (!heads.containsKey(node)) {
                wrong.add("%s has no chain to show at the end".formatted(node));
            } else if (heads.get(node) <= before.getOrDefault(node, -1L)) {
                wrong.add("%s does not go on at the end, at height %s".formatted(node, heads.get(node)));
            }
        });
        if (!compared()) {
            wrong.add("The chains could not be compared at the end");
        }
        return wrong;
    }

    /**
     * Ask every node.
     *
     * @return what is wrong, empty if nothing is
     */
    public synchronized List<String> check(Instant now) {
        var wrong = new ArrayList<String>();
        try {
            nodes.names().forEach(node -> growth.putIfAbsent(node, new Growth(-1, now)));
        } catch (Exception e) {
            // each node known is still asked, and does not get away with it for longer than the patience
        }
        heads.clear();
        compared = 0;
        for (var node : List.copyOf(growth.keySet())) {
            var chain = nodes.chain(node, 0);
            chain.ifPresent(found -> {
                if (found.halted) {
                    wrong.add("%s has halted at height %s".formatted(node, found.height));
                }
                if (found.height >= 0) {
                    heads.put(node, found.height);
                }
                if (found.height > growth.get(node).height) {
                    growth.put(node, new Growth(found.height, now));
                }
            });
            var last = growth.get(node);
            if (Duration.between(last.since, now).compareTo(patience) > 0) {
                wrong.add("%s %s, at height %s since %s".formatted(node, chain.isPresent() ? "does not go on"
                                                                                          : "does not answer",
                                                                   last.height, last.since));
            }
        }
        if (!heads.isEmpty()) {
            compare(heads.values().stream().mapToLong(Long::longValue).min().getAsLong(), heads, wrong);
        }
        return wrong;
    }

    // At the height of the node that is furthest behind, which all have but those that dropped it after a checkpoint
    private void compare(long height, Map<String, Long> heads, List<String> wrong) {
        var byHash = new TreeMap<String, List<String>>();
        for (var node : heads.keySet()) {
            nodes.chain(node, height)
                 .flatMap(NodeChain::hash)
                 .ifPresent(hash -> byHash.computeIfAbsent(hash, _ -> new ArrayList<>()).add(node));
        }
        compared = byHash.values().stream().mapToInt(List::size).sum();
        if (byHash.size() > 1) {
            wrong.add("Different blocks at height %s: %s".formatted(height, byHash));
        }
    }
}
