/*
 * Copyright (c) 2021, salesforce.com, inc.
 * All rights reserved.
 * SPDX-License-Identifier: BSD-3-Clause
 * For full license text, see the LICENSE file in the repo root or https://opensource.org/licenses/BSD-3-Clause
 */
package com.hellblazer.delos.fireflies.comm.gossip;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.protobuf.Empty;
import com.hellblazer.delos.archipelago.Link;
import com.hellblazer.delos.fireflies.View.Node;
import com.hellblazer.delos.fireflies.proto.*;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.stereotomy.event.proto.KERL_;

import java.io.IOException;
import java.time.Duration;

/**
 * @author hal.hildebrand
 */
public interface Fireflies extends Link {

    static Fireflies getLocalLoopback(Node node) {
        return new Fireflies() {

            @Override
            public void close() throws IOException {
            }

            @Override
            public Void enjoin(Join join) {
                return null;
            }

            @Override
            public Member getMember() {
                return node;
            }

            @Override
            public Gossip gossip(SayWhat sw) {
                return null;
            }

            @Override
            public KERL_ keyEvents(KeyEventsAfter request) {
                return KERL_.getDefaultInstance();
            }

            @Override
            public Estranged reconcile(Estranged request) {
                return Estranged.getDefaultInstance();
            }

            @Override
            public void rotated(Rotated notice) {
            }

            @Override
            public ListenableFuture<Empty> ping(Ping ping, Duration timeout) {
                var fs = SettableFuture.<Empty>create();
                fs.set(Empty.getDefaultInstance());
                return fs;
            }

            @Override
            public void retire() {
            }

            @Override
            public void update(State state) {
            }
        };
    }

    Void enjoin(Join join);

    Gossip gossip(SayWhat sw);

    KERL_ keyEvents(KeyEventsAfter request);

    Estranged reconcile(Estranged request);

    void rotated(Rotated notice);

    ListenableFuture<Empty> ping(Ping ping, Duration timeout);

    /** Have the next link to the member use another connection */
    void retire();

    void update(State state);
}
