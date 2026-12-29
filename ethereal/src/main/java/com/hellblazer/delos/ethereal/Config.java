/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.ethereal;

import com.hellblazer.delos.context.Context;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.Signer.MockSigner;
import com.hellblazer.delos.ethereal.WeakThresholdKey.NoOpWeakThresholdKey;
import org.joou.ULong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Configuration for an Ethereal instantiation.
 * <p>
 * <strong>Byzantine Fault Tolerance Requirements:</strong>
 * <p>
 * Aleph-BFT requires n >= 3f+1 nodes to tolerate f Byzantine failures, which is a bias of 3. The fault bound and the
 * quorum of a committee follow from nProc and bias, and every part of Ethereal takes them from here:
 * - {@link #toleranceLevel()}: f = (nProc - 1) / bias
 * - {@link #quorum()}: nProc - f. It is what remains when f nodes are silent, so no more can be waited for
 * <p>
 * With a bias of 2, f is just under half of the nodes. Two quorums then have a node in common, but not one that is known
 * to be honest: such a committee tolerates f nodes that stop, and none that lie.
 * <p>
 * <strong>Reliable Broadcast (RBC) Delivery Guarantees:</strong>
 * <p>
 * RBC ensures that if any honest node delivers a unit, all honest nodes eventually deliver it:
 * 1. <em>Validity</em>: If an honest node broadcasts a unit, all honest nodes eventually deliver it
 * 2. <em>Agreement</em>: If an honest node delivers a unit, all honest nodes eventually deliver it
 * 3. <em>Integrity</em>: A unit is delivered at most once, and only if it was broadcast
 * <p>
 * These guarantees hold because:
 * - Gossip to 2f+1 nodes ensures at least f+1 honest nodes receive the unit
 * - Honest nodes re-gossip to all other nodes
 * - Byzantine nodes (at most f) cannot prevent propagation to n-f honest nodes
 * <p>
 * <strong>Quorum Intersection Property:</strong>
 * <p>
 * Any two quorums Q1, Q2 intersect in at least n - 2f nodes, as |Q1| + |Q2| - n = 2(n-f) - n:
 * - With a bias of 3 that is f+1 or more, so at least one honest node is in the intersection
 * - This guarantees Byzantine safety for consensus
 *
 * @param label             Human-readable label for logging
 * @param nProc             Total number of nodes (must satisfy n >= bias * f + 1)
 * @param epochLength       Number of levels per epoch
 * @param pid               Process ID of this node
 * @param signer            Cryptographic signer for this node
 * @param digestAlgorithm   Hash algorithm for content addressing
 * @param numberOfEpochs    Number of epochs to run (< 0 for unbounded)
 * @param WTKey             Weak threshold key for aggregation
 * @param bias              BFT bias parameter (typically 3 for n=3f+1)
 * @param fpr               False positive rate for Bloom filters
 * @param unitTimeoutMillis Deprecated, has no effect (still validated: 1000-60000ms, default 5000ms)
 * @param timeoutCheckIntervalMillis Deprecated, has no effect (still validated: 100-10000ms, default 1000ms)
 * @param shutdownDrainTimeoutMillis Timeout for draining pending units during shutdown (1000-60000ms, default 5000ms)
 * @param parentFailureRetryTimeoutMillis Timeout for retrying transient parent failures before cascading (1000-120000ms, default 30000ms)
 * @param consumerErrorHandler Error handler for consumer failures (null for default behavior)
 * @param gossipRetryLimit Maximum number of in line retries of a failed gossip RPC call (0-10, default 0). The gossip
 *                         loop talks to one member at a time, so a retry delays gossip with all other members by the
 *                         backoff.
 * @param gossipBaseBackoffMs Base backoff delay in milliseconds for gossip retry (50-1000ms, default 100ms)
 * @param gossipMaxBackoffMs Maximum backoff delay in milliseconds for gossip retry (1000-30000ms, default 5000ms)
 * @param consumerThreadCount Number of threads for parallel unit consumption (1-32, default min(4, cores-1))
 * @param replayCacheSize Most votes of each of the two kinds that an epoch holds (1-1000000). It has to be more than an
 *                        epoch takes, or members fetch and check the ones they dropped again and again. By default this
 *                        follows from the number of members, and is at least 10000
 * @param epochsHeld      Number of epochs a member holds, the newest included, before it drops the oldest (2-100,
 *                        default 5). A member which is further behind than that cannot catch up with this consensus, so
 *                        it is to be the same for all members. The units of an epoch, with their data, are in memory as
 *                        long as it is held: with full batches of 2 MB and four members about 70 MB each.
 * @param levelValues     The values of the members for each level, from which the vote on a timing unit takes its coin.
 *                        All members are to have the same kind. The default has no proofs, see
 *                        {@link LevelValues#unproven}
 * @param gossipCallTimeoutMs How long a gossip call to another member may take (100-300000ms, default 10000ms)
 * @param slowestPaceMs   See {@link Builder#setSlowestPace}
 * @param fastestPaceMs   See {@link Builder#setFastestPace}
 * @param seats           See {@link Builder#setSeats}
 * @param passOnAfterMs   See {@link Builder#setPassOnAfter}
 * @param slowestGossipMs See {@link Builder#setSlowestGossip}
 * @author hal.hildebrand
 */
public record Config(String label, short nProc, int epochLength, short pid, Signer signer,
                     DigestAlgorithm digestAlgorithm, int numberOfEpochs, WeakThresholdKey WTKey, double bias,
                     double fpr, long unitTimeoutMillis, long timeoutCheckIntervalMillis,
                     long shutdownDrainTimeoutMillis, long parentFailureRetryTimeoutMillis,
                     ConsumerErrorHandler consumerErrorHandler, int gossipRetryLimit, long gossipBaseBackoffMs,
                     long gossipMaxBackoffMs, int consumerThreadCount, int replayCacheSize, int epochsHeld,
                     LevelValues levelValues, long gossipCallTimeoutMs, long slowestPaceMs, long fastestPaceMs,
                     Map<Digest, Short> seats, long passOnAfterMs, long slowestGossipMs) {

    /** @deprecated has no effect: a waiting unit is not dropped, it is kept until its epoch closes */
    @Deprecated
    @Override
    public long unitTimeoutMillis() {
        return unitTimeoutMillis;
    }

    /** @deprecated has no effect: there is no timeout check */
    @Deprecated
    @Override
    public long timeoutCheckIntervalMillis() {
        return timeoutCheckIntervalMillis;
    }

    public static Builder newBuilder() {
        return new Builder();
    }

    /**
     * @return the most faulty members a committee of nProc members tolerates with the bias
     */
    public static int toleranceLevel(int nProc, double bias) {
        return Context.toleranceLevel(nProc, (int) bias);
    }

    /**
     * @return the members a committee of nProc members waits for with the bias: all but those that may be faulty
     */
    public static int quorum(int nProc, double bias) {
        return nProc - toleranceLevel(nProc, bias);
    }

    public int lastLevel() {
        return epochLength - 1;
    }

    public String logLabel() {
        return label + "(" + pid + ")";
    }

    /**
     * @return the number of units, votes or shares of different members that make a quorum
     */
    public int quorum() {
        return quorum(nProc, bias);
    }

    /**
     * @return f, the most members that may be faulty. More than f members have an honest one among them
     */
    public int toleranceLevel() {
        return toleranceLevel(nProc, bias);
    }

    public static class Builder implements Cloneable {
        private static final Logger log = LoggerFactory.getLogger(Config.class);
        private static final int DEFAULT_EPOCHS_HELD = 5;

        private int                    bias                         = 3;
        private ConsumerErrorHandler   consumerErrorHandler;
        private DigestAlgorithm        digestAlgorithm              = DigestAlgorithm.DEFAULT;
        private int                    epochLength                  = 11;
        private double                 fpr                          = 0.00125;
        private String                 label                        = "";
        private short                  nProc;
        private int                    numberOfEpochs               = 3;  // < 0 for unbounded
        private double                 pByz                         = -1;
        private short                  pid;
        private long                   shutdownDrainTimeoutMillis   = 5000L;  // Default 5 seconds
        private long                   parentFailureRetryTimeoutMillis = 30000L;  // Default 30 seconds
        private Signer                 signer                       = new MockSigner(SignatureAlgorithm.DEFAULT,
                                                                                      ULong.MIN);
        private long                   timeoutCheckIntervalMillis   = 1000L;  // Default 1 second
        private long                   unitTimeoutMillis            = 5000L;  // Default 5 seconds
        private int                    gossipRetryLimit             = 0;      // Default no in line retry
        private long                   gossipBaseBackoffMs          = 100L;   // Default 100ms
        private long                   gossipMaxBackoffMs           = 5000L;  // Default 5000ms
        private int                    consumerThreadCount          = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        private int                    replayCacheSize              = -1; // from the number of members
        private Integer                epochsHeld; // null for the default
        private LevelValues            levelValues;
        private long                   gossipCallTimeoutMs          = 10_000L; // Default 10000ms
        private long                   slowestPaceMs                = 1_000L;  // Default 1000ms
        private long                   fastestPaceMs                = 10L;     // Default 10ms
        private Map<Digest, Short>     seats                        = Map.of();
        private long                   passOnAfterMs                = 250L;    // Default 250ms
        private long                   slowestGossipMs              = 1_000L;  // Default 1000ms
        private WeakThresholdKey       wtk;

        public Builder() {
        }

        public Config build() {
            if (pByz <= -1) {
                pByz = 1.0 / bias;
            }

            if (bias < 2) {
                throw new IllegalArgumentException(
                    "Invalid bias: " + bias + ". With less than 2, two quorums need not have a member in common");
            }
            // CRITICAL: Validate nProc meets the fault tolerance requirements of the bias
            if (!Dag.validate(nProc, bias)) {
                throw new IllegalArgumentException(
                    "Invalid nProc: " + nProc + ". Must be >= " + (bias + 1) + " and satisfy Byzantine fault tolerance "
                    + "requirements (n = " + bias + "f+1 or " + bias + "f+2)");
            }

            // not kept in the builder, which may build for another nProc next
            if (levelValues == null) {
                log.warn("Members can pick their values for the vote on timing units, as these have no proofs on: {}({})",
                         label, pid);
            }
            var key = wtk == null ? new NoOpWeakThresholdKey(Config.quorum(nProc, bias)) : wtk;
            if (key.threshold() < Config.quorum(nProc, bias)) {
                throw new IllegalArgumentException(
                "An epoch may end only with the shares of " + Config.quorum(nProc, bias) + " members: " + key.threshold());
            }
            Objects.requireNonNull(signer, "Signer cannot be null");
            Objects.requireNonNull(digestAlgorithm, "Digest Algorithm cannot be null");
            if (epochLength <= 10) {
                throw new IllegalArgumentException("Epoch length must be at least 11: " + epochLength);
            }
            if (unitTimeoutMillis < 1000 || unitTimeoutMillis > 60000) {
                throw new IllegalArgumentException(
                    "unitTimeoutMillis must be between 1000 and 60000 (1-60 seconds): " + unitTimeoutMillis);
            }
            if (timeoutCheckIntervalMillis < 100 || timeoutCheckIntervalMillis > 10000) {
                throw new IllegalArgumentException(
                    "timeoutCheckIntervalMillis must be between 100 and 10000 (0.1-10 seconds): " + timeoutCheckIntervalMillis);
            }
            if (shutdownDrainTimeoutMillis < 1000 || shutdownDrainTimeoutMillis > 60000) {
                throw new IllegalArgumentException(
                    "shutdownDrainTimeoutMillis must be between 1000 and 60000 (1-60 seconds): " + shutdownDrainTimeoutMillis);
            }
            if (parentFailureRetryTimeoutMillis < 1000 || parentFailureRetryTimeoutMillis > 120000) {
                throw new IllegalArgumentException(
                    "parentFailureRetryTimeoutMillis must be between 1000 and 120000 (1-120 seconds): " + parentFailureRetryTimeoutMillis);
            }
            if (gossipRetryLimit < 0 || gossipRetryLimit > 10) {
                throw new IllegalArgumentException(
                    "gossipRetryLimit must be between 0 and 10: " + gossipRetryLimit);
            }
            if (gossipBaseBackoffMs < 50 || gossipBaseBackoffMs > 1000) {
                throw new IllegalArgumentException(
                    "gossipBaseBackoffMs must be between 50 and 1000 (50ms-1s): " + gossipBaseBackoffMs);
            }
            if (gossipMaxBackoffMs < 1000 || gossipMaxBackoffMs > 30000) {
                throw new IllegalArgumentException(
                    "gossipMaxBackoffMs must be between 1000 and 30000 (1-30 seconds): " + gossipMaxBackoffMs);
            }
            if (consumerThreadCount < 1 || consumerThreadCount > 32) {
                throw new IllegalArgumentException(
                    "consumerThreadCount must be between 1 and 32: " + consumerThreadCount);
            }
            final var replayCacheSize = getReplayCacheSize();
            if (replayCacheSize < 1 || replayCacheSize > 1_000_000) {
                throw new IllegalArgumentException(
                    "replayCacheSize must be between 1 and 1,000,000: " + replayCacheSize);
            }
            final int held = getEpochsHeld();
            if (held < 2 || held > 100) {
                throw new IllegalArgumentException("epochsHeld must be between 2 and 100: " + held);
            }
            if (gossipCallTimeoutMs < 100 || gossipCallTimeoutMs > 300_000) {
                throw new IllegalArgumentException(
                    "gossipCallTimeoutMs must be between 100 and 300000 (100ms-5min): " + gossipCallTimeoutMs);
            }
            if (fastestPaceMs < 0 || fastestPaceMs > 1_000) {
                throw new IllegalArgumentException("fastestPace must be between 0 and 1s: " + fastestPaceMs);
            }
            if (slowestPaceMs != 0 && (slowestPaceMs < 100 || slowestPaceMs > 60_000)) {
                throw new IllegalArgumentException(
                    "slowestPace must be 0, for members that do not rest, or between 100ms and 1min: " + slowestPaceMs);
            }
            return new Config(label, nProc, epochLength, pid, signer, digestAlgorithm, numberOfEpochs, key, bias, fpr,
                              unitTimeoutMillis, timeoutCheckIntervalMillis, shutdownDrainTimeoutMillis,
                              parentFailureRetryTimeoutMillis, consumerErrorHandler, gossipRetryLimit,
                              gossipBaseBackoffMs, gossipMaxBackoffMs, consumerThreadCount, replayCacheSize,
                              held,
                              levelValues == null ? LevelValues.unproven(digestAlgorithm) : levelValues,
                              gossipCallTimeoutMs, slowestPaceMs, fastestPaceMs, seats, passOnAfterMs,
                              slowestGossipMs);
        }

        @Override
        public Builder clone() {
            try {
                return (Builder) super.clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }

        public int getBias() {
            return bias;
        }

        public Builder setBias(int bias) {
            this.bias = bias;
            return this;
        }

        public DigestAlgorithm getDigestAlgorithm() {
            return digestAlgorithm;
        }

        public Builder setDigestAlgorithm(DigestAlgorithm digestAlgorithm) {
            this.digestAlgorithm = digestAlgorithm;
            return this;
        }

        public int getEpochLength() {
            return epochLength;
        }

        public Builder setEpochLength(int epochLength) {
            this.epochLength = epochLength;
            return this;
        }

        public int getEpochsHeld() {
            return epochsHeld == null ? DEFAULT_EPOCHS_HELD : epochsHeld;
        }

        /** Whether {@link #setEpochsHeld} was called, so that this does not hold as many as by default */
        public boolean isEpochsHeldSet() {
            return epochsHeld != null;
        }

        /** How many epochs a member holds, 5 if this is not called. It is to be the same for all members */
        public Builder setEpochsHeld(int epochsHeld) {
            this.epochsHeld = epochsHeld;
            return this;
        }

        public double getFpr() {
            return fpr;
        }

        public Builder setFpr(double fpr) {
            this.fpr = fpr;
            return this;
        }

        public String getLabel() {
            return label;
        }

        public Builder setLabel(String label) {
            this.label = label;
            return this;
        }

        public int getNumberOfEpochs() {
            return numberOfEpochs;
        }

        public Builder setNumberOfEpochs(int numberOfEpochs) {
            this.numberOfEpochs = numberOfEpochs;
            return this;
        }

        public short getPid() {
            return pid;
        }

        public Builder setPid(short pid) {
            this.pid = pid;
            return this;
        }

        public Signer getSigner() {
            return signer;
        }

        public Builder setSigner(Signer signer) {
            this.signer = signer;
            return this;
        }

        public Duration getSlowestPace() {
            return Duration.ofMillis(slowestPaceMs);
        }

        /**
         * Members rest while there is nothing to order, unless this is zero. The default is one second. A member then
         * makes a unit only if it has something to say, if a unit with data is not ordered yet, if another member is
         * ahead of it, or if its last unit is older than this. So this is the time between two levels of an idle
         * committee, and the length of an idle epoch is that times its levels, some 16. What waits for epochs to pass
         * takes as much longer, but nothing that is to be ordered does. So a member that joins an idle group, which is
         * active from its next view on, waits for all the epochs of the present one: about a minute with a pace of a
         * second and epochs as they are by default.
         * One member that does not rest keeps all awake.
         */
        public Builder setSlowestPace(Duration slowestPace) {
            if (slowestPace.isNegative() || (!slowestPace.isZero() && slowestPace.toMillis() == 0)) {
                throw new IllegalArgumentException("Not zero, and less than a millisecond: " + slowestPace);
            }
            this.slowestPaceMs = slowestPace.toMillis();
            return this;
        }

        public Duration getFastestPace() {
            return Duration.ofMillis(fastestPaceMs);
        }

        /**
         * The least time from one unit of a member to its next, while no more others are ahead of it than may be faulty. The default is 10
         * milliseconds. Units and votes go to all members at once, so where messages take less than this, the committee
         * would otherwise make units as fast as it can sign and check them, with little in each. The number of signatures of
         * a level grows with the square of the number of members. This has no effect where members do not rest, see
         * {@link #setSlowestPace}, or where messages take longer.
         */
        public Builder setFastestPace(Duration fastestPace) {
            if (!fastestPace.isZero() && fastestPace.toMillis() == 0) {
                throw new IllegalArgumentException("Not zero, and less than a millisecond: " + fastestPace);
            }
            this.fastestPaceMs = fastestPace.toMillis();
            return this;
        }

        public Map<Digest, Short> getSeats() {
            return seats;
        }

        /**
         * The index of each member that may vote, if the connections prove who the other is. A vote that comes from the member
         * that cast it then counts without a check of its signature, which is made before the vote is passed on. Without
         * these, the default, each signature is checked before the vote counts.
         */
        public Builder setSeats(Map<Digest, Short> seats) {
            this.seats = Map.copyOf(seats);
            return this;
        }

        public Duration getPassOnAfter() {
            return Duration.ofMillis(passOnAfterMs);
        }

        /**
         * How long a unit or vote that came from its own member is held before it is passed on to others that lack it. The
         * default is 250 milliseconds. Its member sends it to all, so most have it by then, and the signature of a vote is
         * never checked. A few times what a message takes between the members is enough. Two members without a connection
         * between them get each other's units and votes this much later. The member itself offers what it has sent to all after
         * half of this.
         */
        public Builder setPassOnAfter(Duration passOnAfter) {
            if (passOnAfter.isNegative() || passOnAfter.toMillis() > 10_000) {
                throw new IllegalArgumentException("passOnAfter must be between 0 and 10s: " + passOnAfter);
            }
            this.passOnAfterMs = passOnAfter.toMillis();
            return this;
        }

        public Duration getSlowestGossip() {
            return Duration.ofMillis(slowestGossipMs);
        }

        /**
         * The longest round of gossip. Members send their units and votes to all others at once, and gossip brings what is lost
         * on the way. While it finds nothing each round takes twice as long as the one before, up to this. Once it finds
         * something it goes on as fast as at first, see {@link com.hellblazer.delos.ethereal.memberships.ChRbcGossip#start}.
         * What is lost is found within twice this time and {@link #setPassOnAfter}, as a rule. The default is a second. With
         * zero all rounds are as short as the first.
         */
        public Builder setSlowestGossip(Duration slowestGossip) {
            if (slowestGossip.isNegative() || slowestGossip.toMillis() > 10_000) {
                throw new IllegalArgumentException("slowestGossip must be between 0 and 10s: " + slowestGossip);
            }
            this.slowestGossipMs = slowestGossip.toMillis();
            return this;
        }

        public WeakThresholdKey getWtk() {
            return wtk;
        }

        public LevelValues getLevelValues() {
            return levelValues;
        }

        public Builder setLevelValues(LevelValues levelValues) {
            this.levelValues = levelValues;
            return this;
        }

        public Builder setWtk(WeakThresholdKey wtk) {
            this.wtk = wtk;
            return this;
        }

        public short getnProc() {
            return nProc;
        }

        public Builder setnProc(short nProc) {
            this.nProc = nProc;
            return this;
        }

        public double getpByz() {
            return pByz;
        }

        public Builder setpByz(double pByz) {
            this.pByz = pByz;
            return this;
        }

        /** @deprecated has no effect: a waiting unit is not dropped, it is kept until its epoch closes */
        @Deprecated
        public long getUnitTimeoutMillis() {
            return unitTimeoutMillis;
        }

        /** @deprecated has no effect: a waiting unit is not dropped, it is kept until its epoch closes */
        @Deprecated
        public Builder setUnitTimeoutMillis(long unitTimeoutMillis) {
            this.unitTimeoutMillis = unitTimeoutMillis;
            return this;
        }

        /** @deprecated has no effect: there is no timeout check */
        @Deprecated
        public long getTimeoutCheckIntervalMillis() {
            return timeoutCheckIntervalMillis;
        }

        /** @deprecated has no effect: there is no timeout check */
        @Deprecated
        public Builder setTimeoutCheckIntervalMillis(long timeoutCheckIntervalMillis) {
            this.timeoutCheckIntervalMillis = timeoutCheckIntervalMillis;
            return this;
        }

        public long getShutdownDrainTimeoutMillis() {
            return shutdownDrainTimeoutMillis;
        }

        public Builder setShutdownDrainTimeoutMillis(long shutdownDrainTimeoutMillis) {
            this.shutdownDrainTimeoutMillis = shutdownDrainTimeoutMillis;
            return this;
        }

        public ConsumerErrorHandler getConsumerErrorHandler() {
            return consumerErrorHandler;
        }

        public Builder setConsumerErrorHandler(ConsumerErrorHandler consumerErrorHandler) {
            this.consumerErrorHandler = consumerErrorHandler;
            return this;
        }

        public long getParentFailureRetryTimeoutMillis() {
            return parentFailureRetryTimeoutMillis;
        }

        public Builder setParentFailureRetryTimeoutMillis(long parentFailureRetryTimeoutMillis) {
            this.parentFailureRetryTimeoutMillis = parentFailureRetryTimeoutMillis;
            return this;
        }

        public int getGossipRetryLimit() {
            return gossipRetryLimit;
        }

        public Builder setGossipRetryLimit(int gossipRetryLimit) {
            this.gossipRetryLimit = gossipRetryLimit;
            return this;
        }

        public long getGossipBaseBackoffMs() {
            return gossipBaseBackoffMs;
        }

        public Builder setGossipBaseBackoffMs(long gossipBaseBackoffMs) {
            this.gossipBaseBackoffMs = gossipBaseBackoffMs;
            return this;
        }

        public long getGossipCallTimeoutMs() {
            return gossipCallTimeoutMs;
        }

        public Builder setGossipCallTimeoutMs(long gossipCallTimeoutMs) {
            this.gossipCallTimeoutMs = gossipCallTimeoutMs;
            return this;
        }

        public long getGossipMaxBackoffMs() {
            return gossipMaxBackoffMs;
        }

        public Builder setGossipMaxBackoffMs(long gossipMaxBackoffMs) {
            this.gossipMaxBackoffMs = gossipMaxBackoffMs;
            return this;
        }

        public int getConsumerThreadCount() {
            return consumerThreadCount;
        }

        public Builder setConsumerThreadCount(int consumerThreadCount) {
            this.consumerThreadCount = consumerThreadCount;
            return this;
        }

        /** Unless set, four votes by each member for a unit of each at each level: some epochs have half as many more levels */
        public int getReplayCacheSize() {
            return replayCacheSize == -1 ? (int) Math.clamp(4L * nProc * nProc * epochLength, 10_000, 1_000_000)
                                         : replayCacheSize;
        }

        public Builder setReplayCacheSize(int replayCacheSize) {
            this.replayCacheSize = replayCacheSize;
            return this;
        }
    }
}
