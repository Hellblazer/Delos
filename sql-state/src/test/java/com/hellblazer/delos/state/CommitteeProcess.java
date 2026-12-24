/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import org.joou.ULong;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * A committee of four in a process of its own, with its stores in files. A process can be killed, and gives up its file
 * locks when it ends, so a test can restart the committee on the same stores as an operator would. The members keep their
 * identities from one process to the next.
 * <p>
 * The process reads commands from its input, one per line, and answers each with one line that starts with {@link #REPLY}.
 */
class CommitteeProcess implements AutoCloseable {
    static final int CARDINALITY = 4;

    private static final String REPLY = "REPLY ";

    private final Process               process;
    private final BlockingQueue<String> replies = new LinkedBlockingQueue<>();
    private final PrintStream           commands;

    /**
     * @param directory       - of the stores of the members
     * @param generateGenesis - whether the members may form a genesis
     * @param log             - what the process prints
     */
    CommitteeProcess(File directory, boolean generateGenesis, File log) throws IOException {
        this(directory, generateGenesis, log, CARDINALITY);
    }

    CommitteeProcess(File directory, boolean generateGenesis, File log, int cardinality) throws IOException {
        var java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                                     CommitteeProcess.class.getName(), directory.getAbsolutePath(),
                                     Boolean.toString(generateGenesis), Integer.toString(cardinality)).redirectError(
        ProcessBuilder.Redirect.appendTo(log)).start();
        commands = new PrintStream(process.getOutputStream(), true, UTF_8);
        Thread.ofVirtual().start(() -> {
            try (var output = new PrintStream(new java.io.FileOutputStream(log, true), true, UTF_8);
                 var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
                for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                    output.println(line);
                    if (line.startsWith(REPLY)) {
                        replies.add(line.substring(REPLY.length()));
                    }
                }
            } catch (IOException e) {
                // the process ended
            }
        });
    }

    public static void main(String[] args) throws Exception {
        var committee = new Members(new File(args[0]), Boolean.parseBoolean(args[1]),
                                    Integer.parseInt(args[2]));
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (var command = reader.readLine(); command != null; command = reader.readLine()) {
            var words = command.split(" ", 2);
            String reply;
            try {
                reply = switch (words[0]) {
                    case "start" -> committee.start(words.length == 1 ? "" : words[1]);
                    case "load" -> committee.load(Integer.parseInt(words[1]));
                    case "chains" -> committee.chains();
                    case "split" -> committee.split(Integer.parseInt(words[1]));
                    case "active" -> String.valueOf(
                    committee.started.stream().map(committee.choams::get).allMatch(CHOAM::active));
                    case "genesis" -> committee.genesis();
                    case "heights" -> committee.choams.stream().map(CHOAM::currentHeight).toList().toString();
                    case "execute" -> committee.execute(words[1]);
                    case "query" -> committee.query(words[1]);
                    case "stop" -> committee.stop();
                    default -> throw new IllegalArgumentException(command);
                };
            } catch (Throwable t) {
                t.printStackTrace();
                reply = "failed: " + t.toString().lines().findFirst().orElse("");
            }
            System.out.println(REPLY + reply);
            if (words[0].equals("stop")) {
                break;
            }
        }
        System.exit(0);
    }

    /** End the process as a crash would */
    @Override
    public void close() throws InterruptedException {
        kill();
    }

    /** The answer to the command */
    String ask(String command) throws InterruptedException {
        commands.println(command);
        var reply = replies.poll(120, TimeUnit.SECONDS);
        if (reply == null) {
            throw new IllegalStateException("No answer to: " + command + " alive: " + process.isAlive());
        }
        return reply;
    }

    void kill() throws InterruptedException {
        process.destroyForcibly();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The committee did not die");
        }
    }

    /** End the process as a crash would, once this many members have the block of a new view and the others do not */
    void split(int ahead) throws InterruptedException {
        commands.println("split " + ahead);
        if (!process.waitFor(90, TimeUnit.SECONDS) || process.exitValue() != 3) {
            throw new IllegalStateException("Not split, alive: " + process.isAlive() + " replies: " + replies);
        }
    }

    /** Stop the members, close their stores and end the process */
    void stop() throws InterruptedException {
        ask("stop");
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The committee did not stop");
        }
    }

    private static class Members {
        private final List<CHOAM>           choams  = new ArrayList<>();
        private final List<Router>          routers = new ArrayList<>();
        private final List<SqlStateMachine> states  = new ArrayList<>();
        private final java.util.TreeSet<Integer> started = new java.util.TreeSet<>();

        private Members(File directory, boolean generateGenesis, int cardinality) throws Exception {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
            var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getOrigin(), cardinality, 0.2, 3);
            var members = new ArrayList<SigningMember>();
            for (int i = 0; i < cardinality; i++) {
                members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            }
            members.forEach(context::activate);
            var prefix = UUID.randomUUID().toString();
            for (int i = 0; i < cardinality; i++) {
                var member = members.get(i);
                var home = new File(directory, "member-" + i);
                home.mkdirs();
                var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(30));
                routers.add(router);
                var state = new SqlStateMachine(member.getId(),
                                                "jdbc:h2:file:" + new File(home, "state").getAbsolutePath(),
                                                new Properties(), new File(home, "checkpoints"));
                states.add(state);
                var params = Parameters.newBuilder()
                                       .setGenerateGenesis(generateGenesis)
                                       .setGenesisViewId(DigestAlgorithm.DEFAULT.getLast())
                                       .setGossipDuration(Duration.ofMillis(10))
                                       .setMvBuilder(new MvStoreBuilder().setFileName(new File(home, "blocks")))
                                       .setProducer(ProducerParameters.newBuilder()
                                                                      .setGossipDuration(Duration.ofMillis(10))
                                                                      .setBatchInterval(Duration.ofMillis(15))
                                                                      .build());
                params.getProducer().ethereal().setSigner(member);
                choams.add(new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                                   .setContext(context)
                                                                   .setMember(member)
                                                                   .setCommunications(router)
                                                                   .setCheckpointer(state.getCheckpointer())
                                                                   .setRestorer(state.getBootstrapper())
                                                                   .setGenesisData(_ -> CHOAM.toGenesisData(List.of()))
                                                                   .setProcessor(state.getExecutor())
                                                                   .build())));
            }
        }

        private String execute(String sql) throws Exception {
            states.get(started.first())
                  .getMutator(choams.get(started.first()).getSession())
                  .execute(Mutator.batch(sql), 3, Duration.ofSeconds(10))
                  .get(60, TimeUnit.SECONDS);
            return "ok";
        }

        // the hash of block 0 of each member
        private String genesis() {
            return choams.stream().map(c -> c.getBlockStore().getBlock(ULong.valueOf(0))).map(
            b -> b == null ? Digest.NONE : b.hash).toList().toString();
        }

        private String query(String sql) throws Exception {
            var results = new ArrayList<String>();
            for (var i : started) {
                try (var connection = states.get(i).newConnection(); var statement = connection.createStatement();
                     var result = statement.executeQuery(sql)) {
                    result.next();
                    results.add(result.getString(1));
                }
            }
            return results.toString();
        }

        // "ok" if no two members have different blocks at a height
        private String chains() {
            var known = new java.util.HashMap<Long, Digest>();
            for (var choam : choams) {
                var height = choam.currentHeight();
                for (long h = 0; height != null && h <= height.longValue(); h++) {
                    var block = choam.getBlockStore().getBlock(ULong.valueOf(h));
                    var other = block == null ? null : known.putIfAbsent(h, block.hash);
                    if (other != null && !other.equals(block.hash)) {
                        return "differ at: " + h;
                    }
                }
            }
            return "ok";
        }

        // Insert rows from the id on, one after the other, until the process ends
        private String load(int from) {
            Thread.ofVirtual().start(() -> {
                for (int id = from; ; id++) {
                    try {
                        execute("merge into t values (" + id + ")");
                    } catch (Exception e) {
                        // a view change cancels what waits
                    }
                }
            });
            return "loading";
        }

        // End the process as a crash would, when so many members have the block of a new view and the others do not
        private String split(int ahead) {
            var last = new long[choams.size()];
            for (int i = 0; i < last.length; i++) {
                last[i] = view(i);
            }
            var before = java.util.Arrays.stream(last).max().orElseThrow();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < deadline) {
                int with = 0;
                for (int i = 0; i < last.length; i++) {
                    if (view(i) > before) {
                        with++;
                    }
                }
                if (with == ahead) {
                    Runtime.getRuntime().halt(3);
                }
                if (with > ahead) { // missed it, the next one then
                    before = java.util.stream.IntStream.range(0, last.length).mapToLong(this::view).max().orElseThrow();
                }
                Thread.onSpinWait();
            }
            return "no split";
        }

        // the height of the last view block the member has stored
        private long view(int i) {
            var view = choams.get(i).getBlockStore().getLastView();
            return view == null ? -1 : view.height().longValue();
        }

        // all members, or those of the numbers
        private String start(String numbers) {
            var starting = numbers.isEmpty() ? java.util.stream.IntStream.range(0, choams.size()).boxed().toList()
                                             : java.util.Arrays.stream(numbers.split(",")).map(Integer::valueOf).toList();
            starting.forEach(i -> routers.get(i).start());
            starting.forEach(i -> choams.get(i).start());
            started.addAll(starting);
            return "started";
        }

        private String stop() {
            choams.forEach(CHOAM::stop);
            routers.forEach(r -> r.close(Duration.ZERO));
            states.forEach(SqlStateMachine::close);
            return "stopped";
        }
    }
}
