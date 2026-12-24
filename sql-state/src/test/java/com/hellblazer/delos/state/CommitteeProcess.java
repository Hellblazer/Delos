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
        var java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                                     CommitteeProcess.class.getName(), directory.getAbsolutePath(),
                                     Boolean.toString(generateGenesis)).redirectError(log).start();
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
        var committee = new Members(new File(args[0]), Boolean.parseBoolean(args[1]));
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (var command = reader.readLine(); command != null; command = reader.readLine()) {
            var words = command.split(" ", 2);
            String reply;
            try {
                reply = switch (words[0]) {
                    case "start" -> committee.start();
                    case "active" -> String.valueOf(committee.choams.stream().allMatch(CHOAM::active));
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

        private Members(File directory, boolean generateGenesis) throws Exception {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
            var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getOrigin(), CARDINALITY, 0.2, 3);
            var members = new ArrayList<SigningMember>();
            for (int i = 0; i < CARDINALITY; i++) {
                members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            }
            members.forEach(context::activate);
            var prefix = UUID.randomUUID().toString();
            for (int i = 0; i < CARDINALITY; i++) {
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
            states.getFirst()
                  .getMutator(choams.getFirst().getSession())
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
            for (var state : states) {
                try (var connection = state.newConnection(); var statement = connection.createStatement();
                     var result = statement.executeQuery(sql)) {
                    result.next();
                    results.add(result.getString(1));
                }
            }
            return results.toString();
        }

        private String start() {
            routers.forEach(Router::start);
            choams.forEach(CHOAM::start);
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
