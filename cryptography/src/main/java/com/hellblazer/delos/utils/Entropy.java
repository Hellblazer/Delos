/*
 * Copyright (c) 2026, Hal Hildebrand.
 * All rights reserved.
 * GNU Affero General Public License
 * For full license text, see the LICENSE file in the repo root or http://www.gnu.org/licenses/
 * This file is part of the Delos Distributed Systems Framework.
 */

package com.hellblazer.delos.utils;

import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import org.apache.commons.math3.random.BitsStreamGenerator;
import org.apache.commons.math3.random.MersenneTwister;

/**
 * @author hal.hildebrand
 *
 */
final public class Entropy {

    private static ThreadLocal<BitsStreamGenerator> bitsStreamPool   = new ThreadLocal<>() {

                                                                         @Override
                                                                         protected BitsStreamGenerator initialValue() {
                                                                             return new MersenneTwister(secureEntropy.nextLong());
                                                                         }
                                                                     };
    private static final SecureRandom               secureEntropy    = strong();
    private static final ThreadLocal<SecureRandom>  secureRandomPool = ThreadLocal.withInitial(
    () -> seeded(secureEntropy));

    public static void acceptBitsStream(Consumer<BitsStreamGenerator> c) {
        c.accept(bitsStreamPool.get());
    }

    public static void acceptSecure(Consumer<SecureRandom> c) {
        c.accept(secureRandomPool.get());
    }

    public static <T> T applyBitsStream(Function<BitsStreamGenerator, T> func) {
        return func.apply(bitsStreamPool.get());
    }

    public static <T> T applySecure(Function<SecureRandom, T> func) {
        return func.apply(secureRandomPool.get());
    }

    public static BitsStreamGenerator bitsStream() {
        return bitsStreamPool.get();
    }

    public static void nextBitsStreamBytes(byte[] bytes) {
        acceptBitsStream(entropy -> entropy.nextBytes(bytes));
    }

    public static double nextBitsStreamDouble() {
        return applyBitsStream(entropy -> entropy.nextDouble());
    }

    public static int nextBitsStreamInt() {
        return applyBitsStream(entropy -> entropy.nextInt());
    }

    public static int nextBitsStreamInt(int range) {
        return applyBitsStream(entropy -> entropy.nextInt(range));
    }

    public static long nextBitsStreamLong() {
        return applyBitsStream(entropy -> entropy.nextLong());
    }

    public static long nextBitsStreamLong(long range) {
        return applyBitsStream(entropy -> entropy.nextLong(range));
    }

    public static void nextSecureBytes(byte[] bytes) {
        acceptSecure(entropy -> entropy.nextBytes(bytes));
    }

    public static int nextSecureInt() {
        return applySecure(entropy -> entropy.nextInt());
    }

    public static int nextSecureInt(int range) {
        return applySecure(entropy -> entropy.nextInt(range));
    }

    public static long nextSecureLong() {
        return applySecure(entropy -> entropy.nextLong());
    }

    public static long nextSecureLong(long range) {
        return applySecure(entropy -> entropy.nextLong(range));
    }

    public static void secureShuffle(List<?> list) {
        acceptSecure(entropy -> Collections.shuffle(list, entropy));
    }

    /** SHA1PRNG has 20 bytes of state, and takes nothing but the seed it is given: a long would leave it 64 bits */
    static SecureRandom seeded(SecureRandom source) {
        var seed = new byte[20];
        source.nextBytes(seed);
        try {
            var entropy = SecureRandom.getInstance("SHA1PRNG");
            entropy.setSeed(seed);
            return entropy;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SecureRandom strong() {
        try {
            return SecureRandom.getInstanceStrong();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Entropy() {
    }
}
