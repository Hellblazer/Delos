/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.choam.support;

import com.hellblazer.delos.choam.proto.Transaction;
import com.hellblazer.delos.cryptography.Digest;
import org.joou.ULong;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @param refusedBy the members that have answered that they do not take it
 * @author hal.hildebrand
 */
@SuppressWarnings("rawtypes")
public record SubmittedTransaction(ULong view, Digest hash, Transaction transaction, CompletableFuture onCompletion,
                                   long startNanos, Set<Digest> refusedBy) {

    public SubmittedTransaction(ULong view, Digest hash, Transaction transaction, CompletableFuture onCompletion,
                                long startNanos) {
        this(view, hash, transaction, onCompletion, startNanos, ConcurrentHashMap.newKeySet());
    }
}
