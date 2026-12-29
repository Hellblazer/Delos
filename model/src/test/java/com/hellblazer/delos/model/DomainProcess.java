/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.model;

import com.hellblazer.delos.archipelago.MtlsServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.archipelago.StandardEpProvider;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.delphinius.Oracle;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.fireflies.Observers;
import com.hellblazer.delos.fireflies.View.Participant;
import com.hellblazer.delos.fireflies.View.Seed;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.membership.stereotomy.MemberCertificate;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.StereotomyValidator;
import com.hellblazer.delos.stereotomy.Verifiers;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.netty.handler.ssl.ClientAuth;
import org.joou.ULong;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * One member of a group: a process domain in a process of its own, over mutual TLS, with all it keeps in files. It can be
 * killed, and started again on the same files. The members keep their identities and endpoints.
 * <p>
 * The process reads commands from its input, one per line, and answers each with one line that starts with {@link #REPLY}.
 */
class DomainProcess implements AutoCloseable {
    private static final String DONE  = "DONE ";
    private static final String REPLY = "REPLY ";

    /** The names this member has reported as written while it worked under load */
    final Set<String> written = ConcurrentHashMap.newKeySet();

    private final PrintStream           commands;
    private final Process               process;
    private final BlockingQueue<String> replies = new LinkedBlockingQueue<>();

    /**
     * @param directory - of the files of the member
     * @param index     - the number of the member
     * @param endpoints - of all the founders
     * @param epochs    - that a view of the chain lasts for
     * @param log       - what the process prints
     */
    DomainProcess(Path directory, int index, List<String> endpoints, int epochs, File log) throws IOException {
        var java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        process = new ProcessBuilder(java, "-Xmx512m", "--enable-native-access=ALL-UNNAMED", "-cp",
                                     System.getProperty("java.class.path"), DomainProcess.class.getName(),
                                     directory.toAbsolutePath().toString(), Integer.toString(index),
                                     String.join(",", endpoints), Integer.toString(epochs)).redirectError(
        ProcessBuilder.Redirect.appendTo(log)).start();
        commands = new PrintStream(process.getOutputStream(), true, UTF_8);
        Thread.ofVirtual().start(() -> {
            try (var output = new PrintStream(new FileOutputStream(log, true), true, UTF_8);
                 var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), UTF_8))) {
                for (var line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (line.startsWith(REPLY)) {
                        replies.add(line.substring(REPLY.length()));
                    } else if (line.startsWith(DONE)) {
                        written.add(line.substring(DONE.length()));
                    } else {
                        output.println(line);
                    }
                }
            } catch (IOException e) {
                // the process ended
            }
        });
    }

    public static void main(String[] args) throws Exception {
        var member = new Member(Path.of(args[0]), Integer.parseInt(args[1]), List.of(args[2].split(",")),
                                Integer.parseInt(args[3]));
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (var command = reader.readLine(); command != null; command = reader.readLine()) {
            var words = command.split(" ", 2);
            String reply;
            try {
                reply = switch (words[0]) {
                    case "join" -> member.join(words.length == 1 ? List.of() : List.of(words[1].split(",")));
                    case "start" -> member.start();
                    case "active" -> String.valueOf(member.domain.active());
                    case "count" -> String.valueOf(member.domain.getFoundation().getContext().activeCount());
                    case "genesis" -> String.valueOf(member.domain.choam.getBlockStore().hash(ULong.valueOf(0)));
                    case "height" -> String.valueOf(member.domain.choam.currentHeight());
                    case "state" -> member.domain.logState() + " view: " + member.domain.choam.getViewId();
                    case "write" -> member.write(words[1]);
                    case "load" -> member.load(words[1]);
                    case "names" -> member.names();
                    case "hash" ->
                    String.valueOf(member.domain.choam.getBlockStore().hash(ULong.valueOf(Long.parseLong(words[1]))));
                    case "view" -> String.valueOf(Observers.view(member.domain.getFoundation()));
                    case "observers" -> member.numbers(Observers.of(member.domain.getFoundation()));
                    case "majority" -> String.valueOf(Observers.majority(member.domain.getFoundation()));
                    case "chain" -> String.valueOf(member.domain.choam.getViewId());
                    case "missing" -> member.numbers(member.domain.getFoundation().getMissingVoters());
                    default -> throw new IllegalArgumentException(command);
                };
            } catch (Throwable t) {
                t.printStackTrace();
                reply = "failed: " + t.toString().lines().findFirst().orElse("");
            }
            System.out.println(REPLY + reply.replace('\n', ' '));
        }
        Runtime.getRuntime().halt(0); // the test is gone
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

    /** End the process as a crash would */
    @Override
    public void close() throws InterruptedException {
        process.destroyForcibly();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The member did not die");
        }
    }

    private static class Member {
        private final ProcessDomain                    domain;
        private final List<String>                     endpoints;
        private final List<ControlledIdentifierMember> founders = new ArrayList<>();

        private Member(Path directory, int index, List<String> endpoints, int epochs) throws Exception {
            this.endpoints = endpoints;
            for (int i = 0; i < endpoints.size(); i++) {
                var entropy = SecureRandom.getInstance("SHA1PRNG");
                entropy.setSeed(new byte[] { 6, 8, (byte) i });
                founders.add(new ControlledIdentifierMember(
                new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy).newIdentifier()));
            }
            var params = Parameters.newBuilder()
                                   .setGossipDuration(Duration.ofMillis(10))
                                   .setBootstrap(Parameters.BootstrapParameters.newBuilder()
                                                                               .setGossipDuration(Duration.ofMillis(10))
                                                                               .build())
                                   .setProducer(Parameters.ProducerParameters.newBuilder()
                                                                             .setGossipDuration(Duration.ofMillis(10))
                                                                             .setBatchInterval(Duration.ofMillis(50))
                                                                             .setEthereal(Config.newBuilder()
                                                                                                .setNumberOfEpochs(epochs)
                                                                                                .setEpochLength(33))
                                                                             .build());
            params.setFounding(new Founding(founders.stream().map(ControlledIdentifierMember::getId).toList(),
                                            Domain.settings(params, null), DigestAlgorithm.DEFAULT.getOrigin()));
            params.setMvBuilder(new Parameters.MvStoreBuilder().setFileName(directory.resolve("blocks").toFile()));
            var member = founders.get(index);
            var endpoint = endpoints.get(index);
            var keys = new Verifiers.DelegatedVerifiers(Verifiers.NONE);
            var provider = new StandardEpProvider(endpoint, ClientAuth.REQUIRE, new StereotomyValidator(keys),
                                                  m -> ((Participant) m).endpoint());
            Router router = new MtlsServer(member, provider, new MemberCertificate(member, Duration.ofDays(1)),
                                           keys).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                        Executors.newVirtualThreadPerTaskExecutor());
            var pd = new ProcessDomain.ProcessDomainParameters("jdbc:h2:file:" + directory.resolve("state"),
                                                               Duration.ofSeconds(5),
                                                               "jdbc:h2:file:" + directory.resolve("dht"),
                                                               directory.resolve("checkpoints"), Duration.ofMillis(10),
                                                               0.00125, Duration.ofSeconds(5), 3,
                                                               Duration.ofMillis(100), 10, 0.1,
                                                               "jdbc:h2:file:" + directory.resolve("keys"));
            domain = new ProcessDomain(DigestAlgorithm.DEFAULT.getOrigin(), member, pd, params,
                                       RuntimeParameters.newBuilder()
                                                        .setFoundation(FoundationSeal.getDefaultInstance())
                                                        .setContext(new DynamicContextImpl<>(
                                                        DigestAlgorithm.DEFAULT.getLast(), endpoints.size(), 0.2, 3))
                                                        .setCommunications(router), endpoint,
                                       com.hellblazer.delos.fireflies.Parameters.newBuilder(), null);
            keys.setDelegate(domain.getVerifiers());
            router.start();
        }

        // Join the group that the members with these numbers are in, or be the first of one
        private String join(List<String> seeds) throws InterruptedException {
            var joined = new CountDownLatch(1);
            domain.getFoundation()
                  .start(joined::countDown, Duration.ofMillis(10), seeds.stream().map(Integer::parseInt).map(i -> {
                      return new Seed(founders.get(i).getIdentifier().getIdentifier(), endpoints.get(i));
                  }).toList());
            return joined.await(100, TimeUnit.SECONDS) ? "joined" : "not joined";
        }

        // <prefix>: write names, one after the other, until the process ends
        private String load(String prefix) {
            Thread.ofVirtual().start(() -> {
                for (int i = 0; ; i++) {
                    try {
                        write(prefix + i);
                        System.out.println(DONE + prefix + i);
                    } catch (Exception e) {
                        // it may have been written or not
                    }
                }
            });
            return "loading";
        }

        private String names() throws Exception {
            var names = new ArrayList<String>();
            try (var connection = domain.sqlStateMachine.newConnection(); var statement = connection.createStatement();
                 var rows = statement.executeQuery("select name from delphinius.namespace")) {
                while (rows.next()) {
                    names.add(rows.getString(1));
                }
            }
            return String.join(",", names);
        }

        // of the members, in order
        private String numbers(Set<Digest> ids) {
            return IntStream.range(0, founders.size())
                            .filter(i -> ids.contains(founders.get(i).getId()))
                            .mapToObj(String::valueOf)
                            .collect(Collectors.joining(","));
        }

        private String start() {
            domain.start();
            return "started";
        }

        private String write(String name) throws Exception {
            domain.getDelphi().add(new Oracle.Namespace(name)).get(60, TimeUnit.SECONDS);
            return "written";
        }
    }
}
