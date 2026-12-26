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

    private final int                 expected;
    private final Map<String, Growth> growth = new TreeMap<>();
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
        var heads = new TreeMap<String, Long>();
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
        if (byHash.size() > 1) {
            wrong.add("Different blocks at height %s: %s".formatted(height, byHash));
        }
    }
}
