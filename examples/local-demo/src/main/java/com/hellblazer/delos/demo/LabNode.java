/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.demo;

import com.google.protobuf.ByteString;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.choam.support.MicrometerChoamMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import com.google.protobuf.BytesValue;
import com.hellblazer.delos.choam.Parameters;
import com.hellblazer.delos.choam.Parameters.ProducerParameters;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.QualifiedBase64;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link DelosNode} for measurements on real machines, without an application. It writes for a while, one transaction
 * after the other with a pause between them, or from several writers at once, then rests, and ends by itself. It records
 * in the data directory, all times in milliseconds since 1970:
 * <ul>
 *   <li>{@code writes.csv}: when each write was submitted, how long it took, and whether it succeeded</li>
 *   <li>{@code blocks.csv}: when each block was applied, its height and its hash</li>
 *   <li>{@code samples.csv}: each second the state of the node, the size of the committee and whether this node has a seat
 *   in it, its processor time and memory, and the counters of the machine for the processor and the network cards</li>
 *   <li>{@code counters.csv}: at the end of each phase what Delos has counted since the start: how often, and the sum, which is
 *   in bytes where the name says so</li>
 * </ul>
 * Next to the settings of {@link NodeConfig} it takes DELOS_LAB_WARMUP_S, DELOS_LAB_WRITE_S, DELOS_LAB_REST_S,
 * DELOS_LAB_WRITERS (how many write at once, each one after the other), DELOS_LAB_PAUSE_MS (between two writes of a
 * writer) and DELOS_LAB_PAYLOAD (random bytes a transaction). DELOS_LAB_ORDERING_MS and DELOS_LAB_BROADCAST_MS are the two
 * gossip intervals of CHOAM, DELOS_LAB_BATCH_MS its batch interval, DELOS_LAB_EPOCHS the number of epochs that a committee
 * serves, and DELOS_LAB_SLOWEST_PACE_MS and DELOS_LAB_FASTEST_PACE_MS the paces of Ethereal. DELOS_LAB_RETRY_MS is the first
 * pause before a transaction that was not taken is offered again. These seven stay at the defaults of Delos if they are not
 * given, and so does everything else of CHOAM.
 * DELOS_GOSSIP_DURATION_MS is that of Fireflies only.
 *
 * @author hal.hildebrand
 */
public class LabNode extends DelosNode {
    private static final Logger log = LoggerFactory.getLogger(LabNode.class);

    private final PrintWriter blocks;
    private final PrintWriter counters;
    private final Path        dir;
    private       MeterRegistry registry;
    private final PrintWriter samples;
    private final AtomicLong  viewChanges = new AtomicLong();
    private final PrintWriter writes;

    LabNode(NodeConfig config) throws IOException {
        super(config);
        dir = config.dataDir();
        Files.createDirectories(dir);
        writes = csv("writes.csv", "submitted,ms,ok");
        blocks = csv("blocks.csv", "at,height,hash");
        counters = csv("counters.csv", "at,phase,name,count,sum");
        samples = csv("samples.csv", "at,phase,height,active,view_members,view_changes,committee,seat,process_cpu_ms,rss_kb,"
        + "machine_busy,machine_steal,machine_total,rx_bytes,tx_bytes,lo_bytes");
    }

    public static void main(String[] args) {
        try {
            var node = new LabNode(NodeConfig.fromEnvironment());
            node.initialize();
            node.getView().register("LabNode", _ -> node.viewChanges.incrementAndGet());
            node.start();
            node.measure();
            node.stop();
            System.exit(0);
        } catch (Throwable e) {
            log.error("The measurement failed", e);
            System.exit(1);
        }
    }

    private static int setting(String name, int otherwise) {
        var value = System.getenv(name);
        return value == null || value.isBlank() ? otherwise : Integer.parseInt(value.trim());
    }

    @Override
    protected Parameters.Builder choamParameters() {
        var producer = ProducerParameters.newBuilder();
        var params = Parameters.newBuilder();
        var ordering = setting("DELOS_LAB_ORDERING_MS", 0);
        if (ordering > 0) {
            producer.setGossipDuration(Duration.ofMillis(ordering));
        }
        var batch = setting("DELOS_LAB_BATCH_MS", 0);
        if (batch > 0) {
            producer.setBatchInterval(Duration.ofMillis(batch));
        }
        var epochs = setting("DELOS_LAB_EPOCHS", 0);
        if (epochs > 0) {
            producer.getEthereal().setNumberOfEpochs(epochs);
        }
        // 0 is a value of these two: no rest, and no least time between two units
        var slowest = setting("DELOS_LAB_SLOWEST_PACE_MS", -1);
        if (slowest >= 0) {
            producer.getEthereal().setSlowestPace(Duration.ofMillis(slowest));
        }
        var fastest = setting("DELOS_LAB_FASTEST_PACE_MS", -1);
        if (fastest >= 0) {
            producer.getEthereal().setFastestPace(Duration.ofMillis(fastest));
        }
        var broadcast = setting("DELOS_LAB_BROADCAST_MS", 0);
        if (broadcast > 0) {
            params.setGossipDuration(Duration.ofMillis(broadcast));
        }
        var retry = setting("DELOS_LAB_RETRY_MS", 0);
        if (retry > 0) {
            params.getSubmitPolicy().setInitialBackoff(Duration.ofMillis(retry));
        }
        // The nodes keep nothing, so none of them may restart while the group forms
        return params.setProducer(producer.build()).setFoundWithoutStore(true);
    }

    @Override
    protected ChoamMetrics choamMetrics(Digest context, MeterRegistry registry) {
        this.registry = registry;
        return new MicrometerChoamMetrics(context, registry);
    }

    @Override
    protected TransactionExecutor processor() {
        return new TransactionExecutor() {
            @Override
            public void beginBlock(ULong height, Digest hash) {
                blocks.println(System.currentTimeMillis() + "," + height + "," + QualifiedBase64.qb64(hash));
            }

            @Override
            @SuppressWarnings({ "rawtypes", "unchecked" })
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                if (onComplete != null) {
                    onComplete.complete(index);
                }
            }
        };
    }

    private PrintWriter csv(String name, String header) throws IOException {
        var writer = new PrintWriter(Files.newBufferedWriter(dir.resolve(name)));
        writer.println(header);
        return writer;
    }

    /** The members that order the blocks now, none if this node doesn't know */
    private List<Digest> committee() {
        var view = getCHOAM().blockChainState().getView();
        if (view == null) {
            return List.of();
        }
        var joins = view.block.hasGenesis() ? view.block.getGenesis().getInitialView().getJoinsList()
                                            : view.block.getReconfigure().getJoinsList();
        return joins.stream().map(j -> Digest.from(j.getMember().getVm().getId())).toList();
    }

    private void count(String phase) {
        var at = System.currentTimeMillis();
        for (var meter : registry.getMeters()) {
            var name = meter.getId().getName();
            switch (meter) {
            case Counter c -> counters.println(at + "," + phase + "," + name + "," + (long) c.count() + ",0");
            case DistributionSummary d ->
            counters.println(at + "," + phase + "," + name + "," + d.count() + "," + (long) d.totalAmount());
            default -> {
            }
            }
        }
        counters.flush();
    }

    private void measure() throws InterruptedException {
        var warmup = setting("DELOS_LAB_WARMUP_S", 180);
        var write = setting("DELOS_LAB_WRITE_S", 240);
        var rest = setting("DELOS_LAB_REST_S", 60);
        var start = System.nanoTime();
        var writers = new ArrayList<Thread>();
        for (var i = 0; i < setting("DELOS_LAB_WRITERS", 1); i++) {
            writers.add(Thread.ofVirtual().start(() -> write(start + TimeUnit.SECONDS.toNanos(warmup + write))));
        }
        for (var second = 1; second <= warmup + write + rest; second++) {
            var wait = start + TimeUnit.SECONDS.toNanos(second) - System.nanoTime();
            if (wait > 0) {
                TimeUnit.NANOSECONDS.sleep(wait);
            }
            var phase = second <= warmup ? "warmup" : second <= warmup + write ? "write" : "rest";
            sample(phase);
            if (second == warmup || second == warmup + write || second == warmup + write + rest) {
                count(phase);
            }
        }
        for (var writer : writers) {
            writer.join(Duration.ofSeconds(60));
        }
        for (var file : new PrintWriter[] { writes, blocks, samples, counters }) {
            file.flush();
        }
        log.info("The measurement is done: height={} halted={}", getCHOAM().currentHeight(),
                 getCHOAM().halted().isPresent());
    }

    private void sample(String phase) {
        try {
            var cpu = ((com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getProcessCpuTime();
            long rss = 0, busy = 0, steal = 0, total = 0, received = 0, sent = 0, loopback = 0;
            for (var line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("VmRSS:")) {
                    rss = Long.parseLong(line.replaceAll("\\D", ""));
                }
            }
            // user nice system idle iowait irq softirq steal, in hundredths of a second
            var processor = Files.readAllLines(Path.of("/proc/stat")).getFirst().trim().split("\\s+");
            for (var i = 1; i <= 8; i++) {
                var ticks = Long.parseLong(processor[i]);
                total += ticks;
                busy += i == 4 || i == 5 ? 0 : ticks;
                steal += i == 8 ? ticks : 0;
            }
            for (var line : Files.readAllLines(Path.of("/proc/net/dev"))) {
                var card = line.split(":");
                if (card.length == 2) {
                    var counters = card[1].trim().split("\\s+");
                    if ("lo".equals(card[0].trim())) {
                        loopback += Long.parseLong(counters[0]);
                    } else {
                        received += Long.parseLong(counters[0]);
                        sent += Long.parseLong(counters[8]);
                    }
                }
            }
            var height = getCHOAM().currentHeight();
            var committee = committee();
            samples.println(String.format(Locale.ROOT, "%d,%s,%s,%s,%d,%d,%d,%b,%d,%d,%d,%d,%d,%d,%d,%d",
                                          System.currentTimeMillis(), phase, height == null ? -1 : height,
                                          getCHOAM().active(), getView().getContext().activeCount(), viewChanges.get(),
                                          committee.size(), committee.contains(getMember().getId()),
                                          TimeUnit.NANOSECONDS.toMillis(cpu), rss, busy, steal, total,
                                          received, sent, loopback));
            samples.flush();
            writes.flush();
            blocks.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void write(long until) {
        var payload = new byte[setting("DELOS_LAB_PAYLOAD", 256)];
        // Without a pause a group writes as fast as it can and fills the machines, which then hides what the network costs
        var pause = setting("DELOS_LAB_PAUSE_MS", 500);
        while (System.nanoTime() < until && isRunning()) {
            // Others each time, as what is sent is compressed: the same bytes again would cost the network next to nothing
            ThreadLocalRandom.current().nextBytes(payload);
            var transaction = BytesValue.of(ByteString.copyFrom(payload));
            var at = System.currentTimeMillis();
            var from = System.nanoTime();
            var ok = false;
            try {
                if (getCHOAM().active()) {
                    getCHOAM().getSession().submit(transaction, Duration.ofSeconds(30)).get(40, TimeUnit.SECONDS);
                    ok = true;
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                log.info("Write failed: {}", e.toString());
            }
            writes.println(at + "," + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - from) + "," + ok);
            try {
                Thread.sleep(ok ? pause : Math.max(pause, 200));
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
