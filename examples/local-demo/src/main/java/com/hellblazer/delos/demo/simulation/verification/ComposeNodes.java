/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo.simulation.verification;

import com.hellblazer.delos.demo.simulation.verification.ChainWatch.NodeChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The nodes of a Docker Compose cluster. Only one of them has a port on the host, so each is asked from within.
 *
 * @author hal.hildebrand
 */
public class ComposeNodes implements ChainWatch.Nodes {
    private static final Logger  log      = LoggerFactory.getLogger(ComposeNodes.class);
    private static final Pattern SERVICES = Pattern.compile("bootstrap|kernel\\d+|node");

    /* The name of the container, when, the thread, the level and the logger. See the pattern in logback.xml */
    private static final Pattern ERROR = Pattern.compile("^(\\S+)\\s+\\|.*?\\] ERROR (\\S+) - ");

    private final String composeFile;

    public ComposeNodes(String composeFile) {
        this.composeFile = composeFile;
    }

    @Override
    public Optional<NodeChain> chain(String node, long height) {
        try {
            return Optional.of(NodeChain.parse(
            run("docker", "exec", node, "curl", "-sf", "-m", "5", "http://localhost:8080/chain?height=" + height)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (IOException | IllegalArgumentException e) {
            log.warn("No chain from: {}: {}", node, e.getMessage());
            return Optional.empty();
        }
    }

    /** With those that have stopped */
    @Override
    public List<String> names() throws IOException, InterruptedException {
        return run("docker", "compose", "-f", composeFile, "ps", "-a", "--format", "{{.Service}} {{.Name}}")
               .lines()
               .map(line -> line.trim().split(" "))
               .filter(pair -> pair.length == 2 && SERVICES.matcher(pair[0]).matches())
               .map(pair -> pair[1])
               .toList();
    }

    /**
     * The errors that the nodes have logged, from the logs of the cluster
     *
     * @return the first error of each logger, with how many it has logged
     */
    public static List<String> errors(Stream<String> logs) {
        var first = new LinkedHashMap<String, String>();
        var counts = new HashMap<String, Integer>();
        logs.forEach(line -> {
            var error = ERROR.matcher(line);
            if (error.find()) {
                first.putIfAbsent(error.group(2), line);
                counts.merge(error.group(2), 1, Integer::sum);
            }
        });
        return first.entrySet()
                    .stream()
                    .map(e -> "%s errors of %s, the first: %s".formatted(counts.get(e.getKey()), e.getKey(), e.getValue()))
                    .toList();
    }

    private static String run(String... command) throws IOException, InterruptedException {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            process.getOutputStream().close();
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!process.waitFor(10, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("failed: " + String.join(" ", command));
            }
            return output;
        } finally {
            process.destroy();
        }
    }
}
