/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */
package com.hellblazer.delos.cryptography;

import static java.util.Objects.requireNonNull;

import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.apache.commons.math3.fraction.BigFraction;

import com.hellblazer.delos.cryptography.SigningThreshold.Weighted.Weight;
import com.hellblazer.delos.cryptography.SigningThreshold.Weighted.Weight.WeightImpl;
import com.hellblazer.delos.cryptography.SigningThreshold.Weighted.WeightedImpl;

/**
 * @author hal.hildebrand
 *
 */
public interface SigningThreshold {
    /**
     * The largest denominator of a weight. The common denominator of a sum grows with each new denominator in it, and
     * others choose the weights
     */
    int MAX_DENOMINATOR = 1000;

    interface Unweighted extends SigningThreshold {

        int getThreshold();

    }

    interface Weighted extends SigningThreshold {

        interface Weight {
            class WeightImpl implements Weight {
                private final Integer denominator;
                private final Integer numerator;

                public WeightImpl(Integer numerator, Integer denominator) {
                    this.numerator = numerator;
                    this.denominator = denominator;
                }

                @Override
                public Optional<Integer> denominator() {
                    return Optional.ofNullable(denominator);
                }

                @Override
                public int numerator() {
                    return numerator;
                }

                @Override
                public int hashCode() {
                    return Objects.hash(denominator, numerator);
                }

                @Override
                public boolean equals(Object obj) {
                    if (this == obj) {
                        return true;
                    }
                    if (!(obj instanceof WeightImpl)) {
                        return false;
                    }
                    WeightImpl other = (WeightImpl) obj;
                    return Objects.equals(denominator, other.denominator) && Objects.equals(numerator, other.numerator);
                }

            }

            Optional<Integer> denominator();

            int numerator();
        }

        class WeightedImpl implements Weighted {
            private final Weight[][] weights;

            public WeightedImpl(Weight[][] weightGroups) {
                this.weights = weightGroups;
            }

            @Override
            public boolean equals(Object obj) {
                if (this == obj) {
                    return true;
                }
                if (!(obj instanceof WeightedImpl)) {
                    return false;
                }
                WeightedImpl other = (WeightedImpl) obj;
                return Arrays.deepEquals(weights, other.weights);
            }

            @Override
            public int hashCode() {
                final int prime = 31;
                int result = 1;
                result = prime * result + Arrays.deepHashCode(weights);
                return result;
            }

            @Override
            public Weight[][] getWeights() {
                return weights;
            }
        }

        Weight[][] getWeights();
    }

    public static int countWeights(Weight[][] weights) {
        return Arrays.stream(weights).mapToInt(w -> w.length).sum();
    }

    public static Weight[] group(String... weights) {
        return Stream.of(weights).map(SigningThreshold::weight).toArray(Weight[]::new);
    }

    public static Weight[] group(Weight... weights) {
        return weights;
    }

    public static boolean thresholdMet(SigningThreshold threshold, int[] indexes) {
        if (threshold instanceof SigningThreshold.Unweighted) {
            return thresholdMet((SigningThreshold.Unweighted) threshold, indexes);
        } else if (threshold instanceof SigningThreshold.Weighted) {
            return thresholdMet((SigningThreshold.Weighted) threshold, indexes);
        } else {
            throw new IllegalArgumentException("Unknown threshold type: " + threshold.getClass().getCanonicalName());
        }
    }

    public static boolean thresholdMet(SigningThreshold.Unweighted threshold, int[] indexes) {
        requireNonNull(indexes, "indexes");
        return indexes.length >= threshold.getThreshold();
    }

    public static boolean thresholdMet(SigningThreshold.Weighted threshold, int[] indexes) {
        requireNonNull(indexes);

        if (indexes.length == 0 || !summable(threshold)) {
            return false;
        }

        var maxIndex = IntStream.of(indexes).max().getAsInt();
        var countWeights = countWeights(threshold.getWeights());

        var sats = prefillSats(Integer.max(maxIndex + 1, countWeights));
        for (var i : indexes) {
            sats[i] = true;
        }

        var index = 0;
        for (var clause : threshold.getWeights()) {
            var accumulator = BigFraction.ZERO;
            for (var weight : clause) {
                if (sats[index]) {
                    accumulator = accumulator.add(fraction(weight));
                }
                index++;
            }

            if (accumulator.compareTo(BigFraction.ONE) < 0) {
                return false;
            }
        }

        return true;
    }

    /**
     * @return true if every weight is positive with a denominator of at most {@link #MAX_DENOMINATOR}, and each group of
     * them sums to at least 1, so that all of the keys together meet the threshold
     */
    public static boolean satisfiable(SigningThreshold.Weighted threshold) {
        return threshold.getWeights().length > 0 && summable(threshold) && Stream.of(threshold.getWeights())
                                                                                 .allMatch(
                                                                                 g -> sumGreaterThanOrEqualToOne(g));
    }

    private static boolean summable(SigningThreshold.Weighted threshold) {
        return Stream.of(threshold.getWeights()).flatMap(Stream::of).allMatch(w -> {
            int denominator = w.denominator().orElse(1);
            return w.numerator() > 0 && denominator > 0 && denominator <= MAX_DENOMINATOR;
        });
    }

    public static SigningThreshold.Unweighted unweighted(int threshold) {
        if (threshold < 0) {
            throw new IllegalArgumentException("threshold must be >= 0");
        }

        return new Unweighted() {
            @Override
            public int getThreshold() {
                return threshold;
            }
        };
    }

    public static Weight weight(int value) {
        return weight(value, null);
    }

    public static Weight weight(int numerator, Integer denominator) {
        if (denominator != null && denominator <= 0) {
            throw new IllegalArgumentException("denominator must be > 0");
        }

        if (numerator <= 0) {
            throw new IllegalArgumentException("numerator must be > 0");
        }

        return new WeightImpl(numerator, denominator);
    }

    public static Weight weight(String value) {
        var parts = value.split("/");
        if (parts.length == 1) {
            return weight(Integer.parseInt(parts[0]));
        } else if (parts.length == 2) {
            return weight(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } else {
            throw new IllegalArgumentException("invalid weight: " + value);
        }
    }

    public static SigningThreshold.Weighted weighted(String... weightsAsStrings) {
        var weights = Stream.of(weightsAsStrings).map(SigningThreshold::weight).toArray(Weight[]::new);

        return weighted(weights);
    }

    public static SigningThreshold.Weighted weighted(Weight... weights) {
        return weighted(new Weight[][] { weights });
    }

    public static SigningThreshold.Weighted weighted(Weight[]... weightGroups) {
        for (var group : weightGroups) {
            if (!sumGreaterThanOrEqualToOne(group)) {
                throw new IllegalArgumentException("group sum is less than 1: " + Arrays.deepToString(group));
            }
        }
        return new WeightedImpl(weightGroups);
    }

    private static BigFraction fraction(Weight weight) {
        if (weight.denominator().isEmpty()) {
            return new BigFraction(weight.numerator());
        }

        return new BigFraction(weight.numerator(), weight.denominator().get());
    }

    private static boolean[] prefillSats(int count) {
        var sats = new boolean[count];
        Arrays.fill(sats, false);
        return sats;
    }

    private static boolean sumGreaterThanOrEqualToOne(Weight[] weights) {
        var sum = BigFraction.ZERO;
        for (var w : weights) {
            // noinspection ObjectAllocationInLoop
            sum = sum.add(fraction(w));
        }

        return sum.compareTo(BigFraction.ONE) >= 0;
    }
}
