/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.EndpointProvider;
import com.hellblazer.delos.choam.StoreReport;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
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
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Whole members, each in a process of its own, that are killed at work and started again on their files. About ten minutes */
@Tag("stress")
public class DomainRestartTest {
    private static final int CARDINALITY = 5;

    @TempDir(cleanup = CleanupMode.ON_SUCCESS)
    private Path directory;

    private       List<String>                    endpoints = endpoints(CARDINALITY);
    private       int                             epochs    = 6;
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

    /**
     * So many of those that vote on the next view are gone for good that the view cannot change. The rest name them, and
     * the chain works on. Then a person follows the steps: all are stopped, their stores are looked at, and the rest is
     * started as a new group, the first one alone and the others with it as their only seed.
     * <p>
     * The views of the chain are so long that the founding committee stays, which has all eight members and goes on
     * without two. A later one has four of the eight. Both that are lost could be among them, and it cannot go on then.
     */
    @Test
    public void aGroupThatLostTooManyVotersIsPutTogetherAgain() throws Exception {
        var members = IntStream.range(0, 8).boxed().toList();
        endpoints = endpoints(members.size());
        epochs = 10_000;
        form(members);
        var any = running.firstEntry().getValue();
        var genesis = any.ask("genesis");
        var committee = any.ask("chain");
        assertEquals("written", any.ask("write before"));
        written.add("before");
        var observers = Arrays.stream(any.ask("observers").split(",")).map(Integer::parseInt).toList();
        var lost = observers.subList(0, observers.size() - Integer.parseInt(any.ask("majority")) + 1);
        System.out.println("observers: " + observers + " lost: " + lost);
        assertEquals(2, lost.size(), "the committee cannot go on without more");
        for (var i : lost) {
            kill(i);
        }

        awaitAll("missing", lost.stream().map(String::valueOf).collect(Collectors.joining(",")));
        assertEquals("written", running.firstEntry().getValue().ask("write without"));
        written.add("without");
        awaitWritten();

        var rest = List.copyOf(running.keySet());
        var height = heights().stream().mapToLong(Long::parseLong).max().orElseThrow();
        for (var i : rest) {
            kill(i);
        }
        assertTrue(canGoOn(members), "of all stores");
        assertTrue(canGoOn(rest), "the seats are not enough");

        form(rest.reversed());
        awaitAll("view", running.firstEntry().getValue().ask("view"));
        assertEquals("written", running.get(rest.getFirst()).ask("write after"));
        written.add("after");
        awaitWritten();
        awaitAll("genesis", genesis);
        awaitAll("chain", committee);
        awaitAll("missing", "");
        for (var h = height; h <= height + 1; h++) {
            var hash = running.firstEntry().getValue().ask("hash " + h);
            assertNotEquals("null", hash, "height: " + h);
            awaitAll("hash " + h, hash);
        }
        assertTrue(heights().stream().mapToLong(Long::parseLong).max().orElseThrow() > height, "no more blocks");
        System.out.println("at the end: " + states());
    }

    // What the command says of the stores of these members
    private boolean canGoOn(List<Integer> members) {
        return StoreReport.report(members.stream().map(i -> home(i).resolve("blocks").toFile()).toList(),
                                  DigestAlgorithm.DEFAULT, System.out);
    }

    private static List<String> endpoints(int members) {
        return IntStream.range(0, members).mapToObj(_ -> EndpointProvider.allocatePort()).toList();
    }

    private Path home(int member) {
        return directory.resolve("member-" + member);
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
        awaitAll("count", String.valueOf(order.size()));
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
        var home = Files.createDirectories(home(i));
        running.put(i, new DomainProcess(home, i, endpoints, epochs, new File("target", "domain-" + i + ".log")));
    }

    private String states() {
        var states = new ArrayList<String>();
        running.forEach((i, p) -> states.add("\n" + i + ": " + ask(p, "state") + " " + ask(p, "count")));
        return states.toString();
    }
}
