/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.fireflies;

import com.hellblazer.delos.fireflies.comm.gossip.FfClient;

import java.time.Duration;

/**
 * @author hal.hildebrand
 */
public record Parameters(int joinRetries, int minimumBiffCardinality, int viewChangeRounds,
                         int finalizeViewRounds, double fpr, int maximumTxfr, Duration retryDelay, int maxPending,
                         Duration seedingTimeout, int validationRetries, int crowns, Duration populateDuration,
                         int maxReseedDepth, Duration callTimeout, Duration rebuttalTime, Duration quietTime) {

    public static Builder newBuilder() {
        return new Builder();
    }

    public static class Builder {
        /**
         * How long a call to another member may take. A round of gossip does not wait for longer either. The answer has
         * to get through in this time, so a slow network needs more
         */
        private Duration callTimeout            = FfClient.DEFAULT_TIMEOUT;
        /**
         * The least time that a member has to answer an accusation. It has its rounds as well, but these follow the
         * faster half of the members, and in a small view they are over soon. A member that is dead is kept for longer
         * too. A member whose calls take nearly half of this may still be too late with its answer. A process that starts
         * again keeps its place only if it is back within this and the {@link #quietTime} after it
         */
        private Duration rebuttalTime           = Duration.ofSeconds(5);
        /**
         * The least time without another shunning before a vote on the next view. It has rounds as well. A vote leaves out
         * only who was given up on at least this long before
         */
        private Duration quietTime              = Duration.ofSeconds(2);
        /**
         * Number of crowns for the view's hexbloom
         */
        private int      crowns                 = 2;
        /**
         * Number of TTL rounds to wait before finalizing a view change
         */
        private int      finalizeViewRounds     = 3;
        /**
         * False positive rate for bloom filter state replication (high fpr is good)
         */
        private double   fpr                    = 0.00125;
        /**
         * Number of retries when joining until giving up
         */
        private int      joinRetries            = 500;
        /**
         * Maximum number of elements to transfer per type per update
         */
        private int      maximumTxfr            = 1024;
        /**
         * Maximum pending joins. The first member of a group needs as many as the bias of its context
         */
        private int      maxPending             = 200;
        /**
         * Minimum cardinality for bloom filters
         */
        private int      minimumBiffCardinality = 1025;
        /**
         * Maximum reseed depth before giving up on join attempts
         */
        private int      maxReseedDepth         = 30;
        /**
         * Max duration to delay retrying join operations
         */
        private Duration retryDelay             = Duration.ofMillis(200);
        /**
         * Timeout for contacting seed gateways during seeding and join operations
         */
        private Duration seedingTimout          = Duration.ofSeconds(60);
        /**
         * Max number of times to attempt validation when joining a view
         */
        private int      validationRetries      = 3;
        /**
         * Minimum number of rounds to check for view change
         * Default 6 rounds provides balance between:
         * - Bootstrap formation speed (higher values prevent observers from joining fast enough)
         * - Enjoin message propagation time (6 rounds = 30-900ms depending on gossipDuration)
         * Foundation protocol's periodic batching naturally prevents ballot divergence
         */
        private int      viewChangeRounds       = 6;
        private Duration populateDuration       = Duration.ofMillis(20);

        public Parameters build() {
            return new Parameters(joinRetries, minimumBiffCardinality, viewChangeRounds,
                                  finalizeViewRounds, fpr, maximumTxfr, retryDelay, maxPending, seedingTimout,
                                  validationRetries, crowns, populateDuration, maxReseedDepth, callTimeout,
                                  rebuttalTime, quietTime);
        }

        public Duration getCallTimeout() {
            return callTimeout;
        }

        public Builder setCallTimeout(Duration callTimeout) {
            if (!callTimeout.isPositive()) {
                throw new IllegalArgumentException("No time for a call: " + callTimeout);
            }
            this.callTimeout = callTimeout;
            return this;
        }

        public Duration getRebuttalTime() {
            return rebuttalTime;
        }

        public Builder setRebuttalTime(Duration rebuttalTime) {
            if (rebuttalTime.isNegative()) {
                throw new IllegalArgumentException("Not a time to answer in: " + rebuttalTime);
            }
            this.rebuttalTime = rebuttalTime;
            return this;
        }

        public Duration getQuietTime() {
            return quietTime;
        }

        public Builder setQuietTime(Duration quietTime) {
            if (quietTime.isNegative()) {
                throw new IllegalArgumentException("Not a time to be quiet for: " + quietTime);
            }
            this.quietTime = quietTime;
            return this;
        }

        public int getCrowns() {
            return crowns;
        }

        public Builder setCrowns(int crowns) {
            this.crowns = crowns;
            return this;
        }

        public int getFinalizeViewRounds() {
            return finalizeViewRounds;
        }

        public Builder setFinalizeViewRounds(int finalizeViewRounds) {
            this.finalizeViewRounds = finalizeViewRounds;
            return this;
        }

        public double getFpr() {
            return fpr;
        }

        public Builder setFpr(double fpr) {
            this.fpr = fpr;
            return this;
        }

        public int getJoinRetries() {
            return joinRetries;
        }

        public Builder setJoinRetries(int joinRetries) {
            this.joinRetries = joinRetries;
            return this;
        }

        public int getMaxPending() {
            return maxPending;
        }

        public Builder setMaxPending(int maxPending) {
            this.maxPending = maxPending;
            return this;
        }

        public int getMaximumTxfr() {
            return maximumTxfr;
        }

        public Builder setMaximumTxfr(int maximumTxfr) {
            this.maximumTxfr = maximumTxfr;
            return this;
        }

        public int getMinimumBiffCardinality() {
            return minimumBiffCardinality;
        }

        public Builder setMinimumBiffCardinality(int minimumBiffCardinality) {
            this.minimumBiffCardinality = minimumBiffCardinality;
            return this;
        }

        public Duration getPopulateDuration() {
            return populateDuration;
        }

        public Builder setPopulateDuration(Duration populateDuration) {
            this.populateDuration = populateDuration;
            return this;
        }

        public Duration getRetryDelay() {
            return retryDelay;
        }

        public Builder setRetryDelay(Duration retryDelay) {
            this.retryDelay = retryDelay;
            return this;
        }

        public Duration getSeedingTimout() {
            return seedingTimout;
        }

        public Builder setSeedingTimout(Duration seedingTimout) {
            this.seedingTimout = seedingTimout;
            return this;
        }

        public int getValidationRetries() {
            return validationRetries;
        }

        public Builder setValidationRetries(int validationRetries) {
            this.validationRetries = validationRetries;
            return this;
        }

        public int getViewChangeRounds() {
            return viewChangeRounds;
        }

        public Builder setViewChangeRounds(int viewChangeRounds) {
            this.viewChangeRounds = viewChangeRounds;
            return this;
        }

        public int getMaxReseedDepth() {
            return maxReseedDepth;
        }

        public Builder setMaxReseedDepth(int maxReseedDepth) {
            this.maxReseedDepth = maxReseedDepth;
            return this;
        }
    }

}
