/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam;

import com.netflix.concurrency.limits.Limiter;
import com.netflix.concurrency.limits.MetricRegistry;
import com.netflix.concurrency.limits.limit.AIMDLimit;
import com.netflix.concurrency.limits.limiter.LifoBlockingLimiter;
import com.netflix.concurrency.limits.limiter.SimpleLimiter;
import com.hellblazer.delos.archipelago.Router;
import com.hellblazer.delos.choam.TransactionExecutor;
import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.FoundationSeal;
import com.hellblazer.delos.choam.proto.Join;
import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.ChoamMetrics;
import com.hellblazer.delos.choam.support.ExponentialBackoffPolicy;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.context.DelegatedContext;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.ethereal.Config;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.SigningMember;
import com.hellblazer.delos.membership.messaging.beg.BoundedEpidemicGossip;
import com.hellblazer.delos.stereotomy.db.WholeChunks;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.OffHeapStore;
import org.joou.ULong;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * @param runtime               runtime parameters including member, communications, processor
 * @param combine               bounded epidemic gossip parameters
 * @param gossipDuration        duration of a round of the broadcast of blocks, and of what a member asks others for.
 *                              The ordering has its own, {@link ProducerParameters#gossipDuration()}
 * @param maxCheckpointSegments maximum number of checkpoint segments
 * @param submitTimeout         timeout for transaction submission
 * @param genesisViewId         the id of the genesis view, which is the digest of the {@link Founding} of the group
 * @param checkpointBlockDelta  how many views there are between checkpoints (1-100000, default: 170)
 * @param crowns                number of crowns for HexBloom
 * @param digestAlgorithm       digest algorithm for hashing
 * @param viewSigAlgorithm      signature algorithm for view consensus keys
 * @param synchronizationCycles number of synchronization cycles
 * @param regenerationCycles    number of regeneration cycles
 * @param bootstrap             bootstrap parameters
 * @param producer              producer parameters
 * @param mvBuilder             MVStore builder configuration
 * @param txnLimiterBuilder     transaction rate limiter builder
 * @param submitPolicy          exponential backoff policy for submissions
 * @param checkpointSegmentSize checkpoint segment size in bytes
 * @param founding              who forms the genesis, and from what. Null on a member that is told its digest only
 * @param foundWithoutStore     whether to take part in the founding though the block store has no file, for tests only
 * @param maxPendingBlocks      maximum pending blocks in queue
 * @param maxSyncAttempts       maximum synchronization attempts
 * @param minFreeMemoryRatio       free part of the heap below which a reconfiguration logs a warning
 * @param maxCachedCheckpoints     maximum cached checkpoints in memory
 * @param asyncCheckpointCreation  whether to create checkpoints in background thread
 * @param callTimeout              how long a call for blocks, checkpoints, joins or a submission may take (100 ms to
 *                                 5 min, default: 10 s). The gossip of the consensus has its own limit, see
 *                                 {@link Config#gossipCallTimeoutMs}, and that of the blocks ({@code combine}) is fixed
 * @author hal.hildebrand
 */
public record Parameters(Parameters.RuntimeParameters runtime, BoundedEpidemicGossip.Parameters combine,
                         Duration gossipDuration, int maxCheckpointSegments, Duration submitTimeout,
                         Digest genesisViewId, int checkpointBlockDelta, int crowns, DigestAlgorithm digestAlgorithm,
                         SignatureAlgorithm viewSigAlgorithm, int synchronizationCycles, int regenerationCycles,
                         Parameters.BootstrapParameters bootstrap, Parameters.ProducerParameters producer,
                         Parameters.MvStoreBuilder mvBuilder, Parameters.LimiterBuilder txnLimiterBuilder,
                         ExponentialBackoffPolicy.Builder submitPolicy, int checkpointSegmentSize,
                         Founding founding, boolean foundWithoutStore, int maxPendingBlocks, int maxSyncAttempts,
                         double minFreeMemoryRatio, int maxCachedCheckpoints, boolean asyncCheckpointCreation,
                         Duration callTimeout) {

    public static Builder newBuilder() {
        return new Builder();
    }

    public Function<ULong, File> checkpointer() {
        return runtime.checkpointer;
    }

    public Router communications() {
        return runtime.communications;
    }

    public DelegatedContext<Member> context() {
        return runtime.context;
    }

    public Function<Map<Digest, Join>, List<Transaction>> genesisData() {
        return runtime.genesisData;
    }

    /** Whether this member is one of those that form the genesis */
    public boolean isFounder() {
        return founding != null && founding.founders().contains(member().getId());
    }

    /** Whether the block is a genesis of the founding of this group. Not whether the founders have made it */
    public boolean isGenesis(Block block) {
        return Founding.isGenesisOf(genesisViewId, block, digestAlgorithm);
    }

    public Supplier<KERL_> kerl() {
        return runtime.kerl;
    }

    public int majority() {
        return runtime.context.majority();
    }

    public SigningMember member() {
        return runtime.member;
    }

    public ChoamMetrics metrics() {
        return runtime.metrics;
    }

    public CompletableFuture<Void> onFailure() {
        return runtime().onFailure();
    }

    public TransactionExecutor processor() {
        return runtime.processor;
    }

    /** What the genesis of this member would be made from, to compare with {@link Founding#settings()} */
    public Digest settings() {
        return Founding.settings(digestAlgorithm, checkpointBlockDelta, genesisData().apply(Map.of()));
    }

    public BiConsumer<HashedBlock, CheckpointState> restorer() {
        return runtime.restorer;
    }

    public static class MvStoreBuilder implements Cloneable {
        private int     autoCommitBufferSize = -1;
        private int     autoCompactFillRate  = -1;
        private int     cachConcurrency      = -1;
        private int     cachSize             = -1;
        private boolean compress             = false;
        private boolean compressHigh         = false;
        private File    fileName             = null;
        private int     keysPerPage          = -1;
        private boolean offHeap              = false;
        private int     pageSplitSize        = -1;
        private boolean readOnly             = false;
        private boolean recoveryMode         = false;

        /**
         * Open the store. There is none that H2 encrypts: it would do so above {@link WholeChunks}, which then cannot tell
         * where the chunks are, so that the store may not open after a loss of power.
         */
        public MVStore build() {
            var builder = new MVStore.Builder();
            if (autoCommitBufferSize > 0) {
                builder.autoCommitBufferSize(autoCommitBufferSize);
            }
            if (autoCompactFillRate > 0) {
                builder.autoCompactFillRate(autoCompactFillRate);
            }
            if (fileName != null) {
                builder.fileName(WholeChunks.name(fileName));
            }
            if (readOnly) {
                builder.readOnly();
            }
            if (keysPerPage > 0) {
                builder.keysPerPage(keysPerPage);
            }
            if (recoveryMode) {
                builder.recoveryMode();
            }
            if (cachSize > 0) {
                builder.cacheSize(cachSize);
            }
            if (cachConcurrency > 0) {
                builder.cacheConcurrency(cachConcurrency);
            }
            if (compress) {
                builder.compress();
            }
            if (compressHigh) {
                builder.compressHigh();
            }
            if (pageSplitSize > 0) {
                builder.pageSplitSize(pageSplitSize);
            }
            if (offHeap) {
                var offHeap = new OffHeapStore();
                builder.fileStore(offHeap);
            }
            return builder.open();
        }

        @Override
        public MvStoreBuilder clone() {
            Object clone;
            try {
                clone = super.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException("Clone not supported!", e);
            }
            return (MvStoreBuilder) clone;
        }

        public int getAutoCommitBufferSize() {
            return autoCommitBufferSize;
        }

        public MvStoreBuilder setAutoCommitBufferSize(int autoCommitBufferSize) {
            this.autoCommitBufferSize = autoCommitBufferSize;
            return this;
        }

        public int getAutoCompactFillRate() {
            return autoCompactFillRate;
        }

        public MvStoreBuilder setAutoCompactFillRate(int autoCompactFillRate) {
            this.autoCompactFillRate = autoCompactFillRate;
            return this;
        }

        public int getCachConcurrency() {
            return cachConcurrency;
        }

        public MvStoreBuilder setCachConcurrency(int cachConcurrency) {
            this.cachConcurrency = cachConcurrency;
            return this;
        }

        public int getCachSize() {
            return cachSize;
        }

        public MvStoreBuilder setCachSize(int cachSize) {
            this.cachSize = cachSize;
            return this;
        }

        public File getFileName() {
            return fileName;
        }

        public MvStoreBuilder setFileName(File fileName) {
            this.fileName = fileName;
            return this;
        }

        public int getKeysPerPage() {
            return keysPerPage;
        }

        public MvStoreBuilder setKeysPerPage(int keysPerPage) {
            this.keysPerPage = keysPerPage;
            return this;
        }

        public int getPageSplitSize() {
            return pageSplitSize;
        }

        public MvStoreBuilder setPageSplitSize(int pageSplitSize) {
            this.pageSplitSize = pageSplitSize;
            return this;
        }

        public boolean isCompress() {
            return compress;
        }

        public MvStoreBuilder setCompress(boolean compress) {
            this.compress = compress;
            return this;
        }

        public boolean isCompressHigh() {
            return compressHigh;
        }

        public MvStoreBuilder setCompressHigh(boolean compressHigh) {
            this.compressHigh = compressHigh;
            return this;
        }

        public boolean isOffHeap() {
            return offHeap;
        }

        public MvStoreBuilder setOffHeap(boolean offHeap) {
            this.offHeap = offHeap;
            return this;
        }

        public boolean isReadOnly() {
            return readOnly;
        }

        public MvStoreBuilder setReadOnly(boolean readOnly) {
            this.readOnly = readOnly;
            return this;
        }

        public boolean isRecoveryMode() {
            return recoveryMode;
        }

        public MvStoreBuilder setRecoveryMode(boolean recoveryMode) {
            this.recoveryMode = recoveryMode;
            return this;
        }
    }

    public record RuntimeParameters(DelegatedContext<Member> context, Router communications, SigningMember member,
                                    Function<Map<Digest, Join>, List<Transaction>> genesisData,
                                    TransactionExecutor processor, BiConsumer<HashedBlock, CheckpointState> restorer,
                                    Function<ULong, File> checkpointer, ChoamMetrics metrics, Supplier<KERL_> kerl,
                                    FoundationSeal foundation, CompletableFuture<Void> onFailure) {

        private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RuntimeParameters.class);

        /**
         * No-op TransactionExecutor for test use only. Logs warnings to prevent silent data corruption.
         * Production code MUST use setProcessor() with a real implementation.
         */
        public static final TransactionExecutor NOOP_PROCESSOR = new TransactionExecutor() {
            @Override
            @SuppressWarnings("rawtypes")
            public void execute(int index, Digest hash, Transaction tx, CompletableFuture onComplete) {
                log.warn("NOOP_PROCESSOR invoked - transaction {} at index {} NOT executed (test mode)", hash, index);
                onComplete.complete(null);
            }
        };

        /**
         * No-op checkpoint restorer for test use only. Logs warnings to prevent silent data corruption.
         * Production code MUST use setRestorer() with a real implementation.
         */
        public static final BiConsumer<HashedBlock, CheckpointState> NOOP_RESTORER = (block, state) -> {
            log.warn("NOOP_RESTORER invoked - checkpoint at height {} NOT restored (test mode)", block.height());
        };

        public static Builder newBuilder() {
            return new Builder();
        }

        public static class Builder implements Cloneable {
            private final static Function<ULong, File> NULL_CHECKPOINTER;

            static {
                NULL_CHECKPOINTER = h -> {
                    File cp;
                    try {
                        cp = File.createTempFile("cp-" + h, ".chk");
                        cp.deleteOnExit();
                        try (var os = new FileOutputStream(cp)) {
                            os.write("Give me food or give me slack or kill me".getBytes());
                        }
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                    return cp;
                };
            }

            private Function<ULong, File>                          checkpointer = NULL_CHECKPOINTER;
            private Router                                         communications;
            private Context<Member>                                context;
            private FoundationSeal                                 foundation   = FoundationSeal.getDefaultInstance();
            private Function<Map<Digest, Join>, List<Transaction>> genesisData  = view -> new ArrayList<>();
            private Supplier<KERL_>                                kerl         = () -> KERL_.getDefaultInstance();
            private SigningMember                                  member;
            private ChoamMetrics                                   metrics;
            private TransactionExecutor                            processor    = null;
            private BiConsumer<HashedBlock, CheckpointState>       restorer     = null;

            private CompletableFuture<Void> onFailure = new CompletableFuture<>();

            public RuntimeParameters build() {
                if (processor == null) {
                    throw new IllegalStateException("TransactionExecutor processor is required - use setProcessor() or NOOP_PROCESSOR for tests");
                }
                if (restorer == null) {
                    throw new IllegalStateException("BiConsumer<HashedBlock, CheckpointState> restorer is required - use setRestorer() or NOOP_RESTORER for tests");
                }
                return new RuntimeParameters(new DelegatedContext<Member>(context), communications, member, genesisData,
                                             processor, restorer, checkpointer, metrics, kerl, foundation, onFailure);
            }

            @Override
            public Builder clone() {
                Object clone;
                try {
                    clone = super.clone();
                } catch (CloneNotSupportedException e) {
                    throw new IllegalStateException("unable to clone", e);
                }
                return (Builder) clone;
            }

            public Function<ULong, File> getCheckpointer() {
                return checkpointer;
            }

            public Builder setCheckpointer(Function<ULong, File> checkpointer) {
                this.checkpointer = checkpointer;
                return this;
            }

            public Router getCommunications() {
                return communications;
            }

            public Builder setCommunications(Router communications) {
                this.communications = communications;
                return this;
            }

            public Context<Member> getContext() {
                return context;
            }

            @SuppressWarnings("unchecked")
            public Builder setContext(Context<? extends Member> context) {
                this.context = (Context<Member>) context;
                return this;
            }

            public FoundationSeal getFoundation() {
                return foundation;
            }

            public Builder setFoundation(FoundationSeal foundation) {
                this.foundation = foundation;
                return this;
            }

            public Function<Map<Digest, Join>, List<Transaction>> getGenesisData() {
                return genesisData;
            }

            /**
             * @param genesisData the transactions of the genesis block, given the joins of the founders by their ids.
             *                    Every founder calls this for itself, and the results have to be the same to the byte.
             *                    No genesis block comes about otherwise. So they must not depend on the time, on a
             *                    random source, on the order of a hash map or on the platform. It is also called with
             *                    no joins, for the digest of the settings.
             */
            public Builder setGenesisData(Function<Map<Digest, Join>, List<Transaction>> genesisData) {
                this.genesisData = genesisData;
                return this;
            }

            public Supplier<KERL_> getKerl() {
                return kerl;
            }

            public Builder setKerl(Supplier<KERL_> kerl) {
                this.kerl = kerl;
                return this;
            }

            public SigningMember getMember() {
                return member;
            }

            public Builder setMember(SigningMember member) {
                this.member = member;
                return this;
            }

            public ChoamMetrics getMetrics() {
                return metrics;
            }

            public Builder setMetrics(ChoamMetrics metrics) {
                this.metrics = metrics;
                return this;
            }

            public CompletableFuture<Void> getOnFailure() {
                return onFailure;
            }

            public Builder setOnFailure(CompletableFuture<Void> onFailure) {
                this.onFailure = onFailure;
                return this;
            }

            public TransactionExecutor getProcessor() {
                return processor;
            }

            public Builder setProcessor(TransactionExecutor processor) {
                this.processor = processor;
                return this;
            }

            public BiConsumer<HashedBlock, CheckpointState> getRestorer() {
                return restorer;
            }

            public Builder setRestorer(BiConsumer<HashedBlock, CheckpointState> biConsumer) {
                this.restorer = biConsumer;
                return this;
            }
        }
    }

    public record BootstrapParameters(Duration gossipDuration, int maxViewBlocks, int maxSyncBlocks) {

        public static Builder newBuilder() {
            return new Builder();
        }

        public static class Builder {
            private Duration gossipDuration = Duration.ofSeconds(1);
            private int      maxSyncBlocks  = 100;
            private int      maxViewBlocks  = 100;

            public BootstrapParameters build() {
                return new BootstrapParameters(gossipDuration, maxViewBlocks, maxSyncBlocks);
            }

            public Duration getGossipDuration() {
                return gossipDuration;
            }

            public Builder setGossipDuration(Duration gossipDuration) {
                this.gossipDuration = gossipDuration;
                return this;
            }

            public int getMaxSyncBlocks() {
                return maxSyncBlocks;
            }

            public Builder setMaxSyncBlocks(int maxSyncBlocks) {
                this.maxSyncBlocks = maxSyncBlocks;
                return this;
            }

            public int getMaxViewBlocks() {
                return maxViewBlocks;
            }

            public Builder setMaxViewBlocks(int maxViewBlocks) {
                this.maxViewBlocks = maxViewBlocks;
                return this;
            }
        }
    }

    public record ProducerParameters(Config.Builder ethereal, Duration gossipDuration, int maxBatchByteSize,
                                     Duration batchInterval, int maxBatchCount, Duration maxGossipDelay,
                                     int maxPendingBlocks, int maxPendingValidations) {

        /**
         * A transaction takes 10 to 50 rounds of the gossip of the ordering, until enough members have signed its block:
         * 1 to 5 seconds at this, and about 1.5 in the median, measured at the members of a committee of four and of seven. The
         * others wait for the broadcast of the block as well. A shorter one costs an idle group more, as its units and
         * votes are signed and checked whether there is anything to order or not: at this 0.2 cores for the four together
         * and 0.7 for the seven, and half as much again if they do not rest. Views follow each other faster too, see {@link Parameters.Builder#setCheckpointBlockDelta}.
         * <p>
         * In this time each member gossips once with each of the others, so n members gossip n(n - 1) times: 420 times a
         * second for seven at this, and 1560 for thirteen, which has not been measured. A longer one is for larger
         * committees, or members with little to spare. See also {@link Config.Builder#setSlowestPace}.
         */
        private static final Duration DEFAULT_GOSSIP_DURATION = Duration.ofMillis(100);

        /**
         * A view that ends in time has fewer epochs than this. One that cannot end goes on, and a member that was away
         * from it for less than about 80 seconds still finds the epochs it lacks. See {@link Config} on what an
         * epoch takes in memory.
         */
        private static final int DEFAULT_EPOCHS_HELD = 50;

        public static Builder newBuilder() {
            return new Builder();
        }

        public static class Builder {
            private Duration       batchInterval          = Duration.ofMillis(100);
            private Config.Builder ethereal               = Config.newBuilder().setEpochsHeld(DEFAULT_EPOCHS_HELD);
            private Duration       gossipDuration         = DEFAULT_GOSSIP_DURATION;
            private int            maxBatchByteSize       = 2 * 1024 * 1024;
            private int            maxBatchCount          = 10_000;
            private Duration       maxGossipDelay         = Duration.ofSeconds(10);
            private int            maxPendingBlocks       = 10_000;  // Default queue capacity
            private int            maxPendingValidations  = 100_000;  // Default orphan validations capacity

            public ProducerParameters build() {
                return new ProducerParameters(ethereal, gossipDuration, maxBatchByteSize, batchInterval, maxBatchCount,
                                              maxGossipDelay, maxPendingBlocks, maxPendingValidations);
            }

            public Duration getBatchInterval() {
                return batchInterval;
            }

            public Builder setBatchInterval(Duration batchInterval) {
                this.batchInterval = batchInterval;
                return this;
            }

            public Config.Builder getEthereal() {
                return ethereal;
            }

            public Builder setEthereal(Config.Builder ethereal) {
                this.ethereal = ethereal;
                return this;
            }

            public Duration getGossipDuration() {
                return gossipDuration;
            }

            public Builder setGossipDuration(Duration gossipDuration) {
                this.gossipDuration = gossipDuration;
                return this;
            }

            public int getMaxBatchByteSize() {
                return maxBatchByteSize;
            }

            /**
             * The most bytes of transactions that a member puts into one unit, and so the size of the largest transaction
             * it takes. All members have to use the same. More than {@link TxDataSource#MAX_BATCH_BYTES} counts as that.
             */
            public Builder setMaxBatchByteSize(int maxBatchByteSize) {
                this.maxBatchByteSize = maxBatchByteSize;
                return this;
            }

            public int getMaxBatchCount() {
                return maxBatchCount;
            }

            public Builder setMaxBatchCount(int maxBatchCount) {
                this.maxBatchCount = maxBatchCount;
                return this;
            }

            public Duration getMaxGossipDelay() {
                return maxGossipDelay;
            }

            public Builder setMaxGossipDelay(Duration maxGossipDelay) {
                this.maxGossipDelay = maxGossipDelay;
                return this;
            }

            public int getMaxPendingBlocks() {
                return maxPendingBlocks;
            }

            public Builder setMaxPendingBlocks(int maxPendingBlocks) {
                this.maxPendingBlocks = maxPendingBlocks;
                return this;
            }

            public int getMaxPendingValidations() {
                return maxPendingValidations;
            }

            public Builder setMaxPendingValidations(int maxPendingValidations) {
                this.maxPendingValidations = maxPendingValidations;
                return this;
            }
        }
    }

    public static class LimiterBuilder implements Cloneable {
        private Duration backlogDuration = Duration.ofSeconds(1);
        private int      backlogSize     = 1_000;
        private double   backoffRatio    = 0.5;
        private int      initialLimit    = 1_000;
        private int      maxLimit        = 10_000;
        private int      minLimit        = 1_00;
        private Duration timeout         = Duration.ofSeconds(1);

        public Limiter<Void> build(String name, MetricRegistry metrics) {
            final SimpleLimiter<Void> limiter = SimpleLimiter.newBuilder()
                                                             .named(name)
                                                             .metricRegistry(metrics)
                                                             .limit(AIMDLimit.newBuilder()
                                                                             .initialLimit(initialLimit)
                                                                             .timeout(timeout)
                                                                             .maxLimit(maxLimit)
                                                                             .minLimit(minLimit)
                                                                             .backoffRatio(backoffRatio)
                                                                             .build())
                                                             .build();
            return LifoBlockingLimiter.newBuilder(limiter)
                                      .backlogSize(backlogSize)
                                      .backlogTimeout(backlogDuration)
                                      .build();
        }

        public LimiterBuilder clone() {
            try {
                return (LimiterBuilder) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }

        public int getBacklogSize() {
            return backlogSize;
        }

        public LimiterBuilder setBacklogSize(int backlogSize) {
            this.backlogSize = backlogSize;
            return this;
        }

        public double getBackoffRatio() {
            return backoffRatio;
        }

        public LimiterBuilder setBackoffRatio(double backoffRatio) {
            this.backoffRatio = backoffRatio;
            return this;
        }

        public int getInitialLimit() {
            return initialLimit;
        }

        public LimiterBuilder setInitialLimit(int initialLimit) {
            this.initialLimit = initialLimit;
            return this;
        }

        public int getMaxLimit() {
            return maxLimit;
        }

        public LimiterBuilder setMaxLimit(int maxLimit) {
            this.maxLimit = maxLimit;
            return this;
        }

        public int getMinLimit() {
            return minLimit;
        }

        public LimiterBuilder setMinLimit(int minLimit) {
            this.minLimit = minLimit;
            return this;
        }

        public Duration getTimeout() {
            return timeout;
        }

        public LimiterBuilder setTimeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Duration getbacklogDuration() {
            return backlogDuration;
        }

        public LimiterBuilder setBacklogDuration(Duration backlogDuration) {
            this.backlogDuration = backlogDuration;
            return this;
        }
    }

    public static class Builder implements Cloneable {

        private BootstrapParameters              bootstrap             = BootstrapParameters.newBuilder().build();
        /**
         * Checkpoint frequency in blocks. Default: 10 (balanced for most workloads).
         * Range: 1-100000. See {@link #setCheckpointBlockDelta(int)} for tuning guidance.
         */
        private int                              checkpointBlockDelta  = 170;
        private int                              checkpointSegmentSize = 8192;
        private BoundedEpidemicGossip.Parameters   combine               = BoundedEpidemicGossip.Parameters.newBuilder()
                                                                                                       .build();
        private DigestAlgorithm                  digestAlgorithm       = DigestAlgorithm.DEFAULT;
        private Digest                           genesisViewId;
        private Duration                         gossipDuration        = Duration.ofSeconds(1);
        private int                              maxCheckpointSegments = 200;
        private MvStoreBuilder                   mvBuilder             = new MvStoreBuilder();
        private ProducerParameters               producer              = ProducerParameters.newBuilder().build();
        private int                              regenerationCycles    = 20;
        private ExponentialBackoffPolicy.Builder submitPolicy          = ExponentialBackoffPolicy.newBuilder()
                                                                                                 .setInitialBackoff(
                                                                                                 Duration.ofMillis(500))
                                                                                                 .setJitter(0.2)
                                                                                                 .setMultiplier(1.6)
                                                                                                 .setMaxBackoff(
                                                                                                 Duration.ofSeconds(5));
        private Duration                         submitTimeout         = Duration.ofSeconds(30);
        private int                              synchronizationCycles = 10;
        private LimiterBuilder                   txnLimiterBuilder     = new LimiterBuilder();
        private SignatureAlgorithm               viewSigAlgorithm      = SignatureAlgorithm.DEFAULT;
        private int                              crowns                = 2;
        private Founding                         founding;
        private boolean                          foundWithoutStore     = false;
        private int                              maxPendingBlocks      = 1000;
        private int                              maxSyncAttempts          = 10;
        private double                           minFreeMemoryRatio       = 0.15; // 85% used = 15% free threshold
        private int                              maxCachedCheckpoints     = 5;    // Keep last 5 checkpoints in memory
        private boolean                          asyncCheckpointCreation  = false; // Default: synchronous for backward compatibility
        private Duration                         callTimeout              = Duration.ofSeconds(10);

        /**
         * Create a Parameters.Builder initialized from a ConfigurationProfile.
         * The profile provides environment-specific defaults which can be overridden
         * by calling individual setter methods.
         *
         * @param profile the configuration profile
         * @return a builder initialized with profile defaults
         */
        public static Builder from(ConfigurationProfile profile) {
            ProfileValidator.validateOrThrow(profile);

            var builder = new Builder();

            // Map profile timeouts to Parameters timeouts
            // SessionTimeout maps to submitTimeout
            builder.setSubmitTimeout(profile.getSessionTimeout());

            // GossipDuration scaled based on profile (faster for test profiles)
            builder.setGossipDuration(profile.isTest() ?
                                      Duration.ofMillis(500) : Duration.ofSeconds(1));

            // Synchronization and regeneration cycles based on profile
            if (profile.isProduction()) {
                builder.setSynchronizationCycles(15);
                builder.setRegenerationCycles(30);
            } else if (profile.isTest()) {
                builder.setSynchronizationCycles(5);
                builder.setRegenerationCycles(10);
            } else {
                builder.setSynchronizationCycles(10);
                builder.setRegenerationCycles(20);
            }

            // Memory management based on profile
            if (profile.isProduction()) {
                builder.setMinFreeMemoryRatio(0.10);  // Allow 90% memory use in production
                builder.setMaxCachedCheckpoints(10);  // More caching for performance
            } else if (profile.isTest()) {
                builder.setMinFreeMemoryRatio(0.20);  // Conservative for tests
                builder.setMaxCachedCheckpoints(3);   // Less caching for test speed
            } else {
                builder.setMinFreeMemoryRatio(0.15);  // Default
                builder.setMaxCachedCheckpoints(5);   // Default
            }

            // Pending blocks and sync attempts based on profile
            if (profile.isProduction()) {
                builder.setMaxPendingBlocks(5000);
                builder.setMaxSyncAttempts(15);
            } else if (profile.isTest()) {
                builder.setMaxPendingBlocks(500);
                builder.setMaxSyncAttempts(5);
            } else {
                builder.setMaxPendingBlocks(1000);
                builder.setMaxSyncAttempts(10);
            }

            // Bootstrap parameters based on profile
            var bootstrapBuilder = BootstrapParameters.newBuilder()
                .setGossipDuration(builder.getGossipDuration())
                .setMaxViewBlocks(profile.isTest() ? 50 : 100)
                .setMaxSyncBlocks(profile.isTest() ? 50 : 100);
            builder.setBootstrap(bootstrapBuilder.build());

            // Producer parameters based on profile
            var producerBuilder = ProducerParameters.newBuilder()
                .setBatchInterval(profile.isTest() ? Duration.ofMillis(50) : Duration.ofMillis(100))
                .setMaxGossipDelay(profile.isTest() ? Duration.ofSeconds(5) : Duration.ofSeconds(10));
            builder.setProducer(producerBuilder.build());

            // Submit policy (exponential backoff) based on profile
            var policyBuilder = ExponentialBackoffPolicy.newBuilder();
            if (profile.isTest()) {
                policyBuilder.setInitialBackoff(Duration.ofMillis(100))
                            .setMaxBackoff(Duration.ofSeconds(2))
                            .setMultiplier(1.5);
            } else if (profile.isProduction()) {
                policyBuilder.setInitialBackoff(Duration.ofSeconds(1))
                            .setMaxBackoff(Duration.ofSeconds(10))
                            .setMultiplier(2.0);
            } else {
                policyBuilder.setInitialBackoff(Duration.ofMillis(500))
                            .setMaxBackoff(Duration.ofSeconds(5))
                            .setMultiplier(1.6);
            }
            policyBuilder.setJitter(0.2);
            builder.setSubmitPolicy(policyBuilder);

            return builder;
        }

        public Parameters build(RuntimeParameters runtime) {
            if (maxSyncAttempts < 3) {
                throw new IllegalArgumentException("maxSyncAttempts must be at least 3 (circuit breaker minimum)");
            }
            if (minFreeMemoryRatio < 0.0 || minFreeMemoryRatio > 1.0) {
                throw new IllegalArgumentException(
                "minFreeMemoryRatio must be in range [0.0, 1.0], got: " + minFreeMemoryRatio);
            }
            if (Double.isNaN(minFreeMemoryRatio)) {
                throw new IllegalArgumentException("minFreeMemoryRatio cannot be NaN");
            }
            validateCachedCheckpoints(maxCachedCheckpoints);
            if (callTimeout.compareTo(Duration.ofMillis(100)) < 0 || callTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("callTimeout must be between 100 ms and 5 min: " + callTimeout);
            }
            var genesisViewId = this.genesisViewId;
            if (founding != null) {
                var digest = founding.digest(digestAlgorithm);
                if (genesisViewId != null && !genesisViewId.equals(digest)) {
                    throw new IllegalArgumentException(
                    "The genesis view: " + genesisViewId + " is not that of the founding: " + digest);
                }
                genesisViewId = digest;
            }
            return new Parameters(runtime, combine, gossipDuration, maxCheckpointSegments, submitTimeout, genesisViewId,
                                  checkpointBlockDelta, crowns, digestAlgorithm, viewSigAlgorithm,
                                  synchronizationCycles, regenerationCycles, bootstrap, producer, mvBuilder,
                                  txnLimiterBuilder, submitPolicy, checkpointSegmentSize, founding, foundWithoutStore,
                                  maxPendingBlocks, maxSyncAttempts, minFreeMemoryRatio, maxCachedCheckpoints,
                                  asyncCheckpointCreation, callTimeout);
        }

        @Override
        public Builder clone() {
            Builder clone;
            try {
                clone = (Builder) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException("well, that was unexpected");
            }
            clone.setMvBuilder(mvBuilder.clone());
            clone.setProducer(
            new ProducerParameters(producer.ethereal.clone(), producer.gossipDuration, producer.maxBatchByteSize(),
                                   producer.batchInterval, producer.maxBatchCount(), producer.maxGossipDelay,
                                   producer.maxPendingBlocks(), producer.maxPendingValidations()));
            clone.setTxnLimiterBuilder(txnLimiterBuilder.clone());
            clone.setSubmitPolicy(submitPolicy.clone());
            return clone;
        }

        public Duration getCallTimeout() {
            return callTimeout;
        }

        /** @param callTimeout how long a call for blocks, checkpoints, joins or a submission may take, 100 ms to 5 min */
        public Builder setCallTimeout(Duration callTimeout) {
            this.callTimeout = callTimeout;
            return this;
        }

        public BootstrapParameters getBootstrap() {
            return bootstrap;
        }

        public Builder setBootstrap(BootstrapParameters bootstrap) {
            this.bootstrap = bootstrap;
            return this;
        }

        public int getCheckpointBlockDelta() {
            return checkpointBlockDelta;
        }

        /**
         * Set how often a group makes a checkpoint of its state, counted in views: one after each {@code
         * checkpointBlockDelta + 1} of them.
         * <p>
         * Members keep the blocks since their last checkpoint but one. A member that was away catches up from these, so
         * this and the length of a view say how long it may be away. A view ends after a number of rounds of the
         * ordering, also when there is nothing to order. With the defaults it takes about 7 seconds in
         * a busy group, and the blocks of 20 to 40 minutes are kept. It takes about a minute in an idle one, see {@link
         * Config.Builder#setSlowestPace}. Set a larger value for members that may be away for longer. Members
         * then keep more blocks, and one that joins has more of them to apply.
         * <p>
         * It is part of the {@link Founding}, so all members of a group have to be given the same.
         *
         * @param checkpointBlockDelta the number of views (1-100000)
         * @return this builder
         * @throws IllegalArgumentException if value is < 1 or > 100000
         */
        public Builder setCheckpointBlockDelta(int checkpointBlockDelta) {
            if (checkpointBlockDelta < 1) {
                throw new IllegalArgumentException(
                "checkpointBlockDelta must be at least 1 to prevent invalid configuration, got: "
                + checkpointBlockDelta);
            }
            if (checkpointBlockDelta > 100000) {
                throw new IllegalArgumentException(
                "checkpointBlockDelta must be <= 100000 to prevent excessive memory usage, got: "
                + checkpointBlockDelta);
            }
            this.checkpointBlockDelta = checkpointBlockDelta;
            return this;
        }

        public int getCheckpointSegmentSize() {
            return checkpointSegmentSize;
        }

        public Builder setCheckpointSegmentSize(int checkpointSegmentSize) {
            this.checkpointSegmentSize = checkpointSegmentSize;
            return this;
        }

        public BoundedEpidemicGossip.Parameters getCombine() {
            return combine;
        }

        public Builder setCombine(BoundedEpidemicGossip.Parameters combine) {
            this.combine = combine;
            return this;
        }

        public int getCrowns() {
            return crowns;
        }

        public Builder setCrowns(int crowns) {
            this.crowns = crowns;
            return this;
        }

        public DigestAlgorithm getDigestAlgorithm() {
            return digestAlgorithm;
        }

        public Builder setDigestAlgorithm(DigestAlgorithm digestAlgorithm) {
            this.digestAlgorithm = digestAlgorithm;
            return this;
        }

        public Digest getGenesisViewId() {
            return genesisViewId;
        }

        /**
         * @param genesisViewId the digest of the {@link Founding} of the group. It is all that a member needs which joins
         *                      the group, and is no founder of it
         */
        public Builder setGenesisViewId(Digest genesisViewId) {
            this.genesisViewId = genesisViewId;
            return this;
        }

        public Duration getGossipDuration() {
            return gossipDuration;
        }

        public Parameters.Builder setGossipDuration(Duration gossipDuration) {
            this.gossipDuration = gossipDuration;
            return this;
        }

        public int getMaxCheckpointSegments() {
            return maxCheckpointSegments;
        }

        public Builder setMaxCheckpointSegments(int maxCheckpointSegments) {
            this.maxCheckpointSegments = maxCheckpointSegments;
            return this;
        }

        public MvStoreBuilder getMvBuilder() {
            return mvBuilder;
        }

        public Builder setMvBuilder(MvStoreBuilder mvBuilder) {
            this.mvBuilder = mvBuilder;
            return this;
        }

        public ProducerParameters getProducer() {
            return producer;
        }

        public Builder setProducer(ProducerParameters producer) {
            this.producer = producer;
            return this;
        }

        public int getRegenerationCycles() {
            return regenerationCycles;
        }

        public Builder setRegenerationCycles(int regenerationCycles) {
            this.regenerationCycles = regenerationCycles;
            return this;
        }

        public ExponentialBackoffPolicy.Builder getSubmitPolicy() {
            return submitPolicy;
        }

        public Builder setSubmitPolicy(ExponentialBackoffPolicy.Builder submitPolicy) {
            this.submitPolicy = submitPolicy;
            return this;
        }

        public Duration getSubmitTimeout() {
            return submitTimeout;
        }

        public Builder setSubmitTimeout(Duration submitTimeout) {
            this.submitTimeout = submitTimeout;
            return this;
        }

        public int getSynchronizationCycles() {
            return synchronizationCycles;
        }

        public Builder setSynchronizationCycles(int synchronizationCycles) {
            this.synchronizationCycles = synchronizationCycles;
            return this;
        }

        public LimiterBuilder getTxnLimiterBuilder() {
            return txnLimiterBuilder;
        }

        public Builder setTxnLimiterBuilder(LimiterBuilder txnLimiterBuilder) {
            this.txnLimiterBuilder = txnLimiterBuilder;
            return this;
        }

        public SignatureAlgorithm getViewSigAlgorithm() {
            return viewSigAlgorithm;
        }

        public Builder setViewSigAlgorithm(SignatureAlgorithm viewSigAlgorithm) {
            this.viewSigAlgorithm = viewSigAlgorithm;
            return this;
        }

        public Founding getFounding() {
            return founding;
        }

        /**
         * @param founding who forms the genesis, and from what. The same on every member that has it. This sets the
         *                 genesis view too
         */
        public Builder setFounding(Founding founding) {
            this.founding = founding;
            return this;
        }

        public boolean isFoundWithoutStore() {
            return foundWithoutStore;
        }

        /**
         * Let this member form a genesis though it keeps nothing. For tests only: a founder that restarts would not know
         * what it has signed, and the group could end up with two chains.
         */
        public Builder setFoundWithoutStore(boolean foundWithoutStore) {
            this.foundWithoutStore = foundWithoutStore;
            return this;
        }

        /**
         * The digest to put in the {@link Founding}, of the settings here and of this genesis data. Take it once, when the
         * group is set up, and give all members that founding: each compares what it is configured with
         *
         * @param genesisData see {@link RuntimeParameters.Builder#setGenesisData(Function)}
         */
        public Digest settings(Function<Map<Digest, Join>, List<Transaction>> genesisData) {
            return Founding.settings(digestAlgorithm, checkpointBlockDelta, genesisData.apply(Map.of()));
        }

        public int getMaxPendingBlocks() {
            return maxPendingBlocks;
        }

        public Builder setMaxPendingBlocks(int maxPendingBlocks) {
            if (maxPendingBlocks <= 0) {
                throw new IllegalArgumentException("maxPendingBlocks must be positive, got: " + maxPendingBlocks);
            }
            if (maxPendingBlocks > 100000) {
                throw new IllegalArgumentException("maxPendingBlocks must be <= 100000 to prevent memory exhaustion, got: " + maxPendingBlocks);
            }
            this.maxPendingBlocks = maxPendingBlocks;
            return this;
        }

        public int getMaxSyncAttempts() {
            return maxSyncAttempts;
        }

        public Builder setMaxSyncAttempts(int maxSyncAttempts) {
            if (maxSyncAttempts < 3) {
                throw new IllegalArgumentException("maxSyncAttempts must be at least 3 (circuit breaker minimum), got: " + maxSyncAttempts);
            }
            this.maxSyncAttempts = maxSyncAttempts;
            return this;
        }

        public double getMinFreeMemoryRatio() {
            return minFreeMemoryRatio;
        }

        public Builder setMinFreeMemoryRatio(double minFreeMemoryRatio) {
            if (minFreeMemoryRatio < 0.0 || minFreeMemoryRatio > 1.0) {
                throw new IllegalArgumentException(
                "minFreeMemoryRatio must be in range [0.0, 1.0], got: " + minFreeMemoryRatio);
            }
            if (Double.isNaN(minFreeMemoryRatio)) {
                throw new IllegalArgumentException("minFreeMemoryRatio cannot be NaN");
            }
            this.minFreeMemoryRatio = minFreeMemoryRatio;
            return this;
        }

        private static void validateCachedCheckpoints(int maxCachedCheckpoints) {
            if (maxCachedCheckpoints < 1 || maxCachedCheckpoints > 100) {
                throw new IllegalArgumentException(
                "maxCachedCheckpoints must be in range [1, 100], got: " + maxCachedCheckpoints);
            }
        }

        public int getMaxCachedCheckpoints() {
            return maxCachedCheckpoints;
        }

        public Builder setMaxCachedCheckpoints(int maxCachedCheckpoints) {
            validateCachedCheckpoints(maxCachedCheckpoints);
            this.maxCachedCheckpoints = maxCachedCheckpoints;
            return this;
        }

        public boolean isAsyncCheckpointCreation() {
            return asyncCheckpointCreation;
        }

        /**
         * Sets whether checkpoints should be created in a background thread.
         * <p>
         * When enabled, checkpoint serialization and I/O operations occur on a dedicated
         * background thread, reducing latency impact on transaction processing.
         * <p>
         * <b>Benefits:</b>
         * <ul>
         *   <li>Reduced transaction processing latency during checkpointing</li>
         *   <li>Non-blocking checkpoint creation</li>
         *   <li>Better throughput under high transaction load</li>
         * </ul>
         * <p>
         * <b>Trade-offs:</b>
         * <ul>
         *   <li>Checkpoint completion is asynchronous (not immediately available)</li>
         *   <li>Requires proper thread coordination and cleanup</li>
         *   <li>Small additional memory overhead for executor thread</li>
         * </ul>
         * <p>
         * Default: false (synchronous for backward compatibility)
         *
         * @param asyncCheckpointCreation true to enable background checkpointing
         * @return this builder
         */
        public Builder setAsyncCheckpointCreation(boolean asyncCheckpointCreation) {
            this.asyncCheckpointCreation = asyncCheckpointCreation;
            return this;
        }
    }
}
