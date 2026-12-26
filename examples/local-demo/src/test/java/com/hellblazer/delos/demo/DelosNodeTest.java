/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.demo.NodeConfig.NodeType;
import com.hellblazer.delos.stereotomy.EstablishmentSeal;
import com.hellblazer.delos.stereotomy.Verifiers.Standing;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The nodes as they run in the containers, here in one process
 *
 * @author hal.hildebrand
 */
public class DelosNodeTest {
    private static final List<String> FOUNDERS = List.of("bootstrap-0", "kernel-1", "kernel-2", "kernel-3");

    private final List<DelosNode> nodes = new ArrayList<>();
    @TempDir
    private       Path            data;

    @AfterEach
    public void after() {
        nodes.parallelStream().forEach(DelosNode::stop);
    }

    /** Connections and notes are checked against the keys of the nodes, and these can be replaced */
    @Test
    public void theFoundersFormAGroupAndRotate() throws Exception {
        var bootstrap = port();
        for (var id : FOUNDERS) {
            var first = nodes.isEmpty();
            var node = new DelosNode(
            new NodeConfig(first ? NodeType.BOOTSTRAP : NodeType.KERNEL, id, "localhost", bootstrap,
                           first ? bootstrap : port(), 0, 0, 10, 3, 0.1, FOUNDERS, Duration.ofMillis(20),
                           Duration.ofMillis(500), Duration.ofSeconds(30), Duration.ZERO, data, data.resolve("checkpoints"), 512));
            nodes.add(node);
            node.initialize();
            Thread.ofVirtual().start(Utils.wrapped(() -> {
                try {
                    node.start();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, LoggerFactory.getLogger(DelosNodeTest.class)));
        }
        assertTrue(Utils.waitForCondition(60_000, () -> nodes.stream().allMatch(DelosNode::isCHOAMActive)),
                   "no genesis");
        assertTrue(nodes.stream().allMatch(this::isKnown), "some do not know the keys of all");

        var rotated = nodes.getLast();
        rotated.getMember().getIdentifier().rotate();
        assertTrue(Utils.waitForCondition(30_000, () -> isKnown(rotated)), "some do not know the new keys");
        assertTrue(Utils.waitForCondition(30_000, () -> nodes.stream()
                                                             .allMatch(n -> n.getView().getContext().activeCount()
                                                             == FOUNDERS.size())), "one was voted out");
    }

    private boolean isKnown(DelosNode node) {
        var current = EstablishmentSeal.of(node.getMember().getEvent(), DigestAlgorithm.DEFAULT);
        var identifier = node.getMember().getIdentifier().getIdentifier();
        return nodes.stream().allMatch(n -> n.getKeys().standing(identifier, current) == Standing.CURRENT);
    }

    private static int port() {
        return EndpointProvider.reify(EndpointProvider.allocatePort()).getPort();
    }
}
