/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Whole members, each in a process of its own, that are killed at work and started again on their files. About eight minutes */
@Tag("stress")
public class DomainRestartTest {
    private static final int CARDINALITY = 5;

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    private Path directory;

    private final List<String>                    endpoints = IntStream.range(0, CARDINALITY)
                                                                       .mapToObj(_ -> EndpointProvider.allocatePort())
                                                                       .toList();
    private final TreeMap<Integer, DomainProcess> running   = new TreeMap<>();
    private final Set<String>                     written   = new TreeSet<>();

    @AfterEach
    public void after() throws Exception {
        for (var process : running.values()) {
            process.close();
        }
    }

    /** Twice, and another member is the first of the new Fireflies group each time. All that was reported stays */
    @Test
    public void aGroupKilledAtWorkGoesOn() throws Exception {
        form(IntStream.range(0, CARDINALITY).boxed().toList());
        var genesis = running.firstEntry().getValue().ask("genesis");
        for (int round = 1; round < 3; round++) {
            var last = round;
            running.forEach((i, p) -> ask(p, "load r" + last + "-" + i + "-"));
            Thread.sleep(5_000);
            var height = heights().stream().mapToLong(Long::parseLong).max().orElseThrow();
            for (var i : List.copyOf(running.keySet())) {
                kill(i);
            }
            var order = IntStream.range(0, CARDINALITY).mapToObj(i -> (i + last) % CARDINALITY).toList();
            form(order);
            assertEquals("written", running.get(order.getLast()).ask("write again" + round));
            written.add("again" + round);
            awaitWritten();
            running.values().forEach(p -> assertEquals(genesis, ask(p, "genesis")));
            assertTrue(heights().stream().mapToLong(Long::parseLong).max().orElseThrow() > height, "no more blocks");
        }
    }

    /** One after the other, each at once, before the others have voted it out. The group works on */
    @Test
    public void eachMemberIsKilledAndComesBackAtOnce() throws Exception {
        form(IntStream.range(0, CARDINALITY).boxed().toList());
        for (int i = 0; i < CARDINALITY; i++) {
            var other = (i + 1) % CARDINALITY;
            assertEquals("written", running.get(other).ask("write before" + i));
            written.add("before" + i);
            comeBack(i, other);
            awaitAll("active", "true");
            assertEquals("written", running.get(i).ask("write after" + i));
            written.add("after" + i);
            awaitWritten();
        }
    }

    private String ask(DomainProcess process, String command) {
        try {
            return process.ask(command);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitAll(String command, String answer) {
        assertTrue(Utils.waitForCondition(150_000, 200, () -> running.values()
                                                                     .stream()
                                                                     .allMatch(p -> ask(p, command).equals(answer))),
                   () -> "not " + command + " " + answer + ": " + states());
    }

    // each member has all that some member has reported as written
    private void awaitWritten() {
        assertTrue(Utils.waitForCondition(60_000, 500, () -> running.values().stream().allMatch(p -> lacking(p).isEmpty())),
                   () -> "lacking: " + running.values().stream().map(this::lacking).toList() + states());
    }

    // The others may be voting the member out when it is here again. Then it is out until it is started once more (Delos-g6t3)
    private void comeBack(int i, int other) throws Exception {
        for (int start = 0; start < 3; start++) {
            kill(i);
            open(i);
            assertEquals("joined", running.get(i).ask("join " + other), this::states);
            assertEquals("started", running.get(i).ask("start"));
            // Long enough for a vote that has begun
            var in = 0;
            for (var end = System.nanoTime() + 60_000_000_000L; in < 20 && System.nanoTime() < end; Thread.sleep(1_000)) {
                in = running.values().stream().allMatch(p -> ask(p, "count").equals(String.valueOf(CARDINALITY))) ? in + 1 : 0;
            }
            if (in == 20) {
                return;
            }
        }
        fail("it does not come back: " + states());
    }

    private void form(List<Integer> order) throws Exception {
        for (var i : order) {
            open(i);
        }
        var first = order.getFirst();
        assertEquals("joined", running.get(first).ask("join"));
        var joining = order.stream()
                           .skip(1)
                           .map(i -> CompletableFuture.supplyAsync(() -> ask(running.get(i), "join " + first)))
                           .toList();
        for (var join : joining) {
            assertEquals("joined", join.get(), this::states);
        }
        awaitAll("count", String.valueOf(CARDINALITY));
        running.values().forEach(p -> assertEquals("started", ask(p, "start")));
        awaitAll("active", "true");
    }

    private List<String> heights() {
        return running.values().stream().map(p -> ask(p, "height")).toList();
    }

    private void kill(int i) throws Exception {
        var process = running.remove(i);
        process.close();
        written.addAll(process.written);
    }

    private List<String> lacking(DomainProcess process) {
        var held = Set.of(ask(process, "names").split(","));
        return written.stream().filter(name -> !held.contains(name)).toList();
    }

    private void open(int i) throws Exception {
        var home = Files.createDirectories(directory.resolve("member-" + i));
        running.put(i, new DomainProcess(home, i, endpoints, new File("target", "domain-" + i + ".log")));
    }

    private String states() {
        var states = new ArrayList<String>();
        running.forEach((i, p) -> states.add("\n" + i + ": " + ask(p, "state") + " " + ask(p, "count")));
        return states.toString();
    }
}
