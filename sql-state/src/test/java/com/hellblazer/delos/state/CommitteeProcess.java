/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.delos.state;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.hellblazer.delos.archipelago.Constants;
import com.hellblazer.delos.archipelago.LocalServer;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.archipelago.RouterImpl;
import com.hellblazer.delos.archipelago.ServerConnectionCache;
import com.hellblazer.delos.choam.CHOAM;
import com.hellblazer.delos.choam.Founding;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.MvStoreBuilder;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.Parameters.RuntimeParameters;
import com.hellblazer.delos.context.DynamicContextImpl;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.joou.ULong;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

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
     * @param found - whether the members are told that they are the founders
     * @param log             - what the process prints
     */
    CommitteeProcess(File directory, boolean found, File log) throws IOException {
        this(directory, found, log, CARDINALITY);
    }

    CommitteeProcess(File directory, boolean found, File log, int cardinality) throws IOException {
        this(directory, found, log, cardinality, 0, false);
    }

    /**
     * @param epochs - of a view, or 0 for as many as usual
     */
    CommitteeProcess(File directory, boolean found, File log, int cardinality, int epochs) throws IOException {
        this(directory, found, log, cardinality, epochs, false);
    }

    /**
     * @param rests - whether members rest while there is nothing to order, for up to a minute, which is much more than
     *              anything may take in a test. The views are short then
     */
    CommitteeProcess(File directory, boolean found, File log, int cardinality, boolean rests) throws IOException {
        this(directory, found, log, cardinality, 0, rests);
    }

    private CommitteeProcess(File directory, boolean found, File log, int cardinality, int epochs, boolean rests)
    throws IOException {
        var java = new File(System.getProperty("java.home"), "bin/java").getAbsolutePath();
        process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                                     CommitteeProcess.class.getName(), directory.getAbsolutePath(),
                                     Boolean.toString(found), Integer.toString(cardinality),
                                     Integer.toString(epochs), Boolean.toString(rests)).redirectError(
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
                                    Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                                    Boolean.parseBoolean(args[4]));
        var reader = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (var command = reader.readLine(); command != null; command = reader.readLine()) {
            var words = command.split(" ", 2);
            String reply;
            try {
                reply = switch (words[0]) {
                    case "start" -> committee.start(words.length == 1 ? "" : words[1]);
                    case "restart" -> committee.restart(Integer.parseInt(words[1]));
                    case "load" -> committee.load(words[1]);
                    case "chains" -> committee.chains();
                    case "split" -> committee.split(Integer.parseInt(words[1]));
                    case "leave-one-ahead" -> committee.leaveOneAhead();
                    case "assembled" -> committee.assembled();
                    case "views" -> committee.views();
                    case "forget" -> committee.membership(words[1], false);
                    case "learn" -> committee.membership(words[1], true);
                    case "log" -> log(words[1]);
                    case "active" -> String.valueOf(
                    committee.started.stream().map(committee.choams::get).allMatch(CHOAM::active));
                    case "genesis" -> committee.genesis();
                    case "heights" -> committee.choams.stream().map(CHOAM::currentHeight).toList().toString();
                    case "cut" -> committee.cut(words.length == 1 ? "" : words[1]);
                    case "halted" -> committee.choams.stream().map(c -> c.halted().isPresent()).toList().toString();
                    case "dropped" -> committee.dropped(Integer.parseInt(words[1]));
                    case "seated" -> committee.seated(Integer.parseInt(words[1]));
                    case "behind" -> committee.choams.stream().map(CHOAM::behindTheStores).map(
                    kept -> kept.map(ULong::toString).orElse("no")).toList().toString();
                    case "execute" -> committee.execute(words[1]);
                    case "execute-by" -> committee.executeBy(words[1]);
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

    // <logger>=<level>
    private static String log(String setting) {
        var words = setting.split("=");
        ((Logger) LoggerFactory.getLogger(words[0])).setLevel(
        Level.valueOf(words[1]));
        return "ok";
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

    /**
     * End the process as a crash would, once one member has the block of a new view and no other has. The member has a
     * seat in the committee of the view that ends. Neither do the others have the votes for the block, unless the other
     * member that is answered has them.
     *
     * @return that member
     */
    Ahead leaveOneAhead() throws InterruptedException {
        var words = endWith("leave-one-ahead").split(" ");
        return new Ahead(Integer.parseInt(words[0]), Integer.parseInt(words[1]), Long.parseLong(words[2]));
    }

    /**
     * End the process as a crash would, once a member has the block that names the next committee. The members have
     * agreed on the next view then, and their keys for it are still to come.
     *
     * @return the height of that block
     */
    long assembled() throws InterruptedException {
        return Long.parseLong(endWith("assembled"));
    }

    // the last answer of a process that then ends by itself
    private String endWith(String command) throws InterruptedException {
        commands.println(command);
        if (!process.waitFor(330, TimeUnit.SECONDS) || process.exitValue() != 3) {
            throw new IllegalStateException(command + ", alive: " + process.isAlive() + " replies: " + replies);
        }
        var reply = replies.poll(10, TimeUnit.SECONDS);
        if (reply == null) {
            throw new IllegalStateException("No answer to: " + command);
        }
        return reply;
    }

    /** Stop the members, close their stores and end the process */
    void stop() throws InterruptedException {
        ask("stop");
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The committee did not stop");
        }
    }

    /**
     * The one member that has the block of the new view
     *
     * @param member - its number
     * @param seated - the number of another member with a seat in the view before
     * @param height - of the block
     */
    record Ahead(int member, int seated, long height) {
    }

    /** The member that was the first to publish a view block, and the height of that */
    private record Published(Digest by, long height) {
    }

    private static class Members {
        private final List<CHOAM>           choams  = new ArrayList<>();
        private final List<Router>          routers = new ArrayList<>();
        private final List<SqlStateMachine> states  = new ArrayList<>();
        private final TreeSet<Integer> started = new TreeSet<>();
        private final List<SigningMember>             members  = new ArrayList<>();
        private volatile Set<Digest>        cutOff   = Set.of();
        private final Map<Digest, AtomicInteger>      steps    = new ConcurrentHashMap<>();
        private final List<DynamicContextImpl<Member>> contexts = new ArrayList<>(); // what each member knows

        private final File                             directory;
        private final String                           prefix   = UUID.randomUUID().toString();
        private final int                              epochs;
        private final boolean                          rests;

        private Members(File directory, boolean found, int cardinality, int epochs, boolean rests) throws Exception {
            this.directory = directory;
            this.epochs = epochs;
            this.rests = rests;
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(new byte[] { 6, 6, 6 });
            var stereotomy = new StereotomyImpl(new MemKeyStore(), new MemKERL(DigestAlgorithm.DEFAULT), entropy);
            for (int i = 0; i < cardinality; i++) {
                members.add(new ControlledIdentifierMember(stereotomy.newIdentifier()));
            }
            for (int i = 0; i < cardinality; i++) {
                var context = new DynamicContextImpl<Member>(DigestAlgorithm.DEFAULT.getOrigin(), cardinality, 0.2, 3);
                members.forEach(context::activate);
                contexts.add(context);
                routers.add(null);
                states.add(null);
                choams.add(null);
                create(i, found);
            }
        }

        // the member of this number, on what it has in its files
        private void create(int i, boolean found) throws Exception {
            var member = members.get(i);
            var context = contexts.get(i);
            var home = new File(directory, "member-" + i);
            home.mkdirs();
            var router = new LocalServer(prefix, member).router(ServerConnectionCache.newBuilder().setTarget(30),
                                                                 RouterImpl::defaultServerLimit, null,
                                                                 List.of(gate(member.getId())));
            routers.set(i, router);
            var state = new SqlStateMachine(member.getId(),
                                            "jdbc:h2:file:" + new File(home, "state").getAbsolutePath(),
                                            new Properties(), new File(home, "checkpoints"));
            states.set(i, state);
            var params = Parameters.newBuilder()
                                   .setGossipDuration(Duration.ofMillis(10))
                                   .setCheckpointBlockDelta(10) // a member is soon too late for the blocks
                                   .setMvBuilder(new MvStoreBuilder().setFileName(new File(home, "blocks")))
                                   .setProducer(ProducerParameters.newBuilder()
                                                                  .setGossipDuration(Duration.ofMillis(10))
                                                                  .setBatchInterval(Duration.ofMillis(15))
                                                                  .build());
            if (epochs > 0) {
                params.getProducer().ethereal().setNumberOfEpochs(epochs).setEpochsHeld(5);
            }
            if (rests) {
                params.getProducer()
                      .ethereal()
                      .setNumberOfEpochs(2)
                      .setEpochLength(11)
                      .setSlowestPace(Duration.ofMinutes(1));
            }
            var founding = Founding.of(members, params.settings(_ -> List.of()), DigestAlgorithm.DEFAULT.getLast());
            if (found) {
                params.setFounding(founding);
            } else {
                params.setGenesisViewId(founding.digest(params.getDigestAlgorithm()));
            }
            params.getProducer().ethereal().setSigner(member);
            choams.set(i, new CHOAM(params.build(RuntimeParameters.newBuilder()
                                                               .setContext(context)
                                                               .setMember(member)
                                                               .setCommunications(router)
                                                               .setCheckpointer(state.getCheckpointer())
                                                               .setRestorer(state.getBootstrapper())
                                                               .setGenesisData(_ -> CHOAM.toGenesisData(List.of()))
                                                               .setProcessor(state.getExecutor())
                                                               .build())));
        }

        // stop one member and start it again, while the others go on
        private String restart(int i) throws Exception {
            routers.get(i).close(Duration.ZERO);
            if (!choams.get(i).close(Duration.ofSeconds(30))) {
                throw new IllegalStateException("Still at work: " + i);
            }
            states.get(i).close();
            create(i, false);
            return start(String.valueOf(i));
        }

        private String execute(String sql) throws Exception {
            return execute(sql, started.first());
        }

        private String execute(String sql, int client) throws Exception {
            states.get(client)
                  .getMutator(choams.get(client).getSession())
                  .execute(Mutator.batch(sql), 3, Duration.ofSeconds(10))
                  .get(60, TimeUnit.SECONDS);
            return "ok";
        }

        // <member> <sql>
        private String executeBy(String how) throws Exception {
            var words = how.split(" ", 2);
            return execute(words[1], Integer.parseInt(words[0]));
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

        // the class of a member with a seat is not public
        private String seated(int member) {
            var committee = choams.get(member).committeeState().getCommittee();
            return String.valueOf(committee != null && committee.getClass().getSimpleName().equals("Associate"));
        }

        // cut these members off from the others, and nobody else
        private String cut(String numbers) {
            cutOff = Arrays.stream(numbers.split(","))
                           .filter(number -> !number.isEmpty())
                           .map(number -> members.get(Integer.parseInt(number)).getId())
                           .collect(Collectors.toSet());
            return "ok";
        }

        // whether this member would stop at a block that no running member keeps any more. It still gets the ones before
        // it: all keep the blocks that begin a view, the checkpoints, and the block after each of those
        private String dropped(int member) {
            var last = choams.get(member).getBlockStore().getLastBlock().height();
            return String.valueOf(started.stream().map(choams::get).allMatch(c -> {
                var current = c.currentHeight();
                if (current == null) {
                    return false;
                }
                var needed = last.add(1);
                while (needed.compareTo(current) <= 0 && c.getBlockStore().containsBlock(needed)) {
                    needed = needed.add(1);
                }
                return needed.compareTo(current) < 0;
            }));
        }

        // "ok" if no two members have different blocks at a height
        private String chains() {
            var known = new HashMap<Long, Digest>();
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

        // <id>[ by <member>]: insert rows from the id on, one after the other, until the process ends
        private String load(String how) {
            var words = how.split(" by ");
            var from = Integer.parseInt(words[0]);
            var client = words.length == 1 ? started.first() : Integer.valueOf(words[1]);
            Thread.ofVirtual().start(() -> {
                for (int id = from; ; id++) {
                    try {
                        execute("merge into t values (" + id + ")", client);
                    } catch (Exception e) {
                        // a timeout, or this member has skipped blocks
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
            var before = Arrays.stream(last).max().orElseThrow();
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
                    before = IntStream.range(0, last.length).mapToLong(this::view).max().orElseThrow();
                }
                Thread.onSpinWait();
            }
            return "no split";
        }

        // End the process as a crash would, when one member has the block of a new view and the others cannot make it. Two
        // of the four seats get the units of consensus late, so that one of the other two is the first to have the votes
        private String leaveOneAhead() throws InterruptedException {
            var published = new ArrayBlockingQueue<Published>(1);
            var above = new AtomicLong(highestView());
            var everyone = members.stream().map(SigningMember::getId).collect(Collectors.toSet());
            // on the thread of the producer, before the block leaves it: accepting it takes long enough for the others to
            // get the votes for it as well
            var watch = new AppenderBase<ILoggingEvent>() {
                @Override
                protected void append(ILoggingEvent event) {
                    if (event.getMessage().startsWith("Publishing: {}")
                    && event.getArgumentArray()[0] == com.hellblazer.delos.choam.proto.Block.BodyCase.RECONFIGURE) {
                        var height = ((ULong) event.getArgumentArray()[2]).longValue();
                        if (height > above.get()) {
                            cutOff = everyone;
                            above.set(Long.MAX_VALUE);
                            published.add(new Published((Digest) event.getArgumentArray()[4], height));
                        }
                    }
                }
            };
            var logger = (Logger) LoggerFactory.getLogger(CHOAM.class);
            watch.setContext(logger.getLoggerContext());
            watch.start();
            logger.addAppender(watch);
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(300); // about one try in five does it, at 8 s each
            for (int round = 0; System.nanoTime() < deadline; round++) {
                var started = above.get();
                while (highestView() < started) {
                    Thread.sleep(10);
                }
                var seats = committee();
                Collections.rotate(seats, round);
                var pair = seats.subList(0, 2);
                seats.subList(2, seats.size()).forEach(i -> steps.put(members.get(i).getId(), new AtomicInteger()));
                Published first = null;
                while (first == null && System.nanoTime() < deadline) {
                    // time for the units of these to get to the pair, and for the pair to go on until it needs more
                    first = published.poll(100, TimeUnit.MILLISECONDS);
                    if (first == null) {
                        steps.values().forEach(s -> s.set(1));
                    }
                }
                steps.clear();
                if (first == null) {
                    break;
                }
                var ahead = indexOf(first.by);
                if (pair.contains(ahead)) {
                    endUnlessOthersGetIt(ahead, pair.get(1 - pair.indexOf(ahead)), first.height);
                } else {
                    System.out.println(first + " is not of: " + pair);
                }
                cutOff = Set.of();
                above.set(first.height); // the next view then
            }
            return "none ahead";
        }

        /**
         * One member has the block. Cut it off, and another with a seat, and see whether the rest come to the block with
         * what they know between them. They have no quorum. If they do not, they will not after a restart either.
         */
        private void endUnlessOthersGetIt(int ahead, int seated, long height) throws InterruptedException {
            var lock = choams.get(seated).headLock.writeLock();
            lock.lock(); // it takes no block
            try {
                cutOff = Set.of(members.get(ahead).getId(), members.get(seated).getId());
                for (int i = 0; i < 200; i++) {
                    for (int r = 0; r < choams.size(); r++) {
                        if (r != ahead && choams.get(r).currentHeight().longValue() >= height) {
                            System.out.println("View at: " + height + " is on: " + r + " as well, after: " + i * 10 + " ms");
                            return;
                        }
                    }
                    Thread.sleep(10);
                }
                if (view(ahead) != height) {
                    System.out.println("View at: " + height + " is not on: " + ahead);
                    return;
                }
                choams.get(ahead).getBlockStore().sync();
                System.out.println(REPLY + ahead + " " + seated + " " + height);
                System.out.flush();
                Runtime.getRuntime().halt(3);
            } finally {
                lock.unlock();
            }
        }

        private int indexOf(Digest member) {
            return members.stream().map(SigningMember::getId).toList().indexOf(member);
        }

        // the members in the committee of the highest view
        private List<Integer> committee() {
            return choams.stream().map(c -> c.blockChainState().getView()).filter(v -> v != null)
                         .max(Comparator.comparingLong(v -> v.height().longValue())).map(v -> seats(v.block))
                         .orElseThrow();
        }

        /**
         * A member that is held back learns of the units of others only a step at a time: one gossip that it starts, or
         * one update that it is sent. It gets no signatures on blocks, or it could be the first to have enough of them. What
         * it has made goes to the others all the same.
         */
        private boolean heldBack(String method, Digest from, Digest to) {
            if (method.equals("delos.choam.BlockCertifier/certify") && steps.containsKey(to)
            || method.equals("delos.choam.BlockCertifier/lacking") && steps.containsKey(from)) {
                return true;
            }
            var taker = method.equals("ethereal.Gossiper/gossip") ? from
                                                                  : method.equals("ethereal.Gossiper/update") ? to : null;
            var step = taker == null ? null : steps.get(taker);
            return step != null && step.getAndUpdate(n -> Math.max(0, n - 1)) == 0;
        }

        // no call from or to a member that is cut off arrives
        private ServerInterceptor gate(Digest to) {
            return new ServerInterceptor() {
                @Override
                public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                                   ServerCallHandler<Q, R> next) {
                    var cut = cutOff;
                    var from = QualifiedBase64.digest(headers.get(Constants.METADATA_CLIENT_ID_KEY));
                    if (cut.contains(to) || cut.contains(from) || heldBack(
                    call.getMethodDescriptor().getFullMethodName(), from, to)) {
                        call.close(Status.UNAVAILABLE.withDescription("cut off"), new Metadata());
                        return new ServerCall.Listener<>() {
                        };
                    }
                    return next.startCall(call, headers);
                }
            };
        }

        // the numbers of the members in the committee that the view block begins
        private List<Integer> seats(com.hellblazer.delos.choam.proto.Block view) {
            var joins = (view.hasGenesis() ? view.getGenesis().getInitialView() : view.getReconfigure()).getJoinsList();
            var ids = joins.stream().map(j -> Digest.from(j.getMember().getVm().getId())).toList();
            var seats = new ArrayList<Integer>();
            for (int i = 0; i < members.size(); i++) {
                if (ids.contains(members.get(i).getId())) {
                    seats.add(i);
                }
            }
            return seats;
        }

        // End the process as a crash would, when a member has the block that names the next committee
        private String assembled() {
            var before = choams.stream().mapToLong(c -> c.currentHeight().longValue()).max().orElseThrow();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < deadline) {
                for (var choam : choams) {
                    var head = choam.blockChainState().getHead();
                    if (head.height().longValue() > before && head.block.hasAssemble()) {
                        System.out.println(REPLY + head.height());
                        System.out.flush();
                        Runtime.getRuntime().halt(3);
                    }
                }
                Thread.onSpinWait();
            }
            return "not assembled";
        }

        // <member> at <members>: whether these have the member in their membership
        private String membership(String change, boolean known) {
            var words = change.split(" at ");
            var member = members.get(Integer.parseInt(words[0]));
            Arrays.stream(words[1].split(",")).map(Integer::valueOf).map(contexts::get).forEach(c -> {
                if (known) {
                    c.activate(member);
                } else {
                    c.remove(member);
                }
            });
            return "ok";
        }

        // the height of the last view block of each member, -1 for one that has no chain
        private String views() {
            return IntStream.range(0, choams.size()).mapToObj(this::view).toList().toString();
        }

        private long highestView() {
            return IntStream.range(0, choams.size()).mapToLong(this::view).max().orElseThrow();
        }

        // the height of the last view block the member has stored
        private long view(int i) {
            var view = choams.get(i).blockChainState().getView().height();
            return view == null ? -1 : view.longValue();
        }

        // all members, or those of the numbers
        private String start(String numbers) {
            var starting = numbers.isEmpty() ? IntStream.range(0, choams.size()).boxed().toList()
                                             : Arrays.stream(numbers.split(",")).map(Integer::valueOf).toList();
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
